/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.MutableOeMassCancelReportView;
import com.soliscode.market.session.fixoe.OeNumericCodes;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;
import com.soliscode.market.session.fixp.sbe.oe.generated.BusinessMessageRejectDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.ExecutionReportDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.MessageHeaderDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelRejectDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.OrderMassCancelReportDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.PriceNULLDecoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 design §5.2, §5.3 (T-0433): each outbound message written from a report view carries,
/// field for field, the tags FIX 4.4's encoder writes from the same view, with the same values:
/// what FIX leaves out is null in SBE. A frame is whole: its SOFH, the SBE header on the venue's
/// schema, the venue's header with the number and time left for the session to write.
@Tag("unit")
class SbeReportEncoderTest {

    private static final long NULL_PRICE = PriceNULLDecoder.mantissaNullValue();
    private static final DateTimeFormatter FIX_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private final SbeReportEncoder encoder = new SbeReportEncoder();
    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);
    private final MessageHeaderDecoder header = new MessageHeaderDecoder();

    /// FIX 4.4's tags and values for a body (`35=8|...`), MsgType left out.
    private static Map<Integer, String> fixTags(final byte[] body, final int length) {
        Map<Integer, String> tags = new LinkedHashMap<>();
        for (final String field : new String(body, 0, length, StandardCharsets.US_ASCII).split("\u0001")) {
            int eq = field.indexOf('=');
            int tag = Integer.parseInt(field.substring(0, eq));
            if (tag != 35) {
                tags.put(tag, field.substring(eq + 1));
            }
        }
        return tags;
    }

    private static String decimal(final long mantissa) {
        return BigDecimal.valueOf(mantissa, 9).stripTrailingZeros().toPlainString();
    }

    private static void put(final Map<Integer, String> tags, final int tag, final String value) {
        if (!value.isEmpty()) {
            tags.put(tag, value);
        }
    }

    private static void putChar(final Map<Integer, String> tags, final int tag, final byte value) {
        if (value != 0) {
            tags.put(tag, String.valueOf((char) value));
        }
    }

    private static void putPrice(final Map<Integer, String> tags, final int tag, final long mantissa) {
        if (mantissa != NULL_PRICE) {
            tags.put(tag, decimal(mantissa));
        }
    }

    private int wrap(final int templateId) {
        assertThat(Sofh.frameLength(frame, 0, frame.capacity(), FixpSettings.MAX_FRAME_BYTES)).isPositive();
        header.wrap(frame, Sofh.HEADER_LENGTH);
        assertThat(header.schemaId()).isEqualTo(FixpOutboundHeader.APPLICATION_SCHEMA_ID);
        assertThat(header.templateId()).isEqualTo(templateId);
        assertThat(FixpOutboundHeader.isApplication(frame, 0)).isTrue();
        return Sofh.MIN_FRAME_LENGTH;
    }

    /// The SBE ExecutionReport as the FIX tags it stands for.
    private Map<Integer, String> sbeTags() {
        int block = wrap(ExecutionReportDecoder.TEMPLATE_ID);
        ExecutionReportDecoder d = new ExecutionReportDecoder().wrap(frame, block, header.blockLength(),
                header.version());
        assertThat(d.possRetrans()).isEqualTo(com.soliscode.market.session.fixp.sbe.oe.generated.BooleanType.FALSE);
        Map<Integer, String> t = new LinkedHashMap<>();
        t.put(37, Long.toString(d.orderId()));
        put(t, 11, d.clOrdId());
        put(t, 41, d.origClOrdId());
        put(t, 584, d.massStatusReqId());
        put(t, 17, d.execId());
        if (d.execRefId() != ExecutionReportDecoder.execRefIdNullValue()) {
            t.put(19, Long.toString(d.execRefId()));
        }
        putChar(t, 150, d.execType());
        putChar(t, 39, d.ordStatus());
        if (d.ordRejReason() != ExecutionReportDecoder.ordRejReasonNullValue()) {
            t.put(103, Integer.toString(d.ordRejReason()));
        }
        put(t, 1, d.account());
        put(t, 55, d.symbol());
        put(t, 48, d.securityId());
        putChar(t, 22, d.securityIdSource());
        put(t, 167, d.securityType());
        put(t, 541, d.maturityDate());
        put(t, 225, d.issueDate());
        putPrice(t, 223, d.couponRate().mantissa());
        putChar(t, 54, d.side());
        orderTags(t, d);
        if (d.lastQty() != ExecutionReportDecoder.lastQtyNullValue()) {
            t.put(32, Long.toString(d.lastQty()));
        }
        putPrice(t, 31, d.lastPx().mantissa());
        t.put(151, Long.toString(d.leavesQty()));
        t.put(14, Long.toString(d.cumQty()));
        putPrice(t, 6, d.avgPx().mantissa());
        if (d.transactTime() != ExecutionReportDecoder.transactTimeNullValue()) {
            t.put(60, FIX_TIME.format(Instant.ofEpochMilli(d.transactTime() / 1_000_000L)));
        }
        if (d.tradeReportId() != ExecutionReportDecoder.tradeReportIdNullValue()) {
            t.put(571, Long.toString(d.tradeReportId()));
        }
        putChar(t, 1094, d.pegPriceType());
        putPrice(t, 1096, d.pegLimitPrice().mantissa());
        putChar(t, 21, d.handlInst());
        put(t, 58, d.text());
        return t;
    }

    private static void orderTags(final Map<Integer, String> t, final ExecutionReportDecoder d) {
        if (d.orderQty() != ExecutionReportDecoder.orderQtyNullValue()) {
            t.put(38, Long.toString(d.orderQty()));
        }
        putChar(t, 40, d.ordType());
        putPrice(t, 44, d.price().mantissa());
        putPrice(t, 99, d.stopPx().mantissa());
        if (d.pegOffsetValue() != ExecutionReportDecoder.pegOffsetValueNullValue()) {
            t.put(211, Integer.toString(d.pegOffsetValue()));
        }
        putChar(t, 59, d.timeInForce());
        put(t, 432, d.expireDate());
        put(t, 18, String.join(" ", d.execInst().split("")));
    }

    private void sameAsFix(final String name, final Consumer<MutableOeExecReportView> fill) {
        MutableOeExecReportView view = new MutableOeExecReportView();
        view.orderId(281_474_976_710_657L);
        view.execId("1234567");
        view.side(OeSide.BUY, 1);
        fill.accept(view);
        byte[] fix = new byte[4096];
        int fixLength = new Fix44OeStandardPlugin().encodeExecutionReportBody(view, fix, 0);
        encoder.executionReport(view, false, frame, 0);

        assertThat(sbeTags()).as(name).containsExactlyInAnyOrderEntriesOf(fixTags(fix, fixLength));
    }

    @Test
    @DisplayName("T-0511: an ExecutionReport carries the trade's log incarnation beside its number, or null")
    void tradeIncarnation() {
        MutableOeExecReportView view = new MutableOeExecReportView();
        view.orderId(7L);
        view.execId("AAAAAAAAAAAAAAAAAAAB");
        view.side(OeSide.BUY, 1);
        view.fill(10_000_000_001L, 40L);
        view.tradeReportId(99L);
        view.tradeIncarnation(0x7654_3210_FEDC_BA98L);
        encoder.executionReport(view, false, frame, 0);
        ExecutionReportDecoder d = new ExecutionReportDecoder().wrap(frame,
                wrap(ExecutionReportDecoder.TEMPLATE_ID), header.blockLength(), header.version());
        assertThat(header.version()).as("schema version 2").isEqualTo(2);
        assertThat(d.tradeReportId()).isEqualTo(99L);
        assertThat(d.tradeIncarnation()).isEqualTo(0x7654_3210_FEDC_BA98L);

        view.tradeIncarnation(0L);
        encoder.executionReport(view, false, frame, 0);
        d.wrap(frame, wrap(ExecutionReportDecoder.TEMPLATE_ID), header.blockLength(), header.version());
        assertThat(d.tradeReportId()).isEqualTo(99L);
        assertThat(d.tradeIncarnation()).as("a venue with no log incarnation")
                .isEqualTo(ExecutionReportDecoder.tradeIncarnationNullValue());

        view.reset();
        view.orderId(7L);
        view.execId("5");
        view.side(OeSide.BUY, 1);
        encoder.executionReport(view, false, frame, 0);
        d.wrap(frame, wrap(ExecutionReportDecoder.TEMPLATE_ID), header.blockLength(), header.version());
        assertThat(d.tradeReportId()).isEqualTo(ExecutionReportDecoder.tradeReportIdNullValue());
        assertThat(d.tradeIncarnation()).as("no trade, no incarnation")
                .isEqualTo(ExecutionReportDecoder.tradeIncarnationNullValue());
    }

    @Test
    @DisplayName("an ExecutionReport carries FIX's tags and values, for each kind of report")
    void executionReports() {
        sameAsFix("a new limit order with every detail", v -> {
            v.execType(OeExecType.NEW);
            v.ordStatus(OeOrdStatus.NEW);
            v.clOrdId("C1");
            v.account("ACCT1");
            v.symbol("UST10Y");
            v.instrumentReference(new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP,
                    new BigDecimal("4.125"), java.time.LocalDate.of(2035, 11, 15), java.time.LocalDate.of(2025, 11, 15),
                    "USD"));
            v.orderDetails(2, 100L, 6, 1_800_000_000_123L);
            v.price(10_250_000_000L);
            v.expireDate("20991231");
            v.execInstFlags(ExecInstFlags.AON | ExecInstFlags.SUSPEND | ExecInstFlags.CINB);
            v.leavesQty(100L);
        });
        sameAsFix("a partial fill", v -> {
            v.execType(OeExecType.TRADE);
            v.ordStatus(OeOrdStatus.PARTIALLY_FILLED);
            v.clOrdId("C1");
            v.symbol("AAPL");
            v.orderDetails(1, 100L, 3, 1_800_000_000_000L);
            v.fill(10_000_000_001L, 40L);
            v.tradeReportId(99L);
            v.cumQty(40L);
            v.leavesQty(60L);
            v.avgPx(10_000_000_001L);
        });
        sameAsFix("a stop and a sell", v -> {
            v.execType(OeExecType.NEW);
            v.ordStatus(OeOrdStatus.NEW);
            v.side(OeSide.SELL, 2);
            v.orderDetails(5, 10L, 0, 0L);
            v.price(9_000_000_000L);
            v.stopPx(9_100_000_000L);
        });
        sameAsFix("a reject without the order's details", v -> {
            v.execType(OeExecType.REJECTED);
            v.ordStatus(OeOrdStatus.REJECTED);
            v.clOrdId("C2");
            v.ordRejReason(1);
            v.text("Unknown symbol: ZZZZ");
        });
        sameAsFix("a bust", v -> {
            v.execType(OeExecType.TRADE_CANCEL);
            v.ordStatus(OeOrdStatus.NEW);
            v.origClOrdId("C0");
            v.execRefId(77L);
        });
        sameAsFix("an order status", v -> {
            v.execType(OeExecType.ORDER_STATUS);
            v.ordStatus(OeOrdStatus.NEW);
            v.massStatusReqId("MS-1");
        });
        for (final PegType peg : PegType.values()) {
            sameAsFix("a " + peg + " peg", v -> {
                v.execType(OeExecType.REPLACED);
                v.ordStatus(OeOrdStatus.REPLACED);
                v.orderDetails(2, 5L, 0, 0L);
                v.peg(peg.wireValue(), peg == PegType.MID_PEG ? 0 : -3, peg == PegType.BID_PEG ? 0L : 12_000_000_000L);
            });
        }
    }

    @Test
    @DisplayName("T-0182: Side is the request's digit on a reject with no details, buy when it has none, and the "
            + "order's with details, as on FIX 4.4")
    void sides() {
        for (final int raw : new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 12, 'H', ' '}) {
            sameAsFix("a session reject of side " + raw, v -> {
                v.execType(OeExecType.REJECTED);
                v.ordStatus(OeOrdStatus.REJECTED);
                v.clOrdId("C3");
                v.side(OeNumericCodes.side(raw), raw);
            });
            assertThat(sbeTags().get(54)).as("side %d", raw).isEqualTo(raw >= 1 && raw <= 9 ? "" + raw : "1");
        }
        for (final OeSide side : new OeSide[] {OeSide.BUY, OeSide.SELL}) {
            int raw = side == OeSide.BUY ? 1 : 2; // a short sale is kept, and reported, as a sell
            for (final OeExecType type : new OeExecType[] {OeExecType.NEW, OeExecType.TRADE, OeExecType.REPLACED,
                OeExecType.CANCELLED, OeExecType.REJECTED}) {
                sameAsFix(type + " of a " + side, v -> {
                    v.execType(type);
                    v.ordStatus(type == OeExecType.REJECTED ? OeOrdStatus.REJECTED : OeOrdStatus.NEW);
                    v.side(side, raw);
                    v.orderDetails(0, 10L, 0, 0L);
                    v.price(9_000_000_000L);
                });
                assertThat(sbeTags().get(54)).as("%s of a %s", type, side).isEqualTo("" + raw);
            }
        }
    }

    @Test
    @DisplayName("each ExecType and OrdStatus has FIX's value")
    void enumerations() {
        for (final OeExecType t : OeExecType.values()) {
            sameAsFix("ExecType " + t, v -> {
                v.execType(t);
                v.ordStatus(OeOrdStatus.NEW);
            });
        }
        for (final OeOrdStatus s : OeOrdStatus.values()) {
            sameAsFix("OrdStatus " + s, v -> {
                v.execType(OeExecType.NEW);
                v.ordStatus(s);
            });
        }
    }

    @Test
    @DisplayName("an OrderCancelReject carries FIX's tags and values")
    void cancelReject() {
        MutableOeCancelRejectView view = new MutableOeCancelRejectView();
        view.set("281474976710657", "C1-X", "C1", OeOrdStatus.PARTIALLY_FILLED, false, OeCodes.CXL_REJ_TOO_LATE,
                "Order already terminal");
        byte[] fix = new byte[4096];
        int fixLength = new Fix44OeStandardPlugin().encodeOrderCancelRejectBody(view, fix, 0);
        encoder.cancelReject(view, frame, 0);

        int block = wrap(OrderCancelRejectDecoder.TEMPLATE_ID);
        OrderCancelRejectDecoder d = new OrderCancelRejectDecoder().wrap(frame, block, header.blockLength(),
                header.version());
        Map<Integer, String> t = new LinkedHashMap<>();
        put(t, 37, d.orderId());
        put(t, 11, d.clOrdId());
        put(t, 41, d.origClOrdId());
        putChar(t, 39, d.ordStatus());
        putChar(t, 434, d.cxlRejResponseTo());
        t.put(102, Integer.toString(d.cxlRejReason()));
        put(t, 58, d.text());
        assertThat(t).containsExactlyInAnyOrderEntriesOf(fixTags(fix, fixLength));
    }

    @Test
    @DisplayName("an OrderMassCancelReport carries the view's fields, accepted and rejected")
    void massCancelReports() {
        MutableOeMassCancelReportView accepted = new MutableOeMassCancelReportView().accepted("M1", '1', 3, "AAPL",
                null, 1_800_000_000_000L);
        encoder.massCancelReport(accepted, frame, 0);
        OrderMassCancelReportDecoder d = new OrderMassCancelReportDecoder().wrap(frame,
                wrap(OrderMassCancelReportDecoder.TEMPLATE_ID), header.blockLength(), header.version());
        assertThat(d.orderId()).isEqualTo(accepted.orderId().toString());
        assertThat(d.clOrdId()).isEqualTo("M1");
        assertThat((char) d.massCancelRequestType()).isEqualTo('1');
        assertThat((char) d.massCancelResponse()).isEqualTo(accepted.massCancelResponse());
        assertThat(d.massCancelRejectReason())
                .isEqualTo(OrderMassCancelReportDecoder.massCancelRejectReasonNullValue());
        assertThat(d.totalAffectedOrders()).isEqualTo(3);
        assertThat(d.symbol()).isEqualTo("AAPL");
        assertThat(d.transactTime()).isEqualTo(1_800_000_000_000_000_000L);
        assertThat(d.text()).isEmpty();

        MutableOeMassCancelReportView rejected = new MutableOeMassCancelReportView().rejected("M2", '7', "99",
                "Rate limit exceeded", 1L);
        encoder.massCancelReport(rejected, frame, 0);
        d.wrap(frame, wrap(OrderMassCancelReportDecoder.TEMPLATE_ID), header.blockLength(), header.version());
        assertThat((char) d.massCancelResponse()).isEqualTo('0');
        assertThat(d.massCancelRejectReason()).isEqualTo(99);
        assertThat(d.totalAffectedOrders()).isEqualTo(OrderMassCancelReportDecoder.totalAffectedOrdersNullValue());
        assertThat(d.symbol()).isEmpty();
        assertThat(d.text()).isEqualTo("Rate limit exceeded");
    }

    @Test
    @DisplayName("a BusinessMessageReject names the message's number, template and id; a Text too long is cut")
    void businessReject() {
        String longText = "x".repeat(5_000);
        int length = encoder.businessReject(42L, 3, 5, "C-REF", longText, frame, 0);
        assertThat(length).isEqualTo(Sofh.MIN_FRAME_LENGTH + BusinessMessageRejectDecoder.BLOCK_LENGTH + 2 + 4_000);
        BusinessMessageRejectDecoder d = new BusinessMessageRejectDecoder().wrap(frame,
                wrap(BusinessMessageRejectDecoder.TEMPLATE_ID), header.blockLength(), header.version());
        assertThat(d.refSeqNum()).isEqualTo(42L);
        assertThat(d.refMsgType()).isEqualTo(3);
        assertThat(d.businessRejectReason()).isEqualTo((short) 5);
        assertThat(d.businessRejectRefId()).isEqualTo("C-REF");
        assertThat(d.text()).as("var data is read once").isEqualTo("x".repeat(4_000));

        encoder.businessReject(1L, 1, 3, "AN-ID-LONGER-THAN-TWENTY", "t", frame, 0);
        d.wrap(frame, wrap(BusinessMessageRejectDecoder.TEMPLATE_ID), header.blockLength(), header.version());
        assertThat(d.businessRejectRefId()).as("an id the field cannot hold is left out").isEmpty();
    }

    @Test
    @DisplayName("the venue's header is left for the session: number and time 0, possRetrans false")
    void venueHeader() {
        MutableOeExecReportView view = new MutableOeExecReportView();
        view.execType(OeExecType.NEW);
        view.ordStatus(OeOrdStatus.NEW);
        view.execId("1");
        int length = encoder.executionReport(view, true, frame, 0);
        assertThat(length).isGreaterThan(FixpOutboundHeader.MIN_LENGTH);
        assertThat(frame.getLong(FixpOutboundHeader.SEQ_NUM_OFFSET)).isZero();
        assertThat(frame.getLong(FixpOutboundHeader.SENDING_TIME_OFFSET)).isZero();
        assertThat(frame.getByte(FixpOutboundHeader.POSS_RETRANS_OFFSET)).isZero();
    }
}
