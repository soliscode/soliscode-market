/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `DormantPegList`: add, remove, iterate by sub-array, swap-remove.
@Tag("unit")
class DormantPegListTest {

    private DormantEntryPool pool;
    private DormantPegList list;

    @BeforeEach
    void setUp() {
        pool = new DormantEntryPool(64);
        list = new DormantPegList(32, pool);
    }

    // ---- resolveSubIndex ----

    @Test
    @DisplayName("should resolve bid peg for peg type 1")
    void shouldResolveBidPegForPegType1() {
        assertThat(DormantPegList.resolveSubIndex((byte) 1, (byte) 0)).isEqualTo(DormantPegList.IDX_BID_PEG);
    }

    @Test
    @DisplayName("should resolve ask peg for peg type 2")
    void shouldResolveAskPegForPegType2() {
        assertThat(DormantPegList.resolveSubIndex((byte) 2, (byte) 0)).isEqualTo(DormantPegList.IDX_ASK_PEG);
    }

    @Test
    @DisplayName("should resolve mid peg for peg type 3")
    void shouldResolveMidPegForPegType3() {
        assertThat(DormantPegList.resolveSubIndex((byte) 3, (byte) 0)).isEqualTo(DormantPegList.IDX_MID_PEG);
    }

    @Test
    @DisplayName("should resolve market buy for peg type 4 side 0")
    void shouldResolveMarketBuyForPegType4Side0() {
        assertThat(DormantPegList.resolveSubIndex((byte) 4, (byte) 0)).isEqualTo(DormantPegList.IDX_MARKET_BUY);
    }

    @Test
    @DisplayName("should resolve market sell for peg type 4 side 1")
    void shouldResolveMarketSellForPegType4Side1() {
        assertThat(DormantPegList.resolveSubIndex((byte) 4, (byte) 1)).isEqualTo(DormantPegList.IDX_MARKET_SELL);
    }

    // ---- add and contains ----

    @Test
    @DisplayName("should add dormant order and find by contains")
    void shouldAddDormantOrderAndFindByContains() {
        boolean added = list.addDormant(100L, (byte) 1, (byte) 0, DormantEntry.REFERENCE_UNAVAILABLE);
        assertThat(added).isTrue();
        assertThat(list.contains(100L)).isTrue();
        assertThat(list.totalSize()).isEqualTo(1);
    }

    @Test
    @DisplayName("should return false when pool exhausted")
    void shouldReturnFalseWhenPoolExhausted() {
        DormantEntryPool tinyPool = new DormantEntryPool(1);
        DormantPegList tinyList = new DormantPegList(32, tinyPool);
        assertThat(tinyList.addDormant(1L, (byte) 1, (byte) 0, (byte) 0)).isTrue();
        assertThat(tinyList.addDormant(2L, (byte) 1, (byte) 0, (byte) 0)).isFalse();
    }

    @Test
    @DisplayName("should track size per sub array")
    void shouldTrackSizePerSubArray() {
        list.addDormant(1L, (byte) 1, (byte) 0, (byte) 0); // BID_PEG
        list.addDormant(2L, (byte) 1, (byte) 0, (byte) 0); // BID_PEG
        list.addDormant(3L, (byte) 2, (byte) 0, (byte) 0); // ASK_PEG

        assertThat(list.sizeOf(DormantPegList.IDX_BID_PEG)).isEqualTo(2);
        assertThat(list.sizeOf(DormantPegList.IDX_ASK_PEG)).isEqualTo(1);
        assertThat(list.sizeOf(DormantPegList.IDX_MID_PEG)).isEqualTo(0);
        assertThat(list.totalSize()).isEqualTo(3);
    }

    // ---- remove ----

    @Test
    @DisplayName("should remove dormant order and return entry")
    void shouldRemoveDormantOrderAndReturnEntry() {
        list.addDormant(10L, (byte) 3, (byte) 0, DormantEntry.CROSSING_PREVENTION);
        DormantEntry removed = Objects.requireNonNull(list.remove(10L));

        assertThat(removed).isNotNull();
        assertThat(removed.orderId()).isEqualTo(10L);
        assertThat(removed.pegType()).isEqualTo((byte) 3);
        assertThat(removed.dormancyReason()).isEqualTo(DormantEntry.CROSSING_PREVENTION);
        assertThat(list.contains(10L)).isFalse();
        assertThat(list.totalSize()).isEqualTo(0);
    }

    @Test
    @DisplayName("should return null when removing non existent order")
    void shouldReturnNullWhenRemovingNonExistentOrder() {
        assertThat(list.remove(999L)).isNull();
    }

