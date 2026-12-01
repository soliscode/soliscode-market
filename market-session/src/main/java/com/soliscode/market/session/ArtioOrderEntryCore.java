/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.session.fixoe.MutableOeMassCancelReportView;

/// The FIX acceptor's [OrderEntryCore] (Feature 042, T-0433): the translator's view entries, the
/// acceptor's dispatch, and the mass-cancel flow, moved here from [ArtioMarketAcceptor] unchanged
/// (T-0041's `DISPATCHED` and `CONFIRMED` semantics, the report through the requester's
/// [OrderEntrySink]). The acceptor's FIX messages reach the same translator steps and dispatch, and
/// its mass cancels this flow.
///
/// Thread safety: the order-entry library poller's thread, but for [#recordMassCancelConfirmation]
/// (the outbound poller's) and the `CONFIRMED` timeout (its scheduler's), which meet in the pending
/// registry and its exactly-once guard.
final class ArtioOrderEntryCore implements OrderEntryCore {

    /// The mass cancel report's `MassCancelRejectReason` for a throttled request: 99, other.
    static final String THROTTLED_MASS_CANCEL_REJECT_REASON = "99";

    // The acceptor logs these.
    private static final Logger LOG = LoggerFactory.getLogger(ArtioMarketAcceptor.class);

    private static final long MSG_TYPE_NEW_ORDER_SINGLE = 'D';
    private static final long MSG_TYPE_ORDER_CANCEL_REQUEST = 'F';
    private static final long MSG_TYPE_ORDER_CANCEL_REPLACE = 'G';
    private static final long MSG_TYPE_ORDER_MASS_CANCEL = 'q';
    private static final int BUSINESS_REJECT_OTHER = 0;
    private static final int BUSINESS_REJECT_FIELD_MISSING = 5;
    private static final String MASS_CANCEL_REJECT_NOT_SUPPORTED = "0";
    private static final String MASS_CANCEL_REJECT_OTHER = "99";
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
    private final Map<Integer, SessionRateLimitContext> rateLimitContexts;
    private final @Nullable ArtioThrottle throttle;
    private final Dispatch dispatch;
    private final LongSupplier venueMillis;
    private final RequesterSinks requesterSinks;

    // --- T-0041 mass-cancel TotalAffectedOrders semantics ---
    private final MassCancelTotalAffectedSemantics massCancelSemantics;
    private final int massCancelConfirmationTimeoutSeconds;
    private final @Nullable ScheduledExecutorService massCancelTimeoutExecutor;
    /// In-flight `CONFIRMED` mass-cancels awaiting per-order ER=4
    /// confirmations. Registered on the inbound (library) thread,
    /// drained from the outbound poller thread + timeout scheduler.
    private final PendingMassCancelRegistry pendingMassCancelRegistry = new PendingMassCancelRegistry();
    /// ClOrdID of an in-flight mass-cancel → the requester: its intSessionId and the sink it asked
    /// through, so the deferred 35=r can resolve its session at emit time (the shared registry does
    /// not carry the session).
    private final ConcurrentHashMap<String, Requester> massCancelRequesters = new ConcurrentHashMap<>();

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

    /// A pending mass cancel's requester.
    private record Requester(int sessionId, OrderEntrySink sink) {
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
        this.rateLimitContexts = rateLimitContextsArg;
        this.throttle = throttleArg;
        this.dispatch = dispatchArg;
        this.venueMillis = venueMillisArg;
        this.requesterSinks = requesterSinksArg;
        this.massCancelSemantics = massCancelSemanticsArg;
        this.massCancelConfirmationTimeoutSeconds = massCancelConfirmationTimeoutSecondsArg;
        this.massCancelTimeoutExecutor = massCancelTimeoutExecutorArg;
    }

