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

/// T-0358: the group-able field RFQ_MIN_QUOTE_SIZE on every type that carries the group-able set, and the
/// forms built before T-0358.
@Tag("unit")
class RfqMinQuoteSizeFieldsTest {

    @Test
    @DisplayName("the field has a stable name and type")
    void theFieldHasAStableNameAndType() {
        assertThat(GroupableField.RFQ_MIN_QUOTE_SIZE.name()).isEqualTo("RFQ_MIN_QUOTE_SIZE");
        assertThat(GroupableField.RFQ_MIN_QUOTE_SIZE.type()).isEqualTo(Long.class);
    }

    @Test
    @DisplayName("the effective config returns the minimum and has none when built without it")
    void effectiveConfigReturnsTheMinimumAndHasNoneWhenBuiltWithoutIt() {
        InstrumentEffectiveConfig ec = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5), Set.of(),
                null, RiskLimitsConfig.EMPTY, Set.of(TradingMode.RFQ), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT,
                1L, QuotePresentation.LIVE, 2, 7, RfqDisclosure.POST_TRADE, 3, RfqDealerFeedback.COVER, false, 250L,
                Map.of());
        assertThat(ec.value(GroupableField.RFQ_MIN_QUOTE_SIZE)).isEqualTo(250L);
        assertThat(ec.rfqShowSizeToDealers()).isFalse();

        InstrumentEffectiveConfig before = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5),
                Set.of(), null, RiskLimitsConfig.EMPTY, Set.of(), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT, 1L,
                QuotePresentation.SEALED, 2, 5, RfqDisclosure.FULL_DISCLOSURE, 4, RfqDealerFeedback.BEST, false,
                Map.of());
        assertThat(before.rfqMinQuoteSize()).isZero();
        assertThat(before.value(GroupableField.RFQ_MIN_QUOTE_SIZE)).isEqualTo(0L);
        assertThat(before.rfqShowSizeToDealers()).isFalse();

        InstrumentEffectiveConfig older = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5),
                Set.of(), null, RiskLimitsConfig.EMPTY, Set.of(), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT, 1L,
                QuotePresentation.SEALED, 2, 5, RfqDisclosure.FULL_DISCLOSURE, 4, RfqDealerFeedback.BEST, Map.of());
        assertThat(older.rfqMinQuoteSize()).isZero();
        assertThat(older.rfqShowSizeToDealers()).isTrue();
    }

    @Test
    @DisplayName("overrides carry the minimum and it makes them non-empty")
    void overridesCarryTheMinimumAndItMakesThemNonEmpty() {
        InstrumentConfigOverrides min = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, 100L);
        assertThat(min.isEmpty()).isFalse();
        assertThat(min.rfqMinQuoteSize()).isEqualTo(100L);
        assertThat(InstrumentConfigOverrides.NONE.rfqMinQuoteSize()).isNull();
        InstrumentConfigOverrides before = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, Boolean.FALSE);
        assertThat(before.rfqShowSizeToDealers()).isFalse();
        assertThat(before.rfqMinQuoteSize()).isNull();
    }

    @Test
    @DisplayName("a group carries the minimum through its copies and the form before has none")
    void aGroupCarriesTheMinimumThroughItsCopiesAndTheFormBeforeHasNone() {
        InstrumentGroup group = new InstrumentGroup("G", "Group", null, null, null, null, null, null,
                RfqWindowType.TIMER, 2, PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 2, 6,
                RfqDisclosure.ANONYMOUS, 2, RfqDealerFeedback.BEST, Boolean.FALSE, 500L, 1L, 2L);
        assertThat(group.withName("H", 3L).rfqMinQuoteSize()).isEqualTo(500L);
        assertThat(group.withRfqDisclosure(null, 3L).rfqMinQuoteSize()).isEqualTo(500L);
        assertThat(group.withRfqDealerFeedback(null, 3L).rfqMinQuoteSize()).isEqualTo(500L);
        assertThat(group.withRfqShowSizeToDealers(null, 3L).rfqMinQuoteSize()).isEqualTo(500L);
        InstrumentGroup changed = group.withRfqMinQuoteSize(50L, 4L);
        assertThat(changed.rfqMinQuoteSize()).isEqualTo(50L);
        assertThat(changed.rfqShowSizeToDealers()).isFalse();
        assertThat(changed.updatedAtNanos()).isEqualTo(4L);
        assertThat(group.withRfqMinQuoteSize(null, 5L).rfqMinQuoteSize()).isNull();
        InstrumentGroup before = new InstrumentGroup("G", "Group", null, null, null, null, null, null,
                RfqWindowType.TIMER, 2, PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 2, 6,
                RfqDisclosure.ANONYMOUS, 2, RfqDealerFeedback.COVER, Boolean.TRUE, 1L, 2L);
        assertThat(before.rfqMinQuoteSize()).isNull();
        assertThat(before.rfqShowSizeToDealers()).isTrue();
    }

    @Test
    @DisplayName("updates count the minimum as a change and the forms before keep it")
    void updatesCountTheMinimumAsAChangeAndTheFormsBeforeKeepIt() {
        GroupUpdate group = new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(10L));
        assertThat(group.isEmpty()).isFalse();
        GroupUpdate groupBefore = new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep());
        assertThat(groupBefore.rfqMinQuoteSize().isKeep()).isTrue();
        assertThat(groupBefore.isEmpty()).isTrue();

        InstrumentUpdate inst = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null,
                null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.clear());
        assertThat(inst.isEmpty()).isFalse();
        InstrumentUpdate instBefore = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null,
                null, null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep());
        assertThat(instBefore.rfqMinQuoteSize().isKeep()).isTrue();
        assertThat(instBefore.isEmpty()).isTrue();

        NewGroupRequest request = new NewGroupRequest("G", "G", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, 25L);
        assertThat(request.rfqMinQuoteSize()).isEqualTo(25L);
        NewGroupRequest requestBefore = new NewGroupRequest("G", "G", null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, Boolean.FALSE);
        assertThat(requestBefore.rfqMinQuoteSize()).isNull();
        assertThat(requestBefore.rfqShowSizeToDealers()).isFalse();
    }
}
