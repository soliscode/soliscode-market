/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 035 / TT-8 (Topology A, STAGED entry policy) — verifies
/// the STAGED routing path: MOO/LOO/MOC/LOC submitted during
/// CONTINUOUS are accepted with `ExecType=New`, held in the per-
/// instrument `AuctionPendingQueue`, drained at the next COLLECTING
/// transition, and either fill or expire at the uncross.
///
/// Distinct CompIDs (`STMARKET` / `ARTIOSTCLIENT1` / `ARTIOSTCLIENT2` /
/// `ARTIOMDSTCLIENT1`) keep the QFJ global session registry clear of the
/// standard `topology-a` context.
///
/// T-0131 — transport migrated to Artio.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-staged-auction"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Tag("system")
class AuctionTifsStagedSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL = 1;

    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    private static final class SharedPorts {
        private static volatile int oePortValue = -1;
        private static volatile int mdPortValue = -1;

        static synchronized int oePort() {
            if (oePortValue < 0) {
                oePortValue = SharedPortAllocator.allocate();
            }
            return oePortValue;
        }

        static synchronized int mdPort() {
            if (mdPortValue < 0) {
                mdPortValue = SharedPortAllocator.allocate();
            }
            return mdPortValue;
        }
    }

    private static final class SharedClients {
        static volatile @Nullable ArtioFixTestClient orderEntryClient;
        static volatile @Nullable ArtioMarketDataTestClient marketDataClient;
        static volatile boolean initialized = false;

        static synchronized void ensureStarted(final Environment env,
                final com.soliscode.market.session.MarketStateManager mgr,
                final MediaDriver mediaDriver,
                final org.springframework.context.ConfigurableApplicationContext ctx) {
            if (initialized) {
                return;
            }
            mgr.open();
            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            ArtioFixTestClient oe = new ArtioFixTestClient(
                    "localhost", oePort, "ARTIOSTCLIENT1", "STMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            oe.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            oe.start();
            orderEntryClient = oe;

            ArtioMarketDataTestClient md = new ArtioMarketDataTestClient(
                    "localhost", mdPort, "ARTIOMDSTCLIENT1", "STMARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            md.start();
            // T-0208: a 35=V sent before the venue's MD library acquires the session is dropped.
            com.soliscode.market.test.ArtioVenueSessions.awaitMdAcquired(ctx, "STMARKET", "ARTIOMDSTCLIENT1",
                    java.time.Duration.ofSeconds(10));
            marketDataClient = md;

            initialized = true;
        }
    }

    private ArtioFixTestClient orderEntryClient;
    private ArtioMarketDataTestClient marketDataClient;

    @Autowired
    private TradingScheduler scheduler;

    @Autowired
    private MediaDriver mediaDriver;

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
        registry.add("market.transport.type", () -> "IN_PROCESS");
        registry.add("market.persistence.enabled", () -> "false");
        registry.add("market.metrics.enabled", () -> "false");
    }

    @AfterAll
    void stopSharedClients() {
        ArtioFixTestClient oe = SharedClients.orderEntryClient;
        if (oe != null) {
            oe.stop();
        }
        ArtioMarketDataTestClient md = SharedClients.marketDataClient;
        if (md != null) {
            md.stop();
        }
        SharedClients.orderEntryClient = null;
        SharedClients.marketDataClient = null;
        SharedClients.initialized = false;
    }

    @BeforeEach
    void ensureClients(
            final @Autowired Environment env,
            final @Autowired com.soliscode.market.session.MarketStateManager mgr,
            final @Autowired org.springframework.context.ConfigurableApplicationContext ctx,
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env, mgr, mediaDriver, ctx);
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);
        if (testResetService != null) {
            testResetService.resetAll();
        }
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    private ArtioFixTestClient additionalOrderEntryClient(final String senderCompId) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", SharedPorts.oePort(), senderCompId, "STMARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                mediaDriver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        return client;
    }

    // -----------------------------------------------------------------
    // STAGED routing scenarios
    // -----------------------------------------------------------------

    /// MOC submitted during CONTINUOUS under STAGED is acknowledged
    /// with `ExecType=New` (Rule POL-2 / QUE-1). The order is held in
    /// `AuctionPendingQueue` rather than the visible book.
    @Test
    @DisplayName("should accept moc during continuous and queue it")
    void shouldAcceptMocDuringContinuousAndQueueIt() {
        // resetAll() leaves AAPL at CONTINUOUS / NONE.
        String mocId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mocId).symbol("AAPL").side('2').orderType('1')
                .quantity("100")
                .timeInForce('5') // CLO
                .build(), mocId);

        FixView ack = orderEntryClient.awaitExecReport(mocId, TIMEOUT);
        assertThat(execType(ack))
                .as("MOC accepted with ExecType=New under STAGED during CONTINUOUS")
                .isEqualTo('0');
    }

    /// STAGED MOC submitted during CONTINUOUS is drained into the book
    /// at the CONTINUOUS → CLOSING_AUCTION COLLECTING transition and
    /// fills at the closing uncross.
    @Test
    @DisplayName("should drain staged moc at pre close transition and fill at closing uncross")
    void shouldDrainStagedMocAtPreCloseTransitionAndFillAtClosingUncross() {
        ArtioFixTestClient client2 = additionalOrderEntryClient("ARTIOSTCLIENT2");
        try {
            // Counter-side liquidity in CONTINUOUS.
            String buyId = uniqueId();
            client2.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("100").build(), buyId);
            client2.awaitExecReport(buyId, TIMEOUT);

            // Submit STAGED MOC during CONTINUOUS — accepted into queue.
            String mocId = uniqueId();
            orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(mocId).symbol("AAPL").side('2').orderType('1')
                    .quantity("100")
                    .timeInForce('5') // CLO
                    .build(), mocId);
            FixView mocAck = orderEntryClient.awaitExecReport(mocId, TIMEOUT);
            assertThat(execType(mocAck)).isEqualTo('0');

            // Drive CONTINUOUS → PRE_CLOSE — drains the staged MOC into
            // the book (Rule QUE-2). Then PRE_CLOSE → CLOSING_AUCTION
            // COLLECTING → UNCROSSING.
            scheduler.transition(AAPL, TradingState.PRE_CLOSE, AuctionSubPhase.NONE);
            pause(100);
            scheduler.triggerClosingAuctionCollecting(AAPL);
            pause(100);
            scheduler.triggerClosingAuctionUncrossing(AAPL);
            pause(300);

            FixView mocFill = orderEntryClient.awaitExecReportWithType(mocId, 'F', TIMEOUT);
            assertThat(execType(mocFill))
                    .as("STAGED MOC drained and filled at closing uncross")
                    .isEqualTo('F');
        } finally {
            client2.stop();
        }
    }

    /// STAGED MOO submitted during CONTINUOUS, then opening uncross
    /// runs with NO counter-side liquidity. The unfilled MOO is
    /// expired with `ExecType=Expired` (Rule POL-3).
    @Test
    @DisplayName("should expire staged moo when unfilled")
    void shouldExpireStagedMooWhenUnfilled() {
        // Submit STAGED MOO during CONTINUOUS.
        String mooId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mooId).symbol("AAPL").side('1').orderType('1')
                .quantity("100")
                .timeInForce('2') // OPG
                .build(), mooId);
        FixView ack = orderEntryClient.awaitExecReport(mooId, TIMEOUT);
        assertThat(execType(ack))
                .as("STAGED MOO accepted in CONTINUOUS")
                .isEqualTo('0');

        // Drive CONTINUOUS → CLOSED → PRE_OPEN (drains the staged MOO
        // into the book per Rule QUE-2) → OPENING_AUCTION COLLECTING →
        // UNCROSSING. No counter-side liquidity is staged so the MOO
        // has nothing to cross with — Rule POL-3 expires the residual.
        scheduler.transition(AAPL, TradingState.CLOSED, AuctionSubPhase.NONE);
        pause(50);
        scheduler.transition(AAPL, TradingState.PRE_OPEN, AuctionSubPhase.NONE);
        pause(100);
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(100);
        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(500);

        // Expect ExecType=Expired (C) or Cancelled (4) for the residual.
        FixView followup = orderEntryClient.awaitExecReport(mooId, TIMEOUT);
        char et = execType(followup);
        assertThat(et)
                .as("residual MOO expired or cancelled (not Trade)")
                .isIn('C', '4');
    }

    /// Cancel of a STAGED MOC while it is still in the
    /// `AuctionPendingQueue` succeeds (Rule QUE-3).
    @Test
    @DisplayName("should cancel staged moc in auction pending queue")
    void shouldCancelStagedMocInAuctionPendingQueue() {
        String mocId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mocId).symbol("AAPL").side('2').orderType('1')
                .quantity("100")
                .timeInForce('5') // CLO
                .build(), mocId);
        FixView ack = orderEntryClient.awaitExecReport(mocId, TIMEOUT);
        assertThat(execType(ack)).isEqualTo('0');

        // Cancel before the COLLECTING drain runs.
        String cancelId = uniqueId();
        orderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(mocId).clOrdId(cancelId).symbol("AAPL").side('2')
                .build(), cancelId);

        // The cancel ExecutionReport carries the cancel's `ClOrdID`
        // (the new id), not `OrigClOrdID`, so correlate on `cancelId`.
        FixView cancelled = orderEntryClient.awaitExecReportWithType(cancelId, '4', TIMEOUT);
        assertThat(execType(cancelled))
                .as("STAGED MOC cancelled while in AuctionPendingQueue")
                .isEqualTo('4');
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char execType(final FixView m) {
        if (!m.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType missing on " + m);
        }
        return m.getChar(FixTags.EXEC_TYPE);
    }

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }
}
