/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `RiskConfig`: field access and `limitFor(LimitType)`.
@Tag("unit")
class RiskConfigTest {

    @Test
    @DisplayName("should return minus one for all limits when NONE")
    void shouldReturnMinusOneForAllLimitsWhenNONE() {
        for (final LimitType type : LimitType.values()) {
            assertThat(RiskConfig.NONE.limitFor(type)).isEqualTo(-1L);
        }
    }

    @Test
    @DisplayName("should return correct values for custom config")
    void shouldReturnCorrectValuesForCustomConfig() {
        RiskConfig config = new RiskConfig(100L, 200L, 300L, 400L, 500L, 600L, 700L, 800L);

        assertThat(config.limitFor(LimitType.MAX_NET_LONG_POSITION)).isEqualTo(100L);
        assertThat(config.limitFor(LimitType.MAX_NET_SHORT_POSITION)).isEqualTo(200L);
        assertThat(config.limitFor(LimitType.MAX_GROSS_POSITION)).isEqualTo(300L);
        assertThat(config.limitFor(LimitType.MAX_DAILY_QTY)).isEqualTo(400L);
        assertThat(config.limitFor(LimitType.MAX_DAILY_NOTIONAL)).isEqualTo(500L);
        assertThat(config.limitFor(LimitType.MAX_OPEN_EXPOSURE)).isEqualTo(600L);
        assertThat(config.limitFor(LimitType.MAX_FIRM_OPEN_EXPOSURE)).isEqualTo(700L);
        assertThat(config.limitFor(LimitType.MAX_ORDER_NOTIONAL)).isEqualTo(800L);
    }

    @Test
    @DisplayName("should expose record fields")
    void shouldExposeRecordFields() {
        RiskConfig config = new RiskConfig(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
        assertThat(config.maxNetLongPosition()).isEqualTo(1L);
        assertThat(config.maxNetShortPosition()).isEqualTo(2L);
        assertThat(config.maxGrossPosition()).isEqualTo(3L);
        assertThat(config.maxDailyQty()).isEqualTo(4L);
        assertThat(config.maxDailyNotional()).isEqualTo(5L);
        assertThat(config.maxOpenExposure()).isEqualTo(6L);
        assertThat(config.maxFirmOpenExposure()).isEqualTo(7L);
        assertThat(config.maxOrderNotional()).isEqualTo(8L);
    }
}
