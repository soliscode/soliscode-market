/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.session.OrderEntryCoreFixture.RecordingRejects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0487 (Feature 040 §6.3, Rules MC-3 to MC-5): each way a mass cancel can name an instrument, as a
/// real message through each FIX dialect, the translator and the core. The outcomes are the user's
/// decisions, written out: a comparison of two protocols cannot see a fault in what they share.
@Tag("unit")
class MassCancelInstrumentTest {

    private static final long AAPL_ORDER = 900L;
    private static final long UST10Y_ORDER = 901L;

    /// UST10Y's pair, one no instrument has, the two halves alone, a source the venue does not take,
    /// an empty SecurityID, and none.
    private static final List<String> PAIRS = List.of("48=91282CJL6|22=1|", "48=000000000|22=1|", "48=91282CJL6|",
            "22=1|", "48=91282CJL6|22=Z|", "48=|22=1|", "");

    /// What a request names, or why it is refused.
    private enum Outcome {
        AAPL, UST10Y, NONE,
        /// No instrument the venue knows: the setting decides.
        UNKNOWN,
        /// Rejected with either setting, 532=1.
        CONFLICT,
        /// Rejected with either setting, 532=99.
        REFUSED
    }

    /// A symbol, and its outcome with each of [#PAIRS].
    private record Row(String symbol, List<Outcome> outcomes) {
    }

    private static final List<Row> MATRIX = List.of(
            row("55=UST10Y|", Outcome.UST10Y, Outcome.CONFLICT, Outcome.UST10Y),
            row("55=AAPL|", Outcome.CONFLICT, Outcome.CONFLICT, Outcome.AAPL),
            row("55=ZZZZ|", Outcome.CONFLICT, Outcome.UNKNOWN, Outcome.UNKNOWN),
            row("55=|", Outcome.REFUSED, Outcome.REFUSED, Outcome.REFUSED),
            row("", Outcome.UST10Y, Outcome.UNKNOWN, Outcome.NONE));

    /// A row: an incomplete, unsupported or empty pair is refused whatever the symbol.
    private static Row row(final String symbol, final Outcome knownPair, final Outcome unknownPair,
            final Outcome noPair) {
        return new Row(symbol, List.of(knownPair, unknownPair, Outcome.REFUSED, Outcome.REFUSED, Outcome.REFUSED,
                Outcome.REFUSED, noPair));
    }

    static List<Arguments> requests() {
        List<Arguments> requests = new ArrayList<>();
        for (final boolean sp2 : new boolean[] {false, true}) {
            for (final MassCancelUnknownInstrument setting : MassCancelUnknownInstrument.values()) {
                for (final char type : new char[] {'1', '7'}) {
                    requests.add(Arguments.of(sp2, setting, type));
                }
            }
        }
        return requests;
    }

