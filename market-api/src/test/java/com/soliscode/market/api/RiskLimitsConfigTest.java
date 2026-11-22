/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// A risk-limits override is empty only when none of its limits is set.
@Tag("unit")
class RiskLimitsConfigTest {

    @Test
    @DisplayName("empty only with every limit absent")
    void emptyOnlyWithEveryLimitAbsent() {
        assertThat(RiskLimitsConfig.EMPTY.isEmpty()).isTrue();
        assertThat(new RiskLimitsConfig(1L, null, null).isEmpty()).isFalse();
        assertThat(new RiskLimitsConfig(null, 2L, null).isEmpty()).isFalse();
        assertThat(new RiskLimitsConfig(null, null, 3).isEmpty()).isFalse();
    }
}