    /// T-0129 slice 4c2c — a new order's id encodes its session id in the upper 16 bits, so that the
    /// outbound poller recovers the session from the event (`(int) (orderId >>> 48)`).
    ///
    /// @param sessionId the venue-internal session id
    /// @return the next order id of that session
    long nextOrderId(final int sessionId) {
        return ((long) sessionId << 48) | (orderIdSource.next() & ORDER_COUNTER_MASK);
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
    public void massCancel(final OeMassCancelView request, final OrderEntryOrigin origin, final RejectSink rejects) {
        ArtioFixTranslator.MassCancelRequestDescriptor descriptor = translator.massCancel(request, rejects);
        if (descriptor != null) {
            massCancel(descriptor, origin, rejects);
        }
    }

    @Override
    public boolean rejectThrottled(final long messageType, final @Nullable CharSequence clOrdId,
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
                    massCancelRequestType != 0 ? massCancelRequestType : '7', THROTTLED_MASS_CANCEL_REJECT_REASON, text,
                    venueMillis.getAsLong()).massActionReportId(reportIds.next());
            origin.sink().massCancelReport(report, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        } else {
            return false;
        }
        return true;
    }

    /// T-0129 slice 4c1 — Dispatches an `OrderMassCancelRequest (35=q)`
    /// to the matching layer. Per-instrument scope (`MassCancelRequestType=1`)
    /// enumerates open orders for this session matching the symbol and
    /// dispatches a Cancel command per order. `CancelAll` scope (`=7`)
    /// dispatches across every open order owned by this session.
    ///
    /// Dispatches per-order Cancel commands to the matching engine and
    /// emits an `OrderMassCancelReport (35=r)` summary back to the
    /// requester (T-0129 slice 4c2i, T-0041 semantics).
    ///
    /// Under `DISPATCHED` (the default) the 35=r is emitted IMMEDIATELY,
    /// before the per-order Cancels are dispatched — guaranteeing it
    /// reaches the wire ahead of any per-order `ExecType=4` report that
    /// races back from the matching engine on the outbound poller
    /// thread. Under `CONFIRMED` the 35=r is deferred: a pending entry
    /// is registered and the summary is emitted by
    /// [#recordMassCancelConfirmation] once every dispatched Cancel has
    /// confirmed (or by the scheduled timeout fallback).
    ///
    /// @param descriptor the translated request
    /// @param origin the session it came on
    /// @param rejects where a refusal with no report goes
    void massCancel(final ArtioFixTranslator.MassCancelRequestDescriptor descriptor, final OrderEntryOrigin origin,
            final RejectSink rejects) {
        final int intSessionId = origin.sessionId();
        // T-0375 (Feature 027 Rule RL-1): step 11 for a mass cancel; its outcome is the throttle's to act on.
        if (throttle != null && throttle.step11(throttle.entry(intSessionId), "q")) {
            return;
        }
        // T-0182: what the dialect finds wrong, once the throttle has counted it and before any order
        // is looked for: nothing is cancelled.
        OeRequestProblem problem = descriptor.problem();
        if (problem != null) {
            refuseMassCancel(descriptor, problem, origin, rejects);
            return;
        }
        char scope = descriptor.massCancelRequestType();

        // Collect the (instrumentId, orderId) of every open order this
        // mass-cancel targets, before dispatching anything.
        final List<long[]> matched = new ArrayList<>();
        final String symbol;
        if (scope == '7') {
            // CancelAll — every open order owned by this session.
            symbol = null;
            // T-0148 / ADR-020, T-0182: the participant's own, by its CompID.
            orderContextStore.enumerateOpenOrders(intSessionId, origin.participantCompId(), ctx ->
                    matched.add(new long[] { ctx.instrumentId(), ctx.orderId() }));
        } else if (scope == '1') {
            // CancelOrdersForASecurity — restrict by symbol/instrumentId.
            Integer instrumentIdBox = descriptor.instrumentId();
            if (instrumentIdBox == null) {
                LOG.warn("MassCancel scope=1 with unknown symbol: {}", descriptor.symbol());
                return;
            }
            final int instrumentId = instrumentIdBox;
            symbol = descriptor.symbol();
            final String filterSymbol = symbol;
            orderContextStore.enumerateOpenOrders(intSessionId, origin.participantCompId(), ctx -> {
                if (filterSymbol != null && filterSymbol.equals(ctx.symbol())) {
                    matched.add(new long[] { instrumentId, ctx.orderId() });
                }
            });
        } else {
            LOG.warn("MassCancel scope={} not supported", scope);
            return;
        }

        final String clOrdId = descriptor.clOrdId();

        // CONFIRMED: register the pending mass-cancel and schedule the
        // timeout BEFORE dispatching, so a fast per-order ER=4 cannot
        // race ahead of the registration. The deferred 35=r is emitted
        // from recordMassCancelConfirmation (or the timeout task).
        if (massCancelSemantics == MassCancelTotalAffectedSemantics.CONFIRMED && !matched.isEmpty()) {
            registerPendingMassCancel(clOrdId, origin, scope, symbol, matched);
            dispatchMassCancels(intSessionId, matched);
            return;
        }

        // DISPATCHED (and CONFIRMED-with-nothing-to-cancel): emit the
        // 35=r FIRST, then dispatch — guaranteeing the summary precedes
        // the per-order ER=4 reports on the wire.
        if (sendMassCancelReport(origin.sink(), clOrdId, scope, matched.size(), symbol, null)
                == OrderEntrySink.NOT_STORED) {
            // a sink that stores refused the summary (FIXP, T-0433): nothing is cancelled, so that the
            // request, left unaccepted, is applied whole when it is sent again
            LOG.warn("Mass cancel ClOrdID={}: its report could not be stored; nothing cancelled", clOrdId);
            return;
        }
        dispatchMassCancels(intSessionId, matched);
    }