    @ParameterizedTest(name = "SP2={0}, {1}, 530={2}")
    @MethodSource("requests")
    @DisplayName("each mix of a Symbol and a SecurityID cancels its instrument's orders only, or nothing; ACCEPT "
            + "accepts only a request that names no instrument the venue knows")
    void eachMixOfSymbolAndSecurityId(final boolean sp2, final MassCancelUnknownInstrument setting,
            final char type) {
        for (final Row row : MATRIX) {
            for (int i = 0; i < PAIRS.size(); i++) {
                check(sp2, setting, type, row.symbol() + PAIRS.get(i), row.outcomes().get(i));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false, 1", "false, 7", "true, 1", "true, 7"})
    @DisplayName("a Symbol is never cut to one the venue knows: the longest is found, and one longer cancels nothing "
            + "and has one rejected report")
    void aSymbolIsNeverCutToAKnownOne(final boolean sp2, final char type) {
        for (final String tooLong : new String[] {"", "X"}) {
            OrderEntryCoreFixture f = new OrderEntryCoreFixture();
            f.dialect(sp2 ? new Fix50Sp2OeStandardPlugin() : new Fix44OeStandardPlugin());
            f.seedOrder(902L, "O3", OrderEntryCoreFixture.LONG_SYMBOL, 100L);
            String names = "55=" + OrderEntryCoreFixture.LONG_SYMBOL + tooLong + "|";
            f.rawMassCancel((sp2 ? "8=FIXT.1.1|9=1|35=q|1128=9|" : "8=FIX.4.4|9=1|35=q|") + "11=M1|530=" + type + "|"
                    + names + "10=000|", new RecordingRejects());

            assertThat(f.commands().contains("dispatched 2 902")).as(names).isEqualTo(tooLong.isEmpty());
            assertThat(f.reports()).as(names).singleElement().asString()
                    .startsWith("mass cancel M1 " + type + " " + (tooLong.isEmpty() ? type + " 1 - "
                            : "0 - 99 Invalid Symbol (55)"));
        }
    }

    @ParameterizedTest(name = "SP2={0}, {1}, 530={2}")
    @MethodSource("requests")
    @DisplayName("a Symbol, SecurityID or SecurityIDSource over 64 characters is refused as invalid with either "
            + "setting, and is not repeated")
    void aNameThatIsTooLongIsRefused(final boolean sp2, final MassCancelUnknownInstrument setting, final char type) {
        String tooLong = "1".repeat(65);
        for (final String[] request : new String[][] {
            {"55=" + tooLong + "|", "Symbol (55)"},
            {"55=" + tooLong + "|48=91282CJL6|22=1|", "Symbol (55)"},
            {"55=AAPL|48=" + tooLong + "|22=1|", "SecurityID (48)"},
            {"48=91282CJL6|22=" + tooLong + "|", "SecurityIDSource (22)"}}) {
            OrderEntryCoreFixture f = new OrderEntryCoreFixture();
            f.dialect(sp2 ? new Fix50Sp2OeStandardPlugin() : new Fix44OeStandardPlugin());
            f.unknownInstrument(setting);
            f.seedOrder(AAPL_ORDER, "O1", "AAPL", 100L);
            f.seedOrder(UST10Y_ORDER, "O2", "UST10Y", 50L);
            f.rawMassCancel((sp2 ? "8=FIXT.1.1|9=1|35=q|1128=9|" : "8=FIX.4.4|9=1|35=q|") + "11=M1|530=" + type + "|"
                    + request[0] + "10=000|", new RecordingRejects());

            assertThat(f.reports()).as(request[0]).containsExactly("mass cancel M1 " + type + " 0 - 99 Invalid "
                    + request[1]);
            assertThat(f.commands()).as(request[0]).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("a report has the whole ClOrdID, up to 1,024 characters")
    void aReportHasTheWholeClOrdId(final boolean sp2) {
        for (final int length : new int[] {64, 65, 1024, 1025}) {
            for (final char type : new char[] {'7', '5'}) { // accepted, and refused
                OrderEntryCoreFixture f = new OrderEntryCoreFixture();
                f.dialect(sp2 ? new Fix50Sp2OeStandardPlugin() : new Fix44OeStandardPlugin());
                f.rawMassCancel((sp2 ? "8=FIXT.1.1|9=1|35=q|1128=9|" : "8=FIX.4.4|9=1|35=q|") + "11="
                        + "M".repeat(length) + "|530=" + type + "|10=000|", new RecordingRejects());

                assertThat(f.reports()).as("%s %s", length, type).singleElement().asString()
                        .startsWith("mass cancel " + "M".repeat(Math.min(length, 1024)) + " " + type + " ");
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"AAPL, '', '', 900", "'', 91282CJL6, 1, 901", "UST10Y, 91282CJL6, 1, 901"})
    @DisplayName("each text of a view is copied before the next is read: a plugin with one text for all of them "
            + "cannot name another instrument")
    void eachTextIsCopiedBeforeTheNextIsRead(final String symbol, final String id, final String source,
            final long expected) {
        StringBuilder shared = new StringBuilder();
        OeMassCancelView view = mock(OeMassCancelView.class);
        when(view.clOrdId()).thenAnswer(call -> reuse(shared, "M1"));
        when(view.massCancelRequestType()).thenReturn(OeMassCancelRequestType.of("7"));
        when(view.side()).thenReturn(OeMassCancelSide.ABSENT);
        when(view.hasSymbol()).thenReturn(!symbol.isEmpty());
        when(view.symbol()).thenAnswer(call -> reuse(shared, symbol));
        when(view.securityId()).thenAnswer(call -> reuse(shared, id));
        when(view.securityIdSource()).thenAnswer(call -> reuse(shared, source));
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        f.seedOrder(AAPL_ORDER, "O1", "AAPL", 100L);
        f.seedOrder(UST10Y_ORDER, "O2", "UST10Y", 50L);
        f.core().massCancel(view, f.origin(), new RecordingRejects());

        assertThat(f.commands().stream().filter(c -> c.startsWith("dispatched ")).toList())
                .containsExactly("dispatched 2 " + expected);
        assertThat(f.reports()).containsExactly("mass cancel M1 7 7 1 - ");
    }

    private static CharSequence reuse(final StringBuilder shared, final String value) {
        shared.setLength(0);
        return shared.append(value);
    }

    private static void check(final boolean sp2, final MassCancelUnknownInstrument setting, final char type,
            final String names, final Outcome outcome) {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        OeFixFormatPlugin dialect = sp2 ? new Fix50Sp2OeStandardPlugin() : new Fix44OeStandardPlugin();
        f.dialect(dialect);
        f.unknownInstrument(setting);
        f.seedOrder(AAPL_ORDER, "O1", "AAPL", 100L);
        f.seedOrder(UST10Y_ORDER, "O2", "UST10Y", 50L);
        RecordingRejects rejects = new RecordingRejects();
        String header = sp2 ? "8=FIXT.1.1|9=1|35=q|49=C|56=V|34=2|52=20260101-00:00:00|1128=9|"
                : "8=FIX.4.4|9=1|35=q|49=C|56=V|34=2|52=20260101-00:00:00|";
        f.rawMassCancel(header + "11=M1|530=" + type + "|" + names + "60=20260101-00:00:00|10=000|", rejects);

        String request = "530=" + type + "|" + names;
        List<Long> cancelled = cancelled(outcome, type);
        assertThat(f.reports()).as(request).singleElement().asString()
                .startsWith("mass cancel M1 " + type + " " + answer(outcome, setting, type, cancelled.size()));
        assertThat(f.commands().stream().filter(c -> c.startsWith("dispatched ")).toList()).as(request)
                .containsExactlyInAnyOrderElementsOf(cancelled.stream().map(id -> "dispatched 2 " + id).toList());
        assertThat(rejects.rejects()).as(request).isEmpty();
    }

    private static List<Long> cancelled(final Outcome outcome, final char type) {
        return switch (outcome) {
            case AAPL -> List.of(AAPL_ORDER);
            case UST10Y -> List.of(UST10Y_ORDER);
            case NONE -> type == '7' ? List.of(AAPL_ORDER, UST10Y_ORDER) : List.of();
            case UNKNOWN, CONFLICT, REFUSED -> List.of();
        };
    }

    /// The report's response, count and reason: 531, 533 and 532.
    private static String answer(final Outcome outcome, final MassCancelUnknownInstrument setting, final char type,
            final int count) {
        if (count > 0 || outcome == Outcome.UNKNOWN && setting == MassCancelUnknownInstrument.ACCEPT) {
            return type + " " + count + " - ";
        }
        return outcome == Outcome.UNKNOWN || outcome == Outcome.CONFLICT ? "0 - 1 " : "0 - 99 ";
    }
}
