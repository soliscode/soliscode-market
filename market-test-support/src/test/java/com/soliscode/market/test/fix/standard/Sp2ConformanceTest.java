/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.standard;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeThrottleExtension;
import com.soliscode.market.api.fixoe.spi.OeUserNotificationView;
import com.soliscode.market.api.fixoe.spi.OeUserResponseView;
import com.soliscode.market.api.fixoe.spi.ThrottleDescription;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.MutableOeMassCancelReportView;
import com.soliscode.market.session.fixoe.MutableOeRejectView;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0182 (Feature 040 §6.2): every message the FIX 5.0 SP2 dialect writes, in every shape the venue
/// sends, is one the reference dictionary has: its fields, their values, what it requires, and each
/// group's first field, order and count. Each field the dialect writes is also checked by its SP2
/// name, because the same tag can be another field in FIX 4.4 (1096 is one).
@Tag("unit")
class Sp2ConformanceTest {

    private static final FixDictionary SP2 = FixDictionary.fix50Sp2();
    private static final long TIME = Instant.parse("2026-03-09T14:07:05.042Z").toEpochMilli();
    private static final String SOH = "\u0001";

    /// Every field the dialect writes, by its SP2 name.
    private static final Map<Integer, String> WRITTEN = written();

    private final OeFixFormatPlugin plugin = new Fix50Sp2OeStandardPlugin();
    private final OeThrottleExtension extension = new Fix50Sp2OeStandardPlugin().throttleExtension();
    private final byte[] out = new byte[8 * 1024];
    private final Set<Integer> seen = new TreeSet<>();

    private static Map<Integer, String> written() {
        Map<Integer, String> names = new HashMap<>();
        for (final String field : ("1 Account,6 AvgPx,11 ClOrdID,14 CumQty,17 ExecID,18 ExecInst,19 ExecRefID,"
                + "22 SecurityIDSource,31 LastPx,32 LastQty,37 OrderID,38 OrderQty,39 OrdStatus,40 OrdType,"
                + "41 OrigClOrdID,44 Price,45 RefSeqNum,48 SecurityID,54 Side,55 Symbol,58 Text,59 TimeInForce,"
                + "60 TransactTime,99 StopPx,102 CxlRejReason,103 OrdRejReason,150 ExecType,151 LeavesQty,"
                + "167 SecurityType,223 CouponRate,225 IssueDate,372 RefMsgType,379 BusinessRejectRefID,"
                + "380 BusinessRejectReason,432 ExpireDate,434 CxlRejResponseTo,530 MassCancelRequestType,"
                + "531 MassCancelResponse,532 MassCancelRejectReason,533 TotalAffectedOrders,541 MaturityDate,"
                + "553 Username,584 MassStatusReqID,880 TrdMatchID,923 UserRequestID,926 UserStatus,"
                + "927 UserStatusText,1369 MassActionReportID,1609 ThrottleStatus,1610 NoThrottles,"
                + "1611 ThrottleAction,1612 ThrottleType,1613 ThrottleNoMsgs,1614 ThrottleTimeInterval,"
                + "1615 ThrottleTimeUnit,1618 NoThrottleMsgType,1619 ThrottleMsgType,1685 ThrottleInst")
                .split(",")) {
            String[] words = field.split(" ");
            names.put(Integer.parseInt(words[0]), words[1]);
        }
        return names;
    }

    // ------------------------------------------------------------- every message

    @Test
    @DisplayName("every message in every shape the venue sends is SP2's, and every field has its SP2 name")
    void everyMessageInEveryShapeIsSp2s() {
        executionReports();
        rejects();
        massCancelReports();
        userMessages();

        assertThat(seen).as("every field the dialect writes was sent").containsExactlyInAnyOrderElementsOf(
                WRITTEN.keySet());
        WRITTEN.forEach((tag, name) -> assertThat(SP2.name(tag)).as("%s", tag).isEqualTo(name));
        assertThat(seen).as("FIX 4.4's TradeReportID and its peg fields").doesNotContain(571, 211, 1094, 1096);
    }

