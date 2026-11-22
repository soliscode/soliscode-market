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
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.matching.MatchingRecoveryCoordinator;
import com.soliscode.market.matching.VenueSnapshotStore;
import com.soliscode.market.matching.VenueSnapshots;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0210 — a restarted venue restores every resting order, on every instrument, whether recovery
/// replays the whole command log or restores a venue snapshot and replays the rest.
///
/// Before T-0210, recovery skipped the commands up to a watermark written every 64 commands but
/// never restored the book, so any order resting before it vanished on restart. Each scenario here
/// rests orders on two instruments across well over 64 commands (plus place/cancel churn), restarts
/// the venue on the same logs and then checks:
///
///   - time priority at a shared price level survives (the earlier order fills first);
///   - a pre-restart resting order can be cancelled (the session layer agrees with the book);
///   - sweeping each book fills exactly the quantity that rested.
@Tag("system")
class RecoveryRestoresBooksSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR = "RCMARKET";
    private static final String CLIENT = "ARTIORCCLIENT1";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    @Test
    @DisplayName("after a full replay every resting order is back")
    void afterAFullReplayEveryRestingOrderIsBack() throws Exception {
        Path dir = Files.createTempDirectory("rc-books-");
        Books books = new Books();

        ConfigurableApplicationContext first = startVenue(dir, 300);
        try (Session session = new Session(first)) {
            books.rest(session);
        } finally {
            first.close();
        }
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));

        ConfigurableApplicationContext second = startVenue(dir, 300);
        try (Session session = new Session(second)) {
            assertThat(second.getBean(MatchingRecoveryCoordinator.class).restoredSnapshotSeqNo())
                    .as("no snapshot: full replay").isZero();
            books.verify(session);
        } finally {
            second.close();
        }
    }

    @Test
    @DisplayName("after restoring a snapshot and replaying the tail every resting order is back")
    void afterRestoringASnapshotAndReplayingTheTailEveryRestingOrderIsBack() throws Exception {
        Path dir = Files.createTempDirectory("rc-books-snap-");
        Books books = new Books();

        ConfigurableApplicationContext first = startVenue(dir, 1);
        try (Session session = new Session(first)) {
            books.rest(session);
            awaitSnapshotCovering(first);
            books.restTail(session); // after the snapshot: only in the replayed tail
        } finally {
            first.close();
        }
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));

        ConfigurableApplicationContext second = startVenue(dir, 300);
        try (Session session = new Session(second)) {
            assertThat(second.getBean(MatchingRecoveryCoordinator.class).restoredSnapshotSeqNo())
                    .as("recovery restored a snapshot").isPositive();
            books.verify(session);
        } finally {
            second.close();
        }
    }

    /// Waits until the venue has written a snapshot of everything applied so far.
    private static void awaitSnapshotCovering(final ConfigurableApplicationContext venue) {
        long applied = venue.getBean(MatchingInstruments.class).lastSequence();
        VenueSnapshotStore store = venue.getBean(VenueSnapshotStore.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            byte[] latest = store.latest();
            if (latest != null && VenueSnapshots.seqNo(latest) >= applied) {
                return;
            }
            assertThat(System.nanoTime()).as("snapshot covering seqNo %d", applied).isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
    }

    /// The orders a scenario rests and what the restarted venue must hold.
    private static final class Books {
        private String first = "";
        private String second = "";
        private final List<String> cancelledInTail = new ArrayList<>();
        private long aaplQty;
        private long msftQty;
        private final List<String> msftSells = new ArrayList<>();

        /// Rests AAPL bids and MSFT offers across well over 64 commands.
        void rest(final Session session) {
            for (int i = 0; i < 20; i++) {
                long qty = i % 5 + 1;
                session.rest("AAPL", '1', 10 + i, qty);
                aaplQty += qty;
            }
            first = session.rest("AAPL", '1', 31, 5);   // same price, time priority: first ...
            second = session.rest("AAPL", '1', 31, 7);  // ... then second
            for (int i = 0; i < 20; i++) {
                long qty = i % 3 + 2;
                msftSells.add(session.rest("MSFT", '2', 100 + i, qty));
                msftQty += qty;
            }
            for (int i = 0; i < 12; i++) { // churn: place and cancel far from the market
                String id = session.rest("MSFT", '2', 500 + i, 1);
                session.cancel("MSFT", '2', id);
            }
        }

        /// Commands after the snapshot: two more bids and a cancel of a pre-snapshot offer.
        void restTail(final Session session) {
            session.rest("AAPL", '1', 9, 2);
            session.rest("AAPL", '1', 8, 3);
            aaplQty += 5;
            String cancelled = msftSells.get(0);
            session.cancel("MSFT", '2', cancelled);
            cancelledInTail.add(cancelled);
            msftQty -= 2; // msftSells[0] rested 2
        }

        /// Checks the restarted venue holds exactly the resting orders.
        void verify(final Session session) {
            // Time priority at 31: a sell of 5 fills the first order completely, the second not at all.
            String hit = session.send("AAPL", '2', 31, 5);
            assertThat(qty(session.client.awaitExecReportWithType(hit, 'F', TIMEOUT), FixTags.CUM_QTY))
                    .isEqualTo(5L);
            assertThat(qty(session.client.awaitExecReportWithType(first, 'F', TIMEOUT), FixTags.CUM_QTY))
                    .as("the earlier order at 31 filled").isEqualTo(5L);
            // The second is intact and cancellable: the session layer agrees with the rebuilt book.
            assertThat(qty(session.cancel("AAPL", '1', second), FixTags.CUM_QTY))
                    .as("second order at 31 untouched until cancelled").isZero();

            // Every other resting quantity is back: a sweep fills exactly what rested.
            String aaplSweep = session.send("AAPL", '2', 1, aaplQty);
            assertThat(session.filledQuantity(aaplSweep)).as("AAPL resting quantity").isEqualTo(aaplQty);
            String msftSweep = session.send("MSFT", '1', 499, msftQty);
            assertThat(session.filledQuantity(msftSweep)).as("MSFT resting quantity").isEqualTo(msftQty);
        }
    }

    private static long qty(final FixView report, final int tag) {
        return (long) report.getDouble(tag);
    }

    /// One order-entry client on a venue.
    private static final class Session implements AutoCloseable {
        private final ArtioFixTestClient client;

        Session(final ConfigurableApplicationContext venue) {
            venue.getBean(MarketStateManager.class).open();
            int port = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
            client = new ArtioFixTestClient("localhost", port, CLIENT, ACCEPTOR,
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    venue.getBean(MediaDriver.class).aeronDirectoryName());
            client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            client.start();
            ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR, CLIENT, Duration.ofSeconds(10));
        }

        /// Sends a resting limit order and waits for its New ack.
        String rest(final String symbol, final char side, final long price, final long qty) {
            String id = send(symbol, side, price, qty);
            client.awaitExecReportWithType(id, '0', TIMEOUT);
            return id;
        }

        String send(final String symbol, final char side, final long price, final long qty) {
            String id = UUID.randomUUID().toString().substring(0, 8);
            client.send(ArtioNewOrderSingleBuilder.create().clOrdId(id).symbol(symbol).side(side)
                    .orderType('2').quantity(Long.toString(qty)).price(Long.toString(price)).build(), id);
            return id;
        }

        /// Reads an aggressive order's fills until it is fully filled; returns its cumulative quantity.
        long filledQuantity(final String clOrdId) {
            while (true) {
                FixView fill = client.awaitExecReportWithType(clOrdId, 'F', TIMEOUT);
                if (qty(fill, FixTags.LEAVES_QTY) == 0L) {
                    return qty(fill, FixTags.CUM_QTY);
                }
            }
        }

        /// Cancels an order and returns the Canceled execution report.
        FixView cancel(final String symbol, final char side, final String origClOrdId) {
            String id = UUID.randomUUID().toString().substring(0, 8);
            client.send(ArtioOrderCancelRequestBuilder.create().clOrdId(id).origClOrdId(origClOrdId)
                    .symbol(symbol).side(side).build(), id);
            return client.awaitExecReportWithType(id, '4', TIMEOUT);
        }

        @Override
        public void close() {
            client.stop();
        }
    }

    private static ConfigurableApplicationContext startVenue(final Path dir, final int snapshotIntervalSeconds) {
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(org.springframework.boot.WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + SharedPortAllocator.allocate(),
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.persistence.enabled=true",
                        "--market.persistence.command-log-path=" + dir.resolve("commands"),
                        "--market.persistence.event-log-path=" + dir.resolve("events"),
                        "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                        "--market.persistence.snapshot-interval-seconds=" + snapshotIntervalSeconds,
                        // Two instruments (a list property is replaced as a whole).
                        "--market.instruments[0].id=1", "--market.instruments[0].symbol=AAPL",
                        "--market.instruments[0].tick=1", "--market.instruments[0].lowest-price=0.0001",
                        "--market.instruments[0].highest-price=1000", "--market.instruments[0].min-qty=1",
                        "--market.instruments[0].max-qty=10000000", "--market.instruments[0].lot-size=1",
                        "--market.instruments[1].id=2", "--market.instruments[1].symbol=MSFT",
                        "--market.instruments[1].tick=1", "--market.instruments[1].lowest-price=0.0001",
                        "--market.instruments[1].highest-price=1000", "--market.instruments[1].min-qty=1",
                        "--market.instruments[1].max-qty=10000000", "--market.instruments[1].lot-size=1");
    }
}
