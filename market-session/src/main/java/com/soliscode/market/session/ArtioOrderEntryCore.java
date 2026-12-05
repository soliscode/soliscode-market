/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.session.fixoe.MutableOeMassCancelReportView;

/// The FIX acceptor's [OrderEntryCore] (Feature 042, T-0433): the translator's view entries, the
/// acceptor's dispatch, and the mass cancels' flow ([MassCancelFlow]). The acceptor's FIX messages
/// reach the same translator steps, dispatch and flow.
///
/// Thread safety: the order-entry library poller's thread, but for [#recordMassCancelConfirmation]
/// (the outbound poller's) and the `CONFIRMED` timeout (its scheduler's), which [MassCancelFlow] lets
/// meet safely.
final class ArtioOrderEntryCore implements OrderEntryCore {

    /// The mass cancel report's `MassCancelRejectReason` for a throttled request: 99, other.
    static final String THROTTLED_MASS_CANCEL_REJECT_REASON = "99";

    private static final long MSG_TYPE_NEW_ORDER_SINGLE = 'D';
    private static final long MSG_TYPE_ORDER_CANCEL_REQUEST = 'F';
    private static final long MSG_TYPE_ORDER_CANCEL_REPLACE = 'G';
    private static final long MSG_TYPE_ORDER_MASS_CANCEL = 'q';
    private static final long ORDER_COUNTER_MASK = 0x0000_FFFF_FFFF_FFFFL;

    /// The acceptor's dispatch to matching, which rolls back and rejects a command matching cannot
    /// take.
    @FunctionalInterface
    interface Dispatch {

        /// Dispatches a command.
        ///
        /// @param cmd the command, or `null` for none
        /// @param rejects where a reject goes, or `null` for a derived command
        /// @return whether every target shard accepted it
        boolean dispatch(@Nullable MatchingCommand cmd, @Nullable RejectSink rejects);
    }

    private final MassActionReportIds reportIds = new MassActionReportIds();
    private final ArtioFixTranslator translator;
    private final OrderContextStore orderContextStore;
    private final OrderIdSource orderIdSource;
    private volatile SessionIds sessionIds;
    private final Map<Integer, SessionRateLimitContext> rateLimitContexts;
    private final @Nullable ArtioThrottle throttle;
    private final Dispatch dispatch;
    private final LongSupplier venueMillis;

    private final MassCancelFlow massCancels;

    /// Where a deferred mass cancel report goes, resolved when it is sent (Feature 042, T-0433).
    @FunctionalInterface
    interface RequesterSinks {

        /// Returns the requester's sink now.
        ///
        /// @param sessionId the session id it asked under
        /// @param asked the sink it asked through
        /// @return the sink, or `null` when the report goes nowhere
        @Nullable OrderEntrySink at(int sessionId, OrderEntrySink asked);
    }

    /// Creates the core.
    ///
    /// @param translatorArg the translator
    /// @param orderContextStoreArg the order-context store
    /// @param orderIdSourceArg the order-id source
    /// @param rateLimitContextsArg the acceptor's rate-limit state per session id
    /// @param throttleArg the throttle, or `null`
    /// @param dispatchArg the acceptor's dispatch
    /// @param venueMillisArg the venue clock's time
    /// @param requesterSinksArg the requester's sink at the time a deferred report is sent
    /// @param massCancelSemanticsArg total-affected semantics for mass-cancel confirmation
    /// @param massCancelConfirmationTimeoutSecondsArg the mass-cancel confirmation timeout, in seconds
    /// @param massCancelTimeoutExecutorArg the scheduler for that timeout, or `null`
    ArtioOrderEntryCore(final ArtioFixTranslator translatorArg, final OrderContextStore orderContextStoreArg,
            final OrderIdSource orderIdSourceArg, final Map<Integer, SessionRateLimitContext> rateLimitContextsArg,
            final @Nullable ArtioThrottle throttleArg, final Dispatch dispatchArg, final LongSupplier venueMillisArg,
            final RequesterSinks requesterSinksArg,
            final MassCancelTotalAffectedSemantics massCancelSemanticsArg,
            final int massCancelConfirmationTimeoutSecondsArg,
            final @Nullable ScheduledExecutorService massCancelTimeoutExecutorArg) {
        this.translator = translatorArg;
        this.orderContextStore = orderContextStoreArg;
        this.orderIdSource = orderIdSourceArg;
        this.sessionIds = SessionIds.SINGLE;
        this.rateLimitContexts = rateLimitContextsArg;
        this.throttle = throttleArg;
        this.dispatch = dispatchArg;
        this.venueMillis = venueMillisArg;
        this.massCancels = new MassCancelFlow(reportIds, translatorArg, orderContextStoreArg, dispatchArg,
                venueMillisArg, requesterSinksArg, massCancelSemanticsArg, massCancelConfirmationTimeoutSecondsArg,
                massCancelTimeoutExecutorArg);
    }

    /// T-0129 slice 4c2c, T-0522 (ADR 057, section 3): a new order's id. Outside a matching
    /// cluster it encodes its session in the upper 16 bits, from which the outbound poller recovers
    /// the session; on a cluster it encodes the gateway's producer, and events carry the session.
    ///
    /// @param sessionId the venue-internal session id
    /// @return the next order id of that session
    long nextOrderId(final int sessionId) {
        return sessionIds.orderId(sessionId, orderIdSource.next() & ORDER_COUNTER_MASK);
    }

