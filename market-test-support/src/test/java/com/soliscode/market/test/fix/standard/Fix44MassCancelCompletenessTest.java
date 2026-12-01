/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.standard;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0487 (Feature 040 §6.3): the FIX 4.4 dialect uses or refuses every field of a mass cancel that
/// narrows it, whatever is malformed around it, and reads its data fields by their length. The fields
/// are the standard dictionary's, never the dialect's own list's: the session dictionary has no
/// `UnderlyingInstrument` on the message.
@Tag("unit")
class Fix44MassCancelCompletenessTest {

    private static final FixDictionary FIX44 = FixDictionary.fix44();

    private final Fix44OeStandardPlugin plugin = new Fix44OeStandardPlugin();

    /// What the dialect reads of a mass cancel.
    private record Read(String clOrdId, String type, String symbol, String side,
            @Nullable OeRequestProblem problem) {
    }

    private Read read(final String body) {
        byte[] message = ("35=q|" + body).replace('|', '\u0001').getBytes(StandardCharsets.ISO_8859_1);
        List<Read> reads = new ArrayList<>();
        plugin.decodeApplicationMessage('q', message, 0, message.length, new OeRequestSink() {
            @Override
            public void onMassCancel(final OeMassCancelView view) {
                reads.add(new Read(view.clOrdId().toString(), view.massCancelRequestType().state() + " "
                        + (int) view.massCancelRequestType().value(), view.symbol().toString(),
                        view.side().state() + " " + view.side().side(), view.problem()));
            }

            @Override
            public void onNewOrder(final OeNewOrderView view) {
                throw new AssertionError("not a new order");
            }

            @Override
            public void onCancel(final OeCancelView view) {
                throw new AssertionError("not a cancel");
            }

            @Override
            public void onCancelReplace(final OeCancelReplaceView view) {
                throw new AssertionError("not a replace");
            }
        });
        assertThat(reads).hasSize(1);
        return reads.getFirst();
    }

