/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 2: Topology-C port of
/// `MarketPhasesAuctionsSystemTest`. Drives the auction lifecycle through
/// `TradingScheduler` programmatic transitions and asserts FIX-wire behavior
/// across the Aeron primary↔relay split. Uses `subscribeIncremental` /
/// `awaitIncremental` (the topology-c-relay profile has incremental MD on).
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCMarketPhasesAuctionsSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// AON owned by this test class (T-0015 instrument allocation, id 27 in
    /// `application-topology-c-primary.yml`).
    private static final String SYMBOL = "AON";
    private static final int INSTRUMENT_ID = 27;

    private static TradingScheduler scheduler() {
        return primaryContext().getBean(TradingScheduler.class);
    }

    @AfterEach
    void restoreState() {
        // Reset trading state to CONTINUOUS so the next test starts clean.
        // TestResetService.resetAll() does NOT touch SessionTradingStateCache,
        // so explicit transition is required here.
        scheduler().transition(INSTRUMENT_ID, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        pause(200);
    }

    /// AC-MP-08: orders submitted during the COLLECTING sub-phase must not
    /// fill immediately. Both sides receive ExecType='0'; fills only emit
    /// after `triggerOpeningAuctionUncrossing`.
    @Test
    @DisplayName("auction collection holds orders no immediate fill")
    void auctionCollectionHoldsOrdersNoImmediateFill() {
        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("100").build());
        FixView buyAck = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(execType(buyAck))
                .as("buy should be acknowledged (not filled) during COLLECTING")
                .isEqualTo('0');

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("100").price("100").build());
        FixView sellAck = artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);
        assertThat(execType(sellAck))
                .as("sell should be acknowledged (not filled) during COLLECTING")
                .isEqualTo('0');

        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(execType(buyFill))
                .as("buyer should fill after uncrossing")
                .isEqualTo('F');

        FixView sellFill = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(execType(sellFill))
                .as("seller should fill after uncrossing")
                .isEqualTo('F');
    }

    /// AC-IMD-18: after auction uncrossing, the market-data layer must emit
    /// a 35=X delta reflecting the post-auction state (book went empty).
    @Test
    @DisplayName("auction uncrossing emits market data update after fills AC IMD 18")
    void auctionUncrossingEmitsMarketDataUpdateAfterFillsAcImd18() throws Exception {
        artioMarketDataClient.subscribeIncremental(SYMBOL);
        FixView baseline = artioMarketDataClient.awaitSnapshot(SYMBOL, TIMEOUT);
        assertThat(baseline.msgType())
                .as("initial subscription delivers 35=W baseline")
                .isEqualTo("W");

        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("100").build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("100").price("100").build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Drain MD events from the resting phase so the post-uncross delta
        // stands alone. T-0131: `drainAndClear` on the Artio MD client also
        // unsubscribes (the bridge's per-(session,instrumentId) registry
        // must be evicted before a fresh subscribe re-registers), so
        // re-subscribe afterwards and consume the resulting baseline 35=W
        // so the next `awaitIncremental` matches the post-uncross 35=X
        // delta only.
        artioMarketDataClient.drainAndClear(Duration.ofMillis(300));
        artioMarketDataClient.subscribeIncremental(SYMBOL);
        artioMarketDataClient.awaitSnapshot(SYMBOL, TIMEOUT);

        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(execType(buyFill))
                .as("buyer fills at uncrossing")
                .isEqualTo('F');
        FixView sellFill = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(execType(sellFill))
                .as("seller fills at uncrossing")
                .isEqualTo('F');

        FixView mdUpdate = artioMarketDataClient.awaitIncremental(SYMBOL, TIMEOUT);
        assertThat(mdUpdate).as("35=X market-data delta emitted after auction fills").isNotNull();
        assertThat(mdUpdate.msgType())
                .as("post-auction market-data message is 35=X")
                .isEqualTo("X");
    }

    /// Market orders submitted during PRE_OPEN must be rejected at the
    /// session layer (PreTradeValidator step 9).
    @Test
    @DisplayName("non matching phase rejects market order")
    void nonMatchingPhaseRejectsMarketOrder() {
        scheduler().triggerPreOpen(INSTRUMENT_ID);
        pause(100);

        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol(SYMBOL).side('1').orderType('1') // '1'=MARKET
                .quantity("50").build());
        FixView response = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(execType(response))
                .as("market order rejected during PRE_OPEN")
                .isEqualTo('8');
    }

    /// IOC orders submitted during auction COLLECTING must be rejected.
    @Test
    @DisplayName("auction collection rejects ioc order")
    void auctionCollectionRejectsIocOrder() {
        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol(SYMBOL).side('1').orderType('2').timeInForce('3')
                .quantity("50").price("100").build());
        FixView response = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(execType(response))
                .as("IOC order rejected during auction COLLECTING")
                .isEqualTo('8');
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char execType(final FixView view) {
        if (!view.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType (tag 150) not set on " + view);
        }
        return view.getString(FixTags.EXEC_TYPE).charAt(0);
    }

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }
}
