package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class DuplicateEventFilterTest {

    private MatchingEvent event(final long seqNo) {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return 1L; }
            @Override public int execType() { return 0; }
            @Override public long fillPrice() { return 0L; }
            @Override public long fillQuantity() { return 0L; }
            @Override public long leavesQuantity() { return 0L; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return seqNo; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return ""; }
        };
    }

    @Test
    void should_acceptFirstEvent() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        assertThat(filter.accept(event(1L), 0)).isTrue();
    }

    @Test
    void should_rejectDuplicateSeqNo() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.accept(event(5L), 0);
        assertThat(filter.accept(event(5L), 0)).isFalse();
    }

    @Test
    void should_rejectLowerSeqNo() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.accept(event(5L), 0);
        assertThat(filter.accept(event(3L), 0)).isFalse();
    }

    @Test
    void should_acceptHigherSeqNo() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.accept(event(5L), 0);
        assertThat(filter.accept(event(6L), 0)).isTrue();
    }

    @Test
    void should_alwaysAcceptSeqNoZero() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.accept(event(5L), 0);
        // seqNo=0 always passes (Topology A)
        assertThat(filter.accept(event(0L), 0)).isTrue();
    }

    @Test
    void should_trackPerShardIndependently() {
        DuplicateEventFilter filter = new DuplicateEventFilter(2);
        filter.accept(event(5L), 0);
        filter.accept(event(10L), 1);

        assertThat(filter.accept(event(5L), 0)).isFalse();
        assertThat(filter.accept(event(6L), 0)).isTrue();
        assertThat(filter.accept(event(10L), 1)).isFalse();
        assertThat(filter.accept(event(11L), 1)).isTrue();
    }

    @Test
    void should_primeHighWaterMark() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.primeFromCatchUp(0, 100L);
        assertThat(filter.accept(event(100L), 0)).isFalse();
        assertThat(filter.accept(event(101L), 0)).isTrue();
    }

    @Test
    void should_notLowerHighWaterOnPrime() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.accept(event(50L), 0);
        filter.primeFromCatchUp(0, 30L);
        // High water should still be 50
        assertThat(filter.accept(event(50L), 0)).isFalse();
        assertThat(filter.accept(event(51L), 0)).isTrue();
    }

    @Test
    void should_acceptConsecutiveSeqNos() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        for (long i = 1; i <= 100; i++) {
            assertThat(filter.accept(event(i), 0)).isTrue();
        }
    }
}
