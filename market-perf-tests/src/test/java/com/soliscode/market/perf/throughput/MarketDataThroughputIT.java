package com.soliscode.market.perf.throughput;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.marketdata.fixmd.MdArtioFixWriter;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.test.IncrementalTopologyASystemTest;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

/// T-0125 sub-scope A — sustained-throughput measurement for the Artio MD
/// path under varying subscriber counts.
///
/// Drives synthetic [BookDelta] events through `MdFixAcceptorBridge.onBookDelta`
/// at increasing target rates, reads the server-side atomic counter exported
/// by `MdArtioFixWriter` (successful `Session.trySend` returns + back-pressure
/// count), and the client-side atomic counter exported by `MarketDataTestClient`
/// (`35=X` arrivals across every spawned subscriber in the JVM). Outputs a
/// `PERF md.throughput` line per scenario so the perf report can be parsed
/// out of the surefire log without rerunning.
///
/// **Why drive the bridge directly rather than the matching engine.** The
/// migration the perf report informs (T-0121) changed the dispatch → wire
/// path; the matching-engine event-emission cost is unchanged. Calling
/// `bridge.onBookDelta` directly isolates the variable. The matching layer's
/// own throughput is covered by other ITs.
///
/// **Subscriber-count axis.** `topology-a-incremental.yml` declares
/// MDICLIENT1..MDICLIENT4. The IT spawns 1, 2, or 4 distinct QFJ initiators
/// (additional CompIDs would require a YAML extension; deferred). The
/// dispatcher's fan-out cost scales with the count of registered subscribers
/// on the same instrument — the test packs them all onto AAPL so the
/// fan-out per BookDelta hits every spawned subscriber.
///
/// **Reported metrics per scenario:** sent (drive-thread events), srv-ok
/// (successful `trySend`), srv-bp (back-pressured), cli-rx (client-side
/// `35=X` count, aggregate across all subscribers), obs-srv (server-side
/// events/sec/sub), obs-cli (client-side events/sec/sub), loss (% of
/// server-sent that didn't reach the client = drop / queue overflow / etc).
class MarketDataThroughputIT extends IncrementalTopologyASystemTest {

    private static final Logger log = LoggerFactory.getLogger(MarketDataThroughputIT.class);

    private static final int INSTRUMENT_ID = 1; // AAPL per the topology-a yml
    private static final String SYMBOL = "AAPL";
    private static final Duration SCENARIO_DURATION = Duration.ofSeconds(5);
    /// Settle window after the drive loop ends, before reading client-side
    /// counters. The wire path (writer thread → Aeron → Artio engine → TCP →
    /// QFJ initiator → fromApp) needs a moment to fully flush.
    private static final Duration DRAIN_WINDOW = Duration.ofMillis(500);

    /// Subscriber-count axis. Limited to {1, 2, 4} until additional MD
    /// CompIDs are added to `topology-a-incremental.yml`.
    private static final int[] SUBSCRIBER_COUNTS = { 1, 2, 4 };

    /// Target rates per scenario, in events/sec, **per drive thread (i.e.
    /// BookDelta calls)**. Each call fans out to all subscribers, so total
    /// server-side trySend rate is `target × subscribers`. Empirically the
    /// total trySend ceiling is ~16k/s on this hardware (writer SPSC queue
    /// capacity = 256, drains via the writer thread); above that the queue
    /// overflows and back-pressure kicks in. The rate budget per
    /// subscriber count is set to keep total below the ceiling with margin.
    ///
    /// `targetRatesFor(subscribers)` returns the appropriate slice.
    private static final int[] TARGET_RATES_1_SUB = { 1_000, 2_000, 4_000, 8_000, 12_000 };
    private static final int[] TARGET_RATES_2_SUB = { 1_000, 2_000, 4_000, 6_000, 8_000 };
    private static final int[] TARGET_RATES_4_SUB = { 500, 1_000, 2_000, 3_000, 4_000 };

    /// Pause between subscriber-count iterations to let the writer thread
    /// drain any backlog from the prior iteration's highest-rate scenario
    /// before the next iteration spawns new subscribers (which would
    /// otherwise sit behind the backlog and miss their initial-snapshot
    /// 5-second timeout).
    private static final Duration INTER_ITER_DRAIN = Duration.ofSeconds(3);

