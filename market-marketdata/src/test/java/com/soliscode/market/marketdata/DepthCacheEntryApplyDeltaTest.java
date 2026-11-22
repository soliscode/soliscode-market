/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.EnumSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.UpdateAction;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `DepthCacheEntry.applyDelta` (Feature 026, Rule IMD-07): ADD,
/// MODIFY, DELETE at the appropriate sorted positions, `lastSequenceNumber`
/// update, ORDER_COUNT handling, and depth-window truncation.
@Tag("unit")
class DepthCacheEntryApplyDeltaTest {

    private DepthCacheEntry entry(final int depth) {
        return new DepthCacheEntry(depth, "AAPL", EnumSet.of(FieldGroup.DEPTH));
    }

    private DepthCacheEntry entryWithOrderCounts(final int depth) {
        return new DepthCacheEntry(depth, "AAPL",
                EnumSet.of(FieldGroup.DEPTH, FieldGroup.ORDER_COUNT));
    }

    private static BookDelta delta(final long seq, final Entry... entries) {
        return new BookDelta() {
            @Override public long sequenceNumber() { return seq; }
            @Override public int instrumentId() { return 1; }
            @Override public int entryCount() { return entries.length; }
            @Override public int side(final int e) { return entries[e].side; }
            @Override public long price(final int e) { return entries[e].price; }
            @Override public long quantity(final int e) { return entries[e].qty; }
            @Override public int updateAction(final int e) { return entries[e].action.fixWireValue(); }
            @Override public int orderCount(final int e) { return entries[e].orderCount; }
        };
    }

    private record Entry(int side, UpdateAction action, long price, long qty, int orderCount) {}

    private static Entry add(final int side, final long price, final long qty) {
        return new Entry(side, UpdateAction.ADD, price, qty, 0);
    }

    private static Entry addWithCount(final int side, final long price, final long qty, final int orderCount) {
        return new Entry(side, UpdateAction.ADD, price, qty, orderCount);
    }

    private static Entry modify(final int side, final long price, final long qty) {
        return new Entry(side, UpdateAction.MODIFY, price, qty, 0);
    }

    private static Entry delete(final int side, final long price) {
        return new Entry(side, UpdateAction.DELETE, price, 0L, 0);
    }

    @Test
    @DisplayName("should insert bid at best position when added first")
    void shouldInsertBidAtBestPositionWhenAddedFirst() {
        DepthCacheEntry e = entry(5);
        e.applyDelta(delta(1L, add(0, 100_0000L, 50)));
        assertThat(e.bidCount()).isEqualTo(1);
        assertThat(e.bidPrice(0)).isEqualTo(100_0000L);
        assertThat(e.bidQty(0)).isEqualTo(50L);
        assertThat(e.lastSequenceNumber()).isEqualTo(1L);
    }

    @Test
    @DisplayName("should insert bid in descending order")
    void shouldInsertBidInDescendingOrder() {
        DepthCacheEntry e = entry(5);
        e.applyDelta(delta(1L, add(0, 100_0000L, 10)));
        e.applyDelta(delta(2L, add(0, 101_0000L, 20))); // better than prior best
        e.applyDelta(delta(3L, add(0,  99_0000L, 30))); // worst
        assertThat(e.bidCount()).isEqualTo(3);
        assertThat(e.bidPrice(0)).isEqualTo(101_0000L);
        assertThat(e.bidPrice(1)).isEqualTo(100_0000L);
        assertThat(e.bidPrice(2)).isEqualTo(99_0000L);
    }

    @Test
    @DisplayName("should insert ask in ascending order")
    void shouldInsertAskInAscendingOrder() {
        DepthCacheEntry e = entry(5);
        e.applyDelta(delta(1L, add(1, 101_0000L, 10)));
        e.applyDelta(delta(2L, add(1, 100_0000L, 20))); // better than prior best
        e.applyDelta(delta(3L, add(1, 102_0000L, 30))); // worst
        assertThat(e.askCount()).isEqualTo(3);
        assertThat(e.askPrice(0)).isEqualTo(100_0000L);
        assertThat(e.askPrice(1)).isEqualTo(101_0000L);
        assertThat(e.askPrice(2)).isEqualTo(102_0000L);
    }

    @Test
    @DisplayName("should modify quantity at matching price")
    void shouldModifyQuantityAtMatchingPrice() {
        DepthCacheEntry e = entry(5);
        e.applyDelta(delta(1L, add(0, 100_0000L, 10)));
        e.applyDelta(delta(2L, modify(0, 100_0000L, 25)));
        assertThat(e.bidCount()).isEqualTo(1);
        assertThat(e.bidQty(0)).isEqualTo(25L);
    }

    @Test
    @DisplayName("should delete level and compact array")
    void shouldDeleteLevelAndCompactArray() {
        DepthCacheEntry e = entry(5);
        e.applyDelta(delta(1L, add(0, 100_0000L, 10)));
        e.applyDelta(delta(2L, add(0,  99_0000L, 20)));
        e.applyDelta(delta(3L, delete(0, 100_0000L)));
        assertThat(e.bidCount()).isEqualTo(1);
        assertThat(e.bidPrice(0)).isEqualTo(99_0000L);
        assertThat(e.bidQty(0)).isEqualTo(20L);
    }

