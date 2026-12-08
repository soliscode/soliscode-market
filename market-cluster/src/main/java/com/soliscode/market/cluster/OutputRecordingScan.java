/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.function.LongPredicate;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.cluster.OutputRecordingException.Reason;

/// T-0533 (ADR 041, "Reading by identity") — the rules of a reader of an output recording, over
/// the records of the recording in the order that the recording holds them.
///
/// The reader starts after a [Place], the identity of a record, or at the recording's first
/// record. To find its place it reads the recording from its start and skips to the record with
/// that identity. It checks every record: a record of this format, numbered one more than the one
/// before it, of the same incarnation or a fork's record whose parent is that incarnation. At a
/// fork's record its last record (delivered, or its place) must be at or before the fork's restore
/// boundary (R4). Anything else stops it with an [OutputRecordingException], and nothing more is
/// delivered.
///
/// Thread safety: one thread.
public final class OutputRecordingScan {

    /// Receives the records, each once, in order.
    @FunctionalInterface
    public interface Handler {

        /// One record of the recording.
        ///
        /// @param place the record's identity
        /// @param buffer the record ([ClusterProtocol]'s output record), valid only during the call
        /// @param offset where it starts
        /// @param length its length
        void onRecord(Place place, DirectBuffer buffer, int offset, int length);
    }

