/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class OrderContextTest {

    private OrderContext build(final long orderId, final String clOrdId) {
        return new OrderContext(orderId, clOrdId, 1, 1, 0, 0, 0,
                10000L, 100L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    @Test
    @DisplayName("should preserve cl ord id as string")
    void shouldPreserveClOrdIdAsString() {
        OrderContext ctx = build(1L, "ABC-123");
        assertThat(ctx.clOrdId()).isEqualTo("ABC-123");
    }

    @Test
    @DisplayName("should preserve order id")
    void shouldPreserveOrderId() {
        OrderContext ctx = build(9876543210L, "X");
        assertThat(ctx.orderId()).isEqualTo(9876543210L);
    }

    @Test
    @DisplayName("should preserve orig cl ord id independently")
    void shouldPreserveOrigClOrdIdIndependently() {
        // OrderContext is a record - all fields are independent
        OrderContext ctx1 = build(1L, "ORD-1");
        OrderContext ctx2 = build(2L, "ORD-2");
        assertThat(ctx1.clOrdId()).isEqualTo("ORD-1");
        assertThat(ctx2.clOrdId()).isEqualTo("ORD-2");
    }

    @Test
    @DisplayName("should store and retrieve all fix fields")
    void shouldStoreAndRetrieveAllFixFields() {
        OrderContext ctx = new OrderContext(
                42L,
                "CL-042",
                5,
                3,
                1,
                0,
                0,
                15000L,
                200L,
                100L,
                50L,
                99,
                7,
                1700000000000L,
                1000000000L,
                null,
                0L,
                (byte) 0, 0, 0L
        , 0);

        assertThat(ctx.orderId()).isEqualTo(42L);
        assertThat(ctx.clOrdId()).isEqualTo("CL-042");
        assertThat(ctx.instrumentId()).isEqualTo(5);
        assertThat(ctx.sessionId()).isEqualTo(3);
        assertThat(ctx.side()).isEqualTo(1);
        assertThat(ctx.orderType()).isEqualTo(0);
        assertThat(ctx.timeInForce()).isEqualTo(0);
        assertThat(ctx.price()).isEqualTo(15000L);
        assertThat(ctx.quantity()).isEqualTo(200L);
        assertThat(ctx.displayQuantity()).isEqualTo(100L);
        assertThat(ctx.minQuantity()).isEqualTo(50L);
        assertThat(ctx.accountId()).isEqualTo(99);
        assertThat(ctx.firmId()).isEqualTo(7);
        assertThat(ctx.gtdExpireAt()).isEqualTo(1700000000000L);
        assertThat(ctx.receiptTimestampNs()).isEqualTo(1000000000L);
    }

    @Test
    @DisplayName("should hold independent state per instance")
    void shouldHoldIndependentStatePerInstance() {
        OrderContext ctx1 = build(1L, "ORD-A");
        OrderContext ctx2 = build(2L, "ORD-B");

        assertThat(ctx1.orderId()).isNotEqualTo(ctx2.orderId());
        assertThat(ctx1.clOrdId()).isNotEqualTo(ctx2.clOrdId());
    }

    @Test
    @DisplayName("should support gtd expire at zero for non gtd")
    void shouldSupportGtdExpireAtZeroForNonGtd() {
        OrderContext ctx = new OrderContext(1L, "X", 1, 1, 0, 0, 0,
                0L, 100L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(ctx.gtdExpireAt()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should support gtd expire at non zero for gtd")
    void shouldSupportGtdExpireAtNonZeroForGtd() {
        long expiry = System.currentTimeMillis() + 86400_000L;
        OrderContext ctx = new OrderContext(1L, "X", 1, 1, 0, 0, 6,
                0L, 100L, 0L, 0L, 1, 1, expiry, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(ctx.gtdExpireAt()).isEqualTo(expiry);
    }

    @Test
    @DisplayName("should support equality when same fields")
    void shouldSupportEqualityWhenSameFields() {
        OrderContext a = build(1L, "ORD-1");
        OrderContext b = build(1L, "ORD-1");
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }

    @Test
    @DisplayName("should not be equal when different order id")
    void shouldNotBeEqualWhenDifferentOrderId() {
        OrderContext a = build(1L, "ORD-1");
        OrderContext b = build(2L, "ORD-1");
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    @DisplayName("should support to string with field values")
    void shouldSupportToStringWithFieldValues() {
        OrderContext ctx = build(42L, "CL-42");
        String str = ctx.toString();
        assertThat(str).contains("42");
        assertThat(str).contains("CL-42");
    }

    @Test
    @DisplayName("should preserve receipt timestamp ns")
    void shouldPreserveReceiptTimestampNs() {
        OrderContext ctx = new OrderContext(1L, "X", 1, 1, 0, 0, 0,
                0L, 100L, 0L, 0L, 1, 1, 0L, 999_999_999L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(ctx.receiptTimestampNs()).isEqualTo(999_999_999L);
    }

    @Test
    @DisplayName("should preserve display quantity")
    void shouldPreserveDisplayQuantity() {
        OrderContext ctx = new OrderContext(1L, "X", 1, 1, 0, 0, 0,
                0L, 100L, 25L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(ctx.displayQuantity()).isEqualTo(25L);
    }

    @Test
    @DisplayName("should preserve min quantity")
    void shouldPreserveMinQuantity() {
        OrderContext ctx = new OrderContext(1L, "X", 1, 1, 0, 0, 0,
                0L, 100L, 0L, 10L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(ctx.minQuantity()).isEqualTo(10L);
    }

    @Test
    @DisplayName("should encode session id in upper bits of order id")
    void shouldEncodeSessionIdInUpperBitsOfOrderId() {
        int sessionId = 5;
        long counter = 42L;
        long orderId = ((long) sessionId << 48) | counter;
        OrderContext ctx = new OrderContext(
                orderId, "X", 1, sessionId, 0, 0, 0, 0L, 100L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(ctx.orderId() >>> 48).isEqualTo(sessionId);
    }
}
