/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.session.MarketOrderNoReference;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0289: `price-basis` and `contract-multiplier` bind on an instrument and on a group.
@Tag("unit")
class InstrumentNotionalBasisBindingTest {

    /// The roots under test.
    @EnableConfigurationProperties({InstrumentsProperties.class, InstrumentGroupsProperties.class,
            PreTradeProperties.class})
    static class TestConfig { }

    @Test
    @DisplayName("the notional basis binds on an instrument and a group and is absent otherwise")
    void theNotionalBasisBindsOnAnInstrumentAndAGroupAndIsAbsentOtherwise() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(TestConfig.class)
                .web(WebApplicationType.NONE)
                .run("--spring.main.banner-mode=off",
                        "--market.instruments[0].id=1", "--market.instruments[0].symbol=UST10Y",
                        "--market.instruments[0].tick=0.0001", "--market.instruments[0].shard=0",
                        "--market.instruments[0].price-basis=PERCENT_OF_PAR",
                        "--market.instruments[0].contract-multiplier=1",
                        "--market.instruments[1].id=2", "--market.instruments[1].symbol=AAPL",
                        "--market.instruments[1].tick=0.0001", "--market.instruments[1].shard=0",
                        "--market.instrument-groups.groups[0].group-id=FUT",
                        "--market.instrument-groups.groups[0].name=Futures",
                        "--market.instrument-groups.groups[0].contract-multiplier=50")) {
            var instruments = ctx.getBean(InstrumentsProperties.class).instruments();
            assertThat(instruments).hasSize(2);
            assertThat(instruments.get(0).priceBasis()).isEqualTo(PriceBasis.PERCENT_OF_PAR);
            assertThat(instruments.get(0).contractMultiplier()).isEqualTo(1L);
            assertThat(instruments.get(1).priceBasis()).isNull();
            assertThat(instruments.get(1).contractMultiplier()).isNull();
            var group = ctx.getBean(InstrumentGroupsProperties.class).groups().get(0);
            assertThat(group.contractMultiplier()).isEqualTo(50L);
            assertThat(group.priceBasis()).isNull();
        }
    }

    @Test
    @DisplayName("the no reference rule is reject by default and binds when given")
    void theNoReferenceRuleIsRejectByDefaultAndBindsWhenGiven() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(TestConfig.class)
                .web(WebApplicationType.NONE).run("--spring.main.banner-mode=off")) {
            assertThat(ctx.getBean(PreTradeProperties.class).marketOrderNoReference())
                    .isEqualTo(MarketOrderNoReference.REJECT);
        }
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(TestConfig.class)
                .web(WebApplicationType.NONE).run("--spring.main.banner-mode=off",
                        "--market.pre-trade.max-resting-orders=10",
                        "--market.pre-trade.market-order-notional.no-reference=MAX_PRICE")) {
            PreTradeProperties preTrade = ctx.getBean(PreTradeProperties.class);
            assertThat(preTrade.marketOrderNoReference()).isEqualTo(MarketOrderNoReference.MAX_PRICE);
            assertThat(preTrade.maxRestingOrders()).isEqualTo(10);
        }
    }
}
