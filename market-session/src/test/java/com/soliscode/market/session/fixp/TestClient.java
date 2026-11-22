/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.fixp.sbe.session.generated.EstablishEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentAckDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentRejectDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedReceivingEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedSendingDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedSendingEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiateEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationRejectDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationResponseDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NotAppliedDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RestransmitRejectDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmissionDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmitRequestEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.SequenceDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.SequenceEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminateDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminateEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminationCode;

/// A FIXP client over a [FakeChannel]: it writes requests with the session codec and reads the
/// venue's frames one by one.
final class TestClient {

    private final FakeChannel channel;
    private final UnsafeBuffer scratch = new UnsafeBuffer(new byte[65_536]);
    private final MessageHeaderEncoder header = new MessageHeaderEncoder();
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private int readAt;

    TestClient(final FakeChannel channelArg) {
        this.channel = channelArg;
    }

    FakeChannel channel() {
        return channel;
    }

    // --- sending ---

    void negotiate(final long high, final long low, final long timestamp, final FlowType flow,
            final String credentials) {
        NegotiateEncoder e = new NegotiateEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH, header);
        putId(e.offset() + NegotiateEncoder.sessionIdEncodingOffset(), high, low);
        byte[] bytes = credentials.getBytes(StandardCharsets.UTF_8);
        e.timestamp(timestamp).clientFlow(flow).putCredentials(bytes, 0, bytes.length);
        send(e.encodedLength());
    }

    void establish(final long high, final long low, final long timestamp, final long keepaliveMillis,
            final long nextSeqNo, final String credentials) {
        EstablishEncoder e = new EstablishEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH, header);
        putId(e.offset() + EstablishEncoder.sessionIdEncodingOffset(), high, low);
        byte[] bytes = credentials.getBytes(StandardCharsets.UTF_8);
        e.timestamp(timestamp).keepaliveInterval(keepaliveMillis).nextSeqNo(nextSeqNo)
                .putCredentials(bytes, 0, bytes.length);
        send(e.encodedLength());
    }

    void sequence(final long nextSeqNo) {
        send(new SequenceEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH, header).nextSeqNo(nextSeqNo)
                .encodedLength());
    }

    void retransmitRequest(final long high, final long low, final long timestamp, final long from,
            final long count) {
        RetransmitRequestEncoder e = new RetransmitRequestEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH,
                header);
        putId(e.offset() + RetransmitRequestEncoder.sessionIdEncodingOffset(), high, low);
        e.timestamp(timestamp).fromSeqNo(from).count(count);
        send(e.encodedLength());
    }

    void finishedSending(final long high, final long low, final long lastSeqNo) {
        FinishedSendingEncoder e = new FinishedSendingEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH,
                header);
        putId(e.offset() + FinishedSendingEncoder.sessionIdEncodingOffset(), high, low);
        e.lastSeqNo(lastSeqNo);
        send(e.encodedLength());
    }

    void finishedReceiving(final long high, final long low) {
        FinishedReceivingEncoder e = new FinishedReceivingEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH,
                header);
        putId(e.offset() + FinishedReceivingEncoder.sessionIdEncodingOffset(), high, low);
        send(e.encodedLength());
    }

    /// A Negotiate whose client flow is a raw byte, perhaps one the schema does not have.
    void negotiateFlow(final short flow) {
        NegotiateEncoder e = new NegotiateEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH, header);
        putId(e.offset() + NegotiateEncoder.sessionIdEncodingOffset(), FixpFixture.HIGH, FixpFixture.LOW);
        byte[] bytes = FixpFixture.CLIENT.getBytes(StandardCharsets.UTF_8);
        e.timestamp(FixpFixture.TIMESTAMP).clientFlow(FlowType.Idempotent).putCredentials(bytes, 0, bytes.length);
        scratch.putByte(e.offset() + NegotiateEncoder.clientFlowEncodingOffset(), (byte) flow);
        send(e.encodedLength());
    }

    /// A Terminate whose code is a raw byte, perhaps one the schema does not have.
    void terminateCode(final short code) {
        TerminateEncoder e = new TerminateEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH, header);
        putId(e.offset() + TerminateEncoder.sessionIdEncodingOffset(), FixpFixture.HIGH, FixpFixture.LOW);
        e.code(TerminationCode.Finished).reason("bye");
        scratch.putByte(e.offset() + TerminateEncoder.codeEncodingOffset(), (byte) code);
        send(e.encodedLength());
    }

    void terminate(final long high, final long low) {
        TerminateEncoder e = new TerminateEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH, header);
        putId(e.offset() + TerminateEncoder.sessionIdEncodingOffset(), high, low);
        e.code(TerminationCode.Finished).reason("bye");
        send(e.encodedLength());
    }

    /// An application message: the SBE header on the application schema and an 8-byte body.
    void application(final int templateId) {
        application(templateId, 0L);
    }

    /// An application message whose body starts with a marker: 8 bytes, or a request template's whole
    /// block (zeros after the marker), so that it is not refused as a short block (T-0433).
    void application(final int templateId, final long marker) {
        int blockLength = switch (templateId) {
            case 1 -> com.soliscode.market.session.fixp.sbe.oe.generated.NewOrderSingleDecoder.BLOCK_LENGTH;
            case 2 -> com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelRequestDecoder.BLOCK_LENGTH;
            case 3 -> com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelReplaceRequestDecoder.BLOCK_LENGTH;
            case 4 -> com.soliscode.market.session.fixp.sbe.oe.generated.OrderMassCancelRequestDecoder.BLOCK_LENGTH;
            default -> 8;
        };
        header.wrap(scratch, Sofh.HEADER_LENGTH).blockLength(blockLength).templateId(templateId)
                .schemaId(FixpOutboundHeader.APPLICATION_SCHEMA_ID).version(1);
        scratch.setMemory(Sofh.MIN_FRAME_LENGTH, blockLength, (byte) 0);
        scratch.putLong(Sofh.MIN_FRAME_LENGTH, marker, ByteOrder.LITTLE_ENDIAN);
        send(blockLength);
    }

    /// A message with the given header fields and body length.
    void raw(final int schemaId, final int templateId, final int blockLength, final int bodyLength) {
        header.wrap(scratch, Sofh.HEADER_LENGTH).blockLength(blockLength).templateId(templateId).schemaId(schemaId)
                .version(0);
        scratch.setMemory(Sofh.MIN_FRAME_LENGTH, bodyLength, (byte) 0);
        send(bodyLength);
    }

    /// Bytes as given, SOFH included.
    void bytes(final byte[] bytes) {
        UnsafeBuffer b = new UnsafeBuffer(bytes);
        channel.deliver(b, 0, bytes.length);
    }

    private void putId(final int at, final long high, final long low) {
        scratch.putLong(at, high, ByteOrder.BIG_ENDIAN);
        scratch.putLong(at + Long.BYTES, low, ByteOrder.BIG_ENDIAN);
    }

    private void send(final int encodedLength) {
        int length = Sofh.MIN_FRAME_LENGTH + encodedLength;
        Sofh.write(scratch, 0, length);
        channel.deliver(scratch, 0, length);
    }

    // --- receiving ---

    /// The next frame the venue wrote, or `null`.
    @Nullable Frame next() {
        UnsafeBuffer out = channel.written();
        int available = channel.writtenLength() - readAt;
        int length = Sofh.frameLength(out, readAt, available, 65_535);
        if (length <= 0) {
            return null;
        }
        headerDecoder.wrap(out, readAt + Sofh.HEADER_LENGTH);
        Frame frame = new Frame(headerDecoder.schemaId(), headerDecoder.templateId(), headerDecoder.blockLength(),
                headerDecoder.version(), out, readAt, length);
        readAt += length;
        return frame;
    }

    Frame expect(final int templateId) {
        Frame frame = next();
        if (frame == null) {
            throw new AssertionError("no frame; expected template " + templateId);
        }
        if (frame.templateId() != templateId) {
            throw new AssertionError("template " + frame.templateId() + " (schema " + frame.schemaId()
                    + "); expected " + templateId);
        }
        return frame;
    }

    List<Frame> drain() {
        List<Frame> frames = new ArrayList<>();
        for (Frame f = next(); f != null; f = next()) {
            frames.add(f);
        }
        return frames;
    }

    NegotiationResponseDecoder negotiationResponse() {
        Frame f = expect(NegotiationResponseDecoder.TEMPLATE_ID);
        return new NegotiationResponseDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    NegotiationRejectDecoder negotiationReject() {
        Frame f = expect(NegotiationRejectDecoder.TEMPLATE_ID);
        return new NegotiationRejectDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    EstablishmentAckDecoder establishmentAck() {
        Frame f = expect(EstablishmentAckDecoder.TEMPLATE_ID);
        return new EstablishmentAckDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    EstablishmentRejectDecoder establishmentReject() {
        Frame f = expect(EstablishmentRejectDecoder.TEMPLATE_ID);
        return new EstablishmentRejectDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    SequenceDecoder sequenceMessage() {
        Frame f = expect(SequenceDecoder.TEMPLATE_ID);
        return new SequenceDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    NotAppliedDecoder notApplied() {
        Frame f = expect(NotAppliedDecoder.TEMPLATE_ID);
        return new NotAppliedDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    RetransmissionDecoder retransmission() {
        Frame f = expect(RetransmissionDecoder.TEMPLATE_ID);
        return new RetransmissionDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    RestransmitRejectDecoder retransmitReject() {
        Frame f = expect(RestransmitRejectDecoder.TEMPLATE_ID);
        return new RestransmitRejectDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    TerminateDecoder terminateMessage() {
        Frame f = expect(TerminateDecoder.TEMPLATE_ID);
        return new TerminateDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    FinishedSendingDecoder finishedSendingMessage() {
        Frame f = expect(FinishedSendingDecoder.TEMPLATE_ID);
        return new FinishedSendingDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    /// An application frame the venue wrote.
    Frame application() {
        Frame f = next();
        if (f == null || f.schemaId() != FixpOutboundHeader.APPLICATION_SCHEMA_ID) {
            throw new AssertionError("expected an application message; got " + f);
        }
        return f;
    }

    /// A frame the venue wrote.
    ///
    /// @param schemaId its schema id
    /// @param templateId its template id
    /// @param blockLength its block length
    /// @param version its schema version
    /// @param buffer holds it
    /// @param offset where it starts (its SOFH)
    /// @param length its length
    record Frame(int schemaId, int templateId, int blockLength, int version, UnsafeBuffer buffer, int offset,
            int length) {

        int body() {
            return offset + Sofh.MIN_FRAME_LENGTH;
        }

        long seqNum() {
            return buffer.getLong(offset + FixpOutboundHeader.SEQ_NUM_OFFSET, ByteOrder.LITTLE_ENDIAN);
        }

        boolean possRetrans() {
            return buffer.getByte(offset + FixpOutboundHeader.POSS_RETRANS_OFFSET) == 1;
        }

        long refSeqNum() {
            return buffer.getLong(offset + UnsupportedMessageReject.REF_SEQ_NUM_OFFSET, ByteOrder.LITTLE_ENDIAN);
        }

        int refMsgType() {
            return buffer.getShort(offset + UnsupportedMessageReject.REF_MSG_TYPE_OFFSET, ByteOrder.LITTLE_ENDIAN);
        }
    }
}