    /// A reader's place: the identity of an output record, `(incarnation, shard, command number,
    /// count)`, with the record's number, the log position of its entry, and the first incarnation
    /// of its log.
    ///
    /// @param firstIncarnation the log's first incarnation (the recording's alias)
    /// @param incarnation the record's incarnation
    /// @param shard the record's shard
    /// @param commandNumber the command number of the record's entry
    /// @param count the record's count within its entry, from 1
    /// @param recordNumber the record's number in the shard's output
    /// @param logPosition where the record's entry ends in the log
    public record Place(long firstIncarnation, long incarnation, int shard, long commandNumber, int count,
            long recordNumber, long logPosition) {

        /// The place of a record.
        ///
        /// @param firstIncarnation the log's first incarnation
        /// @param buffer the record
        /// @param offset where it starts
        /// @return its place
        public static Place of(final long firstIncarnation, final DirectBuffer buffer, final int offset) {
            return new Place(firstIncarnation, buffer.getLong(offset + ClusterProtocol.OUT_INCARNATION_OFFSET),
                    buffer.getInt(offset + ClusterProtocol.OUT_SHARD_OFFSET),
                    buffer.getLong(offset + ClusterProtocol.OUT_COMMAND_OFFSET),
                    buffer.getInt(offset + ClusterProtocol.OUT_COUNT_OFFSET),
                    buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET),
                    buffer.getLong(offset + ClusterProtocol.OUT_POSITION_OFFSET));
        }
    }

    /// T-0524 (ADR 063, section 1, rule 4): told when a reader takes up at a fork that its place is past.
    @FunctionalInterface
    public interface ForkTakeUp {

        /// The reader's place was past the fork's restore boundary, and the fork is one it may take up at:
        /// the fork's record and the records after it are delivered.
        ///
        /// @param reached the reader's place: the last record delivered, or the place it started after
        /// @param fork the fork's record
        /// @param boundary the fork's restore boundary
        void tookUp(Place reached, Place fork, long boundary);
    }

    private final long firstIncarnation;
    private final @Nullable Place after;
    private LongPredicate takeUpAt = OutputRecordingScan::noFork;
    private @Nullable ForkTakeUp takeUp;
    private final Handler handler;
    private boolean seeking;
    private @Nullable Place last;
    private long previousNumber;
    private long previousIncarnation;
    private long delivered;
    /// T-0520: the log position of the record read last, and the last position below it.
    /// T-0616: the shortest body of the service's event record.
    private final RecordShape shape;
    private long position;
    private long positionBelow;

    /// Creates the scan.
    ///
    /// @param firstIncarnationArg the first incarnation of the recording's log (its alias)
    /// @param afterArg the place to start after, or `null` to start at the recording's first record
    /// @param handlerArg receives the records
    /// @param shapeArg T-0616, T-0614: the service's records' lengths (the shortest event body, the longest record)
    ///        (a matching shard's is `MatchingEventReader.SHORTEST_BODY`)
    /// @throws OutputRecordingException if the place is of a log with another first incarnation
    public OutputRecordingScan(final long firstIncarnationArg, final @Nullable Place afterArg,
            final Handler handlerArg, final RecordShape shapeArg) {
        if (afterArg != null && afterArg.firstIncarnation() != firstIncarnationArg) {
            throw new OutputRecordingException(Reason.NOT_OF_THIS_LOG, "the place is of the log with first incarnation "
                    + Long.toHexString(afterArg.firstIncarnation()) + ", and the recording is of "
                    + Long.toHexString(firstIncarnationArg));
        }
        this.firstIncarnation = firstIncarnationArg;
        this.after = afterArg;
        this.handler = handlerArg;
        this.shape = shapeArg;
        this.seeking = afterArg != null;
        this.last = afterArg;
    }

    private static boolean noFork(final long incarnation) {
        return false;
    }

    /// T-0524 (ADR 063, section 1, rule 4): the forks at which the reader takes up in place of stopping when its
    /// place is past their restore boundary (the operator's decision, `market.output.resume-after-fork`).
    ///
    /// @param forks whether a fork, by the incarnation it starts, is one to take up at
    /// @param listener told each time the reader takes up at one
    public void takeUpAtForks(final LongPredicate forks, final ForkTakeUp listener) {
        this.takeUpAt = forks;
        this.takeUp = listener;
    }

    /// Whether the reader is still looking for its place: it has delivered nothing yet. A reader
    /// that reaches the recording's end while it looks waits: this member's recording may be
    /// behind the one that the reader read before.
    ///
    /// @return whether it is looking
    public boolean seeking() {
        return seeking;
    }

    /// The reader's place: the last record delivered, or the place that it was started after.
    ///
    /// @return the place, or `null` before the first record of a reader started at the front
    public @Nullable Place last() {
        return last;
    }

    /// T-0520: the last log position, among the records read so far, that is below the position of
    /// the record read last: the end of an earlier entry, at or before the start of that record's
    /// entry. A reader of the log that needs that entry starts there. Records that the scan passed
    /// while it looked for its place count.
    ///
    /// @return the position, 0 if every record read so far has one position
    public long positionBelow() {
        return positionBelow;
    }

    /// How many records the reader has delivered.
    ///
    /// @return the count
    public long delivered() {
        return delivered;
    }

    /// The next record of the recording.
    ///
    /// @param buffer the record
    /// @param offset where it starts
    /// @param length its length
    /// @throws OutputRecordingException if the reader stops here
    public void onRecord(final DirectBuffer buffer, final int offset, final int length) {
        if (!OutputRecording.isRecord(buffer, offset, length, shape)) {
            throw new OutputRecordingException(Reason.BROKEN, "the recording holds " + length + " bytes that are not "
                    + "an output record of format " + ClusterProtocol.FORMAT_VERSION + ", after record "
                    + previousNumber);
        }
        Place place = Place.of(firstIncarnation, buffer, offset);
        if (place.logPosition() > position) {
            positionBelow = position;
            position = place.logPosition();
        }
        boolean fork = isFork(buffer, offset);
        long parent = fork ? buffer.getLong(offset + ClusterProtocol.OUT_BODY_OFFSET) : 0L;
        checkOrder(place, fork, parent);
        previousNumber = place.recordNumber();
        previousIncarnation = place.incarnation();
        if (seeking) {
            if (!seek(place, fork, parent, buffer, offset)) {
                return;
            }
        } else if (fork) {
            checkBoundary(place, buffer, offset);
        }
        last = place;
        delivered++;
        handler.onRecord(place, buffer, offset, length);
    }

    private static boolean isFork(final DirectBuffer buffer, final int offset) {
        return ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET))
                == ClusterProtocol.OUT_INCARNATION
                && buffer.getLong(offset + ClusterProtocol.OUT_BODY_OFFSET) != 0L;
    }

    /// The rule for where a recording may start for a reader's place: behind (R8) if its first
    /// record is later than the record right after the place. One rule, for the reader and for a
    /// process that chooses a member without a reader ([MemberRecordings]).
    ///
    /// @param sought the reader's place
    /// @param firstRecordNumber the number of the recording's first record
    /// @return whether the recording starts too late for the place
    public static boolean startsBehind(final Place sought, final long firstRecordNumber) {
        return sought.recordNumber() + 1 < firstRecordNumber;
    }

    /// T-0524 (ADR 063, section 1, rule 5): how far a place is behind a recording that starts later.
    ///
    /// @param sought the reader's place
    /// @param firstRecordNumber the number of the recording's first record
    /// @return the words of the error: the record needed, the first one kept, and how many are gone between
    public static String behindBy(final Place sought, final long firstRecordNumber) {
        long next = sought.recordNumber() + 1;
        return "the reader needs record " + next + " of shard " + sought.shard() + ", and the recording starts at "
                + "record " + firstRecordNumber + ": " + (firstRecordNumber - next) + " records between are no longer "
                + "kept";
    }

    private void checkOrder(final Place place, final boolean fork, final long parent) {
        if (previousNumber == 0L) {
            Place sought = after;
            if (sought != null && startsBehind(sought, place.recordNumber())) {
                throw new OutputRecordingException(Reason.BEHIND, behindBy(sought, place.recordNumber()));
            }
            if (sought != null && sought.recordNumber() + 1 == place.recordNumber()) {
                // The recording starts with the record after the place (a seeded member's): the place
                // itself is not here to compare, so the record must follow from it.
                if (fork ? parent != sought.incarnation() : place.incarnation() != sought.incarnation()) {
                    throw new OutputRecordingException(Reason.NOT_OF_THIS_LOG, "the recording starts at record "
                            + place.recordNumber() + " of incarnation " + Long.toHexString(place.incarnation())
                            + ", which does not follow the place's incarnation "
                            + Long.toHexString(sought.incarnation()));
                }
                seeking = false;
            }
            return;
        }
        boolean sameLine = fork ? parent == previousIncarnation : place.incarnation() == previousIncarnation;
        if (place.recordNumber() != previousNumber + 1 || !sameLine) {
            throw new OutputRecordingException(Reason.BROKEN, "the recording holds record " + place.recordNumber()
                    + " of incarnation " + Long.toHexString(place.incarnation()) + " after record " + previousNumber
                    + " of incarnation " + Long.toHexString(previousIncarnation));
        }
    }

    /// R4, T-0511's rule: at a fork's record, the reader's last record must be at or before the
    /// fork's restore boundary. (That it is of the fork's parent is [#checkOrder]'s.)
    private void checkBoundary(final Place fork, final DirectBuffer buffer, final int offset) {
        Place reached = last;
        long boundary = buffer.getLong(offset + ClusterProtocol.OUT_BODY_OFFSET + 24);
        if (reached != null && reached.logPosition() > boundary && !tookUp(reached, fork, boundary)) {
            throw aheadOfFork(reached, fork, boundary);
        }
    }

    /// Whether the reader takes up at a fork that its place is past: the operator listed the fork.
    private boolean tookUp(final Place reached, final Place fork, final long boundary) {
        ForkTakeUp listener = takeUp;
        if (listener == null || !takeUpAt.test(fork.incarnation())) {
            return false;
        }
        listener.tookUp(reached, fork, boundary);
        return true;
    }

    private static OutputRecordingException aheadOfFork(final Place reached, final Place fork, final long boundary) {
        return new OutputRecordingException(Reason.AHEAD_OF_FORK, "the reader's place (record "
                + reached.recordNumber() + " of incarnation " + Long.toHexString(reached.incarnation())
                + ", log position " + reached.logPosition() + ") is past the restore boundary " + boundary
                + " of the fork to incarnation " + Long.toHexString(fork.incarnation()) + " at record "
                + fork.recordNumber() + ": it has read output of the lost end of the log, or of the window before "
                + "the fork. Start the consumer again at or after the fork's record.");
    }

    /// Looks for the reader's place: the record with its identity.
    ///
    /// @return whether this record is delivered: only a fork the reader takes up at, while it looks
    private boolean seek(final Place place, final boolean fork, final long parent, final DirectBuffer buffer,
            final int offset) {
        Place sought = after;
        if (sought == null) {
            return false;
        }
        if (place.recordNumber() == sought.recordNumber()) {
            if (place.equals(sought)) {
                seeking = false; // found: the records after it are delivered
                return false;
            }
            if (place.incarnation() == sought.incarnation()) {
                throw new OutputRecordingException(Reason.DISAGREES, "the recording holds, as record "
                        + place.recordNumber() + " of incarnation " + Long.toHexString(place.incarnation())
                        + ", command " + place.commandNumber() + " count " + place.count() + " at log position "
                        + place.logPosition() + ", and the place is command " + sought.commandNumber() + " count "
                        + sought.count() + " at log position " + sought.logPosition());
            }
        }
        if (fork && parent == sought.incarnation()) {
            // The scan passes the fork that follows the place's incarnation: the place, found or
            // not, must be at or before the fork's restore boundary.
            long boundary = buffer.getLong(offset + ClusterProtocol.OUT_BODY_OFFSET + 24);
            if (!tookUp(sought, place, boundary)) {
                throw aheadOfFork(sought, place, boundary);
            }
            seeking = false;
            return true;
        }
        if (place.recordNumber() >= sought.recordNumber()) {
            throw new OutputRecordingException(Reason.NOT_OF_THIS_LOG, "the recording holds record "
                    + place.recordNumber() + " of incarnation " + Long.toHexString(place.incarnation())
                    + ", and the place is record " + sought.recordNumber() + " of incarnation "
                    + Long.toHexString(sought.incarnation()) + ", which the recording does not hold");
        }
        return false;
    }
}