    private void executionReports() {
        for (final OrderType type : OrderType.values()) {
            for (final TimeInForce tif : TimeInForce.values()) {
                for (final OeExecType execType : OeExecType.values()) {
                    MutableOeExecReportView v = report(execType);
                    v.orderDetails(type.wireValue(), 100L, tif.wireValue(), TIME);
                    String body = conforms(v);
                    assertThat(body).contains(SOH + "40=" + expectedOrdType(type) + SOH)
                            .contains(SOH + "59=" + expectedTif(tif) + SOH);
                }
            }
        }
        for (final OeOrdStatus status : OeOrdStatus.values()) {
            MutableOeExecReportView v = report(OeExecType.ORDER_STATUS);
            v.ordStatus(status);
            fill(v);
            conforms(v);
        }
        for (int flags = 0; flags < 64; flags++) {
            MutableOeExecReportView v = report(OeExecType.NEW);
            v.orderDetails(0, 100L, 0, TIME);
            v.execInstFlags(flags);
            String sent = execInst(flags);
            assertThat(conforms(v)).matches(sent.isEmpty() ? b -> !b.contains(SOH + "18=")
                    : b -> b.contains(SOH + "18=" + sent + SOH));
        }
    }

    /// Every optional field, a peg among them, whose fields are never written.
    private static void fill(final MutableOeExecReportView v) {
        v.orderDetails(OrderType.STOP_LIMIT.wireValue(), 100L, TimeInForce.GTD.wireValue(), TIME);
        v.origClOrdId("C-0");
        v.execRefId(41L);
        v.instrumentReference(new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP,
                new java.math.BigDecimal("4.25"), java.time.LocalDate.of(2030, 1, 15),
                java.time.LocalDate.of(2020, 1, 15), "USD"));
        v.price(100_500_000_000L);
        v.stopPx(99_250_000_000L);
        v.expireDate("20991231");
        v.fill(100_500_000_000L, 40L);
        v.avgPx(100_500_000_000L);
        v.tradeReportId(42L);
        v.account("ACC1");
        v.execInstFlags(ExecInstFlags.AON | ExecInstFlags.CINB);
        v.peg(PegType.MARKET_PEG.wireValue(), -2, 101_000_000_000L);
        v.text("text");
        v.ordRejReason(99);
        v.massStatusReqId("MS-1");
        v.throttleStatus(1);
        v.throttleInst(0);
    }

    private static String execInst(final int flags) {
        List<String> values = new ArrayList<>();
        for (final String flag : new String[] {"G" + ExecInstFlags.AON, "6" + ExecInstFlags.PDI,
            "E" + ExecInstFlags.DNI, "F" + ExecInstFlags.DNR, "S" + ExecInstFlags.SUSPEND,
            "Z" + ExecInstFlags.CINB}) {
            if ((flags & Integer.parseInt(flag.substring(1))) != 0) {
                values.add(flag.substring(0, 1));
            }
        }
        return String.join(" ", values);
    }

    private static char expectedOrdType(final OrderType type) {
        return switch (type) {
            case MARKET, MOO, MOC -> '1';
            case LIMIT, IOC, FOK, LOO, LOC -> '2';
            case STOP -> '3';
            case STOP_LIMIT -> '4';
        };
    }

    private static char expectedTif(final TimeInForce tif) {
        return tif.wireValue() == 5 ? '7' : (char) ('0' + tif.wireValue());
    }

    private void rejects() {
        for (final OeOrdStatus status : OeOrdStatus.values()) {
            for (final boolean cancel : new boolean[] {true, false}) {
                MutableOeCancelRejectView v = new MutableOeCancelRejectView();
                v.set("NONE", "C-2", "C-1", status, cancel, 99, "Invalid Price (44)");
                conforms(plugin.encodeOrderCancelRejectBody(v, out, 0));
            }
        }
        for (final int reason : new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10}) {
            MutableOeRejectView v = new MutableOeRejectView();
            v.set("q", reason, "M-1", "Rate limit exceeded");
            v.refSeqNum(12);
            conforms(plugin.encodeBusinessRejectBody(v, out, 0));
            v.set("q", reason, "");
            conforms(plugin.encodeBusinessRejectBody(v, out, 0));
        }
    }

    private void massCancelReports() {
        for (final char type : new char[] {'1', '7'}) {
            for (final @Nullable String symbol : new String[] {null, "AAPL"}) {
                conforms(plugin.encodeMassCancelReportBody(new MutableOeMassCancelReportView()
                        .accepted("M-1", type, 3, symbol, "text", TIME).massActionReportId("1a2b-1"), out, 0));
            }
        }
        for (final char type : new char[] {'1', '3', '7'}) {
            for (final String reason : new String[] {"0", "99"}) {
                conforms(plugin.encodeMassCancelReportBody(new MutableOeMassCancelReportView()
                        .rejected("M-1", type, reason, "text", TIME).massActionReportId("1a2b-2"), out, 0));
            }
        }
    }

    private void userMessages() {
        for (final ThrottleDescription.Action action : ThrottleDescription.Action.values()) {
            for (final List<String> counted : List.of(List.<String>of(), List.of("D"), List.of("D", "G", "q"))) {
                ThrottleDescription throttle = new ThrottleDescription(500, 1, action, counted);
                conforms(extension.encodeUserNotificationBody(notification(9, "text", throttle), out, 0));
                conforms(extension.encodeUserResponseBody(response(1, "text", throttle), out, 0));
            }
        }
        conforms(extension.encodeUserNotificationBody(notification(1, "", null), out, 0));
        conforms(extension.encodeUserResponseBody(response(3, "", null), out, 0));
    }

    // ------------------------------------------------------------- exact values

    @ParameterizedTest
    @CsvSource({"1,1", "2,2", "5,5", "6,6", "0,7", "3,7", "7,7", "9,7", "72,7", "-1,7"})
    @DisplayName("a session reject repeats a side of 1, 2, 5 or 6, and is otherwise undisclosed")
    void aSessionRejectsSide(final int raw, final char written) {
        MutableOeExecReportView v = report(OeExecType.REJECTED);
        v.side(OeSide.UNKNOWN, raw);
        assertThat(conforms(v)).contains(SOH + "54=" + written + SOH).doesNotContain(SOH + "40=");
    }

    @Test
    @DisplayName("a time in force with no SP2 value is left out, and an unknown order type is an error")
    void aTimeInForceWithNoSp2ValueIsLeftOut() {
        MutableOeExecReportView v = report(OeExecType.NEW);
        v.orderDetails(0, 100L, 9, TIME);
        assertThat(conforms(v)).doesNotContain(SOH + "59=");
        v.orderDetails(99, 100L, 0, TIME);
        assertThatThrownBy(() -> plugin.encodeExecutionReportBody(v, out, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("99");
    }

    @Test
    @DisplayName("each message's exact bytes, with a fill's id in 880 and the response's text in 927")
    void eachMessagesExactBytes() {
        MutableOeExecReportView v = report(OeExecType.TRADE);
        fill(v);
        assertThat(conforms(v)).isEqualTo(soh("35=8|37=7|11=C-1|41=C-0|584=MS-1|17=E-1|19=41|150=F|39=0|103=99|"
                + "1=ACC1|55=AAPL|48=91282CJL6|22=1|167=TNOTE|541=20300115|225=20200115|223=4.25|54=1|38=100|40=4|"
                + "44=100.5|99=99.25|59=6|432=20991231|18=G Z|32=40|31=100.5|151=0|14=0|6=100.5|"
                + "60=20260309-14:07:05.042|880=42|1609=1|1685=0|58=text|"));
        ThrottleDescription throttle = new ThrottleDescription(500, 1, ThrottleDescription.Action.WARNING,
                List.of("D", "G"));
        String group = "1610=1|1611=4|1612=0|1613=500|1614=1|1615=0|1618=2|1619=D|1619=G|";
        assertThat(conforms(extension.encodeUserResponseBody(response(1, "t", throttle), out, 0)))
                .isEqualTo(soh("35=BF|923=R-1|553=USER|926=1|" + group + "927=t|"));
        assertThat(conforms(extension.encodeUserNotificationBody(notification(6, "t", throttle), out, 0)))
                .isEqualTo(soh("35=CB|926=6|" + group + "58=t|"));
        assertThat(conforms(plugin.encodeMassCancelReportBody(new MutableOeMassCancelReportView()
                .accepted("M-1", '7', 2, null, null, TIME).massActionReportId("1a2b-1"), out, 0)))
                .isEqualTo(soh("35=r|11=M-1|37=NONE|1369=1a2b-1|530=7|531=7|533=2|60=20260309-14:07:05.042|"));
    }

    @Test
    @DisplayName("a message that does not fit is not written, and one is written at an offset")
    void aMessageThatDoesNotFitIsNotWritten() {
        byte[] small = new byte[64];
        ThrottleDescription many = new ThrottleDescription(1, 1, ThrottleDescription.Action.REJECT,
                java.util.Collections.nCopies(2000, "D"));
        assertThat(plugin.encodeExecutionReportBody(report(OeExecType.NEW), small, 0)).isEqualTo(-1);
        assertThat(plugin.encodeOrderCancelRejectBody(new MutableOeCancelRejectView(), small, 0)).isEqualTo(-1);
        assertThat(plugin.encodeBusinessRejectBody(new MutableOeRejectView(), small, 0)).isEqualTo(-1);
        assertThat(plugin.encodeMassCancelReportBody(new MutableOeMassCancelReportView(), small, 0)).isEqualTo(-1);
        assertThat(extension.encodeUserNotificationBody(notification(1, "", null), small, 0)).isEqualTo(-1);
        assertThat(extension.encodeUserResponseBody(response(1, "", many), out, 0)).isEqualTo(-1);
        int length = plugin.encodeExecutionReportBody(report(OeExecType.NEW), out, 100);
        assertThat(new String(out, 100, length, java.nio.charset.StandardCharsets.US_ASCII)).startsWith("35=8" + SOH);
        assertThat(plugin.encodeExecutionReportBody(report(OeExecType.NEW), out, -1)).isEqualTo(-1);
    }

    // ------------------------------------------------------------- the checker itself

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "35=CB|926=1|1610=1|1611=2|1612=0|;",
        "35=CB|1610=1|1611=2|;UserStatus (926), required, is missing",
        "35=CB|926=1|926=1|;UserStatus (926) comes twice",
        "35=CB|926=1|44=1|;Price (44) is not allowed here in 35=CB",
        "35=CB|926=77|;UserStatus (926) has no value 77",
        "35=CB|926=1|58=|;Text (58) is empty",
        "35=CB|926=1|1610=1|1612=0|1611=2|;ThrottleType (1612) starts the group of NoThrottles (1610)",
        "35=CB|926=1|1610=1|1611=2|1613=5|1612=0|"
                + ";ThrottleType (1612) is out of order in the group of NoThrottles (1610)",
        "35=CB|926=1|1610=2|1611=2|;NoThrottles (1610) is 2 but there are 1",
        "35=CB|926=1|1610=1|1611=2|1618=1|1619=D|1619=G|;NoThrottleMsgType (1618) is 1 but there are 2",
        "35=ZZ|;no known MsgType first", "926=1|;no known MsgType first", "35=CB|926=1|junk|;not a field: junk"})
    @DisplayName("the checker finds each kind of problem, and none in a good message")
    void theCheckerFindsEachKindOfProblem(final String body, final @Nullable String problem) {
        List<String> found = SP2.problems(soh(body));
        if (problem == null) {
            assertThat(found).isEmpty();
        } else {
            assertThat(found).contains(problem);
        }
    }

    // ------------------------------------------------------------- helpers

    private static MutableOeExecReportView report(final OeExecType execType) {
        MutableOeExecReportView v = new MutableOeExecReportView();
        v.orderId(7L);
        v.execId("E-1");
        v.execType(execType);
        v.ordStatus(OeOrdStatus.NEW);
        v.clOrdId("C-1");
        v.symbol("AAPL");
        v.side(OeSide.BUY, 1);
        return v;
    }

    private static OeUserNotificationView notification(final int status, final String text,
            final @Nullable ThrottleDescription throttle) {
        return new OeUserNotificationView() {
            @Override public int userStatus() { return status; }

            @Override public CharSequence text() { return text; }

            @Override public @Nullable ThrottleDescription throttle() { return throttle; }
        };
    }

    private static OeUserResponseView response(final int status, final String text,
            final @Nullable ThrottleDescription throttle) {
        return new OeUserResponseView() {
            @Override public CharSequence userRequestId() { return "R-1"; }

            @Override public CharSequence username() { return "USER"; }

            @Override public int userStatus() { return status; }

            @Override public CharSequence userStatusText() { return text; }

            @Override public @Nullable ThrottleDescription throttle() { return throttle; }
        };
    }

    private String conforms(final MutableOeExecReportView view) {
        return conforms(plugin.encodeExecutionReportBody(view, out, 0));
    }

    private String conforms(final int length) {
        assertThat(length).isPositive();
        String body = FixDictionary.text(out, length);
        assertThat(SP2.problems(body)).as(body.replace(SOH, "|")).isEmpty();
        for (final String field : body.split(SOH)) {
            int tag = Integer.parseInt(field.substring(0, field.indexOf('=')));
            if (tag != 35) {
                seen.add(tag);
            }
        }
        return body;
    }

    private static String soh(final String body) {
        return body.replace("|", SOH);
    }
}