    @Autowired
    private MdFixAcceptorBridge bridge;

    @Autowired
    private Environment env;

    @Test
    void measureArtioMdThroughput() {
        log.info("PERF md.throughput.run.start subscribers={}", arrayToString(SUBSCRIBER_COUNTS));

        for (int idx = 0; idx < SUBSCRIBER_COUNTS.length; idx++) {
            final int subscriberCount = SUBSCRIBER_COUNTS[idx];
            if (idx > 0) {
                LockSupport.parkNanos(INTER_ITER_DRAIN.toNanos());
            }
            final List<MarketDataTestClient> clients = spawnSubscribers(subscriberCount);
            try {
                // Warmup — drive one scenario at low rate to JIT-compile the
                // dispatch / writer / framer path before measurement.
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
            // Ensure lean-mode reverts even if the drive loop threw — the
            // shared `MarketDataTestClient` would otherwise drop snapshots
            // for the next test class in the JVM.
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
                // Short spin — interval-spaced drive without unscheduling.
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

        log.info("PERF md.throughput {} subs={} target-rate={}/s sent={} srv-ok={} srv-bp={} "
                + "cli-rx={} obs-srv={}/s/sub obs-cli={}/s/sub loss={}%",
                warmup ? "WARMUP" : "MEAS",
                subscriberCount, targetRate, sent, srvOk, srvBp, cliRx,
                (long) obsSrvRatePerSub, (long) obsCliRatePerSub,
                String.format("%.2f", lossPct));
    }

    private List<MarketDataTestClient> spawnSubscribers(final int count) {
        final int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);
        final List<MarketDataTestClient> clients = new ArrayList<>(count);
        // Clients beyond the first reuse MDICLIENT{i+1} (the shared first client
        // is the one spawned by IncrementalTopologyASystemTest.SharedClients).
        // For count=1 we reuse the shared marketDataClient; for higher counts
        // we add additional ones.
        clients.add(marketDataClient);
        marketDataClient.subscribeIncremental(SYMBOL);
        marketDataClient.awaitSnapshot(SYMBOL, Duration.ofSeconds(5));

        for (int i = 1; i < count; i++) {
            final String senderCompId = "MDICLIENT" + (i + 1);
            final MarketDataTestClient extra = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(
                            mdPort, senderCompId, "IMARKET",
                            /*relaxedFieldValidation=*/ true),
                    senderCompId, "IMARKET");
            extra.start();
            extra.subscribeIncremental(SYMBOL);
            extra.awaitSnapshot(SYMBOL, Duration.ofSeconds(5));
            clients.add(extra);
        }

        // Drain any initial 35=W messages so the throughput counter measures
        // ONLY the 35=X events we drive.
        LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        return clients;
    }

    private void tearDownSubscribers(final List<MarketDataTestClient> clients) {
        // The first client is the shared `marketDataClient` — DON'T stop it,
        // just unsubscribe; the base class's `@BeforeEach.testResetService`
        // call resets bridge state for the next test.
        for (int i = 0; i < clients.size(); i++) {
            final MarketDataTestClient c = clients.get(i);
            try {
                c.unsubscribe(SYMBOL);
            } catch (RuntimeException ignored) {
                // Unsubscribe is best-effort during teardown.
            }
            if (i > 0) {
                c.stop();
            }
        }
    }

    /// Pre-allocated synthetic delta: 1 entry, side=0 (bid), updateAction=0
    /// (New), price=100.50 in fixed-point, quantity=10. Matches the shape
    /// `Fix44StandardPlugin` emits for a single new bid-level event.
    private static BookDelta makeSyntheticDelta() {
        return new BookDelta() {
            private long seq;
            @Override public long sequenceNumber() { return ++seq; }
            @Override public int instrumentId() { return INSTRUMENT_ID; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int entry) { return 0; }
            @Override public int updateAction(final int entry) { return 0; }
            @Override public long price(final int entry) { return 100_5000L; }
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
