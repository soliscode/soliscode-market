/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.app.config.ShardDays;
import com.soliscode.market.app.config.TimedTaskStatus;
import com.soliscode.market.app.config.TimedTasks;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.sequencer.SequencerLogReplayer;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.time.VenueTestClock;
import com.soliscode.market.transport.chronicle.ChronicleEventLogTailer;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// Programmatic restart harness for persistence-recovery system tests.
///
/// Verifies that the matching-layer order book survives a simulated
/// crash by spinning up a Spring context programmatically (instead of
/// via @SpringBootTest), placing resting orders, closing the context,
/// restarting with the same Chronicle Queue paths, and confirming that
/// the restored book can still match against new orders.
///
/// Uses the "topology-b" + "restart-test" profile combination so
/// TopologyBCConfiguration activates while the session CompIDs are
/// overridden to RCMARKET / ARTIORCCLIENT1, avoiding global registry
/// collisions with the shared Topology B context that runs for all
/// other system tests.
///
/// T-0131 — transport migrated to Artio. Each programmatically-booted
/// context provides its own embedded `MediaDriver` bean; the test grabs
/// it via `ctx.getBean(MediaDriver.class)` and constructs an
/// `ArtioFixTestClient` pinned to that context's Aeron directory.
@Tag("system")
class PersistenceRestartSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "ARTIORCCLIENT1";

    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// Places a resting buy order in context 1, closes it (simulating
    /// a crash), restarts with the same persistence directories, and
    /// sends a crossing sell in context 2.
    ///
    /// A fill on the sell side proves that MatchingRecoveryCoordinator
    /// replayed the command log and restored the resting buy into the
    /// CLOB during context-2 startup.
    @Test
    @DisplayName("restart matching engine replays log restores book")
    void restartMatchingEngineReplaysLogRestoresBook() throws Exception {
        Path dir = Files.createTempDirectory("rc-persist-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";

        String buyClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: place resting buy order ----
        int oePort1 = SharedPortAllocator.allocate();
        int mdPort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));

            // Resting buy at price 1: no counter-party at this price,
            // so it rests in the book without filling.
            client1.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(buyClOrdId)
                    .symbol("AAPL")
                    .side('1')
                    .orderType('2')
                    .quantity("10")
                    .price("1")
                    .build(), buyClOrdId);
            client1.awaitExecReport(buyClOrdId, TIMEOUT); // New ack
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close(); // triggers destroyMethod="stop"/"close" in reverse init order
        }

        // Allow Chronicle Queue memory-mapped files to flush and release
        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: recovery should replay the buy ----
        String sellClOrdId = UUID.randomUUID().toString().substring(0, 8);
        int oePort2 = SharedPortAllocator.allocate();
        int mdPort2 = SharedPortAllocator.allocate();

        // Same commandLogPath / eventLogPath / snapshotPath as context 1.
        // MatchingRecoveryCoordinator.recover() replays the buy command.
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            client2 = startClient(ctx2, oePort2, ctx2.getBean(MediaDriver.class));

            // Crossing sell at price 1 hits the recovered resting buy.
            client2.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(sellClOrdId)
                    .symbol("AAPL")
                    .side('2')
                    .orderType('2')
                    .quantity("10")
                    .price("1")
                    .build(), sellClOrdId);

            // Fill on the sell side proves the book was recovered.
            // (The buy-side fill is silently dropped by the session layer
            // because the original buy's sessionId is absent from context 2's
            // active-session map -- that is expected; only the sell client is
            // connected to context 2.)
            FixView fill = client2.awaitExecReportWithType(
                    sellClOrdId, 'F', TIMEOUT);
            assertThat(fill)
                    .isFill()
                    .hasClOrdId(sellClOrdId)
                    .hasCumQty(new BigDecimal("10"))
                    .hasLeavesQty(BigDecimal.ZERO);
        } finally {
            if (client2 != null) {
                client2.stop();
            }
            ctx2.close();
        }
    }

    /// T-0213 — the command log that once stopped the venue from booting. An auction call
    /// collects a bid at 105 and an ask at 100, the instrument is halted and then put straight
    /// back into continuous trading, and another order follows. Live, the crossing orders are
    /// acknowledged, trade when matching is switched back on, and the later order rests. The
    /// venue then restarts on the same logs and trades against that resting order.
    ///
    /// Before T-0213 the second order of the call threw `Order book is crossed after submit` on
    /// the matching thread (no execution report), and the restart threw it again from
    /// `matchingRecoveryCoordinator`, so the context never started.
    @Test
    @DisplayName("restart after a crossed auction book replays log and trades")
    void restartAfterACrossedAuctionBookReplaysLogAndTrades() throws Exception {
        Path dir = Files.createTempDirectory("rc-crossed-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";
        int aapl = 1;

        String bid = UUID.randomUUID().toString().substring(0, 8);
        String ask = UUID.randomUUID().toString().substring(0, 8);
        String resting = UUID.randomUUID().toString().substring(0, 8);

        int oePort1 = SharedPortAllocator.allocate();
        int mdPort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            TradingScheduler scheduler = ctx1.getBean(TradingScheduler.class);
            client1 = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));

            scheduler.transition(aapl, TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING);
            client1.send(limit(bid, '1', "10", "105"), bid);
            Assertions.assertThat(client1.awaitExecReport(bid, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
            client1.send(limit(ask, '2', "10", "100"), ask);
            Assertions.assertThat(client1.awaitExecReport(ask, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                    .as("an order that crosses the book is acknowledged during an auction call").isEqualTo('0');

            scheduler.transition(aapl, TradingState.HALTED, AuctionSubPhase.NONE);
            scheduler.transition(aapl, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
            client1.awaitExecReportWithType(bid, 'F', TIMEOUT);
            client1.awaitExecReportWithType(ask, 'F', TIMEOUT);

            client1.send(limit(resting, '1', "10", "90"), resting);
            Assertions.assertThat(client1.awaitExecReport(resting, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                    .as("continuous trading carries on after the uncross").isEqualTo('0');
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        LockSupport.parkNanos(500_000_000L);

        String sell = UUID.randomUUID().toString().substring(0, 8);
        int oePort2 = SharedPortAllocator.allocate();
        int mdPort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            client2 = startClient(ctx2, oePort2, ctx2.getBean(MediaDriver.class));

            // The replayed book holds only the bid at 90: the crossing orders traded.
            client2.send(limit(sell, '2', "10", "90"), sell);
            FixView fill = client2.awaitExecReportWithType(sell, 'F', TIMEOUT);
            assertThat(fill)
                    .isFill()
                    .hasClOrdId(sell)
                    .hasCumQty(new BigDecimal("10"))
                    .hasLeavesQty(BigDecimal.ZERO);
            Assertions.assertThat(new BigDecimal(fill.getString(FixTags.LAST_PX))).isEqualByComparingTo("90");
        } finally {
            if (client2 != null) {
                client2.stop();
            }
            ctx2.close();
        }
    }

    /// T-0230 — a good-till-date order is still due to expire after the venue restarts. The order
    /// rests when the venue stops; the restarted venue registers it for expiry again from its
    /// recovered order context, and when its clock passes the expiry the order is expired: the
    /// participant, logged on again under the same CompID, is told `Expired`, and a sell that
    /// would have matched the order finds nothing to trade with.
    @Test
    @DisplayName("a good till date order still expires after a restart")
    void aGoodTillDateOrderStillExpiresAfterARestart() throws Exception {
        Path dir = Files.createTempDirectory("rc-gtd-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        int oePort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));
            // Good till the end of the test clock's first day (2026-01-05).
            client1.send(ArtioNewOrderSingleBuilder.create().clOrdId(buyId).symbol("AAPL").side('1')
                    .orderType('2').timeInForce('6').expireDate("20260105").quantity("10").price("1").build(),
                    buyId);
            Assertions.assertThat(client1.awaitExecReport(buyId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                    .isEqualTo('0');
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        LockSupport.parkNanos(500_000_000L);

        int oePort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            GtdExpiryMonitor monitor = ctx2.getBean(GtdExpiryMonitor.class);
            Assertions.assertThat(monitor.pendingCount())
                    .as("the recovered order is registered for expiry again").isEqualTo(1);
            client2 = startClient(ctx2, oePort2, ctx2.getBean(MediaDriver.class));

            VenueTestClock.setTime(Instant.parse("2026-01-06T00:00:01Z"), ctx2);

            FixView expired = client2.awaitExecReportWithType(buyId, 'C', TIMEOUT);
            Assertions.assertThat(expired.getChar(FixTags.ORD_STATUS)).isEqualTo('C');
            String sellId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(limit(sellId, '2', "10", "1"), sellId);
            Assertions.assertThat(client2.awaitExecReport(sellId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                    .as("the sell rests: the expired buy is not in the book").isEqualTo('0');
        } finally {
            if (client2 != null) {
                client2.stop();
            }
            ctx2.close();
        }
    }

    /// T-0236 (F-009 Rule P-20) — a good-till-date order whose expiry passed while the venue was
    /// down is expired when the venue recovers, before it takes a logon. The order rests when
    /// the venue stops, with an expiry a few seconds ahead; the venue comes back after that
    /// time. Once the restarted venue takes logons the order is gone: it is no longer among the
    /// session layer's open orders, and a sell that would have matched it rests.
    @Test
    @DisplayName("a good till date order overdue at restart is expired before logons")
    void aGoodTillDateOrderOverdueAtRestartIsExpiredBeforeLogons() throws Exception {
        Path dir = Files.createTempDirectory("rc-gtd-overdue-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        long placedAtNanos;

        int oePort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));
            // Good for five more seconds of venue time (the clock runs at real speed).
            String expireTime = DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss").withZone(ZoneOffset.UTC)
                    .format(ctx1.getBean(VenueClock.class).instant().plusSeconds(5));
            placedAtNanos = System.nanoTime();
            client1.send(ArtioNewOrderSingleBuilder.create().clOrdId(buyId).symbol("AAPL").side('1')
                    .orderType('2').timeInForce('6').expireTime(expireTime).quantity("10").price("1").build(),
                    buyId);
            Assertions.assertThat(client1.awaitExecReport(buyId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                    .isEqualTo('0');
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        // The venue stays down until the order's expiry has passed. (A loop: `parkNanos` may
        // return early, and then the order would not be overdue at recovery.)
        while (System.nanoTime() - placedAtNanos < 7_000_000_000L) {
            LockSupport.parkNanos(50_000_000L);
        }

        int oePort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            GtdExpiryMonitor monitor = ctx2.getBean(GtdExpiryMonitor.class);
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (monitor.overdueExpiryPending()) {
                Assertions.assertThat(System.nanoTime()).as("the overdue order's expiry is confirmed")
                        .isLessThan(deadline);
                LockSupport.parkNanos(5_000_000L);
            }
            Assertions.assertThat(monitor.pendingCount()).as("nothing is left to expire").isZero();
            Assertions.assertThat(monitor.expiredAtRecovery())
                    .as("the recovered order was overdue and was expired at recovery").isEqualTo(1);

            client2 = startClient(ctx2, oePort2, ctx2.getBean(MediaDriver.class));
            String sellId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(limit(sellId, '2', "10", "1"), sellId);
            Assertions.assertThat(client2.awaitExecReport(sellId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                    .as("the sell rests: the expired buy is not in the book").isEqualTo('0');
        } finally {
            if (client2 != null) {
                client2.stop();
            }
            ctx2.close();
        }
    }

    /// T-0237 (F-009 AC-P-20b) — the `Expired` report of a good-till-date order expired at recovery
    /// reaches its owner when it logs on after the restart: its session's numbers survived the
    /// restart (`market.persistence.session-path`), the report was kept
    /// in the session while the owner was logged off, and the owner's resend request fetches it,
    /// once.
    @Test
    @DisplayName("the expiry of a good till date order at recovery reaches its owner when it logs on")
    void theExpiryOfAGoodTillDateOrderAtRecoveryReachesItsOwnerWhenItLogsOn() throws Exception {
        Path dir = Files.createTempDirectory("rc-gtd-expired-delivered-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";
        String sessionPath    = "--market.persistence.session-path=" + dir + "/sessions";
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        ResumingOrderEntryClient owner = new ResumingOrderEntryClient(CLIENT_COMP_ID, ACCEPTOR_COMP_ID);
        owner.writeDelay(Duration.ofSeconds(1));
        long placedAtNanos;

        int oePort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath, sessionPath);
        try {
            ctx1.getBean(MarketStateManager.class).open();
            Assertions.assertThat(owner.connect("localhost", oePort1, true, TIMEOUT)).as("logon").isTrue();
            String expireTime = DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss").withZone(ZoneOffset.UTC)
                    .format(ctx1.getBean(VenueClock.class).instant().plusSeconds(5));
            placedAtNanos = System.nanoTime();
            owner.send(ArtioNewOrderSingleBuilder.create().clOrdId(buyId).symbol("AAPL").side('1')
                    .orderType('2').timeInForce('6').expireTime(expireTime).quantity("10").price("1").build());
            Assertions.assertThat(owner.awaitReport(buyId, '0', TIMEOUT)).as("the order rests").isNotNull();
            owner.logout();
        } finally {
            ctx1.close();
        }

        while (System.nanoTime() - placedAtNanos < 7_000_000_000L) {
            LockSupport.parkNanos(50_000_000L);
        }

        int oePort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath, sessionPath);
        try {
            ctx2.getBean(MarketStateManager.class).open();
            GtdExpiryMonitor monitor = ctx2.getBean(GtdExpiryMonitor.class);
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (monitor.overdueExpiryPending()) {
                Assertions.assertThat(System.nanoTime()).as("the overdue order's expiry is confirmed")
                        .isLessThan(deadline);
                LockSupport.parkNanos(5_000_000L);
            }
            Assertions.assertThat(monitor.expiredAtRecovery()).isEqualTo(1);

            Assertions.assertThat(owner.reconnect("localhost", oePort2, TIMEOUT))
                    .as("the owner logs on after the restart, continuing its numbers").isTrue();
            ResumingOrderEntryClient.Report expired = owner.awaitReport(buyId, 'C', TIMEOUT);
            Assertions.assertThat(expired).as("the Expired report, made while the owner was logged off").isNotNull();
            Assertions.assertThat(expired.possDup()).as("fetched by the owner's resend request").isTrue();
            Assertions.assertThat(owner.sequenceErrors()).as("the session continued across the restart").isZero();

            owner.logout();
            Assertions.assertThat(owner.reconnect("localhost", oePort2, TIMEOUT)).isTrue();
            LockSupport.parkNanos(2_000_000_000L);
            Assertions.assertThat(owner.reportsOf(buyId).stream().filter(r -> r.execType() == 'C').count())
                    .as("delivered once").isEqualTo(1);
        } finally {
            owner.close();
            ctx2.close();
        }
    }

    /// T-0242 (ADR-040, misfire policies "Reconcile" and "Catch up") — a venue restarted after the
    /// close comes up closed to trading, and expires before logons the good-till-date orders that
    /// the close it missed would have expired. Since T-0238 it also runs the end of day it
    /// missed, which leaves each instrument in `PRE_OPEN` for its next trading day.
    ///
    /// The venue is stopped mid-session (the test clock: Monday 2026-01-05, 12:00 UTC) with two
    /// good-till-date orders resting. It is started again with its clock at 18:00 the same day,
    /// two hours after the close, and then once more at noon on the Saturday.
    @Test
    @DisplayName("a venue restarted after the close comes up closed and expires what the close would have")
    void aVenueRestartedAfterTheCloseComesUpClosedAndExpiresWhatTheCloseWouldHave() throws Exception {
        Path dir = Files.createTempDirectory("rc-after-close-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";
        String todayId = UUID.randomUUID().toString().substring(0, 8);
        String nextWeekId = UUID.randomUUID().toString().substring(0, 8);

        int oePort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            Assertions.assertThat(ctx1.getBean(SessionTradingStateCache.class).getState(1))
                    .as("started mid-session: the scheduled state is continuous trading")
                    .isEqualTo(TradingState.CONTINUOUS);
            client1 = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));
            for (final String[] order : new String[][] {{todayId, "20260105"}, {nextWeekId, "20260112"}}) {
                client1.send(ArtioNewOrderSingleBuilder.create().clOrdId(order[0]).symbol("AAPL").side('1')
                        .orderType('2').timeInForce('6').expireDate(order[1]).quantity("10").price("1").build(),
                        order[0]);
                Assertions.assertThat(client1.awaitExecReport(order[0], TIMEOUT).getChar(FixTags.EXEC_TYPE))
                        .isEqualTo('0');
            }
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        // Monday, 18:00: after the close.
        int oePort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath,
                "--market.clock.start=2026-01-05T18:00:00Z",
                "--market.clock.anchor=" + Instant.ofEpochMilli(System.currentTimeMillis()));
        try {
            GtdExpiryMonitor monitor = ctx2.getBean(GtdExpiryMonitor.class);
            awaitNoOverdueExpiry(monitor);
            Assertions.assertThat(monitor.expiredAtRecovery())
                    .as("the order good till today was expired at recovery: the close was missed").isEqualTo(1);
            Assertions.assertThat(monitor.pendingCount()).as("next week's order stays").isEqualTo(1);
            // Closed, and closed out: the end of day of the day that just ended ran at start-up
            // (T-0238), which leaves the instrument in PRE_OPEN for its next trading day.
            EndOfDayRun.Result closedOut = ctx2.getBean(EndOfDayRun.class).lastResult();
            Assertions.assertThat(closedOut).isNotNull();
            Assertions.assertThat(closedOut.outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            Assertions.assertThat(closedOut.businessDate()).isEqualTo(LocalDate.of(2026, 1, 5));
            awaitState(ctx2, TradingState.PRE_OPEN);

            // The venue says what its timed tasks did and when they next fire.
            Map<String, TimedTaskStatus> tasks = new HashMap<>();
            ctx2.getBean(TimedTasks.class).all().forEach(task -> tasks.put(task.name(), task));
            Assertions.assertThat(tasks.get("schedule/1/RECONCILE_AT_START").lastOutcome())
                    .isEqualTo("reconcile to CLOSED sent");
            Assertions.assertThat(tasks.get("schedule/1/OPEN").nextFiring())
                    .as("armed for Tuesday's open").isEqualTo(Instant.parse("2026-01-06T09:30:00Z"));
            Assertions.assertThat(tasks.get("gtd-expiry/monitor/1-registered").nextFiring())
                    .as("next week's order, at the end of its date's session (T-0291)")
                    .isEqualTo(Instant.parse("2026-01-12T16:30:00Z"));
            Assertions.assertThat(tasks).containsKeys("poll/end-of-day/admin-cut-check");
        } finally {
            ctx2.close();
        }

        // Saturday noon: a day that does not trade.
        int oePort3 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx3 = startContext(
                oePort3, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath,
                "--market.clock.start=2026-01-10T12:00:00Z",
                "--market.clock.anchor=" + Instant.ofEpochMilli(System.currentTimeMillis()));
        try {
            awaitNoOverdueExpiry(ctx3.getBean(GtdExpiryMonitor.class));
            // Friday's end of day was missed too; it is run, and the instrument waits in PRE_OPEN.
            Assertions.assertThat(ctx3.getBean(EndOfDayRun.class).lastResult().businessDate())
                    .isEqualTo(LocalDate.of(2026, 1, 9));
            awaitState(ctx3, TradingState.PRE_OPEN);
            Assertions.assertThat(ctx3.getBean(GtdExpiryMonitor.class).pendingCount())
                    .as("the order good till Monday can still trade then").isEqualTo(1);
        } finally {
            ctx3.close();
        }
    }

    /// T-0238 (ADR-040 decision 5) — end of day happens once per business date across restarts,
    /// and a venue that was down when a trading day ended runs that day's end of day when it
    /// comes back.
    ///
    /// The venue (persistence on, so the last completed business date is kept on disk) runs end
    /// of day for Monday 2026-01-05 and stops. Restarted the same day, a second run for that
    /// date does nothing: a Day order entered after the first run is still open. Restarted on
    /// Tuesday evening, it runs Tuesday's end of day at start-up by itself.
    @Test
    @DisplayName("end of day runs once per business date across restarts and a missed one is caught up")
    void endOfDayRunsOncePerBusinessDateAcrossRestartsAndAMissedOneIsCaughtUp() throws Exception {
        Path dir = Files.createTempDirectory("rc-eod-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";
        LocalDate monday = LocalDate.of(2026, 1, 5);
        String laterId = UUID.randomUUID().toString().substring(0, 8);

        int oePort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));
            EndOfDayRun endOfDay = ctx1.getBean(EndOfDayRun.class);

            Assertions.assertThat(endOfDay.run(monday, "test-operator", "first run").outcome())
                    .isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            Assertions.assertThat(ctx1.getBean(ShardDays.class).closedByAll())
                    .as("T-0523: the shard reports the date closed (no file holds it)").isEqualTo(monday);
            Assertions.assertThat(dir.resolve("end-of-day")).as("no saved date").doesNotExist();

            // A Day order entered after the run: it belongs to the next end of day.
            client1.send(limit(laterId, '1', "10", "1"), laterId);
            Assertions.assertThat(client1.awaitExecReport(laterId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                    .isEqualTo('0');
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        LockSupport.parkNanos(500_000_000L);

        // The same day.
        int oePort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            EndOfDayRun endOfDay = ctx2.getBean(EndOfDayRun.class);
            EndOfDayRun.Result atStart = endOfDay.lastResult();
            Assertions.assertThat(atStart == null || atStart.outcome() == EndOfDayRun.Outcome.ALREADY_COMPLETED)
                    .as("T-0523: the start-up's close changed nothing (%s)", atStart).isTrue();

            Assertions.assertThat(endOfDay.run(monday, "test-operator", "after the restart").outcome())
                    .as("not run again on the same day").isEqualTo(EndOfDayRun.Outcome.ALREADY_COMPLETED);

            client2 = startClient(ctx2, oePort2, ctx2.getBean(MediaDriver.class));
            String sellId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(limit(sellId, '2', "10", "1"), sellId);
            client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        } finally {
            if (client2 != null) {
                client2.stop();
            }
            ctx2.close();
        }

        // Tuesday, 18:00: Tuesday's trading day ended while the venue was down.
        int oePort3 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx3 = startContext(
                oePort3, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath,
                "--market.clock.start=2026-01-06T18:00:00Z",
                "--market.clock.anchor=" + Instant.ofEpochMilli(System.currentTimeMillis()));
        try {
            EndOfDayRun.Result caughtUp = ctx3.getBean(EndOfDayRun.class).lastResult();
            Assertions.assertThat(caughtUp).as("the missed end of day was run at start-up").isNotNull();
            Assertions.assertThat(caughtUp.outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            Assertions.assertThat(caughtUp.businessDate()).isEqualTo(LocalDate.of(2026, 1, 6));
            Assertions.assertThat(ctx3.getBean(ShardDays.class).closedByAll()).isEqualTo(LocalDate.of(2026, 1, 6));
        } finally {
            ctx3.close();
        }
    }

    /// T-0246 (Feature 029 Rules EOD-4, EOD-6, EOD-14) — with persistence, settlement reads the
    /// matching event log, and a restart changes nothing.
    ///
    /// Monday's trades are made and the venue stops before its end of day. Restarted, it settles
    /// Monday from the event log: each account's net position is in the file, and Monday's cut
    /// is a file beside it. More is traded, and the venue stops again. Restarted a second time
    /// with Monday's settlement file gone (a run that was interrupted after its cut), the
    /// settlement cut for Monday writes the file it wrote before, without the later trade, which
    /// Tuesday's end of day settles.
    @Test
    @DisplayName("settlement reads the event log and a run started again after a restart writes the same file")
    void settlementReadsTheEventLogAndARunStartedAgainAfterARestartWritesTheSameFile() throws Exception {
        Path dir = Files.createTempDirectory("rc-settle-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";
        Path settlementDir = dir.resolve("settlement");
        String outputDir = "--market.eod.output-dir=" + settlementDir;
        LocalDate monday = LocalDate.of(2026, 1, 5);
        LocalDate tuesday = LocalDate.of(2026, 1, 6);
        Path mondayFile = settlementDir.resolve("settlement_" + monday + "_0.csv");

        int oePort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath, outputDir);
        ArtioFixTestClient client1 = null;
        try {
            registerSettlementAccounts(ctx1);
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));
            trade(client1, "10", "RC_ALPHA", "RC_BETA");
            trade(client1, "4", "RC_BETA", "RC_ALPHA");
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }
        LockSupport.parkNanos(500_000_000L);

        List<String> mondayRows;
        int oePort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath, outputDir);
        ArtioFixTestClient client2 = null;
        try {
            registerSettlementAccounts(ctx2);
            ctx2.getBean(MarketStateManager.class).open();
            Assertions.assertThat(ctx2.getBean(EndOfDayRun.class).run(monday, "test-operator", "after a restart")
                    .outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);

            mondayRows = Files.readAllLines(mondayFile);
            Assertions.assertThat(mondayRows.subList(1, mondayRows.size() - 1))
                    .as("the trades made before the restart, by account").containsExactly(
                            "2026-01-05,4001,1,AAPL,10,4,6,14,2,2026-01-07",
                            "2026-01-05,4002,1,AAPL,4,10,-6,14,2,2026-01-07");
            Assertions.assertThat(settlementDir.resolve("watermark_" + monday + "_0.txt"))
                    .as("Monday's cut is on disk").exists();
            // T-0247: the end of Monday is in the command log, and its marker in the event log is
            // where Monday's events end.
            Assertions.assertThat(eodCutCommands(commandLogPath)).as("EOD_CUT in the command log")
                    .containsExactly(20260105L);
            List<long[]> markers = eodCutMarkers(eventLogPath);
            Assertions.assertThat(markers).as("one EOD_CUT marker in the event log").hasSize(1);
            Assertions.assertThat(markers.get(0)[0]).isEqualTo(20260105L);
            Assertions.assertThat(Long.parseLong(Files.readString(
                    settlementDir.resolve("watermark_" + monday + "_0.txt")).trim()))
                    .as("Monday's cut is its marker's position in the event log").isEqualTo(markers.get(0)[1]);

            client2 = startClient(ctx2, oePort2, ctx2.getBean(MediaDriver.class));
            trade(client2, "5", "RC_ALPHA", "RC_BETA");
        } finally {
            if (client2 != null) {
                client2.stop();
            }
            ctx2.close();
        }
        LockSupport.parkNanos(500_000_000L);

        // The run for Monday, interrupted after its cut and before its file.
        Files.delete(mondayFile);
        ConfigurableApplicationContext ctx3 = startContext(SharedPortAllocator.allocate(),
                SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath, outputDir);
        try {
            ctx3.getBean(EodController.class).settle(monday);
            Assertions.assertThat(Files.readAllLines(mondayFile)).as("the same file as before the restart")
                    .isEqualTo(mondayRows);

            Assertions.assertThat(ctx3.getBean(EndOfDayRun.class).run(tuesday, "test-operator", "the next day")
                    .outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            List<String> tuesdayRows = Files.readAllLines(settlementDir.resolve("settlement_" + tuesday + "_0.csv"));
            Assertions.assertThat(tuesdayRows.subList(1, tuesdayRows.size() - 1))
                    .as("what traded after Monday's cut").containsExactly(
                            "2026-01-06,4001,1,AAPL,5,0,5,5,1,2026-01-08",
                            "2026-01-06,4002,1,AAPL,0,5,-5,5,1,2026-01-08");
            Assertions.assertThat(eodCutMarkers(eventLogPath)).extracting(m -> m[0])
                    .as("one marker for each date").containsExactly(20260105L, 20260106L);
        } finally {
            ctx3.close();
        }
    }

    /// T-0247, T-0523: the business dates of the `CLOSE_DAY` commands in the command log that are not starts,
    /// in order.
    private static List<Long> eodCutCommands(final String commandLogPath) {
        List<Long> dates = new ArrayList<>();
        try (SequencerLogReplayer replayer = new SequencerLogReplayer(commandLogPath, new SbeCodec())) {
            replayer.replay(1L, (seqNo, command) -> {
                if (command.commandType() == CommandType.CLOSE_DAY.wireValue() && command.quantity() == 0L) {
                    dates.add(command.price());
                }
            });
        }
        return dates;
    }

    /// T-0247, T-0523: the closes (`DAY_CLOSED` that closed) in the event log, in order: `{business date, index}`.
    private static List<long[]> eodCutMarkers(final String eventLogPath) {
        List<long[]> markers = new ArrayList<>();
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(eventLogPath).rollCycle(LegacyRollCycles.DAILY)
                .readOnly(true).build()) {
            ChronicleEventLogTailer tailer = new ChronicleEventLogTailer(queue.createTailer());
            MatchingEvent event;
            while ((event = tailer.poll()) != null) {
                if (event.eventType() == EventType.DAY_CLOSED.wireValue() && DayClose.endsDay(event.execType())) {
                    markers.add(new long[] {event.fillPrice(), tailer.currentPosition()});
                }
            }
        }
        return markers;
    }

    /// T-0253 (Feature 029 Rules EOD-5, EOD-12, EOD-13, AC-EOD-19) — a venue with one instrument
    /// of each settlement mode reports each fill once: AAPL is `EOD_BATCH`, T+2, in the file of the
    /// date it traded; MSFT is `CONTINUOUS`, T+1, in the file of the date it matures. Wednesday
    /// 2026-01-07 is a closed date of this venue's calendar, so a fill maturing then matures on
    /// Thursday.
    @Test
    @DisplayName("mixed settlement modes each fill is settled once in its modes file")
    void mixedSettlementModesEachFillIsSettledOnceInItsModesFile() throws Exception {
        Path dir = Files.createTempDirectory("rc-settlement-modes-");
        Path settlementDir = dir.resolve("settlement");
        LocalDate monday = LocalDate.of(2026, 1, 5);
        LocalDate tuesday = LocalDate.of(2026, 1, 6);
        LocalDate thursday = LocalDate.of(2026, 1, 8);

        int oePort = SharedPortAllocator.allocate();
        List<String> args = new ArrayList<>(List.of(
                "--market.eod.output-dir=" + settlementDir,
                "--market.trading-calendar.closed-dates=2026-01-07"));
        String[][] instruments = {{"AAPL", "2", "EOD_BATCH"}, {"MSFT", "1", "CONTINUOUS"}};
        for (int i = 0; i < instruments.length; i++) {
            String p = "--market.instruments[" + i + "].";
            args.addAll(List.of(p + "id=" + (i + 1), p + "symbol=" + instruments[i][0], p + "tick=1",
                    p + "lowest-price=0.0001", p + "highest-price=1000", p + "min-qty=1", p + "max-qty=10000000",
                    p + "lot-size=1", p + "shard=0", p + "eod.settlement-lag-days=" + instruments[i][1],
                    p + "eod.settlement-mode=" + instruments[i][2]));
        }
        ConfigurableApplicationContext ctx = startContext(
                oePort, SharedPortAllocator.allocate(), dir + "/commands", dir + "/events", dir + "/snapshots",
                args.toArray(new String[0]));
        ArtioFixTestClient client = null;
        try {
            registerSettlementAccounts(ctx);
            ctx.getBean(MarketStateManager.class).open();
            client = startClient(ctx, oePort, ctx.getBean(MediaDriver.class));
            EndOfDayRun endOfDay = ctx.getBean(EndOfDayRun.class);

            trade(client, "AAPL", "10", "RC_ALPHA", "RC_BETA");
            trade(client, "MSFT", "20", "RC_ALPHA", "RC_BETA");
            Assertions.assertThat(endOfDay.run(monday, "test-operator", "Monday").outcome())
                    .isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            trade(client, "AAPL", "3", "RC_ALPHA", "RC_BETA");
            trade(client, "MSFT", "4", "RC_ALPHA", "RC_BETA");
            Assertions.assertThat(endOfDay.run(tuesday, "test-operator", "Tuesday").outcome())
                    .isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            Assertions.assertThat(endOfDay.run(thursday, "test-operator", "Thursday").outcome())
                    .isEqualTo(EndOfDayRun.Outcome.COMPLETED);

            Assertions.assertThat(rows(settlementDir, monday)).as("AAPL's Monday trade; MSFT's matures Tuesday")
                    .containsExactly(
                            "2026-01-05,4001,1,AAPL,10,0,10,10,1,2026-01-08",
                            "2026-01-05,4002,1,AAPL,0,10,-10,10,1,2026-01-08");
            Assertions.assertThat(rows(settlementDir, tuesday))
                    .as("AAPL's Tuesday trade, and MSFT's Monday trade, which matures today").containsExactly(
                            "2026-01-06,4001,1,AAPL,3,0,3,3,1,2026-01-09",
                            "2026-01-06,4001,2,MSFT,20,0,20,20,1,2026-01-06",
                            "2026-01-06,4002,1,AAPL,0,3,-3,3,1,2026-01-09",
                            "2026-01-06,4002,2,MSFT,0,20,-20,20,1,2026-01-06");
            Assertions.assertThat(rows(settlementDir, thursday))
                    .as("MSFT's Tuesday trade, which matures on Thursday, Wednesday being closed").containsExactly(
                            "2026-01-08,4001,2,MSFT,4,0,4,4,1,2026-01-08",
                            "2026-01-08,4002,2,MSFT,0,4,-4,4,1,2026-01-08");
        } finally {
            if (client != null) {
                client.stop();
            }
            ctx.close();
        }
    }

    /// T-0254 — a venue that stopped after a day's trading, before its end of day, and started
    /// again three trading days later catches up every missed day, oldest first, each with its
    /// own settlement file: Monday's has Monday's AAPL trade (`EOD_BATCH`, T+2), Tuesday's the
    /// MSFT trade of Monday (`CONTINUOUS`, T+1, maturing on Tuesday), Wednesday's nothing.
    @Test
    @DisplayName("a venue started days later catches up each missed day in order each with its own file")
    void aVenueStartedDaysLaterCatchesUpEachMissedDayInOrderEachWithItsOwnFile() throws Exception {
        Path dir = Files.createTempDirectory("rc-catch-up-");
        Path settlementDir = dir.resolve("settlement");
        LocalDate friday = LocalDate.of(2026, 1, 2);
        LocalDate monday = LocalDate.of(2026, 1, 5);
        LocalDate tuesday = LocalDate.of(2026, 1, 6);
        LocalDate wednesday = LocalDate.of(2026, 1, 7);
        List<String> settings = new ArrayList<>(List.of("--market.eod.output-dir=" + settlementDir));
        String[][] instruments = {{"AAPL", "2", "EOD_BATCH"}, {"MSFT", "1", "CONTINUOUS"}};
        for (int i = 0; i < instruments.length; i++) {
            String p = "--market.instruments[" + i + "].";
            settings.addAll(List.of(p + "id=" + (i + 1), p + "symbol=" + instruments[i][0], p + "tick=1",
                    p + "lowest-price=0.0001", p + "highest-price=1000", p + "min-qty=1", p + "max-qty=10000000",
                    p + "lot-size=1", p + "shard=0", p + "eod.settlement-lag-days=" + instruments[i][1],
                    p + "eod.settlement-mode=" + instruments[i][2]));
        }

        // Monday, mid-session: Friday is on record; Monday trades; the venue stops.
        int oePort1 = SharedPortAllocator.allocate();
        List<String> first = new ArrayList<>(settings);
        first.add("--market.clock.start=2026-01-05T12:00:00Z");
        first.add("--market.clock.anchor=" + Instant.ofEpochMilli(System.currentTimeMillis()));
        ConfigurableApplicationContext ctx1 = startContext(oePort1, SharedPortAllocator.allocate(),
                dir + "/commands", dir + "/events", dir + "/snapshots", first.toArray(new String[0]));
        ArtioFixTestClient client = null;
        try {
            registerSettlementAccounts(ctx1);
            ctx1.getBean(MarketStateManager.class).open();
            // Started mid-session on a new log, the shard takes Friday as its starting point (T-0238, T-0523).
            ShardDays.Day start = ctx1.getBean(ShardDays.class).days()[0];
            Assertions.assertThat(start).isNotNull();
            Assertions.assertThat(start.atStart()).isTrue();
            Assertions.assertThat(start.closedDate()).isEqualTo(DayClose.toNumber(friday));
            client = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));
            trade(client, "AAPL", "10", "RC_ALPHA", "RC_BETA");
            trade(client, "MSFT", "20", "RC_ALPHA", "RC_BETA");
        } finally {
            if (client != null) {
                client.stop();
            }
            ctx1.close();
        }
        LockSupport.parkNanos(500_000_000L);

        // Thursday, mid-session: Monday's, Tuesday's and Wednesday's ends of day were missed.
        List<String> second = new ArrayList<>(settings);
        second.add("--market.clock.start=2026-01-08T10:00:00Z");
        second.add("--market.clock.anchor=" + Instant.ofEpochMilli(System.currentTimeMillis()));
        ConfigurableApplicationContext ctx2 = startContext(SharedPortAllocator.allocate(),
                SharedPortAllocator.allocate(), dir + "/commands", dir + "/events", dir + "/snapshots",
                second.toArray(new String[0]));
        try {
            EndOfDayRun endOfDay = ctx2.getBean(EndOfDayRun.class);
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (endOfDay.tradingDaysBehind(Instant.parse("2026-01-08T10:00:00Z")) > 0) {
                Assertions.assertThat(System.nanoTime()).as("the missed days are caught up").isLessThan(deadline);
                LockSupport.parkNanos(50_000_000L);
            }
            Assertions.assertThat(rows(settlementDir, monday)).as("Monday's AAPL trade, on its own date")
                    .containsExactly(
                            "2026-01-05,4001,1,AAPL,10,0,10,10,1,2026-01-07",
                            "2026-01-05,4002,1,AAPL,0,10,-10,10,1,2026-01-07");
            Assertions.assertThat(rows(settlementDir, tuesday)).as("Monday's MSFT trade, maturing on Tuesday")
                    .containsExactly(
                            "2026-01-06,4001,2,MSFT,20,0,20,20,1,2026-01-06",
                            "2026-01-06,4002,2,MSFT,0,20,-20,20,1,2026-01-06");
            Assertions.assertThat(rows(settlementDir, wednesday)).as("nothing traded or matured").isEmpty();
            Assertions.assertThat(endOfDay.timedTask().lastOutcome()).endsWith("; up to date");
        } finally {
            ctx2.close();
        }
    }

    private static List<String> rows(final Path settlementDir, final LocalDate date) throws IOException {
        List<String> lines = Files.readAllLines(settlementDir.resolve("settlement_" + date + "_0.csv"));
        return lines.subList(1, lines.size() - 1);
    }

    /// T-0236 (F-004 Rule T-4) — `market.pre-trade.max-gtd-days` limits how far ahead a
    /// good-till-date order's expiry may fall. Here in this class because the limit is a boot
    /// setting, and this class starts its own venue. The test clock starts on 2026-01-05, and
    /// the venue's zone is UTC: with a limit of two days, an order good till 2026-01-07 is
    /// taken and one good till 2026-01-08 is rejected.
    @Test
    @DisplayName("a good till date order further ahead than max gtd days is rejected")
    void aGoodTillDateOrderFurtherAheadThanMaxGtdDaysIsRejected() throws Exception {
        Path dir = Files.createTempDirectory("rc-gtd-max-");
        int oePort = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx = startContext(
                oePort, SharedPortAllocator.allocate(), dir + "/commands", dir + "/events", dir + "/snapshots",
                "--market.pre-trade.max-gtd-days=2");
        ArtioFixTestClient client = null;
        try {
            ctx.getBean(MarketStateManager.class).open();
            client = startClient(ctx, oePort, ctx.getBean(MediaDriver.class));

            String lastDay = UUID.randomUUID().toString().substring(0, 8);
            client.send(ArtioNewOrderSingleBuilder.create().clOrdId(lastDay).symbol("AAPL").side('1')
                    .orderType('2').timeInForce('6').expireDate("20260107").quantity("10").price("1").build(),
                    lastDay);
            Assertions.assertThat(client.awaitExecReport(lastDay, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                    .as("two days ahead is within the limit").isEqualTo('0');

            String tooFar = UUID.randomUUID().toString().substring(0, 8);
            client.send(ArtioNewOrderSingleBuilder.create().clOrdId(tooFar).symbol("AAPL").side('1')
                    .orderType('2').timeInForce('6').expireDate("20260108").quantity("10").price("1").build(),
                    tooFar);
            FixView rejected = client.awaitExecReport(tooFar, TIMEOUT);
            Assertions.assertThat(rejected.getChar(FixTags.EXEC_TYPE)).isEqualTo('8');
            Assertions.assertThat(rejected.getString(FixTags.TEXT))
                    .isEqualTo("GTD expiry exceeds max-gtd-days limit");
            Assertions.assertThat(rejected.getInt(FixTags.ORD_REJ_REASON))
                    .as("OrdRejReason: unsupported order characteristic").isEqualTo(11);

            String byTime = UUID.randomUUID().toString().substring(0, 8);
            client.send(ArtioNewOrderSingleBuilder.create().clOrdId(byTime).symbol("AAPL").side('1')
                    .orderType('2').timeInForce('6').expireTime("20260108-00:00:01").quantity("10").price("1")
                    .build(), byTime);
            Assertions.assertThat(client.awaitExecReport(byTime, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                    .as("an ExpireTime is held to the same limit").isEqualTo('8');
        } finally {
            if (client != null) {
                client.stop();
            }
            ctx.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static void awaitNoOverdueExpiry(final GtdExpiryMonitor monitor) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (monitor.overdueExpiryPending()) {
            Assertions.assertThat(System.nanoTime()).as("the recovery expiries are confirmed").isLessThan(deadline);
            LockSupport.parkNanos(5_000_000L);
        }
    }

    /// Waits for AAPL to be in `state`, as the session layer learns it from the matching layer.
    private static void awaitState(final ConfigurableApplicationContext venue, final TradingState state) {
        SessionTradingStateCache states = venue.getBean(SessionTradingStateCache.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (states.getState(1) != state) {
            Assertions.assertThat(System.nanoTime()).as("AAPL reaches %s (now %s)", state, states.getState(1))
                    .isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
    }

    /// A trade of `quantity` AAPL at 1: the buyer's order rests and the seller's crosses it.
    private static void trade(final ArtioFixTestClient client, final String quantity, final String buyer,
            final String seller) {
        trade(client, "AAPL", quantity, buyer, seller);
    }

    /// A trade of `quantity` of `symbol` at 1.
    private static void trade(final ArtioFixTestClient client, final String symbol, final String quantity,
            final String buyer, final String seller) {
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        client.send(ArtioNewOrderSingleBuilder.create().clOrdId(buyId).symbol(symbol).side('1').orderType('2')
                .quantity(quantity).price("1").account(buyer).build(), buyId);
        client.awaitExecReport(buyId, TIMEOUT);
        client.send(ArtioNewOrderSingleBuilder.create().clOrdId(sellId).symbol(symbol).side('2').orderType('2')
                .quantity(quantity).price("1").account(seller).build(), sellId);
        client.awaitExecReportWithType(sellId, 'F', TIMEOUT);
    }

    /// Accounts 4001 and 4002, so that an order's `Account` resolves to an account id.
    private static void registerSettlementAccounts(final ConfigurableApplicationContext venue) throws Exception {
        MembershipService membership = venue.getBean(MembershipService.class);
        if (membership.findFirm(1).isEmpty()) {
            membership.createFirm(new NewFirmRequest(1, "settlement-firm", false),
                    Principal.SYSTEM, "settlement test setup").get();
        }
        if (membership.findAccount(4001).isEmpty()) {
            membership.createAccount(NewAccountRequest.of(4001, 1, "RC_ALPHA"),
                    Principal.SYSTEM, "settlement test setup").get();
        }
        if (membership.findAccount(4002).isEmpty()) {
            membership.createAccount(NewAccountRequest.of(4002, 1, "RC_BETA"),
                    Principal.SYSTEM, "settlement test setup").get();
        }
    }

    private static Encoder limit(final String clOrdId, final char side,
            final String qty, final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2')
                .quantity(qty).price(price).build();
    }

    private static ConfigurableApplicationContext startContext(
            final int oePort, final int mdPort,
            final String commandLogPath, final String eventLogPath, final String snapshotPath,
            final String... more) {
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + oePort,
                "--market.market-data.port=" + mdPort,
                "--market.persistence.command-log-path=" + commandLogPath,
                "--market.persistence.event-log-path=" + eventLogPath,
                "--market.persistence.snapshot-path=" + snapshotPath,
                "--market.persistence.enabled=true"));
        args.addAll(List.of(more));
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(org.springframework.boot.WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }

    private static ArtioFixTestClient startClient(final ConfigurableApplicationContext venue,
                                                  final int port, final MediaDriver mediaDriver) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", port, CLIENT_COMP_ID, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                mediaDriver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        // T-0199: the first business message must not race the venue's session acquisition.
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, CLIENT_COMP_ID, Duration.ofSeconds(10));
        return client;
    }

}
