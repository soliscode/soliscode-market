/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.matching.LatencyTaps;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelReplaceRequestEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelRequestEncoder;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Sustained-throughput load test for the order entry + incremental market
/// data path (T-0008 acceptance criterion).
///
/// Sends `TOTAL_ORDERS` limit orders at `ORDERS_PER_SECOND` rate, measures
/// round-trip latency from FIX send to ExecReport arrival, and asserts that
/// p99 stays below `P99_THRESHOLD_MS`.
///
/// Output (stable format, one line per stat block):
///   PERF throughput orders=500 rate=100/s
///   PERF latency_ms p50=X.XX p95=X.XX p99=X.XX
///
/// Run via:
///   mvn verify -pl market-perf-tests -Dskip.perf.tests=false
@ExtendWith(EventFeedLoadExtension.class) // T-0194: the I-7 with-feed run
class SustainedThroughputTopologyBIT extends com.soliscode.market.test.IncrementalTopologyBSystemTest {

    static final Duration AWAIT_TIMEOUT = Duration.ofSeconds(30);
    /// Overridable via `-Dmarket.perf.rate=...`. Defaults to 100 orders/sec.
    static final int ORDERS_PER_SECOND = Integer.getInteger("market.perf.rate", 100);
    /// Overridable via `-Dmarket.perf.duration=...`. Defaults to 5 seconds.
    static final int DURATION_SECONDS = Integer.getInteger("market.perf.duration", 5);
    static final int TOTAL_ORDERS = ORDERS_PER_SECOND * DURATION_SECONDS;
    /// T-0037: warmup phase before measurement. Sends throwaway crossing
    /// orders at `WARMUP_RATE`/s for `WARMUP_DURATION_SECONDS` so the
    /// JIT has compiled the hot path before the measured run. The
    /// crossing pattern avoids `max-resting-orders=512` (orders fill
    /// instead of accumulating). Default 5 s × 200/s = 1000 orders,
    /// which on a 2026-era Mac drops the cliff at 200/s+ from
    /// p99=14–17 ms to p99 < 1 ms. Set `-Dmarket.perf.warmup-seconds=0`
    /// to disable for cold-start measurements (useful for diagnosing
    /// new regressions, not for steady-state perf checks).
    static final int WARMUP_RATE = Integer.getInteger("market.perf.warmup-rate", 200);
    static final int WARMUP_DURATION_SECONDS =
            Integer.getInteger("market.perf.warmup-seconds", 5);
    /// Overridable via `-Dmarket.perf.p99-threshold-ms=...`. T-0037
    /// tightened the default from 500 ms (effectively a smoke check) to
    /// 5 ms (a real perf regression detector). The 100/s baseline runs
    /// at ~2 ms p99 cold and < 1 ms p99 warm; 5 ms catches the JIT
    /// regression we saw at 200/s+ without the warmup phase, and any
    /// future cross-thread contention that exceeds that threshold.
    static final long P99_THRESHOLD_MS = Long.getLong("market.perf.p99-threshold-ms", 5);

    private static final Logger LOG = LoggerFactory.getLogger(SustainedThroughputIT.class);

    @Autowired
    private TradingScheduler scheduler;

