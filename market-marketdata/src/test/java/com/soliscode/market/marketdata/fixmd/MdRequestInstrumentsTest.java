/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.SecurityIdSource;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Feature 041 RD-4 (T-0294): the entries of a `MarketDataRequest`, by Symbol and by SecurityID.
@Tag("unit")
final class MdRequestInstrumentsTest {

    private static final String CUSIP = "912828XG0";
    private static final String ISIN = "US0378331005";

    private final MdRequestInstruments entries = new MdRequestInstruments();
    private InstrumentService instruments;

    @BeforeEach
    void setUp() {
        instruments = mock(InstrumentService.class);
        when(instruments.findInstrumentBySecurityId(any(), anyString())).thenReturn(Optional.empty());
        known(SecurityIdSource.CUSIP, CUSIP, "UST10Y");
        known(SecurityIdSource.ISIN, ISIN, "AAPL");
    }

    private void known(final SecurityIdSource source, final String id, final String symbol) {
        final Instrument instrument = mock(Instrument.class);
        when(instrument.symbol()).thenReturn(symbol);
        when(instruments.findInstrumentBySecurityId(source, id)).thenReturn(Optional.of(instrument));
    }

    /// Feeds `tag=value` pairs separated by `|`.
    private void fields(final String pairs) {
        entries.reset();
        for (final String pair : pairs.split("\\|")) {
            final int eq = pair.indexOf('=');
            final byte[] value = pair.substring(eq + 1).getBytes(StandardCharsets.US_ASCII);
            entries.onField(Integer.parseInt(pair.substring(0, eq)), new MutableAsciiBuffer(value), 0, value.length);
        }
    }

    @Test
    @DisplayName("symbols only name no security id")
    void symbolsOnlyNameNoSecurityId() {
        fields("262=R|55=AAPL|55=MSFT");

        assertThat(entries.namesSecurityId()).isFalse();
        assertThat(entries.count()).isEqualTo(2);
    }

    @Test
    @DisplayName("a pair resolves to its instruments symbol")
    void aPairResolvesToItsInstrumentsSymbol() {
        fields("48=" + CUSIP + "|22=1");

        assertThat(entries.namesSecurityId()).isTrue();
        assertThat(entries.resolve(instruments)).isTrue();
        assertThat(entries.resolvedSymbols()).containsExactly("UST10Y");
    }

    @Test
    @DisplayName("entries named each way resolve in request order")
    void entriesNamedEachWayResolveInRequestOrder() {
        fields("55=MSFT|55=UST10Y|48=" + CUSIP + "|22=1|55=AAPL|48=" + ISIN + "|22=4");

        assertThat(entries.resolve(instruments)).isTrue();
        assertThat(entries.resolvedSymbols()).containsExactly("MSFT", "UST10Y", "AAPL");
    }

    @Test
    @DisplayName("a symbol and the pair of the same instrument in one entry")
    void aSymbolAndThePairOfTheSameInstrumentInOneEntry() {
        fields("55=UST10Y|48=" + CUSIP + "|22=1");

        assertThat(entries.count()).isEqualTo(1);
        assertThat(entries.resolve(instruments)).isTrue();
        assertThat(entries.resolvedSymbols()).containsExactly("UST10Y");
    }

    @Test
    @DisplayName("entries delimited by security id are split there")
    void entriesDelimitedBySecurityIdAreSplitThere() {
        fields("48=" + CUSIP + "|22=1|55=UST10Y|48=" + ISIN + "|22=4");

        assertThat(entries.count()).isEqualTo(2);
        assertThat(entries.resolve(instruments)).isTrue();
        assertThat(entries.resolvedSymbols()).containsExactly("UST10Y", "AAPL");
    }

    @Test
    @DisplayName("an unknown pair is refused as an unknown instrument")
    void anUnknownPairIsRefusedAsAnUnknownInstrument() {
        fields("48=000000000|22=1");

        assertThat(entries.resolve(instruments)).isFalse();
        assertThat(entries.refusalUnknownInstrument()).isTrue();
        assertThat(entries.refusal()).isEqualTo("Unknown SecurityID 000000000 (SecurityIDSource 1)");
    }

    @Test
    @DisplayName("a pair and a symbol of different instruments is refused")
    void aPairAndASymbolOfDifferentInstrumentsIsRefused() {
        fields("55=AAPL|48=" + CUSIP + "|22=1");

        assertThat(entries.resolve(instruments)).isFalse();
        assertThat(entries.refusalUnknownInstrument()).isTrue();
        assertThat(entries.refusal()).isEqualTo("SecurityID " + CUSIP + " (SecurityIDSource 1) is not Symbol AAPL");
    }

    @Test
    @DisplayName("half a pair is refused")
    void halfAPairIsRefused() {
        fields("48=" + CUSIP);
        assertThat(entries.resolve(instruments)).isFalse();
        assertThat(entries.refusalUnknownInstrument()).isFalse();
        assertThat(entries.refusal()).isEqualTo("SecurityID requires SecurityIDSource");

        fields("55=AAPL|22=1");
        assertThat(entries.resolve(instruments)).isFalse();
        assertThat(entries.refusal()).isEqualTo("SecurityIDSource requires SecurityID");
    }

    @Test
    @DisplayName("an unsupported source is refused")
    void anUnsupportedSourceIsRefused() {
        fields("48=X|22=Z");

        assertThat(entries.resolve(instruments)).isFalse();
        assertThat(entries.refusalUnknownInstrument()).isFalse();
        assertThat(entries.refusal()).isEqualTo("Unsupported SecurityIDSource Z");
    }

    @Test
    @DisplayName("without an instrument service every pair is unknown")
    void withoutAnInstrumentServiceEveryPairIsUnknown() {
        fields("48=" + CUSIP + "|22=1");

        assertThat(entries.resolve(null)).isFalse();
        assertThat(entries.refusalUnknownInstrument()).isTrue();
    }

    @Test
    @DisplayName("more entries than are read overflow")
    void moreEntriesThanAreReadOverflow() {
        final StringBuilder many = new StringBuilder("262=R");
        for (int i = 0; i <= MdRequestInstruments.MAX_ENTRIES; i++) {
            many.append("|48=").append(i).append("|22=1");
        }
        fields(many.toString());

        assertThat(entries.overflow()).isTrue();
    }

    @Test
    void resetClearsTheEntries() {
        fields("48=" + CUSIP + "|22=1");
        fields("55=AAPL");

        assertThat(entries.namesSecurityId()).isFalse();
        assertThat(entries.count()).isEqualTo(1);
    }
}
