/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix44standard;

import java.nio.charset.StandardCharsets;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeRejectView;

/// The FIX 4.4 outbound order-entry body encoders: `ExecutionReport (35=8)`,
/// `OrderCancelReject (35=9)` and `BusinessMessageReject (35=j)` as raw ASCII bytes (F-040,
/// Rule ENC-1), starting with the `35=<MsgType><SOH>` prefix and without the session header or
/// trailer, which the platform's framer adds.
///
/// **Wire parity (Rule MIG-2).** The bytes equal what the pre-plugin path produced through
/// Artio's generated encoders: fields in the order of the session dictionary's message
/// definition (not the order the old builder called its setters in), optional string fields
/// omitted when empty, and decimals written without trailing zeros (`100.5`, `100`, `0`).
/// `Fix44OeWireParityTest` holds the two paths equal.
///
/// Thread safety: stateless; safe from the three threads that send order-entry messages.
/// Allocation-free except for a non-empty `ExecInst (18)` (as before the plugin).
final class Fix44OeEncoders {

    private static final byte SOH = 0x01;
    private static final int PRICE_DECIMALS = PriceScale.DECIMALS;
    /// Bytes reserved for the tags, separators and numeric values of the largest message.
    private static final int FIXED_RESERVE = 512;

    private static final byte[] ER_MSG_TYPE = bytes("35=8");
    private static final byte[] CXL_REJ_MSG_TYPE = bytes("35=9");
    private static final byte[] BIZ_REJ_MSG_TYPE = bytes("35=j");

    private static final byte[] T_ACCOUNT = bytes("1=");
    private static final byte[] T_AVG_PX = bytes("6=");
    private static final byte[] T_CL_ORD_ID = bytes("11=");
    private static final byte[] T_CUM_QTY = bytes("14=");
    private static final byte[] T_EXEC_ID = bytes("17=");
    private static final byte[] T_EXEC_INST = bytes("18=");
    private static final byte[] T_EXEC_REF_ID = bytes("19=");
    private static final byte[] T_HANDL_INST = bytes("21=");
    private static final byte[] T_LAST_PX = bytes("31=");
    private static final byte[] T_LAST_QTY = bytes("32=");
    private static final byte[] T_ORDER_ID = bytes("37=");
    private static final byte[] T_ORDER_QTY = bytes("38=");
    private static final byte[] T_ORD_STATUS = bytes("39=");
    private static final byte[] T_ORD_TYPE = bytes("40=");
    private static final byte[] T_ORIG_CL_ORD_ID = bytes("41=");
    private static final byte[] T_PRICE = bytes("44=");
    private static final byte[] T_SIDE = bytes("54=");
    private static final byte[] T_SYMBOL = bytes("55=");
    private static final byte[] T_SECURITY_ID = bytes("48=");
    private static final byte[] T_SECURITY_ID_SOURCE = bytes("22=");
    private static final byte[] T_SECURITY_TYPE = bytes("167=");
    private static final byte[] T_MATURITY_DATE = bytes("541=");
    private static final byte[] T_ISSUE_DATE = bytes("225=");
    private static final byte[] T_COUPON_RATE = bytes("223=");
    private static final long[] POW10 = {1L, 10L, 100L, 1_000L, 10_000L, 100_000L, 1_000_000L, 10_000_000L,
        100_000_000L, 1_000_000_000L};
    private static final byte[] T_TEXT = bytes("58=");
    private static final byte[] T_TIME_IN_FORCE = bytes("59=");
    private static final byte[] T_TRANSACT_TIME = bytes("60=");
    private static final byte[] T_STOP_PX = bytes("99=");
    private static final byte[] T_CXL_REJ_REASON = bytes("102=");
    private static final byte[] T_ORD_REJ_REASON = bytes("103=");
    private static final byte[] T_EXEC_TYPE = bytes("150=");
    private static final byte[] T_LEAVES_QTY = bytes("151=");
    private static final byte[] T_PEG_OFFSET = bytes("211=");
    private static final byte[] T_REF_MSG_TYPE = bytes("372=");
    private static final byte[] T_BUSINESS_REJECT_REF_ID = bytes("379=");
    private static final byte[] T_BUSINESS_REJECT_REASON = bytes("380=");
    private static final byte[] T_EXPIRE_DATE = bytes("432=");
    private static final byte[] T_CXL_REJ_RESPONSE_TO = bytes("434=");
    private static final byte[] T_TRADE_REPORT_ID = bytes("571=");
    private static final byte[] T_MASS_STATUS_REQ_ID = bytes("584=");
    private static final byte[] T_PEG_PRICE_TYPE = bytes("1094=");
    private static final byte[] T_PEG_LIMIT_PRICE = bytes("1096=");