    @AfterEach
    void restoreTradingState() {
        scheduler.transition(1, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
    }

    /// Sends `TOTAL_ORDERS` orders at `ORDERS_PER_SECOND`, measures
    /// round-trip latency per order, and asserts p99 < `P99_THRESHOLD_MS`.
    @Test
    @DisplayName("sustained order flow p99 latency below threshold")
    void sustainedOrderFlowP99LatencyBelowThreshold() throws Exception {
        scheduler.transition(1, TradingState.CONTINUOUS, AuctionSubPhase.NONE);

        // Subscribe incremental feed so the matching-to-market-data path is
        // live during the test (exercises the hot path end-to-end).
        marketDataClient.subscribeIncremental("AAPL");
        marketDataClient.awaitSnapshot("AAPL", Duration.ofSeconds(5));

        long[] sendTimesNs = new long[TOTAL_ORDERS];
        long[] latenciesNs = new long[TOTAL_ORDERS];
        String[] clOrdIds = new String[TOTAL_ORDERS];

        // T-0037: optional warmup phase. Sends crossing orders (so they
        // fill and don't accumulate against `max-resting-orders=512`)
        // until the JIT has compiled the hot path. Skipped when
        // `-Dmarket.perf.warmup-seconds=0` (default — keeps the legacy
        // measured-from-cold behaviour).
        if (WARMUP_DURATION_SECONDS > 0) {
            int warmupCount = WARMUP_RATE * WARMUP_DURATION_SECONDS;
            long warmIntervalNs = TimeUnit.SECONDS.toNanos(1) / WARMUP_RATE;
            long nextWarmNs = System.nanoTime();
            for (int i = 0; i < warmupCount; i++) {
                long now = System.nanoTime();
                if (now < nextWarmNs) {
                    LockSupport.parkNanos(nextWarmNs - now);
                }
                nextWarmNs += warmIntervalNs;
                String wid = "WU-" + i;
                // Crossing orders @ 100 — fill on opposite side and don't rest.
                char wside = (i % 2 == 0) ? '1' : '2';
                NewOrderSingleEncoder warm = ArtioNewOrderSingleBuilder.create()
                        .clOrdId(wid).symbol("AAPL").side(wside)
                        .orderType('2')
                        .quantity(new BigDecimal("1"))
                        .price(new BigDecimal("100.00"))
                        .build();
                orderEntryClient.send(warm);
            }
            // Wait for the last warmup ER so the system is quiesced before
            // we start the measured run.
            orderEntryClient.awaitExecReport("WU-" + (warmupCount - 1), AWAIT_TIMEOUT);
            LOG.info("PERF warmup complete orders={} rate={}/s", warmupCount, WARMUP_RATE);
        }

        long intervalNs = TimeUnit.SECONDS.toNanos(1) / ORDERS_PER_SECOND;
        long nextSendNs = System.nanoTime();

        orderEntryClient.clearArrivalTimes();
        // T-0037: clear per-stage taps so any data from a prior test run
        // (or warmup phase) doesn't pollute the histograms below.
        LatencyTaps.clear();

        // Send orders at throttled rate. Alternate between two prices to keep
        // the book non-empty (orders rest and generate no fills, so every
        // send produces a single NEW execution report).
        for (int i = 0; i < TOTAL_ORDERS; i++) {
            long now = System.nanoTime();
            if (now < nextSendNs) {
                LockSupport.parkNanos(nextSendNs - now);
            }
            nextSendNs += intervalNs;

            clOrdIds[i] = "TP-" + i;
            BigDecimal price = (i % 2 == 0)
                    ? new BigDecimal("90.00")
                    : new BigDecimal("110.00");
            char side = (i % 2 == 0) ? '1' : '2'; // alternate bid/ask far from each other

            NewOrderSingleEncoder order = ArtioNewOrderSingleBuilder.create()
                    .clOrdId(clOrdIds[i])
                    .symbol("AAPL")
                    .side(side)
                    .orderType('2')
                    .quantity(new BigDecimal("1"))
                    .price(price)
                    .build();

            sendTimesNs[i] = System.nanoTime();
            orderEntryClient.send(order);
        }

        // Wait for every exec report to arrive, then read the per-message
        // arrival timestamp captured by the QFJ callback thread inside
        // FixTestClient.fromApp. This measures true round-trip latency rather
        // than the time at which this thread later reaches awaitExecReport.
        for (int i = 0; i < TOTAL_ORDERS; i++) {
            orderEntryClient.awaitExecReport(clOrdIds[i], AWAIT_TIMEOUT);
            Long arrivalNs = orderEntryClient.arrivalTimeNs(clOrdIds[i]);
            assertThat(arrivalNs).as("arrival time for %s", clOrdIds[i]).isNotNull();
            latenciesNs[i] = arrivalNs - sendTimesNs[i];
        }

        Arrays.sort(latenciesNs);
        long p50ns = latenciesNs[TOTAL_ORDERS / 2];
        long p95ns = latenciesNs[(int) (TOTAL_ORDERS * 0.95)];
        long p99ns = latenciesNs[(int) (TOTAL_ORDERS * 0.99)];

        LOG.info("PERF throughput orders={} rate={}/s", TOTAL_ORDERS, ORDERS_PER_SECOND);
        LOG.info("PERF latency_ms p50={} p95={} p99={}",
                String.format("%.2f", p50ns / 1_000_000.0),
                String.format("%.2f", p95ns / 1_000_000.0),
                String.format("%.2f", p99ns / 1_000_000.0));

        // T-0037: per-stage histograms when latency taps are enabled.
        // Run with `-Dmarket.perf.latency-taps=true` to populate.
        if (LatencyTaps.enabled()) {
            reportStageHistograms(sendTimesNs, clOrdIds);
        } else {
            LOG.info("PERF stages disabled — re-run with "
                    + "-Dmarket.perf.latency-taps=true for per-stage breakdown");
        }

        assertThat(TimeUnit.NANOSECONDS.toMillis(p99ns))
                .as("p99 round-trip latency must be < %d ms (got %d ms)",
                        P99_THRESHOLD_MS,
                        TimeUnit.NANOSECONDS.toMillis(p99ns))
                .isLessThan(P99_THRESHOLD_MS);
    }

    /// Computes and logs per-stage p50/p95/p99/max for each of the six
    /// inter-tap segments. Stages with insufficient samples (less than
    /// 90% of orders captured) are reported as DROPPED — typically means
    /// the path under test bypassed that tap (e.g. the order rested and
    /// never produced a t5 send, or the system was warming up). Allocates
    /// only into long[] scratch arrays sized at TOTAL_ORDERS.
    private void reportStageHistograms(final long[] sendTimesNs, final String[] clOrdIds) {
        // Stage labels: index matches the segment END.
        // segDeltas[i] = nanos from previous stage to stage i.
        // i=1: t0→t1  (wire-in: client send → acceptor fromApp)
        // i=2: t1→t2  (FIXTranslator + dispatch)
        // i=3: t2→t3  (inbound SPSC queue)
        // i=4: t3→t4  (orderManager.process)
        // i=5: t4→t5  (outbound SPSC + ER build)
        // i=6: t5→t6  (wire-out: send → client arrival)
        String[] labels = {
                null,
                "t0->t1  net+qfj-in   ",
                "t1->t2  translate    ",
                "t2->t3  inbound-queue",
                "t3->t4  match-process",
                "t4->t5  outbound+build",
                "t5->t6  net+qfj-out  ",
        };

        for (int seg = 1; seg <= 6; seg++) {
            long[] deltas = new long[TOTAL_ORDERS];
            int n = 0;
            for (int i = 0; i < TOTAL_ORDERS; i++) {
                String id = clOrdIds[i];
                Long startNs = stageNs(seg - 1, id, sendTimesNs[i], orderEntryClient.arrivalTimeNs(id));
                Long endNs   = stageNs(seg,     id, sendTimesNs[i], orderEntryClient.arrivalTimeNs(id));
                if (startNs == null || endNs == null) {
                    continue;
                }
                long d = endNs - startNs;
                if (d < 0) {
                    continue;
                }
                deltas[n++] = d;
            }
            if (n < TOTAL_ORDERS * 0.9) {
                LOG.info("PERF stage {} samples={}/{} DROPPED (insufficient coverage)",
                        labels[seg], n, TOTAL_ORDERS);
                continue;
            }
            Arrays.sort(deltas, 0, n);
            long p50 = deltas[n / 2];
            long p95 = deltas[(int) (n * 0.95)];
            long p99 = deltas[(int) (n * 0.99)];
            long max = deltas[n - 1];
            LOG.info("PERF stage {} p50={}us p95={}us p99={}us max={}us",
                    labels[seg],
                    String.format("%6.1f", p50 / 1_000.0),
                    String.format("%6.1f", p95 / 1_000.0),
                    String.format("%6.1f", p99 / 1_000.0),
                    String.format("%6.1f", max / 1_000.0));
        }
    }

    /// Returns the nanosecond timestamp for the given stage. Stage 0 and
    /// 6 come from the in-test arrays (t0 = `sendTimesNs[i]`, t6 = client
    /// arrival); stages 1..5 come from `LatencyTaps`.
    private static @org.jspecify.annotations.Nullable Long stageNs(
            final int stage, final String clOrdId, final long t0SendNs,
            final @org.jspecify.annotations.Nullable Long t6ArrivalNs) {
        return switch (stage) {
            case 0 -> t0SendNs;
            case 1 -> LatencyTaps.nanos(LatencyTaps.T1_FROM_APP, clOrdId);
            case 2 -> LatencyTaps.nanos(LatencyTaps.T2_DISPATCH, clOrdId);
            case 3 -> LatencyTaps.nanos(LatencyTaps.T3_PROCESS_ENTRY, clOrdId);
            case 4 -> LatencyTaps.nanos(LatencyTaps.T4_PROCESS_POST, clOrdId);
            case 5 -> LatencyTaps.nanos(LatencyTaps.T5_SEND_TO_TARGET, clOrdId);
            case 6 -> t6ArrivalNs;
            default -> null;
        };
    }

    // =========================================================================
    // T-0071 — additional §4.3 scenarios for the dev-hardware SLO sweep.
    //
    // Each scenario mirrors the structure of `sustainedOrderFlowP99LatencyBelowThreshold`
    // (warmup → send at rate → await per-order arrival → aggregate → assert)
    // but exercises a different SLI from `performance-targets.md §4.3`:
    //
    //   - newOrderCrossingToFirstFill : SLI "NewOrder (crossing) → first ER fill"
    //   - cancelToAck                  : SLI "OrderCancelRequest → ER ack"
    //   - cancelReplaceToAck           : SLI "OrderCancelReplaceRequest → ER ack"
    //
    // All three reuse `runWarmup()` for JIT preparation. The cancel and
    // cancel-replace scenarios additionally do a setup phase that submits
    // N resting orders before the measured loop.
    // =========================================================================

    /// SLI §4.3 "NewOrder (crossing) → first ER fill". Pre-positions
    /// `TOTAL_ORDERS` resting sells at $100, then sends `TOTAL_ORDERS`
    /// crossing buys at $100 at `ORDERS_PER_SECOND` rate. Measures
    /// `t0 send → first FILL ER arrival` for each aggressor.
    @Test
    @DisplayName("new order crossing to first fill p99 latency below threshold")
    void newOrderCrossingToFirstFillP99LatencyBelowThreshold() throws Exception {
        scheduler.transition(1, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        marketDataClient.subscribeIncremental("AAPL");
        marketDataClient.awaitSnapshot("AAPL", Duration.ofSeconds(5));

        runWarmup();

        // ---- Setup phase: pre-position TOTAL_ORDERS resting sells at $100 ----
        for (int i = 0; i < TOTAL_ORDERS; i++) {
            String wid = "CR-SET-" + i;
            NewOrderSingleEncoder sell = ArtioNewOrderSingleBuilder.create()
                    .clOrdId(wid).symbol("AAPL").side('2')
                    .orderType('2').quantity(new BigDecimal("1"))
                    .price(new BigDecimal("100.00"))
                    .build();
            orderEntryClient.send(sell);
        }
        // Wait for the last setup ER so all sells are resting on the book.
        orderEntryClient.awaitExecReport("CR-SET-" + (TOTAL_ORDERS - 1), AWAIT_TIMEOUT);

        // ---- Measured phase ----
        long[] sendTimesNs = new long[TOTAL_ORDERS];
        long[] latenciesNs = new long[TOTAL_ORDERS];
        String[] clOrdIds = new String[TOTAL_ORDERS];

        orderEntryClient.clearArrivalTimes();
        LatencyTaps.clear();

        long intervalNs = TimeUnit.SECONDS.toNanos(1) / ORDERS_PER_SECOND;
        long nextSendNs = System.nanoTime();

        for (int i = 0; i < TOTAL_ORDERS; i++) {
            long now = System.nanoTime();
            if (now < nextSendNs) {
                LockSupport.parkNanos(nextSendNs - now);
            }
            nextSendNs += intervalNs;

            clOrdIds[i] = "CR-" + i;
            NewOrderSingleEncoder buy = ArtioNewOrderSingleBuilder.create()
                    .clOrdId(clOrdIds[i]).symbol("AAPL").side('1')
                    .orderType('2').quantity(new BigDecimal("1"))
                    .price(new BigDecimal("100.00"))
                    .build();
            sendTimesNs[i] = System.nanoTime();
            orderEntryClient.send(buy);
        }

        // Await arrivals — specifically the FIRST FILL ER per aggressor.
        for (int i = 0; i < TOTAL_ORDERS; i++) {
            // Wait for the F-type ER; this consumes from the per-clOrdId
            // queue but the arrival timestamp comes from the parallel
            // firstFillArrivalNs map populated in `FixTestClient.fromApp`.
            orderEntryClient.awaitExecReportWithType(clOrdIds[i], 'F', AWAIT_TIMEOUT);
            Long fillNs = orderEntryClient.firstFillArrivalNs(clOrdIds[i]);
            assertThat(fillNs).as("first-fill arrival for %s", clOrdIds[i]).isNotNull();
            latenciesNs[i] = fillNs - sendTimesNs[i];
        }

        reportPercentiles("crossing→fill", latenciesNs, TOTAL_ORDERS, ORDERS_PER_SECOND);
        assertP99Below(latenciesNs, TOTAL_ORDERS);
    }

    /// SLI §4.3 "OrderCancelRequest → ER ack". Pre-positions
    /// `TOTAL_ORDERS` resting limit orders, then sends one cancel per
    /// order at `ORDERS_PER_SECOND` rate. Measures `cancel send → ER
    /// ExecType=4 arrival`.
    @Test
    @DisplayName("cancel to ack p99 latency below threshold")
    void cancelToAckP99LatencyBelowThreshold() throws Exception {
        scheduler.transition(1, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        marketDataClient.subscribeIncremental("AAPL");
        marketDataClient.awaitSnapshot("AAPL", Duration.ofSeconds(5));

        runWarmup();

        // ---- Setup phase: pre-position TOTAL_ORDERS non-crossing limits ----
        String[] origClOrdIds = new String[TOTAL_ORDERS];
        for (int i = 0; i < TOTAL_ORDERS; i++) {
            origClOrdIds[i] = "CN-ORD-" + i;
            char side = (i % 2 == 0) ? '1' : '2';
            BigDecimal price = (i % 2 == 0) ? new BigDecimal("90.00") : new BigDecimal("110.00");
            NewOrderSingleEncoder nos = ArtioNewOrderSingleBuilder.create()
                    .clOrdId(origClOrdIds[i]).symbol("AAPL").side(side)
                    .orderType('2').quantity(new BigDecimal("1")).price(price)
                    .build();
            orderEntryClient.send(nos);
        }
        orderEntryClient.awaitExecReport(origClOrdIds[TOTAL_ORDERS - 1], AWAIT_TIMEOUT);

        // ---- Measured phase: one cancel per resting order ----
        long[] sendTimesNs = new long[TOTAL_ORDERS];
        long[] latenciesNs = new long[TOTAL_ORDERS];
        String[] cancelClOrdIds = new String[TOTAL_ORDERS];

        orderEntryClient.clearArrivalTimes();
        LatencyTaps.clear();

        long intervalNs = TimeUnit.SECONDS.toNanos(1) / ORDERS_PER_SECOND;
        long nextSendNs = System.nanoTime();

        for (int i = 0; i < TOTAL_ORDERS; i++) {
            long now = System.nanoTime();
            if (now < nextSendNs) {
                LockSupport.parkNanos(nextSendNs - now);
            }
            nextSendNs += intervalNs;

            cancelClOrdIds[i] = "CN-CXL-" + i;
            char side = (i % 2 == 0) ? '1' : '2';
            OrderCancelRequestEncoder ocr = ArtioOrderCancelRequestBuilder.create()
                    .origClOrdId(origClOrdIds[i]).clOrdId(cancelClOrdIds[i])
                    .symbol("AAPL").side(side).build();
            sendTimesNs[i] = System.nanoTime();
            orderEntryClient.send(ocr);
        }

        for (int i = 0; i < TOTAL_ORDERS; i++) {
            orderEntryClient.awaitExecReport(cancelClOrdIds[i], AWAIT_TIMEOUT);
            Long arrivalNs = orderEntryClient.arrivalTimeNs(cancelClOrdIds[i]);
            assertThat(arrivalNs).as("cancel ack for %s", cancelClOrdIds[i]).isNotNull();
            latenciesNs[i] = arrivalNs - sendTimesNs[i];
        }

        reportPercentiles("cancel→ack", latenciesNs, TOTAL_ORDERS, ORDERS_PER_SECOND);
        assertP99Below(latenciesNs, TOTAL_ORDERS);
    }

    /// SLI §4.3 "OrderCancelReplaceRequest → ER ack". Pre-positions
    /// `TOTAL_ORDERS` resting limits, then sends one cancel/replace per
    /// order at `ORDERS_PER_SECOND` rate. Each replace tweaks quantity
    /// from 2 → 1 (a quantity decrease, which the priority-preserving
    /// fast path handles in place). Measures `replace send → ER
    /// ExecType=5 arrival`.
    @Test
    @DisplayName("cancel replace to ack p99 latency below threshold")
    void cancelReplaceToAckP99LatencyBelowThreshold() throws Exception {
        scheduler.transition(1, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        marketDataClient.subscribeIncremental("AAPL");
        marketDataClient.awaitSnapshot("AAPL", Duration.ofSeconds(5));

        runWarmup();

        // ---- Setup phase: pre-position TOTAL_ORDERS resting limits, qty=2 ----
        String[] origClOrdIds = new String[TOTAL_ORDERS];
        for (int i = 0; i < TOTAL_ORDERS; i++) {
            origClOrdIds[i] = "CR-ORD-" + i;
            char side = (i % 2 == 0) ? '1' : '2';
            BigDecimal price = (i % 2 == 0) ? new BigDecimal("90.00") : new BigDecimal("110.00");
            NewOrderSingleEncoder nos = ArtioNewOrderSingleBuilder.create()
                    .clOrdId(origClOrdIds[i]).symbol("AAPL").side(side)
                    .orderType('2').quantity(new BigDecimal("2")).price(price)
                    .build();
            orderEntryClient.send(nos);
        }
        orderEntryClient.awaitExecReport(origClOrdIds[TOTAL_ORDERS - 1], AWAIT_TIMEOUT);

        // ---- Measured phase: one cancel/replace per resting order ----
        long[] sendTimesNs = new long[TOTAL_ORDERS];
        long[] latenciesNs = new long[TOTAL_ORDERS];
        String[] replaceClOrdIds = new String[TOTAL_ORDERS];

        orderEntryClient.clearArrivalTimes();
        LatencyTaps.clear();

        long intervalNs = TimeUnit.SECONDS.toNanos(1) / ORDERS_PER_SECOND;
        long nextSendNs = System.nanoTime();

        for (int i = 0; i < TOTAL_ORDERS; i++) {
            long now = System.nanoTime();
            if (now < nextSendNs) {
                LockSupport.parkNanos(nextSendNs - now);
            }
            nextSendNs += intervalNs;

            replaceClOrdIds[i] = "CR-RPL-" + i;
            char side = (i % 2 == 0) ? '1' : '2';
            BigDecimal price = (i % 2 == 0) ? new BigDecimal("90.00") : new BigDecimal("110.00");
            OrderCancelReplaceRequestEncoder ocrr = ArtioOrderCancelReplaceRequestBuilder.create()
                    .origClOrdId(origClOrdIds[i]).clOrdId(replaceClOrdIds[i])
                    .symbol("AAPL").side(side).orderType('2')
                    .quantity(new BigDecimal("1")).price(price)
                    .build();
            sendTimesNs[i] = System.nanoTime();
            orderEntryClient.send(ocrr);
        }

        for (int i = 0; i < TOTAL_ORDERS; i++) {
            orderEntryClient.awaitExecReport(replaceClOrdIds[i], AWAIT_TIMEOUT);
            Long arrivalNs = orderEntryClient.arrivalTimeNs(replaceClOrdIds[i]);
            assertThat(arrivalNs).as("replace ack for %s", replaceClOrdIds[i]).isNotNull();
            latenciesNs[i] = arrivalNs - sendTimesNs[i];
        }

        reportPercentiles("cancelReplace→ack", latenciesNs, TOTAL_ORDERS, ORDERS_PER_SECOND);
        assertP99Below(latenciesNs, TOTAL_ORDERS);
    }

    // =========================================================================
    // Shared helpers used by the four §4.3 scenarios above.
    // =========================================================================

    /// Runs the warmup phase (crossing orders at WARMUP_RATE/s for
    /// `WARMUP_DURATION_SECONDS`). No-op when warmup is disabled.
    private void runWarmup() throws Exception {
        if (WARMUP_DURATION_SECONDS <= 0) {
            return;
        }
        int warmupCount = WARMUP_RATE * WARMUP_DURATION_SECONDS;
        long warmIntervalNs = TimeUnit.SECONDS.toNanos(1) / WARMUP_RATE;
        long nextWarmNs = System.nanoTime();
        for (int i = 0; i < warmupCount; i++) {
            long now = System.nanoTime();
            if (now < nextWarmNs) {
                LockSupport.parkNanos(nextWarmNs - now);
            }
            nextWarmNs += warmIntervalNs;
            String wid = "WU-" + i;
            char wside = (i % 2 == 0) ? '1' : '2';
            NewOrderSingleEncoder warm = ArtioNewOrderSingleBuilder.create()
                    .clOrdId(wid).symbol("AAPL").side(wside)
                    .orderType('2').quantity(new BigDecimal("1"))
                    .price(new BigDecimal("100.00"))
                    .build();
            orderEntryClient.send(warm);
        }
        orderEntryClient.awaitExecReport("WU-" + (warmupCount - 1), AWAIT_TIMEOUT);
        LOG.info("PERF warmup complete orders={} rate={}/s", warmupCount, WARMUP_RATE);
    }

    /// Logs `PERF` summary lines and (when latency taps are enabled)
    /// per-stage histograms. Reusable across §4.3 scenarios.
    /// The per-stage histograms only make sense for the NewOrder scenarios
    /// because t1..t5 tap on the NewOrder path; cancel/replace skip those
    /// taps and would show DROPPED, which is the correct (and informative)
    /// outcome.
    private void reportPercentiles(final String label, final long[] latenciesNs,
                                    final int total, final int ratePerSecond) {
        Arrays.sort(latenciesNs, 0, total);
        long p50 = latenciesNs[total / 2];
        long p95 = latenciesNs[(int) (total * 0.95)];
        long p99 = latenciesNs[(int) (total * 0.99)];
        long p999 = latenciesNs[Math.min(total - 1, (int) (total * 0.999))];
        long max = latenciesNs[total - 1];
        LOG.info("PERF scenario={} orders={} rate={}/s", label, total, ratePerSecond);
        LOG.info("PERF latency_ms p50={} p95={} p99={} p99.9={} max={}",
                String.format("%.2f", p50  / 1_000_000.0),
                String.format("%.2f", p95  / 1_000_000.0),
                String.format("%.2f", p99  / 1_000_000.0),
                String.format("%.2f", p999 / 1_000_000.0),
                String.format("%.2f", max  / 1_000_000.0));
    }

    /// Asserts the p99 of the given latency sample is below the
    /// configured `P99_THRESHOLD_MS`. Common assertion across all §4.3
    /// scenarios.
    private static void assertP99Below(final long[] latenciesNs, final int total) {
        long p99ns = latenciesNs[(int) (total * 0.99)];
        assertThat(TimeUnit.NANOSECONDS.toMillis(p99ns))
                .as("p99 latency must be < %d ms (got %d ms)",
                        P99_THRESHOLD_MS,
                        TimeUnit.NANOSECONDS.toMillis(p99ns))
                .isLessThan(P99_THRESHOLD_MS);
    }
}
