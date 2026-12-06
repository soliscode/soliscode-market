/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.matching.SnapshotBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR 041 item 4 — a producer's requests are applied once each, strictly in order.
@Tag("unit")
class ProducerMarksTest {

    private final ProducerMarks marks = new ProducerMarks();

    @Test
    @DisplayName("requests in order are new and a resend is a duplicate")
    void requestsInOrderAreNewAndAResendIsADuplicate() {
        int epoch = marks.open(1, 0L);
        assertThat(marks.admit(1, epoch, 1)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(1, epoch, 2)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(1, epoch, 2)).isEqualTo(ProducerMarks.Verdict.DUPLICATE);
        assertThat(marks.admit(1, epoch, 1)).isEqualTo(ProducerMarks.Verdict.DUPLICATE);
        assertThat(marks.mark(1)).isEqualTo(2);
    }

    @Test
    @DisplayName("a request that skips ahead is a gap and changes nothing")
    void aRequestThatSkipsAheadIsAGapAndChangesNothing() {
        int epoch = marks.open(1, 0L);
        marks.admit(1, epoch, 1);
        assertThat(marks.admit(1, epoch, 3)).isEqualTo(ProducerMarks.Verdict.GAP);
        assertThat(marks.mark(1)).isEqualTo(1);
        assertThat(marks.admit(1, epoch, 2)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(1, epoch, 3)).isEqualTo(ProducerMarks.Verdict.NEW);
    }

    @Test
    @DisplayName("T-0543: a producer that never opened an epoch is stale, whatever epoch and number it sends")
    void aProducerThatNeverOpenedAnEpochIsStale() {
        assertThat(marks.admit(7, 1, 1)).isEqualTo(ProducerMarks.Verdict.STALE_EPOCH);
        assertThat(marks.admit(7, 0, 1)).isEqualTo(ProducerMarks.Verdict.STALE_EPOCH);
        assertThat(marks.mark(7)).as("and it leaves no mark").isZero();
        int epoch = marks.open(7, 0L);
        assertThat(marks.admit(7, epoch, 5)).as("an opened epoch starts at one").isEqualTo(ProducerMarks.Verdict.GAP);
        assertThat(marks.admit(7, epoch, 1)).isEqualTo(ProducerMarks.Verdict.NEW);
    }

    @Test
    @DisplayName("T-0543: a new epoch starts again at one, and every other epoch is stale: older, and never given")
    void aNewEpochStartsAgainAtOneAndEveryOtherEpochIsStale() {
        int first = marks.open(1, 0L);
        marks.admit(1, first, 1);
        marks.admit(1, first, 2);
        int second = marks.open(1, 0L);
        assertThat(marks.mark(1)).as("the mark starts again").isZero();
        assertThat(marks.admit(1, second, 2)).isEqualTo(ProducerMarks.Verdict.GAP);
        assertThat(marks.admit(1, second, 1)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(1, first, 3)).as("the epoch it left").isEqualTo(ProducerMarks.Verdict.STALE_EPOCH);
        assertThat(marks.admit(1, second + 1, 1)).as("an epoch above the one given: the log never gave it")
                .isEqualTo(ProducerMarks.Verdict.STALE_EPOCH);
        assertThat(marks.mark(1)).isEqualTo(1);
    }

    @Test
    @DisplayName("T-0543: two openings in one log second get different epochs, the later the higher")
    void twoOpeningsInOneSecondGetDifferentEpochs() {
        int first = marks.open(1, 5_000L);
        int second = marks.open(1, 5_000L);
        int third = marks.open(1, 5_000L);
        assertThat(first).as("at least the log's seconds").isEqualTo(5_000);
        assertThat(second).isEqualTo(5_001);
        assertThat(third).isEqualTo(5_002);
    }

    @Test
    @DisplayName("T-0543: a log time that goes back, or is before the origin, still gives a higher epoch each time")
    void aLogTimeThatGoesBackStillGivesAHigherEpoch() {
        int first = marks.open(1, 5_000L);
        int back = marks.open(1, 4_000L);
        int negative = marks.open(1, -1_767_225_600L);
        int ahead = marks.open(1, 9_000L);
        assertThat(back).isEqualTo(first + 1);
        assertThat(negative).isEqualTo(first + 2);
        assertThat(ahead).as("and the log's seconds once they are ahead again").isEqualTo(9_000);
        assertThat(marks.open(2, -5L)).as("an epoch is at least 1").isEqualTo(1);
        assertThat(marks.open(3, 0L)).isEqualTo(1);
    }

