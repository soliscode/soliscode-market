/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem.Kind;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.session.ExecInstCancelReplacePolicy;
import com.soliscode.market.session.OeInputVenue;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;
import com.sun.management.ThreadMXBean;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182 (Feature 040 §6.2): what the FIX 5.0 SP2 dialect reads, through the plugin and, where the
/// outcome matters, through the venue's own translator.
@Tag("unit")
class Fix50Sp2OeDecodeTest {

    private static final String ORDER = "11=C-1|55=AAPL|54=1|38=100|40=2|44=100|59=0|";
    private static final String REPLACE = "11=R-1|41=O-1|55=AAPL|54=1|38=120|40=2|44=101|59=0|";

    private final Fix50Sp2OeStandardPlugin plugin = new Fix50Sp2OeStandardPlugin();

    // ------------------------------------------------------------- the whole message

    @ParameterizedTest
    @ValueSource(strings = {"44=abc|", "44=1.2.3|", "44=--1|", "38=1O0|", "99=?|", "110=x|", "111=x|", "1138=x|",
        "1685=x|", "21=?|", "54=XX|", "59=??|", "40=99|", "18=??|", "abc|", "=|", "x=1|", "99999999999=1|", "|||",
        "-5=1|", "44|"})
    @DisplayName("nothing in a message hides a field after it that must be refused")
    void nothingInAMessageHidesAFieldAfterItThatMustBeRefused(final String before) {
        for (final char type : new char[] {'D', 'G'}) {
            String rest = type == 'D' ? ORDER : REPLACE;
            String tag = before.substring(0, Math.max(0, before.indexOf('=')));
            rest = tag.isEmpty() ? rest : rest.replaceAll("(?<=\\|)" + tag + "=[^|]*\\|", ""); // once only
            OrderSeen seen = order(type, before + rest + "529=F|");
            assertThat(seen.clOrdId()).isEqualTo(type == 'D' ? "C-1" : "R-1");
            assertThat(seen.symbol()).isEqualTo("AAPL");
            OeRequestProblem problem = Objects.requireNonNull(seen.problem());
            assertThat(problem.kind()).as(before).isIn(Kind.UNSUPPORTED_FIELD, Kind.UNSUPPORTED_VALUE);
            // with nothing unsupported before it, it is the field
            if (!before.startsWith("54") && !before.startsWith("59") && !before.startsWith("40")
                    && !before.startsWith("18")) {
                assertThat(problem).isEqualTo(
                        new OeRequestProblem(Kind.UNSUPPORTED_FIELD, "OrderRestrictions", 529, null));
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {"354=8|355=x|54=2|y|", "1525=8|1527=x|54=2|y|", "1678=8|1697=x|54=2|y|",
        "43109=8|42684=x|54=2|y|", "43111=8|42982=x|54=2|y|", "212=8|213=x|54=2|y|", "90=8|91=x|54=2|y|"})
    @DisplayName("what is inside a data field, an SOH included, is not a field")
    void whatIsInsideADataFieldIsNotAField(final String data) {
        assertThat(order('D', ORDER + data).description()).contains(" BUY/1 ");
        assertThat(order('G', REPLACE + data + "529=F|").problem()).as("the next field is still read").isNotNull();
        assertThat(order('D', data + ORDER.replace("54=1|", "54=2|")).description()).contains(" SELL/2 ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"354=3|355=x|", "354=999999999|355=x|", "354=99999999999|355=x|", "354=-1|355=x|",
        "354=|355=x|", "354=x|355=x|", "355=x|", "354=12|58=t|355=x|", "354=12|351=x|", "354=12|", "354=0|355=x|",
        "350=12|354=1|355=x|"})
    @DisplayName("a data field without its own right length just before it ends at the next SOH, and hides nothing")
    void aWrongLengthHidesNothing(final String data) {
        assertThat(order('D', ORDER + data + "529=F|").problem()).as(data)
                .isEqualTo(new OeRequestProblem(Kind.UNSUPPORTED_FIELD, "OrderRestrictions", 529, null));
    }

    @Test
    @DisplayName("a decode reads nothing of the message before it, and reads at an offset")
    void aDecodeReadsNothingOfTheMessageBeforeIt() {
        OrderSeen first = order('D', ORDER + "1=ACC|18=G|99=5|110=1|1138=2|21=1|1685=1|432=20991231|529=1|");
        assertThat(first.problem()).isNotNull();
        OrderSeen next = order('D', "11=C-2|55=MSFT|54=2|38=5|40=1|");
        assertThat(next.problem()).isNull();
        assertThat(next.description()).isEqualTo("C-2 MSFT SELL/2 MARKET/1 tif=false qty=5 price=false stop=false "
                + "display=false min=false account=false execInst=[] handlInst=false throttle=false expire=false");
    }

    @Test
    @DisplayName("decoding an order, a replace and a cancel allocates nothing")
    void decodingAllocatesNothing() {
        byte[][] messages = {fix("D", ORDER + "18=G 6|1138=30|354=8|355=x|54=2|y|"), fix("G", REPLACE + "18=G|"),
            fix("F", "11=X-1|41=O-1|55=AAPL|54=1|")};
        char[] types = {'D', 'G', 'F'};
        long[] read = new long[1];
        OeRequestSink sink = new Sink() {
            @Override
            public void onNewOrder(final OeNewOrderView v) {
                read[0] += v.price() + v.orderQty() + (v.problem() == null ? 1 : 1_000_000);
            }

            @Override
            public void onCancelReplace(final OeCancelReplaceView v) {
                read[0] += v.price() + v.orderQty() + (v.problem() == null ? 1 : 1_000_000);
            }

            @Override
            public void onCancel(final OeCancelView v) {
                read[0] += v.clOrdId().length() + (v.problem() == null ? 1 : 1_000_000);
            }
        };
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        for (int m = 0; m < types.length; m++) {
            long least = Long.MAX_VALUE;
            for (int round = 0; round < 20 && least > 0; round++) { // the first rounds load classes and compile
                long before = threads.getCurrentThreadAllocatedBytes();
                for (int i = 0; i < 20_000; i++) {
                    plugin.decodeApplicationMessage(types[m], messages[m], 0, messages[m].length, sink);
                }
                least = Math.min(least, threads.getCurrentThreadAllocatedBytes() - before);
            }
            assertThat(least / 20_000).as("bytes for each %s", types[m]).isZero();
        }
        assertThat(read[0]).isPositive();
    }

    // ------------------------------------------------------------- repeated fields

    @ParameterizedTest
    @CsvSource({"54,Side", "38,OrderQty", "44,Price", "18,ExecInst", "55,Symbol", "11,ClOrdID", "1138,DisplayQty"})
    @DisplayName("a field that comes twice is refused whatever its values, before any other problem")
    void aFieldThatComesTwiceIsRefused(final int tag, final String name) {
        OeRequestProblem expected = new OeRequestProblem(Kind.REPEATED_FIELD, name, tag, null);
        String order = ORDER + "18=G|1138=30|";
        for (final String again : List.of(tag + "=1|", tag + "=|", tag + "=abc|")) {
            assertThat(order('D', order + again).problem()).as(again).isEqualTo(expected);
            assertThat(order('D', again + "529=F|" + order).problem()).as("%s first", again).isEqualTo(expected);
            assertThat(order('G', REPLACE + "18=G|1138=30|" + again).problem()).as(again).isEqualTo(expected);
        }
        assertThat(order('D', again(tag) + again(tag)).problem()).as("with everything else missing")
                .isEqualTo(expected);
        assertThat(order('D', order).problem()).as("the next message starts again").isNull();
    }

    private static String again(final int tag) {
        return tag + "=|";
    }

    @Test
    @DisplayName("fields the dialect does not read may come again, and so may a replace's OrigClOrdID on a new order")
    void fieldsItDoesNotReadMayComeAgain() {
        assertThat(order('D', ORDER + "58=a|58=b|453=2|448=A|447=D|448=B|447=D|41=X|41=Y|").problem()).isNull();
        assertThat(order('G', REPLACE.replace("41=O-1|", "41=X|41=O-1|")).problem())
                .isEqualTo(new OeRequestProblem(Kind.REPEATED_FIELD, "OrigClOrdID", 41, null));
    }

    @ParameterizedTest
    @CsvSource({"11,ClOrdID", "41,OrigClOrdID", "55,Symbol", "48,SecurityID", "22,SecurityIDSource"})
    @DisplayName("a cancel whose field comes twice is refused")
    void aCancelsFieldThatComesTwiceIsRefused(final int tag, final String name) {
        String cancel = "11=X-1|41=O-1|55=AAPL|48=ID|22=1|";
        assertThat(cancelProblem(cancel)).isNull();
        for (final String value : List.of("", "O-1", "other")) {
            assertThat(cancelProblem(cancel + tag + "=" + value + "|"))
                    .isEqualTo(new OeRequestProblem(Kind.REPEATED_FIELD, name, tag, null));
        }
        assertThat(cancelProblem(cancel)).as("the next message starts again").isNull();
        assertThat(cancelProblem(cancel + "58=a|58=b|")).isNull();
    }

    private @Nullable OeRequestProblem cancelProblem(final String body) {
        List<@Nullable OeRequestProblem> seen = new ArrayList<>();
        decode('F', body, new Sink() {
            @Override
            public void onCancel(final OeCancelView v) {
                seen.add(v.problem());
            }
        });
        assertThat(seen).hasSize(1);
        return seen.get(0);
    }

    // ------------------------------------------------------------- numbers

    @ParameterizedTest
    @CsvSource({"100,100", "100.5,100.5", "0100.50,100.5", "+100,100", "100.,100", ".5,0.5", "-1.25,-1.25",
        "100.500000000000000000000000000000,100.5"})
    @DisplayName("a number is read exactly, with a sign and one decimal point at most")
    void aNumberIsReadExactly(final String sent, final String value) {
        OrderSeen seen = order('D', ORDER.replace("44=100|", "44=" + sent + "|"));
        assertThat(seen.problem()).as(sent).isNull();
        assertThat(seen.inexact()).as(sent).isNull();
        long expected = value.startsWith("-") ? -PriceScale.parse(value.substring(1)) : PriceScale.parse(value);
        assertThat(seen.price()).as(sent).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "1.2.3", "1e2", "1E2", " 100", "100 ", "1 0", "--1", "+-1", "-", "+", ".", "-.",
        "1,000", "0x10", "1-", "NaN", "²"})
    @DisplayName("a number that cannot be read is refused by name wherever it is, and never guessed")
    void aNumberThatCannotBeReadIsRefusedByName(final String sent) {
        String[][] numbers = {{"44", "Price"}, {"99", "StopPx"}, {"38", "OrderQty"}, {"110", "MinQty"},
            {"111", "MaxFloor"}, {"1138", "DisplayQty"}, {"1685", "ThrottleInst"}};
        for (final String[] number : numbers) {
            String field = number[0] + "=" + sent + "|";
            for (final char type : new char[] {'D', 'G'}) {
                String rest = (type == 'D' ? ORDER : REPLACE).replaceAll("(?<=\\|)" + number[0] + "=[^|]*\\|", "");
                for (final String body : List.of(field + rest, rest + field)) {
                    OeRequestProblem problem = Objects.requireNonNull(order(type, body).problem(), body);
                    assertThat(problem.kind()).as(body).isEqualTo(Kind.INVALID_VALUE);
                    assertThat(problem.fieldName() + problem.tag()).as(body).isEqualTo(number[1] + number[0]);
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"44=1.0000000001,Price 1.0000000001 has more decimals than the venue's 9,false",
        "44=99999999999999999999,Price 99999999999999999999 is too large for the venue to hold,true",
        "44=9223372036854775801,Price 9223372036854775801 is too large for the venue to hold,true",
        "38=1.5,OrderQty 1.5 is not a whole number,false",
        "38=9223372036854775801,OrderQty 9223372036854775801 is too large for the venue to hold,true"})
    @DisplayName("a number the venue cannot hold exactly keeps its text, and is not a problem of the dialect's")
    void aNumberTheVenueCannotHoldExactlyKeepsItsText(final String field, final String text,
            final boolean tooLarge) {
        String tag = field.substring(0, 3);
        OrderSeen seen = order('D', ORDER.replaceAll("(?<=\\|)" + tag + "[^|]*\\|", "") + field + "|");
        assertThat(seen.problem()).isNull();
        assertThat(seen.inexact()).isEqualTo(text);
        assertThat(seen.inexactTooLarge()).isEqualTo(tooLarge);
    }

    @Test
    @DisplayName("OrderQty must be there and more than 0, whatever the instrument's minimum")
    void orderQtyMustBeThereAndMoreThan0() {
        for (final char type : new char[] {'D', 'G'}) {
            String rest = (type == 'D' ? ORDER : REPLACE).replaceAll("38=[^|]*\\|", "");
            for (final String none : List.of("", "38=|", "152=1000|")) {
                assertThat(order(type, rest + none).problem()).as(none)
                        .isEqualTo(new OeRequestProblem(Kind.MISSING_FIELD, "OrderQty", 38, null));
            }
            for (final String bad : List.of("0", "0.0", "-0", "000", "-1", "-1.5", "-99999999999999999999")) {
                assertThat(order(type, rest + "38=" + bad + "|").problem()).as(bad)
                        .isEqualTo(new OeRequestProblem(Kind.INVALID_VALUE, "OrderQty", 38, bad));
            }
        }
    }

    // ------------------------------------------------------------- the order of problems

    @Test
    @DisplayName("missing comes before unsupported, which comes before unreadable, wherever each one is")
    void missingThenUnsupportedThenUnreadable() {
        String unsupported = "529=1|";
        String unreadable = "110=x|";
        for (final char type : new char[] {'D', 'G'}) {
            String full = type == 'D' ? ORDER : REPLACE;
            for (final String tag : List.of("40", "54", "38")) {
                String missing = full.replaceAll("(?<=\\|)" + tag + "=[^|]*\\|", "");
                for (final String body : List.of(unsupported + unreadable + missing, missing + unreadable
                        + unsupported, missing + tag + "=|" + unsupported)) {
                    OeRequestProblem problem = Objects.requireNonNull(order(type, body).problem(), body);
                    assertThat(problem.kind() + " " + problem.tag()).as(body).isEqualTo("MISSING_FIELD " + tag);
                }
            }
            for (final String body : List.of(unsupported + unreadable + full, unreadable + unsupported + full,
                    full + unreadable + unsupported)) {
                assertThat(Objects.requireNonNull(order(type, body).problem()).tag()).as(body).isEqualTo(529);
            }
            assertThat(Objects.requireNonNull(order(type, full + "388=1|529=1|").problem()).tag()).isEqualTo(388);
            assertThat(Objects.requireNonNull(order(type, full + "529=1|388=1|").problem()).tag()).isEqualTo(529);
        }
        String none = "11=C-1|55=AAPL|";
        assertThat(Objects.requireNonNull(order('D', none).problem()).fieldName()).isEqualTo("OrdType");
        assertThat(Objects.requireNonNull(order('D', none + "40=2|").problem()).fieldName()).isEqualTo("Side");
    }

    // ------------------------------------------------------------- codes

    @Test
    @DisplayName("only SP2's supported codes are taken, and every other one is refused by its value")
    void onlySp2sSupportedCodesAreTaken() {
        assertCodes("OrdType", 40, "1234");
        assertCodes("Side", 54, "12");
        assertCodes("TimeInForce", 59, "0123467");
        assertCodes("ExecInst", 18, "G6EFSZ");
        assertThat(order('D', ORDER + "18=G 6  Z|").execInst()).containsExactly(OeExecInst.ALL_OR_NONE,
                OeExecInst.PARTICIPATE_DONT_INITIATE, OeExecInst.CANCEL_IF_NOT_BEST);
        assertThat(order('D', ORDER + "18=G d 6|").problem())
                .isEqualTo(new OeRequestProblem(Kind.UNSUPPORTED_VALUE, "ExecInst", 18, "d"));
        assertThat(order('D', ORDER + "18=G6|").problem())
                .isEqualTo(new OeRequestProblem(Kind.UNSUPPORTED_VALUE, "ExecInst", 18, "G6"));
    }

    @Test
    @DisplayName("HandlInst is its number, or -1 for any other value, and an empty code is missing")
    void handlInstIsItsNumberAndAnEmptyCodeIsMissing() {
        String[][] values = {{"1", "true 1"}, {"9", "true 9"}, {"12", "true -1"}, {"A", "true -1"}, {"/", "true -1"},
            {":", "true -1"}, {"", "false -1"}};
        for (final String[] value : values) {
            List<String> seen = new ArrayList<>();
            decode('D', ORDER + "21=" + value[0] + "|", new Sink() {
                @Override
                public void onNewOrder(final OeNewOrderView v) {
                    seen.add(v.hasHandlInst() + " " + v.handlInst());
                }
            });
            assertThat(seen).as("21=%s", value[0]).containsExactly(value[1]);
        }
        assertThat(order('D', ORDER.replace("54=1|", "54=|")).problem())
                .isEqualTo(new OeRequestProblem(Kind.MISSING_FIELD, "Side", 54, null));
        assertThat(order('D', ORDER.replace("40=2|", "40=|")).problem())
                .isEqualTo(new OeRequestProblem(Kind.MISSING_FIELD, "OrdType", 40, null));
        assertThat(order('D', ORDER.replace("59=0|", "59=|")).description()).contains("tif=false");
    }

    private void assertCodes(final String name, final int tag, final String taken) {
        for (char c = '!'; c < 127; c++) {
            if (c == '=' || c == '|') {
                continue;
            }
            String body = ORDER.replaceAll("(?<=\\|)" + tag + "=[^|]*\\|", "") + tag + "=" + c + "|";
            assertThat(order('D', body).problem()).as("%s %s", name, c).isEqualTo(taken.indexOf(c) >= 0 ? null
                    : new OeRequestProblem(Kind.UNSUPPORTED_VALUE, name, tag, String.valueOf(c)));
        }
        String two = taken.substring(0, 1) + taken.charAt(0);
        String body = ORDER.replaceAll("(?<=\\|)" + tag + "=[^|]*\\|", "") + tag + "=" + two + "|";
        assertThat(order('D', body).problem()).as("%s %s", name, two)
                .isEqualTo(new OeRequestProblem(Kind.UNSUPPORTED_VALUE, name, tag, two));
    }

    @Test
    @DisplayName("in the venue, 59=7 is at the close, 18=Z is cancel if not best, and 5, d and M are refused")
    void inTheVenueTheCodesHaveSp2sMeanings() {
        assertThat(venueOrder("11=C-1|55=AAPL|54=1|38=100|40=2|44=100|59=0|18=Z|")).contains(" execInst=32 ");
        // the venue's own number for at the close, 5, reached its checks: the phase is refused, not the TIF
        assertThat(venueOrder("11=C-1|55=AAPL|54=1|38=100|40=1|59=7|"))
                .contains("Auction TIF not valid in current trading phase");
        assertThat(venueOrder(ORDER.replace("59=0|", "59=5|")))
                .endsWith("[rejectOrder 103=11 Unsupported on FIX 5.0 SP2: TimeInForce (59) value 5] no order");
        assertThat(venueOrder(ORDER + "18=d|"))
                .endsWith("[rejectOrder 103=11 Unsupported on FIX 5.0 SP2: ExecInst (18) value d] no order");
        assertThat(venueOrder("11=C-1|55=AAPL|54=1|38=100|40=M|59=2|"))
                .endsWith("[rejectOrder 103=11 Unsupported on FIX 5.0 SP2: OrdType (40) value M] no order");
        assertThat(venueOrder(ORDER.replace("44=100|", "44=1.2.3|")))
                .endsWith("[rejectOrder 103=99 Invalid Price (44)] no order");
        assertThat(venueOrder(ORDER.replace("54=1|", "54=5|")))
                .endsWith("[rejectOrder 103=11 Unsupported on FIX 5.0 SP2: Side (54) value 5] no order");
    }

    @Test
    @DisplayName("DisplayQty is the displayed quantity, and MaxFloor when there is none")
    void displayQtyIsTheDisplayedQuantityAndMaxFloorWhenThereIsNone() {
        assertThat(order('D', ORDER + "111=20|").display()).isEqualTo(20L);
        assertThat(order('D', ORDER + "1138=30|").display()).isEqualTo(30L);
        assertThat(order('D', ORDER + "1138=30|111=20|").display()).isEqualTo(30L);
        assertThat(order('D', ORDER + "111=20|1138=30|").display()).isEqualTo(30L);
        assertThat(order('D', ORDER + "1138=|111=20|").display()).as("an empty one is not there").isEqualTo(20L);
    }

    @Test
    @DisplayName("every peg field is refused, and a field is refused only on the messages that have it")
    void everyPegFieldIsRefused() {
        for (final int tag : new int[] {211, 835, 836, 837, 838, 840, 1094, 1096, 1097, 1098, 1099}) {
            for (final char type : new char[] {'D', 'G'}) {
                OeRequestProblem problem = order(type, (type == 'D' ? ORDER : REPLACE) + tag + "=|").problem();
                assertThat(Objects.requireNonNull(problem).tag()).isEqualTo(tag);
            }
        }
        assertThat(order('D', ORDER + "232=1|234=1|").problem()).as("Stipulations without 233, on D").isNull();
        assertThat(Objects.requireNonNull(order('G', REPLACE + "232=1|").problem()).fieldName())
                .isEqualTo("NoStipulations");
        assertThat(order('D', ORDER + "58=hello|453=1|448=A|447=D|10000=1|").problem())
                .as("informational fields").isNull();
    }

    // ------------------------------------------------------------- F, q and BE

    @Test
    @DisplayName("a cancel's fields are read")
    void aCancelsFieldsAreRead() {
        List<String> seen = new ArrayList<>();
        decode('F', "11=X-1|41=O-1|55=AAPL|48=ID|22=1|54=5|", new Sink() {
            @Override
            public void onCancel(final OeCancelView v) {
                seen.add(v.clOrdId() + " " + v.origClOrdId() + " " + v.symbol() + " " + v.securityId() + " "
                        + v.securityIdSource());
            }
        });
        assertThat(seen).containsExactly("X-1 O-1 AAPL ID 1");
    }

    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
        "530=7|,none", "530=1|55=AAPL|,none", "530=1|48=X|22=1|107=desc|541=20300101|,none",
        "530=7|526=S|58=t|60=20260101-00:00:00|354=1|355=x|,none",
        "55=AAPL|,MISSING_FIELD 530", "530=|54=1|,MISSING_FIELD 530",
        "530=1|530=|,REPEATED_FIELD 530", "530=|530=1|,REPEATED_FIELD 530", "530=7|530=7|,REPEATED_FIELD 530",
        "530=1|55=AAPL|55=MSFT|530=1|,REPEATED_FIELD 530", "55=A|55=A|,MISSING_FIELD 530",
        "530=17|55=A|55=A|,INVALID_VALUE 530", "530=1|55=AAPL|55=MSFT|,REPEATED_FIELD 55",
        "530=7|54=1|55=A|55=|,REPEATED_FIELD 55", "530=3|48=A|48=A|,REPEATED_FIELD 48",
        "530=1|55=AAPL|22=1|22=4|,REPEATED_FIELD 22", "530=1|55=AAPL|11=M-1|,REPEATED_FIELD 11",
        "530=1|55=AAPL|58=a|58=b|,none",
        "530=7|1401=10|1402=x|1300=SEG|,UNSUPPORTED_FIELD 1300", "530=7|95=10|96=x|1300=SEG|,UNSUPPORTED_FIELD 1300",
        "530=17|54=1|,INVALID_VALUE 530", "530=77|,INVALID_VALUE 530",
        "530=7|54=1|,none", "54=2|530=1|55=AAPL|,none", "530=7|54=5|,UNSUPPORTED_VALUE 54",
        "530=7|54=6|,UNSUPPORTED_VALUE 54", "530=7|54=|,INVALID_VALUE 54", "530=7|54=12|,INVALID_VALUE 54",
        "530=7|54=1|54=1|,REPEATED_FIELD 54",
        "530=1|453=1|448=A|,UNSUPPORTED_FIELD 453", "530=7|1461=1|,UNSUPPORTED_FIELD 1461",
        "530=7|1300=X|,UNSUPPORTED_FIELD 1300", "530=7|1301=X|,UNSUPPORTED_FIELD 1301",
        "530=1|336=1|,UNSUPPORTED_FIELD 336", "530=1|625=1|,UNSUPPORTED_FIELD 625",
        "530=1|311=U|,UNSUPPORTED_FIELD 311",
        "530=7|55=AAPL|,none", "55=AAPL|530=7|,none", "530=7|48=X|22=1|,none",
        "530=7|55=|,INVALID_VALUE 55", "530=1|55=|48=X|22=1|,INVALID_VALUE 55", "530=7|48=|,INVALID_VALUE 48",
        "530=1|55=AAPL|22=|,INVALID_VALUE 22", "530=7|junk|x=1|=1|55=AAPL|54=1|,none",
        "530=7|107=desc|,UNSUPPORTED_FIELD 107",
        "107=d|54=5|530=7|,UNSUPPORTED_FIELD 107", "54=5|107=d|530=7|,UNSUPPORTED_VALUE 54",
        "107=d|54=5|530=1|,UNSUPPORTED_VALUE 54", "55=|54=5|530=7|,UNSUPPORTED_VALUE 54",
        "530=3|,UNSUPPORTED_VALUE 530", "530=A|55=AAPL|,UNSUPPORTED_VALUE 530",
        "530=3|54=5|,UNSUPPORTED_VALUE 54", "530=3|55=|,INVALID_VALUE 55"})
    @DisplayName("a mass cancel's 530 comes first, then the first field refused for its type, then its type")
    void aMassCancelsProblems(final String body, final @Nullable String expected) {
        List<String> seen = new ArrayList<>();
        decode('q', "11=M-1|" + body, new Sink() {
            @Override
            public void onMassCancel(final OeMassCancelView v) {
                OeRequestProblem problem = v.problem();
                seen.add(v.clOrdId() + " " + (problem == null ? "none" : problem.kind() + " " + problem.tag()));
            }
        });
        assertThat(seen).containsExactly("M-1 " + (expected == null ? "none" : expected));
    }

    @ParameterizedTest
    @ValueSource(strings = {"junk", "=1", "x=1", "-1=1", "0=1", "1234567890=1", ""})
    @DisplayName("T-0487: a malformed field anywhere in a mass cancel is skipped, and hides nothing")
    void aMalformedFieldInAMassCancelIsSkipped(final String malformed) {
        for (final String refused : List.of("", "336", "625", "311")) {
            List<String> fields = new ArrayList<>(List.of("11=M-1", "530=7", "55=AAPL", "48=037833100", "22=1",
                    "54=1"));
            if (!refused.isEmpty()) {
                fields.add(refused + "=1");
            }
            for (int at = 0; at <= fields.size(); at++) {
                List<String> body = new ArrayList<>(fields);
                body.add(at, malformed);
                assertThat(massCancel(String.join("|", body) + "|")).as("%s", body).isEqualTo("M-1 55 AAPL 037833100 1 "
                        + "BUY " + (refused.isEmpty() ? "none" : "UNSUPPORTED_FIELD " + refused));
            }
        }
    }

    @Test
    @DisplayName("T-0487: a mass cancel's type is the byte that was sent, or is refused when longer")
    void aMassCancelsTypeIsTheByteThatWasSent() {
        assertThat(massCancel("11=M-1|530=" + (char) 0xE9 + "|")).startsWith("M-1 233 ");
        for (final String type : List.of("75", "15")) {
            assertThat(massCancel("11=M-1|530=" + type + "|")).endsWith(" INVALID_VALUE 530");
        }
    }

    @Test
    @DisplayName("T-0487: decoding a mass cancel's supported types and sides makes no new objects, on both versions")
    void aMassCancelsSupportedTypesAndSidesAreReused() {
        for (final OeFixFormatPlugin dialect : List.of(plugin, new Fix44OeStandardPlugin())) {
            for (final String values : List.of("530=1|54=1|", "530=7|54=2|")) {
                List<Object> seen = new ArrayList<>();
                byte[] message = fix("q", "11=M-1|" + values);
                for (int i = 0; i < 2; i++) {
                    dialect.decodeApplicationMessage('q', message, 0, message.length, new Sink() {
                        @Override
                        public void onMassCancel(final OeMassCancelView v) {
                            seen.add(v.massCancelRequestType());
                            seen.add(v.side());
                        }
                    });
                }
                assertThat(seen).as(values).hasSize(4);
                assertThat(seen.get(2)).as(values).isSameAs(seen.get(0));
                assertThat(seen.get(3)).as(values).isSameAs(seen.get(1));
            }
        }
    }

    @Test
    @DisplayName("T-0487: decoding a valid mass cancel allocates nothing on either version, with a field that only "
            + "type 7 refuses too")
    void decodingAValidMassCancelAllocatesNothing() {
        long[] read = new long[1];
        OeRequestSink sink = new Sink() {
            @Override
            public void onMassCancel(final OeMassCancelView v) {
                read[0] += v.clOrdId().length() + v.massCancelRequestType().value() + v.side().state().ordinal()
                        + v.symbol().length() + (v.problem() == null ? 1 : 1_000_000_000L);
            }
        };
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        for (final OeFixFormatPlugin dialect : List.of(plugin, new Fix44OeStandardPlugin())) {
            for (final String body : List.of("530=1|55=AAPL|54=1|", "530=7|54=2|", "530=7|48=X|22=1|",
                    "530=1|55=AAPL|107=desc|", "107=desc|530=1|55=AAPL|")) {
                byte[] message = fix("q", "11=M-1|" + body);
                long least = Long.MAX_VALUE;
                for (int round = 0; round < 20 && least > 0; round++) { // the first rounds load classes and compile
                    long before = threads.getCurrentThreadAllocatedBytes();
                    for (int i = 0; i < 20_000; i++) {
                        dialect.decodeApplicationMessage('q', message, 0, message.length, sink);
                    }
                    least = Math.min(least, threads.getCurrentThreadAllocatedBytes() - before);
                }
                assertThat(least / 20_000).as("bytes for %s of %s", body, dialect.manifest().formatId()).isZero();
            }
        }
        assertThat(read[0]).as("each was read, and none had a problem").isBetween(1L, 999_999_999L);
    }

    /// What is read of a mass cancel: its type as a number, what it names, its side and its problem.
    private String massCancel(final String body) {
        List<String> seen = new ArrayList<>();
        decode('q', body, new Sink() {
            @Override
            public void onMassCancel(final OeMassCancelView v) {
                OeRequestProblem problem = v.problem();
                seen.add(v.clOrdId() + " " + (int) v.massCancelRequestType().value() + " " + v.symbol() + " "
                        + v.securityId() + " " + v.securityIdSource() + " " + v.side().side() + " "
                        + (problem == null ? "none" : problem.kind() + " " + problem.tag()));
            }
        });
        assertThat(seen).hasSize(1);
        return seen.getFirst();
    }

    @Test
    @DisplayName("a UserRequest is decoded by the extension alone, and no password is in its view")
    void aUserRequestIsDecodedByTheExtensionAndHasNoPassword() throws ReflectiveOperationException {
        String body = "923=R-1|924=5|553=USER|554=SECRET1|925=SECRET2|1400=1|1401=7|1402=SECRET3|1403=7|"
                + "1404=SECRET4|95=7|96=SECRET5|";
        byte[] message = fix("BE", body);
        assertThat(plugin.decodeApplicationMessage('B' | ((long) 'E' << 8), message, 0, message.length, new Sink()))
                .isFalse();
        List<String> seen = new ArrayList<>();
        List<Object> views = new ArrayList<>();
        plugin.throttleExtension().decodeUserRequest(message, 0, message.length, v -> {
            views.add(v);
            seen.add(v.userRequestId() + " " + v.userRequestType() + " " + v.username());
        });
        assertThat(seen).containsExactly("R-1 5 USER");
        for (final java.lang.reflect.Field field : views.get(0).getClass().getDeclaredFields()) {
            field.setAccessible(true);
            assertThat(String.valueOf(field.get(views.get(0)))).as(field.getName()).doesNotContain("SECRET");
        }
        for (final String bad : List.of("924=x|", "924=|", "924=-5|", "924=1.5|", "")) {
            byte[] other = fix("BE", "923=R-2|553=U|" + bad);
            plugin.throttleExtension().decodeUserRequest(other, 0, other.length,
                    v -> assertThat(v.userRequestType()).as(bad).isZero());
        }
    }

    @Test
    @DisplayName("the dialect is FIXT.1.1 with ApplVerID 9, has the throttle extension, and reads no other message")
    void theDialectsIdentity() {
        assertThat(plugin.manifest().formatId()).isEqualTo("fix.5.0sp2.oe.standard");
        assertThat(plugin.manifest().beginString()).isEqualTo("FIXT.1.1");
        assertThat(plugin.manifest().applVerId()).contains("9");
        assertThat(plugin.manifest().schemaVersion()).isEqualTo(1);
        assertThat(plugin.capabilities().inboundMsgTypes()).containsExactlyInAnyOrder("D", "F", "G", "q", "BE");
        assertThat(plugin.capabilities().outboundMsgTypes())
                .containsExactlyInAnyOrder("8", "9", "j", "r", "BF", "CB");
        assertThat(plugin.capabilities().throttleExtension()).isTrue();
        byte[] message = fix("V", "262=1|");
        assertThat(plugin.decodeApplicationMessage('V', message, 0, message.length, new Sink())).isFalse();
    }

    // ------------------------------------------------------------- helpers

    /// What an order's view held, read while it was valid.
    private record OrderSeen(String clOrdId, String symbol, long price, long display, List<OeExecInst> execInst,
            @Nullable OeRequestProblem problem, @Nullable String inexact, boolean inexactTooLarge,
            String description) {

        static OrderSeen of(final OeNewOrderView v) {
            List<OeExecInst> instructions = Arrays.stream(OeExecInst.values()).filter(v::execInst).toList();
            return new OrderSeen(v.clOrdId().toString(), v.symbol().toString(), v.price(), v.displayQty(),
                    instructions, v.problem(), v.inexactValue(), v.inexactValueTooLarge(),
                    v.clOrdId() + " " + v.symbol() + " " + v.side() + "/" + v.rawSide() + " " + v.orderType() + "/"
                            + v.rawOrderType() + " tif=" + v.hasTimeInForce() + " qty=" + v.orderQty() + " price="
                            + v.hasPrice() + " stop=" + v.hasStopPx() + " display=" + v.hasDisplayQty() + " min="
                            + v.hasMinQty() + " account=" + v.hasAccount() + " execInst=" + instructions
                            + " handlInst=" + v.hasHandlInst() + " throttle=" + v.hasThrottleInst() + " expire="
                            + v.hasExpireDate());
        }
    }

    @Test
    @DisplayName("T-0482: PriceType is read on D and G; empty, longer than two digits or not a number is unreadable")
    void priceTypeIsReadAndAnUnreadableOneIsAProblem() {
        for (final char type : new char[] {'D', 'G'}) {
            String full = type == 'D' ? ORDER : REPLACE;
            assertThat(priceType(type, full)).isEqualTo("false UNKNOWN  null");
            assertThat(priceType(type, full + "423=1|")).isEqualTo("true PERCENTAGE 1 null");
            assertThat(priceType(type, full + "423=2|")).isEqualTo("true PER_UNIT 2 null");
            assertThat(priceType(type, full + "423=4|")).isEqualTo("true DISCOUNT 4 null");
            assertThat(priceType(type, full + "423=5|")).isEqualTo("true PREMIUM 5 null");
            assertThat(priceType(type, full + "423=9|")).as("refused by the platform").isEqualTo("true UNKNOWN 9 null");
            assertThat(priceType(type, full + "423=17|")).isEqualTo("true UNKNOWN 17 null");
            assertThat(priceType(type, full + "423=4|423=1|")).as("which one was meant cannot be known")
                    .contains("REPEATED_FIELD PriceType 423");
            assertThat(priceType(type, full + "423=4|423=4|")).contains("REPEATED_FIELD PriceType 423");
            for (final String bad : List.of("", "x", "123", "4.0", "-4", "04x")) {
                assertThat(priceType(type, full + "423=" + bad + "|")).as(bad)
                        .endsWith("INVALID_VALUE PriceType 423 " + bad);
            }
        }
    }

    @Test
    @DisplayName("T-0483: QtyType is read on D and G; empty, longer than two digits or not a number is unreadable")
    void qtyTypeIsReadAndAnUnreadableOneIsAProblem() {
        for (final char type : new char[] {'D', 'G'}) {
            String full = type == 'D' ? ORDER : REPLACE;
            assertThat(qtyType(type, full)).isEqualTo("false UNKNOWN  null");
            assertThat(qtyType(type, full + "854=0|")).isEqualTo("true UNITS 0 null");
            assertThat(qtyType(type, full + "854=1|")).isEqualTo("true CONTRACTS 1 null");
            assertThat(qtyType(type, full + "854=01|")).as("a FIX int may have leading zeros")
                    .isEqualTo("true CONTRACTS 01 null");
            assertThat(qtyType(type, full + "854=2|")).as("refused by the platform").isEqualTo("true UNKNOWN 2 null");
            assertThat(qtyType(type, full + "854=12|")).isEqualTo("true UNKNOWN 12 null");
            assertThat(qtyType(type, full + "854=0|854=1|")).as("which one was meant cannot be known")
                    .contains("REPEATED_FIELD QtyType 854");
            assertThat(qtyType(type, full + "854=1|854=1|")).contains("REPEATED_FIELD QtyType 854");
            for (final String bad : List.of("", "x", "123", "1.0", "-1", "01x")) {
                assertThat(qtyType(type, full + "854=" + bad + "|")).as(bad)
                        .endsWith("INVALID_VALUE QtyType 854 " + bad);
            }
        }
    }

    @Test
    @DisplayName("T-0483: ContractMultiplier is read on D and G; one that is not a decimal number is unreadable")
    void contractMultiplierIsReadAndAnUnreadableOneIsAProblem() {
        for (final char type : new char[] {'D', 'G'}) {
            String full = type == 'D' ? ORDER : REPLACE;
            assertThat(contractMultiplier(type, full)).isEqualTo("false  null");
            assertThat(contractMultiplier(type, full + "231=50|")).isEqualTo("true 50 null");
            assertThat(contractMultiplier(type, full + "231=0.5|")).as("refused by the platform")
                    .isEqualTo("true 0.5 null");
            assertThat(contractMultiplier(type, full + "231=50|231=50|"))
                    .contains("REPEATED_FIELD ContractMultiplier 231");
            for (final String bad : List.of("", "-1", "5e1", ".5", "50.", "x", "123456789012345678901")) {
                assertThat(contractMultiplier(type, full + "231=" + bad + "|")).as(bad)
                        .contains("INVALID_VALUE ContractMultiplier 231");
            }
        }
    }

    /// What the dialect read of `ContractMultiplier (231)`, and the request's problem.
    private String contractMultiplier(final char type, final String body) {
        List<String> seen = new ArrayList<>();
        decode(type, body, new Sink() {
            @Override
            public void onNewOrder(final OeNewOrderView v) {
                seen.add(describe(v));
            }

            @Override
            public void onCancelReplace(final OeCancelReplaceView v) {
                seen.add(describe(v));
            }

            private String describe(final OeNewOrderView v) {
                OeRequestProblem p = v.problem();
                return v.hasContractMultiplier() + " " + v.rawContractMultiplier() + " "
                        + (p == null ? "null" : p.kind() + " " + p.fieldName() + " " + p.tag() + " " + p.value());
            }
        });
        assertThat(seen).hasSize(1);
        return seen.get(0);
    }

    /// What the dialect read of `QtyType (854)`, and the request's problem.
    private String qtyType(final char type, final String body) {
        List<String> seen = new ArrayList<>();
        decode(type, body, new Sink() {
            @Override
            public void onNewOrder(final OeNewOrderView v) {
                seen.add(describe(v));
            }

            @Override
            public void onCancelReplace(final OeCancelReplaceView v) {
                seen.add(describe(v));
            }

            private String describe(final OeNewOrderView v) {
                OeRequestProblem p = v.problem();
                return v.hasQtyType() + " " + v.qtyType() + " " + v.rawQtyType() + " "
                        + (p == null ? "null" : p.kind() + " " + p.fieldName() + " " + p.tag() + " " + p.value());
            }
        });
        assertThat(seen).hasSize(1);
        return seen.get(0);
    }

    /// What the dialect read of `PriceType (423)`, and the request's problem.
    private String priceType(final char type, final String body) {
        List<String> seen = new ArrayList<>();
        decode(type, body, new Sink() {
            @Override
            public void onNewOrder(final OeNewOrderView v) {
                seen.add(describe(v));
            }

            @Override
            public void onCancelReplace(final OeCancelReplaceView v) {
                seen.add(describe(v));
            }

            private String describe(final OeNewOrderView v) {
                OeRequestProblem p = v.problem();
                return v.hasPriceType() + " " + v.priceType() + " " + v.rawPriceType() + " "
                        + (p == null ? "null" : p.kind() + " " + p.fieldName() + " " + p.tag() + " " + p.value());
            }
        });
        assertThat(seen).hasSize(1);
        return seen.get(0);
    }

    @Test
    @DisplayName("T-0485: the trading-session group is read on D and G as it comes, and never refused here")
    void theTradingSessionGroupIsReadAsItComes() {
        for (final char type : new char[] {'D', 'G'}) {
            String full = type == 'D' ? ORDER : REPLACE;
            assertThat(tradingSessions(type, full)).isEqualTo("0  0  0  true null");
            assertThat(tradingSessions(type, full + "386=1|336=1|625=4|")).isEqualTo("1 1 1 1 1 4 true null");
            assertThat(tradingSessions(type, full + "386=2|336=1|625=2|336=7|625=3|"))
                    .as("each entry counted, the first kept; a 336 after a 625 is out of place")
                    .isEqualTo("1 2 2 1 2 2 false null");
            assertThat(tradingSessions(type, full + "386=1|386=0|625=|"))
                    .as("repeated and empty fields are counted, not a dialect problem")
                    .isEqualTo("2 1 0  1  true null");
            assertThat(tradingSessions(type, full + "386=00001|336=" + "1".repeat(40) + "|"))
                    .as("cut, never to a supported value").isEqualTo("1 0000 1 1111111111111111 0  true null");
            assertThat(tradingSessions(type, "625=4|" + full + "386=1|")).as("before the 386")
                    .isEqualTo("1 1 0  1 4 false null");
            assertThat(tradingSessions(type, full + "386=1|625=4|336=1|")).as("a 336 after the 625")
                    .isEqualTo("1 1 1 1 1 4 false null");
            assertThat(tradingSessions(type, full + "386=1|1=ACC|336=1|")).as("another field between")
                    .isEqualTo("1 1 1 1 0  false null");
            assertThat(tradingSessions(type, full + "386=1|junk|625=4|")).as("a malformed field between")
                    .isEqualTo("1 1 0  1 4 false null");
        }
    }

    /// What the dialect read of the `NoTradingSessions (386)` group: each field's count and first value.
    private String tradingSessions(final char type, final String body) {
        List<String> seen = new ArrayList<>();
        decode(type, body, new Sink() {
            @Override
            public void onNewOrder(final OeNewOrderView v) {
                seen.add(describe(v));
            }

            @Override
            public void onCancelReplace(final OeCancelReplaceView v) {
                seen.add(describe(v));
            }

            private String describe(final OeNewOrderView v) {
                OeRequestProblem p = v.problem();
                return v.noTradingSessionsCount() + " " + v.rawNoTradingSessions() + " " + v.tradingSessionIdCount()
                        + " " + v.rawTradingSessionId() + " " + v.tradingSessionSubIdCount() + " "
                        + v.rawTradingSessionSubId() + " " + v.tradingSessionsInPlace() + " "
                        + (p == null ? "null" : p.kind() + " " + p.fieldName() + " " + p.tag() + " " + p.value());
            }
        });
        assertThat(seen).hasSize(1);
        return seen.get(0);
    }

    private OrderSeen order(final char type, final String body) {
        List<OrderSeen> seen = new ArrayList<>();
        decode(type, body, new Sink() {
            @Override
            public void onNewOrder(final OeNewOrderView v) {
                seen.add(OrderSeen.of(v));
            }

            @Override
            public void onCancelReplace(final OeCancelReplaceView v) {
                assertThat(v.origClOrdId().toString()).isEqualTo("O-1");
                assertThat(v.side()).isNotNull().isInstanceOf(OeSide.class);
                seen.add(OrderSeen.of(v));
            }
        });
        assertThat(seen).hasSize(1);
        return seen.get(0);
    }

    private String venueOrder(final String body) {
        List<String> outcome = new ArrayList<>();
        decode('D', body, new Sink() {
            @Override
            public void onNewOrder(final OeNewOrderView v) {
                OeInputVenue venue = new OeInputVenue(true, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL);
                venue.dialect(plugin);
                outcome.add(venue.order(body, v));
            }
        });
        return outcome.get(0);
    }

    /// Decodes a message that starts part-way into the array, with other bytes on each side.
    private void decode(final char type, final String body, final OeRequestSink sink) {
        byte[] message = fix(String.valueOf(type), body);
        byte[] buffer = new byte[message.length + 20];
        Arrays.fill(buffer, (byte) '9');
        System.arraycopy(message, 0, buffer, 10, message.length);
        assertThat(plugin.decodeApplicationMessage(type, buffer, 10, message.length, sink)).isTrue();
    }

    private static byte[] fix(final String type, final String body) {
        return ("8=FIXT.1.1|9=1|35=" + type + "|49=C|56=V|34=2|52=20260101-00:00:00|1128=9|" + body + "10=000|")
                .replace('|', '\u0001').getBytes(StandardCharsets.ISO_8859_1);
    }

    /// Fails on a message it does not expect.
    private static class Sink implements OeRequestSink {
        @Override
        public void onNewOrder(final OeNewOrderView view) {
            throw new AssertionError("a new order");
        }

        @Override
        public void onCancel(final OeCancelView view) {
            throw new AssertionError("a cancel");
        }

        @Override
        public void onCancelReplace(final OeCancelReplaceView view) {
            throw new AssertionError("a replace");
        }

        @Override
        public void onMassCancel(final OeMassCancelView view) {
            throw new AssertionError("a mass cancel");
        }
    }
}
