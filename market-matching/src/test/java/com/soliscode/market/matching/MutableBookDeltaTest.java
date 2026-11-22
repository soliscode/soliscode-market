/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.UpdateAction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests for `MutableBookDelta`: field round-trip, update actions, ORDER_COUNT
/// handling, bounds checks, and the 0x06 type prefix byte. Covers AC-IMD-03,
/// AC-IMD-04, AC-IMD-05, AC-IMD-06, AC-IMD-29, AC-IMD-30.
@Tag("unit")
class MutableBookDeltaTest {

    @Test
    @DisplayName("should encode type byte when constructed")
    void shouldEncodeTypeByteWhenConstructed() {
        MutableBookDelta delta = new MutableBookDelta(4, false);
        assertThat(delta.buffer().getByte(0)).isEqualTo(MutableBookDelta.TYPE_BYTE);
        assertThat(MutableBookDelta.TYPE_BYTE).isEqualTo((byte) 0x06);
    }

    @Test
    @DisplayName("should reject non positive max entries")
    void shouldRejectNonPositiveMaxEntries() {
        assertThatThrownBy(() -> new MutableBookDelta(0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MutableBookDelta(-1, true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("should read back fields when populated")
    void shouldReadBackFieldsWhenPopulated() {
        MutableBookDelta delta = new MutableBookDelta(4, false);
        delta.setInstrumentId(42);
        delta.setSequenceNumber(100L);
        delta.appendEntry(0, UpdateAction.ADD, 10_500L, 200L, 0);

        assertThat(delta.instrumentId()).isEqualTo(42);
        assertThat(delta.sequenceNumber()).isEqualTo(100L);
        assertThat(delta.entryCount()).isEqualTo(1);
        assertThat(delta.side(0)).isEqualTo(0);
        assertThat(delta.updateAction(0)).isEqualTo(0);
        assertThat(delta.price(0)).isEqualTo(10_500L);
        assertThat(delta.quantity(0)).isEqualTo(200L);
        assertThat(delta.orderCount(0)).isEqualTo(0);
    }

    @Test
    @DisplayName("should encode add action with fix wire value 0")
    void shouldEncodeAddActionWithFixWireValue0() {
        // AC-IMD-03: ADD → MDUpdateAction=0 (New)
        MutableBookDelta delta = new MutableBookDelta(2, false);
        delta.appendEntry(0, UpdateAction.ADD, 100L, 50L, 0);
        assertThat(delta.updateAction(0)).isEqualTo(UpdateAction.ADD.fixWireValue());
        assertThat(delta.updateAction(0)).isEqualTo(0);
    }

    @Test
    @DisplayName("should encode modify action with fix wire value 1")
    void shouldEncodeModifyActionWithFixWireValue1() {
        // AC-IMD-04: MODIFY → MDUpdateAction=1 (Change)
        MutableBookDelta delta = new MutableBookDelta(2, false);
        delta.appendEntry(1, UpdateAction.MODIFY, 200L, 75L, 0);
        assertThat(delta.updateAction(0)).isEqualTo(1);
    }

    @Test
    @DisplayName("should encode delete action with fix wire value 2 and zero quantity")
    void shouldEncodeDeleteActionWithFixWireValue2AndZeroQuantity() {
        // AC-IMD-05: DELETE → MDUpdateAction=2 (Delete), MDEntrySize=0
        MutableBookDelta delta = new MutableBookDelta(2, false);
        delta.appendEntry(0, UpdateAction.DELETE, 300L, 0L, 0);
        assertThat(delta.updateAction(0)).isEqualTo(2);
        assertThat(delta.quantity(0)).isEqualTo(0L);
    }

    @Test
    @DisplayName("should hold multiple entries when appended in order")
    void shouldHoldMultipleEntriesWhenAppendedInOrder() {
        // AC-IMD-06: multi-level delta carries one entry per affected level
        MutableBookDelta delta = new MutableBookDelta(4, false);
        delta.appendEntry(0, UpdateAction.ADD,    10_500L, 10L, 0);
        delta.appendEntry(0, UpdateAction.MODIFY, 10_400L, 20L, 0);
        delta.appendEntry(1, UpdateAction.DELETE, 10_600L,  0L, 0);

        assertThat(delta.entryCount()).isEqualTo(3);

        assertThat(delta.side(0)).isEqualTo(0);
        assertThat(delta.price(0)).isEqualTo(10_500L);
        assertThat(delta.quantity(0)).isEqualTo(10L);

        assertThat(delta.side(1)).isEqualTo(0);
        assertThat(delta.price(1)).isEqualTo(10_400L);

        assertThat(delta.side(2)).isEqualTo(1);
        assertThat(delta.updateAction(2)).isEqualTo(2);
    }

    @Test
    @DisplayName("should read order count when order count enabled")
    void shouldReadOrderCountWhenOrderCountEnabled() {
        // AC-IMD-29: ORDER_COUNT enabled → NumberOfOrders present
        MutableBookDelta delta = new MutableBookDelta(2, true);
        assertThat(delta.orderCountEnabled()).isTrue();
        delta.appendEntry(0, UpdateAction.ADD, 100L, 50L, 7);
        assertThat(delta.orderCount(0)).isEqualTo(7);
    }

    @Test
    @DisplayName("should ignore order count when order count disabled")
    void shouldIgnoreOrderCountWhenOrderCountDisabled() {
        // AC-IMD-29: ORDER_COUNT disabled → field absent (returns 0)
        MutableBookDelta delta = new MutableBookDelta(2, false);
        assertThat(delta.orderCountEnabled()).isFalse();
        delta.appendEntry(0, UpdateAction.ADD, 100L, 50L, /*ignored*/ 7);
        assertThat(delta.orderCount(0)).isEqualTo(0);
    }

    @Test
    @DisplayName("should throw on bounds when accessing empty or overflow")
    void shouldThrowOnBoundsWhenAccessingEmptyOrOverflow() {
        MutableBookDelta delta = new MutableBookDelta(2, false);
        assertThatThrownBy(() -> delta.side(0))
                .isInstanceOf(IndexOutOfBoundsException.class);

        delta.appendEntry(0, UpdateAction.ADD, 1L, 1L, 0);
        assertThatThrownBy(() -> delta.price(1))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    @DisplayName("should throw on append when buffer full")
    void shouldThrowOnAppendWhenBufferFull() {
        MutableBookDelta delta = new MutableBookDelta(1, false);
        delta.appendEntry(0, UpdateAction.ADD, 1L, 1L, 0);
        assertThatThrownBy(() -> delta.appendEntry(0, UpdateAction.ADD, 2L, 2L, 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MutableBookDelta full");
    }

    @Test
    @DisplayName("should reset entry count preserving header fields")
    void shouldResetEntryCountPreservingHeaderFields() {
        MutableBookDelta delta = new MutableBookDelta(2, false);
        delta.setInstrumentId(5);
        delta.setSequenceNumber(99L);
        delta.appendEntry(0, UpdateAction.ADD, 100L, 10L, 0);
        assertThat(delta.entryCount()).isEqualTo(1);

        delta.reset();
        assertThat(delta.entryCount()).isEqualTo(0);
        // header fields are not cleared
        assertThat(delta.instrumentId()).isEqualTo(5);
        assertThat(delta.sequenceNumber()).isEqualTo(99L);
    }
}
