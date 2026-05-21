package com.soliscode.market.matching;

import java.util.Objects;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests for `DormantEntryPool`: claim/release lifecycle, exhaustion, field reset.
@Tag("unit")
class DormantEntryPoolTest {

    @Test
    void should_claimEntry_when_poolHasCapacity() {
        DormantEntryPool pool = new DormantEntryPool(10);
        DormantEntry entry = pool.claim();
        assertThat(entry).isNotNull();
        assertThat(pool.available()).isEqualTo(9);
    }

    @Test
    void should_returnNull_when_poolExhausted() {
        DormantEntryPool pool = new DormantEntryPool(2);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    void should_resetFields_when_claimed() {
        DormantEntryPool pool = new DormantEntryPool(1);
        DormantEntry entry = Objects.requireNonNull(pool.claim());
        entry.orderId = 42L;
        entry.pegType = 3;
        entry.side = 1;
        entry.dormancyReason = DormantEntry.CROSSING_PREVENTION;
        entry.subArraySlot = 5;
        pool.release(entry);

        DormantEntry reclaimed = Objects.requireNonNull(pool.claim());
        assertThat(reclaimed.orderId).isEqualTo(0L);
        assertThat(reclaimed.pegType).isEqualTo((byte) 0);
        assertThat(reclaimed.side).isEqualTo((byte) 0);
        assertThat(reclaimed.dormancyReason).isEqualTo((byte) 0);
        assertThat(reclaimed.subArraySlot).isEqualTo(-1);
    }

    @Test
    void should_releaseAndReclaim() {
        DormantEntryPool pool = new DormantEntryPool(1);
        DormantEntry entry = Objects.requireNonNull(pool.claim());
        assertThat(pool.available()).isEqualTo(0);
        pool.release(entry);
        assertThat(pool.available()).isEqualTo(1);
        assertThat(pool.claim()).isNotNull();
    }

    @Test
    void should_rejectNonPositiveCapacity() {
        assertThatThrownBy(() -> new DormantEntryPool(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void should_reportCorrectCapacity() {
        DormantEntryPool pool = new DormantEntryPool(64);
        assertThat(pool.capacity()).isEqualTo(64);
        assertThat(pool.available()).isEqualTo(64);
    }

    @Test
    void should_supportFullCapacityCycling() {
        int capacity = 20;
        DormantEntryPool pool = new DormantEntryPool(capacity);
        DormantEntry[] entries = new DormantEntry[capacity];

        for (int cycle = 0; cycle < 50; cycle++) {
            for (int i = 0; i < capacity; i++) {
                entries[i] = Objects.requireNonNull(pool.claim());
                assertThat(entries[i]).isNotNull();
            }
            assertThat(pool.available()).isEqualTo(0);
            for (int i = capacity - 1; i >= 0; i--) {
                pool.release(entries[i]);
            }
            assertThat(pool.available()).isEqualTo(capacity);
        }
    }
}
