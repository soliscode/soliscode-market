/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeRejectView;
import com.soliscode.market.api.fixoe.spi.OeUserNotificationView;
import com.soliscode.market.api.fixoe.spi.OeUserResponseView;
import com.soliscode.market.api.fixoe.spi.ThrottleDescription;

import static com.soliscode.market.session.fixoe.plugins.OeFixFields.bytes;
import static com.soliscode.market.session.fixoe.plugins.OeFixFields.field;
import static com.soliscode.market.session.fixoe.plugins.OeFixFields.instrumentReference;
import static com.soliscode.market.session.fixoe.plugins.OeFixFields.referenceLength;
import static com.soliscode.market.session.fixoe.plugins.OeFixFields.tagChar;
import static com.soliscode.market.session.fixoe.plugins.OeFixFields.tagDecimal;
import static com.soliscode.market.session.fixoe.plugins.OeFixFields.tagLong;
import static com.soliscode.market.session.fixoe.plugins.OeFixFields.tagText;
import static com.soliscode.market.session.fixoe.plugins.OeFixFields.tagTimestamp;
import static com.soliscode.market.session.fixoe.plugins.OeFixFields.tagTradeId;

/// Writes the FIX 5.0 SP2 order-entry messages' bodies (Feature 040 §6.2): `8`, `9`, `j`, `r`, and
/// the throttle extension's `CB` and `BF` (Rule CAP-3). The codes are [Fix50Sp2Codes]'. Each
/// message reserves enough for its largest form before its first field, and nothing allocates.
///
/// Thread safety: stateless.
final class Fix50Sp2OeEncoders {

    /// Bytes reserved for the tags, separators and numeric values of the largest message.
    private static final int FIXED_RESERVE = 512;
    private static final int THROTTLE_MSG_TYPE_RESERVE = 8;
    private static final char INBOUND_RATE = '0';
    private static final char SECONDS = '0';
    private static final OeExecInst[] EXEC_INSTS = OeExecInst.values();

    private static final byte[] EXECUTION_REPORT = bytes("35=8");
    private static final byte[] ORDER_CANCEL_REJECT = bytes("35=9");
    private static final byte[] BUSINESS_REJECT = bytes("35=j");
    private static final byte[] MASS_CANCEL_REPORT = bytes("35=r");
    private static final byte[] USER_NOTIFICATION = bytes("35=CB");
    private static final byte[] USER_RESPONSE = bytes("35=BF");
    private static final byte[] T_ACCOUNT = bytes("1=");
    private static final byte[] T_AVG_PX = bytes("6=");
    private static final byte[] T_CL_ORD_ID = bytes("11=");
    private static final byte[] T_CUM_QTY = bytes("14=");
    private static final byte[] T_EXEC_ID = bytes("17=");
    private static final byte[] T_EXEC_INST = bytes("18=");
    private static final byte[] T_EXEC_REF_ID = bytes("19=");
    private static final byte[] T_LAST_PX = bytes("31=");
    private static final byte[] T_LAST_QTY = bytes("32=");
    private static final byte[] T_ORDER_ID = bytes("37=");
    private static final byte[] T_ORDER_QTY = bytes("38=");
    private static final byte[] T_ORD_STATUS = bytes("39=");
    private static final byte[] T_ORD_TYPE = bytes("40=");
    private static final byte[] T_ORIG_CL_ORD_ID = bytes("41=");
    private static final byte[] T_PRICE = bytes("44=");
    private static final byte[] T_REF_SEQ_NUM = bytes("45=");
    private static final byte[] T_SIDE = bytes("54=");
    private static final byte[] T_SYMBOL = bytes("55=");
    private static final byte[] T_TEXT = bytes("58=");
    private static final byte[] T_TIME_IN_FORCE = bytes("59=");
    private static final byte[] T_TRANSACT_TIME = bytes("60=");
    private static final byte[] T_STOP_PX = bytes("99=");
    private static final byte[] T_CXL_REJ_REASON = bytes("102=");
    private static final byte[] T_ORD_REJ_REASON = bytes("103=");
    private static final byte[] T_EXEC_TYPE = bytes("150=");
    private static final byte[] T_LEAVES_QTY = bytes("151=");
    private static final byte[] T_REF_MSG_TYPE = bytes("372=");
    private static final byte[] T_BUSINESS_REJECT_REF_ID = bytes("379=");
    private static final byte[] T_BUSINESS_REJECT_REASON = bytes("380=");
    private static final byte[] T_EXPIRE_DATE = bytes("432=");
    private static final byte[] T_CXL_REJ_RESPONSE_TO = bytes("434=");
    private static final byte[] T_MASS_CANCEL_REQUEST_TYPE = bytes("530=");
    private static final byte[] T_MASS_CANCEL_RESPONSE = bytes("531=");
    private static final byte[] T_MASS_CANCEL_REJECT_REASON = bytes("532=");
    private static final byte[] T_TOTAL_AFFECTED_ORDERS = bytes("533=");
    private static final byte[] T_USERNAME = bytes("553=");
    private static final byte[] T_MASS_STATUS_REQ_ID = bytes("584=");
    private static final byte[] T_TRD_MATCH_ID = bytes("880=");
    private static final byte[] T_USER_REQUEST_ID = bytes("923=");
    private static final byte[] T_USER_STATUS = bytes("926=");
    private static final byte[] T_USER_STATUS_TEXT = bytes("927=");
    private static final byte[] T_MASS_ACTION_REPORT_ID = bytes("1369=");
    private static final byte[] T_THROTTLE_STATUS = bytes("1609=");
    private static final byte[] T_NO_THROTTLES = bytes("1610=");
    private static final byte[] T_THROTTLE_ACTION = bytes("1611=");
    private static final byte[] T_THROTTLE_TYPE = bytes("1612=");
    private static final byte[] T_THROTTLE_NO_MSGS = bytes("1613=");
    private static final byte[] T_THROTTLE_TIME_INTERVAL = bytes("1614=");
    private static final byte[] T_THROTTLE_TIME_UNIT = bytes("1615=");
    private static final byte[] T_NO_THROTTLE_MSG_TYPE = bytes("1618=");
    private static final byte[] T_THROTTLE_MSG_TYPE = bytes("1619=");
    private static final byte[] T_THROTTLE_INST = bytes("1685=");

