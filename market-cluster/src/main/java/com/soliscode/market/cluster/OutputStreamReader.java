/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import io.aeron.Aeron;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;

/// ADR 041 item 3 — a consumer of a shard's output stream (session, market data, audit, the event
/// feed): delivers each event once and in order, by its event number.
///
/// An event at or below the last one delivered is a duplicate (a replay, or two leaders' copies)
/// and is dropped. One beyond the next is held, in a reorder buffer of [#HOLD] events, and the
/// reader asks the leader for the missing range only; the held events are delivered once it
/// arrives. An event too far ahead to hold is dropped and the reader asks for everything from the
/// first one missing. After a leader change the consumer calls [#onNewLeader], since the old
/// leader's last events may never have arrived.
///
/// Thread safety: one thread.
///
/// @param <E> the service's event (T-0616)
public final class OutputStreamReader<E> implements AutoCloseable {

    /// Asks the leader for part of the stream again.
    @FunctionalInterface
    public interface ReplayRequester {

        /// Asks for events `from` to `to`.
        ///
        /// @param from the first event wanted
        /// @param to the last event wanted, or [Long#MAX_VALUE] for all after `from`
        /// @return whether the request was sent
        boolean request(long from, long to);
    }

    /// Events held out of order, at most.
    public static final int HOLD = 8192;

    /// Receives each event, once, in order.
    ///
    /// @param <E> the service's event
    @FunctionalInterface
    public interface EventHandler<E> {

        /// One event of the stream.
        ///
        /// @param eventNumber its number
        /// @param commandNumber the command it came from
        /// @param event the event; valid only during the call
        void onEvent(long eventNumber, long commandNumber, E event);
    }

    /// Receives the stream's migration records ([ClusterProtocol#OUT_MIGRATION]), once each, in
    /// order with the events.
    @FunctionalInterface
    public interface MigrationHandler {

        /// One migration record.
        ///
        /// @param recordNumber its number in the stream
        /// @param subtype its subtype ([ClusterProtocol#MIG_COPY], ...)
        /// @param instrumentId the instrument moving
        /// @param buffer the record
        /// @param offset where the subtype's fields start
        /// @param length their length
        void onMigration(long recordNumber, int subtype, int instrumentId, DirectBuffer buffer, int offset,
                int length);
    }

    /// Receives the stream's market-data records ([ClusterProtocol#OUT_MD]) and the ends of book
    /// refreshes ([ClusterProtocol#OUT_REFRESHED]), once each, in order with the other records
    /// (T-0266).
    public interface MarketDataHandler {

        /// One market-data record.
        ///
        /// @param recordNumber its number in the stream
        /// @param marketDataNumber its number in the shard's market-data sequence
        /// @param buffer the record
        /// @param offset where the encoded event starts
        /// @param length its length
        void onMarketData(long recordNumber, long marketDataNumber, DirectBuffer buffer, int offset, int length);

        /// The end of a book refresh.
        ///
        /// @param recordNumber its number in the stream
        /// @param token the token of the consumer that asked for it
        default void onRefreshed(final long recordNumber, final long token) {
            // Most consumers did not ask.
        }
    }

    /// T-0543: receives the stream's fence records.
    @FunctionalInterface
    public interface FenceHandler {
        /// A producer was given an epoch.
        ///
        /// @param recordNumber the fence record's number
        /// @param producerId the producer
        /// @param epoch the epoch that it was given
        void onFence(long recordNumber, int producerId, int epoch);
    }

    private static final Logger LOG = LoggerFactory.getLogger(OutputStreamReader.class);
    private static final long REPLAY_INTERVAL_NANOS = 5_000_000L;
    private static final VarHandle ANNOUNCED;

