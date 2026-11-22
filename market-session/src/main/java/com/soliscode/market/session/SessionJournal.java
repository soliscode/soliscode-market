/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.DirectBuffer;

import uk.co.real_logic.artio.session.Session;

/// T-0269 (ADR 043) — what an active order-entry session process records for its spare, as it
/// happens: the messages it sends on its order-entry sessions, the changes to its order contexts,
/// and how far it has reported the matching cluster's output streams. The spare follows the record
/// and takes the sessions over from it when the active's host is lost.
///
/// The record is asynchronous: nothing here waits for the spare. Each call must return quickly
/// and allocate nothing; an implementation copies what it is given before returning.
///
/// Thread safety: implementations are called from every thread that sends or changes an order
/// context.
public interface SessionJournal {

    /// Records nothing: a session process without a spare.
    SessionJournal NONE = new SessionJournal() {
        @Override
        public boolean covers(final Session session) {
            return false;
        }

        @Override
        public void onSent(final Session session, final DirectBuffer buffer, final int offset, final int length,
                final int seqNum, final long messageType) {
            // nothing recorded
        }

        @Override
        public void onPut(final MutableOrderContext ctx) {
            // nothing recorded
        }

        @Override
        public void onRemove(final long orderId) {
            // nothing recorded
        }

        @Override
        public void onClOrdId(final long orderId, final String clOrdId) {
            // nothing recorded
        }

        @Override
        public void onReplaced(final MutableOrderContext ctx) {
            // nothing recorded
        }

        @Override
        public void onRouted(final long streamEventId) {
            // nothing recorded
        }

        @Override
        public void onRequest(final long orderId, final MutableOrderContext.PendingRequest request) {
            // nothing recorded
        }

        @Override
        public void onRequestEnded(final long orderId, final String requestClOrdId, final boolean refused) {
            // nothing recorded
        }
    };

    /// Whether messages sent on a session are recorded: the order-entry sessions are, others
    /// (drop copy) are not.
    ///
    /// @param session the session
    /// @return whether [#onSent] records its messages
    boolean covers(Session session);

    /// A message was sent on a covered session.
    ///
    /// @param session the session
    /// @param buffer the message as sent, framed
    /// @param offset where it starts
    /// @param length its length
    /// @param seqNum its sequence number
    /// @param messageType Artio packed message type
    void onSent(Session session, DirectBuffer buffer, int offset, int length, int seqNum, long messageType);

    /// An order context was stored.
    ///
    /// @param ctx the context
    void onPut(MutableOrderContext ctx);

    /// An order context was removed.
    ///
    /// @param orderId the order
    void onRemove(long orderId);

    /// An order answers to a new `ClOrdID` (a replace accepted, or a refused one undone).
    ///
    /// @param orderId the order
    /// @param clOrdId the `ClOrdID`
    void onClOrdId(long orderId, String clOrdId);

    /// T-0286: a replace of an order was confirmed, and its context took the replacement's terms
    /// ([MutableOrderContext#terms()]). The spare gives its copy the same terms; its fill state is
    /// unchanged.
    ///
    /// @param ctx the context
    void onReplaced(MutableOrderContext ctx);

    /// The session layer has reported an event of the matching cluster's output streams, and
    /// every one before it.
    ///
    /// @param streamEventId the event's [com.soliscode.market.api.MatchingEvent#streamEventId]
    void onRouted(long streamEventId);

    /// T-0378: a cancel or cancel/replace request was accepted for an order and is being
    /// forwarded. Recorded before the request's rename ([#onClOrdId]).
    ///
    /// @param orderId the order
    /// @param request the request
    void onRequest(long orderId, MutableOrderContext.PendingRequest request);

    /// T-0378: an order's request, named by its `ClOrdID`, was resolved (confirmed, refused, or
    /// never forwarded).
    ///
    /// @param orderId the order
    /// @param requestClOrdId the request's `ClOrdID`
    /// @param refused whether the request was undone (refused, or its dispatch failed)
    void onRequestEnded(long orderId, String requestClOrdId, boolean refused);
}
