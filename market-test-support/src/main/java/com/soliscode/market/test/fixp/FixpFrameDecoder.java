/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fixp;

import java.math.BigDecimal;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.agrona.DirectBuffer;

import com.soliscode.market.test.fixp.FixpReceived.Kind;
import com.soliscode.market.test.fixp.sbe.oe.generated.BusinessMessageRejectDecoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.ExecutionReportDecoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderCancelRejectDecoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderMassCancelReportDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.EstablishmentAckDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.EstablishmentRejectCode;
import com.soliscode.market.test.fixp.sbe.session.generated.EstablishmentRejectDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FinishedReceivingDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FinishedSendingDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.test.fixp.sbe.session.generated.MessageHeaderDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.NegotiationRejectCode;
import com.soliscode.market.test.fixp.sbe.session.generated.NegotiationRejectDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.NegotiationResponseDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.NotAppliedDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.RestransmitRejectDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.RetransmissionDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.RetransmitRejectCode;
import com.soliscode.market.test.fixp.sbe.session.generated.SequenceDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.TerminateDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.TerminationCode;

/// Decodes one frame the venue sent into its kind and fields, with the client's own codecs, generated
/// from its copies of the published schemas (T-0434). Not thread-safe: one per reader.
final class FixpFrameDecoder {

    /// The Simple Open Framing Header's length: `uint32` message length, `uint16` encoding type.
    static final int SOFH_LENGTH = 6;
    /// The SBE message header's length.
    static final int HEADER_LENGTH = MessageHeaderDecoder.ENCODED_LENGTH;
    /// SBE 1.0 little-endian, the only encoding type FIXP's SBE binding uses.
    static final int SBE_LITTLE_ENDIAN = 0xEB50;
    /// The session schema's id (FIXP 1.1, published).
    static final int SESSION_SCHEMA_ID = NegotiationResponseDecoder.SCHEMA_ID;
    /// The venue's application schema's id.
    static final int APPLICATION_SCHEMA_ID = ExecutionReportDecoder.SCHEMA_ID;

    private static final int PRICE_SCALE = 9;

    private final MessageHeaderDecoder header = new MessageHeaderDecoder();
    private final NegotiationResponseDecoder negotiationResponse = new NegotiationResponseDecoder();
    private final NegotiationRejectDecoder negotiationReject = new NegotiationRejectDecoder();
    private final EstablishmentAckDecoder establishmentAck = new EstablishmentAckDecoder();
    private final EstablishmentRejectDecoder establishmentReject = new EstablishmentRejectDecoder();
    private final SequenceDecoder sequence = new SequenceDecoder();
    private final RetransmissionDecoder retransmission = new RetransmissionDecoder();
    private final RestransmitRejectDecoder retransmitReject = new RestransmitRejectDecoder();
    private final TerminateDecoder terminate = new TerminateDecoder();
    private final FinishedSendingDecoder finishedSending = new FinishedSendingDecoder();
    private final FinishedReceivingDecoder finishedReceiving = new FinishedReceivingDecoder();
    private final NotAppliedDecoder notApplied = new NotAppliedDecoder();
    private final ExecutionReportDecoder executionReport = new ExecutionReportDecoder();
    private final OrderCancelRejectDecoder cancelReject = new OrderCancelRejectDecoder();
    private final OrderMassCancelReportDecoder massCancelReport = new OrderMassCancelReportDecoder();
    private final BusinessMessageRejectDecoder businessReject = new BusinessMessageRejectDecoder();

    /// A decoded frame.
    ///
    /// @param kind what it is
    /// @param fields its fields
    /// @param hasHeader whether it carries the venue's header: an application message of its schema
    /// @param headerSeqNum the header's `seqNum`; `0` without one
    /// @param possRetrans the header's `possRetrans`; `false` without one
    record Decoded(Kind kind, Map<String, String> fields, boolean hasHeader, long headerSeqNum,
            boolean possRetrans) { }

    /// Decodes the frame at `offset`, its SOFH first.
    ///
    /// @param buffer holds it
    /// @param offset where its SOFH starts
    /// @return it, decoded
    Decoded decode(final DirectBuffer buffer, final int offset) {
        int at = offset + SOFH_LENGTH;
        header.wrap(buffer, at);
        int body = at + HEADER_LENGTH;
        int schemaId = header.schemaId();
        int templateId = header.templateId();
        Map<String, String> fields = new LinkedHashMap<>();
        if (schemaId == SESSION_SCHEMA_ID) {
            return new Decoded(session(buffer, body, templateId, fields), fields, false, 0L, false);
        }
        if (schemaId == APPLICATION_SCHEMA_ID) {
            return application(buffer, body, templateId, fields);
        }
        return other(schemaId, templateId, fields);
    }

