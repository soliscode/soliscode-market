package com.soliscode.market.rfq;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqSessionState;

/// Per-RFQ state machine managing the lifecycle of a single RFQ session.
///
/// States: OPEN -> QUOTES_PRESENTED -> NEGOTIATING -> EXECUTED | EXPIRED | CANCELLED
///
/// This class is pooled. After reaching a terminal state, `reset()` clears
/// all fields and the instance is returned to `RfqProcessorPool`.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by
/// the owning RfqEngine consumer thread.
public class RfqProcessor {

    private long rfqId;
    private int requesterSessionId;
    private int instrumentId;
    private int side;                         // RfqSide wire value
    private long requestedQuantity;
    @SuppressWarnings({ "UnusedVariable", "unused" }) // reserved for window-close reporting
    private long windowCloseTimeEpochMs;
    private @Nullable RfqSessionState state;
    private int counterTargetDealerSessionId; // 0 when not NEGOTIATING
    @SuppressWarnings({ "UnusedVariable", "unused" }) // reserved for negotiation target tracking
    private long counterTargetQuoteId;        // 0 when not NEGOTIATING

    private final QuoteCollector quoteCollector;
    private final QuoteTypeEnforcer quoteTypeEnforcer;
    /// T-0301: the dealers invited to this RFQ; only they may quote on it.
    private final int[] invitedDealers;
    private int invitedCount;

    /// Creates a processor with the given dealer capacity and quote type enforcer.
    ///
    /// @param maxDealers maximum concurrent dealers per RFQ
    /// @param quoteTypeEnforcerArg QuoteType validation policy
    public RfqProcessor(final int maxDealers, final QuoteTypeEnforcer quoteTypeEnforcerArg) {
        this.quoteCollector = new QuoteCollector(maxDealers);
        this.quoteTypeEnforcer = quoteTypeEnforcerArg;
        this.invitedDealers = new int[maxDealers];
        this.state = null; // uninitialized until open()
    }

    /// Opens a new RFQ session from a QuoteRequest command.
    ///
    /// @param command the QuoteRequest command
    /// @param dealerRouter resolves eligible dealers
    /// @param windowManager manages the quote collection window
    /// @param publisher outbound event publisher
    public void open(final RfqCommand command, final DealerRouter dealerRouter,
                     final QuoteWindowManager windowManager, final RfqEventPublisher publisher) {
        this.rfqId = command.rfqId();
        this.requesterSessionId = command.sessionId();
        this.instrumentId = command.instrumentId();
        this.side = command.side();
        this.requestedQuantity = command.quantity();
        this.state = RfqSessionState.OPEN;

        this.windowCloseTimeEpochMs = windowManager.openWindow(rfqId, instrumentId, 0);

        int[] dealers = dealerRouter.resolveEligibleDealers(instrumentId);
        invitedCount = 0;
        for (int dealerSessionId : dealers) {
            if (dealerSessionId == requesterSessionId || invitedCount == invitedDealers.length) {
                continue;
            }
            invitedDealers[invitedCount++] = dealerSessionId;
            publisher.publishQuoteRequestBroadcast(
                dealerSessionId, rfqId, instrumentId, side, requestedQuantity);
        }
    }

    /// T-0301: whether the dealer was invited to quote on this RFQ.
    ///
    /// @param dealerSessionId the id the engine knows the dealer by
    /// @return `true` if invited
    public boolean isInvited(final int dealerSessionId) {
        for (int i = 0; i < invitedCount; i++) {
            if (invitedDealers[i] == dealerSessionId) {
                return true;
            }
        }
        return false;
    }

    /// T-0301: whether the session opened this RFQ.
    ///
    /// @param sessionId a session id
    /// @return `true` for the RFQ's requester
    public boolean isRequester(final int sessionId) {
        return sessionId == requesterSessionId;
    }

    /// T-0301: the requester's session.
    ///
    /// @return the requester's session id
    public int requesterSessionId() {
        return requesterSessionId;
    }

    /// T-0301: the RFQ's instrument.
    ///
    /// @return the instrument id
    public int instrumentId() {
        return instrumentId;
    }

