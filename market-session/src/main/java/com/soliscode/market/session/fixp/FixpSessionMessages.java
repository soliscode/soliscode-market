/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentAckEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentRejectEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedReceivingEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedSendingEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationRejectEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationResponseEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NotAppliedEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RestransmitRejectEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmissionEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmitRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.SequenceEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminateEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminationCode;

/// Writes the venue's FIXP session messages (Feature 042 design §3), each a whole frame: the SOFH,
/// the SBE message header and the body, from the published session schema. Each method returns the
/// frame's length.
///
/// A session id is a UUID's 16 bytes in network order: its high 64 bits, then its low 64 bits, both
/// big-endian ([#sessionIdHigh], [#sessionIdLow] read one).
///
/// Thread safety: none; one per connection, used on the acceptor's thread. Writing allocates
/// nothing (the reasons are ASCII).
final class FixpSessionMessages {

    /// The longest session message the venue writes, reasons included.
    static final int MAX_LENGTH = 256;

    private static final int BODY = Sofh.HEADER_LENGTH;

    private final MessageHeaderEncoder header = new MessageHeaderEncoder();
    private final NegotiationResponseEncoder negotiationResponse = new NegotiationResponseEncoder();
    private final NegotiationRejectEncoder negotiationReject = new NegotiationRejectEncoder();
    private final EstablishmentAckEncoder establishmentAck = new EstablishmentAckEncoder();
    private final EstablishmentRejectEncoder establishmentReject = new EstablishmentRejectEncoder();
    private final SequenceEncoder sequence = new SequenceEncoder();
    private final NotAppliedEncoder notApplied = new NotAppliedEncoder();
    private final RetransmissionEncoder retransmission = new RetransmissionEncoder();
    private final RestransmitRejectEncoder retransmitReject = new RestransmitRejectEncoder();
    private final TerminateEncoder terminate = new TerminateEncoder();
    private final FinishedSendingEncoder finishedSending = new FinishedSendingEncoder();
    private final FinishedReceivingEncoder finishedReceiving = new FinishedReceivingEncoder();

    /// Reads a session id's high 64 bits.
    ///
    /// @param buffer the message
    /// @param offset where the id starts
    /// @return the bits
    static long sessionIdHigh(final DirectBuffer buffer, final int offset) {
        return buffer.getLong(offset, ByteOrder.BIG_ENDIAN);
    }

    /// Reads a session id's low 64 bits.
    ///
    /// @param buffer the message
    /// @param offset where the id starts
    /// @return the bits
    static long sessionIdLow(final DirectBuffer buffer, final int offset) {
        return buffer.getLong(offset + Long.BYTES, ByteOrder.BIG_ENDIAN);
    }

    private static void putSessionId(final MutableDirectBuffer buffer, final int offset, final long high,
            final long low) {
        buffer.putLong(offset, high, ByteOrder.BIG_ENDIAN);
        buffer.putLong(offset + Long.BYTES, low, ByteOrder.BIG_ENDIAN);
    }

    private static int frame(final MutableDirectBuffer buffer, final int offset, final int encodedLength) {
        int length = BODY + MessageHeaderEncoder.ENCODED_LENGTH + encodedLength;
        Sofh.write(buffer, offset, length);
        return length;
    }

    int negotiationResponse(final MutableDirectBuffer buffer, final int offset, final long high, final long low,
            final long requestTimestamp) {
        negotiationResponse.wrapAndApplyHeader(buffer, offset + BODY, header);
        putSessionId(buffer, negotiationResponse.offset() + NegotiationResponseEncoder.sessionIdEncodingOffset(),
                high, low);
        negotiationResponse.requestTimestamp(requestTimestamp).serverFlow(FlowType.Recoverable)
                .putCredentials(buffer, 0, 0);
        return frame(buffer, offset, negotiationResponse.encodedLength());
    }

    int negotiationReject(final MutableDirectBuffer buffer, final int offset, final long high, final long low,
            final long requestTimestamp, final NegotiationRejectCode code, final String reason) {
        negotiationReject.wrapAndApplyHeader(buffer, offset + BODY, header);
        putSessionId(buffer, negotiationReject.offset() + NegotiationRejectEncoder.sessionIdEncodingOffset(),
                high, low);
        negotiationReject.requestTimestamp(requestTimestamp).code(code).reason(reason);
        return frame(buffer, offset, negotiationReject.encodedLength());
    }

