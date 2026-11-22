/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.QuotePresentation;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.PriceBandInstrument;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig;
import com.soliscode.market.refdata.InMemoryInstrumentService;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0423: `InstrumentBootstrap` seeds `market.instruments[]`: which entries it seeds, and the
/// instrument each one becomes (defaults, price band, group, trading mode and the instrument-tier
/// overrides).
@Tag("unit")
class InstrumentBootstrapTest {

    private static InstrumentConfig config(final int id, final @Nullable String symbol) {
        return new InstrumentConfig(id, symbol, null, null, null, null, null, null, null, null, 0, null, null,
                null, null, null, null, null, null, "0.01", null, null, null);
    }

    private static InstrumentConfig full(final @Nullable PriceBandInstrument band,
                                         final @Nullable RfqInstrumentConfig rfq,
                                         final @Nullable String tradingMode, final @Nullable String groupId) {
        return new InstrumentConfig(7, "FULL", null, null, null, 5L, 900L, 10, band, 3, 0, tradingMode, rfq,
                groupId, null, null, null, PriceBasis.PERCENT_OF_PAR, 1000L, "0.25", "1", "500", null);
    }

    private static RfqInstrumentConfig rfq(final @Nullable List<String> dealers) {
        return new RfqInstrumentConfig(dealers, null, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    @DisplayName("seeds every named instrument once, and skips nameless and already present entries")
    void seedsNamedInstrumentsOnce() {
        InMemoryInstrumentService overlay = new InMemoryInstrumentService();
        List<InstrumentConfig> entries = new ArrayList<>();
        entries.add(null);
        entries.add(config(1, null));
        entries.add(config(2, " "));
        entries.add(config(3, "AAA"));
        entries.add(config(3, "DUPLICATE"));
        new InstrumentConfiguration.InstrumentBootstrap(overlay, new InstrumentsProperties(entries)).seed();

        assertThat(overlay.findInstrument(1)).isEmpty();
        assertThat(overlay.findInstrument(2)).isEmpty();
        assertThat(overlay.findInstrument(3)).get().extracting(Instrument::symbol).isEqualTo("AAA");
    }

    @Test
    @DisplayName("no instruments in the settings seeds none")
    void noInstrumentsSeedsNone() {
        InMemoryInstrumentService overlay = new InMemoryInstrumentService();
        new InstrumentConfiguration.InstrumentBootstrap(overlay, new InstrumentsProperties(null)).seed();
        assertThat(overlay.findInstrument(3)).isEmpty();
    }

    @Test
    @DisplayName("an entry that sets only the required keys gets the defaults")
    void minimalEntryGetsTheDefaults() {
        Instrument instrument = InstrumentConfiguration.InstrumentBootstrap.toInstrument(config(3, "AAA"));

        assertThat(instrument.tickSize()).isEqualTo(10_000_000L);
        assertThat(instrument.minPrice()).isZero();
        assertThat(instrument.maxPrice()).isZero();
        assertThat(instrument.lotSize()).isEqualTo(1L);
        assertThat(instrument.maxOrderSize()).isZero();
        assertThat(instrument.minQty()).isEqualTo(1L);
        assertThat(instrument.maxQty()).isZero();
        assertThat(instrument.tradingMode()).isEqualTo(TradingMode.ORDER);
        assertThat(instrument.priceBandEnabled()).isFalse();
        assertThat(instrument.priceBandReference()).isEqualTo("LAST_TRADE");
        assertThat(instrument.priceBandWidthBps()).isZero();
        assertThat(instrument.minDisplayQty()).isZero();
        assertThat(instrument.groupId()).isEqualTo("DEFAULT");
        assertThat(instrument.configOverrides()).isSameAs(InstrumentConfigOverrides.NONE);
    }

    @Test
    @DisplayName("an entry's quantities, prices, band, mode and group are carried over")
    void fullEntryIsCarriedOver() {
        Instrument instrument = InstrumentConfiguration.InstrumentBootstrap.toInstrument(full(
                new PriceBandInstrument(true, PriceBandInstrument.PriceBandReference.BEST_OPPOSITE, 250),
                null, "rfq", "BONDS"));

        assertThat(instrument.tickSize()).isEqualTo(250_000_000L);
        assertThat(instrument.minPrice()).isEqualTo(1_000_000_000L);
        assertThat(instrument.maxPrice()).isEqualTo(500_000_000_000L);
        assertThat(instrument.lotSize()).isEqualTo(10L);
        assertThat(instrument.maxOrderSize()).isEqualTo(900L);
        assertThat(instrument.minQty()).isEqualTo(5L);
        assertThat(instrument.maxQty()).isEqualTo(900L);
        assertThat(instrument.tradingMode()).isEqualTo(TradingMode.RFQ);
        assertThat(instrument.priceBandEnabled()).isTrue();
        assertThat(instrument.priceBandReference()).isEqualTo("BEST_OPPOSITE");
        assertThat(instrument.priceBandWidthBps()).isEqualTo(250);
        assertThat(instrument.minDisplayQty()).isEqualTo(3L);
        assertThat(instrument.groupId()).isEqualTo("BONDS");
        // The price basis and multiplier alone are overrides.
        assertThat(instrument.configOverrides().priceBasis()).isEqualTo(PriceBasis.PERCENT_OF_PAR);
        assertThat(instrument.configOverrides().contractMultiplier()).isEqualTo(1000L);
        assertThat(instrument.configOverrides().rfqDealers()).isNull();
    }

    @Test
    @DisplayName("the trading mode is ORDER unless the entry says RFQ or BOTH")
    void tradingModes() {
        assertThat(InstrumentConfiguration.InstrumentBootstrap.toInstrument(full(null, null, "Both", null))
                .tradingMode()).isEqualTo(TradingMode.BOTH);
        assertThat(InstrumentConfiguration.InstrumentBootstrap.toInstrument(full(null, null, "order", null))
                .tradingMode()).isEqualTo(TradingMode.ORDER);
    }

    @Test
    @DisplayName("a disabled band with no reference keeps its width and refers to the last trade")
    void bandWithoutReference() {
        PriceBandInstrument band = new PriceBandInstrument(false, null, 40);
        Instrument instrument = InstrumentConfiguration.InstrumentBootstrap.toInstrument(full(band, null, null,
                null));
        assertThat(instrument.priceBandEnabled()).isFalse();
        assertThat(instrument.priceBandReference()).isEqualTo("LAST_TRADE");
        assertThat(instrument.priceBandWidthBps()).isEqualTo(40);
    }

    @Test
    @DisplayName("a blank or missing group is the DEFAULT group")
    void groupDefaults() {
        assertThat(InstrumentConfiguration.InstrumentBootstrap.groupId(null)).isEqualTo("DEFAULT");
        assertThat(InstrumentConfiguration.InstrumentBootstrap.groupId("  ")).isEqualTo("DEFAULT");
        assertThat(InstrumentConfiguration.InstrumentBootstrap.groupId("G1")).isEqualTo("G1");
    }

    @Test
    @DisplayName("every RFQ setting of an entry becomes an instrument-tier override")
    void rfqSettingsBecomeOverrides() {
        RfqInstrumentConfig rfq = new RfqInstrumentConfig(List.of("D1", "D2"), Duration.ofSeconds(9),
                QuotePresentation.SEALED, RfqWindowType.MIN_DEALER, 2, 4, RfqDisclosure.POST_TRADE, 3,
                RfqDealerFeedback.COVER, Boolean.FALSE, 100L, RfqQuoteLife.END_AT_CLOSE);
        InstrumentConfigOverrides overrides = InstrumentConfiguration.InstrumentBootstrap.overrides(
                full(null, rfq, null, null));

        assertThat(overrides.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(9));
        assertThat(overrides.rfqDealers()).isEqualTo(Set.of("D1", "D2"));
        assertThat(overrides.rfqQuoteWindowType()).isEqualTo(RfqWindowType.MIN_DEALER);
        assertThat(overrides.rfqQuotePresentation()).isEqualTo(QuotePresentation.SEALED);
        assertThat(overrides.rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(overrides.rfqDealersPerRequestMax()).isEqualTo(4);
        assertThat(overrides.rfqDisclosure()).isEqualTo(RfqDisclosure.POST_TRADE);
        assertThat(overrides.rfqAnonymousMinDealers()).isEqualTo(3);
        assertThat(overrides.rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.COVER);
        assertThat(overrides.rfqShowSizeToDealers()).isFalse();
        assertThat(overrides.rfqMinQuoteSize()).isEqualTo(100L);
        assertThat(overrides.rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        assertThat(overrides.priceBasis()).isEqualTo(PriceBasis.PERCENT_OF_PAR);
        assertThat(overrides.contractMultiplier()).isEqualTo(1000L);
        assertThat(overrides.tradingScheduleJson()).isNull();
    }

    @Test
    @DisplayName("an RFQ block that sets nothing, or an empty dealer list, adds no override")
    void emptyRfqBlockAddsNoOverride() {
        assertThat(InstrumentConfiguration.InstrumentBootstrap.overrides(withRfq(rfq(List.of()))))
                .isSameAs(InstrumentConfigOverrides.NONE);
        assertThat(InstrumentConfiguration.InstrumentBootstrap.overrides(withRfq(rfq(null))))
                .isSameAs(InstrumentConfigOverrides.NONE);
        assertThat(InstrumentConfiguration.InstrumentBootstrap.overrides(withRfq(rfq(List.of("D9"))))
                .rfqDealers()).containsExactly("D9");
    }

    private static InstrumentConfig withRfq(final RfqInstrumentConfig rfq) {
        return new InstrumentConfig(3, "AAA", null, null, null, null, null, null, null, null, 0, null, rfq,
                null, null, null, null, null, null, "0.01", null, null, null);
    }
}
