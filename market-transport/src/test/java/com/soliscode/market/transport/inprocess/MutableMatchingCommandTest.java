/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MutableMatchingCommandTest {

    @Test
    @DisplayName("should build with fluent setters when all fields set")
    void shouldBuildWithFluentSettersWhenAllFieldsSet() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1)
                .sessionId(5)
                .instrumentId(2)
                .orderId(1234567890L)
                .side(0)
                .orderType(0)
                .accountId(99)
                .firmId(7)
                .price(10000L)
                .stopPrice(9500L)
                .quantity(100L)
                .displayQuantity(50L)
                .minQuantity(10L)
                .receiptTimestampNs(999999L)
                .clOrdId("CLO-001");

        assertThat(cmd.commandType()).isEqualTo(1);
        assertThat(cmd.sessionId()).isEqualTo(5);
        assertThat(cmd.instrumentId()).isEqualTo(2);
        assertThat(cmd.orderId()).isEqualTo(1234567890L);
        assertThat(cmd.side()).isEqualTo(0);
        assertThat(cmd.orderType()).isEqualTo(0);
        assertThat(cmd.accountId()).isEqualTo(99);
        assertThat(cmd.firmId()).isEqualTo(7);
        assertThat(cmd.price()).isEqualTo(10000L);
        assertThat(cmd.stopPrice()).isEqualTo(9500L);
        assertThat(cmd.quantity()).isEqualTo(100L);
        assertThat(cmd.displayQuantity()).isEqualTo(50L);
        assertThat(cmd.minQuantity()).isEqualTo(10L);
        assertThat(cmd.receiptTimestampNs()).isEqualTo(999999L);
        assertThat(cmd.clOrdId()).isEqualTo("CLO-001");
    }

    @Test
    @DisplayName("should reset all fields when reset called")
    void shouldResetAllFieldsWhenResetCalled() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1)
                .orderId(999L)
                .price(50000L)
                .clOrdId("TEST");
        cmd.reset();

        assertThat(cmd.commandType()).isEqualTo(0);
        assertThat(cmd.orderId()).isEqualTo(0L);
        assertThat(cmd.price()).isEqualTo(0L);
        assertThat(cmd.clOrdId()).isEmpty();
    }

    @Test
    @DisplayName("should default cl ord id to empty")
    void shouldDefaultClOrdIdToEmpty() {
        MutableMatchingCommand cmd = new MutableMatchingCommand();
        assertThat(cmd.clOrdId()).isEmpty();
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("should handle null cl ord id gracefully")
    void shouldHandleNullClOrdIdGracefully() {
        MutableMatchingCommand cmd = new MutableMatchingCommand().clOrdId(null);
        assertThat(cmd.clOrdId()).isEmpty();
    }

    @Test
    @DisplayName("should return same instance when fluent chaining")
    void shouldReturnSameInstanceWhenFluentChaining() {
        MutableMatchingCommand cmd = new MutableMatchingCommand();
        MutableMatchingCommand result = cmd.commandType(1).orderId(2L).price(3L);
        assertThat(result).isSameAs(cmd);
    }

    @Test
    @DisplayName("should allow zero values when all zero")
    void shouldAllowZeroValuesWhenAllZero() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(0).orderId(0L).price(0L).quantity(0L);
        assertThat(cmd.commandType()).isEqualTo(0);
        assertThat(cmd.orderId()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should allow max long values when boundary")
    void shouldAllowMaxLongValuesWhenBoundary() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .orderId(Long.MAX_VALUE)
                .price(Long.MAX_VALUE)
                .quantity(Long.MAX_VALUE);
        assertThat(cmd.orderId()).isEqualTo(Long.MAX_VALUE);
        assertThat(cmd.price()).isEqualTo(Long.MAX_VALUE);
        assertThat(cmd.quantity()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("should implement matching command interface")
    void shouldImplementMatchingCommandInterface() {
        MatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1).orderId(42L).price(10000L);
        assertThat(cmd.commandType()).isEqualTo(1);
        assertThat(cmd.orderId()).isEqualTo(42L);
        assertThat(cmd.price()).isEqualTo(10000L);
    }

    @Test
    @DisplayName("should set and read negative long fields")
    void shouldSetAndReadNegativeLongFields() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .price(Long.MIN_VALUE)
                .stopPrice(-1L)
                .orderId(-999L);
        assertThat(cmd.price()).isEqualTo(Long.MIN_VALUE);
        assertThat(cmd.stopPrice()).isEqualTo(-1L);
        assertThat(cmd.orderId()).isEqualTo(-999L);
    }

    @Test
    @DisplayName("should initialise all fields to zero when constructed")
    void shouldInitialiseAllFieldsToZeroWhenConstructed() {
        MutableMatchingCommand cmd = new MutableMatchingCommand();
        assertThat(cmd.commandType()).isEqualTo(0);
        assertThat(cmd.sessionId()).isEqualTo(0);
        assertThat(cmd.instrumentId()).isEqualTo(0);
        assertThat(cmd.orderId()).isEqualTo(0L);
        assertThat(cmd.side()).isEqualTo(0);
        assertThat(cmd.orderType()).isEqualTo(0);
        assertThat(cmd.accountId()).isEqualTo(0);
        assertThat(cmd.firmId()).isEqualTo(0);
        assertThat(cmd.price()).isEqualTo(0L);
        assertThat(cmd.stopPrice()).isEqualTo(0L);
        assertThat(cmd.quantity()).isEqualTo(0L);
        assertThat(cmd.displayQuantity()).isEqualTo(0L);
        assertThat(cmd.minQuantity()).isEqualTo(0L);
        assertThat(cmd.receiptTimestampNs()).isEqualTo(0L);
        assertThat(cmd.clOrdId()).isEmpty();
    }
}
