/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.SortedLongKeyMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests for `SortedLongKeyMap`: allocation-free sorted map used by OrderBook and StopList.
@Tag("unit")
class SortedLongKeyMapTest {

    @Test
    @DisplayName("should insert in sorted order when keys inserted in random order")
    void shouldInsertInSortedOrderWhenKeysInsertedInRandomOrder() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(50L, "fifty");
        map.put(10L, "ten");
        map.put(30L, "thirty");
        map.put(20L, "twenty");
        map.put(40L, "forty");

        // Iteration should produce ascending key order
        assertThat(map.keyAt(0)).isEqualTo(10L);
        assertThat(map.keyAt(1)).isEqualTo(20L);
        assertThat(map.keyAt(2)).isEqualTo(30L);
        assertThat(map.keyAt(3)).isEqualTo(40L);
        assertThat(map.keyAt(4)).isEqualTo(50L);
    }

    @Test
    @DisplayName("should find by binary search when lookup existing key")
    void shouldFindByBinarySearchWhenLookupExistingKey() {
        SortedLongKeyMap<Integer> map = new SortedLongKeyMap<>(128);
        for (int i = 0; i < 100; i++) {
            map.put(i * 10L, i);
        }
        // Lookup middle key
        assertThat(map.get(500L)).isEqualTo(50);
    }

    @Test
    @DisplayName("should return null when key absent")
    void shouldReturnNullWhenKeyAbsent() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(10L, "ten");
        assertThat(map.get(20L)).isNull();
    }

    @Test
    @DisplayName("should shift entries down when key removed")
    void shouldShiftEntriesDownWhenKeyRemoved() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(1L, "A");
        map.put(2L, "B");
        map.put(3L, "C");

        map.remove(2L);

        assertThat(map.size()).isEqualTo(2);
        assertThat(map.get(1L)).isEqualTo("A");
        assertThat(map.get(3L)).isEqualTo("C");
        assertThat(map.get(2L)).isNull();
    }

    @Test
    @DisplayName("should return first key when map non empty")
    void shouldReturnFirstKeyWhenMapNonEmpty() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(3L, "c");
        map.put(1L, "a");
        map.put(2L, "b");
        assertThat(map.firstKey()).isEqualTo(1L);
    }

    @Test
    @DisplayName("should return last key when map non empty")
    void shouldReturnLastKeyWhenMapNonEmpty() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(3L, "c");
        map.put(1L, "a");
        map.put(2L, "b");
        assertThat(map.lastKey()).isEqualTo(3L);
    }

    @Test
    @DisplayName("should not allocate when iterating with primitive index")
    void shouldNotAllocateWhenIteratingWithPrimitiveIndex() {
        SortedLongKeyMap<Long> map = new SortedLongKeyMap<>(512);
        for (int i = 0; i < 500; i++) {
            map.put(i, (long) i);
        }
        // Index-based iteration: no Iterator object created
        long sum = 0;
        for (int i = 0; i < map.size(); i++) {
            sum += map.keyAt(i);
            assertThat(map.valueAt(i)).isEqualTo((long) i);
        }
        assertThat(sum).isEqualTo(500L * 499L / 2);
    }

    @Test
    @DisplayName("should throw illegal state when capacity exceeded")
    void shouldThrowIllegalStateWhenCapacityExceeded() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(3);
        map.put(1L, "a");
        map.put(2L, "b");
        map.put(3L, "c");
        assertThatThrownBy(() -> map.put(4L, "d"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("should replace existing value when same key inserted")
    void shouldReplaceExistingValueWhenSameKeyInserted() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(1L, "old");
        String old = map.put(1L, "new");
        assertThat(old).isEqualTo("old");
        assertThat(map.get(1L)).isEqualTo("new");
        assertThat(map.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("should be empty after construction")
    void shouldBeEmptyAfterConstruction() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        assertThat(map.isEmpty()).isTrue();
        assertThat(map.size()).isEqualTo(0);
    }

    @Test
    @DisplayName("should contain key when inserted")
    void shouldContainKeyWhenInserted() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(42L, "val");
        assertThat(map.containsKey(42L)).isTrue();
        assertThat(map.containsKey(99L)).isFalse();
    }

    @Test
    @DisplayName("should clear all when clear called")
    void shouldClearAllWhenClearCalled() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(1L, "a");
        map.put(2L, "b");
        map.clear();
        assertThat(map.isEmpty()).isTrue();
        assertThat(map.size()).isEqualTo(0);
    }

    @Test
    @DisplayName("should return null on remove when key absent")
    void shouldReturnNullOnRemoveWhenKeyAbsent() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        assertThat(map.remove(99L)).isNull();
    }

    // Feature 001: additional SortedLongKeyMap tests

    @Test
    @DisplayName("should report is full when capacity reached")
    void shouldReportIsFullWhenCapacityReached() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(3);
        assertThat(map.isFull()).isFalse();
        map.put(1L, "a");
        map.put(2L, "b");
        map.put(3L, "c");
        assertThat(map.isFull()).isTrue();
    }

    @Test
    @DisplayName("should not be full after removal")
    void shouldNotBeFullAfterRemoval() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(3);
        map.put(1L, "a");
        map.put(2L, "b");
        map.put(3L, "c");
        assertThat(map.isFull()).isTrue();
        map.remove(2L);
        assertThat(map.isFull()).isFalse();
    }

    @Test
    @DisplayName("should handle minimum capacity when capacity is one")
    void shouldHandleMinimumCapacityWhenCapacityIsOne() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(1);
        map.put(42L, "val");
        assertThat(map.isFull()).isTrue();
        assertThat(map.get(42L)).isEqualTo("val");
        assertThat(map.firstKey()).isEqualTo(42L);
    }

    @Test
    @DisplayName("should preserve sort order after removal when first key removed")
    void shouldPreserveSortOrderAfterRemovalWhenFirstKeyRemoved() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(10L, "a");
        map.put(20L, "b");
        map.put(30L, "c");
        map.remove(10L);
        assertThat(map.firstKey()).isEqualTo(20L);
    }

    @Test
    @DisplayName("should preserve sort order after removal when last key removed")
    void shouldPreserveSortOrderAfterRemovalWhenLastKeyRemoved() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(10L, "a");
        map.put(20L, "b");
        map.put(30L, "c");
        map.remove(30L);
        assertThat(map.lastKey()).isEqualTo(20L);
    }

    @Test
    @DisplayName("should handle inverted key pattern when used for bid side")
    void shouldHandleInvertedKeyPatternWhenUsedForBidSide() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        // Bid side: key = Long.MAX_VALUE - price
        map.put(Long.MAX_VALUE - 100L, "bid-100");
        map.put(Long.MAX_VALUE - 101L, "bid-101");
        map.put(Long.MAX_VALUE - 99L, "bid-99");

        // Best bid (highest price) has lowest key, so firstKey should be for price 101
        long firstKey = map.firstKey();
        long bestBidPrice = Long.MAX_VALUE - firstKey;
        assertThat(bestBidPrice).isEqualTo(101L);
    }

    @Test
    @DisplayName("should support large key range when long max value edge used")
    void shouldSupportLargeKeyRangeWhenLongMaxValueEdgeUsed() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(4);
        map.put(Long.MAX_VALUE - 1, "near-max");
        map.put(Long.MAX_VALUE, "max");
        map.put(0L, "zero");

        assertThat(map.firstKey()).isEqualTo(0L);
        assertThat(map.lastKey()).isEqualTo(Long.MAX_VALUE);
        assertThat(map.size()).isEqualTo(3);
    }

    @Test
    @DisplayName("should return size zero when single entry removed after insert")
    void shouldReturnSizeZeroWhenSingleEntryRemovedAfterInsert() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(1L, "val");
        map.remove(1L);
        assertThat(map.size()).isEqualTo(0);
        assertThat(map.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("should throw illegal state on first key when map empty")
    void shouldThrowIllegalStateOnFirstKeyWhenMapEmpty() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        assertThatThrownBy(map::firstKey).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("should throw illegal state on last key when map empty")
    void shouldThrowIllegalStateOnLastKeyWhenMapEmpty() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        assertThatThrownBy(map::lastKey).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("should for each iterate in order")
    void shouldForEachIterateInOrder() {
        SortedLongKeyMap<Integer> map = new SortedLongKeyMap<>(16);
        map.put(30L, 3);
        map.put(10L, 1);
        map.put(20L, 2);

        long[] keys = new long[3];
        int[] idx = {0};
        map.forEach((k, v) -> {
            keys[idx[0]++] = k;
        });
        assertThat(keys).containsExactly(10L, 20L, 30L);
    }
}
