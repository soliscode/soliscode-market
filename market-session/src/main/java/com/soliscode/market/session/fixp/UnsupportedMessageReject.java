package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderEncoder;

/// The acceptor's [FixpApplicationHandler] until T-0433 (Feature 042, T-0442): every application
/// message is answered with a BusinessMessageReject (template 13 of the application schema, design
/// §5.2), BusinessRejectReason 3 (unsupported message type, FIX 4.4's 380=3), RefSeqNum the
/// message's FIXP number and RefMsgType its template id, stored and sent as any venue message.
///
/// The layout is provisional, written by hand until T-0433 publishes `oe-sbe-v1.xml` and replaces
/// this handler with the generated codec: after the venue's header ([FixpOutboundHeader]),
/// `refSeqNum` (`uint64`), `refMsgType` (`uint16`), `businessRejectReason` (`uint8`),
/// `businessRejectRefID` (`char[20]`, empty), then `text` (`uint16` length and ASCII).
///
/// Thread safety: none; called on the acceptor's thread. It allocates nothing.
public final class UnsupportedMessageReject implements FixpApplicationHandler {

    /// The BusinessMessageReject's template id.
    public static final int TEMPLATE_ID = 13;

    /// The application schema's version.
    public static final int SCHEMA_VERSION = 1;

    /// FIX 4.4's BusinessRejectReason 3, unsupported message type.
    public static final int UNSUPPORTED_MESSAGE_TYPE = 3;

    /// Where `refSeqNum` is, from the frame's start.
    public static final int REF_SEQ_NUM_OFFSET = FixpOutboundHeader.MIN_LENGTH;

    /// Where `refMsgType` is.
    public static final int REF_MSG_TYPE_OFFSET = REF_SEQ_NUM_OFFSET + Long.BYTES;

    /// Where `businessRejectReason` is.
    public static final int REASON_OFFSET = REF_MSG_TYPE_OFFSET + Short.BYTES;

    /// Where `businessRejectRefID` is.
    public static final int REF_ID_OFFSET = REASON_OFFSET + 1;

    /// Where `text`'s length is.
    public static final int TEXT_OFFSET = REF_ID_OFFSET + 20;

    /// The text.
    public static final String TEXT = "Unsupported message type";

    private static final byte[] TEXT_BYTES = TEXT.getBytes(StandardCharsets.US_ASCII);
    private static final int BLOCK_LENGTH = TEXT_OFFSET - Sofh.HEADER_LENGTH - MessageHeaderEncoder.ENCODED_LENGTH;
    private static final int LENGTH = TEXT_OFFSET + Short.BYTES + TEXT_BYTES.length;

    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[LENGTH]);
    private final MessageHeaderEncoder header = new MessageHeaderEncoder();

    /// Creates the handler.
    public UnsupportedMessageReject() {
        Sofh.write(frame, 0, LENGTH);
        header.wrap(frame, Sofh.HEADER_LENGTH).blockLength(BLOCK_LENGTH).templateId(TEMPLATE_ID)
                .schemaId(FixpOutboundHeader.APPLICATION_SCHEMA_ID).version(SCHEMA_VERSION);
        frame.putShort(TEXT_OFFSET, (short) TEXT_BYTES.length, ByteOrder.LITTLE_ENDIAN);
        frame.putBytes(TEXT_OFFSET + Short.BYTES, TEXT_BYTES);
        frame.putByte(REASON_OFFSET, (byte) UNSUPPORTED_MESSAGE_TYPE);
    }

    @Override
    public void onMessage(final FixpSession session, final long seqNo, final int templateId,
            final DirectBuffer buffer, final int offset, final int length) {
        frame.putLong(REF_SEQ_NUM_OFFSET, seqNo, ByteOrder.LITTLE_ENDIAN);
        frame.putShort(REF_MSG_TYPE_OFFSET, (short) templateId, ByteOrder.LITTLE_ENDIAN);
        session.append(frame, 0, LENGTH, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
    }
}
