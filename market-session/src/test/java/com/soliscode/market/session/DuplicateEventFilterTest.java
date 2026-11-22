/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("should accept first event")
    void shouldAcceptFirstEvent() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        assertThat(filter.accept(event(1L), 0)).isTrue();
    }

    @Test
    @DisplayName("should reject duplicate seq no")
    void shouldRejectDuplicateSeqNo() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.accept(event(5L), 0);
        assertThat(filter.accept(event(5L), 0)).isFalse();
    }

    @Test
    @DisplayName("should reject lower seq no")
    void shouldRejectLowerSeqNo() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.accept(event(5L), 0);
        assertThat(filter.accept(event(3L), 0)).isFalse();
    }

    @Test
    @DisplayName("should accept higher seq no")
    void shouldAcceptHigherSeqNo() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.accept(event(5L), 0);
        assertThat(filter.accept(event(6L), 0)).isTrue();
    }

    @Test
    @DisplayName("should always accept seq no zero")
    void shouldAlwaysAcceptSeqNoZero() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.accept(event(5L), 0);
        // seqNo=0 always passes (Topology A)
        assertThat(filter.accept(event(0L), 0)).isTrue();
    }

    @Test
    @DisplayName("should track per shard independently")
    void shouldTrackPerShardIndependently() {
        DuplicateEventFilter filter = new DuplicateEventFilter(2);
        filter.accept(event(5L), 0);
        filter.accept(event(10L), 1);

        assertThat(filter.accept(event(5L), 0)).isFalse();
        assertThat(filter.accept(event(6L), 0)).isTrue();
        assertThat(filter.accept(event(10L), 1)).isFalse();
        assertThat(filter.accept(event(11L), 1)).isTrue();
    }

    @Test
    @DisplayName("should prime high water mark")
    void shouldPrimeHighWaterMark() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.primeFromCatchUp(0, 100L);
        assertThat(filter.accept(event(100L), 0)).isFalse();
        assertThat(filter.accept(event(101L), 0)).isTrue();
    }

    @Test
    @DisplayName("should not lower high water on prime")
    void shouldNotLowerHighWaterOnPrime() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        filter.accept(event(50L), 0);
        filter.primeFromCatchUp(0, 30L);
        // High water should still be 50
        assertThat(filter.accept(event(50L), 0)).isFalse();
        assertThat(filter.accept(event(51L), 0)).isTrue();
    }

    @Test
    @DisplayName("should accept consecutive seq nos")
    void shouldAcceptConsecutiveSeqNos() {
        DuplicateEventFilter filter = new DuplicateEventFilter(1);
        for (long i = 1; i <= 100; i++) {
            assertThat(filter.accept(event(i), 0)).isTrue();
        }
    }
}
