/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.containertests.phase2;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.containertests.HaContainerTestBase;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0130 — session-layer warm-standby RTO measurement under a **real
/// process kill** (SIGKILL) of the Topology-C matching-primary.
///
/// Each scenario boots a fresh four-container HA topology (etcd + primary +
/// standby + relay) with a short etcd lease TTL, drives order-entry traffic,
/// kills (or gracefully stops) the primary, waits for the standby to promote,
/// **re-points the OE client at the promoted standby's OE acceptor** (no
/// virtual-IP — the zero-reconnect handoff is Path-B / T-0137), sends a fresh
/// order, and measures the wall-clock RTO from failure to first accepted
/// order.
///
/// **What this asserts (and what it does not).** Lease config is integer
/// seconds with the validator `ttl >= 2 && heartbeat < ttl/2`, and the
/// matching standby's lease-acquire poll is heartbeat-bound (>= 1 s). So RTO
/// is *second-scale* and **bounded by the lease TTL + catch-up + reconnect**
/// (constitution N-11), not sub-second. The unplanned (kill) path waits out
/// the lease-expiry window; the planned (graceful release) path skips it and
/// is faster. Sub-second + zero participant reconnect is Path-B (T-0137).
/// These assertions are bounded *envelopes* (regression guards); the actual
/// measured RTO is logged on every run.
///
/// Docker-gated (`skip.container.tests`); run with
/// `mvn verify -pl market-container-tests -Dskip.container.tests=false`.
///
/// **@Disabled pending T-0138.** The harness here is complete (real SIGKILL,
/// standby-OE reconnect, RTO measurement), but `topology-c-primary` cannot
/// currently boot the production jar in a container — there is a `codec` bean
/// collision (`SessionTransportConfiguration` vs `MatchingTransportConfiguration`
/// in a combined session+matching process, with `allow-bean-definition-overriding=false`)
/// and the container needs valid runtime config. T-0138 fixes the deployment;
/// this test is then un-disabled. The *in-JVM* RTO measurement for T-0130 lives
/// in `SessionLayerWarmStandbyRtoSystemTest` (market-system-tests), which boots
/// the app in-process and runs today.
@Disabled("T-0138: topology-c-primary not yet container-deployable (codec bean "
        + "collision + runtime config). Harness is ready; un-disable when T-0138 lands.")
