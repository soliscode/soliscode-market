/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.throughput;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.marketdata.fixmd.MdArtioFixWriter;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.perf.EventFeedLoadExtension;
import com.soliscode.market.test.IncrementalTopologyBSystemTest;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

/// T-0126 sub-scope A — Topology B **persistence-only** sustained-throughput
/// measurement (sibling to `MarketDataThroughputIT` on Topology A and
/// `MarketDataThroughputTopologyBRelayIT` on the relay-shape variant).
///
/// Extends `IncrementalTopologyBSystemTest` — single Spring context with
/// SOCKET transport + Chronicle Queue command/event log durability, no
/// relay-channel hop. Drives via `MdFixAcceptorBridge.onBookDelta` directly
/// — same pattern as the Topology A throughput IT so the dispatch-→-wire
/// cost is the isolated variable in the Artio vs QFJ comparison.
///
/// Subscriber-count axis: `application-topology-b-incremental.yml` declares
/// MDIBCLIENT1..MDIBCLIENT4 (T-0126 sub-scope A added 2..4). The IT spawns
/// 1, 2, or 4 distinct QFJ initiators.
///
/// Reported metrics per scenario: sent (drive-thread events), srv-ok
/// (successful Artio `trySend`), srv-bp (back-pressured), cli-rx (client-side
/// `35=X` count, aggregate across all subscribers), obs-srv (server-side
/// events/sec/sub), obs-cli (client-side events/sec/sub), loss (%).
@ExtendWith(EventFeedLoadExtension.class) // T-0194: the I-7 with-feed run
class MarketDataThroughputTopologyBIT extends IncrementalTopologyBSystemTest {

    private static final Logger LOG =
            LoggerFactory.getLogger(MarketDataThroughputTopologyBIT.class);

    private static final int INSTRUMENT_ID = 1; // AAPL per the topology-b-incremental yml
    private static final String SYMBOL = "AAPL";
    private static final Duration SCENARIO_DURATION = Duration.ofSeconds(5);
    private static final Duration DRAIN_WINDOW = Duration.ofMillis(500);

    private static final int[] SUBSCRIBER_COUNTS = { 1, 2, 4 };

    /// Target rates same as Topology A's IT — empirical writer-queue ceiling
    /// is hardware-bound, not topology-bound. Persistence-only Topology B
    /// adds Chronicle Queue durability cost per event on the matching side
    /// but does not change the writer-thread → Artio Aeron-publish path.
    private static final int[] TARGET_RATES_1_SUB = { 1_000, 2_000, 4_000, 8_000, 12_000 };
    private static final int[] TARGET_RATES_2_SUB = { 1_000, 2_000, 4_000, 6_000, 8_000 };
    private static final int[] TARGET_RATES_4_SUB = { 500, 1_000, 2_000, 3_000, 4_000 };

    private static final Duration INTER_ITER_DRAIN = Duration.ofSeconds(3);

    @Autowired
    private MdFixAcceptorBridge bridge;

    @Autowired
    private Environment env;

    @Test
    void measureArtioMdThroughput() {
        LOG.info("PERF md.throughput.run.start (dev-B-Persistence) subscribers={}",
                arrayToString(SUBSCRIBER_COUNTS));

        for (int idx = 0; idx < SUBSCRIBER_COUNTS.length; idx++) {
            final int subscriberCount = SUBSCRIBER_COUNTS[idx];
            if (idx > 0) {
                LockSupport.parkNanos(INTER_ITER_DRAIN.toNanos());
            }
            final List<MarketDataTestClient> clients = spawnSubscribers(subscriberCount);
            try {
                runScenario(subscriberCount, /*targetRate=*/ 500,
                        Duration.ofSeconds(2), /*warmup=*/ true);
                for (final int targetRate : targetRatesFor(subscriberCount)) {
                    runScenario(subscriberCount, targetRate, SCENARIO_DURATION, false);
                }
            } finally {
                tearDownSubscribers(clients);
            }
        }
    }

    private static int[] targetRatesFor(final int subscriberCount) {
        return switch (subscriberCount) {
            case 1 -> TARGET_RATES_1_SUB;
            case 2 -> TARGET_RATES_2_SUB;
            case 4 -> TARGET_RATES_4_SUB;
            default -> throw new IllegalArgumentException(
                    "Unconfigured subscriber count: " + subscriberCount);
        };
    }

