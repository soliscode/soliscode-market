package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
/// It is also the acceptor's [FixpThrottleReplies] until T-0433: a message the throttle rejects is
/// answered with the same BusinessMessageReject, BusinessRejectReason 4 (application not available,
/// as FIX's throttle rejects a type with no reject of its own), and the throttle's text, up to
/// [#MAX_TEXT_LENGTH] characters; the warning is logged.
///
/// Thread safety: none; called on the acceptor's thread. It allocates nothing per message.
public final class UnsupportedMessageReject implements FixpApplicationHandler, FixpThrottleReplies {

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

    /// FIX 4.4's BusinessRejectReason 4, application not available: the throttle's reject.
    public static final int APPLICATION_NOT_AVAILABLE = 4;

    /// The text.
    public static final String TEXT = "Unsupported message type";

    /// The longest throttle text written; a longer one is cut.
    public static final int MAX_TEXT_LENGTH = 256;

    private static final Logger LOG = LoggerFactory.getLogger(UnsupportedMessageReject.class);

    private static final byte[] TEXT_BYTES = TEXT.getBytes(StandardCharsets.US_ASCII);
    private static final int BLOCK_LENGTH = TEXT_OFFSET - Sofh.HEADER_LENGTH - MessageHeaderEncoder.ENCODED_LENGTH;
    private static final int LENGTH = TEXT_OFFSET + Short.BYTES + TEXT_BYTES.length;

    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[LENGTH]);
    private final UnsafeBuffer throttled = new UnsafeBuffer(new byte[TEXT_OFFSET + Short.BYTES + MAX_TEXT_LENGTH]);
    private final MessageHeaderEncoder header = new MessageHeaderEncoder();

    /// Creates the handler.
    public UnsupportedMessageReject() {
        Sofh.write(frame, 0, LENGTH);
        header.wrap(frame, Sofh.HEADER_LENGTH).blockLength(BLOCK_LENGTH).templateId(TEMPLATE_ID)
                .schemaId(FixpOutboundHeader.APPLICATION_SCHEMA_ID).version(SCHEMA_VERSION);
        frame.putShort(TEXT_OFFSET, (short) TEXT_BYTES.length, ByteOrder.LITTLE_ENDIAN);
        frame.putBytes(TEXT_OFFSET + Short.BYTES, TEXT_BYTES);
        frame.putByte(REASON_OFFSET, (byte) UNSUPPORTED_MESSAGE_TYPE);
        header.wrap(throttled, Sofh.HEADER_LENGTH).blockLength(BLOCK_LENGTH).templateId(TEMPLATE_ID)
                .schemaId(FixpOutboundHeader.APPLICATION_SCHEMA_ID).version(SCHEMA_VERSION);
        throttled.putByte(REASON_OFFSET, (byte) APPLICATION_NOT_AVAILABLE);
    }

    @Override
    public void onMessage(final FixpSession session, final long seqNo, final int templateId,
            final DirectBuffer buffer, final int offset, final int length) {
        frame.putLong(REF_SEQ_NUM_OFFSET, seqNo, ByteOrder.LITTLE_ENDIAN);
        frame.putShort(REF_MSG_TYPE_OFFSET, (short) templateId, ByteOrder.LITTLE_ENDIAN);
        if (session.append(frame, 0, LENGTH, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)
                == FixpSession.NOT_APPENDED) {
            // not stored, the connection ending: the message stays unaccepted, its resend taken
            session.refused(seqNo);
        }
    }

    @Override
    public boolean reject(final FixpSession session, final long seqNo, final int templateId, final String text) {
        int textLength = Math.min(text.length(), MAX_TEXT_LENGTH);
        for (int i = 0; i < textLength; i++) {
            char c = text.charAt(i);
            throttled.putByte(TEXT_OFFSET + Short.BYTES + i, (byte) (c < 0x80 ? c : '?'));
        }
        int length = TEXT_OFFSET + Short.BYTES + textLength;
        Sofh.write(throttled, 0, length);
        throttled.putShort(TEXT_OFFSET, (short) textLength, ByteOrder.LITTLE_ENDIAN);
        throttled.putLong(REF_SEQ_NUM_OFFSET, seqNo, ByteOrder.LITTLE_ENDIAN);
        throttled.putShort(REF_MSG_TYPE_OFFSET, (short) templateId, ByteOrder.LITTLE_ENDIAN);
        return session.append(throttled, 0, length, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)
                != FixpSession.NOT_APPENDED;
    }

    @Override
    public void warn(final FixpSession session, final String text) {
        LOG.warn("FIXP {}: rate-limit warning, not sent (the binary schema has no message for it): {}",
                session.compId(), text);
    }
}
