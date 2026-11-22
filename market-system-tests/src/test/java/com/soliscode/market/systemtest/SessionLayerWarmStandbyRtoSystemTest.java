/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.matching.InstrumentProcessor;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0130 — session-layer warm-standby **RTO measurement** (in-JVM).
///
/// Measures the *promotion* component of failover RTO: the wall-clock time
/// from a (planned) lease loss to the standby-promoted process accepting its
/// first new order. This is the portion of RTO that excludes the lease-TTL
/// expiry wait — the dominant term of an *unplanned* (crash) failover, which
/// per constitution **N-11** is "bounded by lease TTL". Full unplanned RTO is
/// therefore approximately `lease_TTL + (the number measured here)`.
///
/// **Why in-JVM and not a real-kill container test.** The container-based
/// real-SIGKILL variant (`SessionLayerWarmStandbyRtoIT`, market-container-tests)
/// is written and ready but `@Disabled` pending **T-0138** — the app's
/// `topology-c-primary` standalone/container deployment is currently broken
/// (a `codec` bean collision under production's `allow-bean-definition-overriding=false`,
/// plus missing runtime config). This in-JVM test boots the app in-process via
/// `@SpringBootTest` (Topology B, persistence on) and exercises the same
/// matching-layer promotion path (Feature 012) the failover relies on, using
/// the lease-release/re-acquire simulation established by
/// `MatchingHaFailoverSystemTest`.
///
/// **What this does NOT cover** (by design, deferred):
/// - real OS process kill + TCP reconnect to the standby's OE acceptor — T-0138;
/// - sub-second + zero participant reconnect (virtual-IP handoff) — Path-B / T-0137;
/// - the lease-TTL expiry wait of an unplanned failover — second-scale, etcd-bound.
@Tag("system")
class SessionLayerWarmStandbyRtoSystemTest extends TopologyBSystemTest {

    private static final Logger LOG =
            LoggerFactory.getLogger(SessionLayerWarmStandbyRtoSystemTest.class);

    private static final String SYMBOL = "AAPL";
    private static final java.time.Duration TIMEOUT = java.time.Duration.ofSeconds(20);

    /// Envelope for the promotion-only RTO (no TTL wait): the in-process
    /// promotion signal + first-order accept must complete well under a second.
    /// Generous to absorb @SpringBootTest scheduling jitter; the actual number
    /// is logged on every run (`PERF session.rto`).
    private static final long PROMOTION_RTO_BOUND_NANOS = TimeUnit.SECONDS.toNanos(2);

    @Autowired
    @Qualifier("matchingLeaseManager")
    private LeaseManager leaseManager;

    @Autowired
    private MatchingInstruments matchingInstruments;

    @BeforeEach
    void resetCaptured() {
        artioOrderEntryClient.clearCaptured();
    }

    /// Clean state: a single resting order, then promote and measure RTO.
    @Test
    @DisplayName("planned failover promotion rto clean state")
    void plannedFailoverPromotionRtoCleanState() {
        placeResting(uid(), "50");
        long rtoNanos = promoteAndMeasureRto();
        logAndAssert("clean-state", rtoNanos);
    }

    /// Under load: several resting orders across the book, then promote.
    /// Approximates the "kill mid-batch" container scenario — promotion with
    /// non-trivial in-memory order state to carry across.
    @Test
    @DisplayName("planned failover promotion rto under load")
    void plannedFailoverPromotionRtoUnderLoad() {
        for (int i = 0; i < 25; i++) {
            placeResting(uid(), Integer.toString(40 + i));
        }
        long rtoNanos = promoteAndMeasureRto();
        logAndAssert("under-load", rtoNanos);
    }

    /// After high volume: push a larger order count to grow matching state
    /// (the "kill during snapshot" analogue — promotion with substantial state).
    @Test
    @DisplayName("planned failover promotion rto after high volume")
    void plannedFailoverPromotionRtoAfterHighVolume() {
        for (int i = 0; i < 100; i++) {
            // Spread across prices so they rest rather than cross.
            placeResting(uid(), Integer.toString(10 + (i % 30)));
        }
        long rtoNanos = promoteAndMeasureRto();
        logAndAssert("after-high-volume", rtoNanos);
    }

    // ---- helpers ---------------------------------------------------------

    /// Places a resting buy limit order at {@code price} and awaits its NEW ack.
    private void placeResting(final String clOrdId, final String price) {
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol(SYMBOL).side('1')
                .orderType('2').quantity("10").price(price)
                .build(), clOrdId);
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT)).isNew();
    }

    /// Simulates a planned failover (lease release -> re-acquire -> promote all
    /// processors) and returns the RTO in nanoseconds: from the moment of lease
    /// loss to the first new order being accepted on the promoted process.
    private long promoteAndMeasureRto() {
        long start = System.nanoTime();

        long token = leaseManager.currentFencingToken();
        leaseManager.release(token);
        long newToken = leaseManager.tryAcquire();
        assertThat(newToken).as("standby re-acquires the lease").isGreaterThanOrEqualTo(0);
        for (final InstrumentProcessor proc : instrumentProcessors()) {
            proc.setPromotionPending();
        }
        waitForPromotionProcessed();

        // First new order accepted post-promotion = "serving again".
        String clOrdId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol(SYMBOL).side('1')
                .orderType('2').quantity("10").price("5")
                .build(), clOrdId);
        FixView ack = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(ack).isNew();

        return System.nanoTime() - start;
    }

    private void logAndAssert(final String scenario, final long rtoNanos) {
        long rtoMs = TimeUnit.NANOSECONDS.toMillis(rtoNanos);
        LOG.info("PERF session.rto path=planned-promotion scenario={} rto_ms={} "
                + "(full unplanned RTO ~= lease_TTL + this)", scenario, rtoMs);
        assertThat(rtoNanos)
                .as("promotion-only RTO bounded (excludes lease-TTL expiry wait; N-11)")
                .isLessThan(PROMOTION_RTO_BOUND_NANOS);
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /// Busy-waits (up to 500 ms) until every InstrumentProcessor has cleared its
    /// promotion-pending flag — i.e. the matching threads have processed the
    /// promotion. Mirrors `MatchingHaFailoverSystemTest`.
    private void waitForPromotionProcessed() {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        while (System.nanoTime() < deadline) {
            boolean allProcessed = true;
            for (final InstrumentProcessor proc : instrumentProcessors()) {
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
