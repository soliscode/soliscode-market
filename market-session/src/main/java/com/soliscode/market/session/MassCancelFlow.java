/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.session.PendingMassCancelRegistry.PendingEntry;
import com.soliscode.market.session.fixoe.MutableOeMassCancelReportView;

/// A mass cancel, from its translated request to its report, for every protocol (Feature 040 §6.3,
/// Rules MC-1 to MC-6): which orders it takes, what refuses it, and who answers it.
///
/// **One answer.** The venue attempts one, and never a second. Until a report is given to the sink or
/// a pending entry is registered, a failure is answered here. Under `CONFIRMED`, the failure, the
/// timer and the confirmations claim the entry before they answer. Once the first cancel's dispatch
/// has been tried, only the entry answers. An exception from the immediate call to a sink is not
/// caught: on FIXP the request must not then be accepted.
///
/// Thread safety: the order-entry library poller's thread, but for [#confirmed] (the outbound
/// poller's) and the `CONFIRMED` timeout (its scheduler's), which meet in the pending registry and
/// each entry's claim.
final class MassCancelFlow {

    // The acceptor logs these.
    private static final Logger LOG = LoggerFactory.getLogger(ArtioMarketAcceptor.class);

    private static final int BUSINESS_REJECT_OTHER = 0;
    private static final int BUSINESS_REJECT_FIELD_MISSING = 5;
    private static final String NOT_SUPPORTED = "0";
    private static final String UNKNOWN_SECURITY = "1";
    private static final String OTHER = "99";
    private static final String INTERNAL_ERROR = "Internal error";
    private static final char ONE_SECURITY = '1';
    private static final char ALL_ORDERS = '7';

    private final MassActionReportIds reportIds;
    private final ArtioFixTranslator translator;
    private final OrderContextStore orderContextStore;
    private final ArtioOrderEntryCore.Dispatch dispatch;
    private final LongSupplier venueMillis;
    private final ArtioOrderEntryCore.RequesterSinks requesterSinks;
    private final MassCancelTotalAffectedSemantics semantics;
    private final int confirmationTimeoutSeconds;
    private final @Nullable ScheduledExecutorService timeoutExecutor;
    private final PendingMassCancelRegistry pending = new PendingMassCancelRegistry();
    private volatile MassCancelUnknownInstrument unknownInstrument = MassCancelUnknownInstrument.REJECT;

    /// A refusal's report.
    private record Refusal(String reason, String text) {
    }

    /// Creates the flow.
    ///
    /// @param reportIdsArg the ids of the reports
    /// @param translatorArg builds the cancels, and has the session's dialect
    /// @param orderContextStoreArg the orders
    /// @param dispatchArg the acceptor's dispatch
    /// @param venueMillisArg the venue clock's time
    /// @param requesterSinksArg the requester's sink at the time a deferred report is sent
    /// @param semanticsArg what `TotalAffectedOrders` counts
    /// @param confirmationTimeoutSecondsArg how long a `CONFIRMED` report waits
    /// @param timeoutExecutorArg the scheduler for that, or `null`
    MassCancelFlow(final MassActionReportIds reportIdsArg, final ArtioFixTranslator translatorArg,
            final OrderContextStore orderContextStoreArg, final ArtioOrderEntryCore.Dispatch dispatchArg,
            final LongSupplier venueMillisArg, final ArtioOrderEntryCore.RequesterSinks requesterSinksArg,
            final MassCancelTotalAffectedSemantics semanticsArg, final int confirmationTimeoutSecondsArg,
            final @Nullable ScheduledExecutorService timeoutExecutorArg) {
        this.reportIds = reportIdsArg;
        this.translator = translatorArg;
        this.orderContextStore = orderContextStoreArg;
        this.dispatch = dispatchArg;
        this.venueMillis = venueMillisArg;
        this.requesterSinks = requesterSinksArg;
        this.semantics = semanticsArg;
        this.confirmationTimeoutSeconds = confirmationTimeoutSecondsArg;
        this.timeoutExecutor = timeoutExecutorArg;
    }

