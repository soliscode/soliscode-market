/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Path;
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

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;

import static com.soliscode.market.systemtest.RawFixClient.FIX44;
import static com.soliscode.market.systemtest.RawFixClient.FIXT;
import static com.soliscode.market.systemtest.RawFixClient.now;
import static com.soliscode.market.systemtest.RawFixClient.type;
import static com.soliscode.market.systemtest.RawFixClient.value;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0487 (Feature 040 §6.3, Rules MC-1 to MC-6), over the wire on FIX 4.4 and FIX 5.0 SP2: a mass
/// cancel cancels only the orders that match its type, side and instrument, recovered ones included,
/// and each one that is refused has one answer and cancels nothing. FIXP's is in
/// [FixpOrderEntrySystemTest].
@Tag("system")
class MassCancelScopeSystemTest {

    private static final String VENUE = "RCMARKET";
    private static final String SP2 = "SP2CLIENT";
    private static final String OLD = "FIX44CLIENT";

    /// The length of the letter that says whose an order is ([#owned]).
    private static final int OWNER = 1;

    @TempDir
    Path dir;

    @Test
    @DisplayName("a side and an instrument, alone and together, leave every other order open, after a restart too")
    void onlyTheOrdersThatMatchAreCancelled() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port);
                RawFixClient old = new RawFixClient(port, FIX44, OLD, VENUE, 1);
                RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            for (final RawFixClient client : List.of(old, sp2)) {
                client.logon("141=Y|");
                enter(client, "R");
                client.logout();
            }
        }
        int restarted = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(restarted);
                RawFixClient sp2 = new RawFixClient(restarted, FIXT, SP2, VENUE, 1);
                RawFixClient old = new RawFixClient(restarted, FIX44, OLD, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            sp2.logon("141=Y|");
            old.logon("141=Y|");
            enter(sp2, "N");
            enter(old, "N");
            String[] all = {"RBA", "RSA", "RBM", "RSM", "NBA", "NSA", "NBM", "NSM"};
            assertThat(open(old, "OLD0")).containsExactlyInAnyOrder(all);

            for (final RawFixClient client : List.of(old, sp2)) {
                cancelled(client, "Q1", "530=1|55=AAPL|54=1|", "1", "RBA", "NBA");
                assertThat(open(client, "S1")).containsExactlyInAnyOrder("RSA", "RBM", "RSM", "NSA", "NBM", "NSM");
                cancelled(client, "Q2", "530=7|54=2|55=MSFT|", "7", "RSM", "NSM");
                assertThat(open(client, "S2")).containsExactlyInAnyOrder("RSA", "RBM", "NSA", "NBM");
                cancelled(client, "Q3", "530=7|54=1|", "7", "RBM", "NBM");
                assertThat(open(client, "S3")).containsExactlyInAnyOrder("RSA", "NSA");
                cancelled(client, "Q4", "530=7|54=1|", "7");
                cancelled(client, "Q5", "530=7|55=MSFT|", "7");
                assertThat(open(client, "S5")).containsExactlyInAnyOrder("RSA", "NSA");
                if (client.equals(old)) {
                    assertThat(open(sp2, "SP2")).as("the other participant's").containsExactlyInAnyOrder(all);
                }
            }
            for (final RawFixClient client : List.of(old, sp2)) {
                cancelled(client, "Q6", "530=7|", "7", "RSA", "NSA");
                assertThat(open(client, "S6")).isEmpty();
            }
            assertThat(sp2.sp2Problems()).isEmpty();
        }
    }

    @Test
    @DisplayName("each request that is refused has one answer and cancels nothing, with either answer to an unknown "
            + "instrument")
    void eachRefusalIsAnsweredOnce() throws Exception {
        for (final boolean accept : new boolean[] {false, true}) {
            int port = SharedPortAllocator.allocate();
            String[] setting = accept ? new String[] {"--market.session.mass-cancel.unknown-instrument=ACCEPT"}
                    : new String[0];
            try (ConfigurableApplicationContext venue = start(port, setting);
                    RawFixClient old = new RawFixClient(port, FIX44, OLD, VENUE, 1);
                    RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1)) {
                venue.getBean(MarketStateManager.class).open();
                for (final RawFixClient client : List.of(old, sp2)) {
                    client.logon("141=Y|");
                    String prefix = accept ? "A" : "J";
                    enter(client, prefix);
                    List<String> before = open(client, "BEFORE");
                    assertThat(before).hasSize(accept ? 8 : 4);
                    refusals(client, accept);
                    if (client.equals(old)) {
                        answered(client, "F1", "530=7|junk|55=AAPL|54=1|", "r", "|531=0|", "|532=99|",
                                "|58=Malformed field|");
                    }
                    assertThat(open(client, "AFTER")).as("nothing was cancelled")
                            .containsExactlyInAnyOrderElementsOf(before);
                    assertThat(client.isClosed()).isFalse();
                    client.logout();
                }
                assertThat(sp2.sp2Problems()).isEmpty();
            }
        }
    }

    private static void refusals(final RawFixClient client, final boolean accept) throws IOException {
        for (final String type : List.of("1", "7")) {
            String scope = "530=" + type + "|";
            if (accept) {
                answered(client, "U" + type, scope + "55=ZZZZ|", "r", "|531=" + type + "|", "|533=0|", "|55=ZZZZ|");
            } else {
                answered(client, "U" + type, scope + "55=ZZZZ|", "r", "|531=0|", "|532=1|",
                        "|58=Unknown symbol: ZZZZ|");
            }
            // it names AAPL, whose orders are open: rejected with either setting
            answered(client, "C" + type, scope + "55=AAPL|48=NOSUCH|22=1|", "r", "|531=0|", "|532=1|");
            answered(client, "B" + type, scope + "22=1|", "r", "|531=0|", "|532=99|",
                    "|58=SecurityIDSource requires SecurityID|");
            answered(client, "S" + type, scope + "55=AAPL|54=5|", "r", "|531=0|", "|532=99|", "Side (54) value 5|");
            answered(client, "L" + type, scope + "55=AAPL|54=" + "1".repeat(7800) + "|", "r", "|531=0|", "|532=99|",
                    "|58=Invalid Side (54)|");
            answered(client, "T" + type, scope + "55=AAPL|336=1|", "r", "|531=0|", "|532=99|",
                    "TradingSessionID (336)|");
            answered(client, "N" + type, scope + "55=AAPL|311=X|", "r", "|531=0|", "|532=99|",
                    "UnderlyingSymbol (311)|");
        }
        answered(client, "D7", "530=7|55=AAPL|107=X|", "r", "|531=0|", "|532=99|", "SecurityDesc (107)|");
        answered(client, "I1", "530=1|", "r", "|531=0|", "|532=99|",
                "|58=MassCancelRequestType (530) 1 requires Symbol (55) or SecurityID (48)|");
        answered(client, "I5", "530=5|55=AAPL|", "r", "|531=0|", "|532=0|", "MassCancelRequestType (530) value 5|");
        answered(client, "M1", "530=75|", "j", "|380=0|", "|58=Invalid MassCancelRequestType (530)|");
        answered(client, "M2", "55=AAPL|", "j", "|380=5|",
                "|58=Required field missing: MassCancelRequestType (530)|");
    }

    /// Sends a mass cancel, and checks that it has this one answer.
    private static void answered(final RawFixClient client, final String id, final String fields, final String type,
            final String... expected) throws IOException {
        client.send("q", "11=" + id + "|" + fields + "60=" + now() + "|");
        int idTag = type.equals("j") ? 379 : 11;
        String answer = client.await(m -> type(m).equals(type) && value(m, idTag).equals(id), fields + "'s answer");
        assertThat(answer).as(fields).contains(expected);
        client.settle();
        assertThat(client.application()).as("one answer to %s", id)
                .filteredOn(m -> value(m, 11).equals(id) || value(m, 379).equals(id)).hasSize(1);
    }

    /// Sends a mass cancel that is accepted, and waits until each of `orders`, and no other, is
    /// cancelled.
    private static void cancelled(final RawFixClient client, final String id, final String fields,
            final String response, final String... orders) throws IOException {
        answered(client, id, fields, "r", "|531=" + response + "|", "|533=" + orders.length + "|");
        for (final String order : orders) {
            client.await(m -> type(m).equals("8") && value(m, 150).equals("4")
                    && value(m, 11).equals(owned(client, order)), order + "'s cancel");
        }
    }

    /// Enters a buy and a sell, good till cancelled, in each instrument. None of them can trade.
    private static void enter(final RawFixClient client, final String prefix) throws IOException {
        for (final String symbol : List.of("AAPL", "MSFT")) {
            for (final char side : new char[] {'1', '2'}) {
                String id = prefix + (side == '1' ? "B" : "S") + symbol.charAt(0);
                client.send("D", "11=" + owned(client, id) + "|55=" + symbol + "|54=" + side + "|60=" + now()
                        + "|38=10|40=2|44=" + (side == '1' ? "90" : "110") + "|59=1|");
                client.report(owned(client, id), '0');
            }
        }
    }

    /// The ids of the client's open orders.
    private static List<String> open(final RawFixClient client, final String id) throws IOException {
        client.send("AF", "584=" + id + "|585=7|");
        client.settle();
        return client.application().stream().filter(m -> value(m, 584).equals(id))
                .map(m -> value(m, 11).substring(OWNER)).toList();
    }

    /// An order's ClOrdID: all participants share one list of them (#500), so each has its own first
    /// letter.
    private static String owned(final RawFixClient client, final String id) {
        return (client.received().getFirst().startsWith("8=" + FIXT + "|") ? "P" : "O") + id;
    }

    private ConfigurableApplicationContext start(final int port, final String... settings) {
        List<String> args = new ArrayList<>(List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.enabled=true",
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.oe-fix.dialects." + SP2 + "=fix.5.0sp2.oe.standard"));
        String[] symbols = {"AAPL", "MSFT"};
        for (int i = 0; i < symbols.length; i++) {
            String instrument = "--market.instruments[" + i + "].";
            args.addAll(List.of(instrument + "id=" + (i + 1), instrument + "symbol=" + symbols[i],
                    instrument + "tick=1", instrument + "lowest-price=0.0001", instrument + "highest-price=1000",
                    instrument + "min-qty=1", instrument + "max-qty=10000000", instrument + "lot-size=1",
                    instrument + "shard=0"));
        }
        String[] clients = {SP2, OLD};
        for (int i = 0; i < clients.length; i++) {
            String firm = "--market.firms[" + i + "].";
            args.addAll(List.of(firm + "name=Firm " + i, firm + "id=" + (i + 1), firm + "smp-enabled=false",
                    firm + "sessions[0].target-comp-id=" + clients[i],
                    firm + "sessions[0].heartbeat-interval=30",
                    firm + "sessions[0].cancel-on-disconnect=false",
                    firm + "sessions[0].allowed-instruments=*"));
        }
        args.addAll(List.of(settings));
        return new SpringApplicationBuilder(MarketApplication.class).bannerMode(Banner.Mode.OFF)
                .profiles("restart-test").web(WebApplicationType.NONE).run(args.toArray(new String[0]));
    }
}