    private Fix44OeEncoders() { }

    /// Encodes an `ExecutionReport (35=8)` body.
    ///
    /// @return bytes written, or `-1` if `out` cannot hold the message (nothing useful written)
    static int executionReport(final OeExecReportView v, final byte[] out, final int offset) {
        String execInst = v.execInstFlags() != ExecInstFlags.NONE
                ? ExecInstFlags.toFixString(v.execInstFlags()) : "";
        int variable = v.execId().length() + v.clOrdId().length() + v.origClOrdId().length()
                + v.symbol().length() + v.expireDate().length() + v.account().length()
                + v.text().length() + v.massStatusReqId().length() + execInst.length()
                + referenceLength(v.instrumentReference());
        if (offset < 0 || out.length - offset < FIXED_RESERVE + variable) {
            return -1;
        }
        int p = field(out, offset, ER_MSG_TYPE);
        p = erIds(out, p, v);
        p = erStatus(out, p, v);
        p = erInstrument(out, p, v);
        final boolean details = v.hasOrderDetails();
        if (details) {
            p = erOrderDetails(out, p, v, execInst);
        }
        if (v.hasFill()) {
            p = tagLong(out, p, T_LAST_QTY, v.lastQty());
            p = tagDecimal(out, p, T_LAST_PX, v.lastPx());
        }
        p = tagLong(out, p, T_LEAVES_QTY, v.leavesQty());
        p = tagLong(out, p, T_CUM_QTY, v.cumQty());
        p = tagDecimal(out, p, T_AVG_PX, v.avgPx());
        return erTrailingFields(out, p, v, details) - offset;
    }

    /// The report's ids: OrderID, ClOrdID, OrigClOrdID, MassStatusReqID, ExecID and ExecRefID.
    private static int erIds(final byte[] out, final int start, final OeExecReportView v) {
        int p = tagLong(out, start, T_ORDER_ID, v.orderId());
        if (v.hasClOrdId()) {
            p = tagText(out, p, T_CL_ORD_ID, v.clOrdId());
        }
        if (v.hasOrigClOrdId()) {
            p = tagText(out, p, T_ORIG_CL_ORD_ID, v.origClOrdId());
        }
        if (v.hasMassStatusReqId()) {
            p = tagText(out, p, T_MASS_STATUS_REQ_ID, v.massStatusReqId());
        }
        p = tagText(out, p, T_EXEC_ID, v.execId());
        if (v.hasExecRefId()) {
            p = tagLong(out, p, T_EXEC_REF_ID, v.execRefId());
        }
        return p;
    }

    /// The report's ExecType, OrdStatus and OrdRejReason.
    private static int erStatus(final byte[] out, final int start, final OeExecReportView v) {
        int p = tagChar(out, start, T_EXEC_TYPE, execTypeChar(v.execType()));
        p = tagChar(out, p, T_ORD_STATUS, ordStatusChar(v.ordStatus()));
        if (v.hasOrdRejReason()) {
            p = tagLong(out, p, T_ORD_REJ_REASON, v.ordRejReason());
        }
        return p;
    }

