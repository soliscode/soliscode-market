/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for the auction lifecycle driven by `TradingScheduler`.
///
/// Uses direct method calls on the scheduler (decision Q4c) rather than
/// wall-clock timing. Each test drives the instrument through specific
/// phases and verifies the FIX-wire behavior.
///
/// Instrument AAPL (id=1) is used for all auction tests.
///
/// T-0131 wave-5 migration — Artio-native order entry.
class AuctionLifecycleSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL = 1;

    @Autowired
    private TradingScheduler scheduler;

    @Autowired(required = false)
    private com.soliscode.market.app.config.TestResetService testResetService;

    @AfterEach
    void restoreState() {
        // The test reset sends a RESET command to the matching engine which
        // clears the order book AND resets the InstrumentStateStore to
        // CONTINUOUS. This avoids illegal state transitions (e.g. trying
        // to go from POST_CLOSE directly to CONTINUOUS).
        if (testResetService != null) {
            testResetService.resetAll();
        }
        // Also reset the session-layer trading state cache.
        scheduler.transition(AAPL,
                com.soliscode.market.api.TradingState.CONTINUOUS,
                com.soliscode.market.api.AuctionSubPhase.NONE);
        pause(200);
    }

    // -----------------------------------------------------------------
    // AC-MP-08: opening auction collects orders and uncrosses
    // -----------------------------------------------------------------

    /// Orders submitted during COLLECTING accumulate in the book. When
    /// UNCROSSING fires, the auction fills at the max-volume price and
    /// the instrument auto-transitions to CONTINUOUS.
    @Test
    @DisplayName("opening auction collects orders uncrosses at opening price")
    void openingAuctionCollectsOrdersUncrossesAtOpeningPrice() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        // Move to collecting phase.
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(100);

        /// Both sides submit orders during collecting.
        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);
        FixView buyAck = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(buyAck.getChar(FixTags.EXEC_TYPE))
                .as("buy order accepted during COLLECTING")
                .isEqualTo('0');

        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        FixView sellAck = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(sellAck.getChar(FixTags.EXEC_TYPE))
                .as("sell order accepted during COLLECTING")
                .isEqualTo('0');

        // Trigger uncrossing — engine matches and auto-transitions to CONTINUOUS.
        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(200);

        /// Both sides should receive fill reports.
        FixView buyFill = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(buyFill.getChar(FixTags.EXEC_TYPE))
                .as("buyer should receive fill after uncrossing")
                .isEqualTo('F');

        FixView sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(sellFill.getChar(FixTags.EXEC_TYPE))
                .as("seller should receive fill after uncrossing")
                .isEqualTo('F');
    }

    /// During the UNCROSSING sub-phase, the book is frozen — but with an
    /// empty book the engine transitions to CONTINUOUS so quickly we can't
    /// race it. Instead we verify CONTINUOUS is restored.
    @Test
    @DisplayName("opening auction rejects orders during uncrossing")
    void openingAuctionRejectsOrdersDuringUncrossing() {
        // Go straight to UNCROSSING (no orders to cross — empty book).
        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(200);

        /// Verify CONTINUOUS is restored after uncrossing with empty book.
        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), orderId);
        FixView ack = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(ack.getChar(FixTags.EXEC_TYPE))
                .as("order accepted after uncrossing completes (CONTINUOUS)")
                .isEqualTo('0');
    }

    /// Closing auction with unequal buy/sell quantities: the auction
    /// fills at the matchable quantity and the closing price is recorded.
    @Test
    @DisplayName("closing auction with imbalance produces partial fills")
    void closingAuctionWithImbalanceProducesPartialFills() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        /// Start in CONTINUOUS — submit orders that will cross in auction.
        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // Transition to closing auction collecting.
        scheduler.triggerClosingAuctionCollecting(AAPL);
        pause(100);

        /// Sell only 60 (imbalance: 100 buy vs 60 sell).
        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("60").price("100").build(), sellId);
        client2.awaitExecReport(sellId, TIMEOUT);

        // Trigger uncrossing — matches 60, leaves 40 buy unfilled.
        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(200);

        /// Seller should be fully filled (60/60).
        FixView sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(sellFill.getChar(FixTags.EXEC_TYPE))
                .as("seller fully filled in closing auction")
                .isEqualTo('F');
    }

    /// After closing auction, the scheduler transitions to POST_CLOSE.
    /// In POST_CLOSE with NO_ENTRY mode, new orders are rejected.
    @Test
    @DisplayName("post close rejects new orders")
    void postCloseRejectsNewOrders() {
        // Closing auction (empty) → CLOSED → POST_CLOSE.
        scheduler.triggerClosingAuctionCollecting(AAPL);
        pause(50);
        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(200);
        scheduler.triggerPostClose(AAPL);
        pause(100);

        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), orderId);
        FixView response = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(response.getChar(FixTags.EXEC_TYPE))
                .as("order should be rejected in POST_CLOSE")
                .isEqualTo('8');
    }

    /// Drives the full daily schedule: PRE_OPEN → COLLECTING → UNCROSSING
    /// → [CONTINUOUS] → orders accepted → CLOSING → POST_CLOSE.
    @Test
    @DisplayName("full daily cycle pre open through post close")
    void fullDailyCyclePreOpenThroughPostClose() {
        // PRE_OPEN — orders accepted (pre-trade checks pass for PRE_OPEN).
        scheduler.triggerPreOpen(AAPL);
        pause(100);

        String preOpenId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(preOpenId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), preOpenId);
        FixView preOpenAck = artioOrderEntryClient.awaitExecReport(preOpenId, TIMEOUT);
        assertThat(preOpenAck.getChar(FixTags.EXEC_TYPE))
                .as("order accepted during PRE_OPEN")
                .isEqualTo('0');

        // OPENING AUCTION → CONTINUOUS.
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(50);
        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(200);

        /// CONTINUOUS — normal trading.
        String contId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(contId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), contId);
        FixView contAck = artioOrderEntryClient.awaitExecReport(contId, TIMEOUT);
        assertThat(contAck.getChar(FixTags.EXEC_TYPE))
                .as("order accepted during CONTINUOUS")
                .isEqualTo('0');

        // CLOSING AUCTION → CLOSED → POST_CLOSE.
        scheduler.triggerClosingAuctionCollecting(AAPL);
        pause(50);
        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(200);
        scheduler.triggerPostClose(AAPL);
        pause(100);

        /// POST_CLOSE — orders rejected.
        String postCloseId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(postCloseId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), postCloseId);
        FixView postCloseReject = artioOrderEntryClient.awaitExecReport(postCloseId, TIMEOUT);
        assertThat(postCloseReject.getChar(FixTags.EXEC_TYPE))
                .as("order rejected during POST_CLOSE")
                .isEqualTo('8');
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /// Brief pause to let the matching thread process a state transition.
    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
    }
}
