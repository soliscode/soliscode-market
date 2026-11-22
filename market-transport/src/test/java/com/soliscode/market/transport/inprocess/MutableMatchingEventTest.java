/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MutableMatchingEventTest {

    @Test
    @DisplayName("should build with fluent setters when all fields set")
    void shouldBuildWithFluentSettersWhenAllFieldsSet() {
        MutableMatchingEvent evt = new MutableMatchingEvent()
                .eventType(1)
                .orderId(555L)
                .execType(2)
                .fillPrice(10000L)
                .fillQuantity(100L)
                .leavesQuantity(0L)
                .cumulativeQuantity(100L)
                .eventSeqNo(42L)
                .receiptTimestampNs(111L)
                .executionTimestampNs(222L)
                .clOrdId("EVT-001");

        assertThat(evt.eventType()).isEqualTo(1);
        assertThat(evt.orderId()).isEqualTo(555L);
        assertThat(evt.execType()).isEqualTo(2);
        assertThat(evt.fillPrice()).isEqualTo(10000L);
        assertThat(evt.fillQuantity()).isEqualTo(100L);
        assertThat(evt.leavesQuantity()).isEqualTo(0L);
        assertThat(evt.cumulativeQuantity()).isEqualTo(100L);
        assertThat(evt.eventSeqNo()).isEqualTo(42L);
        assertThat(evt.receiptTimestampNs()).isEqualTo(111L);
        assertThat(evt.executionTimestampNs()).isEqualTo(222L);
        assertThat(evt.clOrdId()).isEqualTo("EVT-001");
    }

    @Test
    @DisplayName("should reset all fields when reset called")
    void shouldResetAllFieldsWhenResetCalled() {
        MutableMatchingEvent evt = new MutableMatchingEvent()
                .eventType(1)
                .orderId(999L)
                .fillPrice(50000L)
                .clOrdId("TEST");
        evt.reset();

        assertThat(evt.eventType()).isEqualTo(0);
        assertThat(evt.orderId()).isEqualTo(0L);
        assertThat(evt.fillPrice()).isEqualTo(0L);
        assertThat(evt.clOrdId()).isEmpty();
    }

    @Test
    @DisplayName("should default cl ord id to empty")
    void shouldDefaultClOrdIdToEmpty() {
        MutableMatchingEvent evt = new MutableMatchingEvent();
        assertThat(evt.clOrdId()).isEmpty();
    }

    @Test
    @DisplayName("should return same instance when fluent chaining")
    void shouldReturnSameInstanceWhenFluentChaining() {
        MutableMatchingEvent evt = new MutableMatchingEvent();
        MutableMatchingEvent result = evt.eventType(1).orderId(2L).execType(0);
        assertThat(result).isSameAs(evt);
    }

    @Test
    @DisplayName("should allow max long values when boundary")
    void shouldAllowMaxLongValuesWhenBoundary() {
        MutableMatchingEvent evt = new MutableMatchingEvent()
                .orderId(Long.MAX_VALUE)
                .fillPrice(Long.MAX_VALUE)
                .fillQuantity(Long.MAX_VALUE)
                .leavesQuantity(Long.MAX_VALUE);
        assertThat(evt.orderId()).isEqualTo(Long.MAX_VALUE);
        assertThat(evt.fillPrice()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("should handle null cl ord id gracefully")
    void shouldHandleNullClOrdIdGracefully() {
        MutableMatchingEvent evt = new MutableMatchingEvent().clOrdId(null);
        assertThat(evt.clOrdId()).isEmpty();
    }

    @Test
    @DisplayName("should implement matching event interface")
    void shouldImplementMatchingEventInterface() {
        MatchingEvent evt = new MutableMatchingEvent()
                .eventType(1).orderId(42L).execType(2);
        assertThat(evt.eventType()).isEqualTo(1);
        assertThat(evt.orderId()).isEqualTo(42L);
        assertThat(evt.execType()).isEqualTo(2);
    }

    @Test
    @DisplayName("should initialise all fields to zero when constructed")
    void shouldInitialiseAllFieldsToZeroWhenConstructed() {
        MutableMatchingEvent evt = new MutableMatchingEvent();
        assertThat(evt.eventType()).isEqualTo(0);
        assertThat(evt.orderId()).isEqualTo(0L);
        assertThat(evt.execType()).isEqualTo(0);
        assertThat(evt.fillPrice()).isEqualTo(0L);
        assertThat(evt.fillQuantity()).isEqualTo(0L);
        assertThat(evt.leavesQuantity()).isEqualTo(0L);
        assertThat(evt.cumulativeQuantity()).isEqualTo(0L);
        assertThat(evt.eventSeqNo()).isEqualTo(0L);
        assertThat(evt.receiptTimestampNs()).isEqualTo(0L);
        assertThat(evt.executionTimestampNs()).isEqualTo(0L);
        assertThat(evt.clOrdId()).isEmpty();
    }
}
