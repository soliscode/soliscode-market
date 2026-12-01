/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.fixp.FixpAcceptor;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fixp.FixpOrder;
import com.soliscode.market.test.fixp.FixpReceived;
import com.soliscode.market.test.fixp.FixpTestClient;

import static com.soliscode.market.systemtest.RawFixClient.FIX44;
import static com.soliscode.market.systemtest.RawFixClient.FIXT;
import static com.soliscode.market.systemtest.RawFixClient.now;
import static com.soliscode.market.systemtest.RawFixClient.type;
import static com.soliscode.market.systemtest.RawFixClient.value;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0182: a cancel or a replace reaches only its sender's orders, and a cancel cannot take the
/// `ClOrdID` of another participant's order, whichever protocol each of them uses.
@Tag("system")
class OrderOwnershipSystemTest {

    private static final String VENUE = "RCMARKET";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String[] PROTOCOLS = {"FIX44", "SP2", "FIXP"};

    @TempDir
    Path dir;

    @Test
    @DisplayName("nobody can cancel, change or take the ClOrdID of another's order, over FIX 4.4, SP2 and FIXP")
    void nobodyReachesAnothersOrders() throws Exception {
        int port = SharedPortAllocator.allocate();
        List<Party> opened = new ArrayList<>();
        try (ConfigurableApplicationContext venue = start(port)) {
            venue.getBean(MarketStateManager.class).open();
            VenueClock clock = venue.getBean(VenueClock.class); // which FIXP's timestamps must be near
            int fixpPort = venue.getBean(FixpAcceptor.class).localPort();
            try {
                for (final String role : new String[] {"OWNER", "STRANGER"}) {
                    for (final String protocol : PROTOCOLS) {
                        opened.add(protocol.equals("FIXP") ? new FixpParty(fixpPort, role + protocol, clock)
                                : new FixParty(port, protocol.equals("SP2") ? FIXT : FIX44, role + protocol));
                    }
                }
                for (int owner = 0; owner < PROTOCOLS.length; owner++) {
                    for (int stranger = 0; stranger < PROTOCOLS.length; stranger++) {
                        check(opened.get(owner), opened.get(PROTOCOLS.length + stranger), "P" + owner + stranger,
                                PROTOCOLS[stranger] + " on " + PROTOCOLS[owner] + "'s order");
                    }
                }
            } finally {
                for (final Party party : opened) {
                    party.close();
                }
            }
        }
    }

    private static void check(final Party owner, final Party stranger, final String id, final String pair)
            throws IOException {
        String orderA = owner.order(id + "A", "90");
        String orderB = owner.order(id + "B", "90");
        stranger.order(id + "M", "80");

        Answer cancel = stranger.cancel(id + "X1", id + "A");
        assertThat(cancel.text()).as("%s: a cancel", pair).isEqualTo("102=1 Unknown OrigClOrdID: " + id + "A");
        assertThat(cancel.orderId()).as("%s: nothing about the order", pair).isNotEqualTo(orderA);
        Answer replace = stranger.replace(id + "X2", id + "B");
        assertThat(replace.text()).as("%s: a replace", pair).isEqualTo("102=1 Unknown OrigClOrdID: " + id + "B");
        assertThat(replace.orderId()).as("%s: nothing about the order", pair).isNotEqualTo(orderB);

        assertThat(stranger.cancel(id + "A", id + "M").text()).as("%s: taking its ClOrdID", pair)
                .isEqualTo("102=6 Duplicate ClOrdID: " + id + "A");
        assertThat(stranger.cancel(id + "Y", id + "M").text()).as("%s: its own order is unchanged", pair)
                .isEqualTo("150=4");

        assertThat(owner.replace(id + "R", id + "A").text()).as("%s: the owner's replace", pair).isEqualTo("150=5");
        assertThat(owner.cancel(id + "C", id + "R").text()).as("%s: the owner's cancel", pair).isEqualTo("150=4");
        assertThat(owner.cancel(id + "D", id + "B").text()).as("%s: the owner's cancel", pair).isEqualTo("150=4");
        owner.order(id + "E", "90");
        assertThat(owner.cancel(id + "C", id + "E").text()).as("%s: its own ClOrdID again, as before", pair)
                .isEqualTo("150=4");
    }

    /// The answer to a request: `150=` of a report, or the code and text of a reject, and its `OrderID`.
    private record Answer(String text, String orderId) {
    }

    /// A participant, over any protocol.
    private interface Party extends AutoCloseable {

        /// Enters a buy of 10, and returns its `OrderID`.
        String order(String clOrdId, String price) throws IOException;

        Answer cancel(String clOrdId, String origClOrdId) throws IOException;

        /// Asks for 20 at 91.
        Answer replace(String clOrdId, String origClOrdId) throws IOException;

        @Override
        void close() throws IOException;
    }

    private static final class FixParty implements Party {
        private final RawFixClient client;

