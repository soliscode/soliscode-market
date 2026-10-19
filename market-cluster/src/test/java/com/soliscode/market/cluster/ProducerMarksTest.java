package com.soliscode.market.cluster;

import org.junit.jupiter.api.Test;

import com.soliscode.market.matching.SnapshotBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 041 item 4 — a producer's requests are applied once each, strictly in order.
class ProducerMarksTest {

    private final ProducerMarks marks = new ProducerMarks();

    @Test
    void requestsInOrder_areNew_andAResendIsADuplicate() {
        assertThat(marks.admit(1, 1, 1)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(1, 1, 2)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(1, 1, 2)).isEqualTo(ProducerMarks.Verdict.DUPLICATE);
        assertThat(marks.admit(1, 1, 1)).isEqualTo(ProducerMarks.Verdict.DUPLICATE);
        assertThat(marks.mark(1)).isEqualTo(2);
    }

    @Test
    void aRequestThatSkipsAhead_isAGap_andChangesNothing() {
        marks.admit(1, 1, 1);
        assertThat(marks.admit(1, 1, 3)).isEqualTo(ProducerMarks.Verdict.GAP);
        assertThat(marks.mark(1)).isEqualTo(1);
        assertThat(marks.admit(1, 1, 2)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(1, 1, 3)).isEqualTo(ProducerMarks.Verdict.NEW);
    }

    @Test
    void aNewProducer_startsAtOne() {
        assertThat(marks.admit(7, 1, 5)).isEqualTo(ProducerMarks.Verdict.GAP);
        assertThat(marks.admit(7, 1, 1)).isEqualTo(ProducerMarks.Verdict.NEW);
    }

    @Test
    void aNewEpoch_startsAgainAtOne_andTheOldEpochIsStale() {
        marks.admit(1, 1, 1);
        marks.admit(1, 1, 2);
        assertThat(marks.admit(1, 2, 2)).isEqualTo(ProducerMarks.Verdict.GAP);
        assertThat(marks.admit(1, 2, 1)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(1, 1, 3)).isEqualTo(ProducerMarks.Verdict.STALE_EPOCH);
        assertThat(marks.mark(1)).isEqualTo(1);
    }

    @Test
    void producersAreIndependent() {
        marks.admit(1, 1, 1);
        assertThat(marks.admit(2, 1, 1)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.admit(1, 1, 2)).isEqualTo(ProducerMarks.Verdict.NEW);
        assertThat(marks.mark(2)).isEqualTo(1);
        assertThat(marks.mark(3)).isZero();
    }

    @Test
    void theMarks_surviveASnapshot() {
        marks.admit(3, 1, 1);
        marks.admit(1, 2, 1);
        marks.admit(1, 2, 2);
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(false);
        marks.write(out);
        byte[] bytes = out.toByteArray();

        ProducerMarks restored = new ProducerMarks();
        restored.read(SnapshotBuffer.forReading(bytes, 0, bytes.length));

        assertThat(restored.mark(1)).isEqualTo(2);
        assertThat(restored.mark(3)).isEqualTo(1);
        assertThat(restored.admit(1, 2, 2)).isEqualTo(ProducerMarks.Verdict.DUPLICATE);
        assertThat(restored.admit(1, 1, 9)).isEqualTo(ProducerMarks.Verdict.STALE_EPOCH);
        assertThat(restored.admit(1, 2, 3)).isEqualTo(ProducerMarks.Verdict.NEW);
        SnapshotBuffer again = SnapshotBuffer.forWriting().reset(false);
        marks.write(again);
        assertThat(again.toByteArray()).as("written in producer order, so the same marks give the same bytes")
                .isEqualTo(bytes);
    }
}