    /// Processes an incoming Quote from a dealer.
    ///
    /// @param command the Quote command
    /// @param windowManager manages the quote collection window
    /// @param publisher outbound event publisher
    /// @param allowDealerQuoteUpdate whether quote replacement is allowed
    /// @param quantityMatchingPolicy 0=EXACT, 1=DEALER_QUANTITY, 2=MINIMUM
    public void onQuote(final RfqCommand command, final QuoteWindowManager windowManager,
                        final RfqEventPublisher publisher,
                        final boolean allowDealerQuoteUpdate, final int quantityMatchingPolicy) {
        if (!isInvited(command.sessionId())) {
            publisher.publishQuoteStatusUpdate(command.sessionId(), rfqId,
                command.quoteId(), 5 /* Rejected */, "Not invited to quote on this RFQ");
            return;
        }
        if (state != RfqSessionState.OPEN && state != RfqSessionState.NEGOTIATING) {
            publisher.publishQuoteReject(command.sessionId(), rfqId,
                "RFQ not accepting quotes");
            return;
        }

        int quoteType = quoteTypeEnforcer.enforceQuoteType(command);
        if (quoteType < 0) {
            publisher.publishQuoteStatusUpdate(command.sessionId(), rfqId,
                command.quoteId(), 5 /* Rejected */, "QuoteType required");
            return;
        }

        if (!validateQuantityPolicy(command, quantityMatchingPolicy)) {
            publisher.publishQuoteStatusUpdate(command.sessionId(), rfqId,
                command.quoteId(), 5 /* Rejected */,
                "Quoted quantity must match requested quantity");
            return;
        }

        boolean accepted = quoteCollector.addOrReplace(
            command.sessionId(), command.quoteId(), command.bidPrice(),
            command.askPrice(), command.quantity(), quoteType,
            0 /* validUntilTime from command -- 0 means no expiry */, allowDealerQuoteUpdate);

        if (accepted) {
            publisher.publishQuoteStatusUpdate(command.sessionId(), rfqId,
                command.quoteId(), 0 /* Accepted */, null);

            boolean shouldClose = windowManager.onQuoteReceived(rfqId,
                quoteCollector.tradeableQuoteCount());
            if (shouldClose) {
                closeWindow(publisher);
            }
        } else {
            publisher.publishQuoteStatusUpdate(command.sessionId(), rfqId,
                command.quoteId(), 5 /* Rejected */,
                quoteCollector.lastRejectReason());
        }
    }

    /// Simplified onQuote overload used by `RfqEngine` dispatch.
    ///
    /// @param command the Quote command
    public void onQuote(final RfqCommand command) {
        // State check only -- RfqEngine dispatches full parameters separately
        if (state != RfqSessionState.OPEN && state != RfqSessionState.NEGOTIATING) {
            // State mismatch -- no action (engine will log)
        }
    }

    /// Closes the quote window. Transitions to QUOTES_PRESENTED or EXPIRED.
    void closeWindow(final RfqEventPublisher publisher) {
        if (quoteCollector.tradeableQuoteCount() == 0) {
            this.state = RfqSessionState.EXPIRED;
            publisher.publishRfqExpired(requesterSessionId, rfqId,
                "No tradeable quotes received");
            notifyAllDealersExpired(publisher);
            return;
        }
        this.state = RfqSessionState.QUOTES_PRESENTED;
    }

    /// Handles HIT_LIFT from the requester (QuoteResponse with EXEC type).
    ///
    /// @param quoteId the quote to execute against
    /// @param publisher outbound event publisher
    /// @param reporter trade fill reporter
    /// @param doneAwayNotification whether to notify losing dealers
    public void onHitLift(final long quoteId, final RfqEventPublisher publisher,
                          final RfqTradeReporter reporter, final boolean doneAwayNotification) {
        if (state != RfqSessionState.QUOTES_PRESENTED
                && state != RfqSessionState.NEGOTIATING) {
            publisher.publishQuoteReject(requesterSessionId, rfqId,
                "RFQ not in executable state");
            return;
        }

        QuoteEntry quote = quoteCollector.getByQuoteId(quoteId);
        if (quote == null || !quote.isTradeable()) {
            publisher.publishQuoteStatusUpdate(requesterSessionId, rfqId,
                quoteId, 5, "Quote no longer active");
            return;
        }

        if (state == RfqSessionState.NEGOTIATING
                && quote.dealerSessionId() == counterTargetDealerSessionId) {
            publisher.publishQuoteReject(requesterSessionId, rfqId,
                "Cannot hit/lift counter-targeted dealer; await counter response");
            return;
        }

        long execPrice = resolveExecPrice(quote);
        long execQty = resolveExecQuantity(quote);

        this.state = RfqSessionState.EXECUTED;

        publisher.publishTradeExecuted(requesterSessionId, rfqId, instrumentId,
            side, execPrice, execQty);
        // T-0301: each fill goes to its owner's session whatever the anonymization strategy;
        // anonymization only decides which identities the other side is shown.
        publisher.publishTradeExecuted(quote.dealerSessionId(), rfqId, instrumentId,
            oppositeSide(side), execPrice, execQty);

        reporter.reportTrade(instrumentId, execPrice, execQty);

        notifyNonWinners(quote.dealerSessionId(), publisher, doneAwayNotification);
    }