    /// The report's Account, Symbol (with the instrument's reference fields) and Side.
    private static int erInstrument(final byte[] out, final int start, final OeExecReportView v) {
        int p = start;
        if (v.hasAccount()) {
            p = tagText(out, p, T_ACCOUNT, v.account());
        }
        if (v.hasSymbol()) {
            p = tagText(out, p, T_SYMBOL, v.symbol());
            p = instrumentReference(out, p, v.instrumentReference());
        }
        return tagLong(out, p, T_SIDE, v.side());
    }

    /// The order's details: OrderQty, OrdType, Price, StopPx, PegOffsetValue, TimeInForce,
    /// ExpireDate and ExecInst.
    private static int erOrderDetails(final byte[] out, final int start, final OeExecReportView v,
            final String execInst) {
        int p = tagLong(out, start, T_ORDER_QTY, v.orderQty());
        p = tagChar(out, p, T_ORD_TYPE, ordTypeChar(v.orderType()));
        if (v.hasPrice()) {
            p = tagDecimal(out, p, T_PRICE, v.price());
        }
        if (v.hasStopPx()) {
            p = tagDecimal(out, p, T_STOP_PX, v.stopPx());
        }
        if (v.pegType() != PegType.NONE.wireValue() && v.pegOffset() != 0) {
            p = tagLong(out, p, T_PEG_OFFSET, v.pegOffset());
        }
        p = tagChar(out, p, T_TIME_IN_FORCE, (char) ('0' + v.timeInForce()));
        p = tagText(out, p, T_EXPIRE_DATE, v.expireDate());
        return tagText(out, p, T_EXEC_INST, execInst);
    }

    /// The fields after the quantities: TransactTime, TradeReportID, the peg's PegPriceType and
    /// PegLimitPrice, HandlInst and Text.
    private static int erTrailingFields(final byte[] out, final int start, final OeExecReportView v,
            final boolean details) {
        int p = start;
        if (details) {
            p = tagTimestamp(out, p, T_TRANSACT_TIME, v.transactTimeMillis());
        }
        if (v.hasTradeReportId()) {
            p = tagLong(out, p, T_TRADE_REPORT_ID, v.tradeReportId());
        }
        if (details && v.pegType() != PegType.NONE.wireValue()) {
            p = tagLong(out, p, T_PEG_PRICE_TYPE, pegPriceType(v.pegType(), v.side()));
            if (v.pegLimitPrice() != 0L) {
                p = tagDecimal(out, p, T_PEG_LIMIT_PRICE, v.pegLimitPrice());
            }
        }
        if (details) {
            p = tagChar(out, p, T_HANDL_INST, '1');
        }
        if (v.hasText()) {
            p = tagText(out, p, T_TEXT, v.text());
        }
        return p;
    }

    /// Encodes an `OrderCancelReject (35=9)` body.
    ///
    /// @return bytes written, or `-1` if `out` cannot hold the message
    static int orderCancelReject(final OeCancelRejectView v, final byte[] out, final int offset) {
        int variable = v.orderId().length() + v.clOrdId().length() + v.origClOrdId().length()
                + v.text().length();
        if (offset < 0 || out.length - offset < FIXED_RESERVE + variable) {
            return -1;
        }
        int p = field(out, offset, CXL_REJ_MSG_TYPE);
        p = tagText(out, p, T_ORDER_ID, v.orderId());
        if (v.hasClOrdId()) {
            p = tagText(out, p, T_CL_ORD_ID, v.clOrdId());
        }
        if (v.hasOrigClOrdId()) {
            p = tagText(out, p, T_ORIG_CL_ORD_ID, v.origClOrdId());
        }
        p = tagChar(out, p, T_ORD_STATUS, ordStatusChar(v.ordStatus()));
        p = tagChar(out, p, T_CXL_REJ_RESPONSE_TO, v.responseToCancel() ? '1' : '2');
        p = tagLong(out, p, T_CXL_REJ_REASON, v.cancelRejectReason());
        if (v.hasText()) {
            p = tagText(out, p, T_TEXT, v.text());
        }
        return p - offset;
    }

