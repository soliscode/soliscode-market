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
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import quickfix.fix44.NewOrderSingle;

/// T-0126 sub-scope A — Topology C (Aeron-relay) sustained-throughput
/// measurement. Sibling to `MarketDataThroughputTopologyBRelayIT`
/// (Chronicle Queue relay) — same driver pattern, different relay
/// channel implementation.
///
/// Extends `TopologyCRelaySystemTest` — embedded Aeron `MediaDriver` +
/// two Spring contexts in one JVM, primary + relay split via
/// `AeronRelayChannel`. Drives via `orderEntryClient.send(NewOrderSingle)`
/// so events flow through matching on the primary, are published as
/// `DELTA` frames over Aeron IPC to the relay context, polled and
/// decoded by `RelayFramePollLoop`, dispatched through
/// `MdFixAcceptorBridge`, and emitted on the wire by `MdArtioFixWriter`.
/// The Aeron IPC relay-channel hop is in the loop on every measured event.
///
/// Subscriber-count axis: `application-topology-c-relay.yml` declares
/// CMDCLIENT1..CMDCLIENT4 (T-0126 sub-scope A added 2..4). The IT spawns
/// 1, 2, or 4 distinct QFJ initiators against the relay's MD acceptor.
///
/// Reported metrics per scenario match the Topology B-Relay IT: orders-sent,
/// srv-ok, srv-bp, cli-rx, obs-srv/sub, obs-cli/sub, loss%.
class MarketDataThroughputTopologyCIT extends TopologyCRelaySystemTest {

    private static final Logger log =
            LoggerFactory.getLogger(MarketDataThroughputTopologyCIT.class);

    private static final String SYMBOL = "AAPL";
    private static final Duration SCENARIO_DURATION = Duration.ofSeconds(5);
    private static final Duration DRAIN_WINDOW = Duration.ofMillis(1000);

    private static final int[] SUBSCRIBER_COUNTS = { 1, 2, 4 };

    private static final int[] TARGET_RATES_1_SUB = { 500, 1_000, 2_000, 4_000, 6_000 };
    private static final int[] TARGET_RATES_2_SUB = { 500, 1_000, 2_000, 3_000, 4_000 };
    private static final int[] TARGET_RATES_4_SUB = { 250, 500, 1_000, 1_500, 2_000 };

    private static final Duration INTER_ITER_DRAIN = Duration.ofSeconds(3);

    private long clOrdIdSeq;

    @Test
    void measureArtioMdThroughput() {
        log.info("PERF md.throughput.run.start (dev-C) subscribers={}",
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

        if (lastClOrdId != null) {
            try {
                orderEntryClient.awaitExecReport(lastClOrdId, Duration.ofSeconds(30));
            } catch (RuntimeException ignored) {
                // Best-effort drain anchor.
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

        log.info("PERF md.throughput (dev-C) {} subs={} target-rate={}/s "
                + "orders-sent={} srv-ok={} srv-bp={} cli-rx={} "
                + "obs-srv={}/s/sub obs-cli={}/s/sub loss={}%",
                warmup ? "WARMUP" : "MEAS",
                subscriberCount, targetRate, ordersSent, srvOk, srvBp, cliRx,
                (long) obsSrvRatePerSub, (long) obsCliRatePerSub,
                String.format("%.2f", lossPct));
    }

    private String nextClOrdId(final boolean warmup) {
        return (warmup ? "CTHRU-WU-" : "CTHRU-") + (++clOrdIdSeq);
    }

    private List<MarketDataTestClient> spawnSubscribers(final int count) {
        final List<MarketDataTestClient> clients = new ArrayList<>(count);
        clients.add(marketDataClient);
        marketDataClient.subscribeIncremental(SYMBOL);
        marketDataClient.awaitSnapshot(SYMBOL, Duration.ofSeconds(5));

        final int mdPort = relayContext().getEnvironment()
                .getRequiredProperty("market.market-data.port", Integer.class);
        for (int i = 1; i < count; i++) {
            final String senderCompId = "CMDCLIENT" + (i + 1);
            final MarketDataTestClient extra = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(
                            mdPort, senderCompId, "CMARKET",
                            /*relaxedFieldValidation=*/ true),
                    senderCompId, "CMARKET");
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
