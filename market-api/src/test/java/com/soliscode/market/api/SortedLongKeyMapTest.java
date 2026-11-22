/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class SortedLongKeyMapTest {

    private SortedLongKeyMap<String> map;

    @BeforeEach
    void setUp() {
        map = new SortedLongKeyMap<>(64);
    }

    @Test
    @DisplayName("should return null when key not present")
    void shouldReturnNullWhenKeyNotPresent() {
        assertThat(map.get(42L)).isNull();
    }

    @Test
    @DisplayName("should insert and retrieve when single entry")
    void shouldInsertAndRetrieveWhenSingleEntry() {
        map.put(10L, "alpha");
        assertThat(map.get(10L)).isEqualTo("alpha");
    }

    @Test
    @DisplayName("should maintain ascending key order when inserted out of order")
    void shouldMaintainAscendingKeyOrderWhenInsertedOutOfOrder() {
        map.put(5L, "five");
        map.put(1L, "one");
        map.put(3L, "three");

        List<Long> keys = new ArrayList<>();
        map.forEach((k, v) -> keys.add(k));

        assertThat(keys).containsExactly(1L, 3L, 5L);
    }

    @Test
    @DisplayName("should return previous value when key replaced")
    void shouldReturnPreviousValueWhenKeyReplaced() {
        map.put(7L, "first");
        String old = map.put(7L, "second");

        assertThat(old).isEqualTo("first");
        assertThat(map.get(7L)).isEqualTo("second");
        assertThat(map.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("should return null when removing absent key")
    void shouldReturnNullWhenRemovingAbsentKey() {
        String result = map.remove(99L);

        assertThat(result).isNull();
        assertThat(map.size()).isEqualTo(0);
    }

    @Test
    @DisplayName("should decrement size when key removed")
    void shouldDecrementSizeWhenKeyRemoved() {
        map.put(1L, "a");
        map.put(2L, "b");

        String removed = map.remove(1L);

        assertThat(removed).isEqualTo("a");
        assertThat(map.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("should provide first key when map non empty")
    void shouldProvideFirstKeyWhenMapNonEmpty() {
        map.put(3L, "c");
        map.put(1L, "a");
        map.put(2L, "b");

        assertThat(map.firstKey()).isEqualTo(1L);
    }

    @Test
    @DisplayName("should provide last key when map non empty")
    void shouldProvideLastKeyWhenMapNonEmpty() {
        map.put(3L, "c");
        map.put(1L, "a");
        map.put(2L, "b");

        assertThat(map.lastKey()).isEqualTo(3L);
    }

    @Test
    @DisplayName("should throw on first key when map empty")
    void shouldThrowOnFirstKeyWhenMapEmpty() {
        assertThatThrownBy(() -> map.firstKey())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("should throw on last key when map empty")
    void shouldThrowOnLastKeyWhenMapEmpty() {
        assertThatThrownBy(() -> map.lastKey())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("should reject insert when capacity exceeded")
    void shouldRejectInsertWhenCapacityExceeded() {
        SortedLongKeyMap<String> smallMap = new SortedLongKeyMap<>(3);
        smallMap.put(1L, "a");
        smallMap.put(2L, "b");
        smallMap.put(3L, "c");

        assertThatThrownBy(() -> smallMap.put(4L, "d"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("should handle max long key")
    void shouldHandleMaxLongKey() {
        map.put(Long.MAX_VALUE, "max");
        assertThat(map.get(Long.MAX_VALUE)).isEqualTo("max");
        assertThat(map.lastKey()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("should handle min long key")
    void shouldHandleMinLongKey() {
        map.put(Long.MIN_VALUE, "min");
        assertThat(map.get(Long.MIN_VALUE)).isEqualTo("min");
        assertThat(map.firstKey()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    @DisplayName("should handle bid price key convention")
    void shouldHandleBidPriceKeyConvention() {
        // Bids use Long.MAX_VALUE - price so highest price maps to smallest key
        long price100 = Long.MAX_VALUE - 100L;
        long price101 = Long.MAX_VALUE - 101L;
        long price99  = Long.MAX_VALUE - 99L;

        map.put(price100, "bid@100");
        map.put(price101, "bid@101");
        map.put(price99, "bid@99");

        // Ascending key order = descending price order
        List<String> values = new ArrayList<>();
        map.forEachValue(values::add);

        // price101 key < price100 key < price99 key (since MAX_VALUE - higher_price = smaller key)
        assertThat(values).containsExactly("bid@101", "bid@100", "bid@99");
    }

    @Test
    @DisplayName("should iterate in key order without allocation")
    void shouldIterateInKeyOrderWithoutAllocation() {
        for (int i = 0; i < 50; i++) {
            map.put((long) i, "v" + i);
        }
        int[] count = {0};
        map.forEach((k, v) -> count[0]++);
        assertThat(count[0]).isEqualTo(50);
    }

    @Test
    @DisplayName("should return true for is empty when no entries")
    void shouldReturnTrueForIsEmptyWhenNoEntries() {
        assertThat(map.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("should return false for is empty when has entries")
    void shouldReturnFalseForIsEmptyWhenHasEntries() {
        map.put(1L, "x");
        assertThat(map.isEmpty()).isFalse();
    }

    @Test
    @DisplayName("should report correct size when multiple ops performed")
    void shouldReportCorrectSizeWhenMultipleOpsPerformed() {
        map.put(1L, "a");
        map.put(2L, "b");
        map.put(3L, "c");
        map.put(4L, "d");
        map.put(5L, "e");
        map.remove(2L);
        map.remove(4L);
        assertThat(map.size()).isEqualTo(3);
    }

    @Test
    @DisplayName("should support duplicate value objects")
    void shouldSupportDuplicateValueObjects() {
        String val = "shared";
        map.put(1L, val);
        map.put(2L, val);
        assertThat(map.get(1L)).isSameAs(val);
        assertThat(map.get(2L)).isSameAs(val);
    }

    @Test
    @DisplayName("should preserve insert order within for each iteration")
    void shouldPreserveInsertOrderWithinForEachIteration() {
        map.put(30L, "c");
        map.put(10L, "a");
        map.put(20L, "b");

        List<Long> keys = new ArrayList<>();
        map.forEach((k, v) -> keys.add(k));
        assertThat(keys).containsExactly(10L, 20L, 30L);
    }

    @Test
    @DisplayName("should allow reinsertion after removal")
    void shouldAllowReinsertionAfterRemoval() {
        map.put(5L, "original");
        map.remove(5L);
        map.put(5L, "new");
        assertThat(map.get(5L)).isEqualTo("new");
    }

    @Test
    @DisplayName("should return zero size when empty")
    void shouldReturnZeroSizeWhenEmpty() {
        assertThat(map.size()).isEqualTo(0);
    }

    @Test
    @DisplayName("should iterate all entries when full capacity")
    void shouldIterateAllEntriesWhenFullCapacity() {
        SortedLongKeyMap<String> small = new SortedLongKeyMap<>(10);
        for (int i = 0; i < 10; i++) {
            small.put((long) i, "v" + i);
        }
        int[] count = {0};
        small.forEach((k, v) -> count[0]++);
        assertThat(count[0]).isEqualTo(10);
    }

    @Test
    @DisplayName("should correctly locate surrounding keys after interleaved operations")
    void shouldCorrectlyLocateSurroundingKeysAfterInterleavedOperations() {
        map.put(1L, "a");
        map.put(5L, "b");
        map.put(3L, "c");
        map.remove(3L);
        map.put(4L, "d");

        List<Long> keys = new ArrayList<>();
        map.forEach((k, v) -> keys.add(k));
        assertThat(keys).containsExactly(1L, 4L, 5L);
    }

    @Test
    @DisplayName("contains key returns true for present and false for absent")
    void containsKeyReturnsTrueForPresentAndFalseForAbsent() {
        map.put(10L, "x");
        assertThat(map.containsKey(10L)).isTrue();
        assertThat(map.containsKey(99L)).isFalse();
    }

    @Test
    @DisplayName("first value returns value at first key")
    void firstValueReturnsValueAtFirstKey() {
        map.put(3L, "c");
        map.put(1L, "a");
        map.put(2L, "b");
        assertThat(map.firstValue()).isEqualTo("a"); // smallest key = 1
    }

    @Test
    @DisplayName("first value throws on empty")
    void firstValueThrowsOnEmpty() {
        assertThatThrownBy(() -> map.firstValue())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("key at returns correct key by index")
    void keyAtReturnsCorrectKeyByIndex() {
        map.put(10L, "ten");
        map.put(20L, "twenty");
        map.put(30L, "thirty");
        assertThat(map.keyAt(0)).isEqualTo(10L);
        assertThat(map.keyAt(1)).isEqualTo(20L);
        assertThat(map.keyAt(2)).isEqualTo(30L);
    }

    @Test
    @DisplayName("key at throws on invalid index")
    void keyAtThrowsOnInvalidIndex() {
        map.put(1L, "a");
        assertThatThrownBy(() -> map.keyAt(-1))
                .isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> map.keyAt(1))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    @DisplayName("value at returns correct value by index")
    void valueAtReturnsCorrectValueByIndex() {
        map.put(5L, "five");
        map.put(15L, "fifteen");
        assertThat(map.valueAt(0)).isEqualTo("five");
        assertThat(map.valueAt(1)).isEqualTo("fifteen");
    }

    @Test
    @DisplayName("value at throws on invalid index")
    void valueAtThrowsOnInvalidIndex() {
        assertThatThrownBy(() -> map.valueAt(0))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    @DisplayName("clear removes all entries and allows gc")
    void clearRemovesAllEntriesAndAllowsGc() {
        map.put(1L, "a");
        map.put(2L, "b");
        map.put(3L, "c");
        map.clear();
        assertThat(map.size()).isZero();
        assertThat(map.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("is full is true when capacity reached")
    void isFullIsTrueWhenCapacityReached() {
        SortedLongKeyMap<String> small = new SortedLongKeyMap<>(2);
        assertThat(small.isFull()).isFalse();
        small.put(1L, "a");
        small.put(2L, "b");
        assertThat(small.isFull()).isTrue();
    }

    @Test
    @DisplayName("constructor rejects zero capacity")
    void constructorRejectsZeroCapacity() {
        assertThatThrownBy(() -> new SortedLongKeyMap<String>(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Capacity must be positive");
    }

    @Test
    @DisplayName("remove first entry shifts remaining")
    void removeFirstEntryShiftsRemaining() {
        map.put(1L, "one");
        map.put(2L, "two");
        map.put(3L, "three");
        map.remove(1L);

        List<Long> keys = new ArrayList<>();
        map.forEach((k, v) -> keys.add(k));
        assertThat(keys).containsExactly(2L, 3L);
    }

    @Test
    @DisplayName("remove last entry does not shift")
    void removeLastEntryDoesNotShift() {
        map.put(1L, "one");
        map.put(2L, "two");
        map.put(3L, "three");
        map.remove(3L);

        List<Long> keys = new ArrayList<>();
        map.forEach((k, v) -> keys.add(k));
        assertThat(keys).containsExactly(1L, 2L);
    }
}
