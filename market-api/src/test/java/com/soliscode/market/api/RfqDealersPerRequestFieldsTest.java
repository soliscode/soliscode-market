/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0311 (RQ-11): the two group-able fields RFQ_DEALERS_PER_REQUEST_MIN and _MAX, on every type that
/// carries the group-able set.
@Tag("unit")
class RfqDealersPerRequestFieldsTest {

    private static InstrumentEffectiveConfig config(final int min, final int max) {
        return new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5), Set.of(), null,
                RiskLimitsConfig.EMPTY, Set.of(TradingMode.RFQ), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT, 1L,
                QuotePresentation.LIVE, min, max, Map.of());
    }

    private static InstrumentGroup group(final Integer min, final Integer max) {
        return new InstrumentGroup("G", "Group", null, null, null, null, null, null, RfqWindowType.TIMER, 2,
                PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, min, max, 1L, 2L);
    }

    @Test
    void theFieldsHaveStableNamesAndIntegerValues() {
        assertThat(GroupableField.RFQ_DEALERS_PER_REQUEST_MIN.name()).isEqualTo("RFQ_DEALERS_PER_REQUEST_MIN");
        assertThat(GroupableField.RFQ_DEALERS_PER_REQUEST_MAX.name()).isEqualTo("RFQ_DEALERS_PER_REQUEST_MAX");
        assertThat(GroupableField.RFQ_DEALERS_PER_REQUEST_MIN.type()).isEqualTo(Integer.class);
        assertThat(GroupableField.RFQ_DEALERS_PER_REQUEST_MAX.type()).isEqualTo(Integer.class);
    }

    @Test
    void effectiveConfigReturnsEachBoundByField() {
        InstrumentEffectiveConfig ec = config(2, 7);
        assertThat(ec.value(GroupableField.RFQ_DEALERS_PER_REQUEST_MIN)).isEqualTo(2);
        assertThat(ec.value(GroupableField.RFQ_DEALERS_PER_REQUEST_MAX)).isEqualTo(7);
    }

    @Test
    void effectiveConfigBuiltWithoutTheBoundsHasOneAndSixtyFour() {
        InstrumentEffectiveConfig ec = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5), Set.of(),
                null, RiskLimitsConfig.EMPTY, Set.of(), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT, 1L,
                QuotePresentation.SEALED, Map.of());
        assertThat(ec.rfqDealersPerRequestMin()).isEqualTo(1);
        assertThat(ec.rfqDealersPerRequestMax()).isEqualTo(64);
        assertThat(ec.rfqQuotePresentation()).isEqualTo(QuotePresentation.SEALED);
        InstrumentEffectiveConfig oldest = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5),
                Set.of(), null, RiskLimitsConfig.EMPTY, Set.of(), Map.of());
        assertThat(oldest.rfqDealersPerRequestMin())
                .isEqualTo(InstrumentEffectiveConfig.DEFAULT_DEALERS_PER_REQUEST_MIN);
        assertThat(oldest.rfqDealersPerRequestMax())
                .isEqualTo(InstrumentEffectiveConfig.DEFAULT_DEALERS_PER_REQUEST_MAX);
    }

    @Test
    void overridesCarryTheBoundsAndEitherMakesThemNonEmpty() {
        InstrumentConfigOverrides min = new InstrumentConfigOverrides(null, null, null, null, null, null, null, null,
                null, null, null, 2, null);
        InstrumentConfigOverrides max = new InstrumentConfigOverrides(null, null, null, null, null, null, null, null,
                null, null, null, null, 9);
        assertThat(min.isEmpty()).isFalse();
        assertThat(max.isEmpty()).isFalse();
        assertThat(min.rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(max.rfqDealersPerRequestMax()).isEqualTo(9);
        assertThat(InstrumentConfigOverrides.NONE.rfqDealersPerRequestMin()).isNull();
        assertThat(InstrumentConfigOverrides.NONE.rfqDealersPerRequestMax()).isNull();
        InstrumentConfigOverrides legacy = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, QuotePresentation.SEALED);
        assertThat(legacy.rfqQuotePresentation()).isEqualTo(QuotePresentation.SEALED);
        assertThat(legacy.rfqDealersPerRequestMin()).isNull();
        assertThat(legacy.rfqDealersPerRequestMax()).isNull();
    }

    @Test
    void groupUpdateCountsEitherBoundAsAChangeAndTheLegacyFormKeepsThem() {
        FieldOverride<String> k = FieldOverride.keep();
        GroupUpdate min = new GroupUpdate(null, k, FieldOverride.keep(), FieldOverride.keep(), k,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(2),
                FieldOverride.keep());
        GroupUpdate max = new GroupUpdate(null, k, FieldOverride.keep(), FieldOverride.keep(), k,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.clear());
        assertThat(min.isEmpty()).isFalse();
        assertThat(max.isEmpty()).isFalse();
        GroupUpdate legacy = new GroupUpdate(null, k, FieldOverride.keep(), FieldOverride.keep(), k,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep());
        assertThat(legacy.isEmpty()).isTrue();
        assertThat(legacy.rfqDealersPerRequestMin().isKeep()).isTrue();
        assertThat(legacy.rfqDealersPerRequestMax().isKeep()).isTrue();
    }

    @Test
    void instrumentUpdateCountsEitherBoundAsAChangeAndTheLegacyFormKeepsThem() {
        InstrumentUpdate legacy = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null,
                null, null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep());
        assertThat(legacy.isEmpty()).isTrue();
        assertThat(legacy.rfqDealersPerRequestMin().isKeep()).isTrue();
        assertThat(legacy.rfqDealersPerRequestMax().isKeep()).isTrue();
        InstrumentUpdate max = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null,
                null, null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(5));
        assertThat(max.isEmpty()).isFalse();
        InstrumentUpdate min = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null,
                null, null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.clear(), FieldOverride.keep());
        assertThat(min.isEmpty()).isFalse();
    }

    @Test
    void groupWithersChangeOnlyTheirFieldAndKeepTheBounds() {
        InstrumentGroup g = group(2, 6);
        InstrumentGroup min = g.withRfqDealersPerRequestMin(3, 9L);
        assertThat(min.rfqDealersPerRequestMin()).isEqualTo(3);
        assertThat(min.rfqDealersPerRequestMax()).isEqualTo(6);
        assertThat(min.updatedAtNanos()).isEqualTo(9L);
        assertThat(min.rfqQuotePresentation()).isEqualTo(QuotePresentation.SEALED);
        InstrumentGroup max = g.withRfqDealersPerRequestMax(null, 9L);
        assertThat(max.rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(max.rfqDealersPerRequestMax()).isNull();
        for (final InstrumentGroup other : new InstrumentGroup[] {
            g.withName("N", 9L), g.withTradingScheduleJson("{}", 9L),
            g.withRfqQuoteWindow(Duration.ofSeconds(1), 9L),
            g.withRfqDealers(Set.of("D"), 9L), g.withRfqQuoteWindowType(RfqWindowType.MIN_DEALER, 9L),
            g.withRfqMinDealers(4, 9L), g.withPriceBasis(PriceBasis.PERCENT_OF_PAR, 9L),
            g.withContractMultiplier(5L, 9L), g.withRfqQuotePresentation(QuotePresentation.LIVE, 9L),
            g.withPriceBandJson("{}", 9L), g.withRiskLimits(RiskLimitsConfig.EMPTY, 9L),
            g.withSessionTypeEligibility(Set.of(TradingMode.RFQ), 9L)}) {
            assertThat(other.rfqDealersPerRequestMin()).isEqualTo(2);
            assertThat(other.rfqDealersPerRequestMax()).isEqualTo(6);
        }
    }

    @Test
    void legacyGroupAndRequestFormsHaveNoBounds() {
        InstrumentGroup legacy = new InstrumentGroup("G", "Group", null, null, null, null, null, null,
                RfqWindowType.TIMER, 2, PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 1L, 2L);
        assertThat(legacy.rfqQuotePresentation()).isEqualTo(QuotePresentation.SEALED);
        assertThat(legacy.rfqDealersPerRequestMin()).isNull();
        assertThat(legacy.rfqDealersPerRequestMax()).isNull();
        NewGroupRequest request = new NewGroupRequest("G", "Group", null, null, null, null, null, null, null, null,
                null, null, QuotePresentation.SEALED);
        assertThat(request.rfqDealersPerRequestMin()).isNull();
        assertThat(request.rfqDealersPerRequestMax()).isNull();
        NewGroupRequest full = new NewGroupRequest("G", "Group", null, null, null, null, null, null, null, null,
                null, null, null, 2, 3);
        assertThat(full.rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(full.rfqDealersPerRequestMax()).isEqualTo(3);
    }

    @Test
    void newInstrumentRequestCarriesOverridesOrNone() {
        NewInstrumentRequest legacy = new NewInstrumentRequest(1, "A", 1L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L, 0L,
                false, null, 0, 0L, null, null);
        assertThat(legacy.configOverrides()).isNull();
        assertThat(legacy.configOverridesOrNone()).isEqualTo(InstrumentConfigOverrides.NONE);
        InstrumentConfigOverrides overrides = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, 2, 4);
        NewInstrumentRequest full = new NewInstrumentRequest(1, "A", 1L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L, 0L,
                false, null, 0, 0L, null, null, overrides);
        assertThat(full.configOverridesOrNone()).isEqualTo(overrides);
    }
}