    int establishmentAck(final MutableDirectBuffer buffer, final int offset, final long high, final long low,
            final long requestTimestamp, final long keepaliveMillis, final long nextSeqNo) {
        establishmentAck.wrapAndApplyHeader(buffer, offset + BODY, header);
        putSessionId(buffer, establishmentAck.offset() + EstablishmentAckEncoder.sessionIdEncodingOffset(),
                high, low);
        establishmentAck.requestTimestamp(requestTimestamp).keepaliveInterval(keepaliveMillis).nextSeqNo(nextSeqNo);
        return frame(buffer, offset, establishmentAck.encodedLength());
    }

    int establishmentReject(final MutableDirectBuffer buffer, final int offset, final long high, final long low,
            final long requestTimestamp, final EstablishmentRejectCode code, final String reason) {
        establishmentReject.wrapAndApplyHeader(buffer, offset + BODY, header);
        putSessionId(buffer, establishmentReject.offset() + EstablishmentRejectEncoder.sessionIdEncodingOffset(),
                high, low);
        establishmentReject.requestTimestamp(requestTimestamp).code(code).reason(reason);
        return frame(buffer, offset, establishmentReject.encodedLength());
    }

    int sequence(final MutableDirectBuffer buffer, final int offset, final long nextSeqNo) {
        sequence.wrapAndApplyHeader(buffer, offset + BODY, header).nextSeqNo(nextSeqNo);
        return frame(buffer, offset, sequence.encodedLength());
    }

    int notApplied(final MutableDirectBuffer buffer, final int offset, final long fromSeqNo, final long count) {
        notApplied.wrapAndApplyHeader(buffer, offset + BODY, header).fromSeqNo(fromSeqNo).count(count);
        return frame(buffer, offset, notApplied.encodedLength());
    }

    int retransmission(final MutableDirectBuffer buffer, final int offset, final long high, final long low,
            final long requestTimestamp, final long nextSeqNo, final long count) {
        retransmission.wrapAndApplyHeader(buffer, offset + BODY, header);
        putSessionId(buffer, retransmission.offset() + RetransmissionEncoder.sessionIdEncodingOffset(), high, low);
        retransmission.requestTimestamp(requestTimestamp).nextSeqNo(nextSeqNo).count(count);
        return frame(buffer, offset, retransmission.encodedLength());
    }

    int retransmitReject(final MutableDirectBuffer buffer, final int offset, final long high, final long low,
            final long requestTimestamp, final RetransmitRejectCode code, final String reason) {
        retransmitReject.wrapAndApplyHeader(buffer, offset + BODY, header);
        putSessionId(buffer, retransmitReject.offset() + RestransmitRejectEncoder.sessionIdEncodingOffset(),
                high, low);
        retransmitReject.requestTimestamp(requestTimestamp).code(code).reason(reason);
        return frame(buffer, offset, retransmitReject.encodedLength());
    }

    int terminate(final MutableDirectBuffer buffer, final int offset, final long high, final long low,
            final TerminationCode code, final String reason) {
        terminate.wrapAndApplyHeader(buffer, offset + BODY, header);
        putSessionId(buffer, terminate.offset() + TerminateEncoder.sessionIdEncodingOffset(), high, low);
        terminate.code(code).reason(reason);
        return frame(buffer, offset, terminate.encodedLength());
    }

    int finishedSending(final MutableDirectBuffer buffer, final int offset, final long high, final long low,
            final long lastSeqNo) {
        finishedSending.wrapAndApplyHeader(buffer, offset + BODY, header);
        putSessionId(buffer, finishedSending.offset() + FinishedSendingEncoder.sessionIdEncodingOffset(), high, low);
        finishedSending.lastSeqNo(lastSeqNo);
        return frame(buffer, offset, finishedSending.encodedLength());
    }

    int finishedReceiving(final MutableDirectBuffer buffer, final int offset, final long high, final long low) {
        finishedReceiving.wrapAndApplyHeader(buffer, offset + BODY, header);
        putSessionId(buffer, finishedReceiving.offset() + FinishedReceivingEncoder.sessionIdEncodingOffset(),
                high, low);
        return frame(buffer, offset, finishedReceiving.encodedLength());
    }
}
