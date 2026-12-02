/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.MutableDirectBuffer;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.session.fixoe.OeExecInsts;
import com.soliscode.market.session.fixoe.OeNumericCodes;
import com.soliscode.market.session.fixp.sbe.oe.generated.BooleanType;
import com.soliscode.market.session.fixp.sbe.oe.generated.BusinessMessageRejectEncoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.ExecutionReportEncoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.MessageHeaderEncoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelRejectEncoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.OrderMassCancelReportEncoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.PriceNULLEncoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.VarStringEncodingEncoder;

/// The venue's SBE application schema's outbound messages from the order-entry report views
/// (Feature 042 design §5.2, tech design decision 6): the [FixpReportEncoder] of the FIXP sinks, and
/// the BusinessMessageReject.
///
/// **Equality (design §5.3).** Each field is written when, and with the value, the FIX 4.4 encoder
/// writes its tag (`Fix44OeEncoders`): the same presence rules (the order's details only on a report
/// that has them, LastQty and LastPx only on a fill, PegOffsetValue only for a peg with an offset),
/// the same enumeration values (ExecType, OrdStatus, OrdType from the domain type, PegPriceType from
/// the peg and the side), ExecInst as its FIX characters, one per value, and the instrument's
/// reference fields only with a Symbol. A field FIX leaves out is written as its null value. Times
/// are nanoseconds since the epoch. A Text over the schema's 4,000 characters is cut to them.
///
/// The frame is whole: the SOFH, the SBE header, the venue's header ([FixpOutboundHeader], whose
/// number and time [FixpSession#append] writes) and the message. A value longer than its field (only
/// the venue's own symbols, accounts and security types could be, which start-up refuses with FIXP
/// enabled, [FixpFieldLimits]) is refused by the generated encoder with an exception.
///
/// Thread safety: none; one per sink, called under the session's lock. Nothing is allocated per
/// message, but a Text cut to fit.
public final class SbeReportEncoder implements FixpReportEncoder {

    private static final int HEADER = Sofh.HEADER_LENGTH;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long[] POW10 = {1L, 10L, 100L, 1_000L, 10_000L, 100_000L, 1_000_000L, 10_000_000L,
        100_000_000L, 1_000_000_000L};
    private static final int[] EXEC_INST_FLAGS = {ExecInstFlags.AON, ExecInstFlags.PDI, ExecInstFlags.DNI,
        ExecInstFlags.DNR, ExecInstFlags.SUSPEND, ExecInstFlags.CINB};
    private static final byte[] EXEC_INST_CHARS = {'G', '6', 'E', 'F', 'S', 'd'};
    private static final int VAR_LENGTH = Short.BYTES;
    private static final long NULL_PRICE = PriceNULLEncoder.mantissaNullValue();
    private static final byte NO_CHAR = 0;

    private final MessageHeaderEncoder header = new MessageHeaderEncoder();
    private final ExecutionReportEncoder executionReport = new ExecutionReportEncoder();
    private final OrderCancelRejectEncoder cancelReject = new OrderCancelRejectEncoder();
    private final OrderMassCancelReportEncoder massCancelReport = new OrderMassCancelReportEncoder();
    private final BusinessMessageRejectEncoder businessReject = new BusinessMessageRejectEncoder();

    /// Creates an encoder.
    public SbeReportEncoder() {
    }

    @Override
    public int executionReport(final OeExecReportView v, final boolean possResend, final MutableDirectBuffer buffer,
            final int offset) {
        // possResend: a spare's takeover (ADR 043) is not one of FIXP's (T-0435), so nothing carries it
        ExecutionReportEncoder e = executionReport.wrapAndApplyHeader(buffer, offset + HEADER, header);
        e.seqNum(0L).sendingTimeEpochNs(0L).possRetrans(BooleanType.FALSE);
        ids(e, v);
        e.account(v.hasAccount() ? v.account() : "");
        instrument(e, v);
        e.side(digit(OeNumericCodes.reportedSide(v.rawSide())));
        orderDetails(e, v);
        if (v.hasFill()) {
            e.lastQty(v.lastQty());
            e.lastPx().mantissa(v.lastPx());
        } else {
            e.lastQty(ExecutionReportEncoder.lastQtyNullValue());
            e.lastPx().mantissa(NULL_PRICE);
        }
        e.leavesQty(v.leavesQty()).cumQty(v.cumQty());
        e.avgPx().mantissa(v.avgPx());
        e.tradeReportId(v.hasTradeReportId() ? v.tradeReportId() : ExecutionReportEncoder.tradeReportIdNullValue());
        // T-0511: a trade's id is its log incarnation and its number.
        e.tradeIncarnation(v.hasTradeReportId() && v.tradeIncarnation() != 0L ? v.tradeIncarnation()
                : ExecutionReportEncoder.tradeIncarnationNullValue());
        e.handlInst(v.hasOrderDetails() ? (byte) '1' : NO_CHAR);
        e.text(fit(v.hasText() ? v.text() : "", offset, e.limit()));
        return frame(buffer, offset, e.limit());
    }

