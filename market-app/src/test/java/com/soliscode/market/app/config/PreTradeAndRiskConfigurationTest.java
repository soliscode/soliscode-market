/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.ZoneId;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.app.MarketPropertiesStubs;
import com.soliscode.market.matching.CollarKeys;
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.session.MarketOrderNoReference;
import com.soliscode.market.session.PreTradeValidator;
import com.soliscode.market.session.RiskConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// T-0423: the optional pre-trade checks `PreTradeConfiguration` turns on, and the risk limits
/// `RiskBeansConfiguration` reads.
@Tag("unit")
class PreTradeAndRiskConfigurationTest {

    private static final TradingScheduleProperties SCHEDULE = new TradingScheduleProperties("America/New_York",
            null, null, null, null, null, null, null, null, null, null, null, null);

    private static MatchingProperties withPeg(final MatchingProperties.Peg peg) {
        MatchingProperties base = MarketPropertiesStubs.defaultMatching();
        return new MatchingProperties(
                base.threadCount(), base.cancelReplacePriority(), base.selfMatchPrevention(),
                base.marketOrderNoLiquidity(), base.marketOrderPriceProtection(),
                base.marketOrderCollar(), base.orderStatePoolSize(),
                base.poolExhaustionPolicy(), base.maxPriceLevelsPerInstrument(),
                base.maxOrdersPerLevel(), base.stopTriggerMode(),
                base.stopTriggerBatchSize(), base.stopCascadeDepthLimit(),
                base.stopTriggerFanOutLimit(), base.stopMaxLevels(), base.stopMaxOrders(),
                base.bookChangedPoolSize(), base.bookChangedMaxDepth(),
                base.engineResultPoolSize(), base.iceberg(), peg, base.auction());
    }

    private static PreTradeProperties preTrade(final int maxResting, final Integer maxGtdDays) {
        return new PreTradeProperties(maxResting, null, null, maxGtdDays, null, null);
    }

    @Test
    @DisplayName("the resting-order limit is the setting's, 1,000 when unset")
    void maxRestingOrders() {
        assertThat(PreTradeConfiguration.maxRestingOrders(preTrade(25, null))).isEqualTo(25);
        assertThat(PreTradeConfiguration.maxRestingOrders(preTrade(0, null))).isEqualTo(1000);
    }

    @Test
    @DisplayName("with every optional part present, every optional check is on")
    void everyOptionalCheck() {
        PreTradeValidator validator = mock(PreTradeValidator.class);
        PreTradeConfiguration.configure(validator, preTrade(0, 30),
                withPeg(new MatchingProperties.Peg(true, null, null, null, null, 8, 0L)), SCHEDULE,
                mock(InstrumentEffectiveConfigResolver.class),
                new CollarKeys(MarketOrderPriceProtection.NONE, 0, CollarReference.LAST_TRADE),
                mock(SystemConfigService.class));

        verify(validator).setMaxGtdDays(30, ZoneId.of("America/New_York"));
        verify(validator).setNotionalBasisLookup(any());
        verify(validator).setMarketOrderNoReference(MarketOrderNoReference.REJECT);
        verify(validator).setMarketOrderCollar(any());
        verify(validator).setPegConfig(any());
    }

    @Test
    @DisplayName("with none present, only the no-reference rule is set")
    void noOptionalCheck() {
        PreTradeValidator validator = mock(PreTradeValidator.class);
        PreTradeConfiguration.configure(validator, preTrade(0, null), MarketPropertiesStubs.defaultMatching(),
                SCHEDULE, null, null, null);
        PreTradeConfiguration.configure(validator, preTrade(0, 0), MarketPropertiesStubs.defaultMatching(),
                SCHEDULE, null, new CollarKeys(MarketOrderPriceProtection.NONE, 0, CollarReference.LAST_TRADE),
                null);

        verify(validator, never()).setMaxGtdDays(anyInt(), any());
        verify(validator, never()).setNotionalBasisLookup(any());
        verify(validator, never()).setMarketOrderCollar(any());
        verify(validator, never()).setPegConfig(any());
        verify(validator, org.mockito.Mockito.times(2)).setMarketOrderNoReference(MarketOrderNoReference.REJECT);
    }

    @Test
    @DisplayName("no risk limit set gives no risk config; any one set gives them all")
    void riskConfig() {
        RiskBeansConfiguration configuration = new RiskBeansConfiguration();
        RiskProperties.Persist persist = new RiskProperties.Persist(false, 1000);
        assertThat(configuration.riskConfig(new RiskProperties(0, 0, 0, 0, 0, 0, 0, 0, persist)))
                .isSameAs(RiskConfig.NONE);
        assertThat(configuration.riskConfig(new RiskProperties(1, 2, 3, 4, 5, 6, 7, 8, persist)))
                .isEqualTo(new RiskConfig(1, 2, 3, 4, 5, 6, 7, 8));
        long[][] single = {
            {9, 0, 0, 0, 0, 0, 0, 0}, {0, 9, 0, 0, 0, 0, 0, 0}, {0, 0, 9, 0, 0, 0, 0, 0}, {0, 0, 0, 9, 0, 0, 0, 0},
            {0, 0, 0, 0, 9, 0, 0, 0}, {0, 0, 0, 0, 0, 9, 0, 0}, {0, 0, 0, 0, 0, 0, 9, 0}, {0, 0, 0, 0, 0, 0, 0, 9},
        };
        for (final long[] v : single) {
            assertThat(RiskBeansConfiguration.anyLimitSet(
                    new RiskProperties(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], persist))).isTrue();
        }
    }
}
