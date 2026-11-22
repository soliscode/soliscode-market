/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/// [MarketFeatureSet#supports(CatalogValue)] answers for a value of every category as the typed
/// accessor of its category does.
@Tag("unit")
class MarketFeatureSetCatalogValueTest {

    private static final List<CatalogValue> ONE_OF_EACH = List.of(
            OrderTypeFeature.values()[0], TifFeature.values()[0], SideFeature.values()[0],
            PegTypeFeature.values()[0], ExecInstFeature.values()[0], MassOpFeature.values()[0],
            QuoteFeature.values()[0], CrossMultilegFeature.values()[0], PostTradeFeature.values()[0],
            MarketDataFeature.values()[0], PreTradeFeature.values()[0], SessionLayerFeature.values()[0],
            AuxChannelFeature.values()[0]);

    @Test
    @DisplayName("a value of each category is supported when its category enables it")
    void aValueOfEachCategoryIsSupportedWhenEnabled() {
        MarketFeatureSet all = new MarketFeatureSet(
                EnumSet.allOf(OrderTypeFeature.class), EnumSet.allOf(TifFeature.class),
                EnumSet.allOf(SideFeature.class), EnumSet.allOf(PegTypeFeature.class),
                EnumSet.allOf(ExecInstFeature.class), EnumSet.allOf(MassOpFeature.class),
                EnumSet.allOf(QuoteFeature.class), EnumSet.allOf(CrossMultilegFeature.class),
                EnumSet.allOf(PostTradeFeature.class), EnumSet.allOf(MarketDataFeature.class),
                EnumSet.allOf(PreTradeFeature.class), EnumSet.allOf(SessionLayerFeature.class),
                EnumSet.allOf(AuxChannelFeature.class));
        MarketFeatureSet none = MarketFeatureSet.empty();
        for (final CatalogValue v : ONE_OF_EACH) {
            assertThat(all.supports(v)).as("%s enabled", v).isTrue();
            assertThat(none.supports(v)).as("%s disabled", v).isFalse();
        }
    }

    @Test
    @DisplayName("a value of no known category is refused")
    void aValueOfNoKnownCategoryIsRefused() {
        CatalogValue stranger = new CatalogValue() {
            @Override
            public FeatureStatus status() {
                return OrderTypeFeature.LIMIT.status();
            }

            @Override
            public FeatureCategory category() {
                return OrderTypeFeature.LIMIT.category();
            }

            @Override
            public String name() {
                return "STRANGER";
            }
        };
        assertThatIllegalArgumentException().isThrownBy(() -> MarketFeatureSet.empty().supports(stranger))
                .withMessageStartingWith("Unknown CatalogValue subtype: ");
    }
}
