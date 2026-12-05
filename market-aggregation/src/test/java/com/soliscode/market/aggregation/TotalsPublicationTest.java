/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.net.DatagramSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import org.agrona.CloseHelper;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PublishedTotals.Pair;
import com.soliscode.market.api.Side;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.ShardFreshness;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.exceptions.RegistrationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0584 (ADR 058, sections 3 and 4): a gateway's [TotalsClient] subscribes to a replica's
/// [TotalsPublisher] over Aeron, on a media driver of the test's own, and keeps its [TotalsCopy] from
/// a whole publication and then the changes. The test plays the applying thread, handing turns over.
/// A gap is made by a replica that the test writes by hand.
@Tag("integration")
class TotalsPublicationTest {

    private static final long TIMEOUT = Duration.ofSeconds(20).toNanos();
    private static final int GATEWAY = 1;
    private static final int OTHER = 2;

    @TempDir
    private Path dir;

    private MediaDriver driver;
    private Aeron aeron;
    private String endpoint = "";
    private final List<AutoCloseable> open = new ArrayList<>();

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(dir.resolve("driver").toString())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    }

    @AfterEach
    void stop() {
        for (int i = open.size() - 1; i >= 0; i--) {
            CloseHelper.quietClose(open.get(i));
        }
        aeron.close();
        driver.close();
    }

    private static int freePort() {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /// Waits for a condition, polling, for at most [#TIMEOUT].
    private static void await(final String what, final BooleanSupplier condition, final Runnable each) {
        long deadline = System.nanoTime() + TIMEOUT;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() - deadline).as("waited for " + what).isNegative();
            each.run();
            LockSupport.parkNanos(1_000_000L);
        }
    }

    /// Makes what listens at the endpoint, at a free port. A port that was free when it was looked for
    /// can be taken before the media driver binds it: another is tried.
    private <T extends AutoCloseable> T bound(final Function<String, T> make) {
        RegistrationException last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            endpoint = "localhost:" + freePort();
            try {
                T made = make.apply(endpoint);
                open.add(made);
                return made;
            } catch (final RegistrationException e) {
                last = e;
            }
        }
        throw new IllegalStateException("no free port", last);
    }

    private TotalsClient client(final TotalsCopy copy) {
        TotalsClient client = new TotalsClient(aeron, List.of(endpoint), "localhost", GATEWAY, copy,
                System::nanoTime, false);
        open.add(client);
        client.start();
        return client;
    }

    /// A state of one shard at record 10: firm 3 with rows of both producers, a position of each.
    private static OrderRecords state() {
        OrderRecords records = new OrderRecords(1);
        records.totals().open(new Totals.Counted(3, GATEWAY, 1_000L, 1L));
        records.totals().open(new Totals.Counted(3, OTHER, 500L, 2L));
        records.totals().fill(new Totals.Filler(7, 4, OTHER, Side.BUY.wireValue(), NotionalBasis.DEFAULT), 0, 9,
                1_000L);
        records.totals().fill(new Totals.Filler(7, 4, GATEWAY, Side.SELL.wireValue(), NotionalBasis.DEFAULT), 0, 4,
                1_000L);
        records.applied(0, new Place(5, 5, 9, 10, 1, 10, 640));
        return records;
    }

    /// One turn of the applying thread, as the replica's: the changes, and a whole snapshot if a
    /// subscription waits for one.
    private static void turn(final TotalsPublisher publisher, final OrderRecords state) {
        if (!publisher.anySubscriber()) {
            return;
        }
        TotalsProtocol.Snapshot changes = TotalsProtocol.changes(state);
        state.totals().clearChanges();
        publisher.hand(new TotalsPublisher.Turn(changes, publisher.wholeWanted() ? TotalsProtocol.whole(state)
                : null));
    }

    @Test
    @DisplayName("a gateway's copy takes the whole publication, without its own producer's rows, then the changes")
    void wholeThenChanges() {
        TotalsPublisher replica = bound(at -> new TotalsPublisher(aeron, at));
        OrderRecords state = state();
        TotalsCopy copy = new TotalsCopy(List.of(new ShardFreshness()));
        TotalsClient client = client(copy);

        await("the whole publication", copy::held, () -> turn(replica, state));

        assertThat(replica.subscribers()).isEqualTo(1);
        assertThat(copy.firm(3)).as("the other producer's share alone").isEqualTo(new Pair(500L, 2L));
        assertThat(copy.position(7, 4)).isEqualTo(new Pair(9L, 0L));
        assertThat(copy.dailyVolume(7, 4).first()).isEqualTo(9L);
        assertThat(copy.ageNanos(System.nanoTime())).isLessThan(TIMEOUT);

        state.totals().open(new Totals.Counted(3, OTHER, 250L, 1L));
        state.totals().close(new Totals.Counted(3, GATEWAY, 1_000L, 1L)); // its own: not in its copy
        state.totals().open(new Totals.Counted(8, OTHER, 77L, 0L));
        state.applied(0, new Place(5, 5, 9, 11, 1, 11, 704));

        await("the changes", () -> copy.firm(8).first() == 77L, () -> turn(replica, state));

        assertThat(copy.firm(3)).isEqualTo(new Pair(750L, 3L));
        long accepted = client.accepted();
        assertThat(accepted).isGreaterThanOrEqualTo(2L);

        state.totals().close(new Totals.Counted(8, OTHER, 77L, 0L)); // the row leaves: sent at 0
        await("a removed row", () -> copy.firm(8).equals(Pair.ZERO), () -> turn(replica, state));

        // A heading alone each turn when nothing changed: publications go on being accepted.
        await("empty publications", () -> client.accepted() > accepted + 3, () -> turn(replica, state));
        assertThat(client.gaps()).isZero();
        assertThat(copy.held()).isTrue();
    }

    /// A replica that the test writes by hand: it reads the gateway's subscription and sends what the
    /// test says, so that a gap can be made.
    private static final class HandReplica implements AutoCloseable {
        private final Subscription requests;
        private final Aeron aeron;
        private TotalsProtocol.@Nullable Request last;
        private int wholeAsks;
        private @Nullable ExclusivePublication to;

        HandReplica(final Aeron aeronArg, final String endpoint) {
            this.aeron = aeronArg;
            this.requests = aeronArg.addSubscription(CheckpointCopy.channel(endpoint), TotalsProtocol.STREAM_ID);
        }

        /// Reads the requests that have come.
        void poll() {
            requests.poll((buffer, offset, length, header) -> {
                TotalsProtocol.Request request = TotalsProtocol.readRequest(buffer, offset, length);
                if (request != null) {
                    last = request;
                    if (request.wantWhole()) {
                        wholeAsks++;
                    }
                }
            }, 16);
            TotalsProtocol.Request request = last;
            if (to == null && request != null) {
                to = aeron.addExclusivePublication(request.channel(), request.stream());
            }
        }

        boolean connected() {
            ExclusivePublication publication = to;
            return publication != null && publication.isConnected();
        }

        void send(final long startId, final long sequence, final int kind, final TotalsProtocol.Snapshot snapshot) {
            ExclusivePublication publication = Objects.requireNonNull(to, "no subscription yet");
            for (final byte[] message : TotalsProtocol.messages(startId, sequence, kind,
                    snapshot.bodyFor(GATEWAY))) {
                long deadline = System.nanoTime() + TIMEOUT;
                while (publication.offer(new UnsafeBuffer(message)) < 0) {
                    assertThat(System.nanoTime() - deadline).as("offered").isNegative();
                    LockSupport.parkNanos(100_000L);
                }
            }
        }

        @Override
        public void close() {
            CloseHelper.quietClose(to);
            requests.close();
        }
    }

    @Test
    @DisplayName("a gap in the sequence, or changes of another start id, drops the copy and asks at once for a "
            + "whole publication, which restores it")
    void aGapDropsTheCopy() {
        HandReplica hand = bound(at -> new HandReplica(aeron, at));
        OrderRecords state = state();
        TotalsCopy copy = new TotalsCopy(List.of(new ShardFreshness()));
        TotalsClient client = client(copy);
        await("the subscription", hand::connected, hand::poll);

        hand.send(9L, 1L, TotalsProtocol.WHOLE, TotalsProtocol.whole(state));
        await("the whole publication", copy::held, hand::poll);
        state.totals().open(new Totals.Counted(3, OTHER, 100L, 0L));
        hand.send(9L, 2L, TotalsProtocol.CHANGES, TotalsProtocol.changes(state));
        state.totals().clearChanges();
        await("the changes", () -> client.accepted() == 2L, hand::poll);
        assertThat(copy.firm(3)).isEqualTo(new Pair(600L, 2L));
        int asksBefore = hand.wholeAsks;

        state.totals().open(new Totals.Counted(3, OTHER, 1L, 0L));
        hand.send(9L, 4L, TotalsProtocol.CHANGES, TotalsProtocol.changes(state)); // 3 was lost
        state.totals().clearChanges();

        // The count goes up just before the copy is dropped, on the client's thread: wait for both.
        await("the gap", () -> client.gaps() == 1L && !copy.held(), hand::poll);
        assertThat(copy.ageNanos(System.nanoTime())).isEqualTo(Long.MAX_VALUE);
        await("a request for a whole publication", () -> hand.wholeAsks > asksBefore, hand::poll);

        // Changes after the gap are not taken: the copy waits for a whole publication.
        hand.send(9L, 5L, TotalsProtocol.CHANGES, TotalsProtocol.changes(state));
        hand.send(9L, 6L, TotalsProtocol.WHOLE, TotalsProtocol.whole(state));
        await("the whole publication again", copy::held, hand::poll);
        assertThat(copy.firm(3)).isEqualTo(new Pair(601L, 2L));
        assertThat(client.gaps()).isEqualTo(1L);

        // Changes of another start, next in sequence: another replica's, so a gap too.
        hand.send(10L, 7L, TotalsProtocol.CHANGES, TotalsProtocol.changes(state));
        await("the second gap", () -> client.gaps() == 2L && !copy.held(), hand::poll);
    }

    @Test
    @DisplayName("a whole publication far longer than an Aeron frame arrives in fragments and is taken whole")
    void aLargeWholePublication() {
        TotalsPublisher replica = bound(at -> new TotalsPublisher(aeron, at));
        OrderRecords state = state();
        for (int account = 100; account < 5_100; account++) {
            state.totals().fill(new Totals.Filler(account, 4, OTHER, Side.BUY.wireValue(), NotionalBasis.DEFAULT), 0,
                    account, 1_000L);
        }
        TotalsCopy copy = new TotalsCopy(List.of(new ShardFreshness()));
        client(copy);

        await("the whole publication", copy::held, () -> turn(replica, state));

        assertThat(copy.position(5_099, 4)).as("the last of 10,000 rows, about 300 KiB").isEqualTo(new Pair(5_099L,
                0L));
    }

    @Test
    @DisplayName("an incomplete replica's publications are not taken, unless allow-incomplete is set")
    void anIncompleteReplicaIsNotTaken() {
        HandReplica hand = bound(at -> new HandReplica(aeron, at));
        OrderRecords state = state();
        state.incompleteFrom(0, 2L);
        TotalsCopy copy = new TotalsCopy(List.of(new ShardFreshness()));
        TotalsClient client = client(copy);
        await("the subscription", hand::connected, hand::poll);

        hand.send(9L, 1L, TotalsProtocol.WHOLE, TotalsProtocol.whole(state));
        long deadline = System.nanoTime() + 300_000_000L;
        while (System.nanoTime() < deadline) {
            hand.poll();
        }
        assertThat(copy.held()).as("an incomplete whole publication is not taken").isFalse();
        assertThat(client.accepted()).isZero();

        HandReplica second = bound(at -> new HandReplica(aeron, at)); // a replica of its own, for its client
        TotalsCopy allowing = new TotalsCopy(List.of(new ShardFreshness()));
        TotalsClient taking = new TotalsClient(aeron, List.of(endpoint), "localhost", GATEWAY, allowing,
                System::nanoTime, true);
        open.add(taking);
        taking.start();
        await("the second subscription", second::connected, second::poll);
        second.send(9L, 1L, TotalsProtocol.WHOLE, TotalsProtocol.whole(state));
        await("taken with allow-incomplete", allowing::held, second::poll);
    }

    @Test
    @DisplayName("a client needs at least one replica")
    void aClientNeedsAReplica() {
        assertThatThrownBy(() -> new TotalsClient(aeron, List.of(), "127.0.0.1", GATEWAY,
                new TotalsCopy(List.of(new ShardFreshness())), System::nanoTime, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

}
