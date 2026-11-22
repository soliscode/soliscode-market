/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.matching.InstrumentProcessor;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.matching.StandbyLagMonitor;
import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for matching-layer HA failover (Feature 012).
///
/// Validates the single-process promotion path: lease held, release,
/// re-acquire, verify state preserved. The key validation is that
/// `onLeaseAcquired()` does not corrupt state and that orders
/// survive the failover cycle.
///
/// Runs under Topology B (`MULTI_PROCESS_LOCAL` with persistence
/// enabled). A true dual-process failover test requires two JVMs
/// and is deferred to integration testing.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class MatchingHaFailoverSystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    @Qualifier("matchingLeaseManager")
    private LeaseManager leaseManager;

    @Autowired
    private MatchingInstruments matchingInstruments;

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// Places a resting order, simulates lease release and
    /// re-acquisition, then cancels the order to verify state
    /// survived the failover.
    @Test
    @DisplayName("should preserve orders after lease release and reacquire")
    void shouldPreserveOrdersAfterLeaseReleaseAndReacquire() {
        String clOrdId = uid();

        // 1. Place a resting buy limit order
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("50")
                .build(), clOrdId);
        FixView ack = artioOrderEntryClient.awaitExecReport(
                clOrdId, TIMEOUT);
        assertThat(ack).isNew();

        // 2. Release the lease (simulate primary loss)
        long token = leaseManager.currentFencingToken();
        leaseManager.release(token);

        // 3. Re-acquire the lease (simulate promotion)
        long newToken = leaseManager.tryAcquire();
        org.assertj.core.api.Assertions.assertThat(newToken)
                .isGreaterThanOrEqualTo(0);

        // Signal promotion to all processors
        for (final InstrumentProcessor proc : instrumentProcessors()) {
            proc.setPromotionPending();
        }

        // 4. Allow time for the matching thread to process
        //    the promotion flag
        waitForPromotionProcessed();

        // 5. Cancel the resting order — verifies state is intact
        String cancelId = uid();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId)
                .origClOrdId(clOrdId)
                .symbol("AAPL").side('1')
                .build(), cancelId);
        assertThat(artioOrderEntryClient.awaitExecReport(
                cancelId, TIMEOUT))
                .hasExecType('4');
    }

    /// Places a resting order, simulates failover, then sends a
    /// crossing order to verify matching still works after
    /// promotion.
    @Test
    @DisplayName("should match orders after promotion")
    void shouldMatchOrdersAfterPromotion() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOTBCLIENT2");
        String buyId = uid();

        // 1. Place a resting buy
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100")
                .build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // 2. Simulate failover cycle
        long token = leaseManager.currentFencingToken();
        leaseManager.release(token);
        leaseManager.tryAcquire();
        for (final InstrumentProcessor proc
                : instrumentProcessors()) {
            proc.setPromotionPending();
        }
        waitForPromotionProcessed();

        // 3. Send crossing sell — should produce a fill
        String sellId = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("100").price("100")
                .build(), sellId);

        FixView sellFill =
                client2.awaitExecReportWithType(
                        sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// Verifies that promotion with no resting orders does not
    /// cause errors (empty-state edge case).
    @Test
    @DisplayName("should handle promotion with no resting orders")
    void shouldHandlePromotionWithNoRestingOrders() {
        // Simulate failover cycle with empty book
        long token = leaseManager.currentFencingToken();
        leaseManager.release(token);
        leaseManager.tryAcquire();
        for (final InstrumentProcessor proc : instrumentProcessors()) {
            proc.setPromotionPending();
        }
        waitForPromotionProcessed();

        // Place an order after promotion — should work normally
        String clOrdId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("50").price("75")
                .build(), clOrdId);
        assertThat(artioOrderEntryClient.awaitExecReport(
                clOrdId, TIMEOUT)).isNew();
    }

    /// Constructs a `StandbyLagMonitor` with the live `InstrumentProcessor`
    /// instances and a synthetic tail position far ahead of any applied
    /// sequence number, then verifies that the lag-alert counter increments
    /// on each `checkLag()` call.
    ///
    /// This test validates the end-to-end wiring: real processors, real
    /// Agrona counters, and the lag-alert accumulation path exercised with
    /// actual runtime state.
    @Test
    void standbyLagAlertEmittedAboveThreshold() {
        int valuesLen = 64 * 64;
        int metadataLen = valuesLen * 4;
        CountersManager countersManager = new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(metadataLen)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(valuesLen)));
        int lagSequencesSlot = countersManager.allocate("test.lag.sequences");
        int lagAlertCounterSlot = countersManager.allocate("test.lag.alerts");

        // Tail far ahead → lag >> threshold for every live processor
        InstrumentProcessor[] procs =
                instrumentProcessors().toArray(new InstrumentProcessor[0]);
        StandbyLagMonitor monitor = new StandbyLagMonitor(
                () -> Long.MAX_VALUE / 2,
                procs,
                /*lagThreshold=*/ 1,
                /*checkIntervalMs=*/ 1000,
                countersManager,
                lagSequencesSlot,
                lagAlertCounterSlot);

        monitor.checkLag();
        long afterFirst = countersManager.getCounterValue(lagAlertCounterSlot);
        Assertions.assertThat(afterFirst)
                .as("alert counter emitted after first checkLag")
                .isGreaterThanOrEqualTo(1L);

        monitor.checkLag();
        long afterSecond = countersManager.getCounterValue(lagAlertCounterSlot);
        Assertions.assertThat(afterSecond)
                .as("alert counter accumulates across checkLag calls")
                .isGreaterThan(afterFirst);
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /// Busy-waits for the matching thread to process the
    /// promotion flag. Spins for up to 500ms, yielding on
    /// each iteration.
    private void waitForPromotionProcessed() {
        long deadline =
                System.currentTimeMillis() + 500;
        while (System.currentTimeMillis() < deadline) {
            // Check if any processor still has promotion
            // pending — once all have processed it, the
            // flag is cleared.
            boolean allProcessed = true;
            for (final InstrumentProcessor proc
                    : instrumentProcessors()) {
                if (proc.isPromotionPending()) {
                    allProcessed = false;
                    break;
                }
            }
            if (allProcessed) {
                return;
            }
            Thread.onSpinWait();
        }
    }

    /// T-0202: the matching layer has one processor per instrument, held by `MatchingInstruments`.
    private List<InstrumentProcessor> instrumentProcessors() {
        return List.of(matchingInstruments.all());
    }
}
