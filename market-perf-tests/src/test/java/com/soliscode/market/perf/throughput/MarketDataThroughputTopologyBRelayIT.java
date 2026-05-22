package com.soliscode.market.perf.throughput;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.marketdata.fixmd.MdArtioFixWriter;
import com.soliscode.market.test.TopologyBRelaySystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import quickfix.fix44.NewOrderSingle;

/// T-0126 sub-scope A — Topology B **relay-shape** sustained-throughput
/// measurement. Sibling to `MarketDataThroughputTopologyBIT` (single-context
/// persistence-only) and `MarketDataThroughputTopologyCIT` (Aeron relay).
///
/// Extends `TopologyBRelaySystemTest` — two Spring contexts in one JVM,
/// primary + relay split via `ChronicleRelayChannel`. Drives via
/// `orderEntryClient.send(NewOrderSingle)` so events flow through the
/// matching engine on the primary, are published as `DELTA` frames to the
/// Chronicle Queue relay channel, tailed and decoded by the relay's
/// `RelayFramePollLoop`, dispatched through `MdFixAcceptorBridge`, and
/// emitted on the wire by `MdArtioFixWriter`. The relay-channel IPC hop is
/// in the loop on every measured event.
///
/// **Why drive via matching rather than the bridge.** For relay-shape
/// topologies, calling `bridge.onBookDelta` directly bypasses the
/// relay-channel hop — the bridge lives in the relay context, downstream
/// of the relay. To measure the production-shape throughput including the
/// relay hop, the driver must be upstream (the primary's matching engine).
/// The trade-off: matching cost is now in the measurement loop. Target
/// rates are scaled down from the Topology A baseline accordingly.
///
/// Subscriber-count axis: `application-topology-b-relay.yml` declares
/// BMDCLIENT1..BMDCLIENT4 (T-0126 sub-scope A added 2..4). The IT spawns
/// 1, 2, or 4 distinct QFJ initiators against the relay's MD acceptor.
///
/// Reported metrics per scenario: orders-sent (drive-thread orders),
/// srv-ok (successful Artio `trySend` on the relay side), srv-bp
/// (back-pressured), cli-rx (client-side `35=X` count, aggregate across
/// subscribers), obs-srv (server-side events/sec/sub), obs-cli
/// (client-side events/sec/sub), loss (%).
class MarketDataThroughputTopologyBRelayIT extends TopologyBRelaySystemTest {

    private static final Logger log =
            LoggerFactory.getLogger(MarketDataThroughputTopologyBRelayIT.class);

    private static final String SYMBOL = "AAPL";
    private static final Duration SCENARIO_DURATION = Duration.ofSeconds(5);
    /// Drain window after the drive loop ends — primary → Chronicle write +
    /// fsync → relay tail → decode → dispatch → writer → Artio → TCP →
    /// initiator → fromApp. Larger than Topology A's 500 ms because the
    /// relay hop is in the path.
    private static final Duration DRAIN_WINDOW = Duration.ofMillis(1000);

    private static final int[] SUBSCRIBER_COUNTS = { 1, 2, 4 };

    /// Target rates scaled down from Topology A's bridge-driven IT — the
    /// matching engine is now in the loop, plus the Chronicle Queue relay
    /// hop. Empirical ceiling will be measured; this is the operating zone.
    private static final int[] TARGET_RATES_1_SUB = { 500, 1_000, 2_000, 4_000, 6_000 };
    private static final int[] TARGET_RATES_2_SUB = { 500, 1_000, 2_000, 3_000, 4_000 };
    private static final int[] TARGET_RATES_4_SUB = { 250, 500, 1_000, 1_500, 2_000 };

    private static final Duration INTER_ITER_DRAIN = Duration.ofSeconds(3);

    /// clOrdId counter — monotonic across the test class so the per-order
    /// awaitExecReport calls at warmup-tail and scenario-tail anchor on a
    /// known final clOrdId.
    private long clOrdIdSeq;