    static {
        try {
            ANNOUNCED = MethodHandles.lookup().findVarHandle(OutputStreamReader.class, "announced", long.class);
        } catch (final ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
    private static final long NO_START = -1L;
    private static final long START_AT_NEXT = -2L;

    private final Subscription subscription;
    private final EventHandler<E> handler;
    /// T-0616: the service's events.
    private final EventReader<E> events;
    private final ReplayRequester replayRequester;
    /// T-0614 (ADR 066, section 3): the service's largest record, the size of a held slot.
    private final int slotLength;
    /// T-0614: how many records the reorder buffer holds: `HOLD` for matching's records, fewer for a
    /// service with larger ones, so that the buffer stays near matching's size.
    private final int hold;
    private final UnsafeBuffer held;
    private final long[] heldNumbers;
    private final int[] heldLengths;
    /// T-0614 (ADR 066, section 3): a record longer than the stream's MTU comes in fragments; the assembler
    /// hands on whole records only (a record in one frame passes through without a copy).
    private final FragmentHandler fragmentHandler;
    private volatile boolean newImage;
    private MigrationHandler migrationHandler = (number, subtype, instrumentId, buffer, offset, length) -> { };
    private MarketDataHandler marketDataHandler = (number, marketDataNumber, buffer, offset, length) -> { };
    private FenceHandler fenceHandler = (number, producerId, epoch) -> { };
    /// T-0543: the incarnation that the consumer knows the shard's log by, and what is told of a
    /// fork from it.
    private LongSupplier knownIncarnation = () -> 0L;
    private LongConsumer restoreListener = incarnation -> { };
    /// T-0543: the first record of a replay request that the leader refused, or 0.
    private volatile long refusedFrom;
    private volatile long replayRefusals;
    /// T-0266: a consumer that starts from the stream's current record, not its first.
    private boolean startAtFirstRecord;
    /// T-0513: a consumer that reads nothing until it is told where to start ([#waitForStart]).
    private volatile boolean waiting;
    /// T-0513: where the consumer asked to start, set by any thread and taken by [#poll]:
    /// [#NO_START], a record number to start after, or [#START_AT_NEXT].
    private volatile long startRequest = NO_START;
    /// T-0513: the record after which this reader delivers everything, once it has started as it
    /// was asked to; [#NO_START] until then.
    private volatile long startedAfter = NO_START;

    private long lastEventNumber;
    /// The highest record number the leader has announced (in an acknowledgement); written by
    /// whichever thread reads the acknowledgements.
    private volatile long announced;
    private long lastProgressNanos = System.nanoTime();
    private long replayRequestedAt = Long.MIN_VALUE;
    private long replayRequestedFrom;
    private long highestSeen;
    private long duplicates;
    private long gaps;
    private long otherVersions;
    /// T-0511: the log incarnation of the event being delivered.
    private long recordIncarnation;

    /// Subscribes to a shard's output stream.
    ///
    /// @param aeron the consumer's Aeron client
    /// @param channel the stream's channel at this consumer
    /// @param streamId its stream id
    /// @param eventsArg T-0616: reads the service's events from their records
    /// @param handlerArg receives the events
    /// @param replayRequesterArg asks the leader for the stream from an event number (through the
    ///        cluster log); returns whether the request was sent
    public OutputStreamReader(final Aeron aeron, final String channel, final int streamId,
            final EventReader<E> eventsArg, final EventHandler<E> handlerArg,
            final ReplayRequester replayRequesterArg) {
        // A publication's records offered before this consumer's image connected never reach it:
        // when an image connects, ask for everything after the last record delivered.
        this.subscription = aeron.addSubscription(channel, streamId, image -> newImage = true, image -> { });
        this.handler = handlerArg;
        this.events = eventsArg;
        this.replayRequester = replayRequesterArg;
        this.slotLength = eventsArg.maxRecordLength();
        this.hold = holdFor(slotLength);
        this.held = new UnsafeBuffer(BufferUtil.allocateDirectAligned(hold * slotLength, 64));
        this.heldNumbers = new long[hold];
        this.heldLengths = new int[hold];
        this.fragmentHandler = new FragmentAssembler(this::onFragment, slotLength, true);
    }

    /// T-0614: the reorder buffer's records for a largest record: a power of two, at most `HOLD`, whose
    /// bytes are at most matching's (`HOLD` records of `ClusterProtocol.MAX_RECORD_LENGTH`), and at least 64.
    ///
    /// @param slotLength the largest record
    /// @return the count
    static int holdFor(final int slotLength) {
        long fits = (long) HOLD * ClusterProtocol.MAX_RECORD_LENGTH / slotLength;
        return Integer.highestOneBit((int) Math.min(HOLD, Math.max(64L, fits)));
    }

    /// Sets what receives the stream's migration records; they are dropped until then.
    ///
    /// @param migrationHandlerArg the handler
    public void onMigration(final MigrationHandler migrationHandlerArg) {
        this.migrationHandler = migrationHandlerArg;
    }

    /// Sets what receives the stream's market-data records; they are dropped until then (T-0266).
    ///
    /// @param marketDataHandlerArg the handler
    public void onMarketData(final MarketDataHandler marketDataHandlerArg) {
        this.marketDataHandler = marketDataHandlerArg;
    }

    /// T-0543: sets what receives the stream's fence records ([ClusterProtocol#OUT_FENCE]); they are
    /// passed by until then.
    ///
    /// @param fenceHandlerArg the handler
    public void onFence(final FenceHandler fenceHandlerArg) {
        this.fenceHandler = fenceHandlerArg;
    }

    /// T-0543 (ADR 056, section 1): watches for a log that was restored under the consumer. A
    /// restored log is forked before it is used, and its fork's record names the incarnation that
    /// it forks from: a fork from the incarnation that the consumer knows is a restore under it. A
    /// restored log numbers its output again from the restore's boundary, which can be below the
    /// consumer's place, so every record that arrives is looked at before its number is.
    ///
    /// Only a fork's record tells: a record of another incarnation may be one of the log's earlier
    /// ones, published again for another consumer.
    ///
    /// @param knownIncarnationArg the incarnation that the consumer knows the log by; 0 while it
    ///        knows none
    /// @param restoreListenerArg is told the fork's new incarnation, each time such a record arrives
    public void watchIncarnation(final LongSupplier knownIncarnationArg, final LongConsumer restoreListenerArg) {
        this.knownIncarnation = knownIncarnationArg;
        this.restoreListener = restoreListenerArg;
    }

    /// T-0543: the leader refused a replay request, because its ring no longer holds the request's
    /// first record. If that record is still the next one that this reader needs, it is not asked
    /// for again: the hole cannot be filled from the leader. What the consumer does then is its own
    /// matter ([#refusedFrom]). May be called from the thread that polls the cluster client.
    ///
    /// @param from the first record that was asked for
    /// @param oldest the oldest record that the leader's ring holds
    public void replayRefused(final long from, final long oldest) {
        if (refusedFrom != from) {
            LOG.error("The leader no longer holds output record {} (its ring starts at {}): this reader has a "
                    + "hole that the leader cannot fill, and reads no further", from, oldest);
        }
        refusedFrom = from;
        long refusals = replayRefusals + 1; // one writer
        replayRefusals = refusals;
    }

    /// T-0543: the first record of the hole that the leader refused to fill, if the reader still
    /// waits for it. The thread that polls the reader.
    ///
    /// @return the record number, or 0 if no refused hole is open
    public long refusedFrom() {
        long from = refusedFrom;
        return from == lastEventNumber + 1 ? from : 0L;
    }

    /// T-0543: replay requests of this reader that the leader refused.
    ///
    /// @return the count
    public long replayRefusals() {
        return replayRefusals;
    }

    /// T-0266: the consumer starts from the first record it receives, not the stream's first: what
    /// came before is not asked for. A market-data process does this, and asks for a book refresh
    /// instead. Call before the first [#poll].
    public void startAtFirstRecordReceived() {
        this.startAtFirstRecord = true;
    }

    /// T-0513 (ADR 056, section 4): the consumer reads nothing until it says where to start
    /// ([#startAfter], [#startAtNextRecord]). A gateway does this: it starts after its fence
    /// record, which it knows only once the shard has given its epoch. Until then every record is
    /// passed by, but a fork's record and a fence record are still looked at. Call before the first
    /// [#poll].
    public void waitForStart() {
        this.waiting = true;
    }

    /// T-0513: starts, or starts again, after a record: every record up to it counts as delivered,
    /// what is held out of order is dropped, and the leader is asked for what follows. May be called
    /// from any thread; the thread that polls makes the change at its next [#poll].
    ///
    /// @param recordNumber the record to start after
    public void startAfter(final long recordNumber) {
        if (recordNumber < 0) {
            throw new IllegalArgumentException("record number " + recordNumber);
        }
        startRequest = recordNumber;
    }

    /// T-0513: starts, or starts again, at the next record that arrives, whatever its number: what
    /// came before is not asked for. May be called from any thread; the thread that polls makes the
    /// change at its next [#poll].
    public void startAtNextRecord() {
        startRequest = START_AT_NEXT;
    }

    /// T-0513: whether the consumer still waits to be told where to start. The thread that polls.
    ///
    /// @return whether waiting
    public boolean waitingForStart() {
        return waiting || startRequest != NO_START;
    }

    /// Makes the start that was asked for, on the thread that polls.
    private void startIfAsked() {
        long request = startRequest;
        if (request == NO_START) {
            return;
        }
        // The start's own value before the request is taken away: a reader of startedAfter() sees
        // "not started" until the new start is made, never the one before it.
        startedAfter = NO_START;
        startRequest = NO_START;
        waiting = false;
        Arrays.fill(heldNumbers, 0L);
        highestSeen = 0L;
        refusedFrom = 0L;
        replayRequestedFrom = 0L;
        if (request == START_AT_NEXT) {
            // Nothing that the leader has announced so far is asked for: the next record is a new one.
            lastEventNumber = Math.max(lastEventNumber, announced);
            startAtFirstRecord = true;
            return;
        }
        startAtFirstRecord = false;
        lastEventNumber = request;
        startedAfter = request;
        requestReplay(Long.MAX_VALUE, true);
    }

    /// T-0513: the record after which this reader delivers every record, since its last
    /// [#startAfter] or [#startAtNextRecord]. May be called from any thread.
    ///
    /// @return the record number, or -1 while the start that was asked for has not been made (no
    ///         record has arrived yet, for a start at the next record)
    public long startedAfter() {
        return startRequest != NO_START ? NO_START : startedAfter;
    }

    /// Polls the stream.
    ///
    /// @param limit the most fragments to read
    /// @return the fragments read
    public int poll(final int limit) {
        startIfAsked();
        if (newImage) {
            newImage = false;
            if (!startAtFirstRecord && !waiting) {
                requestReplay(Long.MAX_VALUE, true);
            }
        }
        int fragments = subscription.poll(fragmentHandler, limit);
        if (fragments > 0) {
            lastProgressNanos = System.nanoTime();
        } else if (!waiting && announced > lastEventNumber
                && System.nanoTime() - lastProgressNanos > REPLAY_INTERVAL_NANOS) {
            // The leader has written records this consumer has not seen, and none is arriving: the
            // tail of the stream was lost (an offer the leader gave up on, before a quiet spell).
            requestReplay(announced, false);
        }
        return fragments;
    }

    /// The leader has written records up to `recordNumber` (an acknowledgement says so): if they do
    /// not arrive, [#poll] asks for them. May be called from any thread.
    ///
    /// @param recordNumber the last record the leader has written
    public void expect(final long recordNumber) {
        long current = announced;
        while (recordNumber > current) {
            if (ANNOUNCED.compareAndSet(this, current, recordNumber)) {
                return;
            }
            current = announced;
        }
    }

    /// The leader changed: ask for everything after the last event delivered. T-0543: a record that
    /// the leader before refused is asked of this one, whose ring may hold it.
    public void onNewLeader() {
        refusedFrom = 0L;
        if (!waiting) {
            requestReplay(Long.MAX_VALUE, true);
        }
    }

    /// The highest record number the leader has announced (T-0269). May be called from any thread.
    ///
    /// @return the record number, 0 before any
    public long announced() {
        return announced;
    }

    /// The number of the last event delivered.
    ///
    /// @return the event number
    public long lastEventNumber() {
        return lastEventNumber;
    }

    /// Events dropped as duplicates.
    ///
    /// @return the count
    public long duplicates() {
        return duplicates;
    }

    /// T-0511: the log incarnation of the record being delivered to a handler; valid during its
    /// call. A fill's incarnation, and a trade print's, is its record's.
    ///
    /// @return the incarnation
    public long recordIncarnation() {
        return recordIncarnation;
    }

    /// T-0511: records skipped because they were of another release's format.
    ///
    /// @return the count
    public long otherVersions() {
        return otherVersions;
    }

    /// Gaps seen.
    ///
    /// @return the count
    public long gaps() {
        return gaps;
    }

    /// Whether the subscription has any publisher (a leader) connected.
    ///
    /// @return whether connected
    public boolean isConnected() {
        return subscription.isConnected();
    }

    @Override
    public void close() {
        subscription.close();
    }

    private void onFragment(final DirectBuffer buffer, final int offset, final int length, final Header header) {
        long number = buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET);
        if (length >= ClusterProtocol.OUT_BODY_OFFSET + ClusterProtocol.OUT_INCARNATION_BODY_LENGTH) {
            lookForFork(buffer, offset);
        }
        if (waiting) {
            passByWhileWaiting(buffer, offset, length);
            return;
        }
        if (startAtFirstRecord) {
            startAtFirstRecord = false;
            lastEventNumber = number - 1;
            startedAfter = lastEventNumber;
        }
        if (number <= lastEventNumber) {
            duplicates++;
            return;
        }
        if (number > highestSeen) {
            highestSeen = number;
        }
        if (number != lastEventNumber + 1) {
            onOutOfOrder(number, buffer, offset, length);
            return;
        }
        deliverWithHeld(number, buffer, offset, length);
    }

    /// Delivers the next record in order, then what was held behind it.
    private void deliverWithHeld(final long number, final DirectBuffer buffer, final int offset, final int length) {
        deliver(number, buffer, offset, length);
        while (true) {
            long next = lastEventNumber + 1;
            int slot = (int) (next & (hold - 1));
            if (heldNumbers[slot] != next) {
                break;
            }
            heldNumbers[slot] = 0L;
            deliver(next, held, slot * slotLength, heldLengths[slot]);
        }
        if (highestSeen > lastEventNumber && replayRequestedFrom != lastEventNumber + 1) {
            // Still a hole further on: ask for it.
            requestReplay(holeEnd(), false);
        }
    }

    /// T-0513: a record that arrives before the consumer has said where it starts is not delivered.
    /// A fence record is still given to its handler: a gateway that waits for its own grant keeps
    /// the fence records of its producer that it reads meanwhile, and judges them at the grant.
    private void passByWhileWaiting(final DirectBuffer buffer, final int offset, final int length) {
        int kindField = buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET);
        if (ClusterProtocol.versionOf(kindField) == ClusterProtocol.FORMAT_VERSION
                && ClusterProtocol.kindOf(kindField) == ClusterProtocol.OUT_FENCE
                && length >= ClusterProtocol.OUT_BODY_OFFSET + 2 * Integer.BYTES) {
            int body = offset + ClusterProtocol.OUT_BODY_OFFSET;
            fenceHandler.onFence(buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET), buffer.getInt(body),
                    buffer.getInt(body + Integer.BYTES));
        }
    }

    /// T-0543: a fork's record is looked at before its number, whenever it arrives.
    private void lookForFork(final DirectBuffer buffer, final int offset) {
        int kindField = buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET);
        if (ClusterProtocol.versionOf(kindField) != ClusterProtocol.FORMAT_VERSION
                || ClusterProtocol.kindOf(kindField) != ClusterProtocol.OUT_INCARNATION) {
            return;
        }
        long known = knownIncarnation.getAsLong();
        long parent = buffer.getLong(offset + ClusterProtocol.OUT_BODY_OFFSET);
        long forkedTo = buffer.getLong(offset + ClusterProtocol.OUT_INCARNATION_OFFSET);
        if (known != 0L && parent == known && forkedTo != known) {
            restoreListener.accept(forkedTo);
        }
    }

    /// A record beyond the next one: held, if near enough, and the hole before it asked for.
    private void onOutOfOrder(final long number, final DirectBuffer buffer, final int offset, final int length) {
        if (replayRequestedFrom != lastEventNumber + 1) {
            gaps++;
        }
        if (number - lastEventNumber < hold) {
            int slot = (int) (number & (hold - 1));
            if (heldNumbers[slot] == number) {
                duplicates++;
            } else {
                held.putBytes(slot * slotLength, buffer, offset, length);
                heldNumbers[slot] = number;
                heldLengths[slot] = length;
            }
            requestReplay(holeEnd(), false);
        } else {
            requestReplay(Long.MAX_VALUE, false);
        }
    }

    /// The last event of the hole after the last one delivered: the one before the first held.
    private long holeEnd() {
        long limit = Math.min(highestSeen, lastEventNumber + hold - 1);
        for (long number = lastEventNumber + 1; number <= limit; number++) {
            if (heldNumbers[(int) (number & (hold - 1))] == number) {
                return number - 1;
            }
        }
        return Long.MAX_VALUE;
    }

    private void deliver(final long number, final DirectBuffer buffer, final int offset, final int length) {
        lastEventNumber = number;
        int body = offset + ClusterProtocol.OUT_BODY_OFFSET;
        int kindField = buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET);
        if (ClusterProtocol.versionOf(kindField) != ClusterProtocol.FORMAT_VERSION) {
            // T-0511: a record of another release's format is never decoded.
            otherVersions++;
            return;
        }
        recordIncarnation = buffer.getLong(offset + ClusterProtocol.OUT_INCARNATION_OFFSET);
        switch (ClusterProtocol.kindOf(kindField)) {
            case ClusterProtocol.OUT_MIGRATION -> {
                migrationHandler.onMigration(number, buffer.getInt(body), buffer.getInt(body + 4), buffer, body + 8,
                        length - ClusterProtocol.OUT_BODY_OFFSET - 8);
                return;
            }
            case ClusterProtocol.OUT_MD -> {
                marketDataHandler.onMarketData(number, buffer.getLong(offset + ClusterProtocol.OUT_MD_NUMBER_OFFSET),
                        buffer, offset + ClusterProtocol.OUT_MD_BODY_OFFSET,
                        length - ClusterProtocol.OUT_MD_BODY_OFFSET);
                return;
            }
            case ClusterProtocol.OUT_REFRESHED -> {
                marketDataHandler.onRefreshed(number, buffer.getLong(body));
                return;
            }
            case ClusterProtocol.OUT_FENCE -> {
                fenceHandler.onFence(number, buffer.getInt(body), buffer.getInt(body + Integer.BYTES));
                return;
            }
            case ClusterProtocol.OUT_EVENT -> {
                // An event: below.
            }
            default -> {
                // T-0511: a kind this reader does not know or has no use for (a change of incarnation,
                // which T-0533's readers act on; T-0543's session, alive and suspended-end records)
                // is passed by, never decoded as an event.
                return;
            }
        }
        long command = buffer.getLong(offset + ClusterProtocol.OUT_COMMAND_OFFSET);
        handler.onEvent(number, command, events.read(buffer, body, length - ClusterProtocol.OUT_BODY_OFFSET));
    }

    private void requestReplay(final long to, final boolean force) {
        long from = lastEventNumber + 1;
        if (from == refusedFrom) {
            return; // T-0543: the leader has said that it no longer holds it
        }
        long now = System.nanoTime();
        if (!force && replayRequestedFrom == from && now - replayRequestedAt < REPLAY_INTERVAL_NANOS) {
            return;
        }
        if (replayRequester.request(from, to)) {
            replayRequestedFrom = from;
            replayRequestedAt = now;
        }
    }
}
