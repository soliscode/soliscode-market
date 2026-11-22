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
class NewGroupRequestTest {

    @Test
    @DisplayName("back compat 8 arg ctor defaults T0161 fields to null")
    void backCompat8ArgCtorDefaultsT0161FieldsToNull() {
        NewGroupRequest r = new NewGroupRequest(
                "G1", "Group One", "sched", Duration.ofSeconds(30),
                Set.of("D1"), "band", new RiskLimitsConfig(1L, null, null),
                Set.of(TradingMode.RFQ));
        assertThat(r.groupId()).isEqualTo("G1");
        assertThat(r.name()).isEqualTo("Group One");
        assertThat(r.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(30));
        assertThat(r.rfqDealers()).containsExactly("D1");
        assertThat(r.rfqQuoteWindowType()).isNull();
        assertThat(r.rfqMinDealers()).isNull();
    }

    @Test
    @DisplayName("full ctor carries T0161 fields")
    void fullCtorCarriesT0161Fields() {
        NewGroupRequest r = new NewGroupRequest(
                "G1", "Group One", null, null, null, null, null, null,
                RfqWindowType.MIN_DEALER, 3);
        assertThat(r.rfqQuoteWindowType()).isEqualTo(RfqWindowType.MIN_DEALER);
        assertThat(r.rfqMinDealers()).isEqualTo(3);
    }
}