    /// Handles COUNTER from the requester (single-round negotiation).
    ///
    /// @param command the counter command
    /// @param publisher outbound event publisher
    /// @param allowNegotiation whether negotiation is enabled
    public void onCounter(final RfqCommand command, final RfqEventPublisher publisher,
                          final boolean allowNegotiation) {
        if (!allowNegotiation) {
            publisher.publishQuoteReject(requesterSessionId, rfqId,
                "Negotiation not enabled");
            return;
        }
        if (state == RfqSessionState.NEGOTIATING) {
            publisher.publishQuoteReject(requesterSessionId, rfqId,
                "Counter already outstanding");
            return;
        }
        if (state != RfqSessionState.QUOTES_PRESENTED) {
            publisher.publishQuoteReject(requesterSessionId, rfqId,
                "RFQ not in presentable state");
            return;
        }

        long targetQuoteId = command.quoteId();
        QuoteEntry quote = quoteCollector.getByQuoteId(targetQuoteId);
        if (quote == null || !quote.isTradeable()) {
            publisher.publishQuoteReject(requesterSessionId, rfqId,
                "Quote no longer active");
            return;
        }

        if (quoteCollector.wasCountered(quote.dealerSessionId())) {
            publisher.publishQuoteReject(requesterSessionId, rfqId,
                "Second counter to same dealer not permitted");
            return;
        }

        this.state = RfqSessionState.NEGOTIATING;
        this.counterTargetDealerSessionId = quote.dealerSessionId();
        this.counterTargetQuoteId = targetQuoteId;

        publisher.publishCounterReceived(quote.dealerSessionId(), rfqId,
            targetQuoteId, command.bidPrice(), command.askPrice(), command.quantity());

        quoteCollector.markCountered(quote.dealerSessionId());
    }

    /// Handles QuoteCancel from the requester. Moves to CANCELLED.
    ///
    /// @param publisher outbound event publisher
    public void onRequesterCancel(final RfqEventPublisher publisher) {
        if (isTerminal()) {
            return;
        }
        this.state = RfqSessionState.CANCELLED;
        notifyAllDealersExpired(publisher);
    }

    /// Handles requester PASS. Moves to CANCELLED.
    ///
    /// @param publisher outbound event publisher
    public void onRequesterPass(final RfqEventPublisher publisher) {
        if (isTerminal()) {
            return;
        }
        this.state = RfqSessionState.CANCELLED;
        notifyAllDealersExpired(publisher);
    }

    /// Timer-driven window close (idempotent: no-op if not OPEN).
    ///
    /// @param publisher outbound event publisher
    public void onWindowExpired(final RfqEventPublisher publisher) {
        if (state != RfqSessionState.OPEN) {
            return;
        }
        closeWindow(publisher);
    }

    /// Timer-driven individual quote expiry.
    ///
    /// @param quoteId the expired quote identifier
    /// @param publisher outbound event publisher
    public void onQuoteExpired(final long quoteId, final RfqEventPublisher publisher) {
        QuoteEntry quote = quoteCollector.getByQuoteId(quoteId);
        if (quote == null || !quote.isActive()) {
            return;
        }
        quoteCollector.expireQuote(quoteId);
        publisher.publishQuoteExpired(quote.dealerSessionId(), rfqId, quoteId);

        if (state == RfqSessionState.QUOTES_PRESENTED
                && quoteCollector.tradeableQuoteCount() == 0) {
            this.state = RfqSessionState.EXPIRED;
            publisher.publishRfqExpired(requesterSessionId, rfqId,
                "All quotes expired");
        }
    }

