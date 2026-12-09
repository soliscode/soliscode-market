/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

/// T-0617 (ADR 067, section 1): a reader of RFQ's recorded output, the one source of every RFQ consumer. It
/// follows RFQ's cluster as one source (a follower member when there is one: the reader rule of ADR 063) and
/// hands each `OUT_EVENT` record on as an [RfqEvent], stamped with its record's number and log incarnation; other
/// kinds of record are passed over. Its one source is index 0 of its [OutputFollower]; it gives its owner places,
/// start places and forks under RFQ's shard number ([RfqProtocol#SHARD]), the number in the records.
///
/// Thread safety: as [OutputFollower]: the handler is called on the follower's own thread, or on the thread that
/// calls [#poll] when polled.
public final class RfqOutput implements AutoCloseable {

    /// Receives RFQ's events.
    public interface Handler {

        /// One RFQ event.
        ///
        /// @param place the record's identity (its shard is RFQ's)
        /// @param event the event, stamped with the record's number and log incarnation; the handler may keep it
        void onEvent(Place place, RfqEvent event);

        /// The reader opened its first recording. Nothing by default.
        ///
        /// @param firstRecordNumber the number of the recording's first record, 0 if it holds none
        default void startedAt(final long firstRecordNumber) {
        }

        /// The reader took up at a fork its place was past, the fork being listed (ADR 063, rule 4). Nothing by
        /// default.
        ///
        /// @param reached the reader's place
        /// @param fork the fork's record, given next
        /// @param boundary the fork's restore boundary
        default void tookUpAtFork(final Place reached, final Place fork, final long boundary) {
        }
    }

    private static final long IDLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final OutputFollower follower;
    private final Handler handler;
    private final RfqEventCodec codec = new RfqEventCodec();
    private final UnsafeBuffer scratch = new UnsafeBuffer(new byte[RfqProtocol.MAX_RECORD_LENGTH]);

    /// Creates the reader; it reads nothing until [#start] or [#startPolled].
    ///
    /// @param settings RFQ's cluster, its one source, and the reader's endpoints
    /// @param rules the consumer's rules, keyed by RFQ's shard number
    /// @param handlerArg receives the events
    /// @param threadName the follower's thread's name
    public RfqOutput(final OutputFollower.Settings settings, final OutputFollower.Rules rules,
            final Handler handlerArg, final String threadName) {
        if (settings.shards().size() != 1) {
            throw new IllegalArgumentException("RFQ's output is one source; " + settings.shards().size() + " given");
        }
        this.handler = handlerArg;
        this.follower = new OutputFollower(settings, underShard(rules), new OutputFollower.Handler() {
            @Override
            public void onRecord(final int shard, final Place place, final DirectBuffer buffer, final int offset,
                    final int length) {
                record(place, buffer, offset, length);
            }

            @Override
            public void startedAt(final int shard, final long firstRecordNumber) {
                handler.startedAt(firstRecordNumber);
            }

            @Override
            public void tookUpAtFork(final int shard, final Place reached, final Place fork, final long boundary) {
                handler.tookUpAtFork(reached, fork, boundary);
            }
        }, threadName);
    }

    /// The consumer's rules as the follower asks them, by its source's index: asked of the consumer under RFQ's
    /// shard number.
    ///
    /// @param rules the consumer's rules, keyed by RFQ's shard number
    /// @return the follower's rules
    static OutputFollower.Rules underShard(final OutputFollower.Rules rules) {
        return new OutputFollower.Rules(
                (shard, firstIncarnation) -> rules.startPlaces().place(RfqProtocol.SHARD, firstIncarnation),
                rules.stopWhenBehind(),
                (shard, incarnation) -> rules.takeUpAt().listed(RfqProtocol.SHARD, incarnation));
    }

    /// The settings of a reader of RFQ's cluster.
    ///
    /// @param hosts the members' hosts, by member id
    /// @param basePort the cluster's first port
    /// @param aeronDirectory the reader's media driver
    /// @param replayEndpoint where the archives send replays (`host:port`)
    /// @param archiveResponseEndpoint where the archives answer
    /// @param egressEndpoint where the cluster answers the leader watch
    /// @return the settings
    public static OutputFollower.Settings settings(final List<String> hosts, final int basePort,
            final String aeronDirectory, final String replayEndpoint, final String archiveResponseEndpoint,
            final String egressEndpoint) {
        return new OutputFollower.Settings(List.of(new ShardSource(hosts, basePort, RfqProtocol.SHAPE)),
                aeronDirectory, replayEndpoint, archiveResponseEndpoint, egressEndpoint);
    }