    /// Sets the answer to a request that names no instrument the venue knows.
    ///
    /// @param answer the answer
    void unknownInstrument(final MassCancelUnknownInstrument answer) {
        this.unknownInstrument = answer;
    }

    /// Returns what `TotalAffectedOrders` counts.
    ///
    /// @return the semantics
    MassCancelTotalAffectedSemantics semantics() {
        return semantics;
    }

    /// Returns how many orders' confirmations are still waited for. For tests.
    ///
    /// @return the number of orders
    int pendingOrders() {
        return pending.size();
    }

    /// Carries out a mass cancel the throttle has let through.
    ///
    /// @param request the translated request
    /// @param origin the session it came on
    /// @param rejects where an answer that is not a report goes
    /// @return `false` when the request's own immediate report was not stored
    boolean run(final MassCancelRequestDescriptor request, final OrderEntryOrigin origin, final RejectSink rejects) {
        if (request.failed()) {
            return answerFailure(request, origin, rejects);
        }
        OeRequestProblem noReport = noReportProblem(request);
        if (noReport != null) {
            rejects.rejectBusiness(noReport.kind() == OeRequestProblem.Kind.MISSING_FIELD
                    ? BUSINESS_REJECT_FIELD_MISSING : BUSINESS_REJECT_OTHER, request.clOrdId(),
                    RequestProblems.massCancelText(noReport, translator.dialect()));
            return true;
        }
        return runReportable(request, origin, rejects);
    }

    /// [#run] for a request whose type a report can repeat.
    private boolean runReportable(final MassCancelRequestDescriptor request, final OrderEntryOrigin origin,
            final RejectSink rejects) {
        Refusal refusal;
        List<long[]> matched;
        try {
            refusal = refusal(request);
            matched = refusal == null && request.instrument() != MassCancelInstrument.UNKNOWN
                    ? matching(request, origin) : List.of();
        } catch (final RuntimeException e) {
            LOG.error("Mass cancel ClOrdID={} failed; nothing cancelled", request.clOrdId(), e);
            return answerFailure(request, origin, rejects);
        }
        if (refusal != null) {
            return reject(request, origin, refusal);
        }
        if (semantics == MassCancelTotalAffectedSemantics.CONFIRMED && !matched.isEmpty()) {
            return awaitConfirmations(request, origin, rejects, matched);
        }
        // DISPATCHED, REQUESTED, and CONFIRMED with nothing to cancel: the report first, so that it
        // precedes the cancels' own reports
        if (accept(origin.sink(), request.clOrdId(), request.type().value(), matched.size(), request.symbol(), null)
                == OrderEntrySink.NOT_STORED) {
            // a sink that stores refused the report (FIXP, T-0433): nothing is cancelled, so that the
            // request, left unaccepted, is applied whole when it is sent again
            LOG.warn("Mass cancel ClOrdID={}: its report could not be stored; nothing cancelled", request.clOrdId());
            return false;
        }
        dispatchAll(origin.sessionId(), matched, null);
        return true;
    }

    /// What no report can be written for: the type is repeated, missing or too long. The type's own
    /// state comes before any other problem, whatever the dialect says.
    private static @Nullable OeRequestProblem noReportProblem(final MassCancelRequestDescriptor request) {
        OeRequestProblem found = request.problem();
        OeRequestProblem problem = found != null && RequestProblems.noReport(found) ? found : null;
        if (problem != null && problem.kind() == OeRequestProblem.Kind.REPEATED_FIELD) {
            return problem;
        }
        OeMassCancelRequestType.State state = request.type().state();
        return state != OeMassCancelRequestType.State.VALID ? RequestProblems.massCancelType(state) : problem;
    }