    /// Selection timeout fired while in QUOTES_PRESENTED (idempotent).
    ///
    /// @param publisher outbound event publisher
    public void onSelectionTimeout(final RfqEventPublisher publisher) {
        if (state != RfqSessionState.QUOTES_PRESENTED) {
            return;
        }
        this.state = RfqSessionState.EXPIRED;
        publisher.publishRfqExpired(requesterSessionId, rfqId,
            "Selection timeout expired");
        notifyAllDealersExpired(publisher);
    }

    /// Negotiation timeout fired while in NEGOTIATING (idempotent).
    ///
    /// @param publisher outbound event publisher
    public void onNegotiationTimeout(final RfqEventPublisher publisher) {
        if (state != RfqSessionState.NEGOTIATING) {
            return;
        }
        this.state = RfqSessionState.EXPIRED;
        publisher.publishRfqExpired(requesterSessionId, rfqId,
            "Negotiation timeout expired");
        publisher.publishRfqExpired(counterTargetDealerSessionId, rfqId,
            "Negotiation timeout expired");
        notifyAllDealersExpired(publisher);
    }

    /// T-0301: a dealer's QuoteCancel. Withdraws the dealer's quote named (`quoteId`), or its live
    /// quote on this RFQ (`quoteId` 0). The dealer is told (QuoteStatus 1, Canceled for Symbol, or
    /// 4, Canceled All; 9, Quote Not Found, when it has no such quote), and the requester is told
    /// the quote was removed (QuoteStatus 6).
    ///
    /// @param dealerSessionId the id the engine knows the dealer by
    /// @param quoteId the quote, or 0 for the dealer's live quote
    /// @param publisher outbound event publisher
    /// @param acknowledgeMissing whether to report "not found" when the dealer has no live quote
    public void onDealerCancel(final int dealerSessionId, final long quoteId, final RfqEventPublisher publisher,
                               final boolean acknowledgeMissing) {
        QuoteEntry quote = quoteId != 0 ? quoteCollector.getByQuoteId(quoteId)
                : quoteCollector.liveQuoteOf(dealerSessionId);
        if (quote == null || quote.dealerSessionId() != dealerSessionId || !quote.isActive()) {
            if (acknowledgeMissing) {
                publisher.publishQuoteStatusUpdate(dealerSessionId, rfqId, quoteId,
                    9 /* Quote Not Found */, "No live quote of this session");
            }
            return;
        }
        long withdrawn = quote.quoteId();
        quoteCollector.withdrawByDealer(dealerSessionId);
        publisher.publishQuoteStatusUpdate(dealerSessionId, rfqId, withdrawn,
            quoteId != 0 ? 1 /* Canceled for Symbol */ : 4 /* Canceled All */, null);
        publisher.publishQuoteStatusUpdate(requesterSessionId, rfqId, withdrawn,
            6 /* Removed from Market */, "Quote withdrawn by the dealer");
        if (state == RfqSessionState.NEGOTIATING && dealerSessionId == counterTargetDealerSessionId) {
            counterTargetDealerSessionId = 0;
            counterTargetQuoteId = 0;
            this.state = RfqSessionState.QUOTES_PRESENTED;
        }
        if (state == RfqSessionState.QUOTES_PRESENTED && quoteCollector.tradeableQuoteCount() == 0) {
            this.state = RfqSessionState.EXPIRED;
            publisher.publishRfqExpired(requesterSessionId, rfqId, "No tradeable quotes remaining");
        }
    }

    /// Handles dealer disconnect (rfq-cancel-on-disconnect=true).
    ///
    /// @param dealerSessionId the disconnected dealer's session ID
    /// @param publisher outbound event publisher
    public void onDealerWithdrawAll(final int dealerSessionId, final RfqEventPublisher publisher) {
        quoteCollector.withdrawByDealer(dealerSessionId);

        if (state == RfqSessionState.NEGOTIATING
                && dealerSessionId == counterTargetDealerSessionId) {
            counterTargetDealerSessionId = 0;
            counterTargetQuoteId = 0;
            if (quoteCollector.tradeableQuoteCount() > 0) {
                this.state = RfqSessionState.QUOTES_PRESENTED;
            } else {
                this.state = RfqSessionState.EXPIRED;
                publisher.publishRfqExpired(requesterSessionId, rfqId,
                    "No tradeable quotes remaining");
            }
        } else if (state == RfqSessionState.QUOTES_PRESENTED
                && quoteCollector.tradeableQuoteCount() == 0) {
            this.state = RfqSessionState.EXPIRED;
            publisher.publishRfqExpired(requesterSessionId, rfqId,
                "No tradeable quotes remaining");
        }
    }

