/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class InstrumentEffectiveConfigTest {

    private static InstrumentEffectiveConfig full() {
        return new InstrumentEffectiveConfig(
                1, "G1", "sched", Duration.ofSeconds(30), Set.of("D1"), "band",
                new RiskLimitsConfig(1000L, null, null), Set.of(TradingMode.RFQ),
                RfqWindowType.MIN_DEALER, 4, Map.of());
    }

    @Test
    @DisplayName("value returns right component for each groupable field")
    void valueReturnsRightComponentForEachGroupableField() {
        InstrumentEffectiveConfig c = full();
        assertThat(c.value(GroupableField.TRADING_SCHEDULE_JSON)).isEqualTo("sched");
        assertThat(c.value(GroupableField.RFQ_QUOTE_WINDOW)).isEqualTo(Duration.ofSeconds(30));
        assertThat(c.value(GroupableField.RFQ_DEALERS)).isEqualTo(Set.of("D1"));
        assertThat(c.value(GroupableField.PRICE_BAND_JSON)).isEqualTo("band");
        assertThat(c.value(GroupableField.RISK_LIMITS))
                .isEqualTo(new RiskLimitsConfig(1000L, null, null));
        assertThat(c.value(GroupableField.SESSION_TYPE_ELIGIBILITY))
                .isEqualTo(Set.of(TradingMode.RFQ));
        assertThat(c.value(GroupableField.RFQ_QUOTE_WINDOW_TYPE))
                .isEqualTo(RfqWindowType.MIN_DEALER);
        assertThat(c.value(GroupableField.RFQ_MIN_DEALERS)).isEqualTo(4);
    }

    @Test
    @DisplayName("back compat 9 arg ctor defaults window type timer and min dealers one")
    void backCompat9ArgCtorDefaultsWindowTypeTimerAndMinDealersOne() {
        InstrumentEffectiveConfig c = new InstrumentEffectiveConfig(
                1, "G1", "sched", Duration.ofSeconds(30), Set.of("D1"), "band",
                new RiskLimitsConfig(1000L, null, null), Set.of(TradingMode.RFQ), Map.of());
        assertThat(c.rfqQuoteWindowType()).isEqualTo(RfqWindowType.TIMER);
        assertThat(c.rfqMinDealers()).isEqualTo(1);
        assertThat(c.value(GroupableField.RFQ_QUOTE_WINDOW_TYPE)).isEqualTo(RfqWindowType.TIMER);
        assertThat(c.value(GroupableField.RFQ_MIN_DEALERS)).isEqualTo(1);
    }
}
