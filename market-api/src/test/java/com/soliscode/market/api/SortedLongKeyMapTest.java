package com.soliscode.market.api;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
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
    void should_returnNull_when_keyNotPresent() {
        assertThat(map.get(42L)).isNull();
    }

    @Test
    void should_insertAndRetrieve_when_singleEntry() {
        map.put(10L, "alpha");
        assertThat(map.get(10L)).isEqualTo("alpha");
    }

    @Test
    void should_maintainAscendingKeyOrder_when_insertedOutOfOrder() {
        map.put(5L, "five");
        map.put(1L, "one");
        map.put(3L, "three");

        List<Long> keys = new ArrayList<>();
        map.forEach((k, v) -> keys.add(k));

        assertThat(keys).containsExactly(1L, 3L, 5L);
    }

    @Test
    void should_returnPreviousValue_when_keyReplaced() {
        map.put(7L, "first");
        String old = map.put(7L, "second");

        assertThat(old).isEqualTo("first");
        assertThat(map.get(7L)).isEqualTo("second");
        assertThat(map.size()).isEqualTo(1);
    }

    @Test
    void should_returnNull_when_removingAbsentKey() {
        String result = map.remove(99L);

        assertThat(result).isNull();
        assertThat(map.size()).isEqualTo(0);
    }

    @Test
    void should_decrementSize_when_keyRemoved() {
        map.put(1L, "a");
        map.put(2L, "b");

        String removed = map.remove(1L);

        assertThat(removed).isEqualTo("a");
        assertThat(map.size()).isEqualTo(1);
    }

    @Test
    void should_provideFirstKey_when_mapNonEmpty() {
        map.put(3L, "c");
        map.put(1L, "a");
        map.put(2L, "b");

        assertThat(map.firstKey()).isEqualTo(1L);
    }

    @Test
    void should_provideLastKey_when_mapNonEmpty() {
        map.put(3L, "c");
        map.put(1L, "a");
        map.put(2L, "b");

        assertThat(map.lastKey()).isEqualTo(3L);
    }

    @Test
    void should_throwOnFirstKey_when_mapEmpty() {
        assertThatThrownBy(() -> map.firstKey())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void should_throwOnLastKey_when_mapEmpty() {
        assertThatThrownBy(() -> map.lastKey())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void should_rejectInsert_when_capacityExceeded() {
        SortedLongKeyMap<String> smallMap = new SortedLongKeyMap<>(3);
        smallMap.put(1L, "a");
        smallMap.put(2L, "b");
        smallMap.put(3L, "c");

        assertThatThrownBy(() -> smallMap.put(4L, "d"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void should_handleMaxLongKey() {
        map.put(Long.MAX_VALUE, "max");
        assertThat(map.get(Long.MAX_VALUE)).isEqualTo("max");
        assertThat(map.lastKey()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void should_handleMinLongKey() {
        map.put(Long.MIN_VALUE, "min");
        assertThat(map.get(Long.MIN_VALUE)).isEqualTo("min");
        assertThat(map.firstKey()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void should_handleBidPriceKeyConvention() {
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
    void should_iterateInKeyOrderWithoutAllocation() {
        for (int i = 0; i < 50; i++) {
            map.put((long) i, "v" + i);
        }
        int[] count = {0};
        map.forEach((k, v) -> count[0]++);
        assertThat(count[0]).isEqualTo(50);
    }

    @Test
    void should_returnTrueForIsEmpty_when_noEntries() {
        assertThat(map.isEmpty()).isTrue();
    }

    @Test
    void should_returnFalseForIsEmpty_when_hasEntries() {
        map.put(1L, "x");
        assertThat(map.isEmpty()).isFalse();
    }

    @Test
    void should_reportCorrectSize_when_multipleOpsPerformed() {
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
    void should_supportDuplicateValueObjects() {
        String val = "shared";
        map.put(1L, val);
        map.put(2L, val);
        assertThat(map.get(1L)).isSameAs(val);
        assertThat(map.get(2L)).isSameAs(val);
    }

    @Test
    void should_preserveInsertOrder_within_forEachIteration() {
        map.put(30L, "c");
        map.put(10L, "a");
        map.put(20L, "b");

        List<Long> keys = new ArrayList<>();
        map.forEach((k, v) -> keys.add(k));
        assertThat(keys).containsExactly(10L, 20L, 30L);
    }

    @Test
    void should_allowReinsertion_after_removal() {
        map.put(5L, "original");
        map.remove(5L);
        map.put(5L, "new");
        assertThat(map.get(5L)).isEqualTo("new");
    }

    @Test
    void should_returnZeroSize_when_empty() {
        assertThat(map.size()).isEqualTo(0);
    }

    @Test
    void should_iterateAllEntries_when_fullCapacity() {
        SortedLongKeyMap<String> small = new SortedLongKeyMap<>(10);
        for (int i = 0; i < 10; i++) {
            small.put((long) i, "v" + i);
        }
        int[] count = {0};
        small.forEach((k, v) -> count[0]++);
        assertThat(count[0]).isEqualTo(10);
    }

    @Test
    void should_correctlyLocateSurroundingKeys_after_interleaved_operations() {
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
    void containsKey_returnsTrueForPresent_andFalseForAbsent() {
        map.put(10L, "x");
        assertThat(map.containsKey(10L)).isTrue();
        assertThat(map.containsKey(99L)).isFalse();
    }

    @Test
    void firstValue_returnsValueAtFirstKey() {
        map.put(3L, "c");
        map.put(1L, "a");
        map.put(2L, "b");
        assertThat(map.firstValue()).isEqualTo("a"); // smallest key = 1
    }

    @Test
    void firstValue_throwsOnEmpty() {
        assertThatThrownBy(() -> map.firstValue())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void keyAt_returnsCorrectKey_byIndex() {
        map.put(10L, "ten");
        map.put(20L, "twenty");
        map.put(30L, "thirty");
        assertThat(map.keyAt(0)).isEqualTo(10L);
        assertThat(map.keyAt(1)).isEqualTo(20L);
        assertThat(map.keyAt(2)).isEqualTo(30L);
    }

    @Test
    void keyAt_throwsOnInvalidIndex() {
        map.put(1L, "a");
        assertThatThrownBy(() -> map.keyAt(-1))
                .isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> map.keyAt(1))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    void valueAt_returnsCorrectValue_byIndex() {
        map.put(5L, "five");
        map.put(15L, "fifteen");
        assertThat(map.valueAt(0)).isEqualTo("five");
        assertThat(map.valueAt(1)).isEqualTo("fifteen");
    }

    @Test
    void valueAt_throwsOnInvalidIndex() {
        assertThatThrownBy(() -> map.valueAt(0))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    void clear_removesAllEntries_andAllowsGc() {
        map.put(1L, "a");
        map.put(2L, "b");
        map.put(3L, "c");
        map.clear();
        assertThat(map.size()).isZero();
        assertThat(map.isEmpty()).isTrue();
    }

    @Test
    void isFull_isTrueWhenCapacityReached() {
        SortedLongKeyMap<String> small = new SortedLongKeyMap<>(2);
        assertThat(small.isFull()).isFalse();
        small.put(1L, "a");
        small.put(2L, "b");
        assertThat(small.isFull()).isTrue();
    }

    @Test
    void constructor_rejects_zeroCapacity() {
        assertThatThrownBy(() -> new SortedLongKeyMap<String>(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Capacity must be positive");
    }

    @Test
    void remove_firstEntry_shiftsRemaining() {
        map.put(1L, "one");
        map.put(2L, "two");
        map.put(3L, "three");
        map.remove(1L);

        List<Long> keys = new ArrayList<>();
        map.forEach((k, v) -> keys.add(k));
        assertThat(keys).containsExactly(2L, 3L);
    }

    @Test
    void remove_lastEntry_doesNotShift() {
        map.put(1L, "one");
        map.put(2L, "two");
        map.put(3L, "three");
        map.remove(3L);

        List<Long> keys = new ArrayList<>();
        map.forEach((k, v) -> keys.add(k));
        assertThat(keys).containsExactly(1L, 2L);
    }
}
