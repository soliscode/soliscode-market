/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0312 (RQ-12): the group-able field RFQ_SHOW_SIZE_TO_DEALERS on every type that carries the group-able
/// set, the forms built before T-0312, and the best-execution record's trade side.
@Tag("unit")
class RfqShowSizeFieldsTest {

    @Test
    @DisplayName("the field has a stable name and type")
    void theFieldHasAStableNameAndType() {
        assertThat(GroupableField.RFQ_SHOW_SIZE_TO_DEALERS.name()).isEqualTo("RFQ_SHOW_SIZE_TO_DEALERS");
        assertThat(GroupableField.RFQ_SHOW_SIZE_TO_DEALERS.type()).isEqualTo(Boolean.class);
    }

    @Test
    @DisplayName("the effective config returns the setting and shows the size when built without it")
    void effectiveConfigReturnsTheSettingAndShowsTheSizeWhenBuiltWithoutIt() {
        InstrumentEffectiveConfig ec = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5), Set.of(),
                null, RiskLimitsConfig.EMPTY, Set.of(TradingMode.RFQ), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT,
                1L, QuotePresentation.LIVE, 2, 7, RfqDisclosure.POST_TRADE, 3, RfqDealerFeedback.COVER, false,
                Map.of());
        assertThat(ec.value(GroupableField.RFQ_SHOW_SIZE_TO_DEALERS)).isEqualTo(Boolean.FALSE);
        assertThat(ec.rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.COVER);

        InstrumentEffectiveConfig before = new InstrumentEffectiveConfig(1, "G", null, Duration.ofSeconds(5),
                Set.of(), null, RiskLimitsConfig.EMPTY, Set.of(), RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT, 1L,
                QuotePresentation.SEALED, 2, 5, RfqDisclosure.FULL_DISCLOSURE, 4, RfqDealerFeedback.BEST, Map.of());
        assertThat(before.rfqShowSizeToDealers()).isTrue();
        assertThat(before.value(GroupableField.RFQ_SHOW_SIZE_TO_DEALERS)).isEqualTo(Boolean.TRUE);
        assertThat(before.rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.BEST);
    }

    @Test
    @DisplayName("overrides carry the setting and it makes them non-empty")
    void overridesCarryTheSettingAndItMakesThemNonEmpty() {
        InstrumentConfigOverrides hidden = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, Boolean.FALSE);
        assertThat(hidden.isEmpty()).isFalse();
        assertThat(hidden.rfqShowSizeToDealers()).isFalse();
        assertThat(InstrumentConfigOverrides.NONE.rfqShowSizeToDealers()).isNull();
        InstrumentConfigOverrides before = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, RfqDealerFeedback.NONE);
        assertThat(before.rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.NONE);
        assertThat(before.rfqShowSizeToDealers()).isNull();
    }

    @Test
    @DisplayName("a group carries the setting through its copies and the form before has none")
    void aGroupCarriesTheSettingThroughItsCopiesAndTheFormBeforeHasNone() {
        InstrumentGroup group = new InstrumentGroup("G", "Group", null, null, null, null, null, null,
                RfqWindowType.TIMER, 2, PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 2, 6,
                RfqDisclosure.ANONYMOUS, 2, RfqDealerFeedback.BEST, Boolean.FALSE, 1L, 2L);
        assertThat(group.withName("H", 3L).rfqShowSizeToDealers()).isFalse();
        assertThat(group.withRfqDisclosure(null, 3L).rfqShowSizeToDealers()).isFalse();
        assertThat(group.withRfqDealerFeedback(null, 3L).rfqShowSizeToDealers()).isFalse();
        assertThat(group.withRfqAnonymousMinDealers(null, 3L).rfqShowSizeToDealers()).isFalse();
        InstrumentGroup shown = group.withRfqShowSizeToDealers(Boolean.TRUE, 4L);
        assertThat(shown.rfqShowSizeToDealers()).isTrue();
        assertThat(shown.rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.BEST);
        assertThat(shown.updatedAtNanos()).isEqualTo(4L);
        assertThat(group.withRfqShowSizeToDealers(null, 5L).rfqShowSizeToDealers()).isNull();
        InstrumentGroup before = new InstrumentGroup("G", "Group", null, null, null, null, null, null,
                RfqWindowType.TIMER, 2, PriceBasis.PER_UNIT, 3L, QuotePresentation.SEALED, 2, 6,
                RfqDisclosure.ANONYMOUS, 2, RfqDealerFeedback.COVER, 1L, 2L);
        assertThat(before.rfqShowSizeToDealers()).isNull();
        assertThat(before.rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.COVER);
    }

    @Test
    @DisplayName("updates count the setting as a change and the forms before keep it")
    void updatesCountTheSettingAsAChangeAndTheFormsBeforeKeepIt() {
        GroupUpdate group = new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.set(Boolean.FALSE));
        assertThat(group.isEmpty()).isFalse();
        GroupUpdate groupBefore = new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep());
        assertThat(groupBefore.rfqShowSizeToDealers().isKeep()).isTrue();
        assertThat(groupBefore.isEmpty()).isTrue();

        InstrumentUpdate inst = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null,
                null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.clear());
        assertThat(inst.isEmpty()).isFalse();
        InstrumentUpdate instBefore = new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null,
                null, null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep());
        assertThat(instBefore.rfqShowSizeToDealers().isKeep()).isTrue();
        assertThat(instBefore.isEmpty()).isTrue();

        NewGroupRequest request = new NewGroupRequest("G", "G", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, Boolean.TRUE);
        assertThat(request.rfqShowSizeToDealers()).isTrue();
        NewGroupRequest requestBefore = new NewGroupRequest("G", "G", null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, RfqDealerFeedback.NONE);
        assertThat(requestBefore.rfqShowSizeToDealers()).isNull();
    }

    @Test
    @DisplayName("a best-execution record built before T-0312 has no trade side, and each code has its name")
    void aBestExecutionRecordBuiltBeforeHasNoTradeSide() {
        RfqBestExecution before = new RfqBestExecution(1L, 2L, 3, 2, 100L, 1, 4, 5, 6, 0, 0, "BEST_PRICE", 10L,
                11L, 12L, 2L, RfqBestExecutionView.OUTCOME_TRADED, "", 7L, 8L, 99L, 100L, 98L, 9L, 2, 2, 2, 2, 0, 0,
                false, null, null, null, List.of(), List.of());
        assertThat(before.tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_NONE);
        assertThat(before.tradeQuantity()).isEqualTo(100L);
        assertThat(before.coverPrice()).isEqualTo(98L);

        assertThat(RfqBestExecutionView.tradeSideOf(0)).isEqualTo(RfqBestExecutionView.TRADE_SIDE_BUY);
        assertThat(RfqBestExecutionView.tradeSideOf(1)).isEqualTo(RfqBestExecutionView.TRADE_SIDE_SELL);
        assertThat(RfqBestExecutionView.tradeSideName(RfqBestExecutionView.TRADE_SIDE_BUY)).isEqualTo("BUY");
        assertThat(RfqBestExecutionView.tradeSideName(RfqBestExecutionView.TRADE_SIDE_SELL)).isEqualTo("SELL");
        assertThat(RfqBestExecutionView.tradeSideName(RfqBestExecutionView.TRADE_SIDE_NONE)).isEqualTo("NONE");
    }
}
