/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayList;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.cluster.OutputRecordingException.Reason;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0533 (ADR 041, "Reading by identity") — the rules of a reader of an output recording: it
/// starts after an identity, checks every record, and stops when it is ahead of a fork's restore
/// boundary (R4), behind the recording (R8), or its place is not of this log.
@Tag("unit")
class OutputRecordingScanTest {

    private static final long FIRST = 0xA1L;
    private static final long FORKED = 0xB2L;

    /// Records 1 to 6 of incarnation A1 (entries ending at log positions 100 to 600), a fork to B2
    /// as record 7 with the restore boundary 400, then records 8 and 9 of B2. Records 5 and 6 are
    /// of the window between the restore and the fork.
    private static List<byte[]> forkedRecording() {
        OutputStream stream = stream(FIRST);
        List<byte[]> records = new ArrayList<>();
        write(stream, records, 1, 6);
        stream.incarnation(FORKED);
        stream.beginEntry(7L, 700L);
        stream.incarnationChanged(FIRST, 7L, 700L, 400L);
        records.add(copy(stream, 7L));
        write(stream, records, 8, 2);
        return records;
    }

    @Test
    @DisplayName("a reader started at the front gets every record, and one started after a place gets what follows")
    void aReaderGetsTheRecordsAfterItsPlace() {
        List<byte[]> recording = new ArrayList<>();
        write(stream(FIRST), recording, 1, 5);

        List<Long> all = new ArrayList<>();
        OutputRecordingScan fromFront = new OutputRecordingScan(FIRST, null, (place, b, o, l) ->
                all.add(place.recordNumber()), MatchingEventReader.SHORTEST_BODY);
        assertThat(fromFront.seeking()).isFalse();
        assertThat(fromFront.last()).isNull();
        feed(fromFront, recording);
        assertThat(all).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(fromFront.delivered()).isEqualTo(5L);

        Place third = Place.of(FIRST, new UnsafeBuffer(recording.get(2)), 0);
        assertThat(third).isEqualTo(new Place(FIRST, FIRST, 0, 3L, 1, 3L, 300L));
        List<Place> after = new ArrayList<>();
        OutputRecordingScan scan = new OutputRecordingScan(FIRST, third, (place, b, o, l) -> after.add(place),
                MatchingEventReader.SHORTEST_BODY);
        assertThat(scan.seeking()).isTrue();
        feed(scan, recording.subList(0, 3));
        assertThat(scan.seeking()).as("the place is found").isFalse();
        assertThat(after).isEmpty();
        feed(scan, recording.subList(3, 5));
        assertThat(after).extracting(Place::recordNumber).containsExactly(4L, 5L);
        assertThat(scan.last()).isEqualTo(after.get(1));
    }

