/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.matching.LatencyTaps;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.test.IncrementalTopologyBSystemTest;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;


import static org.assertj.core.api.Assertions.assertThat;

/// T-0073 — Topology B port of `MarketDataLatencyIT` (§4.5 dev-B
/// measurement). Mirrors the three §4.5 scenarios — snapshot RTT,
/// subscribe-to-first, push — against the SOCKET-transport + Chronicle
/// Queue-persisted single-JVM Topology B scaffold.
///
/// **What Topology B exercises on the MD path that A doesn't:**
///   - FIX MD acceptor receive path through the SOCKET-transport command
///     channel (Topology A uses the IN_PROCESS / JCTools SPSC queues).
///   - `BookChangedLogWriter` per-event Chronicle Queue durability write
///     (Topology B only — `InstrumentProcessor` skips the write when the
///     log writer is null, which is the Topology A configuration).
///   - The matching-side `LatencyTaps.recordBookChanged(seqNo)` tap fires
///     before both the log writer and the transport send, so the push p99
///     measured by the IT includes both costs.
///
/// **What's still NOT exercised vs prod Topology B:**
///   - Cross-JVM IPC for the MD path — single-Spring-context scaffold.
///   - A separate `market-data-primary` JVM (the prod role-decomposition).
///     Multi-JVM MD dev-B' is a follow-up that T-0096's harness defers.
///
/// Output identical in shape to the dev-A IT (`PERF md.*` log lines) so a
/// downstream parser can extract both columns into §9 of
/// `performance-targets.md`. Run via:
///
///   `mvn -pl market-perf-tests verify -Dskip.perf.tests=false
///        -Dit.test='MarketDataLatencyTopologyBIT' -Djacoco.check.skip=true
///        -Dmarket.perf.latency-taps=true`
@TestMethodOrder(MethodOrderer.MethodName.class)
@ExtendWith(EventFeedLoadExtension.class) // T-0194: the I-7 with-feed run
class MarketDataLatencyTopologyBIT extends IncrementalTopologyBSystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataLatencyTopologyBIT.class);

    /// Symbol exercised by all three scenarios. Matches the existing
    /// `application-topology-b-incremental.yml` instrument set.
    private static final String SYMBOL = "AAPL";

    private static final int SNAPSHOT_ITERATIONS =
            Integer.getInteger("market.perf.md.snapshot-iters", 30);
    private static final int SUBSCRIBE_ITERATIONS =
            Integer.getInteger("market.perf.md.subscribe-iters", 30);
    private static final int PUSH_ORDERS =
            Integer.getInteger("market.perf.md.push-orders", 500);
    private static final int PUSH_ORDERS_PER_SECOND =
            Integer.getInteger("market.perf.md.push-rate", 100);
    private static final int WARMUP_DURATION_SECONDS =
            Integer.getInteger("market.perf.warmup-seconds", 5);
    private static final int WARMUP_RATE = 200;

    private static final Duration W_AWAIT_TIMEOUT = Duration.ofSeconds(10);

    // §4.5 dev SLOs — same as the dev-A IT (the SLO is venue-wide, not
    // per-topology). The dev-B numbers landing higher than dev-A would
    // not change the SLO; it would change the column in §9.
    private static final double SNAPSHOT_RTT_P99_DEV_SLO_MS = 50.0;
    private static final double SUBSCRIBE_TO_FIRST_P99_DEV_SLO_MS = 100.0;
    private static final double PUSH_P99_DEV_SLO_MS = 20.0;

    @Test
    @DisplayName("snapshot rtt p99 below dev slo")
    void snapshotRttP99BelowDevSlo() throws Exception {
        marketDataClient.drainAndClear(Duration.ofMillis(200));
        marketDataClient.clearLatencyTaps();

        long[] rttsNs = new long[SNAPSHOT_ITERATIONS];
        for (int i = 0; i < SNAPSHOT_ITERATIONS; i++) {
            String reqId = marketDataClient.subscribeAndReturnReqId(SYMBOL);
            marketDataClient.awaitSnapshot(SYMBOL, W_AWAIT_TIMEOUT);
            Long send = marketDataClient.subscribeSendNanos(reqId);
            Long arrival = marketDataClient.firstSnapshotArrivalNanos(reqId);
            assertThat(send).as("subscribeSendNanos for reqId %s (iter %d)", reqId, i)
                    .isNotNull();
            assertThat(arrival).as("firstSnapshotArrivalNanos for reqId %s (iter %d)",
                            reqId, i).isNotNull();
            rttsNs[i] = arrival - send;
            marketDataClient.unsubscribe(SYMBOL);
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        reportPercentiles("md.snapshot-rtt (dev-B)", rttsNs,
                "anchor: tier-1 FIX MD 1–3 ms p99 (binary venues 50–200 µs)");
        double p99Ms = percentile(rttsNs, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
                .as("§4.5 35=V → 35=W snapshot RTT p99 (ms) dev-B")
                .isLessThan(SNAPSHOT_RTT_P99_DEV_SLO_MS);
    }

    @Test
    @DisplayName("subscribe to first snapshot p99 below dev slo")
    void subscribeToFirstSnapshotP99BelowDevSlo() throws Exception {
        marketDataClient.drainAndClear(Duration.ofMillis(200));
        marketDataClient.clearLatencyTaps();

        long[] rttsNs = new long[SUBSCRIBE_ITERATIONS];
        for (int i = 0; i < SUBSCRIBE_ITERATIONS; i++) {
            String reqId = marketDataClient.subscribeIncrementalAndReturnReqId(SYMBOL);
            marketDataClient.awaitSnapshot(SYMBOL, W_AWAIT_TIMEOUT);
            Long send = marketDataClient.subscribeSendNanos(reqId);
            Long arrival = marketDataClient.firstSnapshotArrivalNanos(reqId);
            assertThat(send).as("subscribeSendNanos for reqId %s (iter %d)", reqId, i)
                    .isNotNull();
            assertThat(arrival).as("firstSnapshotArrivalNanos for reqId %s (iter %d)",
                            reqId, i).isNotNull();
            rttsNs[i] = arrival - send;
            marketDataClient.unsubscribe(SYMBOL);
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        reportPercentiles("md.subscribe-to-first (dev-B)", rttsNs,
                "anchor: tier-1 FIX MD 5–10 ms p99 (no clean binary analogue — "
                + "multicast venues use join+refresh-feed pattern)");
        double p99Ms = percentile(rttsNs, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
                .as("§4.5 subscribe → first 35=W p99 (ms) dev-B")
                .isLessThan(SUBSCRIBE_TO_FIRST_P99_DEV_SLO_MS);
    }

    @Test
    @DisplayName("incremental push latency p99 below dev slo")
    void incrementalPushLatencyP99BelowDevSlo() throws Exception {
        if (!LatencyTaps.enabled()) {
            LOG.warn("PERF md.push SKIPPED (dev-B) — latency taps disabled. "
                    + "Re-run with -Dmarket.perf.latency-taps=true to capture the "
                    + "matching-side BookChanged → 35=X push percentiles.");
            return;
        }
        marketDataClient.drainAndClear(Duration.ofMillis(200));
        marketDataClient.clearLatencyTaps();
        marketDataClient.subscribeIncremental(SYMBOL);
        marketDataClient.awaitSnapshot(SYMBOL, W_AWAIT_TIMEOUT);

        runWarmup();
        LatencyTaps.clear();
        marketDataClient.drainAndClear(Duration.ofMillis(200));

        long intervalNs = TimeUnit.SECONDS.toNanos(1) / PUSH_ORDERS_PER_SECOND;
        long nextSendNs = System.nanoTime();
        for (int i = 0; i < PUSH_ORDERS; i++) {
            long now = System.nanoTime();
            if (now < nextSendNs) {
                LockSupport.parkNanos(nextSendNs - now);
            }
            nextSendNs += intervalNs;
            char side = (i % 2 == 0) ? '1' : '2';
            BigDecimal price = (i % 2 == 0)
                    ? new BigDecimal("90.00")
                    : new BigDecimal("110.00");
            NewOrderSingleEncoder nos = ArtioNewOrderSingleBuilder.create()
                    .clOrdId("MD-PUSHB-" + i)
                    .symbol(SYMBOL).side(side)
                    .orderType('2').quantity(new BigDecimal("1"))
                    .price(price)
                    .build();
            orderEntryClient.send(nos);
        }
        orderEntryClient.awaitExecReport("MD-PUSHB-" + (PUSH_ORDERS - 1), Duration.ofSeconds(30));
        LockSupport.parkNanos(Duration.ofMillis(200).toNanos());

        List<Long> pushLatencyNs = new ArrayList<>(PUSH_ORDERS);
        int skipped = 0;
        for (long seq = 1; seq < 100_000L; seq++) {
            // AAPL = instrument id 1 in the topology-b-incremental.yml.
            Long emitNs = LatencyTaps.bookChangedNanos(1, seq);
            if (emitNs == null) {
                continue;
            }
            Long arrivalNs = marketDataClient.incrementalArrivalNanos(seq);
            if (arrivalNs == null) {
                skipped++;
                continue;
            }
            pushLatencyNs.add(arrivalNs - emitNs);
        }

        assertThat(pushLatencyNs.size())
                .as("paired BookChanged → 35=X samples (out of approx %d expected) dev-B",
                        PUSH_ORDERS)
                .isGreaterThan((int) (PUSH_ORDERS * 0.5));

        long[] samples = new long[pushLatencyNs.size()];
        for (int i = 0; i < pushLatencyNs.size(); i++) {
            samples[i] = pushLatencyNs.get(i);
        }
        LOG.info("PERF md.push (dev-B) paired_samples={} unpaired={}",
                samples.length, skipped);
        reportPercentiles("md.push (dev-B)", samples,
                "anchor: Nasdaq ITCH multicast venue-internal 30–75 µs; "
                + "Eurex T7 EMDI single-digit µs post-2025 upgrade; "
                + "FIX MD adds ~200–400 µs parse+frame envelope plus "
                + "Rule-IMD-08 slot-drain floor");
        double p99Ms = percentile(samples, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
                .as("§4.5 BookChanged → 35=X push p99 (ms) dev-B")
                .isLessThan(PUSH_P99_DEV_SLO_MS);
    }

    private void runWarmup() throws Exception {
        if (WARMUP_DURATION_SECONDS <= 0) {
            return;
        }
        int warmupCount = WARMUP_RATE * WARMUP_DURATION_SECONDS;
        long intervalNs = TimeUnit.SECONDS.toNanos(1) / WARMUP_RATE;
        long nextNs = System.nanoTime();
        for (int i = 0; i < warmupCount; i++) {
            long now = System.nanoTime();
            if (now < nextNs) {
                LockSupport.parkNanos(nextNs - now);
            }
            nextNs += intervalNs;
            char side = (i % 2 == 0) ? '1' : '2';
            NewOrderSingleEncoder warm = ArtioNewOrderSingleBuilder.create()
                    .clOrdId("MDB-WU-" + i).symbol(SYMBOL).side(side)
                    .orderType('2').quantity(new BigDecimal("1"))
                    .price(new BigDecimal("100.00"))
                    .build();
            orderEntryClient.send(warm);
        }
        orderEntryClient.awaitExecReport("MDB-WU-" + (warmupCount - 1), Duration.ofSeconds(30));
        LOG.info("PERF md (dev-B) warmup complete orders={} rate={}/s", warmupCount, WARMUP_RATE);
    }

    private static void reportPercentiles(final String label, final long[] samplesNs,
                                           final @Nullable String anchorNote) {
        if (samplesNs.length == 0) {
            LOG.warn("PERF {} n=0 — no samples", label);
            return;
        }
        long[] sorted = Arrays.copyOf(samplesNs, samplesNs.length);
        Arrays.sort(sorted);
        double p50 = percentile(sorted, 0.50) / 1_000_000.0;
        double p95 = percentile(sorted, 0.95) / 1_000_000.0;
        double p99 = percentile(sorted, 0.99) / 1_000_000.0;
        double p999 = percentile(sorted, 0.999) / 1_000_000.0;
        double max = sorted[sorted.length - 1] / 1_000_000.0;
        LOG.info("PERF {} n={} p50={} ms p95={} ms p99={} ms p99.9={} ms max={} ms",
                label,
                samplesNs.length,
                String.format("%.3f", p50),
                String.format("%.3f", p95),
                String.format("%.3f", p99),
                String.format("%.3f", p999),
                String.format("%.3f", max));
        if (anchorNote != null) {
            LOG.info("PERF {} {}", label, anchorNote);
        }
    }

    private static double percentile(final long[] sampleNs, final double p) {
        long[] copy = Arrays.copyOf(sampleNs, sampleNs.length);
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
}
