/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.OptionalInt;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.fixmd.spi.events.HaltContext;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.marketdata.fixmd.plugins.fix50sp2standard.Fix50Sp2StandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 041 RD-5 (T-0294): the standard FIX market-data dialects carry an instrument's reference
/// data after `Symbol (55)`: `48 22 167 541 225 223`, only the fields it has. An instrument
/// without reference data is encoded exactly as before.
@Tag("unit")
final class StandardPluginInstrumentReferenceTest {

    private static final String SYMBOL = "UST10Y";
    private static final InstrumentReference TREASURY = new InstrumentReference("TNOTE", "912828XG0",
            SecurityIdSource.CUSIP, new BigDecimal("4.125"), LocalDate.of(2034, 5, 15), LocalDate.of(2024, 5, 15),
            "USD");
    private static final String TREASURY_FIELDS = "55=UST10Y|48=912828XG0|22=1|167=TNOTE|541=20340515|225=20240515|"
            + "223=4.125|";

    private final AbstractStandardMdFormatPlugin plugin = new Fix44StandardPlugin();
    private final byte[] buf = new byte[2048];

    @Test
    @DisplayName("incremental refresh carries the reference in each entry")
    void incrementalRefreshCarriesTheReferenceInEachEntry() {
        final int len = plugin.encodeIncrementalRefreshBody(incremental(TREASURY), buf, 0);

        assertThat(text(len)).isEqualTo("35=X|83=100|268=2|"
                + "279=0|269=0|" + TREASURY_FIELDS + "270=100.5|271=50|"
                + "279=1|269=1|" + TREASURY_FIELDS + "270=101|271=25|");
    }

    @Test
    @DisplayName("snapshot carries the reference after the symbol")
    void snapshotCarriesTheReferenceAfterTheSymbol() {
        final int len = plugin.encodeSnapshotFullRefreshBody(snapshot(TREASURY), buf, 0);

        assertThat(text(len)).isEqualTo("35=W|83=200|" + TREASURY_FIELDS + "268=1|269=0|270=99.5|271=10|");
    }

    @Test
    @DisplayName("trade print carries the reference after the symbol")
    void tradePrintCarriesTheReferenceAfterTheSymbol() {
        final int len = plugin.encodeTradePrintBody(trade(TREASURY), buf, 0);

        assertThat(text(len)).isEqualTo("35=X|268=1|279=0|269=2|278=300|" + TREASURY_FIELDS + "270=100.5|271=10|");
    }

    @Test
    @DisplayName("security status carries the reference after the symbol")
    void securityStatusCarriesTheReferenceAfterTheSymbol() {
        final int len = plugin.encodeSecurityStatusBody(status(TREASURY), buf, 0);

        assertThat(text(len)).isEqualTo("35=f|83=9|" + TREASURY_FIELDS + "326=17|");
    }

    @Test
    @DisplayName("the fix 50 sp 2 dialect carries the same fields")
    void theFix50Sp2DialectCarriesTheSameFields() {
        final AbstractStandardMdFormatPlugin fix50 = new Fix50Sp2StandardPlugin();

        final int len = fix50.encodeSecurityStatusBody(status(TREASURY), buf, 0);

        assertThat(text(len)).isEqualTo("35=f|83=9|" + TREASURY_FIELDS + "326=17|");
    }

    @Test
    @DisplayName("an instrument without reference data is encoded as before")
    void anInstrumentWithoutReferenceDataIsEncodedAsBefore() {
        assertThat(text(plugin.encodeIncrementalRefreshBody(incremental(InstrumentReference.NONE), buf, 0)))
                .isEqualTo("35=X|83=100|268=2|279=0|269=0|55=UST10Y|270=100.5|271=50|"
                        + "279=1|269=1|55=UST10Y|270=101|271=25|");
        assertThat(text(plugin.encodeSnapshotFullRefreshBody(snapshot(InstrumentReference.NONE), buf, 0)))
                .isEqualTo("35=W|83=200|55=UST10Y|268=1|269=0|270=99.5|271=10|");
        assertThat(text(plugin.encodeTradePrintBody(trade(InstrumentReference.NONE), buf, 0)))
                .isEqualTo("35=X|268=1|279=0|269=2|278=300|55=UST10Y|270=100.5|271=10|");
        assertThat(text(plugin.encodeSecurityStatusBody(status(InstrumentReference.NONE), buf, 0)))
                .isEqualTo("35=f|83=9|55=UST10Y|326=17|");
    }

