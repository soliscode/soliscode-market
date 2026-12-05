/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.security.SecureRandom;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;

/// T-0584 (ADR 058, section 3) — a replica's publications of its totals to the gateways that
/// subscribe.
///
/// The applying thread hands over a [Turn] each interval: the changes since the last turn, and a
/// whole snapshot when a subscription waits for one ([#wholeWanted]). This thread writes each
/// subscriber's messages (without its own producer's rows) and offers them, **each subscription on
/// its own**: a refused offer leaves that subscription's next message pending and the thread goes on
/// to the others.
///
/// - A refused publication of changes is dropped, with whatever changes wait behind it, and the
///   subscription waits for a whole one.
/// - A whole publication's messages are offered until taken, for at most [#WHOLE_NANOS]; given up,
///   the subscription ends, and the gateway subscribes again.
/// - A subscription not renewed for [#EXPIRY_NANOS] ends.
///
/// Thread safety: [#hand] and [#wholeWanted] from the applying thread; the rest is this thread's.
final class TotalsPublisher implements AutoCloseable {

    /// What the applying thread hands over at one turn.
    ///
    /// @param changes the changes since the last turn, with the places
    /// @param whole every row at the same point, if a subscription waits for one
    record Turn(TotalsProtocol.Snapshot changes, TotalsProtocol.@Nullable Snapshot whole) {
    }

    /// How long a subscription lasts without a renewal.
    static final long EXPIRY_NANOS = TimeUnit.SECONDS.toNanos(5);
    /// How long a whole publication is offered before it is given up.
    static final long WHOLE_NANOS = TimeUnit.SECONDS.toNanos(5);

    private static final Logger LOG = LoggerFactory.getLogger(TotalsPublisher.class);
    private static final int TURNS_HELD = 1024;

    private final Subscription requests;
    private final long startId = new SecureRandom().nextLong();
    private final Queue<Turn> turns = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean wholeWanted = new AtomicBoolean();
    /// Turns were dropped: every subscription must wait for a whole publication.
    private final AtomicBoolean dropped = new AtomicBoolean();
    private final TotalsSubscriptions subscriptions;
    private final Thread thread;
    private volatile boolean stopped;
    private volatile int subscriberCount;
    private volatile long publications;

    /// Creates the publisher and starts its thread.
    ///
    /// @param aeronArg the replica's Aeron client
    /// @param endpoint the replica's gateway endpoint: this host and a port
    TotalsPublisher(final Aeron aeronArg, final String endpoint) {
        this.requests = aeronArg.addSubscription(CheckpointCopy.channel(endpoint), TotalsProtocol.STREAM_ID);
        this.subscriptions = new TotalsSubscriptions(startId,
                request -> sink(aeronArg.addExclusivePublication(request.channel(), request.stream())));
        this.thread = new Thread(this::run, "aggregation-totals");
        thread.setDaemon(true);
        thread.start();
    }

    /// Whether a subscription waits for a whole publication; asking clears it.
    ///
    /// @return `true` if the next turn should carry one
    boolean wholeWanted() {
        return wholeWanted.getAndSet(false);
    }

    /// Whether any gateway subscribes: with none, the applying thread need hand nothing over.
    ///
    /// @return `true` if one does
    boolean anySubscriber() {
        return subscriberCount > 0;
    }

    /// Hands a turn over. If this thread has fallen far behind, the oldest turns are dropped and
    /// every subscription waits for a whole publication.
    ///
    /// @param turn the turn
    void hand(final Turn turn) {
        turns.add(turn);
        if (turns.size() > TURNS_HELD) {
            turns.clear();
            dropped.set(true); // this thread makes every subscription wait for a whole publication
            LOG.warn("The totals' publisher fell behind the applying thread: every gateway gets a whole publication");
        }
    }

    /// The publications offered since the start.
    ///
    /// @return the count
    long publications() {
        return publications;
    }

    /// How many gateways subscribe.
    ///
    /// @return the count
    int subscribers() {
        return subscriberCount;
    }

    private void run() {
        FragmentAssembler assembler = new FragmentAssembler((buffer, offset, length, header) -> {
            TotalsProtocol.Request request = TotalsProtocol.readRequest(buffer, offset, length);
            if (request != null) {
                subscriptions.subscribe(request, System.nanoTime());
            }
        });
        while (!stopped) {
            int work = requests.poll(assembler, 16);
            if (dropped.getAndSet(false)) {
                subscriptions.allWaitForWhole();
            }
            for (Turn turn = turns.poll(); turn != null; turn = turns.poll()) {
                subscriptions.take(turn);
                work++;
            }
            work += subscriptions.offerAll(System.nanoTime());
            if (subscriptions.takeWholeWanted()) {
                wholeWanted.set(true);
            }
            subscriberCount = subscriptions.size();
            publications = subscriptions.publications();
            if (work == 0) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
        }
        subscriptions.closeAll();
    }

    /// A subscription's sink: an exclusive Aeron publication to the gateway.
    private static TotalsSubscriptions.Sink sink(final ExclusivePublication publication) {
        return new TotalsSubscriptions.Sink() {
            @Override
            public long offer(final DirectBuffer buffer, final int offset, final int length) {
                return publication.offer(buffer, offset, length);
            }

            @Override
            public void close() {
                CloseHelper.quietClose(publication);
            }
        };
    }

    @Override
    public void close() {
        stopped = true;
        try {
            thread.join(TimeUnit.SECONDS.toMillis(5));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        requests.close();
    }
}
