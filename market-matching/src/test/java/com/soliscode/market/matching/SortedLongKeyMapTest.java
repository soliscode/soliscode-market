package com.soliscode.market.matching;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.SortedLongKeyMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests for `SortedLongKeyMap`: allocation-free sorted map used by OrderBook and StopList.
@Tag("unit")
class SortedLongKeyMapTest {

    @Test
    void should_insertInSortedOrder_when_keysInsertedInRandomOrder() {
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
    void should_findByBinarySearch_when_lookupExistingKey() {
        SortedLongKeyMap<Integer> map = new SortedLongKeyMap<>(128);
        for (int i = 0; i < 100; i++) {
            map.put(i * 10L, i);
        }
        // Lookup middle key
        assertThat(map.get(500L)).isEqualTo(50);
    }

    @Test
    void should_returnNull_when_keyAbsent() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(10L, "ten");
        assertThat(map.get(20L)).isNull();
    }

    @Test
    void should_shiftEntriesDown_when_keyRemoved() {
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
    void should_returnFirstKey_when_mapNonEmpty() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(3L, "c");
        map.put(1L, "a");
        map.put(2L, "b");
        assertThat(map.firstKey()).isEqualTo(1L);
    }

    @Test
    void should_returnLastKey_when_mapNonEmpty() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(3L, "c");
        map.put(1L, "a");
        map.put(2L, "b");
        assertThat(map.lastKey()).isEqualTo(3L);
    }

    @Test
    void should_notAllocate_when_iteratingWithPrimitiveIndex() {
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
    void should_throwIllegalState_when_capacityExceeded() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(3);
        map.put(1L, "a");
        map.put(2L, "b");
        map.put(3L, "c");
        assertThatThrownBy(() -> map.put(4L, "d"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void should_replaceExistingValue_when_sameKeyInserted() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(1L, "old");
        String old = map.put(1L, "new");
        assertThat(old).isEqualTo("old");
        assertThat(map.get(1L)).isEqualTo("new");
        assertThat(map.size()).isEqualTo(1);
    }

    @Test
    void should_beEmpty_afterConstruction() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        assertThat(map.isEmpty()).isTrue();
        assertThat(map.size()).isEqualTo(0);
    }

    @Test
    void should_containKey_when_inserted() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(42L, "val");
        assertThat(map.containsKey(42L)).isTrue();
        assertThat(map.containsKey(99L)).isFalse();
    }

    @Test
    void should_clearAll_when_clearCalled() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(1L, "a");
        map.put(2L, "b");
        map.clear();
        assertThat(map.isEmpty()).isTrue();
        assertThat(map.size()).isEqualTo(0);
    }

    @Test
    void should_returnNullOnRemove_when_keyAbsent() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        assertThat(map.remove(99L)).isNull();
    }

    // Feature 001: additional SortedLongKeyMap tests

    @Test
    void should_reportIsFull_when_capacityReached() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(3);
        assertThat(map.isFull()).isFalse();
        map.put(1L, "a");
        map.put(2L, "b");
        map.put(3L, "c");
        assertThat(map.isFull()).isTrue();
    }

    @Test
    void should_notBeFull_afterRemoval() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(3);
        map.put(1L, "a");
        map.put(2L, "b");
        map.put(3L, "c");
        assertThat(map.isFull()).isTrue();
        map.remove(2L);
        assertThat(map.isFull()).isFalse();
    }

    @Test
    void should_handleMinimumCapacity_when_capacityIsOne() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(1);
        map.put(42L, "val");
        assertThat(map.isFull()).isTrue();
        assertThat(map.get(42L)).isEqualTo("val");
        assertThat(map.firstKey()).isEqualTo(42L);
    }

    @Test
    void should_preserveSortOrderAfterRemoval_when_firstKeyRemoved() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(10L, "a");
        map.put(20L, "b");
        map.put(30L, "c");
        map.remove(10L);
        assertThat(map.firstKey()).isEqualTo(20L);
    }

    @Test
    void should_preserveSortOrderAfterRemoval_when_lastKeyRemoved() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(10L, "a");
        map.put(20L, "b");
        map.put(30L, "c");
        map.remove(30L);
        assertThat(map.lastKey()).isEqualTo(20L);
    }

    @Test
    void should_handleInvertedKeyPattern_when_usedForBidSide() {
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
    void should_supportLargeKeyRange_when_longMaxValueEdgeUsed() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(4);
        map.put(Long.MAX_VALUE - 1, "near-max");
        map.put(Long.MAX_VALUE, "max");
        map.put(0L, "zero");

        assertThat(map.firstKey()).isEqualTo(0L);
        assertThat(map.lastKey()).isEqualTo(Long.MAX_VALUE);
        assertThat(map.size()).isEqualTo(3);
    }

    @Test
    void should_returnSizeZero_when_singleEntryRemovedAfterInsert() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        map.put(1L, "val");
        map.remove(1L);
        assertThat(map.size()).isEqualTo(0);
        assertThat(map.isEmpty()).isTrue();
    }

    @Test
    void should_throwIllegalStateOnFirstKey_when_mapEmpty() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        assertThatThrownBy(map::firstKey).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void should_throwIllegalStateOnLastKey_when_mapEmpty() {
        SortedLongKeyMap<String> map = new SortedLongKeyMap<>(16);
        assertThatThrownBy(map::lastKey).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void should_forEachIterateInOrder() {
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
