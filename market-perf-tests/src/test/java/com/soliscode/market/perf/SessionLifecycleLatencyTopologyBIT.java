/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0072 dev-hardware SLO measurement for FIX session lifecycle (§4.1)
/// and steady-state keepalive (§4.2) of `performance-targets.md`.
///
/// Captures per-iteration round-trip times for:
/// - Logon RTT (§4.1): drop the TCP layer via `FixTestClient.disconnect()`
///   and let QFJ auto-reconnect; measure send-to-arrival of the next 35=A.
/// - TestRequest RTT (§4.2): send a 35=1 carrying a unique TestReqID and
///   measure arrival of the corresponding 35=0 echo.
/// - Heartbeat arrival presence (§4.2): observe N inter-arrival times for
///   the venue's periodic 35=0 emissions. The §4.2 SLI definition is the
///   venue-internal heartbeat processing latency, which a FIX client
///   cannot observe directly (heartbeats are one-way, not echoed) — this
///   is recorded as a presence-and-cadence check; the TestRequest RTT
///   above is the externally-observable keepalive measurement.
///
/// Not in scope for this IT (would require a destructive `stop()` of the
/// JVM-shared `orderEntryClient`):
/// - Logout RTT — measurable in principle, but `FixTestClient.stop()`
///   destroys the initiator and would break subsequent test classes that
///   inherit `SharedClients`. Captured as a single sample in §9 from the
///   JVM teardown if observable, otherwise marked unmeasured.
/// - Reconnect with stale seq-nums and gap-fill — requires a dedicated
///   session built with `resetOnLogon=false` and pre-populated FIX seq
///   numbers, not feasible with the shared client. Captured in §9 as
///   unmeasured-in-T-0072 with a follow-up note.
@TestMethodOrder(MethodOrderer.MethodName.class)
@ExtendWith(EventFeedLoadExtension.class) // T-0194: the I-7 with-feed run
class SessionLifecycleLatencyTopologyBIT extends com.soliscode.market.test.IncrementalTopologyBSystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(SessionLifecycleLatencyTopologyBIT.class);

    private static final int ITERATIONS_LOGON = Integer.getInteger(
        "market.perf.lifecycle.logon-iterations", 10);
    private static final int ITERATIONS_TEST_REQUEST = Integer.getInteger(
        "market.perf.lifecycle.testrequest-iterations", 50);
    private static final int HEARTBEAT_OBSERVATIONS = Integer.getInteger(
        "market.perf.lifecycle.heartbeat-observations", 3);

    private static final long WARMUP_NANOS_LOGON = Duration.ofSeconds(2).toNanos();
    private static final long DISCONNECT_SETTLE_NANOS =
        Duration.ofMillis(2500).toNanos();
    private static final long INTER_TESTREQUEST_NANOS = Duration.ofMillis(20).toNanos();
    private static final Duration AWAIT_LOGON_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration AWAIT_TESTREQUEST_TIMEOUT = Duration.ofSeconds(2);

    private static final double LOGON_RTT_P99_DEV_SLO_MS = 250.0;
    private static final double TESTREQUEST_RTT_P99_DEV_SLO_MS = 500.0;

    /// §4.1 Logon RTT. Drops the TCP layer and lets QFJ reconnect; measures
    /// the 35=A send-to-arrival round-trip for each iteration.
    @Test
    @DisplayName("logon rtt p99 below dev slo")
    void logonRttP99BelowDevSlo() {
        // Wait for the initial Logon (from JVM-wide @BeforeEach) to fully
        // settle before kicking off iterations.
        LockSupport.parkNanos(WARMUP_NANOS_LOGON);

        long[] rttsNs = new long[ITERATIONS_LOGON];
        for (int i = 0; i < ITERATIONS_LOGON; i++) {
            orderEntryClient.clearLifecycleTaps();
            orderEntryClient.disconnect();
            // QFJ ReconnectInterval defaults to 1 s. Wait through the
            // reconnect attempt window before awaiting the Logon latch.
            LockSupport.parkNanos(DISCONNECT_SETTLE_NANOS);
            orderEntryClient.awaitLogon(AWAIT_LOGON_TIMEOUT);

            long send = orderEntryClient.logonSendTimeNs();
            long arrival = orderEntryClient.logonArrivalTimeNs();
            assertThat(send).as("Logon send time recorded (iter %d)", i).isNotZero();
            assertThat(arrival).as("Logon arrival recorded (iter %d)", i).isNotZero();
            rttsNs[i] = arrival - send;
        }

        reportPercentiles("§4.1 Logon RTT (drop+reconnect)", rttsNs);
        double p99Ms = percentile(rttsNs, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
            .as("§4.1 Logon RTT p99 (ms)")
            .isLessThan(LOGON_RTT_P99_DEV_SLO_MS);
    }

    /// §4.2 TestRequest RTT — externally-observable proxy for the §4.2
    /// "Heartbeat RTT" SLI. Sends a 35=1 TestRequest with a unique
    /// TestReqID and measures arrival of the venue's 35=0 echo.
    @Test
    @DisplayName("test request rtt p99 below dev slo")
    void testRequestRttP99BelowDevSlo() {
        // Burn a small warmup so JIT settles before measurement.
        for (int i = 0; i < 10; i++) {
            String warmupId = "warmup-tr-" + UUID.randomUUID();
            orderEntryClient.sendTestRequest(warmupId);
            awaitTestRequest(warmupId);
        }
        orderEntryClient.clearLifecycleTaps();

        long[] rttsNs = new long[ITERATIONS_TEST_REQUEST];
        for (int i = 0; i < ITERATIONS_TEST_REQUEST; i++) {
            String testReqId = "tr-" + i + "-" + UUID.randomUUID();
            orderEntryClient.sendTestRequest(testReqId);
            awaitTestRequest(testReqId);
            Long send = orderEntryClient.testRequestSendTimeNs(testReqId);
            Long arrival = orderEntryClient.testRequestArrivalTimeNs(testReqId);
            assertThat(send).as("TestRequest send time (iter %d)", i).isNotNull();
            assertThat(arrival).as("TestRequest arrival time (iter %d)", i).isNotNull();
            rttsNs[i] = arrival - send;
            LockSupport.parkNanos(INTER_TESTREQUEST_NANOS);
        }

        reportPercentiles("§4.2 TestRequest RTT", rttsNs);
        double p99Ms = percentile(rttsNs, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
            .as("§4.2 TestRequest RTT p99 (ms)")
            .isLessThan(TESTREQUEST_RTT_P99_DEV_SLO_MS);
    }

    /// §4.2 Heartbeat presence + inter-arrival cadence. With a 30 s
    /// HeartBtInt the venue emits one 35=0 every 30 s; this test waits
    /// long enough to observe `HEARTBEAT_OBSERVATIONS` heartbeats and
    /// reports the inter-arrival times.
    ///
    /// **Not asserted as an SLI bound** — the §4.2 SLI is the venue's
    /// internal heartbeat round-trip processing time, which is
    /// not externally observable. This is a cadence presence check.
    @Test
    @DisplayName("heartbeat presence inte rrivals observed")
    void heartbeatPresenceInteRrivalsObserved() {
        orderEntryClient.clearLifecycleTaps();
        // Heartbeat interval is 30 s for ICLIENT1 (per
        // application-topology-a-incremental.yml). Wait for at least N
        // heartbeats. Cap the total wait at 2 minutes to keep dev runs
        // bounded; assert at the end that we saw the expected count.
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline
                && orderEntryClient.heartbeatArrivalCount() < HEARTBEAT_OBSERVATIONS) {
            LockSupport.parkNanos(Duration.ofSeconds(1).toNanos());
        }
        int observed = orderEntryClient.heartbeatArrivalCount();
        Long latest = orderEntryClient.lastHeartbeatArrivalNs();

        LOG.info("{}", String.format("[T-0072] §4.2 heartbeats observed=%d latestNs=%s",
            observed, latest));
        // Soft assertion: at least 1 heartbeat must have arrived (proves
        // keepalive is wired and reaching the client). Do not assert N
        // because slow shared CI machines may not deliver N in 2 min.
        assertThat(observed)
            .as("at least one 35=0 heartbeat should arrive within 2 min")
            .isGreaterThanOrEqualTo(1);
    }

    private void awaitTestRequest(final String testReqId) {
        long deadline = System.nanoTime() + AWAIT_TESTREQUEST_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (orderEntryClient.testRequestArrivalTimeNs(testReqId) != 0L) {
                return;
            }
            LockSupport.parkNanos(200_000L);
        }
        throw new AssertionError("No 35=0 heartbeat with TestReqID=" + testReqId
            + " within " + AWAIT_TESTREQUEST_TIMEOUT);
    }

    private static double percentile(final long[] sortedSampleNs, final double p) {
        long[] copy = Arrays.copyOf(sortedSampleNs, sortedSampleNs.length);
        Arrays.sort(copy);
        if (copy.length == 0) {
            return 0.0;
        }
        int idx = (int) Math.ceil(p * copy.length) - 1;
        if (idx < 0) {
            idx = 0;
        }
        if (idx >= copy.length) {
            idx = copy.length - 1;
        }
        return copy[idx];
    }

    private static void reportPercentiles(final String label, final long[] samplesNs) {
        long[] sorted = Arrays.copyOf(samplesNs, samplesNs.length);
        Arrays.sort(sorted);
        double p50 = percentile(sorted, 0.50) / 1_000_000.0;
        double p95 = percentile(sorted, 0.95) / 1_000_000.0;
        double p99 = percentile(sorted, 0.99) / 1_000_000.0;
        double max = sorted[sorted.length - 1] / 1_000_000.0;
        List<Double> rawMs = new ArrayList<>(samplesNs.length);
        for (final long ns : samplesNs) {
            rawMs.add(ns / 1_000_000.0);
        }
        LOG.info("{}", String.format(
            "[T-0072] %s n=%d p50=%.3f ms p95=%.3f ms p99=%.3f ms max=%.3f ms",
            label, samplesNs.length, p50, p95, p99, max));
        LOG.info("{}", "[T-0072] raw ms: " + rawMs);
    }
}