    /// The report's ids, ExecType, OrdStatus and OrdRejReason.
    private static void ids(final ExecutionReportEncoder e, final OeExecReportView v) {
        e.orderId(v.orderId());
        e.clOrdId(v.hasClOrdId() ? v.clOrdId() : "");
        e.origClOrdId(v.hasOrigClOrdId() ? v.origClOrdId() : "");
        e.massStatusReqId(v.hasMassStatusReqId() ? v.massStatusReqId() : "");
        e.execId(v.execId());
        e.execRefId(v.hasExecRefId() ? v.execRefId() : ExecutionReportEncoder.execRefIdNullValue());
        e.execType(execTypeChar(v.execType()));
        e.ordStatus(ordStatusChar(v.ordStatus()));
        e.ordRejReason(v.hasOrdRejReason() ? v.ordRejReason() : ExecutionReportEncoder.ordRejReasonNullValue());
    }

    /// Symbol and, with a Symbol, the instrument's reference fields (Feature 041), as FIX writes them.
    private static void instrument(final ExecutionReportEncoder e, final OeExecReportView v) {
        InstrumentReference r = v.hasSymbol() ? v.instrumentReference() : InstrumentReference.NONE;
        e.symbol(v.hasSymbol() ? v.symbol() : "");
        String securityId = r.securityId();
        SecurityIdSource source = r.securityIdSource();
        if (securityId != null && source != null) {
            e.securityId(securityId);
            e.securityIdSource((byte) source.fixValue().charAt(0));
        } else {
            e.securityId("");
            e.securityIdSource(NO_CHAR);
        }
        e.securityType(r.securityType() != null ? r.securityType() : "");
        e.maturityDate(r.fixMaturityDate() != null ? r.fixMaturityDate() : "");
        e.issueDate(r.fixIssueDate() != null ? r.fixIssueDate() : "");
        // At most 9 decimals (validated), so it is exact at the price scale.
        e.couponRate().mantissa(r.couponRate() != null
                ? r.couponMantissa() * POW10[PriceScale.DECIMALS - r.couponScale()]
                : NULL_PRICE);
    }

    /// The order's details, with the fields FIX writes after the quantities: TransactTime, the peg's
    /// PegPriceType and PegLimitPrice. Null without details.
    private static void orderDetails(final ExecutionReportEncoder e, final OeExecReportView v) {
        long nullPrice = NULL_PRICE;
        if (!v.hasOrderDetails()) {
            e.orderQty(ExecutionReportEncoder.orderQtyNullValue()).ordType(NO_CHAR);
            e.price().mantissa(nullPrice);
            e.stopPx().mantissa(nullPrice);
            e.pegOffsetValue(ExecutionReportEncoder.pegOffsetValueNullValue()).timeInForce(NO_CHAR).expireDate("");
            execInst(e, ExecInstFlags.NONE);
            e.transactTime(ExecutionReportEncoder.transactTimeNullValue()).pegPriceType(NO_CHAR);
            e.pegLimitPrice().mantissa(nullPrice);
            return;
        }
        boolean peg = v.pegType() != PegType.NONE.wireValue();
        e.orderQty(v.orderQty()).ordType(ordTypeChar(v.orderType()));
        e.price().mantissa(v.hasPrice() ? v.price() : nullPrice);
        e.stopPx().mantissa(v.hasStopPx() ? v.stopPx() : nullPrice);
        e.pegOffsetValue(peg && v.pegOffset() != 0 ? v.pegOffset() : ExecutionReportEncoder.pegOffsetValueNullValue());
        e.timeInForce((byte) ('0' + v.rawTimeInForce()));
        e.expireDate(v.expireDate());
        execInst(e, OeExecInsts.flags(v));
        e.transactTime(v.transactTimeMillis() * NANOS_PER_MILLI);
        e.pegPriceType(peg ? (byte) ('0' + pegPriceType(v.pegType(), v.side())) : NO_CHAR);
        e.pegLimitPrice().mantissa(peg && v.pegLimitPrice() != 0L ? v.pegLimitPrice() : nullPrice);
    }

    /// ExecInst's FIX characters, one per value, in FIX's order (`ExecInstFlags.toFixString`).
    private static void execInst(final ExecutionReportEncoder e, final int flags) {
        int n = 0;
        for (int i = 0; i < EXEC_INST_FLAGS.length; i++) {
            if ((flags & EXEC_INST_FLAGS[i]) != 0) {
                e.execInst(n++, EXEC_INST_CHARS[i]);
            }
        }
        while (n < ExecutionReportEncoder.execInstLength()) {
            e.execInst(n++, NO_CHAR);
        }
    }

    @Override
    public int cancelReject(final OeCancelRejectView v, final MutableDirectBuffer buffer, final int offset) {
        OrderCancelRejectEncoder e = cancelReject.wrapAndApplyHeader(buffer, offset + HEADER, header);
        e.seqNum(0L).sendingTimeEpochNs(0L).possRetrans(BooleanType.FALSE);
        e.orderId(v.orderId());
        e.clOrdId(v.hasClOrdId() ? v.clOrdId() : "");
        e.origClOrdId(v.hasOrigClOrdId() ? v.origClOrdId() : "");
        e.ordStatus(ordStatusChar(v.ordStatus()));
        e.cxlRejResponseTo(v.responseToCancel() ? (byte) '1' : (byte) '2');
        e.cxlRejReason(v.cancelRejectReason());
        e.text(fit(v.hasText() ? v.text() : "", offset, e.limit()));
        return frame(buffer, offset, e.limit());
    }

