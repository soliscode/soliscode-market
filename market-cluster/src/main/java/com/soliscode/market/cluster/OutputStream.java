/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;
import java.util.function.Consumer;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.sbe.generated.MatchingEventEncoder;

import io.aeron.ExclusivePublication;
import io.aeron.Publication;

/// ADR 041 item 3 — the matching engine's output: one stream of numbered events, written by the
/// leader and read by every consumer.
///
/// The engine's processors send their events here, as they send them to a session transport today.
/// Every member numbers every event the same way, because every member applies the same log, and
/// keeps the last [#capacity()] encoded events in a ring; only the leader also offers them to the
/// output publication, once each and without waiting: the service thread never blocks on a
/// consumer. A consumer that sees a gap, or a new leader, asks for the missing range
/// ([#replay]), through the cluster log, and the leader serves it from its ring in the background,
/// between messages ([#doWork]), again without waiting.
///
/// What a lost follower's ring does not hold any more is beyond this class: serving it from the
/// archive is part of the cluster build, not the spike.
///
/// T-0511 (ADR 054): every record carries its identity, `(incarnation, shard, command number,
/// count)`, and the log position at which its entry ends. The service sets the shard and the
/// incarnation, and starts each entry that may write records ([#beginEntry]); the count starts at 1
/// with each. The stream also keeps the position of the last entry that wrote a record
/// ([#lastOutputPosition]), which is the restore boundary of a fork.
///
/// T-0533 (ADR 041, "The output on disk"): every member also gives each record to the publication
/// of its output recording, while it owns that publication ([RecordingHandover]). It gives record
/// `n` only when `n` is the next one that the recording needs, so the recording never has a gap;
/// an offer that fails is made again from the ring between entries ([#doWork]), and when the ring
/// is about to lose the record that the recording needs, the stream gives the publication back
/// and writes nothing more to the recording until it is handed one again. It never waits. The
/// stream of the second service that fills a gap writes to a [FillSink] instead, and waits there.
///
/// Thread safety: the service thread only.
final class OutputStream implements Transport<Object, Object>, MarketDataOutput {

    private static final int SLOT = ClusterProtocol.MAX_RECORD_LENGTH;
    private static final int REPLAY_BATCH = 256;
    private static final int EVENT_CLORDID_OFFSET = MatchingEventEncoder.clOrdIdEncodingOffset();
    private static final int RECORD_BATCH = 256;

    /// T-0533: where the stream of a gap's filler writes the records that the recording lacks.
    @FunctionalInterface
    interface FillSink {

        /// Writes one record, waiting until the recording's publication takes it.
        ///
        /// @param number the record's number
        /// @param buffer the record
        /// @param offset where it starts
        /// @param length its length
        void write(long number, DirectBuffer buffer, int offset, int length);
    }

    /// T-0533: the log's forks, as the lost-end check needs them.
    @FunctionalInterface
    interface Forks {

        /// The number of the record of the fork that ended an incarnation.
        ///
        /// @param incarnation an incarnation
        /// @return the number, or -1 if the log has not forked from it
        long forkRecordAfter(long incarnation);
    }

    private final int capacity;
    private final int mask;
    private final UnsafeBuffer ring;
    private final int[] lengths;
    private final ByteBuffer encodeBuffer = BufferUtil.allocateDirectAligned(SLOT, 64);
    private final UnsafeBuffer encodeView = new UnsafeBuffer(encodeBuffer);
    private final SbeCodec codec = new SbeCodec();

    private @Nullable ExclusivePublication publication;
    private boolean leader;
    private boolean muted;
    private volatile long eventNumber;
    private long marketDataNumber;
    private long commandNumber;
    /// T-0511: the log incarnation of the records, 0 until the shard has one.
    private long incarnation;
    private int shard;
    /// T-0511: the records the entry being applied has written.
    private int count;
    /// T-0511: where the entry being applied ends in the log.
    private long entryPosition;
    /// T-0511: where the last entry that wrote a record ends in the log.
    private long lastOutputPosition;
    /// T-0269: the order of the command being applied, whose events carry its ClOrdID; 0 for none.
    private long echoOrderId;
    private @Nullable DirectBuffer echoBuffer;
    private int echoOffset;
    private long offerFailures;
    private boolean replaying;
    private long replayNext;
    private long replayEnd;
    /// T-0533: the handover of the recording's publication; shared with the recorder thread.
    private final RecordingHandover handover = new RecordingHandover();
    private Forks forks = incarnationArg -> -1L;
    /// T-0533: whether the service owns the recording's publication.
    private boolean recording;
    private @Nullable ExclusivePublication recordPublication;
    /// T-0533: the number of the next record that the recording needs, while [#recording].
    private long recordNext;
    private long recordPosition;
    /// T-0533: the first record that the ring can hold: the one after the snapshot's, or 1.
    private long ringFrom = 1L;
    private boolean fromSnapshot;
    private long snapshotIncarnation;
    private long snapshotOutputPosition;
    private @Nullable FillSink fillSink;
    private long fillFrom;
    private @Nullable DirectBuffer fillTail;
    private int fillTailLength;