    private Fix50Sp2OeEncoders() {
    }

    private static boolean fits(final byte[] out, final int offset, final int variable) {
        return offset >= 0 && out.length - offset >= FIXED_RESERVE + variable;
    }

    /// Encodes an `ExecutionReport (35=8)` body.
    ///
    /// @return bytes written, or `-1` if `out` cannot hold the message
    static int executionReport(final OeExecReportView v, final byte[] out, final int offset) {
        int variable = v.execId().length() + v.clOrdId().length() + v.origClOrdId().length()
                + v.symbol().length() + v.expireDate().length() + v.account().length()
                + v.text().length() + v.massStatusReqId().length() + referenceLength(v.instrumentReference());
        if (!fits(out, offset, variable)) {
            return -1;
        }
        int p = reportIds(out, field(out, offset, EXECUTION_REPORT), v);
        if (v.hasAccount()) {
            p = tagText(out, p, T_ACCOUNT, v.account());
        }
        if (v.hasSymbol()) {
            p = tagText(out, p, T_SYMBOL, v.symbol());
            p = instrumentReference(out, p, v.instrumentReference());
        }
        p = tagChar(out, p, T_SIDE, Fix50Sp2Codes.reportedSide(v.rawSide()));
        if (v.hasOrderDetails()) {
            p = orderDetails(out, p, v);
        }
        if (v.hasFill()) {
            p = tagLong(out, p, T_LAST_QTY, v.lastQty());
            p = tagDecimal(out, p, T_LAST_PX, v.lastPx());
        }
        p = tagLong(out, p, T_LEAVES_QTY, v.leavesQty());
        p = tagLong(out, p, T_CUM_QTY, v.cumQty());
        p = tagDecimal(out, p, T_AVG_PX, v.avgPx());
        return reportEnd(out, p, v) - offset;
    }

    private static int reportIds(final byte[] out, final int start, final OeExecReportView v) {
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
        p = tagChar(out, p, T_EXEC_TYPE, execType(v.execType()));
        p = tagChar(out, p, T_ORD_STATUS, ordStatus(v.ordStatus()));
        return v.hasOrdRejReason() ? tagLong(out, p, T_ORD_REJ_REASON, v.ordRejReason()) : p;
    }

    /// The order's details. No peg field is written, whatever the order (#479).
    private static int orderDetails(final byte[] out, final int start, final OeExecReportView v) {
        int p = tagLong(out, start, T_ORDER_QTY, v.orderQty());
        p = tagChar(out, p, T_ORD_TYPE, Fix50Sp2Codes.ordType(v.orderType()));
        if (v.hasPrice()) {
            p = tagDecimal(out, p, T_PRICE, v.price());
        }
        if (v.hasStopPx()) {
            p = tagDecimal(out, p, T_STOP_PX, v.stopPx());
        }
        char tif = Fix50Sp2Codes.timeInForce(v.timeInForce());
        if (tif != 0) {
            p = tagChar(out, p, T_TIME_IN_FORCE, tif);
        }
        p = tagText(out, p, T_EXPIRE_DATE, v.expireDate());
        return execInst(out, p, v);
    }

