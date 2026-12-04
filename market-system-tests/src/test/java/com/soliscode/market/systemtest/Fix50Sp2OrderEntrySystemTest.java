/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.test.SharedPortAllocator;

import static com.soliscode.market.systemtest.RawFixClient.FIX44;
import static com.soliscode.market.systemtest.RawFixClient.FIXT;
import static com.soliscode.market.systemtest.RawFixClient.now;
import static com.soliscode.market.systemtest.RawFixClient.type;
import static com.soliscode.market.systemtest.RawFixClient.value;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0182 (Feature 040 §6.2): FIX 5.0 SP2 order entry, end to end. One participant is mapped to the SP2
/// dialect, and trades with one on the default, FIX 4.4. Every application message the SP2 client gets
/// is checked against the SP2 dictionary and its frame (`8=FIXT.1.1`, `1128=9`).
@Tag("system")
class Fix50Sp2OrderEntrySystemTest {

    private static final String VENUE = "RCMARKET";
    private static final String SP2 = "SP2CLIENT";
    private static final String OLD = "FIX44CLIENT";
    private static final String DIALECT = "fix.5.0sp2.oe.standard";

    @TempDir
    Path dir;

    @Test
    @DisplayName("an order's whole life on SP2, against a FIX 4.4 participant that is not affected")
    void anOrdersWholeLifeOnSp2() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port);
                RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1);
                RawFixClient old = new RawFixClient(port, FIX44, OLD, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            assertThat(sp2.logon("")).startsWith("8=FIXT.1.1|").contains("|1137=9|");
            assertThat(old.logon("")).startsWith("8=FIX.4.4|").doesNotContain("|1137=");

            // New, replaced, partly filled by FIX 4.4, filled.
            sp2.send("D", order("B1", '1', 10, "100"));
            assertThat(sp2.report("B1", '0')).contains("|39=0|").contains("|151=10|").contains("|54=1|");
            sp2.send("G", "11=B2|41=B1|55=AAPL|54=1|60=" + now() + "|40=2|38=20|44=101|59=0|");
            assertThat(sp2.report("B2", '5')).contains("|41=B1|").contains("|151=20|").contains("|44=101|");
            old.send("D", order("S1", '2', 5, "101"));
            assertThat(old.report("S1", 'F')).startsWith("8=FIX.4.4|").contains("|32=5|").doesNotContain("|1128=");
            assertThat(sp2.report("B2", 'F')).contains("|39=1|").contains("|32=5|").contains("|31=101|")
                    .contains("|14=5|").contains("|151=15|");
            old.send("D", order("S2", '2', 15, "101"));
            sp2.await(m -> type(m).equals("8") && value(m, 39).equals("2"), "the last fill");

            // Cancelled, and a cancel of an unknown order.
            sp2.send("D", order("B3", '1', 10, "90"));
            sp2.report("B3", '0');
            sp2.send("F", "11=C3|41=B3|55=AAPL|54=1|60=" + now() + "|38=10|");
            assertThat(sp2.report("C3", '4')).contains("|39=4|").contains("|41=B3|").contains("|151=0|");
            sp2.send("F", "11=C4|41=NOSUCH|55=AAPL|54=1|60=" + now() + "|38=10|");
            assertThat(sp2.await(m -> type(m).equals("9"), "the cancel reject")).contains("|11=C4|")
                    .contains("|41=NOSUCH|").doesNotContain("|54=");

            // Mass cancelled.
            sp2.send("D", order("B5", '1', 10, "90"));
            sp2.send("D", order("B6", '1', 10, "91"));
            sp2.report("B5", '0');
            sp2.report("B6", '0');
            sp2.send("q", "11=Q1|530=7|60=" + now() + "|");
            assertThat(sp2.await(m -> type(m).equals("r"), "the mass cancel report")).contains("|531=7|")
                    .contains("|533=2|").contains("|1369=");
            sp2.await(m -> value(m, 150).equals("4") && value(m, 41).equals("B5")
                    || value(m, 150).equals("4") && value(m, 11).equals("B5"), "B5's cancel");

            // Each one's open orders, with no Symbol given.
            sp2.send("D", order("B7", '1', 10, "90"));
            sp2.report("B7", '0');
            old.send("D", order("S7", '2', 10, "110"));
            old.report("S7", '0');
            sp2.send("AF", "584=ALL-SP2|585=7|");
            old.send("AF", "584=ALL-44|585=7|");
            sp2.settle();
            old.settle();
            assertThat(sp2.application()).filteredOn(m -> value(m, 584).equals("ALL-SP2")).singleElement().asString()
                    .contains("|11=B7|").contains("|150=I|").contains("|151=10|");
            assertThat(old.application()).filteredOn(m -> value(m, 584).equals("ALL-44")).singleElement().asString()
                    .contains("|11=S7|").contains("|150=I|").contains("|151=10|");

            assertThat(sp2.sp2Problems()).isEmpty();
            assertThat(old.received()).allMatch(m -> m.startsWith("8=FIX.4.4|") && !m.contains("|1128="));
            assertThat(sp2.isClosed() || old.isClosed()).as("a connection was closed").isFalse();
        }
    }

    @Test
    @DisplayName("what SP2 order entry refuses has the approved answers, and changes nothing")
    void whatSp2OrderEntryRefuses() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port);
                RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            sp2.logon("");

            refused(sp2, "R1", order("R1", '1', 10, "100") + "1300=SEG|", "11",
                    "Unsupported on FIX 5.0 SP2: MarketSegmentID (1300)");
            refused(sp2, "R2", order("R2", '1', 10, "100").replace("|40=2|", "|40=P|"), "11",
                    "Unsupported on FIX 5.0 SP2: OrdType (40) value P");
            refused(sp2, "R3", order("R3", '5', 10, "100"), "11", "Unsupported on FIX 5.0 SP2: Side (54) value 5");
            refused(sp2, "R4", order("R4", '1', 10, "1.2.3"), "99", "Invalid Price (44)");
            refused(sp2, "R5", order("R5", '1', 10, "100").replace("|38=10|", "|"), "99",
                    "Required field missing: OrderQty (38)");
            refused(sp2, "R6", order("R6", '1', 0, "100"), "99", "Invalid OrderQty (38)");
            assertThat(sp2.report("R3", '8')).as("the side sent").contains("|54=5|");
            refused(sp2, "R7", order("R7", '1', 10, "100").replace("|54=1|", "|54=12|"), "11",
                    "Unsupported on FIX 5.0 SP2: Side (54) value 12");
            assertThat(sp2.report("R7", '8')).as("not its first character").contains("|54=7|");

            // A replace and a mass cancel that are refused leave the order as it was.
            sp2.send("D", order("K1", '1', 10, "100"));
            sp2.report("K1", '0');
            sp2.send("G", "11=K2|41=K1|55=AAPL|54=1|60=" + now() + "|40=2|38=20|44=101|1300=SEG|");
            assertThat(sp2.await(m -> type(m).equals("9") && value(m, 11).equals("K2"), "the replace's refusal"))
                    .contains("|102=99|").contains("|39=0|").contains("|434=2|")
                    .contains("|58=Unsupported on FIX 5.0 SP2: MarketSegmentID (1300)|");
            sp2.send("q", "11=Q2|530=7|1300=SEG|60=" + now() + "|");
            assertThat(sp2.await(m -> type(m).equals("r"), "the mass cancel's refusal")).contains("|531=0|")
                    .contains("|532=99|").contains("|58=Unsupported on FIX 5.0 SP2: MarketSegmentID (1300)|");
            sp2.send("AF", "584=STATUS|585=7|");
            assertThat(sp2.await(m -> value(m, 584).equals("STATUS"), "the order's status")).contains("|11=K1|")
                    .contains("|39=0|").contains("|151=10|");

            // Another application version, on a message of the dialect and on one outside it.
            for (final String msgType : List.of("D", "x")) {
                int before = sp2.received().size();
                sp2.sendWithHeader(msgType, "1128=7|", msgType.equals("D") ? order("V1", '1', 10, "100")
                        : "320=L0|559=4|");
                sp2.settle();
                assertThat(sp2.received().subList(before, sp2.received().size()))
                        .filteredOn(m -> type(m).equals("3")).singleElement().asString()
                        .contains("|371=1128|").contains("|373=18|").contains("|58=Unsupported ApplVerID|");
            }
            sp2.sendWithHeader("D", "1128=9|", order("V2", '1', 10, "100"));
            sp2.report("V2", '0');

            // BE is answered only on a session with the throttle extension (T-0376). Discovery is written for SP2.
            sp2.send("BE", "923=U1|924=1|553=" + SP2 + "|");
            assertThat(sp2.await(m -> type(m).equals("j"), "BE's refusal")).contains("|372=BE|").contains("|380=3|");
            sp2.send("x", "320=L1|559=4|");
            assertThat(sp2.await(m -> type(m).equals("y"), "the security list")).contains("|320=L1|")
                    .contains("|1128=9|");
            sp2.send("c", "320=L2|321=0|55=AAPL|");
            assertThat(sp2.await(m -> type(m).equals("d"), "the security definition")).doesNotContain("|561=");

            sp2.settle();
            assertThat(sp2.sp2Problems()).isEmpty();
            assertThat(sp2.application()).noneMatch(m -> value(m, 11).equals("V1"));
        }
    }

    @Test
    @DisplayName("an order that names a counterparty or a stipulation the venue would not honour does not trade, "
            + "though it would without it")
    void whatTheVenueCannotHonourDoesNotTrade() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port);
                RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1);
                RawFixClient old = new RawFixClient(port, FIX44, OLD, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            sp2.logon("");
            old.logon("");
            old.send("D", order("S1", '2', 10, "100"));
            old.report("S1", '0');

            // OLD is a counterparty the order will not trade with (452=57).
            refused(sp2, "E1", order("E1", '1', 10, "100") + "453=1|448=" + OLD + "|447=D|452=57|", "11",
                    "Unsupported on FIX 5.0 SP2: PartyRole (452)");
            // It takes no less than 50, and only 10 are offered.
            refused(sp2, "E2", order("E2", '1', 50, "100") + "232=1|233=MINQTY|234=50|", "11",
                    "Unsupported on FIX 5.0 SP2: StipulationType (233)");
            sp2.settle();
            old.settle();
            assertThat(sp2.application()).noneMatch(m -> value(m, 150).equals("F"));
            assertThat(old.application()).noneMatch(m -> value(m, 150).equals("F"));

            sp2.send("D", order("E3", '1', 10, "100"));
            assertThat(sp2.report("E3", 'F')).as("the same order without them").contains("|32=10|");
            old.report("S1", 'F');
        }
    }

    @Test
    @DisplayName("a mass cancel with a bad type that is queued and released, expired, or rejected on arrival has the "
            + "approved answer, and cancels nothing on either side")
    void aThrottledMassCancelWithABadType() throws Exception {
        String[][] bad = {{"", "5", "Required field missing: MassCancelRequestType (530)"},
            {"530=17|", "0", "Invalid MassCancelRequestType (530)"},
            {"530=7|530=7|", "0", "Repeated field: MassCancelRequestType (530)"}};
        String[][] modes = {{"QUEUE", "10000"}, {"QUEUE", "50"}, {"REJECT", "10000"}};
        for (int mode = 0; mode < modes.length; mode++) {
            boolean released = mode == 0;
            for (int i = 0; i < bad.length; i++) {
                String id = "T" + mode + i;
                int port = SharedPortAllocator.allocate();
                try (ConfigurableApplicationContext venue = start(port, "--market.rate-limit.enabled=true",
                        "--market.rate-limit.weights.mass-cancel=1.0", "--market.rate-limit.session.capacity=2",
                        "--market.rate-limit.session.refill-per-second=1",
                        "--market.rate-limit.session.action=" + modes[mode][0],
                        "--market.rate-limit.session.queue.max-wait-millis=" + modes[mode][1]);
                        RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1)) {
                    venue.getBean(MarketStateManager.class).open();
                    sp2.logon("141=Y|");
                    sp2.send("D", order(id + "B", '1', 10, "90")); // the bucket's two tokens
                    sp2.send("D", order(id + "S", '2', 10, "110"));
                    sp2.send("q", "11=" + id + "Q|" + bad[i][0] + "60=" + now() + "|");
                    sp2.settle();
                    if (released) {
                        assertThat(sp2.application()).as("%s: queued", id)
                                .noneMatch(m -> type(m).matches("[jr]"));
                    }
                    assertThat(sp2.await(m -> type(m).matches("[jr]"), "the answer to " + id)).as(id)
                            .contains("|35=j|").contains("|372=q|").contains("|379=" + id + "Q|")
                            .contains("|380=" + (released ? bad[i][1] : "4") + "|")
                            .contains("|58=" + (released ? bad[i][2] + "|" : "Rate limit exceeded"));
                    sp2.report(id + "B", '0');
                    sp2.report(id + "S", '0');
                    sp2.send("AF", "584=" + id + "|585=7|");
                    sp2.settle();
                    assertThat(sp2.application().stream().filter(m -> value(m, 584).equals(id))
                            .map(m -> value(m, 11)).filter(o -> o.startsWith(id))).as("%s: still open", id)
                            .containsExactlyInAnyOrder(id + "B", id + "S");
                    assertThat(sp2.application()).noneMatch(m -> value(m, 150).equals("4"));
                    assertThat(sp2.sp2Problems()).isEmpty();
                }
            }
        }
    }

    @Test
    @DisplayName("each OrdType with each TimeInForce, in a phase that takes it, has its type in the venue and is "
            + "reported as sent, or is refused")
    void eachOrdTypeWithEachTimeInForce() throws Exception {
        String stopNow = "103=11 Stop orders may not be IOC or FOK";
        String notAnAuctions = "103=11 Incoherent OrdType/TIF combination";
        // By TimeInForce, for OrdType 1, 2, 3 and 4: the type in the venue, of one reported as sent, or the reject.
        Map<Character, List<String>> expected = Map.of(
                '0', List.of("MARKET", "LIMIT", "STOP", "STOP_LIMIT"),
                '1', List.of("MARKET", "LIMIT", "STOP", "STOP_LIMIT"),
                '3', List.of("MARKET", "IOC", stopNow, stopNow),
                '4', List.of("MARKET", "FOK", stopNow, stopNow),
                '6', List.of("MARKET", "LIMIT", "STOP", "STOP_LIMIT"),
                '2', List.of("MOO", "LOO", notAnAuctions, notAnAuctions),
                '7', List.of("MOC", "LOC", notAnAuctions, notAnAuctions));
        Path base = dir;
        int checked = 0;
        for (final String tifs : List.of("01346", "2", "7")) {
            dir = Files.createDirectory(base.resolve("tifs" + tifs));
            int port = SharedPortAllocator.allocate();
            try (ConfigurableApplicationContext venue = start(port);
                    RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1);
                    RawFixClient old = new RawFixClient(port, FIX44, OLD, VENUE, 1)) {
                venue.getBean(MarketStateManager.class).open();
                OrderContextStore orders = venue.getBean(OrderContextStore.class);
                sp2.logon("");
                old.logon("");
                old.send("D", order("BID", '1', 1000, "80").replace("|59=0|", "|59=1|")); // a market order's price
                old.report("BID", '0');
                old.send("D", order("ASK", '2', 1000, "100").replace("|59=0|", "|59=1|"));
                old.report("ASK", '0');
                TradingScheduler scheduler = venue.getBean(TradingScheduler.class);
                if (tifs.equals("7")) {
                    scheduler.transition(1, TradingState.PRE_CLOSE, AuctionSubPhase.NONE);
                } else if (tifs.equals("2")) {
                    scheduler.transition(1, TradingState.CLOSED, AuctionSubPhase.NONE);
                    scheduler.transition(1, TradingState.PRE_OPEN, AuctionSubPhase.NONE);
                }
                LockSupport.parkNanos(1_000_000_000L); // the session layer hears of the phase
                for (final char tif : tifs.toCharArray()) {
                    for (int type = 1; type <= 4; type++) {
                        String id = "M" + type + tif;
                        sp2.send("D", "11=" + id + "|55=AAPL|54=1|60=" + now() + "|38=10|40=" + type + "|59=" + tif
                                + "|" + (type == 2 || type == 4 ? "44=" + (tif == '3' || tif == '4' ? "100|" : "90|")
                                : "") + (type > 2 ? "99=200|" : "") + (tif == '6' ? "432=20991231|" : ""));
                        String first = sp2.await(m -> type(m).equals("8") && value(m, 11).equals(id), id);
                        String outcome = value(first, 150).equals("8")
                                ? "103=" + value(first, 103) + " " + value(first, 58)
                                : typeOf(Objects.requireNonNull(orders.get(Long.parseLong(value(first, 37))))
                                        .orderType());
                        assertThat(outcome).as(id).isEqualTo(expected.get(tif).get(type - 1));
                        if (!value(first, 150).equals("8")) {
                            assertThat(first).as("%s is accepted, as sent", id).contains("|150=0|")
                                    .contains("|40=" + type + "|").contains("|59=" + tif + "|");
                        }
                        checked++;
                    }
                }
                sp2.settle();
                assertThat(sp2.sp2Problems()).isEmpty();
            }
        }
        assertThat(checked).isEqualTo(28);
    }

    private static String typeOf(final int internal) {
        return Arrays.stream(OrderType.values()).filter(t -> t.wireValue() == internal).findFirst().orElseThrow()
                .name();
    }

    @Test
    @DisplayName("a refused replace of a part-filled, suspended or closed order has its id and status, and changes "
            + "nothing")
    void aRefusedReplaceInEachState() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port);
                RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1);
                RawFixClient old = new RawFixClient(port, FIX44, OLD, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            sp2.logon("");
            old.logon("");
            sp2.send("D", order("PART", '1', 10, "100"));
            String part = value(sp2.report("PART", '0'), 37);
            old.send("D", order("S1", '2', 4, "100"));
            sp2.report("PART", 'F');
            sp2.send("D", order("HELD", '1', 10, "90") + "18=S|");
            sp2.settle();
            sp2.send("AF", "584=HELD|585=7|"); // a suspended order is not acknowledged yet (#496)
            String suspended = sp2.await(m -> value(m, 584).equals("HELD") && value(m, 11).equals("HELD"), "HELD");
            assertThat(suspended).contains("|39=9|");
            String held = value(suspended, 37);
            sp2.send("D", order("DONE", '1', 10, "90"));
            String done = value(sp2.report("DONE", '0'), 37);
            sp2.send("F", "11=GONE|41=DONE|55=AAPL|54=1|60=" + now() + "|38=10|");
            sp2.report("GONE", '4');
            String before = statuses(sp2, "BEFORE");

            String refusal = "Unsupported on FIX 5.0 SP2: MarketSegmentID (1300)";
            refusedReplace(sp2, "RP", "PART", part, "1", "99", refusal);
            refusedReplace(sp2, "RH", "HELD", held, "9", "99", "Cannot replace suspended order");
            refusedReplace(sp2, "RD", "GONE", done, "4", "0", "Order already terminal");

            assertThat(statuses(sp2, "AFTER")).as("each order is as it was").isEqualTo(before);
            assertThat(before).contains("PART ").contains("HELD ").doesNotContain("GONE ");
            sp2.send("F", "11=CP|41=PART|55=AAPL|54=1|60=" + now() + "|38=10|");
            assertThat(sp2.report("CP", '4')).as("by its own ClOrdID").contains("|41=PART|").contains("|14=4|");
            sp2.settle();
            assertThat(sp2.sp2Problems()).isEmpty();
        }
    }

    private static void refusedReplace(final RawFixClient client, final String clOrdId, final String origClOrdId,
            final String orderId, final String status, final String reason, final String text) throws IOException {
        client.send("G", "11=" + clOrdId + "|41=" + origClOrdId + "|55=AAPL|54=1|60=" + now()
                + "|40=2|38=20|44=91|1300=SEG|");
        assertThat(client.await(m -> type(m).equals("9") && value(m, 11).equals(clOrdId), clOrdId)).as(origClOrdId)
                .contains("|37=" + orderId + "|").contains("|41=" + origClOrdId + "|").contains("|39=" + status + "|")
                .contains("|102=" + reason + "|").contains("|434=2|").contains("|58=" + text + "|");
    }

    /// The client's open orders, each with its terms and status.
    private static String statuses(final RawFixClient client, final String id) throws IOException {
        client.send("AF", "584=" + id + "|585=7|");
        client.settle();
        return client.application().stream().filter(m -> value(m, 584).equals(id))
                .map(m -> value(m, 11) + " 37=" + value(m, 37) + " 39=" + value(m, 39) + " 38=" + value(m, 38) + " 40="
                        + value(m, 40) + " 44=" + value(m, 44) + " 14=" + value(m, 14) + " 151=" + value(m, 151))
                .sorted().toList().toString();
    }

    @Test
    @DisplayName("an order-entry participant is refused at the drop-copy port with no Logout, whatever the default and "
            + "whoever else is logged on, and a drop-copy one is accepted there")
    void orderEntryIsRefusedAtTheDropCopyPort() throws Exception {
        Path base = dir;
        for (final String dialect : new String[] {DIALECT, "fix.4.4.oe.standard"}) {
            dir = Files.createDirectory(base.resolve(dialect));
            int port = SharedPortAllocator.allocate();
            int dropCopyPort = SharedPortAllocator.allocate();
            try (ConfigurableApplicationContext venue = start(port, "--market.drop-copy.enabled=true",
                    "--market.drop-copy.port=" + dropCopyPort,
                    "--market.drop-copy.store-path=" + dir.resolve("drop-copy"),
                    "--market.oe-fix.default-dialect=" + dialect,
                    "--market.firms[0].sessions[1].target-comp-id=COPY",
                    "--market.firms[0].sessions[1].session-type=DROP_COPY",
                    "--market.firms[0].sessions[1].allowed-instruments=*")) {
                venue.getBean(MarketStateManager.class).open();
                assertRefusedSilently(dropCopyPort);
                try (RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1)) {
                    sp2.logon("");
                    sp2.settle();
                    assertRefusedSilently(dropCopyPort); // the first session of each engine has the same id
                    try (RawFixClient copy = new RawFixClient(dropCopyPort, FIX44, "COPY", VENUE, 1)) {
                        assertThat(copy.logon("")).startsWith("8=FIX.4.4|");
                        copy.settle();
                        copy.send("D", order("NO", '1', 10, "90"));
                        assertThat(copy.await(m -> type(m).equals("j"), "the refusal")).startsWith("8=FIX.4.4|")
                                .contains("|372=D|");
                    }
                    sp2.send("D", order("OK" + dialect.length(), '1', 10, "90"));
                    assertThat(sp2.report("OK" + dialect.length(), '0')).startsWith("8=FIXT.1.1|");
                }
                assertThat(venue.getBean(OrderContextStore.class).countNonTerminal(0, OLD)).isZero();
            }
        }
    }

    private static void assertRefusedSilently(final int port) throws IOException {
        try (RawFixClient client = new RawFixClient(port, FIX44, OLD, VENUE, 1)) {
            client.send("A", "98=0|108=30|");
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!client.isClosed() && System.nanoTime() < deadline) {
                LockSupport.parkNanos(1_000_000L);
            }
            assertThat(client.received()).as("no Logon and no Logout").isEmpty();
            assertThat(client.isClosed()).isTrue();
        }
    }

    @Test
    @DisplayName("a Logon of the wrong version, or with a wrong or missing 1137, is refused in its own version")
    void aWrongLogonIsRefused() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port)) {
            assertThat(venue.isActive()).isTrue();
            assertRefused(port, FIXT, SP2, "1137=8|", "APPLVERID_MISMATCH: expected=9 received=8");
            assertRefused(port, FIXT, SP2, "", "APPLVERID_MISMATCH: expected=9 received=<absent>");
            assertRefused(port, FIX44, SP2, "", "BEGINSTRING_MISMATCH: expected=FIXT.1.1 received=FIX.4.4");
            assertRefused(port, FIXT, OLD, "1137=9|", "BEGINSTRING_MISMATCH: expected=FIX.4.4 received=FIXT.1.1");
            try (RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1)) {
                assertThat(sp2.logon("")).contains("|1137=9|");
            }
        }
    }

    @Test
    @DisplayName("after a restart and a reconnect, AF and a mass cancel reach all of a participant's own orders and "
            + "nobody else's, on SP2 and FIX 4.4")
    void aMassCancelAndAnOrderStatusReachOnlyTheirOwnersOrders() throws Exception {
        String[][] participants = {{FIXT, SP2, FIX44, OLD}, {FIX44, OLD, FIXT, SP2}};
        String[] scopes = {"530=1|55=AAPL|", "530=7|"};
        for (int round = 0; round < 4; round++) {
            String[] p = participants[round % 2];
            String scope = scopes[round / 2];
            String mine = "M" + round;
            String theirs = "T" + round;
            int port = SharedPortAllocator.allocate();
            try (ConfigurableApplicationContext venue = start(port);
                    RawFixClient owner = new RawFixClient(port, p[0], p[1], VENUE, 1);
                    RawFixClient other = new RawFixClient(port, p[2], p[3], VENUE, 1)) {
                venue.getBean(MarketStateManager.class).open();
                owner.logon("141=Y|"); // the first session number
                owner.send("D", goodTillCancel(theirs));
                owner.report(theirs, '0');
                other.logon("141=Y|");
                other.send("D", goodTillCancel(mine + "A"));
                other.report(mine + "A", '0');
                owner.logout();
                other.logout();
            }

            int restarted = SharedPortAllocator.allocate();
            try (ConfigurableApplicationContext venue = start(restarted)) {
                venue.getBean(MarketStateManager.class).open();
                try (RawFixClient first = new RawFixClient(restarted, p[2], p[3], VENUE, 1)) {
                    first.logon("141=Y|"); // now has the number the owner's order was saved with
                    first.send("D", goodTillCancel(mine + "B"));
                    first.report(mine + "B", '0');
                    first.logout();
                }
                try (RawFixClient owner = new RawFixClient(restarted, p[0], p[1], VENUE, 1);
                        RawFixClient again = new RawFixClient(restarted, p[2], p[3], VENUE, 1)) {
                    again.logon("141=Y|");
                    owner.logon("141=Y|");
                    for (final String symbol : List.of("", "55=AAPL|")) {
                        assertThat(statuses(again, "ST" + symbol.length(), symbol)).as("%s %s", p[3], symbol)
                                .containsExactlyInAnyOrder(mine + "A", mine + "B");
                        assertThat(statuses(owner, "ST" + symbol.length(), symbol)).as("%s %s", p[1], symbol)
                                .containsExactly(theirs);
                    }
                    again.send("q", "11=Q" + round + "|" + scope + "60=" + now() + "|");
                    assertThat(again.await(m -> type(m).equals("r"), "the mass cancel report"))
                            .as("%s by %s", scope, p[3]).contains("|533=2|");
                    owner.settle();
                    assertThat(statuses(owner, "AFTER", "")).as("%s's order is untouched", p[1])
                            .containsExactly(theirs);
                    owner.send("F", "11=F" + round + "|41=" + theirs + "|55=AAPL|54=1|60=" + now() + "|38=10|");
                    owner.report("F" + round, '4');
                    again.settle();
                }
            }
        }
    }

    private static List<String> statuses(final RawFixClient client, final String id, final String symbol)
            throws IOException {
        client.send("AF", "584=" + id + "|585=7|" + symbol);
        client.settle();
        return client.application().stream().filter(m -> value(m, 584).equals(id)).map(m -> value(m, 11)).toList();
    }

    private static String goodTillCancel(final String clOrdId) {
        return order(clOrdId, '1', 10, "90").replace("|59=0|", "|59=1|");
    }

    private static void refused(final RawFixClient client, final String clOrdId, final String order,
            final String reason, final String text) throws IOException {
        client.send("D", order);
        assertThat(client.report(clOrdId, '8')).contains("|39=8|").contains("|103=" + reason + "|")
                .contains("|58=" + text + "|");
    }

    private static void assertRefused(final int port, final String version, final String compId,
            final String fields, final String text) throws IOException {
        try (RawFixClient client = new RawFixClient(port, version, compId, VENUE, 1)) {
            client.send("A", "98=0|108=30|" + fields);
            assertThat(client.await(m -> type(m).equals("5"), "the refusal")).startsWith("8=" + version + "|")
                    .contains("|58=" + text + "|");
            assertThat(client.received()).noneMatch(m -> type(m).equals("A"));
        }
    }

    private static String order(final String clOrdId, final char side, final int quantity, final String price) {
        return "11=" + clOrdId + "|55=AAPL|54=" + side + "|60=" + now() + "|38=" + quantity + "|40=2|44=" + price
                + "|59=0|";
    }

    private ConfigurableApplicationContext start(final int port, final String... settings) {
        List<String> args = new ArrayList<>(List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.enabled=true",
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.oe-fix.dialects." + SP2 + "=" + DIALECT));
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
