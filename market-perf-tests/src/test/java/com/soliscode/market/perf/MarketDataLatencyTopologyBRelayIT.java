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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.matching.LatencyTaps;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.test.TopologyBRelaySystemTest;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;


import static org.assertj.core.api.Assertions.assertThat;

/// T-0126 sub-scope A — Topology B **relay-shape** port of
/// `MarketDataLatencyIT`. Sibling to `MarketDataLatencyTopologyBIT` which
/// runs the single-context Chronicle-Queue-durability variant; this IT
/// extends `TopologyBRelaySystemTest` so it exercises the **two-context
/// Chronicle Queue relay channel** that ADR-024 / ADR-032 call out as the
/// production wire path for Topology B.
///
/// **What Topology B-Relay exercises that the single-context dev-B IT does
/// not:**
///   - A separate `MarketDataRelayApplication` context (the prod role-split).
///   - `RelayMatchingEventPublisher` on the primary writing `DELTA` /
///     `SNAPSHOT` / `EMPTY_SNAPSHOT` frames to a Chronicle Queue.
///   - `RelayFramePollLoop` on the relay tailing the same queue, decoding,
///     and feeding `RelayFrameDispatcher.onFrame` → `MdFixAcceptorBridge`.
///   - The relay-channel IPC hop pays the same cost on Artio and QFJ
///     engines, so the engine-vs-engine comparison is honest only against
///     this scaffold.
///
/// Output identical in shape to the dev-A / dev-B-Persistence ITs
/// (`PERF md.*` log lines) so the perf-report parser handles all three
/// columns the same way.
///
/// Run via:
///   `mvn -pl market-perf-tests verify -Dskip.perf.tests=false \
///        -Dit.test='MarketDataLatencyTopologyBRelayIT' \
///        -Djacoco.check.skip=true \
///        -Dmarket.perf.latency-taps=true`
@TestMethodOrder(MethodOrderer.MethodName.class)
class MarketDataLatencyTopologyBRelayIT extends TopologyBRelaySystemTest {

    private static final Logger LOG =
            LoggerFactory.getLogger(MarketDataLatencyTopologyBRelayIT.class);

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

    // §4.5 dev SLOs are venue-wide. Topology B-Relay carries the relay-hop
    // cost on top of dev-A so the absolute numbers will be higher; the SLO
    // is unchanged. A regression past the SLO is a real signal; the
    // engine-vs-engine comparison (Artio vs QFJ on the same scaffold) is
    // what the strategic re-decision rides on.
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
        reportPercentiles("md.snapshot-rtt (dev-B-Relay)", rttsNs,
                "anchor: tier-1 FIX MD 1–3 ms p99 (binary venues 50–200 µs); "
                + "Topology B-Relay carries the Chronicle Queue tail-and-poll hop");
        double p99Ms = percentile(rttsNs, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
                .as("§4.5 35=V → 35=W snapshot RTT p99 (ms) dev-B-Relay")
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
        reportPercentiles("md.subscribe-to-first (dev-B-Relay)", rttsNs,
                "anchor: tier-1 FIX MD 5–10 ms p99; Topology B-Relay carries "
                + "the Chronicle Queue tail-and-poll hop");
        double p99Ms = percentile(rttsNs, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
                .as("§4.5 subscribe → first 35=W p99 (ms) dev-B-Relay")
                .isLessThan(SUBSCRIBE_TO_FIRST_P99_DEV_SLO_MS);
    }

    @Test
    @DisplayName("incremental push latency p99 below dev slo")
    void incrementalPushLatencyP99BelowDevSlo() throws Exception {
        if (!LatencyTaps.enabled()) {
            LOG.warn("PERF md.push SKIPPED (dev-B-Relay) — latency taps disabled. "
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
                    .clOrdId("MD-PUSHBR-" + i)
                    .symbol(SYMBOL).side(side)
                    .orderType('2').quantity(new BigDecimal("1"))
                    .price(price)
                    .build();
            orderEntryClient.send(nos);
        }
        orderEntryClient.awaitExecReport("MD-PUSHBR-" + (PUSH_ORDERS - 1),
                Duration.ofSeconds(30));
        LockSupport.parkNanos(Duration.ofMillis(200).toNanos());

        List<Long> pushLatencyNs = new ArrayList<>(PUSH_ORDERS);
        int skipped = 0;
        for (long seq = 1; seq < 100_000L; seq++) {
            // AAPL = instrument id 1 per the topology-b-* yml profile.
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
                .as("paired BookChanged → 35=X samples (out of approx %d expected) dev-B-Relay",
                        PUSH_ORDERS)
                .isGreaterThan((int) (PUSH_ORDERS * 0.5));

        long[] samples = new long[pushLatencyNs.size()];
        for (int i = 0; i < pushLatencyNs.size(); i++) {
            samples[i] = pushLatencyNs.get(i);
        }
        LOG.info("PERF md.push (dev-B-Relay) paired_samples={} unpaired={}",
                samples.length, skipped);
        reportPercentiles("md.push (dev-B-Relay)", samples,
                "anchor: Nasdaq ITCH multicast venue-internal 30–75 µs; "
                + "Topology B-Relay path adds Chronicle Queue write + tail-and-poll hop "
                + "between primary BookChangeConsumer and relay-side MdFixAcceptorBridge");
        double p99Ms = percentile(samples, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
                .as("§4.5 BookChanged → 35=X push p99 (ms) dev-B-Relay")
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
                    .clOrdId("MDBR-WU-" + i).symbol(SYMBOL).side(side)
                    .orderType('2').quantity(new BigDecimal("1"))
                    .price(new BigDecimal("100.00"))
                    .build();
            orderEntryClient.send(warm);
        }
        orderEntryClient.awaitExecReport("MDBR-WU-" + (warmupCount - 1),
                Duration.ofSeconds(30));
        LOG.info("PERF md (dev-B-Relay) warmup complete orders={} rate={}/s",
                warmupCount, WARMUP_RATE);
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