    @Test
    @DisplayName("should apply multiple entries in order")
    void shouldApplyMultipleEntriesInOrder() {
        DepthCacheEntry e = entry(5);
        e.applyDelta(delta(1L,
                add(0, 100_0000L, 10),
                add(1, 101_0000L, 20)));
        assertThat(e.bidCount()).isEqualTo(1);
        assertThat(e.askCount()).isEqualTo(1);
        assertThat(e.bidPrice(0)).isEqualTo(100_0000L);
        assertThat(e.askPrice(0)).isEqualTo(101_0000L);
        assertThat(e.lastSequenceNumber()).isEqualTo(1L);
    }

    @Test
    @DisplayName("should truncate add beyond depth")
    void shouldTruncateAddBeyondDepth() {
        DepthCacheEntry e = entry(2);
        e.applyDelta(delta(1L, add(0, 100_0000L, 10)));
        e.applyDelta(delta(2L, add(0,  99_0000L, 20)));
        // Third add at below-worst price — outside published window.
        e.applyDelta(delta(3L, add(0,  98_0000L, 30)));
        assertThat(e.bidCount()).isEqualTo(2);
        assertThat(e.bidPrice(0)).isEqualTo(100_0000L);
        assertThat(e.bidPrice(1)).isEqualTo(99_0000L);
    }

    @Test
    @DisplayName("should displace worst level when new add is better")
    void shouldDisplaceWorstLevelWhenNewAddIsBetter() {
        DepthCacheEntry e = entry(2);
        e.applyDelta(delta(1L, add(0, 100_0000L, 10)));
        e.applyDelta(delta(2L, add(0,  99_0000L, 20)));
        // New price between them — worst (99) falls off.
        e.applyDelta(delta(3L, add(0,  99_5000L, 15)));
        assertThat(e.bidCount()).isEqualTo(2);
        assertThat(e.bidPrice(0)).isEqualTo(100_0000L);
        assertThat(e.bidPrice(1)).isEqualTo(99_5000L);
    }

    @Test
    @DisplayName("should preserve order counts when order count enabled")
    void shouldPreserveOrderCountsWhenOrderCountEnabled() {
        DepthCacheEntry e = entryWithOrderCounts(5);
        e.applyDelta(delta(1L, addWithCount(0, 100_0000L, 10, 3)));
        assertThat(e.bidOrderCount(0)).isEqualTo(3);
        e.applyDelta(delta(2L, new Entry(0, UpdateAction.MODIFY, 100_0000L, 25, 5)));
        assertThat(e.bidOrderCount(0)).isEqualTo(5);
    }

    @Test
    @DisplayName("should advance last sequence number on each apply")
    void shouldAdvanceLastSequenceNumberOnEachApply() {
        DepthCacheEntry e = entry(5);
        e.applyDelta(delta(10L, add(0, 100_0000L, 10)));
        assertThat(e.lastSequenceNumber()).isEqualTo(10L);
        e.applyDelta(delta(11L, modify(0, 100_0000L, 20)));
        assertThat(e.lastSequenceNumber()).isEqualTo(11L);
    }

    @Test
    @DisplayName("should silently ignore modify at unknown price")
    void shouldSilentlyIgnoreModifyAtUnknownPrice() {
        DepthCacheEntry e = entry(5);
        e.applyDelta(delta(1L, add(0, 100_0000L, 10)));
        // Price not in book — modify is a no-op rather than an error.
        e.applyDelta(delta(2L, modify(0, 200_0000L, 99)));
        assertThat(e.bidCount()).isEqualTo(1);
        assertThat(e.bidQty(0)).isEqualTo(10L);
    }

    @Test
    @DisplayName("should modify quantity on ask side")
    void shouldModifyQuantityOnAskSide() {
        DepthCacheEntry e = entry(5);
        e.applyDelta(delta(1L, add(1, 101_0000L, 10)));
        e.applyDelta(delta(2L, modify(1, 101_0000L, 35)));
        assertThat(e.askCount()).isEqualTo(1);
        assertThat(e.askQty(0)).isEqualTo(35L);
    }

    @Test
    @DisplayName("should delete level on ask side")
    void shouldDeleteLevelOnAskSide() {
        DepthCacheEntry e = entry(5);
        e.applyDelta(delta(1L, add(1, 100_0000L, 10)));
        e.applyDelta(delta(2L, add(1, 101_0000L, 20)));
        e.applyDelta(delta(3L, delete(1, 100_0000L)));
        assertThat(e.askCount()).isEqualTo(1);
        assertThat(e.askPrice(0)).isEqualTo(101_0000L);
    }

    @Test
    @DisplayName("should clear resets order counts when enabled")
    void shouldClearResetsOrderCountsWhenEnabled() {
        DepthCacheEntry e = entryWithOrderCounts(5);
        e.applyDelta(delta(1L, addWithCount(0, 100_0000L, 10, 3)));
        assertThat(e.bidOrderCount(0)).isEqualTo(3);
        e.clear();
        assertThat(e.bidCount()).isEqualTo(0);
        assertThat(e.bidOrderCount(0)).isEqualTo(0);
    }

    @Test
    @DisplayName("should delete level and compact order counts when order count enabled")
    void shouldDeleteLevelAndCompactOrderCountsWhenOrderCountEnabled() {
        DepthCacheEntry e = entryWithOrderCounts(5);
        e.applyDelta(delta(1L, addWithCount(0, 101_0000L, 20, 2)));
        e.applyDelta(delta(2L, addWithCount(0, 100_0000L, 10, 1)));
        // Delete best level — tail > 0, so order counts array must be compacted.
        e.applyDelta(delta(3L, delete(0, 101_0000L)));
        assertThat(e.bidCount()).isEqualTo(1);
        assertThat(e.bidPrice(0)).isEqualTo(100_0000L);
        assertThat(e.bidOrderCount(0)).isEqualTo(1);
    }
}
