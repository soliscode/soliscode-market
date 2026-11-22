/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.fixp.sbe.oe.generated.BusinessMessageRejectEncoder;

/// The BusinessMessageReject (template 13 of the application schema, design §5.2) of an application
/// message the venue does not take: BusinessRejectReason 3 (unsupported message type, FIX 4.4's 380=3),
/// RefSeqNum the message's FIXP number and RefMsgType its template id, stored and sent as any venue
/// message (Feature 042 Rule APP-5).
///
/// As a [FixpApplicationHandler] it answers every message so, with the text `Unsupported message
/// type`: [FixpOrderRequests] gives it a template that is not a request. [#reject] answers one the
/// venue's feature catalog does not enable with the catalog's text, as FIX's gate answers its 35=j.
///
/// The layout (T-0442's, published by T-0433 as `oe-sbe-v1.xml`): after the venue's header
/// ([FixpOutboundHeader]), `refSeqNum` (`uint64`), `refMsgType` (`uint16`), `businessRejectReason`
/// (`uint8`), `businessRejectRefId` (`char[20]`, empty), then `text` (`uint16` length and ASCII).
///
/// Thread safety: none; called on the acceptor's thread. It allocates nothing per message.
public final class UnsupportedMessageReject implements FixpApplicationHandler {

    /// The BusinessMessageReject's template id.
    public static final int TEMPLATE_ID = BusinessMessageRejectEncoder.TEMPLATE_ID;

    /// The application schema's version.
    public static final int SCHEMA_VERSION = BusinessMessageRejectEncoder.SCHEMA_VERSION;

    /// FIX 4.4's BusinessRejectReason 3, unsupported message type.
    public static final int UNSUPPORTED_MESSAGE_TYPE = 3;

    /// Where `refSeqNum` is, from the frame's start.
    public static final int REF_SEQ_NUM_OFFSET = block(BusinessMessageRejectEncoder.refSeqNumEncodingOffset());

    /// Where `refMsgType` is.
    public static final int REF_MSG_TYPE_OFFSET = block(BusinessMessageRejectEncoder.refMsgTypeEncodingOffset());

    /// Where `businessRejectReason` is.
    public static final int REASON_OFFSET = block(BusinessMessageRejectEncoder.businessRejectReasonEncodingOffset());

    /// Where `businessRejectRefID` is.
    public static final int REF_ID_OFFSET = block(BusinessMessageRejectEncoder.businessRejectRefIdEncodingOffset());

    /// Where `text`'s length is.
    public static final int TEXT_OFFSET = block(BusinessMessageRejectEncoder.BLOCK_LENGTH);

    /// The text.
    public static final String TEXT = "Unsupported message type";

    private final SbeReportEncoder encoder = new SbeReportEncoder();
    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);

    /// Creates the handler.
    public UnsupportedMessageReject() {
    }

    private static int block(final int offset) {
        return FixpOutboundHeader.SEQ_NUM_OFFSET + offset;
    }

    @Override
    public void onMessage(final FixpSession session, final long seqNo, final int templateId,
            final DirectBuffer buffer, final int offset, final int length) {
        if (!reject(session, seqNo, templateId, TEXT)) {
            // not stored, the connection ending: the message stays unaccepted, its resend taken
            session.refused(seqNo);
        }
    }

    /// Answers a message the venue does not take.
    ///
    /// @param session the configured session
    /// @param seqNo the message's FIXP number
    /// @param templateId its template id
    /// @param text why
    /// @return whether the reject was stored
    public boolean reject(final FixpSession session, final long seqNo, final int templateId, final CharSequence text) {
        int length = encoder.businessReject(seqNo, templateId, UNSUPPORTED_MESSAGE_TYPE, "", text, frame, 0);
        return session.append(frame, 0, length, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)
                != FixpSession.NOT_APPENDED;
    }
}
