/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class InstrumentGroupTest {

    @Test
    @DisplayName("construct valid fields succeeds")
    void constructValidFieldsSucceeds() {
        InstrumentGroup g = new InstrumentGroup(
                "US_LARGE_CAP", "US Large Cap", null,
                Duration.ofSeconds(30), Set.of("CLIENT2"), null, null, null,
                100L, 200L);
        assertThat(g.groupId()).isEqualTo("US_LARGE_CAP");
        assertThat(g.name()).isEqualTo("US Large Cap");
        assertThat(g.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(30));
        assertThat(g.rfqDealers()).containsExactly("CLIENT2");
    }

    @Test
    @DisplayName("construct blank group id throws")
    void constructBlankGroupIdThrows() {
        assertThatThrownBy(() -> new InstrumentGroup(
                " ", "name", null, null, null, null, null, null, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("blank");
    }

    @Test
    @DisplayName("construct invalid group id characters throws")
    void constructInvalidGroupIdCharactersThrows() {
        assertThatThrownBy(() -> new InstrumentGroup(
                "bad id with spaces", "name", null, null, null, null, null, null, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("alphanumeric");
    }

    @Test
    @DisplayName("construct group id allows alnum dash underscore")
    void constructGroupIdAllowsAlnumDashUnderscore() {
        // Should not throw
        new InstrumentGroup("US-LARGE_CAP-1", "x", null, null, null, null, null, null, 0L, 0L);
    }

    @Test
    @DisplayName("construct blank name throws")
    void constructBlankNameThrows() {
        assertThatThrownBy(() -> new InstrumentGroup(
                "G1", "", null, null, null, null, null, null, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name");
    }

    @Test
    @DisplayName("with rfq quote window replaces only that field")
    void withRfqQuoteWindowReplacesOnlyThatField() {
        InstrumentGroup base = new InstrumentGroup(
                "G1", "name", "sched-json", Duration.ofSeconds(30),
                Set.of("D1"), "band-json",
                new RiskLimitsConfig(1000L, null, null), Set.of(TradingMode.RFQ),
                100L, 100L);
        InstrumentGroup updated = base.withRfqQuoteWindow(Duration.ofSeconds(60), 200L);
        assertThat(updated.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(60));
        assertThat(updated.tradingScheduleJson()).isEqualTo("sched-json");
        assertThat(updated.rfqDealers()).containsExactly("D1");
        assertThat(updated.priceBandJson()).isEqualTo("band-json");
        RiskLimitsConfig limits = Objects.requireNonNull(updated.riskLimits());
        assertThat(limits.maxOrderNotional()).isEqualTo(1000L);
        assertThat(updated.sessionTypeEligibility()).containsExactly(TradingMode.RFQ);
        assertThat(updated.updatedAtNanos()).isEqualTo(200L);
        assertThat(updated.createdAtNanos()).isEqualTo(100L);
    }

    @Test
    @DisplayName("with rfq quote window null clears override")
    void withRfqQuoteWindowNullClearsOverride() {
        InstrumentGroup base = new InstrumentGroup(
                "G1", "n", null, Duration.ofSeconds(30), null, null, null, null, 0L, 0L);
        InstrumentGroup cleared = base.withRfqQuoteWindow(null, 1L);
        assertThat(cleared.rfqQuoteWindow()).isNull();
    }

    @Test
    @DisplayName("with name blank name throws")
    void withNameBlankNameThrows() {
        InstrumentGroup base = new InstrumentGroup(
                "G1", "n", null, null, null, null, null, null, 0L, 0L);
        assertThatThrownBy(() -> base.withName("", 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("default group id constant matches expected string")
    void defaultGroupIdConstantMatchesExpectedString() {
        assertThat(InstrumentGroup.DEFAULT_GROUP_ID).isEqualTo("DEFAULT");
    }

    // ------------------------------------------------------------------
    // with* mutators: each changes only its field, stamps updatedAtNanos,
    // preserves all siblings and createdAtNanos.
    // ------------------------------------------------------------------

    private static InstrumentGroup populated() {
        return new InstrumentGroup(
                "G1", "name", "sched", Duration.ofSeconds(30), Set.of("D1"), "band",
                new RiskLimitsConfig(1000L, null, null), Set.of(TradingMode.RFQ),
                RfqWindowType.TIMER, 2, 100L, 100L);
    }

    private static void assertSiblingsPreserved(final InstrumentGroup g) {
        assertThat(g.groupId()).isEqualTo("G1");
        assertThat(g.createdAtNanos()).isEqualTo(100L);
        assertThat(g.updatedAtNanos()).isEqualTo(200L);
    }

    @Test
    @DisplayName("with trading schedule json changes only that field")
    void withTradingScheduleJsonChangesOnlyThatField() {
        InstrumentGroup u = populated().withTradingScheduleJson("new-sched", 200L);
        assertThat(u.tradingScheduleJson()).isEqualTo("new-sched");
        assertThat(u.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(30));
        assertThat(u.rfqDealers()).containsExactly("D1");
        assertSiblingsPreserved(u);
    }

    @Test
    @DisplayName("with rfq dealers changes only that field")
    void withRfqDealersChangesOnlyThatField() {
        InstrumentGroup u = populated().withRfqDealers(Set.of("D2", "D3"), 200L);
        assertThat(u.rfqDealers()).containsExactlyInAnyOrder("D2", "D3");
        assertThat(u.tradingScheduleJson()).isEqualTo("sched");
        assertSiblingsPreserved(u);
    }

    @Test
    @DisplayName("with rfq quote window type changes only that field")
    void withRfqQuoteWindowTypeChangesOnlyThatField() {
        InstrumentGroup u = populated().withRfqQuoteWindowType(RfqWindowType.MIN_DEALER, 200L);
        assertThat(u.rfqQuoteWindowType()).isEqualTo(RfqWindowType.MIN_DEALER);
        assertThat(u.rfqMinDealers()).isEqualTo(2);
        assertSiblingsPreserved(u);
    }

    @Test
    @DisplayName("with rfq min dealers changes only that field")
    void withRfqMinDealersChangesOnlyThatField() {
        InstrumentGroup u = populated().withRfqMinDealers(5, 200L);
        assertThat(u.rfqMinDealers()).isEqualTo(5);
        assertThat(u.rfqQuoteWindowType()).isEqualTo(RfqWindowType.TIMER);
        assertSiblingsPreserved(u);
    }

    @Test
    @DisplayName("with price band json changes only that field")
    void withPriceBandJsonChangesOnlyThatField() {
        InstrumentGroup u = populated().withPriceBandJson("new-band", 200L);
        assertThat(u.priceBandJson()).isEqualTo("new-band");
        assertThat(u.rfqDealers()).containsExactly("D1");
        assertSiblingsPreserved(u);
    }

    @Test
    @DisplayName("with risk limits changes only that field")
    void withRiskLimitsChangesOnlyThatField() {
        InstrumentGroup u = populated().withRiskLimits(new RiskLimitsConfig(9L, null, null), 200L);
        assertThat(Objects.requireNonNull(u.riskLimits()).maxOrderNotional()).isEqualTo(9L);
        assertSiblingsPreserved(u);
    }

    @Test
    @DisplayName("with session type eligibility changes only that field")
    void withSessionTypeEligibilityChangesOnlyThatField() {
        InstrumentGroup u = populated().withSessionTypeEligibility(Set.of(TradingMode.ORDER), 200L);
        assertThat(u.sessionTypeEligibility()).containsExactly(TradingMode.ORDER);
        assertSiblingsPreserved(u);
    }

    @Test
    @DisplayName("with name changes only name and stamps timestamp")
    void withNameChangesOnlyNameAndStampsTimestamp() {
        InstrumentGroup u = populated().withName("new name", 200L);
        assertThat(u.name()).isEqualTo("new name");
        assertThat(u.groupId()).isEqualTo("G1");
        assertThat(u.tradingScheduleJson()).isEqualTo("sched");
        assertSiblingsPreserved(u);
    }

    @Test
    @DisplayName("with trading schedule json null clears")
    void withTradingScheduleJsonNullClears() {
        assertThat(populated().withTradingScheduleJson(null, 1L).tradingScheduleJson()).isNull();
    }

    @Test
    @DisplayName("with rfq dealers null clears")
    void withRfqDealersNullClears() {
        assertThat(populated().withRfqDealers(null, 1L).rfqDealers()).isNull();
    }

    @Test
    @DisplayName("back compat 10 arg ctor leaves T0161 fields null")
    void backCompat10ArgCtorLeavesT0161FieldsNull() {
        InstrumentGroup g = new InstrumentGroup(
                "G1", "name", "sched", Duration.ofSeconds(30), Set.of("D1"), "band",
                new RiskLimitsConfig(1L, null, null), Set.of(TradingMode.RFQ), 100L, 200L);
        assertThat(g.rfqQuoteWindowType()).isNull();
        assertThat(g.rfqMinDealers()).isNull();
        assertThat(g.createdAtNanos()).isEqualTo(100L);
        assertThat(g.updatedAtNanos()).isEqualTo(200L);
    }
}
