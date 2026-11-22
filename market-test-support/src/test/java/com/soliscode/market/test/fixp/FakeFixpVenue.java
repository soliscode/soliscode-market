/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fixp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.UUID;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.test.fixp.sbe.oe.generated.BusinessMessageRejectEncoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.ExecutionReportEncoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderCancelRejectEncoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderMassCancelReportEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.EstablishmentAckEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.EstablishmentRejectCode;
import com.soliscode.market.test.fixp.sbe.session.generated.EstablishmentRejectEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FinishedReceivingEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FinishedSendingEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.test.fixp.sbe.session.generated.MessageHeaderDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.MessageHeaderEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.NegotiationRejectCode;
import com.soliscode.market.test.fixp.sbe.session.generated.NegotiationRejectEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.NegotiationResponseEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.NotAppliedEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.RestransmitRejectEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.RetransmissionEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.RetransmitRejectCode;
import com.soliscode.market.test.fixp.sbe.session.generated.SequenceEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.TerminateEncoder;
import com.soliscode.market.test.fixp.sbe.session.generated.TerminationCode;

/// A venue for [FixpTestClientTest]: a loopback server socket that reads the client's frames and
/// writes what a test asks, with the client's own generated codecs.
final class FakeFixpVenue implements AutoCloseable {

    private final ServerSocketChannel server;
    private final UnsafeBuffer out = new UnsafeBuffer(new byte[4096]);
    private final MessageHeaderEncoder sessionHeader = new MessageHeaderEncoder();
    private final com.soliscode.market.test.fixp.sbe.oe.generated.MessageHeaderEncoder applicationHeader =
            new com.soliscode.market.test.fixp.sbe.oe.generated.MessageHeaderEncoder();
    private final ByteBuffer in = ByteBuffer.allocate(65_536);
    private @Nullable SocketChannel connection;

    /// A frame the client sent.
    ///
    /// @param schemaId its schema id
    /// @param templateId its template id
    /// @param buffer holds it, its body at `body`
    /// @param body where its body starts
    record Frame(int schemaId, int templateId, UnsafeBuffer buffer, int body) { }

