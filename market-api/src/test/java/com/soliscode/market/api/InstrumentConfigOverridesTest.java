/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class InstrumentConfigOverridesTest {

    @Test
    @DisplayName("none is all null and empty")
    void noneIsAllNullAndEmpty() {
        InstrumentConfigOverrides none = InstrumentConfigOverrides.NONE;
        assertThat(none.tradingScheduleJson()).isNull();
        assertThat(none.rfqQuoteWindow()).isNull();
        assertThat(none.rfqDealers()).isNull();
        assertThat(none.priceBandJson()).isNull();
        assertThat(none.riskLimits()).isNull();
        assertThat(none.sessionTypeEligibility()).isNull();
        assertThat(none.rfqQuoteWindowType()).isNull();
        assertThat(none.rfqMinDealers()).isNull();
        assertThat(none.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("is empty each field flips to false")
    void isEmptyEachFieldFlipsToFalse() {
        assertThat(field(0).isEmpty()).isFalse(); // tradingScheduleJson
        assertThat(field(1).isEmpty()).isFalse(); // rfqQuoteWindow
        assertThat(field(2).isEmpty()).isFalse(); // rfqDealers
        assertThat(field(3).isEmpty()).isFalse(); // priceBandJson
        assertThat(field(4).isEmpty()).isFalse(); // riskLimits
        assertThat(field(5).isEmpty()).isFalse(); // sessionTypeEligibility
        assertThat(field(6).isEmpty()).isFalse(); // rfqQuoteWindowType
        assertThat(field(7).isEmpty()).isFalse(); // rfqMinDealers
    }

    private static InstrumentConfigOverrides field(final int idx) {
        return new InstrumentConfigOverrides(
                idx == 0 ? "sched" : null,
                idx == 1 ? Duration.ofSeconds(5) : null,
                idx == 2 ? Set.of("D1") : null,
                idx == 3 ? "band" : null,
                idx == 4 ? new RiskLimitsConfig(1L, null, null) : null,
                idx == 5 ? Set.of(TradingMode.RFQ) : null,
                idx == 6 ? RfqWindowType.TIMER : null,
                idx == 7 ? Integer.valueOf(2) : null);
    }
}
