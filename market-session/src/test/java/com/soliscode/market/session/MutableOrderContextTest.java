/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `MutableOrderContext` — fill tracking, reverse fill, peg param overrides,
/// and clOrdId update chain.
@Tag("unit")
class MutableOrderContextTest {

    private static MutableOrderContext make(final long orderId, final String clOrdId, final long qty) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 1, 0, 0, 0,
                10000L, qty, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACCT1");
    }

    @Test
    @DisplayName("reverse fill decrements cum qty and notional")
    void reverseFillDecrementsCumQtyAndNotional() {
        MutableOrderContext ctx = make(1L, "C1", 100L);
        ctx.addFill(40L, 10000L);
        ctx.reverseFill(20L, 10000L);
        assertThat(ctx.cumQty()).isEqualTo(20L);
        assertThat(ctx.averagePrice()).isEqualTo(10_000L);
        assertThat(ctx.leavesQty()).isEqualTo(80L);
    }

    @Test
    @DisplayName("reverse fill clamps to zero when reversal exceeds cum qty")
    void reverseFillClampsToZeroWhenReversalExceedsCumQty() {
        MutableOrderContext ctx = make(1L, "C1", 100L);
        ctx.addFill(10L, 10000L);
        ctx.reverseFill(999L, 10000L);
        assertThat(ctx.cumQty()).isEqualTo(0L);
        assertThat(ctx.averagePrice()).isZero();
    }

    @Test
    @DisplayName("reverse fill clamps leaves qty to original quantity")
    void reverseFillClampsLeavesQtyToOriginalQuantity() {
        MutableOrderContext ctx = make(1L, "C1", 50L);
        ctx.addFill(10L, 10000L);
        ctx.reverseFill(10L, 10000L);
        assertThat(ctx.leavesQty()).isEqualTo(50L);
    }

    @Test
    @DisplayName("to immutable returns wrapped order context")
    void toImmutableReturnsWrappedOrderContext() {
        OrderContext immutable = new OrderContext(
                42L, "X1", 1, 1, 0, 0, 0,
                10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        assertThat(ctx.toImmutable()).isSameAs(immutable);
    }

    @Test
    @DisplayName("update peg params overrides immutable peg fields")
    void updatePegParamsOverridesImmutablePegFields() {
        MutableOrderContext ctx = make(1L, "C1", 100L);
        ctx.updatePegParams((byte) 1, -2, 9999L);
        assertThat(ctx.pegType()).isEqualTo((byte) 1);
        assertThat(ctx.pegOffset()).isEqualTo(-2);
        assertThat(ctx.pegLimitPrice()).isEqualTo(9999L);
    }

    @Test
    @DisplayName("update cl ord id chains prev cl ord id on second replace")
    void updateClOrdIdChainsPrevClOrdIdOnSecondReplace() {
        MutableOrderContext ctx = make(1L, "ORIG", 100L);
        ctx.updateClOrdId("REPLACE1");
        ctx.updateClOrdId("REPLACE2");
        assertThat(ctx.clOrdId()).isEqualTo("REPLACE2");
        assertThat(ctx.prevClOrdId()).isEqualTo("REPLACE1");
    }

    @Test
    @DisplayName("cl ord id returns current cl ord id after update")
    void clOrdIdReturnsCurrentClOrdIdAfterUpdate() {
        MutableOrderContext ctx = make(1L, "ORIG", 100L);
        ctx.updateClOrdId("NEW");
        assertThat(ctx.clOrdId()).isEqualTo("NEW");
    }

    @Test
    @DisplayName("prev cl ord id is null before any update")
    void prevClOrdIdIsNullBeforeAnyUpdate() {
        MutableOrderContext ctx = make(1L, "ORIG", 100L);
        assertThat(ctx.prevClOrdId()).isNull();
    }

    @Test
    @DisplayName("set pending replace toggling works")
    void setPendingReplaceTogglingWorks() {
        MutableOrderContext ctx = make(1L, "C1", 100L);
        assertThat(ctx.isPendingReplace()).isFalse();
        ctx.setPendingReplace(true);
        assertThat(ctx.isPendingReplace()).isTrue();
        ctx.setPendingReplace(false);
        assertThat(ctx.isPendingReplace()).isFalse();
    }
}