    @Test
    @DisplayName("T-0543: a fence, a session's, an alive and a suspended end's record are delivered with their places")
    void theNewRecordsAreDeliveredWithTheirPlaces() {
        OutputStream stream = stream(FIRST);
        List<byte[]> recording = new ArrayList<>();
        write(stream, recording, 1, 1);
        stream.beginEntry(2L, 200L);
        stream.fence(7, 42);
        recording.add(copy(stream, 2L));
        int[] kinds = {ClusterProtocol.OUT_SESSION, ClusterProtocol.OUT_ALIVE, ClusterProtocol.OUT_SUSPENDED_END,
            ClusterProtocol.OUT_SESSION};
        for (int i = 0; i < kinds.length; i++) {
            long number = 3L + i;
            stream.beginEntry(number, number * 100L);
            stream.headerOnly(kinds[i]);
            recording.add(copy(stream, number));
        }
        write(stream, recording, 7, 1);

        List<Place> places = new ArrayList<>();
        List<Integer> delivered = new ArrayList<>();
        OutputRecordingScan scan = new OutputRecordingScan(FIRST, null, (place, buffer, offset, length) -> {
            places.add(place);
            delivered.add(ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET)));
        }, MatchingEventReader.SHORTEST_BODY);
        feed(scan, recording);

        assertThat(delivered).containsExactly(ClusterProtocol.OUT_REFRESHED, ClusterProtocol.OUT_FENCE,
                ClusterProtocol.OUT_SESSION, ClusterProtocol.OUT_ALIVE, ClusterProtocol.OUT_SUSPENDED_END,
                ClusterProtocol.OUT_SESSION, ClusterProtocol.OUT_REFRESHED);
        assertThat(places).extracting(Place::recordNumber).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);
        assertThat(places.get(1)).as("the fence record's place").isEqualTo(new Place(FIRST, FIRST, 0, 2L, 1, 2L, 200L));
        assertThat(places.get(4)).as("the end's: the position of its entry, which says the rest")
                .isEqualTo(new Place(FIRST, FIRST, 0, 5L, 1, 5L, 500L));

        // A reader whose place is one of them goes on after it.
        List<Long> after = new ArrayList<>();
        OutputRecordingScan resumed = new OutputRecordingScan(FIRST, places.get(3), (place, b, o, l) ->
                after.add(place.recordNumber()), MatchingEventReader.SHORTEST_BODY);
        feed(resumed, recording);
        assertThat(after).containsExactly(5L, 6L, 7L);
    }

    @Test
    @DisplayName("a reader at or before a fork's restore boundary reads through the fork")
    void aReaderBeforeTheBoundaryReadsThroughTheFork() {
        List<byte[]> recording = forkedRecording();
        Place fourth = Place.of(FIRST, new UnsafeBuffer(recording.get(3)), 0); // log position 400: the boundary
        List<Long> numbers = new ArrayList<>();
        // The recording of a member restored with nothing in the window: 1 to 4, then the fork as record 5.
        OutputStream stream = stream(FIRST);
        List<byte[]> restored = new ArrayList<>();
        write(stream, restored, 1, 4);
        stream.incarnation(FORKED);
        stream.beginEntry(5L, 500L);
        stream.incarnationChanged(FIRST, 5L, 500L, 400L);
        restored.add(copy(stream, 5L));
        write(stream, restored, 6, 2);
        OutputRecordingScan through = new OutputRecordingScan(FIRST, fourth, (place, b, o, l) ->
                numbers.add(place.recordNumber()), MatchingEventReader.SHORTEST_BODY);
        feed(through, restored);
        assertThat(numbers).containsExactly(5L, 6L, 7L);
        assertThat(through.last().incarnation()).isEqualTo(FORKED);
    }

    @Test
    @DisplayName("a reader past a fork's restore boundary stops at the fork (R4), found in the recording or not")
    void aReaderPastTheBoundaryStopsAtTheFork() {
        List<byte[]> recording = forkedRecording();

        // It delivers records of the window, and stops at the fork's record.
        List<Long> delivered = new ArrayList<>();
        OutputRecordingScan front = new OutputRecordingScan(FIRST, null, (place, b, o, l) ->
                delivered.add(place.recordNumber()), MatchingEventReader.SHORTEST_BODY);
        assertStops(() -> feed(front, recording), Reason.AHEAD_OF_FORK, "restore boundary 400", "record 7");
        assertThat(delivered).as("the fork's record is not delivered").containsExactly(1L, 2L, 3L, 4L, 5L, 6L);

        // Its place is a record of the window, which the recording holds: it still stops at the fork.
        Place window = Place.of(FIRST, new UnsafeBuffer(recording.get(4)), 0);
        OutputRecordingScan found = new OutputRecordingScan(FIRST, window, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        feed(found, recording.subList(0, 5));
        assertThat(found.seeking()).isFalse();
        assertStops(() -> feed(found, recording.subList(5, 7)), Reason.AHEAD_OF_FORK, "log position 600");

        // Its place is of the lost end of the log, which the recording does not hold.
        Place lost = new Place(FIRST, FIRST, 0, 9L, 1, 9L, 900L);
        OutputRecordingScan missing = new OutputRecordingScan(FIRST, lost, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        assertStops(() -> feed(missing, recording), Reason.AHEAD_OF_FORK, "record 9 of incarnation a1",
                "Start the consumer again at or after the fork's record");

        // Started again after the fork's record, as the operator does, it reads on.
        Place fork = Place.of(FIRST, new UnsafeBuffer(recording.get(6)), 0);
        List<Long> later = new ArrayList<>();
        OutputRecordingScan restarted = new OutputRecordingScan(FIRST, fork, (place, b, o, l) ->
                later.add(place.recordNumber()), MatchingEventReader.SHORTEST_BODY);
        feed(restarted, recording);
        assertThat(later).containsExactly(8L, 9L);
    }

    @Test
    @DisplayName("T-0524 (ADR 063, section 1, rule 4): a reader past a listed fork's boundary takes up at the fork's "
            + "record, found in the recording or not; an unlisted fork still stops it")
    void aReaderPastAListedForkTakesUpAtIt() {
        List<byte[]> recording = forkedRecording();
        List<String> tookUp = new ArrayList<>();

        // Its place is of the lost end, which the recording does not hold: it takes up at the fork's record.
        Place lost = new Place(FIRST, FIRST, 0, 9L, 1, 9L, 900L);
        List<Long> fromFork = new ArrayList<>();
        OutputRecordingScan missing = new OutputRecordingScan(FIRST, lost, (place, b, o, l) ->
                fromFork.add(place.recordNumber()), MatchingEventReader.SHORTEST_BODY);
        missing.takeUpAtForks(incarnation -> incarnation == FORKED, (reached, fork, boundary) ->
                tookUp.add(reached.recordNumber() + "@" + fork.recordNumber() + "/" + boundary));
        feed(missing, recording);
        assertThat(fromFork).containsExactly(7L, 8L, 9L);
        assertThat(tookUp).containsExactly("9@7/400");

        // Its place is a record of the window, found: it reads the window's last record, then takes up at the fork.
        Place window = Place.of(FIRST, new UnsafeBuffer(recording.get(4)), 0);
        List<Long> after = new ArrayList<>();
        OutputRecordingScan found = new OutputRecordingScan(FIRST, window, (place, b, o, l) ->
                after.add(place.recordNumber()), MatchingEventReader.SHORTEST_BODY);
        found.takeUpAtForks(incarnation -> incarnation == FORKED, (reached, fork, boundary) -> { });
        feed(found, recording);
        assertThat(after).containsExactly(6L, 7L, 8L, 9L);

        // Another fork listed: this one still stops it.
        OutputRecordingScan other = new OutputRecordingScan(FIRST, lost, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        other.takeUpAtForks(incarnation -> incarnation == 0xC3L, (reached, fork, boundary) -> { });
        assertStops(() -> feed(other, recording), Reason.AHEAD_OF_FORK, "record 9 of incarnation a1");
    }

    @Test
    @DisplayName("a place of another log, or of a part that the recording does not hold, stops the reader")
    void aPlaceOfAnotherLogStopsTheReader() {
        List<byte[]> recording = forkedRecording();
        Place other = new Place(0xC3L, 0xC3L, 0, 2L, 1, 2L, 200L);
        assertStops(() -> new OutputRecordingScan(FIRST, other, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY), Reason.NOT_OF_THIS_LOG,
                "first incarnation c3");

        // The same log, an incarnation that this recording never had, at a number that it holds.
        Place removed = new Place(FIRST, 0xD4L, 0, 8L, 1, 8L, 800L);
        OutputRecordingScan scan = new OutputRecordingScan(FIRST, removed, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        assertStops(() -> feed(scan, recording), Reason.NOT_OF_THIS_LOG, "record 8 of incarnation b2",
                "incarnation d4");

        // The place's own incarnation and number, another record: the two recordings disagree.
        Place disagreeing = new Place(FIRST, FIRST, 0, 77L, 1, 3L, 300L);
        OutputRecordingScan differs = new OutputRecordingScan(FIRST, disagreeing, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        assertStops(() -> feed(differs, recording), Reason.DISAGREES, "command 3", "command 77");
    }

    @Test
    @DisplayName("a reader behind the recording's first record stops (R8), and one past its end waits")
    void aReaderBehindTheRecordingStops() {
        List<byte[]> recording = new ArrayList<>();
        OutputStream stream = stream(FIRST);
        write(stream, new ArrayList<>(), 1, 4);
        write(stream, recording, 5, 3); // a recording that starts at record 5

        Place early = new Place(FIRST, FIRST, 0, 2L, 1, 2L, 200L);
        OutputRecordingScan behind = new OutputRecordingScan(FIRST, early, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        // T-0524 (ADR 063, section 1, rule 5): the error says how far.
        assertStops(() -> feed(behind, recording), Reason.BEHIND, "needs record 3", "starts at record 5",
                "2 records between are no longer kept");

        // The place is the record just before the recording's first: the reader gets the recording whole.
        Place justBefore = new Place(FIRST, FIRST, 0, 4L, 1, 4L, 400L);
        List<Long> fromFirst = new ArrayList<>();
        OutputRecordingScan adjoining = new OutputRecordingScan(FIRST, justBefore, (place, b, o, l) ->
                fromFirst.add(place.recordNumber()), MatchingEventReader.SHORTEST_BODY);
        feed(adjoining, recording);
        assertThat(fromFirst).containsExactly(5L, 6L, 7L);
        Place otherLine = new Place(FIRST, 0xD4L, 0, 4L, 1, 4L, 400L);
        OutputRecordingScan unrelated = new OutputRecordingScan(FIRST, otherLine, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        assertStops(() -> feed(unrelated, recording), Reason.NOT_OF_THIS_LOG, "starts at record 5");

        Place ahead = new Place(FIRST, FIRST, 0, 9L, 1, 9L, 900L);
        OutputRecordingScan waiting = new OutputRecordingScan(FIRST, ahead, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        feed(waiting, recording);
        assertThat(waiting.seeking()).as("this member's recording may be behind").isTrue();
        assertThat(waiting.delivered()).isZero();
    }

    @Test
    @DisplayName("a record out of order, of another line of incarnations, or not a record stops the reader")
    void aBrokenRecordingStopsTheReader() {
        List<byte[]> recording = new ArrayList<>();
        write(stream(FIRST), recording, 1, 4);

        OutputRecordingScan gap = new OutputRecordingScan(FIRST, null, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        feed(gap, recording.subList(0, 2));
        assertStops(() -> feed(gap, recording.subList(3, 4)), Reason.BROKEN, "record 4", "after record 2");

        List<byte[]> otherLine = new ArrayList<>();
        OutputStream other = stream(0xE5L);
        write(other, new ArrayList<>(), 1, 2);
        write(other, otherLine, 3, 1);
        OutputRecordingScan line = new OutputRecordingScan(FIRST, null, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        feed(line, recording.subList(0, 2));
        assertStops(() -> feed(line, otherLine), Reason.BROKEN, "incarnation e5");

        // A fork's record whose parent is not the incarnation before it.
        OutputStream forking = stream(0xE5L);
        write(forking, new ArrayList<>(), 1, 2);
        forking.incarnation(FORKED);
        forking.beginEntry(3L, 300L);
        forking.incarnationChanged(0xF6L, 3L, 300L, 200L);
        OutputRecordingScan parent = new OutputRecordingScan(FIRST, null, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        feed(parent, recording.subList(0, 2));
        assertStops(() -> feed(parent, List.of(copy(forking, 3L))), Reason.BROKEN, "incarnation b2");

        byte[] otherFormat = recording.get(2).clone();
        new UnsafeBuffer(otherFormat).putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.OUT_EVENT);
        OutputRecordingScan format = new OutputRecordingScan(FIRST, null, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        feed(format, recording.subList(0, 2));
        assertStops(() -> feed(format, List.of(otherFormat)), Reason.BROKEN, "not an output record of format");
        // T-0543: nor is a record of format 2, the release before.
        byte[] formatBefore = recording.get(2).clone();
        new UnsafeBuffer(formatBefore).putInt(ClusterProtocol.OUT_KIND_OFFSET, 2 << 24 | ClusterProtocol.OUT_REFRESHED);
        OutputRecordingScan before = new OutputRecordingScan(FIRST, null, (place, b, o, l) -> { },
                MatchingEventReader.SHORTEST_BODY);
        feed(before, recording.subList(0, 2));
        assertStops(() -> feed(before, List.of(formatBefore)), Reason.BROKEN, "not an output record of format");
        assertStops(() -> feed(format, List.of(new byte[8])), Reason.BROKEN, "8 bytes");
    }

    private static void assertStops(final Runnable reading, final Reason reason, final String... messages) {
        assertThatThrownBy(reading::run).isInstanceOfSatisfying(OutputRecordingException.class,
                e -> assertThat(e.reason()).isEqualTo(reason)).hasMessageContainingAll(messages);
    }

    private static void feed(final OutputRecordingScan scan, final List<byte[]> records) {
        for (final byte[] record : records) {
            scan.onRecord(new UnsafeBuffer(record), 0, record.length);
        }
    }

    private static OutputStream stream(final long incarnation) {
        OutputStream stream = new OutputStream(64, new MatchingEventWriter());
        stream.shard(0);
        stream.incarnation(incarnation);
        return stream;
    }

    private static void write(final OutputStream stream, final List<byte[]> records, final long from,
            final int count) {
        for (long number = from; number < from + count; number++) {
            stream.beginEntry(number, number * 100L);
            stream.refreshed(number);
            records.add(copy(stream, number));
        }
    }

    private static byte[] copy(final OutputStream stream, final long number) {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = stream.read(number, buffer);
        byte[] record = new byte[length];
        buffer.getBytes(0, record);
        return record;
    }
}