@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class SessionLayerWarmStandbyRtoIT extends HaContainerTestBase {

    private static final Logger LOG = LoggerFactory.getLogger(SessionLayerWarmStandbyRtoIT.class);

    private static final String SYMBOL = "TSLA";

    /// Short lease so the unplanned-failover lease-expiry wait is bounded.
    /// `ttl=4, heartbeat=1` satisfies the validator (`heartbeat < ttl/2`) while
    /// keeping a real (>= 1 s) heartbeat — `ttl=2` would force `heartbeat=0`.
    private static final int RTO_LEASE_TTL_SECONDS = 4;
    private static final int RTO_LEASE_HEARTBEAT_SECONDS = 1;

    private static final Duration PROMOTION_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration SYNC_TIMEOUT = Duration.ofSeconds(30);
    private static final int TRAFFIC_RATE_PER_SEC = 50;

    /// Bounded RTO envelopes (regression guards, not SLOs). Unplanned must
    /// absorb lease-expiry (TTL) + standby poll + the standby's own recovery /
    /// event-log catch-up + FIX reconnect; planned skips the TTL-expiry wait.
    private static final Duration UNPLANNED_RTO_BOUND = Duration.ofSeconds(40);
    private static final Duration PLANNED_RTO_BOUND = Duration.ofSeconds(30);

    @BeforeEach
    void bootTopology() throws Exception {
        startPhase2Containers(RTO_LEASE_TTL_SECONDS, RTO_LEASE_HEARTBEAT_SECONDS);
    }

    @AfterEach
    void teardownTopology() throws Exception {
        stopPhase2Containers();
    }

    /// Clean kill: traffic settles to quiescence, then the primary is killed.
    @Test
    @DisplayName("clean kill rto bounded")
    void cleanKillRtoBounded() {
        // Drive a settled batch of crossing orders and await all acks.
        driveCrossingBatch(20);

        // Confirm the standby has caught up before the kill.
        awaitStandbyLagBelow(0L, SYNC_TIMEOUT);

        long rtoNanos = killAndMeasureRto();
        logAndAssertUnplanned("clean-kill", rtoNanos);
    }

    /// Kill mid-batch: the primary is killed while a sustained ~50/s order
    /// stream is in flight (acks not awaited).
    @Test
    @DisplayName("kill mid batch rto bounded")
    void killMidBatchRtoBounded() throws InterruptedException {
        BackgroundTraffic traffic = new BackgroundTraffic();
        Thread t = new Thread(traffic, "rto-mid-batch-traffic");
        t.setDaemon(true);
        t.start();
        try {
            // Let the stream reach steady state mid-flight before killing.
            parkUntil(System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
            long rtoNanos = killAndMeasureRto();
            logAndAssertUnplanned("kill-mid-batch", rtoNanos);
        } finally {
            traffic.stop();
            t.join(SYNC_TIMEOUT.toMillis());
        }
    }

    /// Kill during snapshot: a large order volume is pushed to grow matching
    /// state (driving the periodic state snapshot) and the primary is killed
    /// immediately after, approximating a crash while snapshot machinery is
    /// active. Container boundaries preclude a precise mid-snapshot hook, so
    /// this is a representative timing variant, not a deterministic mid-write.
    @Test
    @DisplayName("kill during snapshot rto bounded")
    void killDuringSnapshotRtoBounded() {
        // High-volume burst to grow state / drive a snapshot, then kill at once.
        driveCrossingBatch(200);
        long rtoNanos = killAndMeasureRto();
        logAndAssertUnplanned("kill-during-snapshot", rtoNanos);
    }

    /// Planned failover: the primary is *gracefully* stopped (SIGTERM), so it
    /// voluntarily releases its etcd lease and the standby promotes on its next
    /// poll without waiting out the TTL-expiry window. Faster than the kill
    /// path, but still second-scale (integer-second poll granularity).
    @Test
    @DisplayName("planned graceful failover rto faster than unplanned bound")
    void plannedGracefulFailoverRtoFasterThanUnplannedBound() {
        driveCrossingBatch(20);
        awaitStandbyLagBelow(0L, SYNC_TIMEOUT);

        long killTime = System.nanoTime();
        triggerPrimaryGracefulStop(RTO_LEASE_TTL_SECONDS);
        long rtoNanos = awaitPromotionReconnectAndAccept(killTime);

        long rtoMs = TimeUnit.NANOSECONDS.toMillis(rtoNanos);
        LOG.info("PERF session.rto path=planned scenario=graceful-release rto_ms={}", rtoMs);
        assertThat(rtoNanos)
                .as("planned-failover RTO bounded (skips TTL-expiry wait)")
                .isLessThan(PLANNED_RTO_BOUND.toNanos());
    }

    // ---- helpers ---------------------------------------------------------

    /// SIGKILLs the primary and returns the RTO (kill -> first accepted order
    /// on the promoted standby).
    private long killAndMeasureRto() {
        long killTime = System.nanoTime();
        triggerPrimaryKill();
        return awaitPromotionReconnectAndAccept(killTime);
    }

    /// Shared tail: wait for promotion, reconnect the OE client to the standby,
    /// send one fresh order, await its NEW ack, and return elapsed ns from
    /// {@code failureTimeNanos}.
    private long awaitPromotionReconnectAndAccept(final long failureTimeNanos) {
        awaitPromotion(PROMOTION_TIMEOUT);
        reconnectOrderEntryClientToStandby();

        String clOrdId = "RTO-" + UUID.randomUUID().toString().substring(0, 8);
        // A resting limit far from the market — deterministic NEW ack, no cross.
        NewOrderSingleEncoder order = ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol(SYMBOL)
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("100")
                .build();
        orderEntryClient.send(order, clOrdId);
        orderEntryClient.awaitExecReportWithType(clOrdId, '0', PROMOTION_TIMEOUT);
        return System.nanoTime() - failureTimeNanos;
    }

    private void logAndAssertUnplanned(final String scenario, final long rtoNanos) {
        long rtoMs = TimeUnit.NANOSECONDS.toMillis(rtoNanos);
        LOG.info("PERF session.rto path=unplanned scenario={} ttl_s={} rto_ms={}",
                scenario, RTO_LEASE_TTL_SECONDS, rtoMs);
        assertThat(rtoNanos)
                .as("unplanned-failover RTO bounded by lease TTL + catch-up + reconnect (N-11)")
                .isLessThan(UNPLANNED_RTO_BOUND.toNanos());
    }

    /// Sends {@code pairs} crossing buy/sell pairs at the same price (so they
    /// fill rather than rest) at {@link #TRAFFIC_RATE_PER_SEC}, awaiting each
    /// NEW ack. Establishes pre-kill state and confirms the OE path is live.
    private void driveCrossingBatch(final int pairs) {
        long intervalNs = TimeUnit.SECONDS.toNanos(1) / TRAFFIC_RATE_PER_SEC;
        long nextSendNs = System.nanoTime();
        for (int i = 0; i < pairs; i++) {
            nextSendNs += intervalNs;
            parkUntil(nextSendNs);
            String id = "WARM-" + i + "-" + UUID.randomUUID().toString().substring(0, 6);
            char side = (i % 2 == 0) ? '1' : '2';
            NewOrderSingleEncoder o = ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id)
                    .symbol(SYMBOL)
                    .side(side)
                    .orderType('2')
                    .quantity("5")
                    .price("250")
                    .build();
            orderEntryClient.send(o, id);
            orderEntryClient.awaitExecReportWithType(id, '0', TEST_TIMEOUT);
        }
    }

    private static void parkUntil(final long deadlineNs) {
        long now = System.nanoTime();
        if (now < deadlineNs) {
            LockSupport.parkNanos(deadlineNs - now);
        }
    }

    /// Background generator that streams crossing orders at ~50/s until stopped
    /// or the connection dies (the kill makes sends throw — caught and ends the
    /// stream).
    private static final class BackgroundTraffic implements Runnable {

        private final AtomicBoolean running = new AtomicBoolean(true);

        @Override
        public void run() {
            long intervalNs = TimeUnit.SECONDS.toNanos(1) / TRAFFIC_RATE_PER_SEC;
            long nextSendNs = System.nanoTime();
            int i = 0;
            while (running.get()) {
                nextSendNs += intervalNs;
                parkUntil(nextSendNs);
                String id = "FLOW-" + i + "-" + UUID.randomUUID().toString().substring(0, 6);
                char side = (i % 2 == 0) ? '1' : '2';
                i++;
                try {
                    NewOrderSingleEncoder o = ArtioNewOrderSingleBuilder.create()
                            .clOrdId(id)
                            .symbol(SYMBOL)
                            .side(side)
                            .orderType('2')
                            .quantity("5")
                            .price("250")
                            .build();
                    orderEntryClient.send(o);
                } catch (final RuntimeException e) {
                    // Primary killed mid-stream — the socket is gone. Expected.
                    return;
                }
            }
        }

        void stop() {
            running.set(false);
        }
    }
}