    private Kind session(final DirectBuffer buffer, final int body, final int templateId,
            final Map<String, String> fields) {
        int block = header.blockLength();
        int version = header.version();
        return switch (templateId) {
            case NegotiationResponseDecoder.TEMPLATE_ID -> {
                negotiationResponse.wrap(buffer, body, block, version);
                fields.put("sessionId", uuid(buffer, body + NegotiationResponseDecoder.sessionIdEncodingOffset()));
                fields.put("requestTimestamp", Long.toString(negotiationResponse.requestTimestamp()));
                fields.put("serverFlow", flow(negotiationResponse.serverFlowRaw()));
                yield Kind.NEGOTIATION_RESPONSE;
            }
            case NegotiationRejectDecoder.TEMPLATE_ID -> {
                negotiationReject.wrap(buffer, body, block, version);
                fields.put("sessionId", uuid(buffer, body + NegotiationRejectDecoder.sessionIdEncodingOffset()));
                fields.put("code", NegotiationRejectCode.get(negotiationReject.codeRaw()).name());
                putText(fields, "reason", negotiationReject.reason());
                yield Kind.NEGOTIATION_REJECT;
            }
            case EstablishmentAckDecoder.TEMPLATE_ID -> {
                establishmentAck.wrap(buffer, body, block, version);
                fields.put("sessionId", uuid(buffer, body + EstablishmentAckDecoder.sessionIdEncodingOffset()));
                fields.put("keepaliveInterval", Long.toString(establishmentAck.keepaliveInterval()));
                putUnsigned(fields, "nextSeqNo", establishmentAck.nextSeqNo(),
                        EstablishmentAckDecoder.nextSeqNoNullValue());
                yield Kind.ESTABLISHMENT_ACK;
            }
            case EstablishmentRejectDecoder.TEMPLATE_ID -> {
                establishmentReject.wrap(buffer, body, block, version);
                fields.put("sessionId", uuid(buffer, body + EstablishmentRejectDecoder.sessionIdEncodingOffset()));
                fields.put("code", EstablishmentRejectCode.get(establishmentReject.codeRaw()).name());
                putText(fields, "reason", establishmentReject.reason());
                yield Kind.ESTABLISHMENT_REJECT;
            }
            case SequenceDecoder.TEMPLATE_ID -> {
                fields.put("nextSeqNo", Long.toString(sequence.wrap(buffer, body, block, version).nextSeqNo()));
                yield Kind.SEQUENCE;
            }
            default -> recovery(buffer, body, templateId, fields);
        };
    }

    private Kind recovery(final DirectBuffer buffer, final int body, final int templateId,
            final Map<String, String> fields) {
        int block = header.blockLength();
        int version = header.version();
        return switch (templateId) {
            case RetransmissionDecoder.TEMPLATE_ID -> {
                retransmission.wrap(buffer, body, block, version);
                fields.put("sessionId", uuid(buffer, body + RetransmissionDecoder.sessionIdEncodingOffset()));
                fields.put("nextSeqNo", Long.toString(retransmission.nextSeqNo()));
                fields.put("count", Long.toString(retransmission.count()));
                yield Kind.RETRANSMISSION;
            }
            case RestransmitRejectDecoder.TEMPLATE_ID -> {
                retransmitReject.wrap(buffer, body, block, version);
                fields.put("sessionId", uuid(buffer, body + RestransmitRejectDecoder.sessionIdEncodingOffset()));
                fields.put("code", RetransmitRejectCode.get(retransmitReject.codeRaw()).name());
                putText(fields, "reason", retransmitReject.reason());
                yield Kind.RETRANSMIT_REJECT;
            }
            case NotAppliedDecoder.TEMPLATE_ID -> {
                notApplied.wrap(buffer, body, block, version);
                fields.put("fromSeqNo", Long.toString(notApplied.fromSeqNo()));
                fields.put("count", Long.toString(notApplied.count()));
                yield Kind.NOT_APPLIED;
            }
            default -> ending(buffer, body, templateId, fields);
        };
    }

