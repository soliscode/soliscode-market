/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0308 (Feature 011 Rule RK-4): `market.rfq.risk.dealer-limit-refusal` keeps the quote (the default)
/// or withdraws it; any other value is refused at start-up, naming the key.
@Tag("unit")
class RfqRiskSettingsTest {

    @Test
    @DisplayName("keep quote keeps and withdraw quote withdraws")
    void keepQuoteKeepsAndWithdrawQuoteWithdraws() {
        assertThat(RfqConfiguration.withdrawOnDealerLimit("KEEP_QUOTE")).isFalse();
        assertThat(RfqConfiguration.withdrawOnDealerLimit("WITHDRAW_QUOTE")).isTrue();
    }

    @Test
    @DisplayName("any other value is refused naming the key")
    void anyOtherValueIsRefusedNamingTheKey() {
        assertThatThrownBy(() -> RfqConfiguration.withdrawOnDealerLimit("PULL"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.rfq.risk.dealer-limit-refusal");
    }
}
