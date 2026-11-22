/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

@Tag("unit")
class MarketFeatureSetTest {

    @Test
    @DisplayName("empty returns all empty categories")
    void emptyReturnsAllEmptyCategories() {
        MarketFeatureSet set = MarketFeatureSet.empty();
        assertThat(set.orderTypes()).isEmpty();
        assertThat(set.timeInForce()).isEmpty();
        assertThat(set.sides()).isEmpty();
        assertThat(set.pegTypes()).isEmpty();
        assertThat(set.execInst()).isEmpty();
        assertThat(set.massOperations()).isEmpty();
        assertThat(set.quoteManagement()).isEmpty();
        assertThat(set.crossAndMultileg()).isEmpty();
        assertThat(set.postTrade()).isEmpty();
        assertThat(set.marketData()).isEmpty();
        assertThat(set.preTrade()).isEmpty();
        assertThat(set.sessionLayer()).isEmpty();
        assertThat(set.auxChannels()).isEmpty();
    }

    @Test
    @DisplayName("supports returns true for enabled value on each category")
    void supportsReturnsTrueForEnabledValueOnEachCategory() {
        MarketFeatureSet set = new MarketFeatureSet(
                EnumSet.of(OrderTypeFeature.LIMIT),
                EnumSet.of(TifFeature.DAY),
                EnumSet.of(SideFeature.BUY),
                EnumSet.of(PegTypeFeature.PRIMARY),
                EnumSet.of(ExecInstFeature.AON),
                EnumSet.of(MassOpFeature.MASS_CANCEL),
                EnumSet.of(QuoteFeature.RFQ),
                EnumSet.of(CrossMultilegFeature.CROSS),
                EnumSet.of(PostTradeFeature.ALLOCATION),
                EnumSet.of(MarketDataFeature.SNAPSHOT),
                EnumSet.of(PreTradeFeature.PRICE_BAND),
                EnumSet.of(SessionLayerFeature.RESEND_REQUEST),
                EnumSet.of(AuxChannelFeature.DROP_COPY));
        assertThat(set.supports(OrderTypeFeature.LIMIT)).isTrue();
        assertThat(set.supports(TifFeature.DAY)).isTrue();
        assertThat(set.supports(SideFeature.BUY)).isTrue();
        assertThat(set.supports(PegTypeFeature.PRIMARY)).isTrue();
        assertThat(set.supports(ExecInstFeature.AON)).isTrue();
        assertThat(set.supports(MassOpFeature.MASS_CANCEL)).isTrue();
        assertThat(set.supports(QuoteFeature.RFQ)).isTrue();
        assertThat(set.supports(CrossMultilegFeature.CROSS)).isTrue();
        assertThat(set.supports(PostTradeFeature.ALLOCATION)).isTrue();
        assertThat(set.supports(MarketDataFeature.SNAPSHOT)).isTrue();
        assertThat(set.supports(PreTradeFeature.PRICE_BAND)).isTrue();
        assertThat(set.supports(SessionLayerFeature.RESEND_REQUEST)).isTrue();
        assertThat(set.supports(AuxChannelFeature.DROP_COPY)).isTrue();
    }

    @Test
    @DisplayName("supports returns false for disabled value")
    void supportsReturnsFalseForDisabledValue() {
        MarketFeatureSet set = MarketFeatureSet.empty();
        assertThat(set.supports(OrderTypeFeature.LIMIT)).isFalse();
        assertThat(set.supports(TifFeature.DAY)).isFalse();
        assertThat(set.supports(QuoteFeature.RFQ)).isFalse();
        assertThat(set.supports(MarketDataFeature.INCREMENTAL)).isFalse();
        assertThat(set.supports(AuxChannelFeature.DROP_COPY)).isFalse();
    }

    @Test
    void genericSupportsCatalogValueDispatchesToTypedOverload() {
        MarketFeatureSet set = new MarketFeatureSet(
                EnumSet.of(OrderTypeFeature.STOP_LIMIT),
                EnumSet.noneOf(TifFeature.class),
                EnumSet.noneOf(SideFeature.class),
                EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.noneOf(ExecInstFeature.class),
                EnumSet.noneOf(MassOpFeature.class),
                EnumSet.of(QuoteFeature.RFQ),
                EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));
        assertThat(set.supports((CatalogValue) OrderTypeFeature.STOP_LIMIT)).isTrue();
        assertThat(set.supports((CatalogValue) OrderTypeFeature.MARKET)).isFalse();
        assertThat(set.supports((CatalogValue) QuoteFeature.RFQ)).isTrue();
        assertThat(set.supports((CatalogValue) MarketDataFeature.SNAPSHOT)).isFalse();
    }

    @Test
    @DisplayName("canonical constructor accepts non enum set source and copies")
    void canonicalConstructorAcceptsNonEnumSetSourceAndCopies() {
        // HashSet<E> for any E ⊆ enum → freeze() must EnumSet.copyOf and
        // wrap unmodifiable.
        HashSet<OrderTypeFeature> input = new HashSet<>();
        input.add(OrderTypeFeature.LIMIT);
        input.add(OrderTypeFeature.MARKET);
        MarketFeatureSet set = withOrderTypes(input);
        assertThat(set.orderTypes()).containsExactlyInAnyOrder(
                OrderTypeFeature.LIMIT, OrderTypeFeature.MARKET);
    }

    @Test
    void publishedSetsAreUnmodifiable() {
        MarketFeatureSet set = withOrderTypes(EnumSet.of(OrderTypeFeature.LIMIT));
        assertThatExceptionOfType(UnsupportedOperationException.class)
                .isThrownBy(() -> set.orderTypes().add(OrderTypeFeature.MARKET));
        assertThatExceptionOfType(UnsupportedOperationException.class)
                .isThrownBy(() -> set.orderTypes().remove(OrderTypeFeature.LIMIT));
    }

    @Test
    void mutatingTheInputSetAfterConstructionDoesNotAffectFrozenSet() {
        EnumSet<OrderTypeFeature> input = EnumSet.of(OrderTypeFeature.LIMIT);
        MarketFeatureSet set = withOrderTypes(input);
        input.add(OrderTypeFeature.MARKET); // does not affect set
        assertThat(set.supports(OrderTypeFeature.MARKET)).isFalse();
        assertThat(set.supports(OrderTypeFeature.LIMIT)).isTrue();
    }

    /// Builds a `MarketFeatureSet` with the supplied order types and every
    /// other category empty. Avoids the noise of repeating thirteen
    /// `EnumSet.noneOf(...)` calls at every call site.
    private static MarketFeatureSet withOrderTypes(final Set<OrderTypeFeature> orderTypes) {
        return new MarketFeatureSet(
                orderTypes,
                EnumSet.noneOf(TifFeature.class),
                EnumSet.noneOf(SideFeature.class),
                EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.noneOf(ExecInstFeature.class),
                EnumSet.noneOf(MassOpFeature.class),
                EnumSet.noneOf(QuoteFeature.class),
                EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));
    }
}