    /// Refuses a mass cancel: with a report (35=r), or, when its type is missing, repeated or too
    /// long to write in one, with a business reject (35=j).
    private void refuseMassCancel(final ArtioFixTranslator.MassCancelRequestDescriptor descriptor,
            final OeRequestProblem problem, final OrderEntryOrigin origin, final RejectSink rejects) {
        String text = RequestProblems.text(problem, translator.dialect());
        if (RequestProblems.noReport(problem)) {
            rejects.rejectBusiness(problem.kind() == OeRequestProblem.Kind.MISSING_FIELD
                    ? BUSINESS_REJECT_FIELD_MISSING : BUSINESS_REJECT_OTHER, descriptor.clOrdId(), text);
            return;
        }
        String reason = problem.kind() == OeRequestProblem.Kind.UNSUPPORTED_VALUE
                ? MASS_CANCEL_REJECT_NOT_SUPPORTED : MASS_CANCEL_REJECT_OTHER;
        origin.sink().massCancelReport(new MutableOeMassCancelReportView().rejected(descriptor.clOrdId(),
                descriptor.massCancelRequestType(), reason, text, venueMillis.getAsLong())
                .massActionReportId(reportIds.next()), OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
    }

    /// Dispatches a Cancel command for each `(instrumentId, orderId)`
    /// entry in `matched`.
    private void dispatchMassCancels(final int intSessionId, final List<long[]> matched) {
        int failed = 0;
        for (final long[] entry : matched) {
            MatchingCommand cancelCmd = translator.buildCancel(intSessionId, (int) entry[0], entry[1]);
            if (!dispatch.dispatch(cancelCmd, null)) {
                failed++;
            }
        }
        if (failed > 0) {
            // T-0150: never silent. The affected orders remain live; under
            // CONFIRMED semantics the registered pending entry completes
            // via its timeout fallback (the failed orders never confirm).
            LOG.error("Mass-cancel dispatch FAILED for {} of {} orders (queue full), sessionId={}",
                    failed, matched.size(), intSessionId);
        }
    }

    /// Builds and sends an `OrderMassCancelReport (35=r)` summary, with an
    /// optional `Text (58)` note used by the `CONFIRMED` timeout fallback.
    ///
    /// @return what the sink returned
    private long sendMassCancelReport(final OrderEntrySink sink, final String clOrdId, final char scope,
            final int totalAffected, final @Nullable String symbol, final @Nullable String text) {
        // Feature 042: through the session's sink, from a view (a new one each time: the 35=r is sent
        // from the library's thread, the outbound poller's and the timeout's).
        MutableOeMassCancelReportView report = new MutableOeMassCancelReportView().accepted(
                clOrdId, scope, totalAffected, symbol, text, venueMillis.getAsLong())
                .massActionReportId(reportIds.next());
        return sink.massCancelReport(report, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
    }

    /// The configured `TotalAffectedOrders` semantics (T-0041).
    ///
    /// @return the semantics
    MassCancelTotalAffectedSemantics massCancelSemantics() {
        return massCancelSemantics;
    }

    /// T-0041 — registers an in-flight `CONFIRMED` mass-cancel keyed by
    /// the inbound 35=q ClOrdID and schedules the timeout fallback. The
    /// deferred 35=r is emitted by [#recordMassCancelConfirmation] on the
    /// last expected ER=4, or by the timeout task — whichever fires
    /// first (the per-entry `emitted` guard makes it exactly-once).
    private void registerPendingMassCancel(final String clOrdId, final OrderEntryOrigin origin, final char scope,
            final @Nullable String symbol, final List<long[]> matched) {
        final List<Long> orderIds = new ArrayList<>(matched.size());
        for (final long[] entry : matched) {
            orderIds.add(entry[1]);
        }
        massCancelRequesters.put(clOrdId, new Requester(origin.sessionId(), origin.sink()));
        PendingMassCancelRegistry.PendingEntry entry = pendingMassCancelRegistry.register(
                clOrdId, scope, symbol, orderIds, orderIds.size());
        ScheduledExecutorService exec = massCancelTimeoutExecutor;
        if (exec != null) {
            entry.timeoutFuture = exec.schedule(
                    () -> emitDeferredMassCancelReport(clOrdId, /* timedOut */ true),
                    massCancelConfirmationTimeoutSeconds, TimeUnit.SECONDS);
        }
    }

    /// T-0041 — records confirmation of one per-order Cancel (ER=4) under
    /// `CONFIRMED` semantics and, once every expected confirmation has
    /// arrived, emits the deferred 35=r summary. Called by
    /// [ArtioOutboundEventPoller] AFTER the per-order ExecutionReport has
    /// been given to its session's sink, so the summary follows its triggering
    /// ER. No-op under `DISPATCHED` or for orderIds not owned by a
    /// pending mass-cancel.
    ///
    /// @param orderId the cancelled order
    void recordMassCancelConfirmation(final long orderId) {
        if (massCancelSemantics != MassCancelTotalAffectedSemantics.CONFIRMED) {
            return;
        }
        PendingMassCancelRegistry.PendingEntry entry = pendingMassCancelRegistry.recordConfirmation(orderId);
        if (entry != null && entry.confirmedCount >= entry.expectedCount) {
            emitDeferredMassCancelReport(entry.clOrdId, /* timedOut */ false);
        }
    }

    /// T-0041 — emits the deferred 35=r for `clOrdId` exactly once,
    /// resolving the requester's sink from the stored
    /// intSessionId. `timedOut` adds a `Text (58)` note warning the count
    /// may be partial.
    private void emitDeferredMassCancelReport(final String clOrdId, final boolean timedOut) {
        PendingMassCancelRegistry.PendingEntry entry = pendingMassCancelRegistry.get(clOrdId);
        if (entry == null) {
            return;
        }
        if (!entry.emitted.compareAndSet(false, true)) {
            return;
        }
        if (!timedOut && entry.timeoutFuture != null) {
            entry.timeoutFuture.cancel(false);
        }
        Requester requester = massCancelRequesters.get(clOrdId);
        OrderEntrySink sink = requester != null ? requesterSinks.at(requester.sessionId(), requester.sink()) : null;
        if (sink != null) {
            String text = timedOut
                    ? "TotalAffectedOrders may be incomplete (timeout after "
                            + massCancelConfirmationTimeoutSeconds + "s)"
                    : null;
            sendMassCancelReport(sink, entry.clOrdId, entry.massCancelResponse, entry.confirmedCount, entry.symbol,
                    text);
        } else {
            LOG.warn("Mass cancel ClOrdID={}: the requester's session {} has gone; its report is not sent", clOrdId,
                    requester != null ? requester.sessionId() : "unknown");
        }
        pendingMassCancelRegistry.clear(clOrdId);
        massCancelRequesters.remove(clOrdId);
    }
}