    @Test
    @DisplayName("every field of a FIX 4.4 mass cancel is in exactly one class, for type 1 and type 7, by name")
    void everyFieldIsInExactlyOneClass() {
        Set<Integer> usedOrInformational = Set.of(11, 54, 530, 526, 60, 58, 354, 355);
        Set<Integer> narrowing = Set.of(336, 625);
        Set<Integer> namesTheInstrument = Set.of(22, 48, 55);
        Map<Integer, List<String>> fields = FIX44.fields("q");
        assertThat(fields.values().stream().flatMap(List::stream)).contains("Instrument", "UnderlyingInstrument");
        fields.forEach((tag, owners) -> {
            assertThat(owners).as("%s is in one place", tag).hasSize(1);
            boolean always = narrowing.contains(tag) || owners.getFirst().equals("UnderlyingInstrument");
            boolean instrument = owners.getFirst().equals("Instrument");
            assertThat(List.of(usedOrInformational.contains(tag), always, instrument)).as("%s's class", tag)
                    .containsOnlyOnce(true);
            if (tag == 530) {
                return;
            }
            for (final String type : List.of("1", "7")) {
                boolean refused = always
                        || instrument && type.equals("7") && !namesTheInstrument.contains(tag);
                for (final String body : List.of("530=" + type + "|" + tag + "=1|", tag + "=1|530=" + type + "|")) {
                    assertThat(read(body).problem()).as("%s %s", body, FIX44.name(tag)).isEqualTo(refused
                            ? new OeRequestProblem(OeRequestProblem.Kind.UNSUPPORTED_FIELD,
                                    Objects.requireNonNull(FIX44.name(tag)), tag, null) : null);
                }
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"junk", "=1", "x=1", "-1=1", "0=1", "1234567890=1", ""})
    @DisplayName("a malformed field anywhere refuses the request, and hides nothing")
    void aMalformedFieldRefusesTheRequest(final String malformed) {
        List<String> fields = List.of("11=M1", "530=7", "55=AAPL", "48=037833100", "22=1", "54=1", "336=DAY", "625=1",
                "311=MSFT");
        for (int at = 0; at <= fields.size(); at++) {
            List<String> body = new ArrayList<>(fields);
            body.add(at, malformed);
            Read read = read(String.join("|", body) + "|");
            assertThat(read).as("%s", body).isEqualTo(new Read("M1", "VALID " + (int) '7', "AAPL", "VALID BUY",
                    OeRequestProblem.malformedField()));
        }
        for (final String type : List.of("", "530=|", "530=75|")) {
            assertThat(Objects.requireNonNull(read("11=M1|" + malformed + "|" + type).problem()).tag())
                    .as("a type that cannot be reported comes first: %s", type).isEqualTo(530);
        }
    }

    @Test
    @DisplayName("each of the standard's data fields is read by its length, and a wrong length hides nothing")
    void dataFieldsAreReadByTheirLength() {
        Map<Integer, Integer> data = new TreeMap<>(FIX44.dataByLength("q"));
        data.putAll(FIX44.headerAndTrailerDataByLength());
        assertThat(data.values()).containsExactlyInAnyOrder(89, 91, 213, 349, 351, 355, 363, 365);
        data.forEach((length, tag) -> {
            // an issuer's or an underlying's is refused as a field: here only what is inside it matters
            Read inside = read("11=M1|530=1|55=AAPL|" + length + "=15|" + tag + "=a|54=2|55=X|b=c|54=1|");
            assertThat(inside.symbol()).as("%s", tag).isEqualTo("AAPL");
            assertThat(inside.side()).as("%s", tag).isEqualTo("VALID BUY");
            assertThat(inside.problem()).as("%s: nothing inside it is malformed", tag)
                    .isNotEqualTo(OeRequestProblem.malformedField());
            int other = length == 354 ? 348 : 354;
            for (final String notItsLength : List.of(length + "=7|58=x|", other + "=7|")) { // 7 is "ab|54=1"
                assertThat(read("11=M1|530=1|55=AAPL|" + notItsLength + tag + "=ab|54=1|").side())
                        .as("%s after %s", tag, notItsLength).isEqualTo("VALID BUY");
            }
            for (final String wrong : List.of("3", "99", "x", "")) {
                assertThat(read("11=M1|530=1|55=AAPL|" + length + "=" + wrong + "|" + tag + "=abcde|54=1|").side())
                        .as("%s with length %s", tag, wrong).isEqualTo("VALID BUY");
            }
        });
        assertThat(read("11=M1|530=7|354=3|355=a|b|54=1|").problem()).as("no malformed field").isNull();
        assertThat(read("11=M1|530=7|93=3|89=a|b|").problem()).as("the trailer's signature").isNull();
        assertThat(read("11=M1|530=7|1184=8|1185=a|54=1|b|").side()).as("SP2's pair is not data")
                .isEqualTo("VALID BUY");
    }

    @Test
    @DisplayName("a name that is empty or too long refuses the request wherever it comes; of valid ones the last is "
            + "used")
    void aBadNameRefusesTheRequestWhereverItComes() {
        Map.of(55, "Symbol", 48, "SecurityID", 22, "SecurityIDSource").forEach((tag, name) -> {
            OeRequestProblem invalid = new OeRequestProblem(OeRequestProblem.Kind.INVALID_VALUE, name, tag, null);
            for (final String type : List.of("1", "7")) {
                for (final String bad : List.of("", "A".repeat(65))) {
                    String start = "530=" + type + "|" + tag + "=";
                    assertThat(read(start + bad + "|" + tag + "=AAPL|").problem()).as("%s bad, then good", name)
                            .isEqualTo(invalid);
                    assertThat(read(start + "AAPL|" + tag + "=" + bad + "|").problem()).as("%s good, then bad", name)
                            .isEqualTo(invalid);
                }
            }
            assertThat(read("530=7|" + tag + "=" + "A".repeat(64) + "|" + tag + "=AAPL|").problem()).as(name).isNull();
            assertThat(read("530=7|11=M1|").problem()).as("nothing is kept for the next request").isNull();
        });
        assertThat(read("530=7|55=MSFT|55=AAPL|").symbol()).as("#499: the last").isEqualTo("AAPL");
    }

    @Test
    @DisplayName("a refused side refuses the request wherever it comes; of valid ones the last is used")
    void aRefusedSideRefusesTheRequestWhereverItComes() {
        for (final String sides : List.of("54=5|54=2|", "54=2|54=5|")) {
            assertThat(read("530=7|" + sides).problem()).as(sides).isEqualTo(
                    new OeRequestProblem(OeRequestProblem.Kind.UNSUPPORTED_VALUE, "Side", 54, "5"));
        }
        OeRequestProblem desc = new OeRequestProblem(OeRequestProblem.Kind.UNSUPPORTED_FIELD, "SecurityDesc", 107,
                null);
        for (final String first : List.of("530=7|107=d|54=5|", "107=d|530=7|54=5|", "107=d|54=5|530=7|",
                "530=7|107=d|")) {
            assertThat(read(first).problem()).as("%s: on type 7, the first that is refused", first).isEqualTo(desc);
        }
        for (final String side : List.of("530=7|54=5|107=d|", "54=5|107=d|530=7|", "107=d|54=5|530=1|")) {
            assertThat(Objects.requireNonNull(read(side).problem()).tag()).as(side).isEqualTo(54);
        }
        Read valid = read("530=7|54=1|54=2|");
        assertThat(valid.side()).as("#499: the last").isEqualTo("VALID SELL");
        assertThat(valid.problem()).isNull();
    }

    @Test
    @DisplayName("a side or a type that cannot be read is never absent, or cut to its first character")
    void aSideOrATypeIsNeverGuessed() {
        assertThat(read("530=7|").side()).isEqualTo("ABSENT UNKNOWN");
        for (final String side : List.of("", "12", "11", "x", String.valueOf((char) 0xE9))) {
            Read read = read("530=7|54=" + side + "|");
            assertThat(read.side()).as("54=%s", side).isEqualTo("INVALID UNKNOWN");
            assertThat(Objects.requireNonNull(read.problem()).tag()).as("54=%s", side).isEqualTo(54);
        }
        OeRequestProblem tooLong = Objects.requireNonNull(read("530=7|54=" + "1".repeat(9000) + "|").problem());
        assertThat(tooLong.value()).as("a long value is not kept").isNull();
        for (final String type : List.of("75", "15")) {
            assertThat(Objects.requireNonNull(read("530=" + type + "|").problem()).tag()).isEqualTo(530);
        }
        assertThat(read("530=" + (char) 0xE9 + "|").type()).as("the byte that was sent").isEqualTo("VALID 233");
    }
}
