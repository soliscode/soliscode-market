/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.List;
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

import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderMassCancelRequestBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0041 — Configurable `TotalAffectedOrders` semantics on
/// `OrderMassCancelReport (35=r)`, `CONFIRMED` branch.
///
/// Boots Topology A with `market.session.mass-cancel.total-affected-semantics=CONFIRMED`
/// and verifies end-to-end that the 35=r summary is emitted AFTER all
/// per-order `ExecType=4 (Canceled)` reports.
///
/// T-0131 — transport migrated to Artio.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-mass-cancel-confirmed"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Tag("system")
class MassCancelConfirmedSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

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
                final com.soliscode.market.session.MarketStateManager marketStateManager,
                final MediaDriver mediaDriver,
                final org.springframework.context.ConfigurableApplicationContext ctx) {
            if (initialized) {
                return;
            }
            marketStateManager.open();
            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            ArtioFixTestClient oe = new ArtioFixTestClient(
                    "localhost", oePort, "ARTIOMCCLIENT1", "MCMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            oe.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            oe.start();
            orderEntryClient = oe;

            ArtioMarketDataTestClient md = new ArtioMarketDataTestClient(
                    "localhost", mdPort, "ARTIOMCMDCLIENT1", "MCMARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            md.start();
            // T-0208: a 35=V sent before the venue's MD library acquires the session is dropped.
            com.soliscode.market.test.ArtioVenueSessions.awaitMdAcquired(ctx, "MCMARKET", "ARTIOMCMDCLIENT1",
                    java.time.Duration.ofSeconds(10));
            marketDataClient = md;

            initialized = true;
        }
    }

    private ArtioFixTestClient orderEntryClient;
    private ArtioMarketDataTestClient marketDataClient;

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
            final @Autowired com.soliscode.market.session.MarketStateManager marketStateManager,
            final @Autowired MediaDriver mediaDriver,
            final @Autowired org.springframework.context.ConfigurableApplicationContext ctx,
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env, marketStateManager, mediaDriver, ctx);
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);
        if (testResetService != null) {
            testResetService.resetAll();
        }
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    private static String uniqueId() {
        return "MC-" + UUID.randomUUID();
    }

    /// Builds a `35=q OrderMassCancelRequest` with
    /// `MassCancelRequestType='1' (CancelOrdersForASecurity)` for the
    /// given symbol.
    private static Encoder massCancelPerSecurity(final String clOrdId, final String symbol) {
        return ArtioOrderMassCancelRequestBuilder.create()
                .clOrdId(clOrdId)
                .massCancelRequestType('1')
                .symbol(symbol)
                .build();
    }

    /// T-0219 (findings 5 and 6) — while an auction is inside its cancel-freeze window the
    /// matching engine refuses cancels. A participant's cancel request is answered with an
    /// `OrderCancelReject` ("Auction freeze in effect") and the order stays open; a mass
    /// cancel's per-order cancels are refused silently (no report says the order was rejected
    /// or cancelled) and the `35=r` summary still arrives without waiting for the
    /// confirmation timeout.
    @Test
    @DisplayName("cancels refused in the auction freeze are rejected and the mass cancel still completes")
    void cancelsRefusedInTheAuctionFreezeAreRejectedAndTheMassCancelStillCompletes(
            final @Autowired com.soliscode.market.app.config.TradingScheduler scheduler) {
        String orderId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("50")
                .build(), orderId);
        FixView ack = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(ack).isNew();

        // An auction collecting with its uncross a minute away: inside the 10-minute window.
        scheduler.transition(1, com.soliscode.market.api.TradingState.INTRADAY_AUCTION,
                com.soliscode.market.api.AuctionSubPhase.COLLECTING,
                System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60));
        java.util.concurrent.locks.LockSupport.parkNanos(
                java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(300));
        try {
            String cancelId = uniqueId();
            orderEntryClient.send(com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder.create()
                    .origClOrdId(orderId).clOrdId(cancelId).symbol("AAPL").side('1').build(), cancelId);
            FixView reject = orderEntryClient.awaitOrderCancelReject(cancelId, TIMEOUT);

            org.assertj.core.api.Assertions.assertThat(reject.getChar(434)).isEqualTo('1');
            org.assertj.core.api.Assertions.assertThat(reject.getInt(102)).isEqualTo(99);
            org.assertj.core.api.Assertions.assertThat(reject.getString(58)).isEqualTo("Auction freeze in effect");
            org.assertj.core.api.Assertions.assertThat(reject.getChar(39)).as("still open").isEqualTo('0');
            org.assertj.core.api.Assertions.assertThat(reject.getString(37)).isEqualTo(ack.getString(37));
            org.assertj.core.api.Assertions.assertThat(reject.getString(41)).isEqualTo(orderId);

            // A cancel/replace in the same window is refused by the matching engine as well,
            // and the session undoes the rename: the reject names the order by its own ClOrdID.
            String replaceId = uniqueId();
            orderEntryClient.send(
                    com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder.create()
                            .origClOrdId(orderId).clOrdId(replaceId).symbol("AAPL").side('1').orderType('2')
                            .quantity(new java.math.BigDecimal("100")).price(new java.math.BigDecimal("51"))
                            .build(), replaceId);
            FixView replaceReject = orderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);
            org.assertj.core.api.Assertions.assertThat(replaceReject.getChar(434)).isEqualTo('2');
            org.assertj.core.api.Assertions.assertThat(replaceReject.getInt(102)).isEqualTo(99);
            org.assertj.core.api.Assertions.assertThat(replaceReject.getString(58))
                    .isEqualTo("Auction freeze in effect");
            org.assertj.core.api.Assertions.assertThat(replaceReject.getString(41)).isEqualTo(orderId);
            org.assertj.core.api.Assertions.assertThat(replaceReject.getString(37)).isEqualTo(ack.getString(37));

            // A mass cancel in the same window: its cancel for the order is refused too.
            orderEntryClient.clearCaptured();
            String massCancelId = uniqueId();
            orderEntryClient.send(massCancelPerSecurity(massCancelId, "AAPL"));
            FixView massCancelReport = orderEntryClient.awaitMessage("r", java.time.Duration.ofSeconds(5));
            org.assertj.core.api.Assertions.assertThat(massCancelReport.getString(FixTags.CL_ORD_ID))
                    .isEqualTo(massCancelId);
            for (final FixView message : orderEntryClient.capturedMessages()) {
                org.assertj.core.api.Assertions.assertThat(message.msgType())
                        .as("no execution report: the order was neither cancelled nor rejected")
                        .isNotEqualTo("8");
            }
        } finally {
            scheduler.transition(1, com.soliscode.market.api.TradingState.CONTINUOUS,
                    com.soliscode.market.api.AuctionSubPhase.NONE);
        }
    }

    /// T-0219 (finding 8) — a cancel/replace that would need a price level beyond the book's
    /// limit is refused by the matching engine before the order leaves the book: the
    /// participant gets an `OrderCancelReject` and the order is still there, cancellable by
    /// its own ClOrdID. (This context limits the book to 8 levels.)
    @Test
    @DisplayName("replace beyond the price level limit is rejected and the order is not lost")
    void replaceBeyondThePriceLevelLimitIsRejectedAndTheOrderIsNotLost() {
        // Two orders share the level at 50; seven more levels below it fill the book's limit.
        String orderId = uniqueId();
        for (final String[] order : new String[][] {
            {orderId, "50"}, {uniqueId(), "50"}, {uniqueId(), "49"}, {uniqueId(), "48"}, {uniqueId(), "47"},
            {uniqueId(), "46"}, {uniqueId(), "45"}, {uniqueId(), "44"}, {uniqueId(), "43"}}) {
            orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(order[0]).symbol("AAPL")
                    .side('1').orderType('2').timeInForce('0')
                    .quantity("10").price(order[1])
                    .build(), order[0]);
            assertThat(orderEntryClient.awaitExecReport(order[0], TIMEOUT)).isNew();
        }

        // Moving the order to 51 needs a ninth level; it shares its own, so none is freed.
        String replaceId = uniqueId();
        orderEntryClient.send(
                com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder.create()
                        .origClOrdId(orderId).clOrdId(replaceId).symbol("AAPL").side('1').orderType('2')
                        .quantity(new java.math.BigDecimal("10")).price(new java.math.BigDecimal("51"))
                        .build(), replaceId);
        FixView reject = orderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(reject.getChar(434)).isEqualTo('2');
        org.assertj.core.api.Assertions.assertThat(reject.getInt(102)).isEqualTo(99);
        org.assertj.core.api.Assertions.assertThat(reject.getString(58)).isEqualTo("Price level limit reached");
        org.assertj.core.api.Assertions.assertThat(reject.getChar(39)).as("still open").isEqualTo('0');
        org.assertj.core.api.Assertions.assertThat(reject.getString(41)).isEqualTo(orderId);

        // The order was not lost: it is cancelled by its own ClOrdID.
        String cancelId = uniqueId();
        orderEntryClient.send(com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(orderId).clOrdId(cancelId).symbol("AAPL").side('1').build(), cancelId);
        FixView cancelled = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(cancelled).isCancelled();
        org.assertj.core.api.Assertions.assertThat(cancelled.getString(41)).isEqualTo(orderId);
    }

    /// T-0222 — a new order that would need a price level beyond the book's limit is rejected
    /// with an `ExecutionReport` naming the limit. It used to throw on the matching thread and
    /// the participant got no reply. An order at a level that exists is still accepted, and one
    /// that trades completely on entry is unaffected. (This context limits the book to 8 levels.)
    @Test
    @DisplayName("new order beyond the price level limit is rejected and others are unaffected")
    void newOrderBeyondThePriceLevelLimitIsRejectedAndOthersAreUnaffected() {
        // Eight bid levels: the book is at its limit.
        for (int price = 50; price > 42; price--) {
            String id = uniqueId();
            orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id).symbol("AAPL").side('1').orderType('2').timeInForce('0')
                    .quantity("10").price(Integer.toString(price)).build(), id);
            assertThat(orderEntryClient.awaitExecReport(id, TIMEOUT)).isNew();
        }

        // A ninth level, on either side, cannot be created.
        for (final String[] order : new String[][] {{"1", "42"}, {"2", "60"}}) {
            String id = uniqueId();
            orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id).symbol("AAPL").side(order[0].charAt(0)).orderType('2').timeInForce('0')
                    .quantity("10").price(order[1]).build(), id);
            FixView rejected = orderEntryClient.awaitExecReport(id, TIMEOUT);
            org.assertj.core.api.Assertions.assertThat(rejected.getChar(150)).as("ExecType").isEqualTo('8');
            org.assertj.core.api.Assertions.assertThat(rejected.getChar(39)).as("OrdStatus").isEqualTo('8');
            org.assertj.core.api.Assertions.assertThat(rejected.getString(58))
                    .isEqualTo("Price level limit reached for this instrument");
            org.assertj.core.api.Assertions.assertThat(rejected.getInt(103)).as("OrdRejReason").isEqualTo(99);
        }

        // An order at a level that exists is accepted.
        String sameLevel = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sameLevel).symbol("AAPL").side('1').orderType('2').timeInForce('0')
                .quantity("10").price("47").build(), sameLevel);
        assertThat(orderEntryClient.awaitExecReport(sameLevel, TIMEOUT)).isNew();

        // A sell at 50 for the whole of the best bid trades completely and never rests.
        String taker = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(taker).symbol("AAPL").side('2').orderType('2').timeInForce('0')
                .quantity("10").price("50").build(), taker);
        FixView filled = orderEntryClient.awaitExecReportWithType(taker, 'F', TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(filled.getChar(39)).as("fully filled").isEqualTo('2');

        // That freed the level at 50: a new level can now be created.
        String newLevel = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(newLevel).symbol("AAPL").side('1').orderType('2').timeInForce('0')
                .quantity("10").price("42").build(), newLevel);
        assertThat(orderEntryClient.awaitExecReport(newLevel, TIMEOUT)).isNew();
    }

    @Test
    @DisplayName("confirmed per security 35r emitted after all er 4 reports")
    void confirmedPerSecurity35rEmittedAfterAllEr4Reports() throws Exception {
        // Seed two resting buy orders for AAPL.
        String orderA = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderA).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("50")
                .build(), orderA);
        assertThat(orderEntryClient.awaitExecReport(orderA, TIMEOUT)).isNew();

        String orderB = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderB).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("200").price("49")
                .build(), orderB);
        assertThat(orderEntryClient.awaitExecReport(orderB, TIMEOUT)).isNew();

        // Clear captured so the assertions below see only the
        // mass-cancel response stream.
        orderEntryClient.clearCaptured();

        // Send 35=q per-security for AAPL.
        String massCancelId = uniqueId();
        orderEntryClient.send(massCancelPerSecurity(massCancelId, "AAPL"));

        // Wait for the 35=r summary — by spec it arrives AFTER both
        // per-order ER=4 reports under CONFIRMED.
        FixView massCancelReport = orderEntryClient.awaitMessage("r", TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(massCancelReport.getString(FixTags.CL_ORD_ID))
                .isEqualTo(massCancelId);
        org.assertj.core.api.Assertions.assertThat(massCancelReport.getChar(FixTags.MASS_CANCEL_RESPONSE))
                .isEqualTo('1');
        org.assertj.core.api.Assertions.assertThat(massCancelReport.getInt(FixTags.TOTAL_AFFECTED_ORDERS))
                .isEqualTo(2);

        // Spin briefly until both ER=4s land in the captured stream.
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        int er4SeenSoFar = 0;
        while (er4SeenSoFar < 2 && System.nanoTime() < deadline) {
            er4SeenSoFar = countEr4(orderEntryClient.capturedMessages());
            if (er4SeenSoFar < 2) {
                java.util.concurrent.locks.LockSupport.parkNanos(
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(20));
            }
        }

        // Verify ordering: every ExecType=4 report must precede the
        // 35=r summary in the captured-message stream.
        List<FixView> captured = orderEntryClient.capturedMessages();
        int massCancelIdx = -1;
        int er4Count = 0;
        int lastEr4Idx = -1;
        for (int i = 0; i < captured.size(); i++) {
            FixView m = captured.get(i);
            String msgType = m.msgType();
            if ("r".equals(msgType)) {
                massCancelIdx = i;
            } else if ("8".equals(msgType)
                    && m.isSetField(FixTags.EXEC_TYPE)
                    && m.getChar(FixTags.EXEC_TYPE) == '4') {
                er4Count++;
                lastEr4Idx = i;
            }
        }
        org.assertj.core.api.Assertions.assertThat(er4Count).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThat(massCancelIdx).isPositive();
        org.assertj.core.api.Assertions.assertThat(massCancelIdx).isGreaterThan(lastEr4Idx);
    }

    private static int countEr4(final List<FixView> captured) {
        int n = 0;
        for (final FixView m : captured) {
            String msgType = m.msgType();
            if ("8".equals(msgType)
                    && m.isSetField(FixTags.EXEC_TYPE)
                    && m.getChar(FixTags.EXEC_TYPE) == '4') {
                n++;
            }
        }
        return n;
    }
}
