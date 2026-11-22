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

/// T-0314 (RQ-14): the group-able field RFQ_DEALER_FEEDBACK on every type that carries the group-able
/// set, the forms built before T-0314, and what each level tells.
@Tag("unit")
class RfqDealerFeedbackFieldsTest {

    @Test
    void theFieldHasAStableNameAndType() {
        assertThat(GroupableField.RFQ_DEALER_FEEDBACK.name()).isEqualTo("RFQ_DEALER_FEEDBACK");
        assertThat(GroupableField.RFQ_DEALER_FEEDBACK.type()).isEqualTo(RfqDealerFeedback.class);
    }

    @Test
    void eachLevelSaysWhatItTells() {
        assertThat(RfqDealerFeedback.NONE.toldDoneAway()).isFalse();
        assertThat(RfqDealerFeedback.TRADED_AWAY.toldDoneAway()).isTrue();
        assertThat(RfqDealerFeedback.TRADED_AWAY.namesTheCover()).isFalse();
        assertThat(RfqDealerFeedback.COVER.namesTheCover()).isTrue();
        assertThat(RfqDealerFeedback.COVER.givesThePrice()).isFalse();
        assertThat(RfqDealerFeedback.BEST.namesTheCover()).isTrue();
        assertThat(RfqDealerFeedback.BEST.givesThePrice()).isTrue();
    }

    @Test
    void effectiveConfigReturnsTheLevelAndIsTradedAwayWhenBuiltWithoutIt() {
        InstrumentEffectiveConfig ec = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5), Set.of(),
                null, RiskLimitsConfig.EMPTY, Set.of(TradingMode.RFQ), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT,
                1L, QuotePresentation.LIVE, 2, 7, RfqDisclosure.POST_TRADE, 3, RfqDealerFeedback.COVER, Map.of());
        assertThat(ec.value(GroupableField.RFQ_DEALER_FEEDBACK)).isEqualTo(RfqDealerFeedback.COVER);
        assertThat(ec.rfqAnonymousMinDealers()).isEqualTo(3);

        InstrumentEffectiveConfig before = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5),
                Set.of(), null, RiskLimitsConfig.EMPTY, Set.of(), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT, 1L,
                QuotePresentation.SEALED, 2, 5, RfqDisclosure.FULL_DISCLOSURE, 4, Map.of());
        assertThat(before.rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.TRADED_AWAY);
        assertThat(before.rfqDisclosure()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
    }

    @Test
    void overridesCarryTheLevelAndItMakesThemNonEmpty() {
        InstrumentConfigOverrides level = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, RfqDealerFeedback.NONE);
        assertThat(level.isEmpty()).isFalse();
        assertThat(level.rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.NONE);
        assertThat(InstrumentConfigOverrides.NONE.rfqDealerFeedback()).isNull();
        InstrumentConfigOverrides before = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, RfqDisclosure.POST_TRADE, 2);
        assertThat(before.rfqDisclosure()).isEqualTo(RfqDisclosure.POST_TRADE);
        assertThat(before.rfqDealerFeedback()).isNull();
    }

    @Test
    void aGroupCarriesTheLevelThroughItsCopiesAndTheFormBeforeHasNone() {
        InstrumentGroup group = new InstrumentGroup("G", "Group", null, null, null, null, null, null,
                RfqWindowType.TIMER, 2, PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 2, 6,
                RfqDisclosure.ANONYMOUS, 2, RfqDealerFeedback.BEST, 1L, 2L);
        assertThat(group.withName("H", 3L).rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.BEST);
        assertThat(group.withRfqDisclosure(null, 3L).rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.BEST);
        assertThat(group.withRfqAnonymousMinDealers(null, 3L).rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.BEST);
        InstrumentGroup cleared = group.withRfqDealerFeedback(null, 4L);
        assertThat(cleared.rfqDealerFeedback()).isNull();
        assertThat(cleared.rfqAnonymousMinDealers()).isEqualTo(2);
        assertThat(cleared.updatedAtNanos()).isEqualTo(4L);
        InstrumentGroup before = new InstrumentGroup("G", "Group", null, null, null, null, null, null,
                RfqWindowType.TIMER, 2, PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 2, 6,
                RfqDisclosure.ANONYMOUS, 2, 1L, 2L);
        assertThat(before.rfqDealerFeedback()).isNull();
    }

    @Test
    void updatesCountTheLevelAsAChangeAndTheFormsBeforeKeepIt() {
        GroupUpdate group = new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(RfqDealerFeedback.COVER));
        assertThat(group.isEmpty()).isFalse();
        GroupUpdate groupBefore = new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep());
        assertThat(groupBefore.rfqDealerFeedback().isKeep()).isTrue();
        assertThat(groupBefore.isEmpty()).isTrue();

        InstrumentUpdate inst = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null,
                null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.clear());
        assertThat(inst.isEmpty()).isFalse();

        NewGroupRequest request = new NewGroupRequest("G", "G", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, RfqDealerFeedback.NONE);
        assertThat(request.rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.NONE);
        NewGroupRequest requestBefore = new NewGroupRequest("G", "G", null, null, null, null, null, null, null, null,
                null, null, null, null, null, RfqDisclosure.POST_TRADE, 3);
        assertThat(requestBefore.rfqDealerFeedback()).isNull();
    }
}