    /// Creates the stream.
    ///
    /// @param capacityArg how many events the ring keeps for replay; a power of two
    OutputStream(final int capacityArg) {
        if (Integer.bitCount(capacityArg) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two: " + capacityArg);
        }
        this.capacity = capacityArg;
        this.mask = capacityArg - 1;
        this.ring = new UnsafeBuffer(BufferUtil.allocateDirectAligned(capacityArg * SLOT, 64));
        this.lengths = new int[capacityArg];
    }

    /// Sets the publication the leader offers the stream to.
    ///
    /// @param publicationArg the publication, or `null` to stop publishing
    void publication(final @Nullable ExclusivePublication publicationArg) {
        this.publication = publicationArg;
    }

    /// Sets whether this member is the leader, and so publishes.
    ///
    /// @param leaderArg whether it leads
    void leader(final boolean leaderArg) {
        this.leader = leaderArg;
    }

    /// Whether this member publishes.
    ///
    /// @return whether it leads
    boolean leader() {
        return leader;
    }

    /// While muted, events are dropped without a number: for what a member emits outside the log,
    /// such as the state announcements of its start, which another member would not emit.
    ///
    /// @param mutedArg whether to drop events
    void muted(final boolean mutedArg) {
        this.muted = mutedArg;
    }

    /// T-0269: while a command is applied, its order's events carry the command's ClOrdID, where the
    /// matching engine left it out: a session process that never saw the command (the spare of the
    /// one that sent it) can tell the participant's order by it.
    ///
    /// @param orderId the command's order, or 0 when the command has been applied
    /// @param buffer the command, SBE-encoded
    /// @param offset where its ClOrdID starts
    void echoClOrdId(final long orderId, final DirectBuffer buffer, final int offset) {
        this.echoOrderId = buffer.getByte(offset) == 0 ? 0L : orderId;
        this.echoBuffer = buffer;
        this.echoOffset = offset;
    }

    /// Starts an entry of the log that may write records: they belong to its command number, are
    /// counted from 1, and carry the log position at which the entry ends (T-0511).
    ///
    /// @param commandNumberArg the entry's command number
    /// @param positionArg where the entry ends in the log
    void beginEntry(final long commandNumberArg, final long positionArg) {
        this.commandNumber = commandNumberArg;
        this.entryPosition = positionArg;
        this.count = 0;
    }

    /// Sets the shard whose records these are (T-0511).
    ///
    /// @param shardArg the shard
    void shard(final int shardArg) {
        this.shard = shardArg;
    }

    /// Sets the log incarnation the following records belong to (T-0511).
    ///
    /// @param incarnationArg the incarnation
    void incarnation(final long incarnationArg) {
        this.incarnation = incarnationArg;
    }

    /// Where the last entry that wrote a record ends in the log (T-0511): the restore boundary that
    /// a fork records.
    ///
    /// @return the log position, 0 before any record
    long lastOutputPosition() {
        return lastOutputPosition;
    }

    /// Restores [#lastOutputPosition] from a snapshot.
    ///
    /// @param positionArg the log position
    void restoreLastOutputPosition(final long positionArg) {
        this.lastOutputPosition = positionArg;
    }

