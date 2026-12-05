/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;

/// T-0584 (ADR 058, sections 3 to 5) — a gateway's subscription to a replica's totals, kept on a
/// thread of its own (the totals thread).
///
/// - **It subscribes** every second, to the replica that it was given first; a replica that has
///   published nothing accepted for [#SWITCH_NANOS] is left for the next one in the list.
/// - **It applies** a whole publication, then the changes in sequence, to the [TotalsCopy]. A gap in
///   the sequence, or another start id, drops the copy and asks at once for a whole publication.
/// - **It refreshes** each shard's evidence against the copy's places every millisecond, so that the
///   order-entry threads read an age that is late by at most that.
///
/// Thread safety: [#start] and [#close] from one thread; the rest runs on the totals thread.
public final class TotalsClient implements AutoCloseable {

    /// How long without an accepted publication before the gateway subscribes to the next replica.
    static final long SWITCH_NANOS = TimeUnit.SECONDS.toNanos(5);

    private static final Logger LOG = LoggerFactory.getLogger(TotalsClient.class);
    private static final long RENEW_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long TICK_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final Aeron aeron;
    private final List<String> replicas;
    private final int producerId;
    private final TotalsCopy copy;
    private final LongSupplier clock;
    private final Subscription publications;
    private final String channel;
    private final UnsafeBuffer request = new UnsafeBuffer(new byte[512]);
    private final Thread thread;
    private @Nullable ExclusivePublication to;
    private int replica;
    private volatile boolean stopped;
    private long nextRenew;
    private boolean wantWhole = true;
    private long lastAccepted;
    private final PublicationAssembler assembler = new PublicationAssembler();
    private volatile long accepted;
    private volatile long gaps;
    private volatile Runnable onTick = () -> { };
    private final boolean allowIncomplete;
    private boolean incompleteSeen;

    /// Creates the client; [#start] starts its thread.
    ///
    /// @param aeronArg the gateway's Aeron client
    /// @param replicasArg the replicas' gateway endpoints (`host:port`), the read-back's choice first
    /// @param answerHost this host, as the replicas reach it
    /// @param producerIdArg the gateway's producer id
    /// @param copyArg the copy that the publications are applied to
    /// @param clockArg the gateway's monotonic clock
    /// @param allowIncompleteArg whether an incomplete replica's totals are taken
    ///        (`market.session.read-back.allow-incomplete`)
    public TotalsClient(final Aeron aeronArg, final List<String> replicasArg, final String answerHost,
            final int producerIdArg, final TotalsCopy copyArg, final LongSupplier clockArg,
            final boolean allowIncompleteArg) {
        if (replicasArg.isEmpty()) {
            throw new IllegalArgumentException("a gateway subscribes to the totals of at least one replica");
        }
        this.aeron = aeronArg;
        this.replicas = List.copyOf(replicasArg);
        this.producerId = producerIdArg;
        this.copy = copyArg;
        this.clock = clockArg;
        this.allowIncomplete = allowIncompleteArg;
        this.publications = aeronArg.addSubscription(CheckpointCopy.channel(answerHost + ":0"),
                TotalsProtocol.PUBLICATION_STREAM_ID);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        String resolved = publications.tryResolveChannelEndpointPort();
        while (resolved == null && System.nanoTime() - deadline < 0) {
            LockSupport.parkNanos(TICK_NANOS);
            resolved = publications.tryResolveChannelEndpointPort();
        }
        if (resolved == null) {
            publications.close();
            throw new IllegalStateException("the media driver did not bind the totals' endpoint on " + answerHost);
        }
        this.channel = resolved;
        this.thread = new Thread(this::run, "gateway-totals");
        thread.setDaemon(true);
    }

    /// T-0584: what the totals thread runs at each of its ticks (about every millisecond), after it
    /// refreshes the evidence: the age rule's state and its log line, which follow the age so even with
    /// no order. Set before [#start].
    ///
    /// @param tick the work; it must not block
    public void onTick(final Runnable tick) {
        this.onTick = tick;
    }

    /// Starts the totals thread.
    public void start() {
        lastAccepted = clock.getAsLong();
        thread.start();
    }

    /// The publications accepted since the start.
    ///
    /// @return the count
    public long accepted() {
        return accepted;
    }

    /// The gaps met since the start: each dropped the copy.
    ///
    /// @return the count
    public long gaps() {
        return gaps;
    }

