package com.soliscode.market.session.fixoe;

import java.nio.charset.StandardCharsets;

import com.soliscode.market.api.PegType;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;

import uk.co.real_logic.artio.fields.UtcTimestampEncoder;

/// Allocation-free raw-byte encoder for the FIX 4.4 `ExecutionReport (35=8)` body
/// (F-040 / ADR-036, `fix.4.4.oe.standard`). Reproduces the field set, value
/// mappings, and price scale of the pre-strangler `ArtioExecutionReportBuilder`
/// (which drove Artio's generated `ExecutionReportEncoder`), but writes the wire
/// bytes directly so the application bytes are plugin-owned. The platform frames
/// the result via `OeArtioFixFramer`.
///
/// Body fields are written flat (FIX tag/value pairs are order-independent for the
/// non-group exec-report fields used here). The wire-diff parity test compares
/// decoded fields, not raw bytes.
///
/// **Threading**: not thread-safe; one instance per outbound writer (reuses the
/// timestamp encoder).
final class Fix44OeExecReportEncoder {

    private static final byte SOH = 0x01;
    private static final int PRICE_SCALE = 10_000;

    private static final byte[] MSG_TYPE = bytes("35=8");
    private static final byte[] T_ORDER_ID = bytes("37=");
    private static final byte[] T_EXEC_ID = bytes("17=");
    private static final byte[] T_EXEC_TYPE = bytes("150=");
    private static final byte[] T_ORD_STATUS = bytes("39=");
    private static final byte[] T_CL_ORD_ID = bytes("11=");
    private static final byte[] T_ORIG_CL_ORD_ID = bytes("41=");
    private static final byte[] T_EXEC_REF_ID = bytes("19=");
    private static final byte[] T_SYMBOL = bytes("55=");
    private static final byte[] T_SIDE = bytes("54=");
    private static final byte[] T_HANDL_INST = bytes("21=1");
    private static final byte[] T_ORD_TYPE = bytes("40=");
    private static final byte[] T_ORDER_QTY = bytes("38=");
    private static final byte[] T_PRICE = bytes("44=");
    private static final byte[] T_TIME_IN_FORCE = bytes("59=");
    private static final byte[] T_STOP_PX = bytes("99=");
    private static final byte[] T_EXPIRE_DATE = bytes("432=");
    private static final byte[] T_TRANSACT_TIME = bytes("60=");
    private static final byte[] T_CUM_QTY = bytes("14=");
    private static final byte[] T_LEAVES_QTY = bytes("151=");
    private static final byte[] T_ACCOUNT = bytes("1=");
    private static final byte[] T_EXEC_INST = bytes("18=");
    private static final byte[] T_PEG_PRICE_TYPE = bytes("1094=");
    private static final byte[] T_PEG_OFFSET = bytes("211=");
    private static final byte[] T_PEG_LIMIT_PRICE = bytes("1096=");
    private static final byte[] T_LAST_PX = bytes("31=");
    private static final byte[] T_LAST_QTY = bytes("32=");
    private static final byte[] T_AVG_PX = bytes("6=");
    private static final byte[] T_TRADE_REPORT_ID = bytes("571=");
    private static final byte[] T_TEXT = bytes("58=");

    private final UtcTimestampEncoder transactTimeEncoder = new UtcTimestampEncoder();

