/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;

import static com.soliscode.market.systemtest.RawFixClient.FIX44;
import static com.soliscode.market.systemtest.RawFixClient.FIXT;
import static com.soliscode.market.systemtest.RawFixClient.now;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0485 (Feature 040 §6.6, Rule TS-1): the `NoTradingSessions (386)` group over the wire, under the default
/// entry policy (`STRICT`). In continuous trading an order for the closing auction (625=4) is refused, as an
/// at-the-close order is. In the closing auction's collection an SP2 buy and a FIX 4.4 sell, each with 625=4,
/// rest without trading though they cross, report the dialect's at-the-close value (`59=7` on SP2, `59=5` on
/// FIX 4.4), and trade at the uncross. In the opening auction two orders with 625=2 trade at the uncross,
/// reported `59=2`. A session other than 1, the sub-session 3 and two entries are refused.
@Tag("system")
class TradingSessionSystemTest {

    private static final String VENUE = "RCMARKET";
    private static final String SP2 = "SP2CLIENT";
    private static final String OLD = "FIX44CLIENT";
    private static final int AAPL = 1;

    @TempDir
    Path dir;

    @Test
    @DisplayName("625=4 and 625=2 trade only in their auctions, and the other values and shapes are refused")
    void ordersTradeOnlyInTheirAuctions() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port);
                RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1);
                RawFixClient old = new RawFixClient(port, FIX44, OLD, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            TradingScheduler scheduler = venue.getBean(TradingScheduler.class);
            sp2.logon("");
            old.logon("");

            // Continuous trading: an order for the closing auction is refused, and so are the other values.
            refused(sp2, "C1", order("C1", '1') + "386=1|625=4|",
                    "Auction TIF not valid in current trading phase");
            refused(old, "C2", order("C2", '1') + "386=1|336=1|625=4|",
                    "Auction TIF not valid in current trading phase");
            refused(sp2, "R1", order("R1", '1') + "386=1|336=2|",
                    "Unsupported TradingSessionID (336) value 2; the venue's session is 1");
            refused(old, "R2", order("R2", '1') + "386=1|625=3|",
                    "Unsupported TradingSessionSubID (625) value 3");
            refused(sp2, "R3", order("R3", '1') + "386=2|336=1|625=4|336=1|625=2|",
                    "One trading session entry is supported");
            refused(old, "R4", order("R4", '1') + "386=2|336=1|336=1|", "One trading session entry is supported");

            // The closing auction: orders that cross wait for the uncross, and trade there.
            scheduler.triggerClosingAuctionCollecting(AAPL);
            pause(300);
            sp2.send("D", order("B1", '1') + "386=1|625=4|");
            assertThat(sp2.report("B1", '0')).contains("|59=7|").doesNotContain("|336=").doesNotContain("|625=");
            old.send("D", order("S1", '2') + "386=1|336=1|625=4|");
            assertThat(old.report("S1", '0')).contains("|59=5|").doesNotContain("|625=");
            int sp2Before = unfilled(sp2, "B1");
            int oldBefore = unfilled(old, "S1");
            scheduler.triggerClosingAuctionUncrossing(AAPL);
            assertThat(fill(sp2, "B1", sp2Before)).contains("|32=10|").contains("|39=2|");
            assertThat(fill(old, "S1", oldBefore)).contains("|32=10|").contains("|39=2|");

            // The opening auction: orders for it trade at its uncross.
            scheduler.transition(AAPL, TradingState.CLOSED, AuctionSubPhase.NONE);
            pause(100);
            scheduler.transition(AAPL, TradingState.PRE_OPEN, AuctionSubPhase.NONE);
            pause(100);
            scheduler.triggerOpeningAuctionCollecting(AAPL);
            pause(300);
            sp2.send("D", order("B2", '1') + "386=1|336=1|625=2|");
            assertThat(sp2.report("B2", '0')).contains("|59=2|");
            old.send("D", order("S2", '2') + "386=1|625=2|");
            assertThat(old.report("S2", '0')).contains("|59=2|");
            sp2Before = unfilled(sp2, "B2");
            oldBefore = unfilled(old, "S2");
            scheduler.triggerOpeningAuctionUncrossing(AAPL);
            assertThat(fill(sp2, "B2", sp2Before)).contains("|32=10|");
            assertThat(fill(old, "S2", oldBefore)).contains("|32=10|");

            assertThat(sp2.sp2Problems()).isEmpty();
            assertThat(old.received()).allMatch(m -> m.startsWith("8=FIX.4.4|") && !m.contains("|1128="));
        }
    }

    /// Checks, after both crossing orders are acknowledged and long enough for any fill on entry to arrive,
    /// that the order has no fill before the uncross.
    ///
    /// @return how many messages the client had then
    private static int unfilled(final RawFixClient client, final String clOrdId) {
        pause(500);
        List<String> received = client.received();
        assertThat(received).as("%s has no fill before the uncross", clOrdId).noneMatch(m -> isFill(m, clOrdId));
        return received.size();
    }

    /// The order's fill, which must come after the messages the client had before the uncross.
    private static String fill(final RawFixClient client, final String clOrdId, final int before) {
        client.report(clOrdId, 'F');
        List<String> received = client.received();
        int at = -1;
        for (int i = 0; i < received.size(); i++) {
            if (isFill(received.get(i), clOrdId)) {
                at = i;
                break;
            }
        }
        assertThat(at).as("%s filled at the uncross, not before", clOrdId).isGreaterThanOrEqualTo(before);
        return received.get(at);
    }

    private static boolean isFill(final String message, final String clOrdId) {
        return message.contains("|35=8|") && message.contains("|11=" + clOrdId + "|") && message.contains("|150=F|");
    }

    private static void refused(final RawFixClient client, final String clOrdId, final String order,
            final String text) throws Exception {
        client.send("D", order);
        assertThat(client.report(clOrdId, '8')).contains("|39=8|").contains("|58=" + text);
    }

    private static String order(final String clOrdId, final char side) {
        return "11=" + clOrdId + "|55=AAPL|54=" + side + "|21=1|60=" + now() + "|38=10|40=2|44=150|59=0|";
    }

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
    }

    private ConfigurableApplicationContext start(final int port) {
        List<String> args = new ArrayList<>(List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.enabled=true",
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.oe-fix.dialects." + SP2 + "=fix.5.0sp2.oe.standard"));
        String[] clients = {SP2, OLD};
        for (int i = 0; i < clients.length; i++) {
            String firm = "--market.firms[" + i + "].";
            args.addAll(List.of(firm + "name=Firm " + i, firm + "id=" + (i + 1), firm + "smp-enabled=false",
                    firm + "sessions[0].target-comp-id=" + clients[i],
                    firm + "sessions[0].heartbeat-interval=30",
                    firm + "sessions[0].cancel-on-disconnect=false",
                    firm + "sessions[0].allowed-instruments=*"));
        }
        return new SpringApplicationBuilder(MarketApplication.class).bannerMode(Banner.Mode.OFF)
                .profiles("restart-test").web(WebApplicationType.NONE).run(args.toArray(new String[0]));
    }
}