    private Kind ending(final DirectBuffer buffer, final int body, final int templateId,
            final Map<String, String> fields) {
        int block = header.blockLength();
        int version = header.version();
        return switch (templateId) {
            case TerminateDecoder.TEMPLATE_ID -> {
                terminate.wrap(buffer, body, block, version);
                fields.put("sessionId", uuid(buffer, body + TerminateDecoder.sessionIdEncodingOffset()));
                fields.put("code", TerminationCode.get(terminate.codeRaw()).name());
                putText(fields, "reason", terminate.reason());
                yield Kind.TERMINATE;
            }
            case FinishedSendingDecoder.TEMPLATE_ID -> {
                finishedSending.wrap(buffer, body, block, version);
                fields.put("sessionId", uuid(buffer, body + FinishedSendingDecoder.sessionIdEncodingOffset()));
                putUnsigned(fields, "lastSeqNo", finishedSending.lastSeqNo(),
                        FinishedSendingDecoder.lastSeqNoNullValue());
                yield Kind.FINISHED_SENDING;
            }
            case FinishedReceivingDecoder.TEMPLATE_ID -> {
                finishedReceiving.wrap(buffer, body, block, version);
                fields.put("sessionId", uuid(buffer, body + FinishedReceivingDecoder.sessionIdEncodingOffset()));
                yield Kind.FINISHED_RECEIVING;
            }
            default -> {
                fields.put("schemaId", Integer.toString(SESSION_SCHEMA_ID));
                fields.put("templateId", Integer.toString(templateId));
                yield Kind.OTHER;
            }
        };
    }

    private Decoded application(final DirectBuffer buffer, final int body, final int templateId,
            final Map<String, String> fields) {
        int block = header.blockLength();
        int version = header.version();
        return switch (templateId) {
            case ExecutionReportDecoder.TEMPLATE_ID -> {
                executionReport.wrap(buffer, body, block, version);
                executionReport(fields);
                yield new Decoded(Kind.EXECUTION_REPORT, fields, true, executionReport.seqNum(),
                        executionReport.possRetransRaw() == 1);
            }
            case OrderCancelRejectDecoder.TEMPLATE_ID -> {
                cancelReject.wrap(buffer, body, block, version);
                cancelReject(fields);
                yield new Decoded(Kind.ORDER_CANCEL_REJECT, fields, true, cancelReject.seqNum(),
                        cancelReject.possRetransRaw() == 1);
            }
            case OrderMassCancelReportDecoder.TEMPLATE_ID -> {
                massCancelReport.wrap(buffer, body, block, version);
                massCancelReport(fields);
                yield new Decoded(Kind.ORDER_MASS_CANCEL_REPORT, fields, true, massCancelReport.seqNum(),
                        massCancelReport.possRetransRaw() == 1);
            }
            case BusinessMessageRejectDecoder.TEMPLATE_ID -> {
                businessReject.wrap(buffer, body, block, version);
                businessReject(fields);
                yield new Decoded(Kind.BUSINESS_MESSAGE_REJECT, fields, true, businessReject.seqNum(),
                        businessReject.possRetransRaw() == 1);
            }
            default -> other(APPLICATION_SCHEMA_ID, templateId, fields);
        };
    }

    private static Decoded other(final int schemaId, final int templateId, final Map<String, String> fields) {
        fields.put("schemaId", Integer.toString(schemaId));
        fields.put("templateId", Integer.toString(templateId));
        return new Decoded(Kind.OTHER, fields, false, 0L, false);
    }

    private void executionReport(final Map<String, String> f) {
        ExecutionReportDecoder d = executionReport;
        f.put("orderId", Long.toUnsignedString(d.orderId()));
        putText(f, "clOrdId", d.clOrdId());
        putText(f, "origClOrdId", d.origClOrdId());
        putText(f, "massStatusReqId", d.massStatusReqId());
        putText(f, "execId", d.execId());
        putUnsigned(f, "execRefId", d.execRefId(), ExecutionReportDecoder.execRefIdNullValue());
        putChar(f, "execType", d.execType());
        putChar(f, "ordStatus", d.ordStatus());
        putInt(f, "ordRejReason", d.ordRejReason(), ExecutionReportDecoder.ordRejReasonNullValue());
        putText(f, "account", d.account());
        putText(f, "symbol", d.symbol());
        putText(f, "securityId", d.securityId());
        putChar(f, "securityIdSource", d.securityIdSource());
        putText(f, "securityType", d.securityType());
        putText(f, "maturityDate", d.maturityDate());
        putText(f, "issueDate", d.issueDate());
        putPrice(f, "couponRate", d.couponRate().mantissa());
        putChar(f, "side", d.side());
        putQty(f, "orderQty", d.orderQty());
        putChar(f, "ordType", d.ordType());
        putPrice(f, "price", d.price().mantissa());
        putPrice(f, "stopPx", d.stopPx().mantissa());
        putInt(f, "pegOffsetValue", d.pegOffsetValue(), ExecutionReportDecoder.pegOffsetValueNullValue());
        putChar(f, "timeInForce", d.timeInForce());
        putText(f, "expireDate", d.expireDate());
        putText(f, "execInst", d.execInst());
        putQty(f, "lastQty", d.lastQty());
        putPrice(f, "lastPx", d.lastPx().mantissa());
        f.put("leavesQty", Long.toString(d.leavesQty()));
        f.put("cumQty", Long.toString(d.cumQty()));
        putPrice(f, "avgPx", d.avgPx().mantissa());
        putUnsigned(f, "transactTime", d.transactTime(), ExecutionReportDecoder.transactTimeNullValue());
        putUnsigned(f, "tradeReportId", d.tradeReportId(), ExecutionReportDecoder.tradeReportIdNullValue());
        // T-0511 (schema version 2): a trade's id is its log incarnation and its number.
        putUnsigned(f, "tradeIncarnation", d.tradeIncarnation(), ExecutionReportDecoder.tradeIncarnationNullValue());
        putChar(f, "pegPriceType", d.pegPriceType());
        putPrice(f, "pegLimitPrice", d.pegLimitPrice().mantissa());
        putChar(f, "handlInst", d.handlInst());
        putText(f, "text", d.text());
    }

