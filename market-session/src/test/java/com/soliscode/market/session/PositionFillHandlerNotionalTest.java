/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Side;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0289: a fill's daily notional is counted on its instrument's basis, in currency × 10,000.
@Tag("unit")
class PositionFillHandlerNotionalTest {

    private static final long DOLLAR = 10_000L;

    @Test
    @DisplayName("a treasury fill of one million face at 99 point 5 adds 995 thousand to the day")
    void aTreasuryFillOfOneMillionFaceAt99Point5Adds995ThousandToTheDay() {
        DailyVolumeStore day = new DailyVolumeStore();
        OrderContextStore orders = new OrderContextStore();
        OrderContext ctx = new OrderContext(7L, "T-1", 2, 1, Side.BUY.wireValue(), OrderType.LIMIT.wireValue(), 0,
                PriceScale.parse("99.5"), 1_000_000L, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        orders.put(new MutableOrderContext(ctx, "UST10Y", null, "SENDER"));
        PositionFillHandler handler = new PositionFillHandler(new PositionStore(), day, orders);
        handler.setNotionalBasisLookup(new EffectiveConfigLookup() {
            @Override
            public <T> @Nullable T effectiveValue(final int instrumentId, final GroupableField<T> field) {
                return null;
            }

            @Override
            public NotionalBasis notionalBasis(final int instrumentId) {
                return new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1L);
            }
        });
        MatchingEvent fill = mock(MatchingEvent.class);
        when(fill.orderId()).thenReturn(7L);
        when(fill.execType()).thenReturn(2);
        when(fill.fillPrice()).thenReturn(PriceScale.parse("99.5"));
        when(fill.fillQuantity()).thenReturn(1_000_000L);

        handler.onEvent(fill);

        assertThat(day.getOrCreate(1, 2).dailyCumNotional()).isEqualTo(995_000 * DOLLAR);
    }
}