    @Test
    @DisplayName("should swap remove middle element correctly")
    void shouldSwapRemoveMiddleElementCorrectly() {
        // Add 3 orders to the same sub-array (BID_PEG)
        list.addDormant(1L, (byte) 1, (byte) 0, (byte) 0);
        list.addDormant(2L, (byte) 1, (byte) 0, (byte) 0);
        list.addDormant(3L, (byte) 1, (byte) 0, (byte) 0);

        // Remove the middle one (orderId=2 at slot 1)
        DormantEntry removed = Objects.requireNonNull(list.remove(2L));
        assertThat(removed).isNotNull();
        assertThat(removed.orderId()).isEqualTo(2L);

        // orderId=3 should have been swapped into slot 1
        assertThat(list.sizeOf(DormantPegList.IDX_BID_PEG)).isEqualTo(2);
        assertThat(list.contains(1L)).isTrue();
        assertThat(list.contains(3L)).isTrue();
        assertThat(list.contains(2L)).isFalse();

        // Verify the sub-array contains the right IDs
        long[] arr = list.subArray(DormantPegList.IDX_BID_PEG);
        assertThat(arr[0]).isEqualTo(1L);
        assertThat(arr[1]).isEqualTo(3L); // swapped from slot 2
    }

    @Test
    @DisplayName("should remove last element without swap")
    void shouldRemoveLastElementWithoutSwap() {
        list.addDormant(1L, (byte) 1, (byte) 0, (byte) 0);
        list.addDormant(2L, (byte) 1, (byte) 0, (byte) 0);

        // Remove last element (slot 1)
        DormantEntry removed = Objects.requireNonNull(list.remove(2L));
        assertThat(removed).isNotNull();
        assertThat(list.sizeOf(DormantPegList.IDX_BID_PEG)).isEqualTo(1);
        assertThat(list.contains(1L)).isTrue();
    }

    // ---- get ----

    @Test
    @DisplayName("should get entry by order id")
    void shouldGetEntryByOrderId() {
        list.addDormant(50L, (byte) 2, (byte) 1, DormantEntry.NON_CONTINUOUS_PHASE);
        DormantEntry entry = list.get(50L);
        assertThat(entry).isNotNull();
        assertThat(entry.orderId()).isEqualTo(50L);
        assertThat(entry.pegType()).isEqualTo((byte) 2);
        assertThat(entry.side()).isEqualTo((byte) 1);
    }

    @Test
    @DisplayName("should return null when get for non existent order")
    void shouldReturnNullWhenGetForNonExistentOrder() {
        assertThat(list.get(999L)).isNull();
    }

    // ---- releaseEntry ----

    @Test
    @DisplayName("should release entry back to pool")
    void shouldReleaseEntryBackToPool() {
        int initialAvailable = pool.available();
        list.addDormant(1L, (byte) 1, (byte) 0, (byte) 0);
        assertThat(pool.available()).isEqualTo(initialAvailable - 1);

        DormantEntry removed = Objects.requireNonNull(list.remove(1L));
        list.releaseEntry(removed);
        assertThat(pool.available()).isEqualTo(initialAvailable);
    }

    // ---- clear ----

    @Test
    @DisplayName("should clear all orders")
    void shouldClearAllOrders() {
        list.addDormant(1L, (byte) 1, (byte) 0, (byte) 0);
        list.addDormant(2L, (byte) 2, (byte) 0, (byte) 0);
        list.addDormant(3L, (byte) 3, (byte) 0, (byte) 0);

        list.clear();

        assertThat(list.isEmpty()).isTrue();
        assertThat(list.totalSize()).isEqualTo(0);
        for (int i = 0; i < 5; i++) {
            assertThat(list.sizeOf(i)).isEqualTo(0);
        }
    }

    // ---- isEmpty ----

    @Test
    @DisplayName("should be empty when new")
    void shouldBeEmptyWhenNew() {
        assertThat(list.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("should not be empty after add")
    void shouldNotBeEmptyAfterAdd() {
        list.addDormant(1L, (byte) 1, (byte) 0, (byte) 0);
        assertThat(list.isEmpty()).isFalse();
    }

    // ---- iterate by sub-array ----

    @Test
    @DisplayName("should iterate sub array correctly")
    void shouldIterateSubArrayCorrectly() {
        list.addDormant(10L, (byte) 4, (byte) 0, (byte) 0); // MARKET_BUY
        list.addDormant(20L, (byte) 4, (byte) 0, (byte) 0); // MARKET_BUY
        list.addDormant(30L, (byte) 4, (byte) 1, (byte) 0); // MARKET_SELL

        long[] buyArr = list.subArray(DormantPegList.IDX_MARKET_BUY);
        int buySize = list.sizeOf(DormantPegList.IDX_MARKET_BUY);
        assertThat(buySize).isEqualTo(2);
        assertThat(buyArr[0]).isEqualTo(10L);
        assertThat(buyArr[1]).isEqualTo(20L);

        long[] sellArr = list.subArray(DormantPegList.IDX_MARKET_SELL);
        int sellSize = list.sizeOf(DormantPegList.IDX_MARKET_SELL);
        assertThat(sellSize).isEqualTo(1);
        assertThat(sellArr[0]).isEqualTo(30L);
    }
}