    /// Auto-execute against the best tradeable quote (AUTO_BEST mode).
    ///
    /// @param selector quote selector for ranking
    /// @param filter anonymization filter for dealer identity
    /// @param reporter trade fill reporter
    public void autoExecuteBest(final QuoteSelector selector,
                                final AnonymizationFilter filter,
                                final RfqTradeReporter reporter) {
        if (state != RfqSessionState.QUOTES_PRESENTED) {
            return;
        }
        /// Select best quote and auto-execute
        /// QuoteSelector returns ranked list; first entry is the best
        var ranked = selector.selectAndRank(quoteCollector, side);
        if (ranked.isEmpty()) {
            this.state = RfqSessionState.EXPIRED;
            return;
        }
        var best = ranked.get(0);
        if (!(best instanceof QuoteEntry quote)) {
            return;
        }

        long execPrice = resolveExecPrice(quote);
        long execQty = resolveExecQuantity(quote);

        this.state = RfqSessionState.EXECUTED;

        // Notify both sides -- no publisher available here, delegated to RfqEngine
        reporter.reportTrade(instrumentId, execPrice, execQty);
    }

    /// Returns whether this RFQ is in a terminal state.
    ///
    /// @return `true` if EXECUTED, EXPIRED, or CANCELLED
    public boolean isTerminal() {
        return state == RfqSessionState.EXECUTED
            || state == RfqSessionState.EXPIRED
            || state == RfqSessionState.CANCELLED;
    }

    /// Returns the current session state, or `null` if uninitialized.
    ///
    /// @return the current state
    public @Nullable RfqSessionState state()          { return state; }

    /// Returns the RFQ identifier for this session.
    ///
    /// @return the RFQ ID
    public long rfqId()                     { return rfqId; }

    /// Returns the quote collector for this session.
    ///
    /// @return the quote collector
    QuoteCollector quoteCollector()         { return quoteCollector; }

    /// Resets all fields. Called before returning to pool.
    public void reset() {
        this.rfqId = 0;
        this.requesterSessionId = 0;
        this.instrumentId = 0;
        this.side = 0;
        this.requestedQuantity = 0;
        this.windowCloseTimeEpochMs = 0;
        this.state = null;
        this.counterTargetDealerSessionId = 0;
        this.counterTargetQuoteId = 0;
        this.invitedCount = 0;
        this.quoteCollector.reset();
    }

    // --- private helpers ---

    private void notifyAllDealersExpired(final RfqEventPublisher publisher) {
        quoteCollector.forEachActiveDealer(dealerSessionId ->
            publisher.publishQuoteStatusExpired(dealerSessionId, rfqId));
    }

    private void notifyNonWinners(final int winnerSessionId,
                                  final RfqEventPublisher publisher,
                                  final boolean doneAwayNotification) {
        quoteCollector.forEachActiveDealer(dealerSessionId -> {
            if (dealerSessionId != winnerSessionId) {
                if (doneAwayNotification) {
                    publisher.publishDoneAway(dealerSessionId, rfqId);
                } else {
                    publisher.publishQuoteStatusExpired(dealerSessionId, rfqId);
                }
            }
        });
    }

    private long resolveExecPrice(final QuoteEntry quote) {
        return (side == 0) ? quote.askPrice() : quote.bidPrice(); // BUY hits ask
    }

    @SuppressWarnings("UnusedVariable") // quote reserved for dealer-quantity and minimum-quantity policies
    private long resolveExecQuantity(final QuoteEntry quote) {
        return requestedQuantity;
    }

    private int oppositeSide(final int sideArg) {
        return (sideArg == 0) ? 1 : 0;
    }

    private boolean validateQuantityPolicy(final RfqCommand command, final int quantityMatchingPolicy) {
        if (quantityMatchingPolicy == 0 /* EXACT */) {
            return command.quantity() == requestedQuantity;
        }
        return true; // DEALER_QUANTITY and MINIMUM accept any quantity
    }
}
