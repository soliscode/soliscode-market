/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0533 (ADR 041, "The service never waits") — the output stream's side of the recording: it
/// gives record `n` to the recording only when `n` is the next one that the recording needs, never
/// waits, gives the publication back when its ring is overrun, and takes a publication only when
/// the recording's last record is one that this log made.
@Tag("unit")
class OutputStreamRecordingTest {

    private static final String CHANNEL = "aeron:ipc?term-length=64k";
    private static final int STREAM = 4200;
    private static final long INCARNATION = 0xA1L;

    @TempDir
    private Path dir;
    private MediaDriver driver;
    private Aeron aeron;
    private ExclusivePublication publication;

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(dir.resolve("driver").toString())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        publication = aeron.addExclusivePublication(CHANNEL, STREAM);
    }

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
    }

    @Test
    @DisplayName("records go to the recording in order, each once, and an offer that fails is made again")
    void recordsGoToTheRecordingInOrder() {
        OutputStream stream = stream(16);
        RecordingHandover handover = stream.handover();
        handover.offer(publication, 1L, null, 0, 0);
        write(stream, 1, 3); // the publication is taken at record 1
        assertThat(handover.state()).isEqualTo(RecordingHandover.SERVICE);
        assertThat(stream.doWork()).as("no subscriber yet: the offer fails, and nothing waits").isZero();
        assertThat(handover.stalledOffers()).isPositive();

        try (Subscription subscription = aeron.addSubscription(CHANNEL, STREAM)) {
            awaitConnected();
            stream.doWork(); // the three records owed, from the ring
            write(stream, 4, 2);
            stream.doWork();
            assertThat(numbers(subscription, 5)).containsExactly(1L, 2L, 3L, 4L, 5L);
            assertThat(handover.recordedThrough()).isEqualTo(5L);
            assertThat(handover.offeredPosition()).isEqualTo(publication.position());
        }
    }

    @Test
    @DisplayName("when the ring is about to lose the record the recording needs, the publication is given back")
    void anOverrunRingGivesThePublicationBack() {
        OutputStream stream = stream(8);
        RecordingHandover handover = stream.handover();
        handover.offer(publication, 1L, null, 0, 0);
        write(stream, 1, 8); // no subscriber: nothing is recorded, and the ring is full
        assertThat(handover.state()).isEqualTo(RecordingHandover.SERVICE);

        write(stream, 9, 1); // record 1 would be lost

        assertThat(handover.state()).isEqualTo(RecordingHandover.RECORDER);
        assertThat(handover.returnedNext()).isEqualTo(1L);
        write(stream, 10, 4); // nothing more goes to the recording, and nothing waits
        assertThat(stream.doWork()).isZero();
        assertThat(publication.position()).isZero();
    }

    @Test
    @DisplayName("the recorder asks the publication back, and the service gives it back between entries")
    void thePublicationIsGivenBackWhenAsked() {
        OutputStream stream = stream(16);
        RecordingHandover handover = stream.handover();
        try (Subscription subscription = aeron.addSubscription(CHANNEL, STREAM)) {
            awaitConnected();
            handover.offer(publication, 1L, null, 0, 0);
            write(stream, 1, 2);
            assertThat(stream.doWork()).as("the two records, from the ring").isEqualTo(2);
            assertThat(handover.askBack()).as("the service still has it").isFalse();
            stream.doWork();
            assertThat(handover.state()).isEqualTo(RecordingHandover.RECORDER);
            assertThat(handover.returnedNext()).isEqualTo(3L);
            assertThat(handover.askBack()).isTrue();
            assertThat(numbers(subscription, 2)).containsExactly(1L, 2L);
        }
    }

    @Test
    @DisplayName("an offer is taken back by the recorder before the service answers")
    void anOfferIsTakenBack() {
        OutputStream stream = stream(16);
        RecordingHandover handover = stream.handover();
        handover.offer(publication, 5L, null, 0, 0); // the service has not made record 4 yet: the offer stands
        write(stream, 1, 2);
        assertThat(handover.state()).isEqualTo(RecordingHandover.OFFERED);
        assertThat(handover.askBack()).isTrue();
        assertThat(handover.state()).isEqualTo(RecordingHandover.RECORDER);
    }

    @Test
    @DisplayName("the recording's last record is compared with the service's before the publication is taken")
    void theLastRecordIsCompared() {
        OutputStream twin = stream(16);
        write(twin, 1, 4);
        UnsafeBuffer last = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = twin.read(3L, last);

        OutputStream same = stream(16);
        same.handover().offer(publication, 4L, last, 0, length);
        write(same, 1, 2);
        assertThat(same.handover().state()).as("record 3 is not made yet").isEqualTo(RecordingHandover.OFFERED);
        write(same, 3, 1);
        assertThat(same.handover().state()).as("record 3 is the recorded one").isEqualTo(RecordingHandover.SERVICE);

        OutputStream other = stream(16);
        other.handover().offer(publication, 4L, last, 0, length);
        other.beginEntry(1L, 100L);
        other.refreshed(1L);
        other.refreshed(2L);
        other.beginEntry(2L, 999L); // record 3 belongs to another entry than the recorded one
        other.refreshed(3L);
        assertThat(other.handover().state()).isEqualTo(RecordingHandover.REFUSED);
        assertThat(other.handover().refusal()).contains("number 3").contains("not the one that this log makes");
        assertThat(other.handover().askBack()).as("a refused recording stays refused").isTrue();
        assertThat(other.handover().state()).isEqualTo(RecordingHandover.REFUSED);
    }

    @Test
    @DisplayName("a last record that the ring no longer holds is left to the filler")
    void aLastRecordOutsideTheRingIsDeclined() {
        OutputStream twin = stream(16);
        write(twin, 1, 4);
        UnsafeBuffer last = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = twin.read(2L, last);

        OutputStream stream = stream(4);
        write(stream, 1, 8); // the ring holds records 5 to 8
        stream.handover().offer(publication, 3L, last, 0, length);
        stream.doWork();
        assertThat(stream.handover().state()).isEqualTo(RecordingHandover.DECLINED);
        stream.handover().declineSeen();
        assertThat(stream.handover().state()).isEqualTo(RecordingHandover.RECORDER);

        // Known to be this log's (the filler wrote it), but the next record is gone from the ring too.
        stream.handover().offer(publication, 3L, null, 0, 0);
        stream.doWork();
        assertThat(stream.handover().state()).isEqualTo(RecordingHandover.DECLINED);
    }

    @Test
    @DisplayName("a recording that ends with the end of a lost log is refused by the fork record's number")
    void theEndOfALostLogIsRefused() {
        OutputStream lost = stream(16);
        write(lost, 1, 6); // the lost log made records 1 to 6 in incarnation A1
        UnsafeBuffer last = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = lost.read(6L, last);

        OutputStream restored = stream(16);
        restored.forks(incarnation -> incarnation == INCARNATION ? 4L : -1L); // the log forked at record 4
        write(restored, 1, 3);
        restored.incarnation(0xB2L);
        restored.incarnationChanged(INCARNATION, 4L, 400L, 300L);
        restored.handover().offer(publication, 7L, last, 0, length); // a recorder that was slow to open
        restored.doWork();

        assertThat(restored.handover().state()).isEqualTo(RecordingHandover.REFUSED);
        assertThat(restored.handover().refusal()).contains("record 6").contains("forked from that incarnation at "
                + "record 4").contains("the end of a log that was lost");

        // The same when the fork is applied while the offer stands.
        OutputStream waiting = stream(16);
        long[] fork = {-1L};
        waiting.forks(incarnation -> incarnation == INCARNATION ? fork[0] : -1L);
        write(waiting, 1, 3);
        waiting.handover().offer(publication, 7L, last, 0, length);
        waiting.doWork();
        assertThat(waiting.handover().state()).as("records 4 to 6 are not made yet")
                .isEqualTo(RecordingHandover.OFFERED);
        fork[0] = 4L;
        waiting.incarnation(0xB2L);
        waiting.incarnationChanged(INCARNATION, 4L, 400L, 300L);
        assertThat(waiting.handover().state()).isEqualTo(RecordingHandover.REFUSED);

        // A record written between the restore and the fork is numbered below the fork's: not refused.
        OutputStream window = stream(16);
        window.forks(incarnation -> incarnation == INCARNATION ? 7L : -1L);
        write(window, 1, 6);
        window.handover().offer(publication, 7L, last, 0, length);
        window.incarnation(0xB2L);
        window.incarnationChanged(INCARNATION, 7L, 700L, 300L);
        assertThat(window.handover().state()).isEqualTo(RecordingHandover.SERVICE);
    }

    @Test
    @DisplayName("a recording that ends at the snapshot's record is taken at once; one ending inside an entry is not")
    void aRecordingThatEndsAtTheSnapshotIsTaken() {
        OutputStream before = stream(16);
        before.beginEntry(1L, 100L);
        before.refreshed(1L);
        before.beginEntry(2L, 200L);
        before.refreshed(2L);
        before.refreshed(3L); // one entry, two records, one log position
        UnsafeBuffer whole = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int wholeLength = before.read(3L, whole);
        UnsafeBuffer partial = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int partialLength = before.read(2L, partial);

        OutputStream restarted = restored(3L, 200L);
        restarted.handover().offer(publication, 4L, whole, 0, wholeLength);
        restarted.doWork();
        assertThat(restarted.handover().state()).isEqualTo(RecordingHandover.SERVICE);

        OutputStream inside = restored(3L, 200L); // the recording ends at record 2, inside the entry
        inside.handover().offer(publication, 3L, partial, 0, partialLength);
        inside.doWork();
        assertThat(inside.handover().state()).as("left to the filler, which makes record 3")
                .isEqualTo(RecordingHandover.DECLINED);

        OutputStream elsewhere = restored(3L, 250L); // the snapshot's last output is at another position
        elsewhere.handover().offer(publication, 4L, whole, 0, wholeLength);
        elsewhere.doWork();
        assertThat(elsewhere.handover().state()).isEqualTo(RecordingHandover.DECLINED);

        OutputStream fromTheLog = stream(16); // no snapshot: nothing to compare the record with
        write(fromTheLog, 1, 40);
        fromTheLog.handover().offer(publication, 4L, whole, 0, wholeLength);
        fromTheLog.doWork();
        assertThat(fromTheLog.handover().state()).isEqualTo(RecordingHandover.DECLINED);
    }

    @Test
    @DisplayName("the filler's stream compares the record before the gap, and writes only the records of the gap")
    void theFillersStreamComparesAndWrites() {
        OutputStream twin = stream(16);
        write(twin, 1, 4);
        UnsafeBuffer last = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = twin.read(3L, last);

        List<Long> written = new ArrayList<>();
        OutputStream filler = stream(16);
        filler.fill((number, buffer, offset, recordLength) -> written.add(number), 4L, last, length);
        write(filler, 1, 6);
        assertThat(written).containsExactly(4L, 5L, 6L);
        assertThat(filler.doWork()).as("a filler's stream takes no publication").isZero();

        OutputStream wrong = stream(16);
        wrong.fill((number, buffer, offset, recordLength) -> written.add(-number), 4L, last, length);
        wrong.beginEntry(1L, 100L);
        wrong.refreshed(1L);
        wrong.refreshed(2L);
        assertThatThrownBy(() -> wrong.refreshed(77L)) // record 3 with another body
                .isInstanceOf(RecordingRefusedException.class).hasMessageContaining("number 3")
                .hasMessageContaining("not the one that this log makes");
        assertThat(written).as("nothing of the gap was written").containsExactly(4L, 5L, 6L);
    }

    @Test
    @DisplayName("T-0543: a replay refused for the ring publishes nothing, and one that the ring holds is published")
    void aRefusedReplayPublishesNothing() {
        OutputStream stream = stream(8);
        stream.leader(true);
        stream.publication(publication);
        try (Subscription subscription = aeron.addSubscription(CHANNEL, STREAM)) {
            awaitConnected();
            write(stream, 1, 20);
            assertThat(numbers(subscription, 20)).as("the stream itself").hasSize(20);

            assertThat(stream.replay(5, 20)).as("the ring holds 13 to 20").isEqualTo(13L);
            assertThat(stream.doWork()).as("nothing is published for a refused request").isZero();
            assertThat(subscription.poll((buffer, offset, length, header) -> { }, 16)).isZero();

            assertThat(stream.replay(13, Long.MAX_VALUE)).isZero();
            assertThat(stream.doWork()).isEqualTo(8);
            assertThat(numbers(subscription, 8)).containsExactly(13L, 14L, 15L, 16L, 17L, 18L, 19L, 20L);

            // A refused request does not narrow or widen one in progress.
            assertThat(stream.replay(15, 16)).isZero();
            assertThat(stream.replay(2, 20)).isEqualTo(13L);
            assertThat(stream.doWork()).isEqualTo(2);
            assertThat(numbers(subscription, 2)).containsExactly(15L, 16L);
        }
    }

    private static OutputStream stream(final int capacity) {
        OutputStream stream = new OutputStream(capacity, new MatchingEventWriter());
        stream.shard(0);
        stream.incarnation(INCARNATION);
        return stream;
    }

    /// A stream as a service that starts from a snapshot has it.
    private static OutputStream restored(final long recordNumber, final long lastOutputPosition) {
        OutputStream stream = stream(16);
        stream.restoreEventNumber(recordNumber);
        stream.restoreLastOutputPosition(lastOutputPosition);
        stream.snapshotRestored();
        return stream;
    }

    /// Writes `count` records, numbered from `from`, each the one record of its entry.
    private static void write(final OutputStream stream, final long from, final int count) {
        for (long number = from; number < from + count; number++) {
            stream.beginEntry(number, number * 100L);
            stream.refreshed(number);
        }
    }

    private void awaitConnected() {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!publication.isConnected()) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private static List<Long> numbers(final Subscription subscription, final int count) {
        List<Long> numbers = new ArrayList<>();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (numbers.size() < count && System.nanoTime() < deadline) {
            subscription.poll((buffer, offset, length, header) ->
                    numbers.add(buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET)), 16);
        }
        return numbers;
    }
}