    @Test
    @DisplayName("only the fields the instrument has are written")
    void onlyTheFieldsTheInstrumentHasAreWritten() {
        final InstrumentReference typeOnly = new InstrumentReference("CS", null, null, null, null, null, "USD");

        assertThat(text(plugin.encodeSecurityStatusBody(status(typeOnly), buf, 0)))
                .isEqualTo("35=f|83=9|55=UST10Y|167=CS|326=17|");
    }

    @Test
    @DisplayName("the coupon is written as a decimal without trailing zeros")
    void theCouponIsWrittenAsADecimalWithoutTrailingZeros() {
        assertThat(coupon("5")).isEqualTo("223=5|");
        assertThat(coupon("0.500")).isEqualTo("223=0.5|");
        assertThat(coupon("0")).isEqualTo("223=0|");
        assertThat(coupon("1.123456789")).isEqualTo("223=1.123456789|");
        assertThat(coupon("100")).isEqualTo("223=100|");
    }

    private String coupon(final String rate) {
        final InstrumentReference reference = new InstrumentReference(null, null, null, new BigDecimal(rate),
                null, null, null);
        final String body = text(plugin.encodeSecurityStatusBody(status(reference), buf, 0));
        return body.substring(body.indexOf("223="), body.indexOf("326="));
    }

    private String text(final int len) {
        return new String(buf, 0, len, StandardCharsets.US_ASCII).replace((char) 0x01, '|');
    }

    private static IncrementalRefreshEvent incremental(final InstrumentReference reference) {
        final long[][] entries = {{0, 0, 100_500_000_000L, 50}, {1, 1, 101_000_000_000L, 25}};
        return new IncrementalRefreshEvent() {
            @Override public int instrumentId() { return 1; }
            @Override public CharSequence symbol() { return SYMBOL; }
            @Override public InstrumentReference reference() { return reference; }
            @Override public long rptSeq() { return 100L; }
            @Override public BookDelta delta() {
                return new BookDelta() {
                    @Override public long sequenceNumber() { return 100L; }
                    @Override public int instrumentId() { return 1; }
                    @Override public int entryCount() { return entries.length; }
                    @Override public int side(final int i) { return (int) entries[i][0]; }
                    @Override public int updateAction(final int i) { return (int) entries[i][1]; }
                    @Override public long price(final int i) { return entries[i][2]; }
                    @Override public long quantity(final int i) { return entries[i][3]; }
                    @Override public int orderCount(final int i) { return 0; }
                };
            }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static SnapshotEvent snapshot(final InstrumentReference reference) {
        return new SnapshotEvent() {
            @Override public int instrumentId() { return 1; }
            @Override public CharSequence symbol() { return SYMBOL; }
            @Override public InstrumentReference reference() { return reference; }
            @Override public long rptSeq() { return 200L; }
            @Override public BookChanged depth() {
                return new BookChanged() {
                    @Override public int instrumentId() { return 1; }
                    @Override public int bidLevelCount() { return 1; }
                    @Override public int askLevelCount() { return 0; }
                    @Override public long bidPrice(final int level) { return 99_500_000_000L; }
                    @Override public long bidQuantity(final int level) { return 10L; }
                    @Override public long askPrice(final int level) { return 0L; }
                    @Override public long askQuantity(final int level) { return 0L; }
                };
            }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public OptionalInt haltStatus() { return OptionalInt.empty(); }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static TradePrintEvent trade(final InstrumentReference reference) {
        final FillEvent fill = new FillEvent(1L, 99L, 11, 7, 0, 100_500_000_000L, 10L, 20260519L);
        return new TradePrintEvent() {
            @Override public int instrumentId() { return 1; }
            @Override public CharSequence symbol() { return SYMBOL; }
            @Override public InstrumentReference reference() { return reference; }
            @Override public long rptSeq() { return 300L; }
            @Override public FillEvent fill() { return fill; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static SecurityStatusEvent status(final InstrumentReference reference) {
        return new SecurityStatusEvent() {
            @Override public int instrumentId() { return 1; }
            @Override public CharSequence symbol() { return SYMBOL; }
            @Override public InstrumentReference reference() { return reference; }
            @Override public long rptSeq() { return 9L; }
            @Override public int tradingStatus() { return 17; }
            @Override public int haltReason() { return 0; }
            @Override public HaltContext halt() { return null; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }
}
