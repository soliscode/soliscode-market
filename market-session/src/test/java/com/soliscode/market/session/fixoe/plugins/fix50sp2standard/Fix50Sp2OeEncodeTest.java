/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.fixoe.spi.OeExecType;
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
import com.sun.management.ThreadMXBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0182: the exact bytes the FIX 5.0 SP2 dialect writes, with each optional field and without it.
/// The codes are written out here, not taken from the dialect's own tables. (That each message is SP2's
/// is `Sp2ConformanceTest`'s, in market-test-support.)
@Tag("unit")
class Fix50Sp2OeEncodeTest {

    private static final long TIME = Instant.parse("2026-03-09T14:07:05.042Z").toEpochMilli();
    private static final String TIME_TEXT = "20260309-14:07:05.042";

    private final Fix50Sp2OeStandardPlugin plugin = new Fix50Sp2OeStandardPlugin();
    private final OeThrottleExtension extension = plugin.throttleExtension();
    private final byte[] out = new byte[8 * 1024];

    @Test
    @DisplayName("an execution report with only what it must have")
    void anExecutionReportWithOnlyWhatItMustHave() {
        MutableOeExecReportView v = new MutableOeExecReportView();
        v.orderId(7L);
        v.execId("E-1");
        v.execType(OeExecType.REJECTED);
        v.ordStatus(OeOrdStatus.REJECTED);
        v.side(OeSide.UNKNOWN, 0);
        assertThat(written(plugin.encodeExecutionReportBody(v, out, 0)))
                .isEqualTo("35=8|37=7|17=E-1|150=8|39=8|54=7|151=0|14=0|6=0|");
    }