    /// What refuses the request with a report, in the order of Feature 040 §6.3, or `null`. An unknown
    /// instrument refuses it only when the venue's setting says so.
    private @Nullable Refusal refusal(final MassCancelRequestDescriptor request) {
        OeRequestProblem problem = request.problem();
        if (problem != null) {
            return new Refusal(RequestProblems.unsupportedType(problem) ? NOT_SUPPORTED : OTHER,
                    RequestProblems.massCancelText(problem, translator.dialect()));
        }
        char type = request.type().value();
        if (type != ONE_SECURITY && type != ALL_ORDERS) {
            return new Refusal(NOT_SUPPORTED, "Unsupported MassCancelRequestType (530) value " + type);
        }
        if (!supported(request.side())) { // so that no dialect can widen a request by mistake
            return new Refusal(OTHER, "Unsupported Side (54)");
        }
        return switch (request.instrument()) {
            case NONE -> type == ONE_SECURITY ? new Refusal(OTHER,
                    "MassCancelRequestType (530) 1 requires Symbol (55) or SecurityID (48)") : null;
            case KNOWN -> null;
            case UNKNOWN -> unknownInstrument == MassCancelUnknownInstrument.REJECT
                    ? new Refusal(UNKNOWN_SECURITY, request.instrumentRefusal()) : null;
            case CONFLICTING -> new Refusal(UNKNOWN_SECURITY, request.instrumentRefusal());
            case BADLY_NAMED -> new Refusal(OTHER, request.instrumentRefusal());
        };
    }

    /// Returns whether the venue cancels by a side: buy, sell, or both when it is absent.
    ///
    /// @param side the side
    /// @return whether it does
    static boolean supported(final OeMassCancelSide side) {
        return side.state() == OeMassCancelSide.State.ABSENT || side.side() == OeSide.BUY
                || side.side() == OeSide.SELL;
    }

    /// The instrument id and order id of each of the participant's open orders that matches every
    /// condition of the request. A sell, short sales included, is saved as a sell.
    private List<long[]> matching(final MassCancelRequestDescriptor request, final OrderEntryOrigin origin) {
        boolean anySide = request.side().state() == OeMassCancelSide.State.ABSENT;
        int side = OeOrderMappings.domainSide(request.side().side());
        Integer instrumentId = request.instrumentId();
        String symbol = request.symbol();
        List<long[]> matched = new ArrayList<>();
        orderContextStore.enumerateOpenOrders(origin.sessionId(), origin.participantCompId(), ctx -> {
            if ((anySide || ctx.side() == side) && (instrumentId == null || ctx.symbol().equals(symbol))) {
                matched.add(new long[] {instrumentId != null ? instrumentId : ctx.instrumentId(), ctx.orderId()});
            }
        });
        return matched;
    }

    private boolean reject(final MassCancelRequestDescriptor request, final OrderEntryOrigin origin,
            final Refusal refusal) {
        return origin.sink().massCancelReport(new MutableOeMassCancelReportView().rejected(request.clOrdId(),
                request.type().value(), refusal.reason(), refusal.text(), venueMillis.getAsLong())
                .massActionReportId(reportIds.next()), OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)
                != OrderEntrySink.NOT_STORED;
    }

    /// Answers a request that failed before anything was sent for it.
    private boolean answerFailure(final MassCancelRequestDescriptor request, final OrderEntryOrigin origin,
            final RejectSink rejects) {
        if (request.type().state() == OeMassCancelRequestType.State.VALID) {
            return reject(request, origin, new Refusal(OTHER, INTERNAL_ERROR));
        }
        rejects.rejectBusiness(BUSINESS_REJECT_OTHER, request.clOrdId(), INTERNAL_ERROR);
        return true;
    }

