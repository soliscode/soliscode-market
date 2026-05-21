package com.soliscode.market.matching;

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
    void should_returnMaxValueForMooBuy() {
        OrderEntry e = entry(OrderType.MOO.wireValue(), 0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.BUY.wireValue()))
                .isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void should_returnMaxValueForMocBuy() {
        OrderEntry e = entry(OrderType.MOC.wireValue(), 0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.BUY.wireValue()))
                .isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void should_returnMinValueForMooSell() {
        OrderEntry e = entry(OrderType.MOO.wireValue(), 0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.SELL.wireValue()))
                .isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void should_returnMinValueForMocSell() {
        OrderEntry e = entry(OrderType.MOC.wireValue(), 0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.SELL.wireValue()))
                .isEqualTo(Long.MIN_VALUE);
    }

    @ParameterizedTest
    @ValueSource(ints = {0 /*LIMIT*/, 2 /*IOC*/, 3 /*FOK*/, 5 /*STOP_LIMIT*/, 7 /*LOO*/, 9 /*LOC*/})
    void should_returnEntryPriceForLimitStyleOrders_buy(final int orderType) {
        OrderEntry e = entry(orderType, 12345L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.BUY.wireValue()))
                .isEqualTo(12345L);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, 3, 5, 7, 9})
    void should_returnEntryPriceForLimitStyleOrders_sell(final int orderType) {
        OrderEntry e = entry(orderType, 67890L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.SELL.wireValue()))
                .isEqualTo(67890L);
    }

    @Test
    void should_returnEntryPriceForMarketOrder() {
        // MARKET (wire 1) is not auction-only — returns its stored price
        OrderEntry e = entry(OrderType.MARKET.wireValue(), 0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.BUY.wireValue()))
                .isEqualTo(0L);
        assertThat(AuctionPriceUtil.effectivePriceFor(e, Side.SELL.wireValue()))
                .isEqualTo(0L);
    }
}
