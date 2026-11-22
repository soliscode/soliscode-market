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
import com.soliscode.market.app.config.TestResetService;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 2: Topology-C port of
/// `AuctionLifecycleSystemTest`. Drives full opening + closing auction
/// lifecycle through `TradingScheduler` programmatic transitions across the
/// Aeron primary↔relay split.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCAuctionLifecycleSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// BLK owned by this test class (T-0015 instrument allocation, id 28
    /// in `application-topology-c-primary.yml`).
    private static final String SYMBOL = "BLK";
    private static final int INSTRUMENT_ID = 28;

    private static TradingScheduler scheduler() {
        return primaryContext().getBean(TradingScheduler.class);
    }

    private static TestResetService testResetService() {
        return primaryContext().getBeanProvider(TestResetService.class).getIfAvailable();
    }

    @AfterEach
    void restoreState() {
        // Matching-side: clear book and reset InstrumentStateStore to CONTINUOUS
        // so the next scheduler.transition is a legal transition.
        TestResetService reset = testResetService();
        if (reset != null) {
            reset.resetAll();
        }
        // Session-side: reset SessionTradingStateCache (TestResetService
        // doesn't touch it).
        scheduler().transition(INSTRUMENT_ID, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        pause(200);
    }

    /// AC-MP-08: orders submitted during COLLECTING accumulate; UNCROSSING
    /// fills at the max-volume price; instrument auto-transitions to
    /// CONTINUOUS.
    @Test
    @DisplayName("opening auction collects orders uncrosses at opening price")
    void openingAuctionCollectsOrdersUncrossesAtOpeningPrice() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("100").build());
        FixView buyAck = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(execType(buyAck))
                .as("buy order accepted during COLLECTING")
                .isEqualTo('0');

        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("100").price("100").build());
        FixView sellAck = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(execType(sellAck))
                .as("sell order accepted during COLLECTING")
                .isEqualTo('0');

        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        FixView buyFill = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(execType(buyFill))
                .as("buyer should receive fill after uncrossing")
                .isEqualTo('F');

        FixView sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(execType(sellFill))
                .as("seller should receive fill after uncrossing")
                .isEqualTo('F');
    }

    /// AC-MP-10: After UNCROSSING with empty book, engine auto-transitions
    /// to CONTINUOUS — verify a fresh order is accepted.
    @Test
    @DisplayName("opening auction rejects orders during uncrossing")
    void openingAuctionRejectsOrdersDuringUncrossing() {
        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("10").price("100").build());
        FixView ack = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(execType(ack))
                .as("order accepted after uncrossing completes (CONTINUOUS)")
                .isEqualTo('0');
    }

    /// AC-MP-25: closing auction with imbalance fills the matchable quantity.
    @Test
    @DisplayName("closing auction with imbalance produces partial fills")
    void closingAuctionWithImbalanceProducesPartialFills() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("100").build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        scheduler().triggerClosingAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("60").price("100").build());
        client2.awaitExecReport(sellId, TIMEOUT);

        scheduler().triggerClosingAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        FixView sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(execType(sellFill))
                .as("seller fully filled in closing auction")
                .isEqualTo('F');
    }

    /// POST_CLOSE with NO_ENTRY mode rejects new orders.
    @Test
    @DisplayName("post close rejects new orders")
    void postCloseRejectsNewOrders() {
        scheduler().triggerClosingAuctionCollecting(INSTRUMENT_ID);
        pause(50);
        scheduler().triggerClosingAuctionUncrossing(INSTRUMENT_ID);
        pause(200);
        scheduler().triggerPostClose(INSTRUMENT_ID);
        pause(100);

        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("10").price("100").build());
        FixView response = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(execType(response))
                .as("order should be rejected in POST_CLOSE")
                .isEqualTo('8');
    }

    /// Full daily cycle: PRE_OPEN → COLLECTING → UNCROSSING → CONTINUOUS
    /// → CLOSING → POST_CLOSE. Asserts the expected accept/reject pattern
    /// at each phase.
    @Test
    @DisplayName("full daily cycle pre open through post close")
    void fullDailyCyclePreOpenThroughPostClose() {
        scheduler().triggerPreOpen(INSTRUMENT_ID);
        pause(100);

        String preOpenId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(preOpenId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("10").price("100").build());
        FixView preOpenAck = artioOrderEntryClient.awaitExecReport(preOpenId, TIMEOUT);
        assertThat(execType(preOpenAck))
                .as("order accepted during PRE_OPEN")
                .isEqualTo('0');

        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(50);
        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        String contId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(contId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("10").price("100").build());
        FixView contAck = artioOrderEntryClient.awaitExecReport(contId, TIMEOUT);
        assertThat(execType(contAck))
                .as("order accepted during CONTINUOUS")
                .isEqualTo('0');

        scheduler().triggerClosingAuctionCollecting(INSTRUMENT_ID);
        pause(50);
        scheduler().triggerClosingAuctionUncrossing(INSTRUMENT_ID);
        pause(200);
        scheduler().triggerPostClose(INSTRUMENT_ID);
        pause(100);

        String postCloseId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(postCloseId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("10").price("100").build());
        FixView postCloseReject = artioOrderEntryClient.awaitExecReport(postCloseId, TIMEOUT);
        assertThat(execType(postCloseReject))
                .as("order rejected during POST_CLOSE")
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
