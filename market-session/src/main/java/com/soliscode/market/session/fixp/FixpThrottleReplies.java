/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.DirectBuffer;

/// The replies the session's gates send on a FIXP session before a message reaches the request
/// handler: the message-rate throttle's (Feature 042 Rule THR-2) and the venue feature catalog's
/// (Feature 034, as FIX's gate refuses a MsgType the catalog does not enable).
///
/// [FixpOrderRequests] sends the reject the message's FIX counterpart gets (T-0433, the user's
/// decision of 2026-11-18): an ExecutionReport rejected for a new order, an OrderCancelReject for a
/// cancel or a replace, an OrderMassCancelReport rejected for a mass cancel, each referring to the
/// request by its ClOrdID as FIX's do; a BusinessMessageReject (the catalog's) by its FIXP number.
///
/// Thread safety: called on the acceptor's thread, which runs the throttle.
public interface FixpThrottleReplies {

    /// Rejects a message the throttle stopped (Rule RL-6), at its arrival or from its queue. A
    /// reject that is not stored (the store failed, which ends the connection) leaves the message
    /// not accepted, so that its resend is taken (design §3.3, §9).
    ///
    /// @param session the configured session
    /// @param seqNo the message's FIXP number
    /// @param templateId its template id
    /// @param buffer holds the message's frame, valid only during the call
    /// @param offset where the frame (its SOFH) starts
    /// @param length the frame's length
    /// @param text the throttle's text
    /// @return whether the reject was stored
    boolean reject(FixpSession session, long seqNo, int templateId, DirectBuffer buffer, int offset, int length,
            String text);

    /// Refuses a message of a type the venue's feature catalog does not enable: a BusinessMessageReject
    /// (BusinessRejectReason 3) with the catalog's text, as FIX refuses it, before the throttle counts it.
    ///
    /// @param session the configured session
    /// @param seqNo the message's FIXP number
    /// @param templateId its template id
    /// @param text the catalog's text
    /// @return whether the reject was stored
    boolean unsupported(FixpSession session, long seqNo, int templateId, String text);

    /// The throttle's rate-limit warning (Rule RL-8). The binary schema has no message for it yet
    /// (FIX sends a TradingSessionStatus), so it is logged until T-0445 carries it over SBE.
    ///
    /// @param session the configured session
    /// @param text the warning's text
    void warn(FixpSession session, String text);
}