    private long accept(final OrderEntrySink sink, final String clOrdId, final char type, final int totalAffected,
            final @Nullable String symbol, final @Nullable String text) {
        // a new view each time: reports are sent from three threads
        return sink.massCancelReport(new MutableOeMassCancelReportView().accepted(clOrdId, type, totalAffected,
                symbol, text, venueMillis.getAsLong()).massActionReportId(reportIds.next()),
                OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
    }

    /// `CONFIRMED`: the entry is registered, its timer scheduled and the first cancel built before
    /// anything is dispatched, so that until then a failure can still be answered, by whoever claims
    /// the entry.
    private boolean awaitConfirmations(final MassCancelRequestDescriptor request, final OrderEntryOrigin origin,
            final RejectSink rejects, final List<long[]> matched) {
        PendingEntry entry = new PendingEntry(request.clOrdId(), request.type().value(), request.symbol(), matched,
                origin.sessionId(), origin.sink());
        MatchingCommand first;
        try {
            pending.register(entry);
            ScheduledExecutorService executor = timeoutExecutor;
            if (executor != null) {
                entry.timeout(executor.schedule(() -> report(entry, true), confirmationTimeoutSeconds,
                        TimeUnit.SECONDS));
            }
            first = translator.buildCancel(origin.sessionId(), (int) matched.getFirst()[0], matched.getFirst()[1]);
        } catch (final RuntimeException e) {
            LOG.error("Mass cancel ClOrdID={} failed before its first cancel; nothing cancelled", request.clOrdId(),
                    e);
            if (!entry.claim()) {
                return true; // its timer or its confirmations have answered
            }
            entry.cancelTimeout();
            pending.remove(entry);
            return answerFailure(request, origin, rejects);
        }
        dispatchAll(origin.sessionId(), matched, first);
        return true;
    }

    /// Dispatches a cancel for each order. One that fails is counted, and does not stop the others.
    private void dispatchAll(final int sessionId, final List<long[]> matched, final @Nullable MatchingCommand first) {
        int failed = 0;
        MatchingCommand built = first;
        for (final long[] order : matched) {
            try {
                MatchingCommand cancel = built != null ? built
                        : translator.buildCancel(sessionId, (int) order[0], order[1]);
                built = null;
                if (!dispatch.dispatch(cancel, null)) {
                    failed++;
                }
            } catch (final RuntimeException e) {
                built = null;
                failed++;
                LOG.error("Mass cancel: the cancel of order {} failed, sessionId={}", order[1], sessionId, e);
            }
        }
        if (failed > 0) {
            // T-0150: never silent. The orders stay live; under CONFIRMED they never confirm, so the
            // report goes at its timeout.
            LOG.error("Mass-cancel dispatch FAILED for {} of {} orders, sessionId={}", failed, matched.size(),
                    sessionId);
        }
    }

    /// Records that one of a `CONFIRMED` mass cancel's orders is cancelled. Called after the order's
    /// own report has been given to its sink, so that the mass cancel's follows it.
    ///
    /// @param orderId the cancelled order
    void confirmed(final long orderId) {
        if (semantics != MassCancelTotalAffectedSemantics.CONFIRMED) {
            return;
        }
        PendingEntry complete = pending.recordConfirmation(orderId);
        if (complete != null) {
            report(complete, false);
        }
    }

    /// Sends a pending entry's report, if nothing else has claimed it, and always lets the entry go.
    /// It throws nothing into the timer or the outbound poller.
    private void report(final PendingEntry entry, final boolean timedOut) {
        if (!entry.claim()) {
            return;
        }
        try {
            entry.cancelTimeout();
            OrderEntrySink sink = requesterSinks.at(entry.sessionId(), entry.sink());
            if (sink == null) {
                LOG.warn("Mass cancel ClOrdID={}: the requester's session {} has gone; its report is not sent",
                        entry.clOrdId(), entry.sessionId());
                return;
            }
            long result = accept(sink, entry.clOrdId(), entry.type(), pending.confirmedCount(entry), entry.symbol(),
                    timedOut ? "TotalAffectedOrders may be incomplete (timeout after " + confirmationTimeoutSeconds
                            + "s)" : null);
            if (result < 0L) { // not tried again: there is one attempt
                LOG.error("Mass cancel ClOrdID={}: its report to session {} was not sent or stored, rc={}",
                        entry.clOrdId(), entry.sessionId(), result);
            }
        } catch (final RuntimeException e) {
            LOG.error("Mass cancel ClOrdID={}: its report to session {} failed", entry.clOrdId(), entry.sessionId(),
                    e);
        } finally {
            pending.remove(entry);
        }
    }
}