    /// T-0522: sets how sessions and order ids are numbered (outside a cluster until set). Called
    /// once by the wiring, before the first order.
    ///
    /// @param sessionIdsArg the layout
    void sessionIds(final SessionIds sessionIdsArg) {
        this.sessionIds = sessionIdsArg;
    }

    @Override
    public void clientSequence(final long sequence) {
        translator.blocks().clientSequence(sequence);
    }

    @Override
    public void newOrder(final OeNewOrderView request, final OrderEntryOrigin origin, final RejectSink rejects) {
        int sessionId = origin.sessionId();
        MatchingCommand cmd = translator.newOrder(request, sessionId, nextOrderId(sessionId), origin.firmId(),
                origin.participantCompId(), /* restingOrderCount */ 0, rateLimitContexts.get(sessionId), rejects);
        dispatch.dispatch(cmd, rejects);
    }

    @Override
    public void cancel(final OeCancelView request, final OrderEntryOrigin origin, final RejectSink rejects) {
        int sessionId = origin.sessionId();
        dispatch.dispatch(translator.cancel(request, sessionId, origin.participantCompId(),
                rateLimitContexts.get(sessionId), rejects), rejects);
    }

    @Override
    public void cancelReplace(final OeCancelReplaceView request, final OrderEntryOrigin origin,
            final RejectSink rejects) {
        int sessionId = origin.sessionId();
        MatchingCommand cmd = translator.cancelReplace(request, sessionId, origin.firmId(),
                origin.participantCompId(), /* restingOrderCount */ 0, rateLimitContexts.get(sessionId), rejects);
        dispatch.dispatch(cmd, rejects);
    }

    @Override
    public boolean massCancel(final OeMassCancelView request, final OrderEntryOrigin origin,
            final RejectSink rejects) {
        return massCancel(translator.massCancel(request), origin, rejects);
    }

    @Override
    public ThrottledReject rejectThrottled(final long messageType, final @Nullable CharSequence clOrdId,
            final @Nullable CharSequence origClOrdId, final char massCancelRequestType, final OrderEntryOrigin origin,
            final RejectSink rejects, final String text) {
        if (messageType == MSG_TYPE_NEW_ORDER_SINGLE) {
            rejects.rejectOrderWithReason(nextOrderId(origin.sessionId()), 0, text);
        } else if (messageType == MSG_TYPE_ORDER_CANCEL_REQUEST || messageType == MSG_TYPE_ORDER_CANCEL_REPLACE) {
            // the participant's order the request names, when known, so the reject carries its id and status
            long orderId = origClOrdId != null ? orderContextStore.getOrderIdByClOrdId(origClOrdId.toString(),
                    origin.sessionId(), origin.participantCompId()) : -1L;
            rejects.rejectCancel(OeCodes.CXL_REJ_OTHER, orderId >= 0 ? orderContextStore.get(orderId) : null, text);
        } else if (messageType == MSG_TYPE_ORDER_MASS_CANCEL) {
            MutableOeMassCancelReportView report = new MutableOeMassCancelReportView().rejected(clOrdId,
                    massCancelRequestType, THROTTLED_MASS_CANCEL_REJECT_REASON, text, venueMillis.getAsLong())
                    .massActionReportId(reportIds.next());
            return origin.sink().massCancelReport(report, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)
                    == OrderEntrySink.NOT_STORED ? ThrottledReject.NOT_STORED : ThrottledReject.SENT;
        } else {
            return ThrottledReject.NONE;
        }
        return ThrottledReject.SENT;
    }

    /// Runs a translated mass cancel ([MassCancelFlow]), once the throttle's step 11 has let it through.
    ///
    /// @param descriptor the translated request
    /// @param origin the session it came on
    /// @param rejects where an answer that is not a report goes
    /// @return `false` when the request's own immediate report was not stored
    boolean massCancel(final MassCancelRequestDescriptor descriptor,
            final OrderEntryOrigin origin, final RejectSink rejects) {
        // T-0375 (Feature 027 Rule RL-1): step 11 for a mass cancel; its outcome is the throttle's to act on.
        if (throttle != null && throttle.step11(throttle.entry(origin.sessionId()), "q")) {
            return true;
        }
        return massCancels.run(descriptor, origin, rejects);
    }

    /// Returns what `TotalAffectedOrders` counts.
    ///
    /// @return the semantics
    MassCancelTotalAffectedSemantics massCancelSemantics() {
        return massCancels.semantics();
    }

    /// Sets the answer to a mass cancel that names no instrument the venue knows.
    ///
    /// @param answer the answer
    void massCancelUnknownInstrument(final MassCancelUnknownInstrument answer) {
        massCancels.unknownInstrument(answer);
    }

    /// T-0041: records that one of a `CONFIRMED` mass cancel's orders is cancelled
    /// ([MassCancelFlow#confirmed]).
    ///
    /// @param orderId the cancelled order
    void recordMassCancelConfirmation(final long orderId) {
        massCancels.confirmed(orderId);
    }
}
