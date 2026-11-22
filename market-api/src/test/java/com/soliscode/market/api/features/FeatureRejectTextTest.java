/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class FeatureRejectTextTest {

    @Test
    @DisplayName("implemented value disabled message")
    void implementedValueDisabledMessage() {
        // OrderTypeFeature.LIMIT is implemented; rejection text uses
        // the "not enabled at this venue" vocabulary.
        String text = FeatureRejectText.forValue(OrderTypeFeature.LIMIT);
        assertThat(text).isEqualTo("Feature ORDER_TYPES.LIMIT is not enabled at this venue");
    }

    @Test
    @DisplayName("unimplemented value names task and states not implemented")
    void unimplementedValueNamesTaskAndStatesNotImplemented() {
        // QuoteFeature.MASS_QUOTE is Unimplemented(T-0032) — quote-stream
        // engine deferred. (Was ExecInstFeature.SUSPEND until T-0045
        // flipped that to Implemented.)
        String text = FeatureRejectText.forValue(QuoteFeature.MASS_QUOTE);
        assertThat(text).isEqualTo(
                "Feature QUOTE_MANAGEMENT.MASS_QUOTE is not yet implemented (T-0032); "
                        + "requests will be rejected");
    }

    @Test
    void perCategoryNamesAreScreamingSnakeCase() {
        // The vocabulary anchor: {CATEGORY}.{VALUE} — both
        // SCREAMING_SNAKE_CASE so operators can grep their
        // market.features config.
        assertThat(FeatureRejectText.forValue(SideFeature.BUY))
                .isEqualTo("Feature SIDES.BUY is not enabled at this venue");
        assertThat(FeatureRejectText.forValue(QuoteFeature.RFQ))
                .isEqualTo("Feature QUOTE_MANAGEMENT.RFQ is not enabled at this venue");
    }

    @Test
    @DisplayName("category and name overload matches object overload")
    void categoryAndNameOverloadMatchesObjectOverload() {
        String fromObject = FeatureRejectText.forValue(QuoteFeature.MASS_QUOTE);
        String fromParts = FeatureRejectText.forValue(
                FeatureCategory.QUOTE_MANAGEMENT, "MASS_QUOTE",
                FeatureStatus.unimplemented("T-0032"));
        assertThat(fromObject).isEqualTo(fromParts);
    }

    @Test
    void unimplementedTaskIdAppearsInText() {
        String t = FeatureRejectText.forValue(QuoteFeature.MASS_QUOTE);
        assertThat(t).contains("T-0032");
    }

    @Test
    @DisplayName("incremental market data reject text is canonical t0035")
    void incrementalMarketDataRejectTextIsCanonicalT0035() {
        // T-0035 wired `MarketDataFIXAcceptor.sendRequestRejectInt(..., 99,
        // FeatureRejectText.forValue(MarketDataFeature.INCREMENTAL))` as the
        // catalog-driven rejection for `35=V MDUpdateType=1` when the venue
        // has INCREMENTAL disabled. Lock the exact text so the
        // participant-facing reject vocabulary cannot drift silently.
        String t = FeatureRejectText.forValue(MarketDataFeature.INCREMENTAL);
        assertThat(t).isEqualTo("Feature MARKET_DATA.INCREMENTAL is not enabled at this venue");
    }
}
