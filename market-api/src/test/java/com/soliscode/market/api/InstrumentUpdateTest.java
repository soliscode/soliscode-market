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
class InstrumentUpdateTest {

    private static InstrumentUpdate empty() {
        return new InstrumentUpdate(
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep());
    }

    @Test
    @DisplayName("is empty all unset is true")
    void isEmptyAllUnsetIsTrue() {
        assertThat(empty().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("is empty each static field flips to false")
    void isEmptyEachStaticFieldFlipsToFalse() {
        assertThat(new InstrumentUpdate(1L, null, null, null, null, null, null, null,
                null, null, null, null, null).isEmpty()).isFalse();                // tickSize
        assertThat(new InstrumentUpdate(null, 1L, null, null, null, null, null, null,
                null, null, null, null, null).isEmpty()).isFalse();                // minPrice
        assertThat(new InstrumentUpdate(null, null, 1L, null, null, null, null, null,
                null, null, null, null, null).isEmpty()).isFalse();                // maxPrice
        assertThat(new InstrumentUpdate(null, null, null, 1L, null, null, null, null,
                null, null, null, null, null).isEmpty()).isFalse();                // lotSize
        assertThat(new InstrumentUpdate(null, null, null, null, 1L, null, null, null,
                null, null, null, null, null).isEmpty()).isFalse();                // maxOrderSize
        assertThat(new InstrumentUpdate(null, null, null, null, null, TradingMode.ORDER, null,
                null, null, null, null, null, null).isEmpty()).isFalse();          // tradingMode
        assertThat(new InstrumentUpdate(null, null, null, null, null, null, 1L, null,
                null, null, null, null, null).isEmpty()).isFalse();                // minQty
        assertThat(new InstrumentUpdate(null, null, null, null, null, null, null, 1L,
                null, null, null, null, null).isEmpty()).isFalse();                // maxQty
        assertThat(new InstrumentUpdate(null, null, null, null, null, null, null, null,
                true, null, null, null, null).isEmpty()).isFalse();                // priceBandEnabled
        assertThat(new InstrumentUpdate(null, null, null, null, null, null, null, null,
                null, "LAST_TRADE", null, null, null).isEmpty()).isFalse();        // priceBandReference
        assertThat(new InstrumentUpdate(null, null, null, null, null, null, null, null,
                null, null, 5, null, null).isEmpty()).isFalse();                   // priceBandWidthBps
        assertThat(new InstrumentUpdate(null, null, null, null, null, null, null, null,
                null, null, null, 1L, null).isEmpty()).isFalse();                  // minDisplayQty
        assertThat(new InstrumentUpdate(null, null, null, null, null, null, null, null,
                null, null, null, null, "G1").isEmpty()).isFalse();                // groupId
    }

    @Test
    @DisplayName("is empty each override field flips to false")
    void isEmptyEachOverrideFieldFlipsToFalse() {
        assertThat(withOverride(0).isEmpty()).isFalse(); // tradingScheduleJson
        assertThat(withOverride(1).isEmpty()).isFalse(); // rfqQuoteWindow
        assertThat(withOverride(2).isEmpty()).isFalse(); // rfqDealers
        assertThat(withOverride(3).isEmpty()).isFalse(); // priceBandJson
        assertThat(withOverride(4).isEmpty()).isFalse(); // riskLimits
        assertThat(withOverride(5).isEmpty()).isFalse(); // sessionTypeEligibility
        assertThat(withOverride(6).isEmpty()).isFalse(); // rfqQuoteWindowType
        assertThat(withOverride(7).isEmpty()).isFalse(); // rfqMinDealers
    }

    private static InstrumentUpdate withOverride(final int idx) {
        FieldOverride<?>[] o = {
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep()
        };
        // a clear() is non-keep and so flips isEmpty
        o[idx] = FieldOverride.clear();
        @SuppressWarnings("unchecked")
        FieldOverride<String> sched = (FieldOverride<String>) o[0];
        @SuppressWarnings("unchecked")
        FieldOverride<Duration> win = (FieldOverride<Duration>) o[1];
        @SuppressWarnings("unchecked")
        FieldOverride<Set<String>> dealers = (FieldOverride<Set<String>>) o[2];
        @SuppressWarnings("unchecked")
        FieldOverride<String> band = (FieldOverride<String>) o[3];
        @SuppressWarnings("unchecked")
        FieldOverride<RiskLimitsConfig> risk = (FieldOverride<RiskLimitsConfig>) o[4];
        @SuppressWarnings("unchecked")
        FieldOverride<Set<TradingMode>> elig = (FieldOverride<Set<TradingMode>>) o[5];
        @SuppressWarnings("unchecked")
        FieldOverride<RfqWindowType> winType = (FieldOverride<RfqWindowType>) o[6];
        @SuppressWarnings("unchecked")
        FieldOverride<Integer> minDealers = (FieldOverride<Integer>) o[7];
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null,
                null, null, null, sched, win, dealers, band, risk, elig, winType, minDealers);
    }

    @Test
    @DisplayName("back compat 13 arg ctor defaults overrides to keep")
    void backCompat13ArgCtorDefaultsOverridesToKeep() {
        InstrumentUpdate u = new InstrumentUpdate(
                1L, 2L, 3L, 4L, 5L, TradingMode.BOTH, 6L, 7L, true, "REF", 9, 10L, "G1");
        assertThat(u.tickSize()).isEqualTo(1L);
        assertThat(u.groupId()).isEqualTo("G1");
        assertThat(u.tradingScheduleJson().isKeep()).isTrue();
        assertThat(u.rfqQuoteWindow().isKeep()).isTrue();
        assertThat(u.rfqDealers().isKeep()).isTrue();
        assertThat(u.priceBandJson().isKeep()).isTrue();
        assertThat(u.riskLimits().isKeep()).isTrue();
        assertThat(u.sessionTypeEligibility().isKeep()).isTrue();
        assertThat(u.rfqQuoteWindowType().isKeep()).isTrue();
        assertThat(u.rfqMinDealers().isKeep()).isTrue();
        assertThat(u.isEmpty()).isFalse();
    }
}
