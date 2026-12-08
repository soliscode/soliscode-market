/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0543 (ADR 056, sections 1, 2 and 4) — what a reader of a shard's output does with the records
/// and answers that this task adds: it passes a session's, an alive entry's and a suspended end's
/// record by, gives a fence record to its own handler, stops asking for a record that the leader
/// refused to send again, and looks for a fork's record before it looks at a record's number.
///
/// The records are made by an [OutputStream], as a member makes them, and published by the test.
@Tag("unit")
class OutputStreamReaderTest {

    private static final String CHANNEL = "aeron:ipc?term-length=64k";
    private static final int STREAM = 4210;
    private static final long FIRST = 0xA1L;
    private static final long KNOWN = 0xB2L;
    private static final long RESTORED = 0xC3L;
    /// Longer than the reader's interval between two requests for the same record.
    private static final long QUIET_NANOS = 30_000_000L;

    @TempDir
    private Path dir;
    private MediaDriver driver;
    private Aeron aeron;
    private ExclusivePublication publication;
    private final List<Long> events = new ArrayList<>();
    private final List<long[]> requests = new ArrayList<>();
    private OutputStreamReader<MatchingEvent> reader;

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(dir.resolve("driver").toString())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        publication = aeron.addExclusivePublication(CHANNEL, STREAM);
        reader = new OutputStreamReader<>(aeron, CHANNEL, STREAM, new MatchingEventReader(), (number, command,
                event) -> events.add(number),
                (from, to) -> requests.add(new long[] {from, to}));
        await(publication::isConnected);
    }

    @AfterEach
    void stop() {
        reader.close();
        aeron.close();
        driver.close();
    }

    @Test
    @DisplayName("a session's, an alive entry's and a suspended end's record give no event, and a fence its handler's")
    void theNewRecordsGiveNoEvent() {
        List<String> fences = new ArrayList<>();
        List<Long> other = new ArrayList<>();
        reader.onFence((number, producer, epoch) -> fences.add(number + ":" + producer + ":" + epoch));
        reader.onMigration((number, subtype, instrumentId, buffer, offset, length) -> other.add(number));
        reader.onMarketData(new OutputStreamReader.MarketDataHandler() {
            @Override
            public void onMarketData(final long recordNumber, final long marketDataNumber, final DirectBuffer buffer,
                    final int offset, final int length) {
                other.add(recordNumber);
            }

            @Override
            public void onRefreshed(final long recordNumber, final long token) {
                other.add(recordNumber);
            }
        });
        OutputStream stream = stream(FIRST, 0L);
        stream.beginEntry(1L, 100L);
        stream.send(event(1));
        stream.beginEntry(2L, 200L);
        stream.fence(7, 42);
        stream.beginEntry(3L, 300L);
        stream.headerOnly(ClusterProtocol.OUT_SESSION);
        stream.beginEntry(4L, 400L);
        stream.headerOnly(ClusterProtocol.OUT_ALIVE);
        stream.beginEntry(5L, 500L);
        stream.headerOnly(ClusterProtocol.OUT_SUSPENDED_END);
        stream.beginEntry(6L, 600L);
        stream.send(event(2));

        publish(stream, 1, 6);
        await(() -> reader.lastEventNumber() == 6L);

        assertThat(events).as("the two events, and nothing for the four records between").containsExactly(1L, 6L);
        assertThat(fences).as("the fence record: its number, its producer, the epoch").containsExactly("2:7:42");
        assertThat(other).as("none is taken for a move's or a market-data record").isEmpty();
        assertThat(reader.otherVersions()).isZero();
        assertThat(reader.gaps()).as("each has its number in the stream").isZero();
    }

    @Test
    @DisplayName("a reader with no fence handler passes the fence record by")
    void aReaderWithNoFenceHandlerPassesTheFenceRecordBy() {
        OutputStream stream = stream(FIRST, 0L);
        stream.beginEntry(1L, 100L);
        stream.fence(7, 42);
        stream.beginEntry(2L, 200L);
        stream.send(event(1));

        publish(stream, 1, 2);
        await(() -> reader.lastEventNumber() == 2L);

        assertThat(events).containsExactly(2L);
    }

    @Test
    @DisplayName("a record that the leader refused to send again is not asked for again, until the reader is past it")
    void aRefusedRecordIsNotAskedForAgain() {
        OutputStream stream = stream(FIRST, 0L);
        for (long number = 1; number <= 12; number++) {
            stream.beginEntry(number, number * 100L);
            stream.send(event(number));
        }
        publish(stream, 1, 2);
        await(() -> reader.lastEventNumber() == 2L);
        assertThat(reader.refusedFrom()).isZero();

        // Records 3 and 4 are lost: the reader holds 5 and asks for the hole.
        publish(stream, 5, 5);
        await(() -> asked(3L) >= 1);
        reader.replayRefused(3L, 9L);
        assertThat(reader.refusedFrom()).as("the hole that the leader cannot fill").isEqualTo(3L);
        assertThat(reader.replayRefusals()).isEqualTo(1L);
        int askedBefore = asked(3L);

        // That leader is not asked again: not for more records behind the hole, nor on a quiet
        // stream with records announced.
        publish(stream, 6, 7);
        reader.expect(12L);
        quiet();
        assertThat(asked(3L)).as("requests for record 3 after the refusal").isEqualTo(askedBefore);
        assertThat(reader.lastEventNumber()).as("it reads no further").isEqualTo(2L);
        assertThat(reader.refusedFrom()).isEqualTo(3L);

        // A new leader's ring may hold it: that one is asked, once.
        reader.onNewLeader();
        assertThat(asked(3L)).as("the new leader is asked for record 3").isEqualTo(askedBefore + 1);
        assertThat(reader.refusedFrom()).as("no refusal of this leader yet").isZero();
        // It refuses too: the reader stops asking again.
        reader.replayRefused(3L, 9L);
        assertThat(reader.replayRefusals()).as("the second refusal is counted").isEqualTo(2L);
        assertThat(reader.refusedFrom()).isEqualTo(3L);
        int askedOfSecond = asked(3L);
        quiet();
        assertThat(asked(3L)).as("requests for record 3 after the second leader's refusal").isEqualTo(askedOfSecond);
        assertThat(reader.lastEventNumber()).isEqualTo(2L);

        // The hole is filled after all (another leader had it): the refusal is over.
        publish(stream, 3, 4);
        await(() -> reader.lastEventNumber() == 7L);
        assertThat(reader.refusedFrom()).as("past the hole").isZero();
        assertThat(events).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);

        // A later hole is asked for as before.
        publish(stream, 10, 10);
        await(() -> asked(8L) >= 1);
        // And a refusal of a record that is not the next one needed stops nothing.
        reader.replayRefused(1L, 9L);
        assertThat(reader.refusedFrom()).isZero();
        int askedForEight = asked(8L);
        await(() -> {
            reader.poll(16);
            reader.onNewLeader();
            return asked(8L) > askedForEight;
        });
        publish(stream, 8, 9);
        await(() -> reader.lastEventNumber() == 10L);
    }

    @Test
    @DisplayName("a replay of records from before the fork that made the known incarnation is not a restore")
    void aReplayOfPreForkRecordsIsNotARestore() {
        List<Long> restores = new ArrayList<>();
        reader.watchIncarnation(() -> KNOWN, restores::add);
        // The log was forked once, at record 5, to the incarnation that the consumer knows. The
        // reader starts after that: it has never seen a record of the parent incarnation.
        reader.startAtFirstRecordReceived();
        OutputStream first = stream(FIRST, 0L);
        write(first, 1, 4);
        OutputStream known = stream(KNOWN, 4L);
        fork(known, FIRST, 5L);
        write(known, 6, 3);
        publish(known, 6, 8);
        await(() -> reader.lastEventNumber() == 8L);
        assertThat(events).containsExactly(6L, 7L, 8L);

        // Another consumer asks the leader for the stream from its start: the parent's records, and
        // the fork that made the known incarnation, are published again, below this reader's place.
        publish(first, 1, 4);
        publish(known, 5, 6);
        await(() -> reader.duplicates() == 6L);
        assertThat(restores).as("ordinary records of another incarnation, and a fork to the known one").isEmpty();
        assertThat(events).containsExactly(6L, 7L, 8L);

        // An ordinary record of an incarnation that the reader has never heard of is none either:
        // only a fork's record says that the log was forked.
        OutputStream other = stream(RESTORED, 8L);
        write(other, 9, 1);
        publish(other, 9, 9);
        await(() -> reader.lastEventNumber() == 9L);
        assertThat(restores).isEmpty();
    }

    @Test
    @DisplayName("a fork's record from the known incarnation is reported, at or below the reader's place too")
    void aForkFromTheKnownIncarnationIsReportedBeforeItsNumberIsLookedAt() {
        List<Long> restores = new ArrayList<>();
        reader.watchIncarnation(() -> KNOWN, restores::add);
        OutputStream known = stream(KNOWN, 0L);
        write(known, 1, 6);
        publish(known, 1, 6);
        await(() -> reader.lastEventNumber() == 6L);
        assertThat(restores).isEmpty();

        // The log was restored to record 2 and forked: the fork's record is number 3, below the
        // reader's place. The reader drops it as a repeat; it is reported first.
        OutputStream restored = stream(RESTORED, 2L);
        fork(restored, KNOWN, 3L);
        write(restored, 4, 4);
        publish(restored, 3, 3);
        await(() -> reader.duplicates() == 1L);
        assertThat(restores).as("reported, though its number is below the reader's place").containsExactly(RESTORED);
        assertThat(events).as("and nothing is delivered for it").hasSize(6);

        // The restored log's ordinary records are not reported again: the fork's record said it.
        publish(restored, 4, 7);
        await(() -> reader.lastEventNumber() == 7L);
        assertThat(restores).containsExactly(RESTORED);

        // The same fork's record published again is reported again: the consumer's known incarnation
        // has not changed. One at the reader's next number is reported too, and read past.
        publish(restored, 3, 3);
        await(() -> reader.duplicates() == 5L);
        assertThat(restores).containsExactly(RESTORED, RESTORED);
        OutputStream again = stream(0xD4L, 7L);
        fork(again, KNOWN, 8L);
        write(again, 9, 1);
        publish(again, 8, 9);
        await(() -> reader.lastEventNumber() == 9L);
        assertThat(restores).containsExactly(RESTORED, RESTORED, 0xD4L);
        assertThat(events).as("a fork's record is no event").containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 9L);
    }

    @Test
    @DisplayName("a consumer that knows no incarnation yet is told of no fork, and then only of one from its own")
    void aConsumerThatKnowsNoIncarnationIsToldOfNone() {
        long[] knownNow = {0L};
        List<Long> restores = new ArrayList<>();
        reader.watchIncarnation(() -> knownNow[0], restores::add);
        OutputStream first = stream(FIRST, 0L);
        write(first, 1, 2);
        publish(first, 1, 2);
        OutputStream known = stream(KNOWN, 2L);
        fork(known, FIRST, 3L);
        write(known, 4, 1);
        publish(known, 3, 4);
        await(() -> reader.lastEventNumber() == 4L);
        assertThat(restores).as("it knows none: a fork is not from the one it knows").isEmpty();

        // It learns the incarnation that the log is in: the fork that made it is still none.
        knownNow[0] = KNOWN;
        publish(known, 3, 3);
        await(() -> reader.duplicates() == 1L);
        assertThat(restores).as("a fork to the known incarnation, from its parent").isEmpty();
        // A fork from another incarnation than the known one (the abandoned end's, say) is none.
        OutputStream elsewhere = stream(0xE5L, 4L);
        fork(elsewhere, FIRST, 5L);
        publish(elsewhere, 5, 5);
        await(() -> reader.lastEventNumber() == 5L);
        assertThat(restores).isEmpty();
        // A fork from the known one is.
        OutputStream restored = stream(RESTORED, 5L);
        fork(restored, KNOWN, 6L);
        publish(restored, 6, 6);
        await(() -> reader.lastEventNumber() == 6L);
        assertThat(restores).containsExactly(RESTORED);
    }

    @Test
    @DisplayName("T-0513: a reader that waits for its start delivers nothing and asks for nothing, but hears a fence")
    void aReaderThatWaitsForItsStartDeliversNothing() {
        List<String> fences = new ArrayList<>();
        reader.onFence((number, producer, epoch) -> fences.add(number + ":" + producer + ":" + epoch));
        reader.waitForStart();
        OutputStream stream = stream(FIRST, 0L);
        write(stream, 1, 3);
        stream.beginEntry(4L, 400L);
        stream.fence(7, 42);
        write(stream, 5, 4);

        publish(stream, 1, 5);
        reader.expect(5L);
        quiet();

        assertThat(reader.waitingForStart()).isTrue();
        assertThat(reader.startedAfter()).as("no start is made yet").isEqualTo(-1L);
        assertThat(events).as("nothing is delivered before the start").isEmpty();
        assertThat(requests).as("and nothing is asked for").isEmpty();
        assertThat(fences).as("a fence record is still given to its handler").containsExactly("4:7:42");

        // It starts after record 4, its fence: the leader is asked for what follows, and nothing
        // at or before the fence is delivered, though it arrives again.
        reader.startAfter(4L);
        reader.poll(16);
        assertThat(reader.waitingForStart()).isFalse();
        assertThat(reader.startedAfter()).isEqualTo(4L);
        assertThat(asked(5L)).as("the records after the fence are asked for").isEqualTo(1);
        publish(stream, 3, 8);
        await(() -> reader.lastEventNumber() == 8L);

        assertThat(events).containsExactly(5L, 6L, 7L, 8L);
    }

    @Test
    @DisplayName("T-0513: a reader that starts again at the next record takes that one first, whatever its number")
    void aReaderStartsAgainAtTheNextRecord() {
        OutputStream stream = stream(FIRST, 0L);
        write(stream, 1, 12);
        publish(stream, 1, 2);
        await(() -> reader.lastEventNumber() == 2L);
        reader.expect(6L);

        reader.startAtNextRecord();
        assertThat(reader.startedAfter()).as("not known until a record arrives").isEqualTo(-1L);
        requests.clear();
        quiet();
        assertThat(requests).as("what the leader announced before is not asked for").isEmpty();

        publish(stream, 9, 10);
        await(() -> reader.lastEventNumber() == 10L);

        assertThat(reader.startedAfter()).as("everything after record 8 is delivered").isEqualTo(8L);
        assertThat(events).containsExactly(1L, 2L, 9L, 10L);
        assertThat(reader.gaps()).as("the records between are not a gap").isZero();
    }

    @Test
    @DisplayName("T-0513: a start after a record drops what was held out of order before it")
    void aStartDropsWhatWasHeld() {
        OutputStream stream = stream(FIRST, 0L);
        write(stream, 1, 12);
        publish(stream, 1, 1);
        await(() -> reader.lastEventNumber() == 1L);
        publish(stream, 4, 5);
        await(() -> asked(2L) >= 1);

        reader.startAfter(9L);
        publish(stream, 10, 11);
        await(() -> reader.lastEventNumber() == 11L);

        assertThat(events).as("records 4 and 5, held behind the hole, are not delivered").containsExactly(1L, 10L, 11L);
        assertThat(reader.startedAfter()).isEqualTo(9L);
    }

    @Test
    @DisplayName("T-0513: a start after a negative record is refused")
    void aStartAfterANegativeRecordIsRefused() {
        assertThatThrownBy(() -> reader.startAfter(-1L)).isInstanceOf(IllegalArgumentException.class);
    }

    /// Writes a fork's record, as the stream's next one: the stream is of the new incarnation.
    private static void fork(final OutputStream stream, final long parent, final long number) {
        stream.beginEntry(number, number * 100L);
        stream.incarnationChanged(parent, number, number * 100L, (number - 1) * 100L);
        assertThat(stream.eventNumber()).isEqualTo(number);
    }

    /// How often the reader has asked for a replay that starts at a record.
    private int asked(final long from) {
        return (int) requests.stream().filter(request -> request[0] == from).count();
    }

    /// Polls the reader for longer than its interval between two requests for the same record.
    private void quiet() {
        long until = System.nanoTime() + QUIET_NANOS;
        while (System.nanoTime() < until) {
            reader.poll(16);
        }
    }

    private void await(final BooleanSupplier condition) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out").isLessThan(deadline);
            if (reader != null) {
                reader.poll(16);
            }
        }
    }

    /// Publishes records `from` to `to` of a stream that holds them.
    private void publish(final OutputStream stream, final long from, final long to) {
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        for (long number = from; number <= to; number++) {
            int length = stream.read(number, record);
            await(() -> publication.offer(record, 0, length) > 0);
        }
    }

    /// A stream of an incarnation whose next record is the one after `last`.
    private static OutputStream stream(final long incarnation, final long last) {
        OutputStream stream = new OutputStream(64, new MatchingEventWriter());
        stream.shard(0);
        stream.incarnation(incarnation);
        stream.restoreEventNumber(last);
        return stream;
    }

    /// Writes `count` events, numbered from `from`, each the one record of its entry.
    private static void write(final OutputStream stream, final long from, final int count) {
        for (long number = from; number < from + count; number++) {
            stream.beginEntry(number, number * 100L);
            stream.send(event(number));
        }
    }

    private static MutableMatchingEvent event(final long orderId) {
        MutableMatchingEvent event = new MutableMatchingEvent();
        event.eventType(1);
        event.orderId(orderId);
        event.clOrdId("");
        return event;
    }
}