    int encode(final OeExecReportView v, final byte[] out, final int offset, final long nowEpochMillis) {
        int p = offset;
        p = field(out, p, MSG_TYPE);
        p = tagLong(out, p, T_ORDER_ID, v.orderId());
        p = tagSeq(out, p, T_EXEC_ID, v.execId());
        p = tagChar(out, p, T_EXEC_TYPE, execTypeChar(v.execType()));
        p = tagChar(out, p, T_ORD_STATUS, ordStatusChar(v.ordStatus()));
        p = tagSeq(out, p, T_CL_ORD_ID, v.clOrdId());
        if (v.hasOrigClOrdId()) {
            p = tagSeq(out, p, T_ORIG_CL_ORD_ID, v.origClOrdId());
        }
        if (v.hasExecRefId()) {
            p = tagLong(out, p, T_EXEC_REF_ID, v.execRefId());
        }
        p = tagSeq(out, p, T_SYMBOL, v.symbol());
        p = tagChar(out, p, T_SIDE, v.side() == 0 ? '1' : '2');
        p = field(out, p, T_HANDL_INST);
        p = tagChar(out, p, T_ORD_TYPE, ordTypeChar(v.orderType()));
        p = tagLong(out, p, T_ORDER_QTY, v.orderQty());
        if (v.hasPrice()) {
            p = tagPrice(out, p, T_PRICE, v.price());
        }
        p = tagChar(out, p, T_TIME_IN_FORCE, (char) ('0' + v.timeInForce()));
        if (v.hasStopPx()) {
            p = tagPrice(out, p, T_STOP_PX, v.stopPx());
        }
        if (v.expireDate().length() > 0) {
            p = tagSeq(out, p, T_EXPIRE_DATE, v.expireDate());
        }
        p = tagTimestamp(out, p, nowEpochMillis);
        p = tagLong(out, p, T_CUM_QTY, v.cumQty());
        p = tagLong(out, p, T_LEAVES_QTY, v.leavesQty());
        if (v.hasAccount() && v.account().length() > 0) {
            p = tagSeq(out, p, T_ACCOUNT, v.account());
        }
        if (v.execInstFlags() != ExecInstFlags.NONE) {
            p = tagSeq(out, p, T_EXEC_INST, ExecInstFlags.toFixString(v.execInstFlags()));
        }
        if (v.pegType() != PegType.NONE.wireValue()) {
            p = tagLong(out, p, T_PEG_PRICE_TYPE, fixPegPriceType(v.pegType(), v.side()));
            if (v.pegOffset() != 0) {
                p = tagLong(out, p, T_PEG_OFFSET, v.pegOffset());
            }
            if (v.pegLimitPrice() != 0L) {
                p = tagPrice(out, p, T_PEG_LIMIT_PRICE, v.pegLimitPrice());
            }
        }
        if (v.hasFill()) {
            p = tagPrice(out, p, T_LAST_PX, v.lastPx());
            p = tagLong(out, p, T_LAST_QTY, v.lastQty());
        }
        p = tagPrice(out, p, T_AVG_PX, v.avgPx());
        if (v.hasTradeReportId()) {
            p = tagLong(out, p, T_TRADE_REPORT_ID, v.tradeReportId());
        }
        if (v.hasText() && v.text().length() > 0) {
            p = tagSeq(out, p, T_TEXT, v.text());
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

    private static char ordTypeChar(final int domainType) {
        return switch (domainType) {
            case 1 -> '1';   // Market
            case 4 -> '3';   // Stop
            case 5 -> '4';   // StopLimit
            default -> '2';  // Limit, IOC, FOK
        };
    }

    private static long fixPegPriceType(final byte pegType, final int side) {
        return switch (PegType.fromWire(pegType)) {
            case BID_PEG -> 5;
            case ASK_PEG -> 4;
            case MID_PEG -> 2;
            case MARKET_PEG -> side == 0 ? 4 : 5;
            default -> 0;
        };
    }

    private int tagTimestamp(final byte[] out, final int posIn, final long nowEpochMillis) {
        int p = field(out, posIn, T_TRANSACT_TIME);
        // overwrite the trailing SOH the prefix helper wrote, then re-append value + SOH
        p--;
        final int len = transactTimeEncoder.encode(nowEpochMillis);
        final byte[] tsBuf = transactTimeEncoder.buffer();
        System.arraycopy(tsBuf, 0, out, p, len);
        p += len;
        out[p++] = SOH;
        return p;
    }

    private static int field(final byte[] out, final int posIn, final byte[] tagOrField) {
        int p = posIn;
        System.arraycopy(tagOrField, 0, out, p, tagOrField.length);
        p += tagOrField.length;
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

    private static int tagSeq(final byte[] out, final int posIn, final byte[] tag, final CharSequence value) {
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        final int n = value.length();
        for (int i = 0; i < n; i++) {
            out[p++] = (byte) value.charAt(i);
        }
        out[p++] = SOH;
        return p;
    }

    private static int tagPrice(final byte[] out, final int posIn, final byte[] tag, final long scaledValue) {
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        p = writePrice(out, p, scaledValue);
        out[p++] = SOH;
        return p;
    }

    /// Writes a fixed-point value (scaled ×10,000) as `<int>.<4 frac digits>`.
    private static int writePrice(final byte[] out, final int posIn, final long scaledValue) {
        int p = posIn;
        long v = scaledValue;
        if (v < 0) {
            out[p++] = (byte) '-';
            v = -v;
        }
        final long ip = v / PRICE_SCALE;
        final long fp = v % PRICE_SCALE;
        p = writeLong(out, p, ip);
        out[p++] = (byte) '.';
        // 4 zero-padded fractional digits
        out[p++] = (byte) ('0' + (int) ((fp / 1000) % 10));
        out[p++] = (byte) ('0' + (int) ((fp / 100) % 10));
        out[p++] = (byte) ('0' + (int) ((fp / 10) % 10));
        out[p++] = (byte) ('0' + (int) (fp % 10));
        return p;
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
        int digits = 0;
        for (long t = v; t > 0; t /= 10) {
            digits++;
        }
        int end = p + digits;
        for (long t = v; t > 0; t /= 10) {
            out[--end] = (byte) ('0' + (int) (t % 10));
        }
        return p + digits;
    }

    private static byte[] bytes(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