    /// Encodes a `BusinessMessageReject (35=j)` body.
    ///
    /// @return bytes written, or `-1` if `out` cannot hold the message
    static int businessReject(final OeRejectView v, final byte[] out, final int offset) {
        int variable = v.refMsgType().length() + v.refId().length() + v.text().length();
        if (offset < 0 || out.length - offset < FIXED_RESERVE + variable) {
            return -1;
        }
        int p = field(out, offset, BIZ_REJ_MSG_TYPE);
        p = tagText(out, p, T_REF_MSG_TYPE, v.refMsgType());
        if (v.hasRefId()) {
            p = tagText(out, p, T_BUSINESS_REJECT_REF_ID, v.refId());
        }
        p = tagLong(out, p, T_BUSINESS_REJECT_REASON, v.businessRejectReason());
        if (v.hasText()) {
            p = tagText(out, p, T_TEXT, v.text());
        }
        return p - offset;
    }

    private static char execTypeChar(final OeExecType t) {
        return switch (t) {
            case NEW -> '0';
            case TRADE -> 'F';
            case CANCELLED -> '4';
            case REJECTED -> '8';
            case REPLACED -> '5';
            case EXPIRED -> 'C';
            case TRADE_CANCEL -> 'H';
            case TRADE_CORRECT -> 'G';
            case SUSPENDED -> '9';
            case ORDER_STATUS -> 'I';
        };
    }

    private static char ordStatusChar(final OeOrdStatus s) {
        return switch (s) {
            case NEW -> '0';
            case PARTIALLY_FILLED -> '1';
            case FILLED -> '2';
            case CANCELLED -> '4';
            case REJECTED -> '8';
            case REPLACED -> '5';
            case EXPIRED -> 'C';
            case SUSPENDED -> '9';
        };
    }

    /// Domain order type to `OrdType (40)`: market, stop and stop-limit have their own values;
    /// everything else (limit, IOC, FOK, the auction types) reports as limit, as before.
    private static char ordTypeChar(final int domainType) {
        return switch (domainType) {
            case 1 -> '1';
            case 4 -> '3';
            case 5 -> '4';
            default -> '2';
        };
    }

    private static long pegPriceType(final byte pegType, final int side) {
        return switch (PegType.fromWire(pegType)) {
            case BID_PEG -> 5;
            case ASK_PEG -> 4;
            case MID_PEG -> 2;
            case MARKET_PEG -> side == OeCodes.SIDE_BUY ? 4 : 5;
            default -> 0;
        };
    }

    /// Feature 041: the Instrument component's reference fields, in the component's order.
    private static int instrumentReference(final byte[] out, final int posIn, final InstrumentReference r) {
        int p = posIn;
        if (r.securityId() != null && r.securityIdSource() != null) {
            p = tagText(out, p, T_SECURITY_ID, r.securityId());
            p = tagText(out, p, T_SECURITY_ID_SOURCE, r.securityIdSource().fixValue());
        }
        if (r.securityType() != null) {
            p = tagText(out, p, T_SECURITY_TYPE, r.securityType());
        }
        if (r.fixMaturityDate() != null) {
            p = tagText(out, p, T_MATURITY_DATE, r.fixMaturityDate());
        }
        if (r.fixIssueDate() != null) {
            p = tagText(out, p, T_ISSUE_DATE, r.fixIssueDate());
        }
        if (r.couponRate() != null) {
            // At most 9 decimals (validated), so it is exact at the price scale.
            p = tagDecimal(out, p, T_COUPON_RATE, r.couponMantissa() * POW10[PRICE_DECIMALS - r.couponScale()]);
        }
        return p;
    }

    private static int referenceLength(final InstrumentReference r) {
        if (r.isEmpty()) {
            return 0;
        }
        return (r.securityId() != null ? r.securityId().length() : 0)
                + (r.securityType() != null ? r.securityType().length() : 0) + 64;
    }

    private static int field(final byte[] out, final int posIn, final byte[] content) {
        int p = posIn;
        System.arraycopy(content, 0, out, p, content.length);
        p += content.length;
        out[p++] = SOH;
        return p;
    }

    private static int tagChar(final byte[] out, final int posIn, final byte[] tag, final char c) {
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        out[p++] = (byte) c;
        out[p++] = SOH;
        return p;
    }