    /// T-0511: writes a change of incarnation ([ClusterProtocol#OUT_INCARNATION]), the first record
    /// of a new log and the record of a fork, under the new incarnation ([#incarnation]).
    ///
    /// @param parent the incarnation before, 0 for a new log
    /// @param firstCommand the first command number of the new incarnation
    /// @param forkPosition where the fork entry ends in the log, 0 for a new log
    /// @param boundary the restore boundary the fork named, 0 for a new log
    void incarnationChanged(final long parent, final long firstCommand, final long forkPosition,
            final long boundary) {
        int body = ClusterProtocol.OUT_BODY_OFFSET;
        encodeView.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_INCARNATION));
        encodeView.putLong(body, parent);
        encodeView.putLong(body + 8, firstCommand);
        encodeView.putLong(body + 16, forkPosition);
        encodeView.putLong(body + 24, boundary);
        publish(body + ClusterProtocol.OUT_INCARNATION_BODY_LENGTH);
    }

    /// The number of the last event.
    ///
    /// @return the event number, 0 before any
    long eventNumber() {
        return eventNumber;
    }

    /// Restores the event number from a snapshot. The ring starts empty.
    ///
    /// @param eventNumberArg the event number
    void restoreEventNumber(final long eventNumberArg) {
        this.eventNumber = eventNumberArg;
        this.ringFrom = eventNumberArg + 1;
    }

    /// T-0533: the stream's numbers, incarnation and last output position are those of a snapshot
    /// just restored. A recording that ends exactly at the snapshot's record is compared with them.
    void snapshotRestored() {
        this.fromSnapshot = true;
        this.snapshotIncarnation = incarnation;
        this.snapshotOutputPosition = lastOutputPosition;
    }

    /// T-0533: the handover of the recording's publication.
    ///
    /// @return the handover, shared with the member's recorder
    RecordingHandover handover() {
        return handover;
    }

    /// T-0533: sets where the stream reads the log's forks.
    ///
    /// @param forksArg the forks
    void forks(final Forks forksArg) {
        this.forks = forksArg;
    }

    /// T-0533: makes this the stream of a gap's filler: every record numbered `from` or higher goes
    /// to `sink`, and the record before it is compared with the recording's last.
    ///
    /// @param sink where the records go
    /// @param from the number of the first record that the recording lacks
    /// @param lastRecord the recording's last record, or `null` if there is nothing to compare
    /// @param lastLength its length
    void fill(final FillSink sink, final long from, final @Nullable DirectBuffer lastRecord, final int lastLength) {
        this.fillSink = sink;
        this.fillFrom = from;
        this.fillTail = lastRecord;
        this.fillTailLength = lastLength;
    }

    /// The number of the last market-data record (T-0266).
    ///
    /// @return the market-data number, 0 before any
    long marketDataNumber() {
        return marketDataNumber;
    }

    /// Restores the market-data number from a snapshot.
    ///
    /// @param marketDataNumberArg the market-data number
    void restoreMarketDataNumber(final long marketDataNumberArg) {
        this.marketDataNumber = marketDataNumberArg;
    }

    /// How many events the ring keeps.
    ///
    /// @return the capacity
    int capacity() {
        return capacity;
    }

    /// Copies a record that the ring still holds (T-0511: for a test that compares members' records).
    ///
    /// @param number the record's number
    /// @param target where to copy it, from offset 0
    /// @return the record's length
    int read(final long number, final org.agrona.MutableDirectBuffer target) {
        int slot = (int) (number & mask);
        target.putBytes(0, ring, slot * SLOT, lengths[slot]);
        return lengths[slot];
    }

    /// How many offers the leader gave up on (back pressure or no consumer); consumers recover
    /// them by replay.
    ///
    /// @return the count
    long offerFailures() {
        return offerFailures;
    }

    @Override
    public boolean send(final Object message) {
        if (muted || !(message instanceof MatchingEvent event)) {
            return true;
        }
        encodeView.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_EVENT));
        int body = ClusterProtocol.OUT_BODY_OFFSET;
        int length = codec.encodeEvent(event, encodeBuffer, body);
        DirectBuffer echo = echoBuffer;
        if (echoOrderId != 0L && echo != null && event.orderId() == echoOrderId
                && encodeView.getByte(body + EVENT_CLORDID_OFFSET) == 0) {
            encodeView.putBytes(body + EVENT_CLORDID_OFFSET, echo, echoOffset, MatchingEventEncoder.clOrdIdLength());
        }
        publish(body + length);
        return true;
    }

    /// ADR 041 (T-0092): writes a migration record ([ClusterProtocol#OUT_MIGRATION]), numbered in
    /// the stream as events are. Written while muted too: a migration record is part of the log's
    /// outcome on every member.
    ///
    /// @param subtype the record's subtype ([ClusterProtocol#MIG_COPY], ...)
    /// @param instrumentId the instrument moving
    /// @param payload the subtype's fields
    /// @param offset where they start in `payload`
    /// @param length their length
    void migration(final int subtype, final int instrumentId, final DirectBuffer payload, final int offset,
            final int length) {
        int body = ClusterProtocol.OUT_BODY_OFFSET;
        encodeView.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_MIGRATION));
        encodeView.putInt(body, subtype);
        encodeView.putInt(body + 4, instrumentId);
        encodeView.putBytes(body + 8, payload, offset, length);
        publish(body + 8 + length);
    }

    /// T-0266: writes a market-data record ([ClusterProtocol#OUT_MD]), numbered in the stream and in
    /// the shard's market-data sequence. Dropped, without either number, while muted.
    @Override
    public void write(final DirectBuffer body, final int offset, final int length) {
        if (muted) {
            return;
        }
        if (ClusterProtocol.OUT_MD_BODY_OFFSET + length > SLOT) {
            throw new IllegalStateException("market-data record of " + length + " bytes; at most "
                    + (SLOT - ClusterProtocol.OUT_MD_BODY_OFFSET));
        }
        long number = marketDataNumber + 1;
        marketDataNumber = number;
        encodeView.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_MD));
        encodeView.putLong(ClusterProtocol.OUT_MD_NUMBER_OFFSET, number);
        encodeView.putBytes(ClusterProtocol.OUT_MD_BODY_OFFSET, body, offset, length);
        publish(ClusterProtocol.OUT_MD_BODY_OFFSET + length);
    }

    /// T-0520: writes the record of an order that entered suspended ([ClusterProtocol#OUT_SUSPENDED]).
    /// It has no body: the order is the client block of the entry that the record's position names.
    void suspended() {
        encodeView.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_SUSPENDED));
        publish(ClusterProtocol.OUT_BODY_OFFSET);
    }

    /// T-0543: writes a record that has no body, of a kind whose entry says the rest: the end of a
    /// suspended order, a session's logon or logoff, a producer's alive entry.
    ///
    /// @param kind [ClusterProtocol#OUT_SUSPENDED_END], [ClusterProtocol#OUT_SESSION] or
    ///        [ClusterProtocol#OUT_ALIVE]
    void headerOnly(final int kind) {
        encodeView.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(kind));
        publish(ClusterProtocol.OUT_BODY_OFFSET);
    }

    /// T-0543 (ADR 056, section 1): writes the fence record of an epoch's grant.
    ///
    /// @param producerId the producer that was given the epoch
    /// @param epoch the epoch
    void fence(final int producerId, final int epoch) {
        encodeView.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_FENCE));
        encodeView.putInt(ClusterProtocol.OUT_BODY_OFFSET, producerId);
        encodeView.putInt(ClusterProtocol.OUT_BODY_OFFSET + Integer.BYTES, epoch);
        publish(ClusterProtocol.OUT_BODY_OFFSET + ClusterProtocol.OUT_FENCE_BODY_LENGTH);
    }

    /// T-0266: writes the end of a book refresh ([ClusterProtocol#OUT_REFRESHED]), with the token of
    /// the consumer that asked for it.
    ///
    /// @param token the requester's token
    void refreshed(final long token) {
        encodeView.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_REFRESHED));
        encodeView.putLong(ClusterProtocol.OUT_BODY_OFFSET, token);
        publish(ClusterProtocol.OUT_BODY_OFFSET + 8);
    }

    private void publish(final int length) {
        long number = eventNumber + 1; // one writer, the service thread
        eventNumber = number;
        int slot = (int) (number & mask);
        encodeView.putLong(ClusterProtocol.OUT_EVENT_OFFSET, number);
        encodeView.putLong(ClusterProtocol.OUT_COMMAND_OFFSET, commandNumber);
        encodeView.putInt(ClusterProtocol.OUT_SHARD_OFFSET, shard);
        encodeView.putLong(ClusterProtocol.OUT_INCARNATION_OFFSET, incarnation);
        encodeView.putInt(ClusterProtocol.OUT_COUNT_OFFSET, ++count);
        encodeView.putLong(ClusterProtocol.OUT_POSITION_OFFSET, entryPosition);
        lastOutputPosition = entryPosition;
        // T-0533: the ring is about to lose the record that the recording needs: a gap begins.
        if (recording && recordNext <= number - capacity) {
            giveBack();
        }
        ring.putBytes(slot * SLOT, encodeView, 0, length);
        lengths[slot] = length;
        if (leader) {
            offer(slot);
        }
        if (recording) {
            if (recordNext == number) {
                record(slot);
            }
        } else if (fillSink != null) {
            fillRecord(number, slot);
        } else if (handover.state() == RecordingHandover.OFFERED) {
            consider();
        }
    }

    /// T-0533: gives one record of the ring to the recording, without waiting.
    private boolean record(final int slot) {
        ExclusivePublication out = recordPublication;
        if (out == null) {
            return false;
        }
        long result = out.offer(ring, slot * SLOT, lengths[slot]);
        if (result <= 0 && result == Publication.ADMIN_ACTION) {
            result = out.offer(ring, slot * SLOT, lengths[slot]);
        }
        if (result <= 0) {
            handover.stalled();
            return false;
        }
        recordPosition = result;
        recordNext++;
        return true;
    }

    private void giveBack() {
        recording = false;
        recordPublication = null;
        handover.giveBack(recordNext);
    }

    /// T-0533: the filler's stream: compares the record before the gap, and writes those of it.
    private void fillRecord(final long number, final int slot) {
        DirectBuffer last = fillTail;
        if (number == fillFrom - 1 && last != null && !sameRecord(slot, last, fillTailLength)) {
            throw new RecordingRefusedException("the output recording's last record, number " + number
                    + ", is not the one that this log makes: " + describe(last) + " recorded, "
                    + describe(ring, slot * SLOT) + " made again");
        }
        FillSink sink = fillSink;
        if (number >= fillFrom && sink != null) {
            sink.write(number, ring, slot * SLOT, lengths[slot]);
        }
    }

    private boolean sameRecord(final int slot, final DirectBuffer record, final int length) {
        if (lengths[slot] != length) {
            return false;
        }
        int at = slot * SLOT;
        for (int i = 0; i < length; i++) {
            if (ring.getByte(at + i) != record.getByte(i)) {
                return false;
            }
        }
        return true;
    }

    private static String describe(final DirectBuffer record) {
        return describe(record, 0);
    }

    private static String describe(final DirectBuffer record, final int offset) {
        return "(incarnation " + Long.toHexString(record.getLong(offset + ClusterProtocol.OUT_INCARNATION_OFFSET))
                + ", command " + record.getLong(offset + ClusterProtocol.OUT_COMMAND_OFFSET) + ", count "
                + record.getInt(offset + ClusterProtocol.OUT_COUNT_OFFSET) + ", log position "
                + record.getLong(offset + ClusterProtocol.OUT_POSITION_OFFSET) + ")";
    }

    /// T-0533: the recorder offers the recording's publication, for the record numbered
    /// `handover.next()`. The service takes it when the recording's last record is one that this
    /// log made and the ring holds everything from the next record on; waits when it has not made
    /// those records yet; declines when the ring cannot settle either; and refuses the recording
    /// when its last record is not this log's.
    private void consider() {
        long next = handover.next();
        long last = next - 1;
        long made = eventNumber;
        boolean verified = handover.verified();
        if (!verified) {
            DirectBuffer tail = handover.tail();
            long tailIncarnation = tail.getLong(ClusterProtocol.OUT_INCARNATION_OFFSET);
            long fork = forks.forkRecordAfter(tailIncarnation);
            if (fork >= 0 && last >= fork) {
                handover.refuse("the output recording ends with record " + last + " of incarnation "
                        + Long.toHexString(tailIncarnation) + ", and this log forked from that incarnation at record "
                        + fork + ": the recording holds the end of a log that was lost");
                return;
            }
        }
        if (last > made) {
            return; // not made yet: the offer stands
        }
        long ringStart = Math.max(ringFrom, made - capacity + 1);
        if (!verified) {
            if (last >= ringStart) {
                if (!sameRecord((int) (last & mask), handover.tail(), handover.tailLength())) {
                    handover.refuse("the output recording's last record, number " + last + ", is not the one that "
                            + "this log makes: " + describe(handover.tail()) + " recorded, "
                            + describe(ring, (int) (last & mask) * SLOT) + " made");
                    return;
                }
            } else if (!endsAtSnapshot(last)) {
                handover.decline();
                return;
            }
        }
        if (next < ringStart) {
            handover.decline();
            return;
        }
        ExclusivePublication offered = handover.publication();
        if (handover.take()) {
            recordPublication = offered;
            recordNext = next;
            recording = true;
        }
    }

    /// Whether the recording ends exactly at the record of the snapshot that this service started
    /// from, with that snapshot's incarnation and last output position: a member stopped in order.
    private boolean endsAtSnapshot(final long last) {
        DirectBuffer tail = handover.tail();
        return fromSnapshot && last == ringFrom - 1
                && tail.getLong(ClusterProtocol.OUT_EVENT_OFFSET) == last
                && tail.getLong(ClusterProtocol.OUT_INCARNATION_OFFSET) == snapshotIncarnation
                && tail.getLong(ClusterProtocol.OUT_POSITION_OFFSET) == snapshotOutputPosition;
    }

    /// T-0533: the recording's work between entries, without waiting: gives the publication back
    /// if the recorder asks, offers what the recording is owed from the ring, or considers an
    /// offer of the publication.
    ///
    /// @return the records given to the recording
    private int recordWork() {
        if (!recording) {
            if (fillSink == null && handover.state() == RecordingHandover.OFFERED) {
                consider();
            }
            return 0;
        }
        if (handover.state() == RecordingHandover.ASKED_BACK) {
            giveBack();
            return 0;
        }
        int given = 0;
        while (recordNext <= eventNumber && given < RECORD_BATCH && record((int) (recordNext & mask))) {
            given++;
        }
        handover.progress(recordNext - 1, recordPosition);
        return given;
    }

    /// The leader will publish events `fromEventNumber` up to `toEventNumber` again from [#doWork],
    /// if its ring holds the first of them. A request overlapping one in progress widens it.
    ///
    /// T-0543 (ADR 056, section 4): a request whose first event the ring no longer holds is refused
    /// whole, and nothing is published for it: a reader that was given the ring's oldest records in
    /// their place would have a hole that it can never fill, and would not know.
    ///
    /// @param fromEventNumber the first event wanted
    /// @param toEventNumber the last event wanted; beyond the last event means up to it
    /// @return 0 if the request is served or needs nothing; otherwise the oldest event that the ring
    ///         holds, which is after the first one wanted
    long replay(final long fromEventNumber, final long toEventNumber) {
        if (!leader || fromEventNumber > eventNumber) {
            return 0L;
        }
        // The ring of a member that started from a snapshot holds nothing before the snapshot.
        long oldest = Math.max(ringFrom, eventNumber - capacity + 1);
        if (fromEventNumber < oldest) {
            return oldest;
        }
        long from = fromEventNumber;
        long to = Math.min(toEventNumber, eventNumber);
        if (from > to) {
            return 0L;
        }
        if (replaying) {
            replayNext = Math.min(replayNext, from);
            replayEnd = Math.max(replayEnd, to);
        } else {
            replaying = true;
            replayNext = from;
            replayEnd = to;
        }
        return 0L;
    }

    /// Publishes some of a replay in progress, without waiting.
    ///
    /// @return the events published
    int doWork() {
        return recordWork() + replayWork();
    }

    private int replayWork() {
        if (!replaying) {
            return 0;
        }
        if (!leader) {
            replaying = false;
            return 0;
        }
        long oldest = Math.max(1L, eventNumber - capacity + 1);
        if (replayNext < oldest) {
            replayNext = oldest;
        }
        int published = 0;
        while (replayNext <= replayEnd && published < REPLAY_BATCH) {
            if (!offer((int) (replayNext & mask))) {
                break;
            }
            replayNext++;
            published++;
        }
        if (replayNext > replayEnd) {
            replaying = false;
        }
        return published;
    }

    private boolean offer(final int slot) {
        ExclusivePublication out = publication;
        if (out == null) {
            return false;
        }
        long result = out.offer(ring, slot * SLOT, lengths[slot]);
        if (result > 0) {
            return true;
        }
        if (result != Publication.ADMIN_ACTION || out.offer(ring, slot * SLOT, lengths[slot]) <= 0) {
            offerFailures++;
            return false;
        }
        return true;
    }

    @Override
    public @Nullable Object poll() {
        return null;
    }

    @Override
    public int drain(final Consumer<Object> handler, final int limit) {
        return 0;
    }

    @Override
    public void close() {
        // The publication belongs to the service.
    }
}