    private void runScenario(final int subscriberCount, final int targetRate,
                              final Duration duration, final boolean warmup) {
        MdArtioFixWriter.resetThroughputCounters();
        MarketDataTestClient.resetThroughputCounters();
        MarketDataTestClient.setThroughputLeanMode(true);
        try {
            driveAndReport(subscriberCount, targetRate, duration, warmup);
        } finally {
            MarketDataTestClient.setThroughputLeanMode(false);
        }
    }

    private void driveAndReport(final int subscriberCount, final int targetRate,
                                 final Duration duration, final boolean warmup) {
        final long intervalNanos = TimeUnit.SECONDS.toNanos(1L) / targetRate;
        final BookDelta delta = makeSyntheticDelta();

        final long startNanos = System.nanoTime();
        final long endNanos = startNanos + duration.toNanos();
        long nextSendNanos = startNanos;
        long sent = 0L;

        while (System.nanoTime() < endNanos) {
            final long now = System.nanoTime();
            if (now < nextSendNanos) {
                continue;
            }
            bridge.onBookDelta(INSTRUMENT_ID, delta);
            sent++;
            nextSendNanos += intervalNanos;
        }

        final long actualDurationNanos = System.nanoTime() - startNanos;
        LockSupport.parkNanos(DRAIN_WINDOW.toNanos());

        final long srvOk = MdArtioFixWriter.THROUGHPUT_SEND_OK.get();
        final long srvBp = MdArtioFixWriter.THROUGHPUT_SEND_BACKPRESSURED.get();
        final long cliRx = MarketDataTestClient.THROUGHPUT_RECEIVED_INCREMENTAL.get();

        final double actualDurationSec = actualDurationNanos / 1_000_000_000.0;
        final double obsSrvRatePerSub = srvOk / actualDurationSec / subscriberCount;
        final double obsCliRatePerSub = cliRx / actualDurationSec / subscriberCount;
        final double lossPct = srvOk == 0L ? 0.0 : (1.0 - (double) cliRx / srvOk) * 100.0;

        LOG.info("PERF md.throughput (dev-B-Persistence) {} subs={} target-rate={}/s "
                + "sent={} srv-ok={} srv-bp={} cli-rx={} obs-srv={}/s/sub "
                + "obs-cli={}/s/sub loss={}%",
                warmup ? "WARMUP" : "MEAS",
                subscriberCount, targetRate, sent, srvOk, srvBp, cliRx,
                (long) obsSrvRatePerSub, (long) obsCliRatePerSub,
                String.format("%.2f", lossPct));
    }

    private List<MarketDataTestClient> spawnSubscribers(final int count) {
        final int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);
        final List<MarketDataTestClient> clients = new ArrayList<>(count);
        clients.add(marketDataClient);
        marketDataClient.subscribeIncremental(SYMBOL);
        marketDataClient.awaitSnapshot(SYMBOL, Duration.ofSeconds(5));

        for (int i = 1; i < count; i++) {
            final String senderCompId = "MDIBCLIENT" + (i + 1);
            final MarketDataTestClient extra = new MarketDataTestClient(
                    "localhost", mdPort, senderCompId, "IBMARKET");
            extra.start();
            extra.subscribeIncremental(SYMBOL);
            extra.awaitSnapshot(SYMBOL, Duration.ofSeconds(5));
            clients.add(extra);
        }

        LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        return clients;
    }

    private void tearDownSubscribers(final List<MarketDataTestClient> clients) {
        for (int i = 0; i < clients.size(); i++) {
            final MarketDataTestClient c = clients.get(i);
            try {
                c.unsubscribe(SYMBOL);
            } catch (final RuntimeException ignored) {
                // Unsubscribe is best-effort during teardown.
            }
            if (i > 0) {
                c.stop();
            }
        }
    }

    private static BookDelta makeSyntheticDelta() {
        return new BookDelta() {
            private long seq;
            @Override public long sequenceNumber() { return ++seq; }
            @Override public int instrumentId() { return INSTRUMENT_ID; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int entry) { return 0; }
            @Override public int updateAction(final int entry) { return 0; }
            @Override public long price(final int entry) { return 100_500_000_000L; }
            @Override public long quantity(final int entry) { return 10L; }
            @Override public int orderCount(final int entry) { return 0; }
        };
    }

    private static String arrayToString(final int[] arr) {
        final StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(arr[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}