    @Test
    @DisplayName("an execution report with every field, and no peg field")
    void anExecutionReportWithEveryField() {
        MutableOeExecReportView v = report(OeExecType.TRADE, OeOrdStatus.PARTIALLY_FILLED);
        v.orderDetails(5, 100L, 6, TIME);
        v.origClOrdId("C-0");
        v.execRefId(41L);
        v.instrumentReference(new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP,
                new BigDecimal("4.25"), LocalDate.of(2030, 1, 15), LocalDate.of(2020, 1, 15), "USD"));
        v.price(100_500_000_000L);
        v.stopPx(99_250_000_000L);
        v.expireDate("20991231");
        v.fill(100_500_000_000L, 40L);
        v.leavesQty(60L);
        v.cumQty(40L);
        v.avgPx(100_500_000_000L);
        v.tradeReportId(42L);
        v.account("ACC1");
        v.peg((byte) 1, -2, 101_000_000_000L);
        v.text("text");
        v.ordRejReason(99);
        v.massStatusReqId("MS-1");
        v.throttleStatus(1);
        v.throttleInst(0);
        assertThat(written(plugin.encodeExecutionReportBody(v, out, 0))).isEqualTo("35=8|37=7|11=C-1|41=C-0|"
                + "584=MS-1|17=E-1|19=41|150=F|39=1|103=99|1=ACC1|55=AAPL|48=91282CJL6|22=1|167=TNOTE|541=20300115|"
                + "225=20200115|223=4.25|54=1|38=100|40=4|44=100.5|99=99.25|59=6|432=20991231|32=40|31=100.5|151=60|"
                + "14=40|6=100.5|60=" + TIME_TEXT + "|880=42|1609=1|1685=0|58=text|");
    }

    @Test
    @DisplayName("each ExecType and OrdStatus has its SP2 code")
    void eachExecTypeAndOrdStatusHasItsCode() {
        Map<OeExecType, String> execTypes = Map.of(OeExecType.NEW, "0", OeExecType.TRADE, "F",
                OeExecType.CANCELLED, "4", OeExecType.REJECTED, "8", OeExecType.REPLACED, "5",
                OeExecType.EXPIRED, "C", OeExecType.TRADE_CANCEL, "H", OeExecType.TRADE_CORRECT, "G",
                OeExecType.SUSPENDED, "9", OeExecType.ORDER_STATUS, "I");
        assertThat(execTypes).containsOnlyKeys(OeExecType.values());
        execTypes.forEach((type, code) -> assertThat(report(report(type, OeOrdStatus.NEW)))
                .contains("|150=" + code + "|39=0|"));
        Map<OeOrdStatus, String> statuses = Map.of(OeOrdStatus.NEW, "0", OeOrdStatus.PARTIALLY_FILLED, "1",
                OeOrdStatus.FILLED, "2", OeOrdStatus.CANCELLED, "4", OeOrdStatus.REJECTED, "8",
                OeOrdStatus.REPLACED, "5", OeOrdStatus.EXPIRED, "C", OeOrdStatus.SUSPENDED, "9");
        assertThat(statuses).containsOnlyKeys(OeOrdStatus.values());
        statuses.forEach((status, code) -> assertThat(report(report(OeExecType.NEW, status)))
                .contains("|150=0|39=" + code + "|"));
    }

    @Test
    @DisplayName("each of the venue's order types, times in force and instructions has its SP2 code")
    void eachOfTheVenuesCodesHasItsSp2Code() {
        // LIMIT, MARKET, IOC, FOK, STOP, STOP_LIMIT, MOO, LOO, MOC, LOC
        String[] ordTypes = {"2", "1", "2", "2", "3", "4", "1", "2", "1", "2"};
        for (int type = 0; type < ordTypes.length; type++) {
            assertThat(details(type, 0, 0)).contains("|40=" + ordTypes[type] + "|59=0|");
        }
        // DAY, GTC, OPG, IOC, FOK, CLO, GTD
        String[] tifs = {"0", "1", "2", "3", "4", "7", "6"};
        for (int tif = 0; tif < tifs.length; tif++) {
            assertThat(details(0, tif, 0)).contains("|40=2|59=" + tifs[tif] + "|");
        }
        assertThat(details(0, 9, 0)).as("no such time in force").doesNotContain("|59=");
        assertThatThrownBy(() -> details(99, 0, 0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("99");

        String[] flags = {"G", "6", "E", "F", "S", "Z"};
        for (int bit = 0; bit < flags.length; bit++) {
            assertThat(details(0, 0, 1 << bit)).contains("|59=0|18=" + flags[bit] + "|151=");
        }
        assertThat(details(0, 0, 0)).doesNotContain("|18=");
        assertThat(details(0, 0, 0b111111)).contains("|18=G 6 E F S Z|");
    }

    @Test
    @DisplayName("a cancel reject, with and without each optional field, for a cancel and a replace")
    void cancelRejects() {
        MutableOeCancelRejectView v = new MutableOeCancelRejectView();
        v.set("7", "C-2", "C-1", OeOrdStatus.NEW, false, 99, "Invalid Price (44)");
        assertThat(written(plugin.encodeOrderCancelRejectBody(v, out, 0)))
                .isEqualTo("35=9|37=7|11=C-2|41=C-1|39=0|434=2|102=99|58=Invalid Price (44)|");
        v.set("NONE", "", "", OeOrdStatus.REJECTED, true, 1, "");
        assertThat(written(plugin.encodeOrderCancelRejectBody(v, out, 0)))
                .isEqualTo("35=9|37=NONE|39=8|434=1|102=1|");
    }

    @Test
    @DisplayName("a business reject, with and without each optional field")
    void businessRejects() {
        MutableOeRejectView v = new MutableOeRejectView();
        v.set("q", 5, "M-1", "text");
        v.refSeqNum(12);
        assertThat(written(plugin.encodeBusinessRejectBody(v, out, 0)))
                .isEqualTo("35=j|45=12|372=q|379=M-1|380=5|58=text|");
        MutableOeRejectView least = new MutableOeRejectView();
        least.set("BE", 3, "");
        assertThat(written(plugin.encodeBusinessRejectBody(least, out, 0))).isEqualTo("35=j|372=BE|380=3|");
    }

    @Test
    @DisplayName("a mass cancel report, accepted and refused, with and without each optional field")
    void massCancelReports() {
        assertThat(written(plugin.encodeMassCancelReportBody(new MutableOeMassCancelReportView()
                .accepted("M-1", '1', 3, "AAPL", "text", TIME).massActionReportId("1a2b-1"), out, 0)))
                .isEqualTo("35=r|11=M-1|37=NONE|1369=1a2b-1|530=1|531=1|533=3|55=AAPL|60=" + TIME_TEXT
                        + "|58=text|");
        assertThat(written(plugin.encodeMassCancelReportBody(new MutableOeMassCancelReportView()
                .accepted("M-1", '7', 0, null, null, TIME).massActionReportId("1a2b-2"), out, 0)))
                .isEqualTo("35=r|11=M-1|37=NONE|1369=1a2b-2|530=7|531=7|533=0|60=" + TIME_TEXT + "|");
        assertThat(written(plugin.encodeMassCancelReportBody(new MutableOeMassCancelReportView()
                .rejected("M-1", '3', "0", "text", TIME).massActionReportId("1a2b-3"), out, 0)))
                .isEqualTo("35=r|11=M-1|37=NONE|1369=1a2b-3|530=3|531=0|532=0|60=" + TIME_TEXT + "|58=text|");
    }

    @Test
    @DisplayName("the throttle extension's messages, for each action, with and without counted types and a throttle")
    void throttleMessages() {
        Map<ThrottleDescription.Action, String> actions = Map.of(ThrottleDescription.Action.QUEUE_INBOUND, "0",
                ThrottleDescription.Action.REJECT, "2", ThrottleDescription.Action.WARNING, "4");
        assertThat(actions).containsOnlyKeys(ThrottleDescription.Action.values());
        actions.forEach((action, code) -> {
            String group = "1610=1|1611=" + code + "|1612=0|1613=500|1614=2|1615=0|";
            ThrottleDescription counted = new ThrottleDescription(500, 2, action, List.of("D", "G"));
            assertThat(written(extension.encodeUserNotificationBody(notification(counted), out, 0)))
                    .isEqualTo("35=CB|926=9|" + group + "1618=2|1619=D|1619=G|58=limits|");
            ThrottleDescription every = new ThrottleDescription(500, 2, action, List.of());
            assertThat(written(extension.encodeUserResponseBody(response(every), out, 0)))
                    .isEqualTo("35=BF|923=R-1|553=USER|926=1|" + group + "927=limits|");
        });
        assertThat(written(extension.encodeUserNotificationBody(notification(null), out, 0)))
                .isEqualTo("35=CB|926=9|58=limits|");
        assertThat(written(extension.encodeUserResponseBody(response(null), out, 0)))
                .isEqualTo("35=BF|923=R-1|553=USER|926=1|927=limits|");
    }

    @Test
    @DisplayName("a message that does not fit is -1, and one is written where it is asked to be")
    void aMessageThatDoesNotFitIsRefused() {
        byte[] small = new byte[64];
        MutableOeExecReportView v = report(OeExecType.NEW, OeOrdStatus.NEW);
        assertThat(plugin.encodeExecutionReportBody(v, small, 0)).isEqualTo(-1);
        assertThat(plugin.encodeExecutionReportBody(v, out, -1)).isEqualTo(-1);
        assertThat(plugin.encodeOrderCancelRejectBody(new MutableOeCancelRejectView(), small, 0)).isEqualTo(-1);
        assertThat(plugin.encodeBusinessRejectBody(new MutableOeRejectView(), small, 0)).isEqualTo(-1);
        assertThat(plugin.encodeMassCancelReportBody(new MutableOeMassCancelReportView(), small, 0)).isEqualTo(-1);
        assertThat(extension.encodeUserNotificationBody(notification(null), small, 0)).isEqualTo(-1);
        assertThat(extension.encodeUserResponseBody(response(null), small, 0)).isEqualTo(-1);

        String atStart = written(plugin.encodeExecutionReportBody(v, out, 0));
        int length = plugin.encodeExecutionReportBody(v, out, 100);
        assertThat(new String(out, 100, length, StandardCharsets.US_ASCII).replace('\u0001', '|'))
                .isEqualTo(atStart);
    }

    @Test
    @DisplayName("an order report and a cancel reject allocate nothing, for every order type")
    void reportsAllocateNothing() {
        MutableOeExecReportView v = report(OeExecType.TRADE, OeOrdStatus.PARTIALLY_FILLED);
        v.price(100_500_000_000L);
        v.fill(100_500_000_000L, 40L);
        v.avgPx(100_500_000_000L);
        v.execInstFlags(0b111111);
        MutableOeCancelRejectView reject = new MutableOeCancelRejectView();
        reject.set("7", "C-2", "C-1", OeOrdStatus.NEW, false, 99, "text");
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long least = Long.MAX_VALUE;
        for (int round = 0; round < 20 && least > 0; round++) { // the first rounds load classes and compile
            long before = threads.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < 20_000; i++) {
                v.orderDetails(i % 10, 100L, i % 7, TIME);
                if (plugin.encodeExecutionReportBody(v, out, 0) <= 0
                        || plugin.encodeOrderCancelRejectBody(reject, out, 0) <= 0) {
                    throw new IllegalStateException("not encoded");
                }
            }
            least = Math.min(least, threads.getCurrentThreadAllocatedBytes() - before);
        }
        assertThat(least / 20_000).as("bytes for each pair of messages").isZero();
    }

    private String details(final int ordType, final int tif, final int execInstFlags) {
        MutableOeExecReportView v = report(OeExecType.NEW, OeOrdStatus.NEW);
        v.orderDetails(ordType, 100L, tif, TIME);
        v.execInstFlags(execInstFlags);
        return report(v);
    }

    private String report(final MutableOeExecReportView v) {
        return written(plugin.encodeExecutionReportBody(v, out, 0));
    }

    private static MutableOeExecReportView report(final OeExecType type, final OeOrdStatus status) {
        MutableOeExecReportView v = new MutableOeExecReportView();
        v.orderId(7L);
        v.execId("E-1");
        v.execType(type);
        v.ordStatus(status);
        v.clOrdId("C-1");
        v.symbol("AAPL");
        v.side(OeSide.BUY, 1);
        return v;
    }

    private String written(final int length) {
        assertThat(length).isPositive();
        return new String(out, 0, length, StandardCharsets.US_ASCII).replace('\u0001', '|');
    }

    private static OeUserNotificationView notification(final @Nullable ThrottleDescription throttle) {
        return new OeUserNotificationView() {
            @Override public int userStatus() { return 9; }

            @Override public CharSequence text() { return "limits"; }

            @Override public @Nullable ThrottleDescription throttle() { return throttle; }
        };
    }

    private static OeUserResponseView response(final @Nullable ThrottleDescription throttle) {
        return new OeUserResponseView() {
            @Override public CharSequence userRequestId() { return "R-1"; }

            @Override public CharSequence username() { return "USER"; }

            @Override public int userStatus() { return 1; }

            @Override public CharSequence userStatusText() { return "limits"; }

            @Override public @Nullable ThrottleDescription throttle() { return throttle; }
        };
    }
}