    /// T-0617 (ADR 067, section 1): the context pass of a consumer with a saved place: a reader of RFQ's output from
    /// its first record, polled on the calling thread until its place reaches `recordNumber` or it has caught up
    /// with the recording, then closed. It hands on the context records ([#isContext]) at or before
    /// `recordNumber` only; the consumer then reads from its place by its own rules, so that its place keeps ADR
    /// 063's fork and behind checks.
    ///
    /// @param settings RFQ's cluster, its one source, and the reader's endpoints
    /// @param recordNumber the saved place's record number
    /// @param handler receives the context records, on the calling thread
    /// @param threadName the reader's name
    /// @throws IllegalStateException if the reader stops before it is done, or the calling thread is interrupted
    public static void contextUpTo(final OutputFollower.Settings settings, final long recordNumber,
            final Handler handler, final String threadName) {
        try (RfqOutput reader = new RfqOutput(settings, OutputFollower.Rules.FROM_THE_FIRST,
                contextOnly(recordNumber, handler), threadName)) {
            reader.startPolled();
            pollUntil(reader::poll, () -> reader.caughtUp() || reachedOrPast(reader.place(), recordNumber),
                    reader::failure);
        }
    }

    /// Whether an event is a context record: one that later records are read with (ADR 065, section 4), the
    /// participants' CompIDs and the RFQs' clients' ids.
    ///
    /// @param eventType the event's type
    /// @return whether it is
    public static boolean isContext(final int eventType) {
        return eventType == RfqEvent.PARTICIPANT || eventType == RfqEvent.RFQ_CONTEXT;
    }

    /// A handler that hands on the context records at or before a record number, and nothing else.
    ///
    /// @param recordNumber the last record number handed on
    /// @param handler the consumer's handler
    /// @return the handler of the context pass
    static Handler contextOnly(final long recordNumber, final Handler handler) {
        return (place, event) -> {
            if (place.recordNumber() <= recordNumber && isContext(event.eventType())) {
                handler.onEvent(place, event);
            }
        };
    }

    /// Polls until done, idling briefly when a poll did nothing.
    ///
    /// @param poll one poll; its work
    /// @param done whether the pass is done
    /// @param failure why the reader stopped, or `null`
    /// @throws IllegalStateException if the reader stops before it is done, or the thread is interrupted
    static void pollUntil(final IntSupplier poll, final BooleanSupplier done,
            final Supplier<@Nullable String> failure) {
        while (!done.getAsBoolean()) {
            String failed = failure.get();
            if (failed != null) {
                throw new IllegalStateException("RFQ's output could not be read up to the saved place: " + failed);
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("interrupted while reading RFQ's output up to the saved place");
            }
            if (poll.getAsInt() == 0) {
                LockSupport.parkNanos(IDLE_NANOS);
            }
        }
    }

    private static boolean reachedOrPast(final @Nullable Place place, final long recordNumber) {
        return place != null && place.recordNumber() >= recordNumber;
    }

    /// Starts reading on the follower's own thread.
    public void start() {
        follower.start();
    }

    /// Starts reading driven by the owner's thread, through [#poll].
    public void startPolled() {
        follower.startPolled();
    }

    /// Reads what is there, on the calling thread.
    ///
    /// @return the work done
    public int poll() {
        return follower.poll();
    }

    /// Whether the reader has reached the recording's end since its start.
    ///
    /// @return whether it has
    public boolean caughtUp() {
        return follower.caughtUp();
    }

    /// Why the reader stopped, if it has.
    ///
    /// @return the reason, or `null`
    public @Nullable String failure() {
        return follower.failure(0);
    }

    /// The place of the last record given.
    ///
    /// @return the place, or `null` before any
    public @Nullable Place place() {
        return follower.place(0);
    }

    void record(final Place place, final DirectBuffer buffer, final int offset, final int length) {
        int kind = ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET));
        if (kind != ClusterProtocol.OUT_EVENT) {
            return;
        }
        int bodyLength = length - ClusterProtocol.OUT_BODY_OFFSET;
        scratch.putBytes(0, buffer, offset + ClusterProtocol.OUT_BODY_OFFSET, bodyLength);
        RfqEventCodec.stampRecord(scratch, 0, place.recordNumber(), place.incarnation());
        handler.onEvent(place, codec.decode(scratch, 0));
    }

    @Override
    public void close() {
        follower.close();
    }
}