    private void cancelReject(final Map<String, String> f) {
        OrderCancelRejectDecoder d = cancelReject;
        putText(f, "orderId", d.orderId());
        putText(f, "clOrdId", d.clOrdId());
        putText(f, "origClOrdId", d.origClOrdId());
        putChar(f, "ordStatus", d.ordStatus());
        putChar(f, "cxlRejResponseTo", d.cxlRejResponseTo());
        putInt(f, "cxlRejReason", d.cxlRejReason(), OrderCancelRejectDecoder.cxlRejReasonNullValue());
        putText(f, "text", d.text());
    }

    private void massCancelReport(final Map<String, String> f) {
        OrderMassCancelReportDecoder d = massCancelReport;
        putText(f, "orderId", d.orderId());
        putText(f, "clOrdId", d.clOrdId());
        putChar(f, "massCancelRequestType", d.massCancelRequestType());
        putChar(f, "massCancelResponse", d.massCancelResponse());
        putInt(f, "massCancelRejectReason", d.massCancelRejectReason(),
                OrderMassCancelReportDecoder.massCancelRejectReasonNullValue());
        putInt(f, "totalAffectedOrders", d.totalAffectedOrders(),
                OrderMassCancelReportDecoder.totalAffectedOrdersNullValue());
        putText(f, "symbol", d.symbol());
        f.put("transactTime", Long.toUnsignedString(d.transactTime()));
        putText(f, "text", d.text());
    }

    private void businessReject(final Map<String, String> f) {
        BusinessMessageRejectDecoder d = businessReject;
        f.put("refSeqNum", Long.toUnsignedString(d.refSeqNum()));
        f.put("refMsgType", Integer.toString(d.refMsgType()));
        f.put("businessRejectReason", Short.toString(d.businessRejectReason()));
        putText(f, "businessRejectRefId", d.businessRejectRefId());
        putText(f, "text", d.text());
    }

    /// A session id: 16 bytes, the UUID's most significant half first, each half big-endian.
    ///
    /// @param buffer holds it
    /// @param at where it starts
    /// @return it as text
    static String uuid(final DirectBuffer buffer, final int at) {
        return new UUID(buffer.getLong(at, ByteOrder.BIG_ENDIAN),
                buffer.getLong(at + Long.BYTES, ByteOrder.BIG_ENDIAN)).toString();
    }

    /// A price mantissa at the venue's exponent of -9 as a decimal.
    ///
    /// @param mantissa the mantissa
    /// @return its decimal text, without trailing zeros
    static String price(final long mantissa) {
        return BigDecimal.valueOf(mantissa, PRICE_SCALE).stripTrailingZeros().toPlainString();
    }

    private static String flow(final short raw) {
        return FlowType.get(raw).name();
    }

    private static void putText(final Map<String, String> fields, final String name, final String value) {
        if (!value.isEmpty()) {
            fields.put(name, value);
        }
    }

    private static void putChar(final Map<String, String> fields, final String name, final byte value) {
        if (value != 0) {
            fields.put(name, Character.toString((char) (value & 0xFF)));
        }
    }

    private static void putQty(final Map<String, String> fields, final String name, final long value) {
        if (value != Long.MIN_VALUE) {
            fields.put(name, Long.toString(value));
        }
    }

    private static void putPrice(final Map<String, String> fields, final String name, final long mantissa) {
        if (mantissa != Long.MIN_VALUE) {
            fields.put(name, price(mantissa));
        }
    }

    private static void putInt(final Map<String, String> fields, final String name, final int value,
            final int nullValue) {
        if (value != nullValue) {
            fields.put(name, Integer.toString(value));
        }
    }

    private static void putUnsigned(final Map<String, String> fields, final String name, final long value,
            final long nullValue) {
        if (value != nullValue) {
            fields.put(name, Long.toUnsignedString(value));
        }
    }
}