    /// `ExecInst (18)`, its values with a space between, or nothing.
    private static int execInst(final byte[] out, final int start, final OeExecReportView v) {
        int p = start;
        for (final OeExecInst instruction : EXEC_INSTS) {
            char c = Fix50Sp2Codes.execInst(instruction);
            if (c != 0 && v.execInst(instruction)) {
                if (p == start) {
                    p = tagChar(out, p, T_EXEC_INST, c);
                } else {
                    out[p - 1] = ' '; // in place of the separator after the value before
                    out[p] = (byte) c;
                    out[p + 1] = 1;
                    p += 2;
                }
            }
        }
        return p;
    }

    private static int reportEnd(final byte[] out, final int start, final OeExecReportView v) {
        int p = start;
        if (v.hasOrderDetails()) {
            p = tagTimestamp(out, p, T_TRANSACT_TIME, v.transactTimeMillis());
        }
        if (v.hasTradeReportId()) {
            p = tagTradeId(out, p, T_TRD_MATCH_ID, v.tradeIncarnation(), v.tradeReportId());
        }
        if (v.hasThrottleStatus()) {
            p = tagLong(out, p, T_THROTTLE_STATUS, v.throttleStatus());
        }
        if (v.hasThrottleInst()) {
            p = tagLong(out, p, T_THROTTLE_INST, v.throttleInst());
        }
        return v.hasText() ? tagText(out, p, T_TEXT, v.text()) : p;
    }

    /// Encodes an `OrderCancelReject (35=9)` body.
    ///
    /// @return bytes written, or `-1` if `out` cannot hold the message
    static int orderCancelReject(final OeCancelRejectView v, final byte[] out, final int offset) {
        if (!fits(out, offset, v.orderId().length() + v.clOrdId().length() + v.origClOrdId().length()
                + v.text().length())) {
            return -1;
        }
        int p = field(out, offset, ORDER_CANCEL_REJECT);
        p = tagText(out, p, T_ORDER_ID, v.orderId());
        if (v.hasClOrdId()) {
            p = tagText(out, p, T_CL_ORD_ID, v.clOrdId());
        }
        if (v.hasOrigClOrdId()) {
            p = tagText(out, p, T_ORIG_CL_ORD_ID, v.origClOrdId());
        }
        p = tagChar(out, p, T_ORD_STATUS, ordStatus(v.ordStatus()));
        p = tagChar(out, p, T_CXL_REJ_RESPONSE_TO, v.responseToCancel() ? '1' : '2');
        p = tagLong(out, p, T_CXL_REJ_REASON, v.cancelRejectReason());
        return (v.hasText() ? tagText(out, p, T_TEXT, v.text()) : p) - offset;
    }

    /// Encodes a `BusinessMessageReject (35=j)` body.
    ///
    /// @return bytes written, or `-1` if `out` cannot hold the message
    static int businessReject(final OeRejectView v, final byte[] out, final int offset) {
        if (!fits(out, offset, v.refMsgType().length() + v.refId().length() + v.text().length())) {
            return -1;
        }
        int p = field(out, offset, BUSINESS_REJECT);
        if (v.hasRefSeqNum()) {
            p = tagLong(out, p, T_REF_SEQ_NUM, v.refSeqNum());
        }
        p = tagText(out, p, T_REF_MSG_TYPE, v.refMsgType());
        if (v.hasRefId()) {
            p = tagText(out, p, T_BUSINESS_REJECT_REF_ID, v.refId());
        }
        p = tagLong(out, p, T_BUSINESS_REJECT_REASON, v.businessRejectReason());
        return (v.hasText() ? tagText(out, p, T_TEXT, v.text()) : p) - offset;
    }