    @Test
    void measureArtioMdThroughput() {
        log.info("PERF md.throughput.run.start (dev-B-Relay) subscribers={}",
                arrayToString(SUBSCRIBER_COUNTS));

        for (int idx = 0; idx < SUBSCRIBER_COUNTS.length; idx++) {
            final int subscriberCount = SUBSCRIBER_COUNTS[idx];
            if (idx > 0) {
                LockSupport.parkNanos(INTER_ITER_DRAIN.toNanos());
            }
            final List<MarketDataTestClient> clients = spawnSubscribers(subscriberCount);
            try {
                runScenario(subscriberCount, /*targetRate=*/ 250,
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

        final long startNanos = System.nanoTime();
        final long endNanos = startNanos + duration.toNanos();
        long nextSendNanos = startNanos;
        long ordersSent = 0L;
        String lastClOrdId = null;

        while (System.nanoTime() < endNanos) {
            final long now = System.nanoTime();
            if (now < nextSendNanos) {
                continue;
            }
            lastClOrdId = nextClOrdId(warmup);
            // Alternate side + spread the price across two levels so each
            // order rests at a distinct (side, price) and emits one
            // BookDelta entry. Far-from-market so nothing crosses.
            final char side = (ordersSent % 2 == 0) ? '1' : '2';
            final BigDecimal price = (ordersSent % 2 == 0)
                    ? new BigDecimal("90.00")
                    : new BigDecimal("110.00");
            final NewOrderSingle nos = NewOrderSingleBuilder.create()
                    .clOrdId(lastClOrdId)
                    .symbol(SYMBOL).side(side)
                    .orderType('2').quantity(new BigDecimal("1"))
                    .price(price)
                    .build();
            orderEntryClient.send(nos);
            ordersSent++;
            nextSendNanos += intervalNanos;
        }

        final long actualDurationNanos = System.nanoTime() - startNanos;

        // Wait for the last order's ExecutionReport so we know the matching
        // engine fully drained the drive-thread's send queue before we read
        // the wire-side counters.
        if (lastClOrdId != null) {
            try {
                orderEntryClient.awaitExecReport(lastClOrdId, Duration.ofSeconds(30));
            } catch (RuntimeException ignored) {
                // Best-effort drain anchor; throughput numbers still
                // measured from the wire-side counters below.
            }
        }
        LockSupport.parkNanos(DRAIN_WINDOW.toNanos());

        final long srvOk = MdArtioFixWriter.THROUGHPUT_SEND_OK.get();
        final long srvBp = MdArtioFixWriter.THROUGHPUT_SEND_BACKPRESSURED.get();
        final long cliRx = MarketDataTestClient.THROUGHPUT_RECEIVED_INCREMENTAL.get();

        final double actualDurationSec = actualDurationNanos / 1_000_000_000.0;
        final double obsSrvRatePerSub = srvOk / actualDurationSec / subscriberCount;
        final double obsCliRatePerSub = cliRx / actualDurationSec / subscriberCount;
        final double lossPct = srvOk == 0L ? 0.0 : (1.0 - (double) cliRx / srvOk) * 100.0;

        log.info("PERF md.throughput (dev-B-Relay) {} subs={} target-rate={}/s "
                + "orders-sent={} srv-ok={} srv-bp={} cli-rx={} "
                + "obs-srv={}/s/sub obs-cli={}/s/sub loss={}%",
                warmup ? "WARMUP" : "MEAS",
                subscriberCount, targetRate, ordersSent, srvOk, srvBp, cliRx,
                (long) obsSrvRatePerSub, (long) obsCliRatePerSub,
                String.format("%.2f", lossPct));
    }

    private String nextClOrdId(final boolean warmup) {
        return (warmup ? "BRTHRU-WU-" : "BRTHRU-") + (++clOrdIdSeq);
    }

    private List<MarketDataTestClient> spawnSubscribers(final int count) {
        final List<MarketDataTestClient> clients = new ArrayList<>(count);
        clients.add(marketDataClient);
        marketDataClient.subscribeIncremental(SYMBOL);
        marketDataClient.awaitSnapshot(SYMBOL, Duration.ofSeconds(5));

        // Additional clients connect to the relay context's MD acceptor —
        // the relay's bound port is exposed through its Spring Environment.
        final int mdPort = relayContext().getEnvironment()
                .getRequiredProperty("market.market-data.port", Integer.class);
        for (int i = 1; i < count; i++) {
            final String senderCompId = "BMDCLIENT" + (i + 1);
            final MarketDataTestClient extra = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(
                            mdPort, senderCompId, "BMARKET",
                            /*relaxedFieldValidation=*/ true),
                    senderCompId, "BMARKET");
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
            } catch (RuntimeException ignored) {
                // Unsubscribe is best-effort during teardown.
            }
            if (i > 0) {
                c.stop();
            }
        }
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
