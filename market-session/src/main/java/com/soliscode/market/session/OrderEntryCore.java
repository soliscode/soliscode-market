/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;

/// The order-entry core both protocols share (Feature 042 design §4.1, tech design decision 7):
/// from a decoded request's view down to matching, the FIX path's own steps. Instrument resolution,
/// the shape, TIF, side and peg checks, the duplicate ClOrdID check, pre-trade validation with the
/// throttle's step 11 (Feature 027 RL-12), the order-to-trade record, the order context, the command
/// and its dispatch; a mass cancel's scan of the session's open orders and its report. A refusal goes
/// to the [RejectSink]. [ArtioMarketAcceptor#orderEntryCore] gives the FIX acceptor's, whose own FIX
/// messages reach the same steps.
///
/// The session must be registered ([OrderEntrySessions#register]) under the origin's session id: the
/// rate-limit state and participant id are the registration's.
///
/// Thread safety: every call on the order-entry library poller's thread, the order-context store's
/// only mutator.
public interface OrderEntryCore {

    /// T-0543 (ADR 056, section 2): the number of the client's message that the next requests come
    /// from. A matching shard's log entry carries it. A protocol's front sets it before it gives the
    /// core a request. The default drops it.
    ///
    /// @param sequence the client's sequence number, or 0 if the message has none
    default void clientSequence(final long sequence) {
    }

    /// What became of a throttled request's reject.
    enum ThrottledReject {
        /// The message type has none of these rejects.
        NONE,

        /// It was given to the sink. One given to the [RejectSink] knows itself whether it was stored.
        SENT,

        /// It is a mass cancel's report, and was not stored.
        NOT_STORED
    }

    /// A NewOrderSingle (FIX 35=D).
    ///
    /// @param request the request
    /// @param origin the session it came on
    /// @param rejects where its refusals go
    void newOrder(OeNewOrderView request, OrderEntryOrigin origin, RejectSink rejects);

    /// An OrderCancelRequest (FIX 35=F).
    ///
    /// @param request the request
    /// @param origin the session it came on
    /// @param rejects where its refusals go
    void cancel(OeCancelView request, OrderEntryOrigin origin, RejectSink rejects);

    /// An OrderCancelReplaceRequest (FIX 35=G).
    ///
    /// @param request the request
    /// @param origin the session it came on
    /// @param rejects where its refusals go
    void cancelReplace(OeCancelReplaceView request, OrderEntryOrigin origin, RejectSink rejects);

    /// An OrderMassCancelRequest (FIX 35=q): its report goes to the origin's sink, at once or, under
    /// `CONFIRMED` semantics (T-0041), once every cancel it dispatched is confirmed.
    ///
    /// @param request the request
    /// @param origin the session it came on
    /// @param rejects where an answer that is not a report goes; it knows itself whether it was stored
    /// @return `false` when the request's own immediate report was not stored, so that it must not be
    ///     accepted; `true` for every other outcome, one the throttle stops included
    boolean massCancel(OeMassCancelView request, OrderEntryOrigin origin, RejectSink rejects);

    /// The reject of a request the message-rate throttle stopped (Feature 027 RL-6, Feature 042
    /// THR-2), the one its FIX counterpart gets: an order reject for a new order, a cancel reject
    /// for a cancel or a replace (naming the order when the venue knows it), an
    /// OrderMassCancelReport rejected for a mass cancel, sent to the origin's sink.
    ///
    /// @param messageType the request's packed FIX `MsgType` (`D`, `F`, `G` or `q`)
    /// @param clOrdId the request's ClOrdID, or `null`
    /// @param origClOrdId the request's OrigClOrdID, or `null`
    /// @param massCancelRequestType the MassCancelRequestType a mass cancel's report has, whatever it
    ///     is; not used for another type
    /// @param origin the session it came on
    /// @param rejects where an order or cancel reject goes
    /// @param text the throttle's text
    /// @return what became of the reject
    ThrottledReject rejectThrottled(long messageType, @Nullable CharSequence clOrdId,
            @Nullable CharSequence origClOrdId, char massCancelRequestType, OrderEntryOrigin origin,
            RejectSink rejects, String text);
}