    @Test
    @DisplayName("T-0543: each producer has its own epochs")
    void eachProducerHasItsOwnEpochs() {
        assertThat(marks.open(1, 100L)).isEqualTo(100);
        assertThat(marks.open(1, 100L)).isEqualTo(101);
        assertThat(marks.open(2, 100L)).as("another producer in the same second").isEqualTo(100);
        assertThat(marks.admit(1, 101, 1)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(2, 101, 1)).as("the other producer's epoch is not this one's")
                .isEqualTo(ProducerMarks.Verdict.STALE_EPOCH);
    }

    @Test
    @DisplayName("T-0543: past the last epoch that fits an int none is given")
    void pastTheLastEpochNoneIsGiven() {
        assertThat(marks.canOpen(1)).as("a producer that has opened none").isTrue();
        assertThat(marks.open(1, Integer.MAX_VALUE - 1L)).isEqualTo(Integer.MAX_VALUE - 1);
        assertThat(marks.canOpen(1)).as("one epoch is left").isTrue();
        assertThat(marks.open(1, Integer.MAX_VALUE + 10L)).isEqualTo(Integer.MAX_VALUE);
        assertThat(marks.canOpen(1)).as("it has the last epoch that an int holds").isFalse();
        assertThat(marks.canOpen(2)).as("another producer is not held by it").isTrue();
        assertThat(marks.admit(1, Integer.MAX_VALUE, 1)).as("its requests in the last epoch are still taken")
                .isEqualTo(ProducerMarks.Verdict.NEW);
        assertThatThrownBy(() -> marks.open(1, 0L)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("producer 1");
    }

    @Test
    void producersAreIndependent() {
        int one = marks.open(1, 0L);
        int two = marks.open(2, 0L);
        marks.admit(1, one, 1);
        assertThat(marks.admit(2, two, 1)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(1, one, 2)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.mark(2)).isEqualTo(1);
        assertThat(marks.mark(3)).isZero();
    }

    @Test
    @DisplayName("the marks survive a snapshot, with the epochs that were given")
    void theMarksSurviveASnapshot() {
        int three = marks.open(3, 0L);
        marks.admit(3, three, 1);
        int old = marks.open(1, 700L);
        int given = marks.open(1, 700L);
        marks.admit(1, given, 1);
        marks.admit(1, given, 2);
        marks.open(5, 900L); // opened, and nothing sent yet
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(false);
        marks.write(out);
        byte[] bytes = out.toByteArray();

        ProducerMarks restored = new ProducerMarks();
        restored.read(SnapshotBuffer.forReading(bytes, 0, bytes.length));

        assertThat(restored.mark(1)).isEqualTo(2);
        assertThat(restored.mark(3)).isEqualTo(1);
        assertThat(restored.admit(1, given, 2)).isEqualTo(ProducerMarks.Verdict.DUPLICATE);
        assertThat(restored.admit(1, old, 9)).isEqualTo(ProducerMarks.Verdict.STALE_EPOCH);
        assertThat(restored.admit(1, given, 3)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(restored.admit(5, 900, 1)).as("an epoch with no request yet came back too")
                .isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(restored.open(1, 0L)).as("the next epoch is above the one in the snapshot").isEqualTo(given + 1);
        SnapshotBuffer again = SnapshotBuffer.forWriting().reset(false);
        marks.write(again);
        assertThat(again.toByteArray()).as("written in producer order, so the same marks give the same bytes")
                .isEqualTo(bytes);
    }

    @Test
    @DisplayName("T-0588: an open under a lower lease token is refused and changes nothing; it survives a snapshot")
    void anOpenUnderALowerLeaseTokenIsRefused() {
        int first = marks.open(4094, 0L, 7L);
        marks.admit(4094, first, 1);

        assertThat(marks.refuses(4094, 6L)).isTrue();
        assertThat(marks.open(4094, 0L, 6L)).as("refused").isZero();
        assertThat(marks.epoch(4094)).as("the epoch is unchanged").isEqualTo(first);
        assertThat(marks.mark(4094)).as("and the mark").isEqualTo(1);
        assertThat(marks.refuses(4094, 7L)).as("an equal token is the same holder's").isFalse();
        assertThat(marks.refuses(1, 0L)).as("a producer with no lease").isFalse();

        int later = marks.open(4094, 0L, 12L);
        assertThat(later).isGreaterThan(first);
        assertThat(marks.leaseToken(4094)).isEqualTo(12L);

        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(false);
        marks.write(out);
        byte[] bytes = out.toByteArray();
        ProducerMarks restored = new ProducerMarks();
        restored.read(SnapshotBuffer.forReading(bytes, 0, bytes.length));
        assertThat(restored.leaseToken(4094)).isEqualTo(12L);
        assertThat(restored.refuses(4094, 11L)).isTrue();
    }
}
