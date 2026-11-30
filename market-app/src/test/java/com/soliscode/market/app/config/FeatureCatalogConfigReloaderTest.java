/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.EnumSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0181 (Feature 040 Rule NEG-5): a reload that adds or removes `OE_DIALECT_NEGOTIATION` is only
/// said to wait for the next start; one that leaves it alone says nothing.
@Tag("unit")
class FeatureCatalogConfigReloaderTest {

    @Test
    @DisplayName("a reload is warned of only when it leaves negotiation otherwise than at start-up")
    void aReloadIsWarnedOfOnlyWhenItLeavesNegotiationOtherwiseThanAtStartUp() {
        MarketFeatureSet on = set(EnumSet.of(SessionLayerFeature.OE_DIALECT_NEGOTIATION));
        MarketFeatureSet off = set(EnumSet.noneOf(SessionLayerFeature.class));

        assertThat(FeatureCatalogConfigReloader.warnIfStartUpOnly(true, off))
                .isEqualTo("market.features.session-layer: OE_DIALECT_NEGOTIATION removed takes effect at the "
                        + "next start; order-entry dialect negotiation stays on until then");
        assertThat(FeatureCatalogConfigReloader.warnIfStartUpOnly(false, on)).contains("added").contains("stays off");
        // On at start-up, removed and put back: as at start-up, nothing to say.
        assertThat(FeatureCatalogConfigReloader.warnIfStartUpOnly(true, on)).isNull();
        assertThat(FeatureCatalogConfigReloader.warnIfStartUpOnly(false, off)).isNull();
    }

    private static MarketFeatureSet set(final EnumSet<SessionLayerFeature> sessionLayer) {
        return new MarketFeatureSet(EnumSet.noneOf(OrderTypeFeature.class), EnumSet.noneOf(TifFeature.class),
                EnumSet.noneOf(SideFeature.class), EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.noneOf(ExecInstFeature.class), EnumSet.noneOf(MassOpFeature.class),
                EnumSet.noneOf(QuoteFeature.class), EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class), EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class), sessionLayer, EnumSet.noneOf(AuxChannelFeature.class));
    }
}
