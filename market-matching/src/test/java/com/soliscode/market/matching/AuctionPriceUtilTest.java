/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Side;

import static org.assertj.core.api.Assertions.assertThat;

/// F-035 / TT-15 — `AuctionPriceUtil.effectivePriceFor` unit tests.
class AuctionPriceUtilTest {

    private static OrderEntry entry(final int orderType, final long price) {
        return new OrderEntry().orderType(orderType).price(price).quantity(100);
    }

    @Test
    @DisplayName("should return max value for moo buy")
    void shouldReturnMaxValueForMooBuy() {
        OrderEntry e = entry(OrderType.MOO.wireValue(), 0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.BUY.wireValue()))
                .isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("should return max value for moc buy")
    void shouldReturnMaxValueForMocBuy() {
        OrderEntry e = entry(OrderType.MOC.wireValue(), 0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.BUY.wireValue()))
                .isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("should return min value for moo sell")
    void shouldReturnMinValueForMooSell() {
        OrderEntry e = entry(OrderType.MOO.wireValue(), 0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.SELL.wireValue()))
                .isEqualTo(Long.MIN_VALUE);
    }

    @Test
    @DisplayName("should return min value for moc sell")
    void shouldReturnMinValueForMocSell() {
        OrderEntry e = entry(OrderType.MOC.wireValue(), 0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.SELL.wireValue()))
                .isEqualTo(Long.MIN_VALUE);
    }

    @ParameterizedTest
    @ValueSource(ints = {0 /*LIMIT*/, 2 /*IOC*/, 3 /*FOK*/, 5 /*STOP_LIMIT*/, 7 /*LOO*/, 9 /*LOC*/})
    @DisplayName("should return entry price for limit style orders buy")
    void shouldReturnEntryPriceForLimitStyleOrdersBuy(final int orderType) {
        OrderEntry e = entry(orderType, 12345L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.BUY.wireValue()))
                .isEqualTo(12345L);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, 3, 5, 7, 9})
    @DisplayName("should return entry price for limit style orders sell")
    void shouldReturnEntryPriceForLimitStyleOrdersSell(final int orderType) {
        OrderEntry e = entry(orderType, 67890L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.SELL.wireValue()))
                .isEqualTo(67890L);
    }

    @Test
    @DisplayName("should return entry price for market order")
    void shouldReturnEntryPriceForMarketOrder() {
        // MARKET (wire 1) is not auction-only — returns its stored price
        OrderEntry e = entry(OrderType.MARKET.wireValue(), 0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.BUY.wireValue()))
                .isEqualTo(0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.SELL.wireValue()))
                .isEqualTo(0L);
    }
}