    @Override
    public int massCancelReport(final OeMassCancelReportView v, final MutableDirectBuffer buffer, final int offset) {
        OrderMassCancelReportEncoder e = massCancelReport.wrapAndApplyHeader(buffer, offset + HEADER, header);
        e.seqNum(0L).sendingTimeEpochNs(0L).possRetrans(BooleanType.FALSE);
        e.orderId(v.orderId());
        e.clOrdId(v.clOrdId());
        e.massCancelRequestType((byte) v.massCancelRequestType());
        e.massCancelResponse((byte) v.massCancelResponse());
        e.massCancelRejectReason(v.hasMassCancelRejectReason() ? number(v.massCancelRejectReason())
                : OrderMassCancelReportEncoder.massCancelRejectReasonNullValue());
        e.totalAffectedOrders(v.hasTotalAffectedOrders() ? v.totalAffectedOrders()
                : OrderMassCancelReportEncoder.totalAffectedOrdersNullValue());
        e.symbol(v.hasSymbol() ? v.symbol() : "");
        e.transactTime(v.transactTimeMillis() * NANOS_PER_MILLI);
        e.text(fit(v.hasText() ? v.text() : "", offset, e.limit()));
        return frame(buffer, offset, e.limit());
    }

    /// Writes a BusinessMessageReject (template 13, FIX 4.4's 35=j).
    ///
    /// @param refSeqNum the FIXP number of the message it refuses
    /// @param refMsgType that message's template id
    /// @param reason the BusinessRejectReason (FIX 4.4's tag 380 values)
    /// @param refId the refused message's ClOrdID, or empty
    /// @param text the reason in words
    /// @param buffer where to write, at least [FixpSettings#MAX_FRAME_BYTES] from `offset`
    /// @param offset where the frame starts
    /// @return the frame's length
    public int businessReject(final long refSeqNum, final int refMsgType, final int reason, final CharSequence refId,
            final CharSequence text, final MutableDirectBuffer buffer, final int offset) {
        BusinessMessageRejectEncoder e = businessReject.wrapAndApplyHeader(buffer, offset + HEADER, header);
        e.seqNum(0L).sendingTimeEpochNs(0L).possRetrans(BooleanType.FALSE);
        e.refSeqNum(refSeqNum).refMsgType(refMsgType).businessRejectReason((short) reason);
        e.businessRejectRefId(refId.length() <= BusinessMessageRejectEncoder.businessRejectRefIdLength() ? refId : "");
        e.text(fit(text, offset, e.limit()));
        return frame(buffer, offset, e.limit());
    }

    /// The SOFH, now that the frame's end is known.
    private static int frame(final MutableDirectBuffer buffer, final int offset, final int limit) {
        int length = limit - offset;
        Sofh.write(buffer, offset, length);
        return length;
    }

    /// The text, cut to the schema's longest (4,000 characters) and to what the largest frame holds.
    private static CharSequence fit(final CharSequence text, final int offset, final int limit) {
        int room = Math.min(VarStringEncodingEncoder.lengthMaxValue(),
                FixpSettings.MAX_FRAME_BYTES - (limit - offset) - VAR_LENGTH);
        return text.length() <= room ? text : text.subSequence(0, Math.max(room, 0));
    }

    /// A one-digit code as its character, 0 for none.
    private static byte digit(final int code) {
        return code > 0 && code <= 9 ? (byte) ('0' + code) : NO_CHAR;
    }

    /// A number written as digits, as FIX's tag value carries it.
    private static int number(final CharSequence digits) {
        int n = 0;
        for (int i = 0; i < digits.length(); i++) {
            n = n * 10 + (digits.charAt(i) - '0');
        }
        return n;
    }

    /// As FIX 4.4's encoder writes ExecType.
    static byte execTypeChar(final OeExecType t) {
        return (byte) switch (t) {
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

    /// As FIX 4.4's encoder writes OrdStatus.
    static byte ordStatusChar(final OeOrdStatus s) {
        return (byte) switch (s) {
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

    /// As FIX 4.4's encoder writes OrdType from the domain type: market, stop and stop-limit their
    /// own, everything else limit.
    private static byte ordTypeChar(final int domainType) {
        return (byte) switch (domainType) {
            case 1 -> '1';
            case 4 -> '3';
            case 5 -> '4';
            default -> '2';
        };
    }

    /// As FIX 4.4's encoder writes PegPriceType from the peg and the side.
    private static long pegPriceType(final byte pegType, final OeSide side) {
        return switch (PegType.fromWire(pegType)) {
            case BID_PEG -> 5;
            case ASK_PEG -> 4;
            case MID_PEG -> 2;
            case MARKET_PEG -> side == OeSide.BUY ? 4 : 5;
            default -> 0;
        };
    }
}
