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

/// T-0313 (RQ-13): the two group-able fields RFQ_DISCLOSURE and RFQ_ANONYMOUS_MIN_DEALERS, on every
/// type that carries the group-able set.
@Tag("unit")
class RfqDisclosureFieldsTest {

    private static InstrumentGroup group(final RfqDisclosure disclosure, final Integer min) {
        return new InstrumentGroup("G", "Group", null, null, null, null, null, null, RfqWindowType.TIMER, 2,
                PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 2, 6, disclosure, min, 1L, 2L);
    }

    private static FieldOverride<String> keep() {
        return FieldOverride.keep();
    }

    @Test
    void theFieldsHaveStableNamesAndTypes() {
        assertThat(GroupableField.RFQ_DISCLOSURE.name()).isEqualTo("RFQ_DISCLOSURE");
        assertThat(GroupableField.RFQ_ANONYMOUS_MIN_DEALERS.name()).isEqualTo("RFQ_ANONYMOUS_MIN_DEALERS");
        assertThat(GroupableField.RFQ_DISCLOSURE.type()).isEqualTo(RfqDisclosure.class);
        assertThat(GroupableField.RFQ_ANONYMOUS_MIN_DEALERS.type()).isEqualTo(Integer.class);
    }

    @Test
    void effectiveConfigReturnsEachFieldByField() {
        InstrumentEffectiveConfig ec = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5), Set.of(),
                null, RiskLimitsConfig.EMPTY, Set.of(TradingMode.RFQ), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT,
                1L, QuotePresentation.LIVE, 2, 7, RfqDisclosure.POST_TRADE, 3, Map.of());
        assertThat(ec.value(GroupableField.RFQ_DISCLOSURE)).isEqualTo(RfqDisclosure.POST_TRADE);
        assertThat(ec.value(GroupableField.RFQ_ANONYMOUS_MIN_DEALERS)).isEqualTo(3);
        assertThat(ec.rfqDealersPerRequestMax()).isEqualTo(7);
    }

    @Test
    void effectiveConfigBuiltWithoutTheFieldsIsAnonymousWithAMinimumOfOne() {
        InstrumentEffectiveConfig ec = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5), Set.of(),
                null, RiskLimitsConfig.EMPTY, Set.of(), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT, 1L,
                QuotePresentation.SEALED, 2, 5, Map.of());
        assertThat(ec.rfqDisclosure()).isEqualTo(RfqDisclosure.ANONYMOUS);
        assertThat(ec.rfqAnonymousMinDealers()).isEqualTo(InstrumentEffectiveConfig.DEFAULT_ANONYMOUS_MIN_DEALERS);
        assertThat(ec.rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(ec.rfqDealersPerRequestMax()).isEqualTo(5);
        InstrumentEffectiveConfig oldest = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5),
                Set.of(), null, RiskLimitsConfig.EMPTY, Set.of(), Map.of());
        assertThat(oldest.rfqDisclosure()).isEqualTo(RfqDisclosure.ANONYMOUS);
        assertThat(oldest.rfqAnonymousMinDealers()).isEqualTo(1);
    }

    @Test
    void overridesCarryTheFieldsAndEitherMakesThemNonEmpty() {
        InstrumentConfigOverrides model = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, RfqDisclosure.FULL_DISCLOSURE, null);
        InstrumentConfigOverrides min = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, 3);
        assertThat(model.isEmpty()).isFalse();
        assertThat(min.isEmpty()).isFalse();
        assertThat(model.rfqDisclosure()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
        assertThat(min.rfqAnonymousMinDealers()).isEqualTo(3);
        assertThat(InstrumentConfigOverrides.NONE.rfqDisclosure()).isNull();
        assertThat(InstrumentConfigOverrides.NONE.rfqAnonymousMinDealers()).isNull();
        InstrumentConfigOverrides legacy = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, 2, 4);
        assertThat(legacy.rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(legacy.rfqDealersPerRequestMax()).isEqualTo(4);
        assertThat(legacy.rfqDisclosure()).isNull();
        assertThat(legacy.rfqAnonymousMinDealers()).isNull();
    }

    @Test
    void groupUpdateCountsEitherFieldAsAChangeAndTheLegacyFormKeepsThem() {
        GroupUpdate model = new GroupUpdate(null, keep(), FieldOverride.keep(), FieldOverride.keep(), keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.set(RfqDisclosure.POST_TRADE), FieldOverride.keep());
        GroupUpdate min = new GroupUpdate(null, keep(), FieldOverride.keep(), FieldOverride.keep(), keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.clear());
        assertThat(model.isEmpty()).isFalse();
        assertThat(min.isEmpty()).isFalse();
        GroupUpdate legacy = new GroupUpdate(null, keep(), FieldOverride.keep(), FieldOverride.keep(), keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep());
        assertThat(legacy.isEmpty()).isTrue();
        assertThat(legacy.rfqDisclosure().isKeep()).isTrue();
        assertThat(legacy.rfqAnonymousMinDealers().isKeep()).isTrue();
    }

    @Test
    void instrumentUpdateCountsEitherFieldAsAChangeAndTheLegacyFormKeepsThem() {
        InstrumentUpdate legacy = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null,
                null, null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep());
        assertThat(legacy.isEmpty()).isTrue();
        assertThat(legacy.rfqDisclosure().isKeep()).isTrue();
        assertThat(legacy.rfqAnonymousMinDealers().isKeep()).isTrue();
        InstrumentUpdate model = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null,
                null, null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(RfqDisclosure.FULL_DISCLOSURE), FieldOverride.keep());
        assertThat(model.isEmpty()).isFalse();
        InstrumentUpdate min = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null,
                null, null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(4));
        assertThat(min.isEmpty()).isFalse();
    }

    @Test
    void groupWithersChangeOnlyTheirFieldAndKeepTheOthers() {
        InstrumentGroup g = group(RfqDisclosure.POST_TRADE, 3);
        InstrumentGroup model = g.withRfqDisclosure(RfqDisclosure.FULL_DISCLOSURE, 9L);
        assertThat(model.rfqDisclosure()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
        assertThat(model.rfqAnonymousMinDealers()).isEqualTo(3);
        assertThat(model.updatedAtNanos()).isEqualTo(9L);
        assertThat(model.rfqDealersPerRequestMax()).isEqualTo(6);
        InstrumentGroup min = g.withRfqAnonymousMinDealers(null, 9L);
        assertThat(min.rfqDisclosure()).isEqualTo(RfqDisclosure.POST_TRADE);
        assertThat(min.rfqAnonymousMinDealers()).isNull();
        for (final InstrumentGroup other : new InstrumentGroup[] {
            g.withName("N", 9L), g.withTradingScheduleJson("{}", 9L),
            g.withRfqQuoteWindow(Duration.ofSeconds(1), 9L),
            g.withRfqDealers(Set.of("D"), 9L), g.withRfqQuoteWindowType(RfqWindowType.MIN_DEALER, 9L),
            g.withRfqMinDealers(4, 9L), g.withPriceBasis(PriceBasis.PERCENT_OF_PAR, 9L),
            g.withContractMultiplier(5L, 9L), g.withRfqQuotePresentation(QuotePresentation.LIVE, 9L),
            g.withRfqDealersPerRequestMin(1, 9L), g.withRfqDealersPerRequestMax(8, 9L),
            g.withPriceBandJson("{}", 9L), g.withRiskLimits(RiskLimitsConfig.EMPTY, 9L),
            g.withSessionTypeEligibility(Set.of(TradingMode.RFQ), 9L)}) {
            assertThat(other.rfqDisclosure()).isEqualTo(RfqDisclosure.POST_TRADE);
            assertThat(other.rfqAnonymousMinDealers()).isEqualTo(3);
        }
    }

    @Test
    void legacyGroupAndRequestFormsHaveNoModelOrMinimum() {
        InstrumentGroup legacy = new InstrumentGroup("G", "Group", null, null, null, null, null, null,
                RfqWindowType.TIMER, 2, PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 2, 5, 1L, 2L);
        assertThat(legacy.rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(legacy.rfqDisclosure()).isNull();
        assertThat(legacy.rfqAnonymousMinDealers()).isNull();
        NewGroupRequest request = new NewGroupRequest("G", "Group", null, null, null, null, null, null, null, null,
                null, null, null, 2, 3);
        assertThat(request.rfqDealersPerRequestMax()).isEqualTo(3);
        assertThat(request.rfqDisclosure()).isNull();
        assertThat(request.rfqAnonymousMinDealers()).isNull();
        NewGroupRequest full = new NewGroupRequest("G", "Group", null, null, null, null, null, null, null, null,
                null, null, null, null, null, RfqDisclosure.ANONYMOUS, 4);
        assertThat(full.rfqDisclosure()).isEqualTo(RfqDisclosure.ANONYMOUS);
        assertThat(full.rfqAnonymousMinDealers()).isEqualTo(4);
    }

    @Test
    void theModelsSayWhenTheyNameTheOtherSide() {
        assertThat(RfqDisclosure.FULL_DISCLOSURE.namesWhileQuoting()).isTrue();
        assertThat(RfqDisclosure.POST_TRADE.namesWhileQuoting()).isFalse();
        assertThat(RfqDisclosure.ANONYMOUS.namesWhileQuoting()).isFalse();
        assertThat(RfqDisclosure.FULL_DISCLOSURE.namesOnTheFill()).isTrue();
        assertThat(RfqDisclosure.POST_TRADE.namesOnTheFill()).isTrue();
        assertThat(RfqDisclosure.ANONYMOUS.namesOnTheFill()).isFalse();
    }
}
