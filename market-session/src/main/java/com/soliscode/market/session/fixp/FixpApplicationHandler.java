package com.soliscode.market.session.fixp;

import org.agrona.DirectBuffer;

/// Takes each client application message an established connection accepts (Feature 042 design
/// §3.3): one numbered above the session's highest accepted, on the application schema. A
/// duplicate (at or below the highest accepted) never reaches it.
///
/// Until T-0433 the acceptor's handler is [UnsupportedMessageReject], which answers every message
/// with a BusinessMessageReject. T-0433 decodes the messages into the order-entry views and calls
/// the shared core; T-0443 puts the throttle in front.
///
/// Thread safety: called on the acceptor's thread.
@FunctionalInterface
public interface FixpApplicationHandler {

    /// An application message was accepted. The frame is valid only during the call.
    ///
    /// @param session the configured session
    /// @param seqNo the message's FIXP number
    /// @param templateId its template id
    /// @param buffer holds the frame
    /// @param offset where the frame (its SOFH) starts
    /// @param length the frame's length
    void onMessage(FixpSession session, long seqNo, int templateId, DirectBuffer buffer, int offset, int length);
}