    FakeFixpVenue() {
        try {
            server = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    int port() {
        try {
            return ((InetSocketAddress) server.getLocalAddress()).getPort();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void accept() {
        try {
            connection = server.accept();
            in.clear();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// The next frame the client sent, blocking.
    Frame read() {
        try {
            while (true) {
                if (in.position() >= FixpFrameDecoder.SOFH_LENGTH) {
                    int length = in.getInt(0);
                    if (in.position() >= length) {
                        byte[] bytes = new byte[length];
                        in.flip();
                        in.get(bytes);
                        in.compact();
                        UnsafeBuffer frame = new UnsafeBuffer(bytes);
                        MessageHeaderDecoder header = new MessageHeaderDecoder().wrap(frame,
                                FixpFrameDecoder.SOFH_LENGTH);
                        return new Frame(header.schemaId(), header.templateId(), frame,
                                FixpFrameDecoder.SOFH_LENGTH + FixpFrameDecoder.HEADER_LENGTH);
                    }
                }
                if (connection().read(in) < 0) {
                    throw new IllegalStateException("closed");
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// The next frame the client sent that is not a Sequence.
    Frame readSkippingSequences() {
        Frame frame = read();
        while (frame.templateId() == SequenceEncoder.TEMPLATE_ID
                && frame.schemaId() == SequenceEncoder.SCHEMA_ID) {
            frame = read();
        }
        return frame;
    }

    // ---------------------------------------------------------------- session messages

    void negotiationResponse(final UUID id) {
        NegotiationResponseEncoder e = new NegotiationResponseEncoder().wrapAndApplyHeader(out, 6, sessionHeader);
        putId(e.offset() + NegotiationResponseEncoder.sessionIdEncodingOffset(), id);
        e.requestTimestamp(7L).serverFlow(FlowType.Recoverable).putCredentials(new byte[0], 0, 0);
        send(e.encodedLength());
    }

    void negotiationReject(final UUID id, final String reason) {
        NegotiationRejectEncoder e = new NegotiationRejectEncoder().wrapAndApplyHeader(out, 6, sessionHeader);
        putId(e.offset() + NegotiationRejectEncoder.sessionIdEncodingOffset(), id);
        e.requestTimestamp(7L).code(NegotiationRejectCode.Credentials).reason(reason);
        send(e.encodedLength());
    }

    void establishmentAck(final UUID id, final long keepalive, final long nextSeqNo) {
        EstablishmentAckEncoder e = new EstablishmentAckEncoder().wrapAndApplyHeader(out, 6, sessionHeader);
        putId(e.offset() + EstablishmentAckEncoder.sessionIdEncodingOffset(), id);
        e.requestTimestamp(7L).keepaliveInterval(keepalive).nextSeqNo(nextSeqNo);
        send(e.encodedLength());
    }

    void establishmentReject(final UUID id, final String reason) {
        EstablishmentRejectEncoder e = new EstablishmentRejectEncoder().wrapAndApplyHeader(out, 6, sessionHeader);
        putId(e.offset() + EstablishmentRejectEncoder.sessionIdEncodingOffset(), id);
        e.requestTimestamp(7L).code(EstablishmentRejectCode.AlreadyEstablished).reason(reason);
        send(e.encodedLength());
    }

    void sequence(final long nextSeqNo) {
        send(new SequenceEncoder().wrapAndApplyHeader(out, 6, sessionHeader).nextSeqNo(nextSeqNo).encodedLength());
    }

    void retransmission(final UUID id, final long from, final long count) {
        RetransmissionEncoder e = new RetransmissionEncoder().wrapAndApplyHeader(out, 6, sessionHeader);
        putId(e.offset() + RetransmissionEncoder.sessionIdEncodingOffset(), id);
        e.requestTimestamp(7L).nextSeqNo(from).count(count);
        send(e.encodedLength());
    }

    void retransmitReject(final UUID id, final String reason) {
        RestransmitRejectEncoder e = new RestransmitRejectEncoder().wrapAndApplyHeader(out, 6, sessionHeader);
        putId(e.offset() + RestransmitRejectEncoder.sessionIdEncodingOffset(), id);
        e.requestTimestamp(7L).code(RetransmitRejectCode.OutOfRange).reason(reason);
        send(e.encodedLength());
    }

    void notApplied(final long from, final long count) {
        send(new NotAppliedEncoder().wrapAndApplyHeader(out, 6, sessionHeader).fromSeqNo(from).count(count)
                .encodedLength());
    }

    void finishedSending(final UUID id, final long lastSeqNo) {
        FinishedSendingEncoder e = new FinishedSendingEncoder().wrapAndApplyHeader(out, 6, sessionHeader);
        putId(e.offset() + FinishedSendingEncoder.sessionIdEncodingOffset(), id);
        e.lastSeqNo(lastSeqNo);
        send(e.encodedLength());
    }

    void finishedReceiving(final UUID id) {
        FinishedReceivingEncoder e = new FinishedReceivingEncoder().wrapAndApplyHeader(out, 6, sessionHeader);
        putId(e.offset() + FinishedReceivingEncoder.sessionIdEncodingOffset(), id);
        send(e.encodedLength());
    }

    void terminate(final UUID id, final String reason) {
        TerminateEncoder e = new TerminateEncoder().wrapAndApplyHeader(out, 6, sessionHeader);
        putId(e.offset() + TerminateEncoder.sessionIdEncodingOffset(), id);
        e.code(TerminationCode.Finished).reason(reason);
        send(e.encodedLength());
    }

    /// A Terminate whose code is a raw byte the schema does not have.
    void terminateWithCode(final UUID id, final byte code) {
        TerminateEncoder e = new TerminateEncoder().wrapAndApplyHeader(out, 6, sessionHeader);
        putId(e.offset() + TerminateEncoder.sessionIdEncodingOffset(), id);
        e.code(TerminationCode.Finished).reason("odd");
        out.putByte(e.offset() + TerminateEncoder.codeEncodingOffset(), code);
        send(e.encodedLength());
    }

    /// A message with only an SBE header: an unknown template, or an unknown schema.
    void bare(final int schemaId, final int templateId) {
        sessionHeader.wrap(out, 6).blockLength(0).templateId(templateId).schemaId(schemaId).version(0);
        send(0);
    }

    /// A Sequence whose SOFH names another encoding type than SBE 1.0 little-endian.
    void otherEncoding() {
        int length = 6 + FixpFrameDecoder.HEADER_LENGTH
                + new SequenceEncoder().wrapAndApplyHeader(out, 6, sessionHeader).nextSeqNo(1L).encodedLength();
        out.putInt(0, length, ByteOrder.BIG_ENDIAN);
        out.putShort(4, (short) 0x5BE0, ByteOrder.BIG_ENDIAN);
        write(length);
    }

    /// A frame whose SOFH says a length no frame has.
    void badLength() {
        out.putInt(0, 3, ByteOrder.BIG_ENDIAN);
        out.putShort(4, (short) 0xEB50, ByteOrder.BIG_ENDIAN);
        write(6);
    }

    // ---------------------------------------------------------------- application messages

    /// An ExecutionReport: a fill with every optional field it can carry null but the fill's.
    void executionReport(final long seqNum, final boolean possRetrans, final String clOrdId) {
        send(encodeExecutionReport(seqNum, possRetrans, clOrdId));
    }

    /// An ExecutionReport whose frame ends 40 bytes into its block.
    void truncatedExecutionReport(final String clOrdId) {
        encodeExecutionReport(1L, false, clOrdId);
        frame(6 + FixpFrameDecoder.HEADER_LENGTH + 40);
    }

    private int encodeExecutionReport(final long seqNum, final boolean possRetrans, final String clOrdId) {
        ExecutionReportEncoder e = new ExecutionReportEncoder().wrapAndApplyHeader(out, 6, applicationHeader);
        out.setMemory(e.offset(), ExecutionReportEncoder.BLOCK_LENGTH, (byte) 0);
        e.seqNum(seqNum).sendingTimeEpochNs(1L).possRetrans(possRetrans
                ? com.soliscode.market.test.fixp.sbe.oe.generated.BooleanType.TRUE
                : com.soliscode.market.test.fixp.sbe.oe.generated.BooleanType.FALSE)
                .orderId(42L).clOrdId(clOrdId).origClOrdId("").massStatusReqId("").execId("E1")
                .execRefId(ExecutionReportEncoder.execRefIdNullValue()).execType((byte) 'F').ordStatus((byte) '2')
                .ordRejReason(ExecutionReportEncoder.ordRejReasonNullValue()).account("").symbol("AAPL")
                .securityId("").securityType("").maturityDate("").issueDate("");
        e.couponRate().mantissa(Long.MIN_VALUE);
        e.side((byte) '1').orderQty(Long.MIN_VALUE).ordType((byte) '2');
        e.price().mantissa(100_500_000_000L);
        e.stopPx().mantissa(Long.MIN_VALUE);
        e.pegOffsetValue(ExecutionReportEncoder.pegOffsetValueNullValue()).timeInForce((byte) 0).expireDate("")
                .execInst("").lastQty(5L);
        e.lastPx().mantissa(100_500_000_000L);
        e.leavesQty(0L).cumQty(5L);
        e.avgPx().mantissa(100_500_000_000L);
        e.transactTime(ExecutionReportEncoder.transactTimeNullValue())
                .tradeReportId(ExecutionReportEncoder.tradeReportIdNullValue()).pegPriceType((byte) 0);
        e.pegLimitPrice().mantissa(Long.MIN_VALUE);
        e.handlInst((byte) 0).text("");
        return e.encodedLength();
    }

    void cancelReject(final long seqNum, final String clOrdId) {
        OrderCancelRejectEncoder e = new OrderCancelRejectEncoder().wrapAndApplyHeader(out, 6, applicationHeader);
        e.seqNum(seqNum).sendingTimeEpochNs(1L)
                .possRetrans(com.soliscode.market.test.fixp.sbe.oe.generated.BooleanType.FALSE).orderId("NONE")
                .clOrdId(clOrdId).origClOrdId("X").ordStatus((byte) '8').cxlRejResponseTo((byte) '1')
                .cxlRejReason(1).text("Unknown order");
        send(e.encodedLength());
    }

    void massCancelReport(final long seqNum, final String clOrdId) {
        OrderMassCancelReportEncoder e = new OrderMassCancelReportEncoder().wrapAndApplyHeader(out, 6,
                applicationHeader);
        e.seqNum(seqNum).sendingTimeEpochNs(1L)
                .possRetrans(com.soliscode.market.test.fixp.sbe.oe.generated.BooleanType.FALSE).orderId("NONE")
                .clOrdId(clOrdId).massCancelRequestType((byte) '7').massCancelResponse((byte) '7')
                .massCancelRejectReason(OrderMassCancelReportEncoder.massCancelRejectReasonNullValue())
                .totalAffectedOrders(2).symbol("").transactTime(9L).text("");
        send(e.encodedLength());
    }

    void businessReject(final long seqNum, final long refSeqNum) {
        BusinessMessageRejectEncoder e = new BusinessMessageRejectEncoder().wrapAndApplyHeader(out, 6,
                applicationHeader);
        e.seqNum(seqNum).sendingTimeEpochNs(1L)
                .possRetrans(com.soliscode.market.test.fixp.sbe.oe.generated.BooleanType.FALSE).refSeqNum(refSeqNum)
                .refMsgType(1).businessRejectReason((short) 5).businessRejectRefId("").text("ClOrdID is required");
        send(e.encodedLength());
    }

    // ---------------------------------------------------------------- internals

    private void putId(final int at, final UUID id) {
        out.putLong(at, id.getMostSignificantBits(), ByteOrder.BIG_ENDIAN);
        out.putLong(at + Long.BYTES, id.getLeastSignificantBits(), ByteOrder.BIG_ENDIAN);
    }

    private void send(final int bodyLength) {
        frame(6 + FixpFrameDecoder.HEADER_LENGTH + bodyLength);
    }

    /// Writes the SOFH for a frame of `length` bytes, and the frame.
    private void frame(final int length) {
        out.putInt(0, length, ByteOrder.BIG_ENDIAN);
        out.putShort(4, (short) 0xEB50, ByteOrder.BIG_ENDIAN);
        write(length);
    }

    private void write(final int length) {
        ByteBuffer bytes = ByteBuffer.wrap(out.byteArray(), 0, length);
        try {
            while (bytes.hasRemaining()) {
                connection().write(bytes);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void closeConnection() {
        SocketChannel c = connection;
        if (c != null) {
            try {
                c.close();
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private SocketChannel connection() {
        SocketChannel c = connection;
        if (c == null) {
            throw new IllegalStateException("no connection");
        }
        return c;
    }

    @Override
    public void close() {
        closeConnection();
        try {
            server.close();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