    private static int tagLong(final byte[] out, final int posIn, final byte[] tag, final long value) {
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        p = writeLong(out, p, value);
        out[p++] = SOH;
        return p;
    }

    /// Writes a text field, or nothing when the value is empty (Artio's generated encoders omit
    /// an optional string field of length zero).
    private static int tagText(final byte[] out, final int posIn, final byte[] tag,
                               final CharSequence value) {
        final int n = value.length();
        if (n == 0) {
            return posIn;
        }
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        for (int i = 0; i < n; i++) {
            out[p++] = (byte) value.charAt(i);
        }
        out[p++] = SOH;
        return p;
    }

    /// Writes a price ([PriceScale]) as a decimal with no trailing zeros.
    private static int tagDecimal(final byte[] out, final int posIn, final byte[] tag,
                                  final long scaledValue) {
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        long v = scaledValue;
        if (v < 0) {
            out[p++] = (byte) '-';
            v = -v;
        }
        int decimals = PRICE_DECIMALS;
        long divisor = PriceScale.UNIT;
        p = writeLong(out, p, v / divisor);
        long fraction = v % divisor;
        if (fraction != 0) {
            out[p++] = (byte) '.';
            while (decimals > 0 && fraction != 0) {
                divisor /= 10;
                out[p++] = (byte) ('0' + (int) (fraction / divisor));
                fraction %= divisor;
                decimals--;
            }
        }
        out[p++] = SOH;
        return p;
    }

    /// Writes `YYYYMMDD-HH:MM:SS.sss` (UTC) from epoch milliseconds.
    private static int tagTimestamp(final byte[] out, final int posIn, final byte[] tag,
                                    final long epochMillis) {
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        final long days = Math.floorDiv(epochMillis, 86_400_000L);
        final int millisOfDay = (int) Math.floorMod(epochMillis, 86_400_000L);
        // Civil date from the day count (Howard Hinnant's algorithm), proleptic Gregorian.
        final long z = days + 719_468L;
        final long era = Math.floorDiv(z, 146_097L);
        final int dayOfEra = (int) (z - era * 146_097L);
        final int yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365;
        final int dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100);
        final int monthIndex = (5 * dayOfYear + 2) / 153;
        final int day = dayOfYear - (153 * monthIndex + 2) / 5 + 1;
        final int month = monthIndex < 10 ? monthIndex + 3 : monthIndex - 9;
        final int year = (int) (yearOfEra + era * 400) + (month <= 2 ? 1 : 0);
        p = digits(out, p, year, 4);
        p = digits(out, p, month, 2);
        p = digits(out, p, day, 2);
        out[p++] = (byte) '-';
        p = digits(out, p, millisOfDay / 3_600_000, 2);
        out[p++] = (byte) ':';
        p = digits(out, p, millisOfDay / 60_000 % 60, 2);
        out[p++] = (byte) ':';
        p = digits(out, p, millisOfDay / 1000 % 60, 2);
        out[p++] = (byte) '.';
        p = digits(out, p, millisOfDay % 1000, 3);
        out[p++] = SOH;
        return p;
    }

    private static int digits(final byte[] out, final int posIn, final int value, final int width) {
        int v = value;
        for (int i = width - 1; i >= 0; i--) {
            out[posIn + i] = (byte) ('0' + v % 10);
            v /= 10;
        }
        return posIn + width;
    }

    private static int writeLong(final byte[] out, final int posIn, final long value) {
        int p = posIn;
        long v = value;
        if (v < 0) {
            out[p++] = (byte) '-';
            v = -v;
        }
        if (v == 0) {
            out[p++] = (byte) '0';
            return p;
        }
        int count = 0;
        for (long t = v; t > 0; t /= 10) {
            count++;
        }
        int end = p + count;
        for (long t = v; t > 0; t /= 10) {
            out[--end] = (byte) ('0' + (int) (t % 10));
        }
        return p + count;
    }

    private static byte[] bytes(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
