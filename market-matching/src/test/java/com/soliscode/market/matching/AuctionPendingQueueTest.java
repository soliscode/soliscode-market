/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// F-035 / TT-1 — `AuctionPendingQueue` unit tests (two-partition design).
class AuctionPendingQueueTest {

    private static OrderEntry entry(final long id) {
        return new OrderEntry().orderId(id).quantity(10).price(0L);
    }

    @Test
    @DisplayName("should add to opening partition when add opening called")
    void shouldAddToOpeningPartitionWhenAddOpeningCalled() {
        AuctionPendingQueue q = new AuctionPendingQueue(16);
        q.addOpening(1L, entry(1L));
        q.addOpening(2L, entry(2L));
        assertThat(q.sizeOpening()).isEqualTo(2);
        assertThat(q.sizeClosing()).isEqualTo(0);
        assertThat(q.size()).isEqualTo(2);
        assertThat(q.contains(1L)).isTrue();
        assertThat(q.contains(2L)).isTrue();
    }

    @Test
    @DisplayName("should add to closing partition when add closing called")
    void shouldAddToClosingPartitionWhenAddClosingCalled() {
        AuctionPendingQueue q = new AuctionPendingQueue(16);
        q.addClosing(10L, entry(10L));
        q.addClosing(11L, entry(11L));
        assertThat(q.sizeClosing()).isEqualTo(2);
        assertThat(q.sizeOpening()).isEqualTo(0);
    }

    @Test
    @DisplayName("should drain opening only when drain opening called")
    void shouldDrainOpeningOnlyWhenDrainOpeningCalled() {
        AuctionPendingQueue q = new AuctionPendingQueue(16);
        q.addOpening(1L, entry(1L));
        q.addOpening(2L, entry(2L));
        q.addClosing(10L, entry(10L));

        List<Long> drained = new ArrayList<>();
        Consumer<OrderEntry> sink = e -> drained.add(e.orderId());
        q.drainOpening(sink);

        assertThat(drained).containsExactly(1L, 2L);
        assertThat(q.sizeOpening()).isZero();
        assertThat(q.sizeClosing()).isEqualTo(1); // closing untouched
    }

    @Test
    @DisplayName("should drain closing only when drain closing called")
    void shouldDrainClosingOnlyWhenDrainClosingCalled() {
        AuctionPendingQueue q = new AuctionPendingQueue(16);
        q.addOpening(1L, entry(1L));
        q.addClosing(10L, entry(10L));
        q.addClosing(11L, entry(11L));

        List<Long> drained = new ArrayList<>();
        q.drainClosing(e -> drained.add(e.orderId()));

        assertThat(drained).containsExactly(10L, 11L);
        assertThat(q.sizeClosing()).isZero();
        assertThat(q.sizeOpening()).isEqualTo(1);
    }

    @Test
    @DisplayName("should drain in fifo order when multiple entries added")
    void shouldDrainInFifoOrderWhenMultipleEntriesAdded() {
        AuctionPendingQueue q = new AuctionPendingQueue(16);
        for (long id = 1; id <= 5; id++) {
            q.addOpening(id, entry(id));
        }
        List<Long> drained = new ArrayList<>();
        q.drainOpening(e -> drained.add(e.orderId()));
        assertThat(drained).containsExactly(1L, 2L, 3L, 4L, 5L);
    }

    @Test
    @DisplayName("should skip tombstones when drain after remove")
    void shouldSkipTombstonesWhenDrainAfterRemove() {
        AuctionPendingQueue q = new AuctionPendingQueue(16);
        q.addOpening(1L, entry(1L));
        q.addOpening(2L, entry(2L));
        q.addOpening(3L, entry(3L));

        OrderEntry removed = Objects.requireNonNull(q.remove(2L));
        assertThat(removed.orderId()).isEqualTo(2L);
        assertThat(q.sizeOpening()).isEqualTo(2);
        assertThat(q.contains(2L)).isFalse();

        List<Long> drained = new ArrayList<>();
        q.drainOpening(e -> drained.add(e.orderId()));
        assertThat(drained).containsExactly(1L, 3L);
    }

    @Test
    @DisplayName("should compact list when tombstone ratio exceeds half")
    void shouldCompactListWhenTombstoneRatioExceedsHalf() {
        AuctionPendingQueue q = new AuctionPendingQueue(16);
        for (long id = 1; id <= 5; id++) {
            q.addOpening(id, entry(id));
        }
        // Remove 3 of 5 → tombstone count (3) > liveSize (2) / 2 = 1 → compaction
        q.remove(1L);
        q.remove(2L);
        q.remove(3L);
        assertThat(q.sizeOpening()).isEqualTo(2);

        // After compaction, drain should still produce 4, 5 in FIFO order
        List<Long> drained = new ArrayList<>();
        q.drainOpening(e -> drained.add(e.orderId()));
        assertThat(drained).containsExactly(4L, 5L);
    }

    @Test
    @DisplayName("should return null when remove missing entry")
    void shouldReturnNullWhenRemoveMissingEntry() {
        AuctionPendingQueue q = new AuctionPendingQueue(16);
        q.addOpening(1L, entry(1L));
        assertThat(q.remove(999L)).isNull();
        assertThat(q.sizeOpening()).isEqualTo(1);
    }

    @Test
    @DisplayName("should clear all partitions when clear called")
    void shouldClearAllPartitionsWhenClearCalled() {
        AuctionPendingQueue q = new AuctionPendingQueue(16);
        q.addOpening(1L, entry(1L));
        q.addClosing(10L, entry(10L));
        q.clear();
        assertThat(q.size()).isZero();
        assertThat(q.sizeOpening()).isZero();
        assertThat(q.sizeClosing()).isZero();
        assertThat(q.contains(1L)).isFalse();
        assertThat(q.contains(10L)).isFalse();
    }

    @Test
    @DisplayName("should pre allocate backing maps when constructed with capacity")
    void shouldPreAllocateBackingMapsWhenConstructedWithCapacity() {
        // Sanity: large capacity should not throw and should accept many adds
        AuctionPendingQueue q = new AuctionPendingQueue(4096);
        for (long id = 1; id <= 100; id++) {
            q.addOpening(id, entry(id));
        }
        assertThat(q.sizeOpening()).isEqualTo(100);
    }

    @Test
    @DisplayName("should invoke sink exactly once per live entry during drain")
    void shouldInvokeSinkExactlyOncePerLiveEntryDuringDrain() {
        // Structural alloc-discipline check: count sink invocations equals
        // the live count at drain time.
        AuctionPendingQueue q = new AuctionPendingQueue(16);
        q.addOpening(1L, entry(1L));
        q.addOpening(2L, entry(2L));
        q.addOpening(3L, entry(3L));
        q.remove(2L);

        int[] count = new int[1];
        q.drainOpening(e -> count[0]++);
        assertThat(count[0]).isEqualTo(2);
    }
}