    /// Encodes an `OrderMassCancelReport (35=r)` body, with the `MassActionReportID (1369)` SP2
    /// requires. `OrderID (37)` is optional in SP2. The venue sends the same placeholder as on FIX 4.4,
    /// which requires it.
    ///
    /// @return bytes written, or `-1` if `out` cannot hold the message
    static int massCancelReport(final OeMassCancelReportView v, final byte[] out, final int offset) {
        if (!fits(out, offset, v.clOrdId().length() + v.orderId().length() + v.massActionReportId().length()
                + v.massCancelRejectReason().length() + v.symbol().length() + v.text().length())) {
            return -1;
        }
        int p = field(out, offset, MASS_CANCEL_REPORT);
        p = tagText(out, p, T_CL_ORD_ID, v.clOrdId());
        p = tagText(out, p, T_ORDER_ID, v.orderId());
        p = tagText(out, p, T_MASS_ACTION_REPORT_ID, v.massActionReportId());
        p = tagChar(out, p, T_MASS_CANCEL_REQUEST_TYPE, v.massCancelRequestType());
        p = tagChar(out, p, T_MASS_CANCEL_RESPONSE, v.massCancelResponse());
        if (v.hasMassCancelRejectReason()) {
            p = tagText(out, p, T_MASS_CANCEL_REJECT_REASON, v.massCancelRejectReason());
        }
        if (v.hasTotalAffectedOrders()) {
            p = tagLong(out, p, T_TOTAL_AFFECTED_ORDERS, v.totalAffectedOrders());
        }
        if (v.hasSymbol()) {
            p = tagText(out, p, T_SYMBOL, v.symbol());
        }
        p = tagTimestamp(out, p, T_TRANSACT_TIME, v.transactTimeMillis());
        return (v.hasText() ? tagText(out, p, T_TEXT, v.text()) : p) - offset;
    }

    /// Encodes a `UserNotification (35=CB)` body.
    ///
    /// @return bytes written, or `-1` if `out` cannot hold the message
    static int userNotification(final OeUserNotificationView v, final byte[] out, final int offset) {
        if (!fits(out, offset, v.text().length() + throttleLength(v.throttle()))) {
            return -1;
        }
        int p = tagLong(out, field(out, offset, USER_NOTIFICATION), T_USER_STATUS, v.userStatus());
        p = throttle(out, p, v.throttle());
        return tagText(out, p, T_TEXT, v.text()) - offset;
    }

    /// Encodes a `UserResponse (35=BF)` body. Its free text is `UserStatusText (927)`, after the group.
    ///
    /// @return bytes written, or `-1` if `out` cannot hold the message
    static int userResponse(final OeUserResponseView v, final byte[] out, final int offset) {
        if (!fits(out, offset, v.userRequestId().length() + v.username().length() + v.userStatusText().length()
                + throttleLength(v.throttle()))) {
            return -1;
        }
        int p = field(out, offset, USER_RESPONSE);
        p = tagText(out, p, T_USER_REQUEST_ID, v.userRequestId());
        p = tagText(out, p, T_USERNAME, v.username());
        p = tagLong(out, p, T_USER_STATUS, v.userStatus());
        p = throttle(out, p, v.throttle());
        return tagText(out, p, T_USER_STATUS_TEXT, v.userStatusText()) - offset;
    }

    private static int throttleLength(final @Nullable ThrottleDescription t) {
        int length = 0;
        if (t != null) {
            for (int i = 0; i < t.countedMsgTypes().size(); i++) {
                length += t.countedMsgTypes().get(i).length() + THROTTLE_MSG_TYPE_RESERVE;
            }
        }
        return length;
    }

    /// `ThrottleParamsGrp` with one throttle, in the groups' field order, or nothing.
    private static int throttle(final byte[] out, final int start, final @Nullable ThrottleDescription t) {
        if (t == null) {
            return start;
        }
        int p = tagLong(out, start, T_NO_THROTTLES, 1);
        p = tagChar(out, p, T_THROTTLE_ACTION, switch (t.action()) {
            case QUEUE_INBOUND -> '0';
            case REJECT -> '2';
            case WARNING -> '4';
        });
        p = tagChar(out, p, T_THROTTLE_TYPE, INBOUND_RATE);
        p = tagLong(out, p, T_THROTTLE_NO_MSGS, t.messages());
        p = tagLong(out, p, T_THROTTLE_TIME_INTERVAL, t.intervalSeconds());
        p = tagChar(out, p, T_THROTTLE_TIME_UNIT, SECONDS);
        int types = t.countedMsgTypes().size();
        if (types > 0) {
            p = tagLong(out, p, T_NO_THROTTLE_MSG_TYPE, types);
            for (int i = 0; i < types; i++) {
                p = tagText(out, p, T_THROTTLE_MSG_TYPE, t.countedMsgTypes().get(i));
            }
        }
        return p;
    }

    private static char execType(final OeExecType t) {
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

    private static char ordStatus(final OeOrdStatus s) {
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
}
