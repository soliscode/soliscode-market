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

/// T-0361: the group-able field RFQ_QUOTE_LIFE on every type that carries the group-able set, the forms
/// built before T-0361, and what each quote life does.
@Tag("unit")
class RfqQuoteLifeFieldsTest {

    @Test
    void theFieldHasAStableNameAndType() {
        assertThat(GroupableField.RFQ_QUOTE_LIFE.name()).isEqualTo("RFQ_QUOTE_LIFE");
        assertThat(GroupableField.RFQ_QUOTE_LIFE.type()).isEqualTo(RfqQuoteLife.class);
    }

    @Test
    void onlyEndAtCloseEndsAQuoteAtTheClose() {
        assertThat(RfqQuoteLife.PAST_CLOSE.endsAtClose()).isFalse();
        assertThat(RfqQuoteLife.END_AT_CLOSE.endsAtClose()).isTrue();
    }

    @Test
    void effectiveConfigReturnsTheQuoteLifeAndIsPastCloseWhenBuiltWithoutIt() {
        InstrumentEffectiveConfig ec = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5), Set.of(),
                null, RiskLimitsConfig.EMPTY, Set.of(TradingMode.RFQ), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT,
                1L, QuotePresentation.LIVE, 2, 7, RfqDisclosure.POST_TRADE, 3, RfqDealerFeedback.COVER, false, 40L,
                RfqQuoteLife.END_AT_CLOSE, Map.of());
        assertThat(ec.value(GroupableField.RFQ_QUOTE_LIFE)).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        assertThat(ec.rfqMinQuoteSize()).isEqualTo(40L);

        InstrumentEffectiveConfig before = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5),
                Set.of(), null, RiskLimitsConfig.EMPTY, Set.of(), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT, 1L,
                QuotePresentation.SEALED, 2, 5, RfqDisclosure.FULL_DISCLOSURE, 4, RfqDealerFeedback.NONE, true, 25L,
                Map.of());
        assertThat(before.rfqQuoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);
        assertThat(before.rfqMinQuoteSize()).isEqualTo(25L);
    }

    @Test
    void overridesCarryTheQuoteLifeAndItMakesThemNonEmpty() {
        InstrumentConfigOverrides life = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, RfqQuoteLife.END_AT_CLOSE);
        assertThat(life.isEmpty()).isFalse();
        assertThat(life.rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        assertThat(InstrumentConfigOverrides.NONE.rfqQuoteLife()).isNull();
        InstrumentConfigOverrides before = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, 30L);
        assertThat(before.rfqMinQuoteSize()).isEqualTo(30L);
        assertThat(before.rfqQuoteLife()).isNull();
    }

    @Test
    void aGroupCarriesTheQuoteLifeThroughItsCopiesAndTheFormBeforeHasNone() {
        InstrumentGroup group = new InstrumentGroup("G", "Group", null, null, null, null, null, null,
                RfqWindowType.TIMER, 2, PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 2, 6,
                RfqDisclosure.ANONYMOUS, 2, RfqDealerFeedback.BEST, false, 10L, RfqQuoteLife.END_AT_CLOSE, 1L, 2L);
        assertThat(group.withName("H", 3L).rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        assertThat(group.withRfqMinQuoteSize(null, 3L).rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        assertThat(group.withRfqShowSizeToDealers(true, 3L).rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        assertThat(group.withRfqDealersPerRequestMin(1, 3L).rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        InstrumentGroup cleared = group.withRfqQuoteLife(null, 4L);
        assertThat(cleared.rfqQuoteLife()).isNull();
        assertThat(cleared.rfqMinQuoteSize()).isEqualTo(10L);
        assertThat(cleared.updatedAtNanos()).isEqualTo(4L);
        InstrumentGroup before = new InstrumentGroup("G", "Group", null, null, null, null, null, null,
                RfqWindowType.TIMER, 2, PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 2, 6,
                RfqDisclosure.ANONYMOUS, 2, RfqDealerFeedback.BEST, false, 10L, 1L, 2L);
        assertThat(before.rfqQuoteLife()).isNull();
        assertThat(before.rfqMinQuoteSize()).isEqualTo(10L);
    }

    @Test
    void updatesCountTheQuoteLifeAsAChangeAndTheFormsBeforeKeepIt() {
        GroupUpdate group = new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(RfqQuoteLife.END_AT_CLOSE));
        assertThat(group.isEmpty()).isFalse();
        GroupUpdate groupBefore = new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep());
        assertThat(groupBefore.rfqQuoteLife().isKeep()).isTrue();
        assertThat(groupBefore.isEmpty()).isTrue();

        InstrumentUpdate inst = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null,
                null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.clear());
        assertThat(inst.isEmpty()).isFalse();
        InstrumentUpdate instBefore = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null,
                null, null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep());
        assertThat(instBefore.rfqQuoteLife().isKeep()).isTrue();
        assertThat(instBefore.isEmpty()).isTrue();

        NewGroupRequest request = new NewGroupRequest("G", "G", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, RfqQuoteLife.PAST_CLOSE);
        assertThat(request.rfqQuoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);
        NewGroupRequest requestBefore = new NewGroupRequest("G", "G", null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, 5L);
        assertThat(requestBefore.rfqMinQuoteSize()).isEqualTo(5L);
        assertThat(requestBefore.rfqQuoteLife()).isNull();
    }
}
