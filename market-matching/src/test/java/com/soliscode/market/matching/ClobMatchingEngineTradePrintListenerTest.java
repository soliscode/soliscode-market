/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0102 tests: verifies the new {@link ClobMatchingEngine.TradePrintListener}
/// fires once per continuous-trading fill with the correct price/qty/aggressor
/// fields. Covers the engine-side half of AC-8.
@Tag("unit")
class ClobMatchingEngineTradePrintListenerTest {

    private ClobMatchingEngine engine;
    private List<Print> prints;

    @BeforeEach
    void setUp() {
        engine = EngineFixtures.defaultEngine();
        prints = new ArrayList<>();
        engine.setTradePrintListener((tradeId, price, qty, aggressorIsBuy) ->
                prints.add(new Print(tradeId, price, qty, aggressorIsBuy)));
    }

    @Test
    @DisplayName("fires once per fill with resting price and buy aggressor")
    void firesOncePerFillWithRestingPriceAndBuyAggressor() {
        // Rest an ask at 10000; submit a marketable buy.
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);
        engine.submit(MatchingCommandFixtures.limitBuy(2L, 10100L, 100L));

        assertThat(prints).hasSize(1);
        Print p = prints.get(0);
        assertThat(p.price).isEqualTo(10000L);
        assertThat(p.qty).isEqualTo(100L);
        assertThat(p.aggressorIsBuy).isTrue();
        assertThat(p.tradeId).isPositive();
    }

    @Test
    @DisplayName("fires once per fill with sell aggressor")
    void firesOncePerFillWithSellAggressor() {
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 100L);
        engine.submit(MatchingCommandFixtures.limitSell(2L, 9900L, 100L));

        assertThat(prints).hasSize(1);
        Print p = prints.get(0);
        assertThat(p.price).isEqualTo(10000L);
        assertThat(p.qty).isEqualTo(100L);
        assertThat(p.aggressorIsBuy)
                .as("the sell side is the aggressor; aggressorIsBuy must be false")
                .isFalse();
    }

    @Test
    @DisplayName("fires once per fill pair when aggressor sweeps multiple levels")
    void firesOncePerFillPairWhenAggressorSweepsMultipleLevels() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 50L);
        EngineFixtures.restLimitAsk(engine, 2L, 10100L, 50L);
        engine.submit(MatchingCommandFixtures.limitBuy(3L, 10200L, 100L));

        assertThat(prints).hasSize(2);
        assertThat(prints.get(0).price).isEqualTo(10000L);
        assertThat(prints.get(1).price).isEqualTo(10100L);
        assertThat(prints.get(0).qty).isEqualTo(50L);
        assertThat(prints.get(1).qty).isEqualTo(50L);
        assertThat(prints.get(0).tradeId).isNotEqualTo(prints.get(1).tradeId);
    }

    @Test
    @DisplayName("does not fire when aggressor rests without filling")
    void doesNotFireWhenAggressorRestsWithoutFilling() {
        // Empty book; the buy is non-marketable and just rests.
        engine.submit(MatchingCommandFixtures.limitBuy(1L, 10000L, 100L));
        assertThat(prints).isEmpty();
    }

    @Test
    @DisplayName("does not fire after listener is cleared")
    void doesNotFireAfterListenerIsCleared() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);
        engine.setTradePrintListener(null);
        engine.submit(MatchingCommandFixtures.limitBuy(2L, 10100L, 100L));

        assertThat(prints).isEmpty();
    }

    private record Print(long tradeId, long price, long qty, boolean aggressorIsBuy) { }
}
