/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.DirectBuffer;

/// Takes each client application message an established connection accepts (Feature 042 design
/// §3.3): one numbered above the session's highest accepted, on the application schema. A
/// duplicate (at or below the highest accepted) never reaches it.
///
/// The acceptor's handler is [FixpOrderEntry], which puts the throttle in front of the request
/// handler, itself a `FixpApplicationHandler`: until T-0433 [UnsupportedMessageReject], which
/// answers every message with a BusinessMessageReject; T-0433 decodes the messages into the
/// order-entry views and calls the shared core. A message the throttle queues returns from
/// [#onMessage] unapplied ([FixpSession#queued]) and reaches the request handler once released.
///
/// The request handler runs the throttle's step 11 (the token check, Feature 027 RL-12) as the FIX
/// translator does, with the session's rate-limit state, which the registration puts under the
/// session's venue-internal id ([com.soliscode.market.session.OrderEntrySessions.Registration]):
/// [FixpOrderEntry] gates arrivals behind a queue and acts on step 11's outcome; it does not weigh
/// a message itself. A reject the handler could not store (the store failed, ending the
/// connection) is marked with [FixpSession#refused], so the message is not accepted.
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
