/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.marketdata.fixmd.MdArtioFixWriter;
import com.soliscode.market.marketdata.fixmd.MdFixEventDispatcher;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0259 — market data at the scale the simulator reported a stall at: 200 market-data
/// sessions, 12 instruments each, about 2,400 subscriptions over 100 instruments. Every
/// subscription is served (its first `35=W` arrives) or refused (`35=Y`).
///
/// The venue is started on its own (the `restart-test` profile), with its instruments and
/// market-data sessions given on the command line.
@Tag("system")
class MarketDataScaleSystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataScaleSystemTest.class);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final int INSTRUMENTS = setting("instruments", 100);
    private static final int SESSIONS = setting("sessions", 200);
    private static final int PER_SESSION = setting("per-session", 12);
    /// Order pairs per second across the instruments while the subscriptions are made (each
    /// pair: a buy that rests, a sell that trades with it). 0 for quiet books.
    private static final int PAIRS_PER_SECOND = setting("pairs-per-second", 1_000);
    /// Price levels rested on the bid of every instrument before the subscriptions, below the
    /// price the trader trades at. More than the venue's market-data depth (5) is a deep book.
    private static final int LEVELS = setting("levels", 8);
    private static final Duration SERVED_WITHIN = Duration.ofSeconds(60);
    /// How long trading goes on once every subscription is served, to measure delivery.
    private static final int HOLD_SECONDS = setting("hold-seconds", 10);
    private static final String TRADER_COMP_ID = "ARTIORCCLIENT1";

    @Test
    @DisplayName("every subscription is served at 200 sessions and 2400 subscriptions")
    void everySubscriptionIsServedAt200SessionsAnd2400Subscriptions() throws Exception {
        Path dir = Files.createTempDirectory("md-scale-");
        int oePort = SharedPortAllocator.allocate();
        int mdPort = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(oePort, mdPort, dir);
        List<MarketDataTestClient> clients = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(32);
        AtomicBoolean trading = new AtomicBoolean(true);
        AtomicLong pairsSent = new AtomicLong();
        Thread trader = null;
        ArtioFixTestClient orderEntry = null;
        try {
            venue.getBean(MarketStateManager.class).open();
            if (PAIRS_PER_SECOND > 0) {
                ArtioFixTestClient oe = new ArtioFixTestClient("localhost", oePort, TRADER_COMP_ID, ACCEPTOR_COMP_ID,
                        ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                        venue.getBean(MediaDriver.class).aeronDirectoryName());
                oe.libraryStreamIds(13, 14);
                oe.start();
                ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, TRADER_COMP_ID, Duration.ofSeconds(10));
                orderEntry = oe;
                restDeepBids(oe);
                trader = new Thread(() -> trade(oe, trading, pairsSent), "md-scale-trader");
                trader.setDaemon(true);
                trader.start();
            }
            startSessions(pool, mdPort, clients);
            long subscribedAt = System.nanoTime();
            for (int s = 0; s < SESSIONS; s++) {
                for (int k = 0; k < PER_SESSION; k++) {
                    clients.get(s).subscribe(symbol(s, k));
                }
            }

            List<String> examples = new ArrayList<>();
            int unserved = countUnserved(clients, subscribedAt, examples);
            long servedAfterMillis = Duration.ofNanos(System.nanoTime() - subscribedAt).toMillis();
            for (final MarketDataTestClient client : clients) {
                client.clearCaptured();
            }
            long heldFrom = MarketDataTestClient.THROUGHPUT_RECEIVED_SNAPSHOT.get();
            long pairsFrom = pairsSent.get();
            LockSupport.parkNanos(Duration.ofSeconds(HOLD_SECONDS).toNanos());
            long delivered = MarketDataTestClient.THROUGHPUT_RECEIVED_SNAPSHOT.get() - heldFrom;
            MdFixEventDispatcher dispatcher = venue.getBean(MdFixEventDispatcher.class);
            LOG.info("T-0259 scale: venue counters: sent {}, send refused {}, resync snapshots {}, "
                    + "slow-consumer disconnects {}", MdArtioFixWriter.THROUGHPUT_SEND_OK.get(),
                    MdArtioFixWriter.THROUGHPUT_SEND_BACKPRESSURED.get(), dispatcher.resyncSnapshotCount(),
                    dispatcher.slowConsumerDisconnectCount());
            LOG.info("T-0259 scale: over {} s of trading ({} pairs) after serving: {} 35=W delivered",
                    HOLD_SECONDS, pairsSent.get() - pairsFrom, delivered);
            LOG.info("T-0259 scale: {} sessions x {} = {} subscriptions over {} instruments at {} pairs/s: "
                    + "{} unserved, served within {} ms", SESSIONS, PER_SESSION, SESSIONS * PER_SESSION, INSTRUMENTS,
                    PAIRS_PER_SECOND, unserved, servedAfterMillis);
            assertThat(unserved).as("subscriptions with neither a 35=W nor a 35=Y; e.g. %s", examples).isZero();
        } finally {
            trading.set(false);
            if (trader != null) {
                trader.join(5_000);
            }
            if (orderEntry != null) {
                orderEntry.stop();
            }
            stopSessions(pool, clients);
            pool.shutdownNow();
            venue.close();
        }
    }

    /// Rests [#LEVELS] one-lot bids on every instrument, below the price the trader trades at.
    private static void restDeepBids(final ArtioFixTestClient oe) {
        for (int i = 0; i < INSTRUMENTS; i++) {
            for (int level = 1; level <= LEVELS; level++) {
                oe.send(ArtioNewOrderSingleBuilder.create().clOrdId("L" + i + "-" + level).symbol("SYM" + i)
                        .side('1').orderType('2').quantity("1").price("0." + (50 - level)).build());
            }
        }
    }

    /// Starts the [#SESSIONS] market-data sessions on the pool and adds them to `clients`.
    private static void startSessions(final ExecutorService pool, final int mdPort,
            final List<MarketDataTestClient> clients) throws Exception {
        List<Future<MarketDataTestClient>> started = new ArrayList<>();
        for (int s = 0; s < SESSIONS; s++) {
            String compId = "MDSCALE" + s;
            started.add(pool.submit(() -> {
                MarketDataTestClient client = new MarketDataTestClient("localhost", mdPort, compId,
                        ACCEPTOR_COMP_ID);
                client.start();
                return client;
            }));
        }
        for (final Future<MarketDataTestClient> f : started) {
            clients.add(f.get());
        }
    }

    /// Counts the subscriptions not served within [#SERVED_WITHIN] of `subscribedAt`, adding up
    /// to ten of them to `examples`.
    private static int countUnserved(final List<MarketDataTestClient> clients, final long subscribedAt,
            final List<String> examples) {
        int unserved = 0;
        for (int s = 0; s < SESSIONS; s++) {
            for (int k = 0; k < PER_SESSION; k++) {
                Duration left = SERVED_WITHIN.minusNanos(System.nanoTime() - subscribedAt);
                if (!served(clients.get(s), symbol(s, k), left)) {
                    unserved++;
                    if (examples.size() < 10) {
                        examples.add("MDSCALE" + s + "/" + symbol(s, k));
                    }
                }
            }
        }
        return unserved;
    }

    /// Stops every market-data session on the pool and waits for them all.
    private static void stopSessions(final ExecutorService pool, final List<MarketDataTestClient> clients)
            throws Exception {
        List<Future<?>> stopped = new ArrayList<>();
        for (final MarketDataTestClient client : clients) {
            stopped.add(pool.submit(() -> {
                try {
                    client.stop();
                } catch (final RuntimeException e) {
                    LOG.debug("stop: {}", e.toString());
                }
            }));
        }
        for (final Future<?> f : stopped) {
            f.get();
        }
    }

    /// Sends order pairs round the instruments at [#PAIRS_PER_SECOND] until told to stop.
    private static void trade(final ArtioFixTestClient client, final AtomicBoolean trading, final AtomicLong sent) {
        long intervalNanos = 1_000_000_000L / PAIRS_PER_SECOND;
        long next = System.nanoTime();
        long n = 0;
        while (trading.get()) {
            String symbol = "SYM" + (n % INSTRUMENTS);
            try {
                client.send(ArtioNewOrderSingleBuilder.create().clOrdId("B" + n).symbol(symbol).side('1')
                        .orderType('2').quantity("1").price("1").build());
                client.send(ArtioNewOrderSingleBuilder.create().clOrdId("S" + n).symbol(symbol).side('2')
                        .orderType('2').quantity("1").price("1").build());
                sent.incrementAndGet();
            } catch (final RuntimeException e) {
                LOG.debug("trader: {}", e.toString());
            }
            n++;
            next = Math.max(next + intervalNanos, System.nanoTime() - intervalNanos);
            long wait = next - System.nanoTime();
            if (wait > 0) {
                LockSupport.parkNanos(wait);
            }
        }
    }

    /// A size of the run: environment variable `MD_SCALE_<NAME>` (surefire's forks inherit the
    /// environment, not Maven's system properties), or the default.
    private static int setting(final String name, final int defaultValue) {
        String value = System.getenv("MD_SCALE_" + name.toUpperCase(java.util.Locale.ROOT).replace('-', '_'));
        return value == null || value.isBlank() ? defaultValue : Integer.parseInt(value.trim());
    }

    private static boolean served(final MarketDataTestClient client, final String symbol, final Duration within) {
        try {
            client.awaitSnapshot(symbol, within.isNegative() ? Duration.ofMillis(1) : within);
            return true;
        } catch (final AssertionError | RuntimeException e) {
            return false;
        }
    }

    /// The `k`-th instrument of session `s`: spread so that every instrument has subscribers.
    private static String symbol(final int s, final int k) {
        return "SYM" + ((s * PER_SESSION + k) % INSTRUMENTS);
    }

    private static ConfigurableApplicationContext startVenue(final int oePort, final int mdPort, final Path dir) {
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + oePort,
                "--market.market-data.port=" + mdPort,
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.eod.output-dir=" + dir.resolve("eod"),
                "--market.persistence.enabled=true",
                // Room for the trader's in-flight orders: its buys are counted as resting until filled.
                "--market.matching.order-state-pool-size=262144",
                "--market.pre-trade.max-resting-orders=131072",
                // As a venue runs outside the in-JVM harness (T-0257); these clients are plain TCP.
                "--market.artio.market-data.sole-library=" + (setting("sole-library", 1) != 0)));
        for (int i = 0; i < INSTRUMENTS; i++) {
            String p = "--market.instruments[" + i + "].";
            args.addAll(List.of(p + "id=" + (i + 1), p + "symbol=SYM" + i, p + "tick=0.01",
                    p + "lowest-price=0.0001", p + "highest-price=10000", p + "min-qty=1", p + "max-qty=1000000",
                    p + "lot-size=1", p + "shard=0"));
        }
        for (int s = 0; s < SESSIONS; s++) {
            String p = "--market.sessions.list[" + s + "].";
            args.addAll(List.of(p + "target-comp-id=MDSCALE" + s, p + "heartbeat-interval=30",
                    p + "cancel-on-disconnect=false", p + "session-type=MARKET_DATA"));
        }
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