        FixParty(final int port, final String version, final String compId) throws IOException {
            client = new RawFixClient(port, version, compId, VENUE, 1);
            client.logon("141=Y|");
        }

        @Override
        public String order(final String clOrdId, final String price) throws IOException {
            client.send("D", "11=" + clOrdId + "|55=AAPL|54=1|60=" + now() + "|38=10|40=2|44=" + price + "|59=0|");
            return value(client.report(clOrdId, '0'), 37);
        }

        @Override
        public Answer cancel(final String clOrdId, final String origClOrdId) throws IOException {
            int from = client.received().size();
            client.send("F", "11=" + clOrdId + "|41=" + origClOrdId + "|55=AAPL|54=1|60=" + now() + "|38=10|");
            return answer(from, clOrdId);
        }

        @Override
        public Answer replace(final String clOrdId, final String origClOrdId) throws IOException {
            int from = client.received().size();
            client.send("G", "11=" + clOrdId + "|41=" + origClOrdId + "|55=AAPL|54=1|60=" + now()
                    + "|38=20|40=2|44=91|59=0|");
            return answer(from, clOrdId);
        }

        private Answer answer(final int from, final String clOrdId) {
            String m = client.await(r -> client.received().indexOf(r) >= from && value(r, 11).equals(clOrdId)
                    && (type(r).equals("9") || value(r, 150).matches("[45]")), "the answer to " + clOrdId);
            return new Answer(type(m).equals("9") ? "102=" + value(m, 102) + " " + value(m, 58)
                    : "150=" + value(m, 150), value(m, 37));
        }

        @Override
        public void close() throws IOException {
            client.close();
        }
    }

    private static final class FixpParty implements Party {
        private final FixpTestClient client;

        FixpParty(final int port, final String compId, final VenueClock clock) {
            client = new FixpTestClient("127.0.0.1", port, compId).clock(clock::nanos).connect();
            client.negotiateAndEstablish(TIMEOUT);
        }

        @Override
        public String order(final String clOrdId, final String price) {
            client.newOrder(FixpOrder.limit(clOrdId, "AAPL", '1', 10, price));
            return client.awaitExecutionReport(clOrdId, '0', TIMEOUT).require("orderId");
        }

        @Override
        public Answer cancel(final String clOrdId, final String origClOrdId) {
            int from = client.mark();
            client.cancel(clOrdId, origClOrdId, "AAPL", '1');
            return answer(from, clOrdId);
        }

        @Override
        public Answer replace(final String clOrdId, final String origClOrdId) {
            int from = client.mark();
            client.replace(FixpOrder.limit(clOrdId, "AAPL", '1', 20, "91").origClOrdId(origClOrdId));
            return answer(from, clOrdId);
        }

        private Answer answer(final int from, final String clOrdId) {
            FixpReceived m = client.awaitFrom(from, r -> r.isFor(clOrdId)
                    && (r.kind() == FixpReceived.Kind.ORDER_CANCEL_REJECT
                    || r.kind() == FixpReceived.Kind.EXECUTION_REPORT && "45".contains(r.require("execType"))),
                    TIMEOUT);
            return new Answer(m.kind() == FixpReceived.Kind.ORDER_CANCEL_REJECT
                    ? "102=" + m.get("cxlRejReason") + " " + m.get("text") : "150=" + m.get("execType"),
                    String.valueOf(m.get("orderId")));
        }

        @Override
        public void close() {
            client.close();
        }
    }

    private ConfigurableApplicationContext start(final int port) {
        List<String> args = new ArrayList<>(List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.order-entry.fixp.enabled=true",
                "--market.order-entry.fixp.port=0",
                "--market.order-entry.fixp.bind-host=127.0.0.1",
                "--market.persistence.enabled=true",
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.persistence.session-path=" + dir.resolve("sessions"),
                "--market.oe-fix.dialects.OWNERSP2=fix.5.0sp2.oe.standard",
                "--market.oe-fix.dialects.STRANGERSP2=fix.5.0sp2.oe.standard"));
        int i = 0;
        for (final String role : new String[] {"OWNER", "STRANGER"}) {
            for (final String protocol : PROTOCOLS) {
                String firm = "--market.firms[" + i + "].";
                args.addAll(List.of(firm + "name=Firm " + i, firm + "id=" + ++i, firm + "smp-enabled=false",
                        firm + "sessions[0].target-comp-id=" + role + protocol,
                        firm + "sessions[0].cancel-on-disconnect=false",
                        firm + "sessions[0].allowed-instruments=*",
                        protocol.equals("FIXP") ? firm + "sessions[0].protocol=FIXP"
                                : firm + "sessions[0].heartbeat-interval=30"));
            }
        }
        return new SpringApplicationBuilder(MarketApplication.class).bannerMode(Banner.Mode.OFF)
                .profiles("restart-test").web(WebApplicationType.NONE).run(args.toArray(new String[0]));
    }
}