    /// The replica that the gateway subscribes to now.
    ///
    /// @return its gateway endpoint
    public String replica() {
        return replicas.get(replica);
    }

    private void run() {
        // A part of a publication (up to 32 KiB) is longer than one Aeron frame: its fragments are put back
        // together before it is read.
        FragmentHandler handler = new FragmentAssembler((buffer, offset, length, header) -> {
            try {
                onMessage(buffer, offset, length);
            } catch (final RuntimeException e) {
                LOG.warn("A publication of the totals was not applied; the copy is dropped", e);
                dropAndAsk();
            }
        });
        while (!stopped) {
            long now = clock.getAsLong();
            if (now - lastAccepted > SWITCH_NANOS && replicas.size() > 1) {
                switchReplica(now);
            }
            if (now - nextRenew >= 0) {
                subscribe(now);
            }
            int work = publications.poll(handler, 64);
            copy.refreshEvidence(clock.getAsLong());
            onTick.run();
            if (work == 0) {
                LockSupport.parkNanos(TICK_NANOS);
            }
        }
        CloseHelper.quietClose(to);
    }

    private void switchReplica(final long now) {
        replica = (replica + 1) % replicas.size();
        LOG.warn("No publication of the totals accepted for {} s: the gateway subscribes to replica {}",
                TimeUnit.NANOSECONDS.toSeconds(SWITCH_NANOS), replicas.get(replica));
        CloseHelper.quietClose(to);
        to = null;
        copy.drop();
        wantWhole = true;
        incompleteSeen = false;
        lastAccepted = now;
        nextRenew = now;
    }

    private void subscribe(final long now) {
        nextRenew = now + RENEW_NANOS;
        ExclusivePublication out = to;
        if (out == null) {
            try {
                out = aeron.addExclusivePublication(CheckpointCopy.channel(replicas.get(replica)),
                        TotalsProtocol.STREAM_ID);
            } catch (final RuntimeException e) {
                // An endpoint the driver refuses (a host that does not resolve): the next replica is tried
                // after the switch's wait, as for one that does not publish; the thread goes on.
                LOG.warn("The totals' subscription to replica {} could not be sent", replicas.get(replica), e);
                return;
            }
            to = out;
        }
        int length = TotalsProtocol.subscribe(request, producerId, wantWhole, TotalsProtocol.PUBLICATION_STREAM_ID,
                channel);
        out.offer(request, 0, length); // a refused one is sent again at the next renewal
    }

    private void dropAndAsk() {
        copy.drop();
        assembler.reset();
        wantWhole = true;
        nextRenew = clock.getAsLong(); // at once
    }

    private void onMessage(final DirectBuffer buffer, final int offset, final int length) {
        PublicationAssembler.Result result = assembler.take(buffer, offset, length, copy.held());
        switch (result.kind()) {
            case WHOLE, CHANGES -> apply(result);
            case GAP -> {
                LOG.warn("A gap in the totals' publications (expected {}, got {}): the copy is dropped",
                        result.expected(), result.sequence());
                dropAndAsk();
                long count = gaps + 1; // one writer, this thread; after the drop, so a reader sees it dropped
                gaps = count;
            }
            case LOST -> dropAndAsk();
            case NOTHING -> {
                // a part, or nothing of this venue
            }
        }
    }

    private void apply(final PublicationAssembler.Result result) {
        byte[] whole = Objects.requireNonNull(result.body(), "a complete publication's body");
        long now = clock.getAsLong();
        TotalsProtocol.Body read = TotalsProtocol.readBody(whole);
        if (read.incomplete() && !allowIncomplete) {
            // Its totals leave out older orders and fills: not taken, as the read-back would not take its
            // state; with nothing accepted, the gateway moves to the next replica after the switch's wait.
            if (!incompleteSeen) {
                incompleteSeen = true;
                LOG.warn("Replica {} is incomplete: its totals are not taken ({} is off)", replicas.get(replica),
                        "market.session.read-back.allow-incomplete");
            }
            copy.drop();
            return;
        }
        if (result.kind() == PublicationAssembler.Kind.WHOLE) {
            copy.applyWhole(read, now);
            wantWhole = false;
        } else {
            copy.applyChanges(read, now);
        }
        lastAccepted = now;
        long count = accepted + 1; // one writer, this thread
        accepted = count;
    }

    @Override
    public void close() {
        stopped = true;
        try {
            thread.join(TimeUnit.SECONDS.toMillis(5));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        publications.close();
    }
}
