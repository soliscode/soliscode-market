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
    /// When quoting closes (epoch ms, venue clock): on the invitations and the acknowledgement.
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
        int[] dealers = dealerRouter.resolveEligibleDealers(instrumentId);
        invitedCount = 0;
        for (int dealerSessionId : dealers) {
            if (dealerSessionId != requesterSessionId && invitedCount < invitedDealers.length) {
                invitedDealers[invitedCount++] = dealerSessionId;
            }
        }
        // T-0302 (Feature 011 Rule RF-7): an RFQ no dealer may answer is refused, not opened.
        if (invitedCount == 0) {
            this.state = RfqSessionState.CANCELLED;
            publisher.publishRequestRejected(requesterSessionId, rfqId, instrumentId,
                RfqEventPublisher.REJECT_NO_MARKET, "No eligible dealers for this instrument");
            return;
        }
        this.state = RfqSessionState.OPEN;
        this.windowCloseTimeEpochMs = windowManager.openWindow(rfqId, instrumentId, 0);
        publisher.publishRequestAccepted(requesterSessionId, rfqId, instrumentId, windowCloseTimeEpochMs);
        for (int i = 0; i < invitedCount; i++) {
            publisher.publishInvitation(invitedDealers[i], rfqId, instrumentId, side, requestedQuantity,
                windowCloseTimeEpochMs);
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
        // T-0302: the side the requester can trade on must be quoted, at a price above 0.
        String sideProblem = sideProblem(command.bidPrice(), command.askPrice());
        if (sideProblem != null) {
            publisher.publishQuoteStatusUpdate(command.sessionId(), rfqId,
                command.quoteId(), 5 /* Rejected */, sideProblem);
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

    /// Closes the quote window. Transitions to QUOTES_PRESENTED or EXPIRED.
    ///
    /// T-0302 (Rule QP-2): on QUOTES_PRESENTED the requester is shown every live quote, each as a
    /// Quote (35=S) under the venue's QuoteID.
    void closeWindow(final RfqEventPublisher publisher) {
        if (quoteCollector.tradeableQuoteCount() == 0) {
            this.state = RfqSessionState.EXPIRED;
            publisher.publishRfqEnded(requesterSessionId, rfqId, RfqEventPublisher.QS_EXPIRED,
                "No tradeable quotes received");
            noticeToEveryDealer(publisher, RfqEventPublisher.RESP_EXPIRED, "No tradeable quotes received");
            return;
        }
        this.state = RfqSessionState.QUOTES_PRESENTED;
        for (var quote : quoteCollector.collectAllActiveQuotes()) {
            publisher.publishQuotePresented(requesterSessionId, rfqId, quote.quoteId(), instrumentId,
                quote.bidPrice(), quote.askPrice(), quote.quantity(), quote.quoteType(), quote.validUntilEpochMs());
        }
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
        // T-0302: nothing executes at price 0, nor on a side the quote does not offer.
        if (execPrice <= 0) {
            publisher.publishQuoteStatusUpdate(requesterSessionId, rfqId, quoteId, 5,
                "The quote has no price on the side the requester trades");
            return;
        }

        this.state = RfqSessionState.EXECUTED;

        publisher.publishTradeExecuted(requesterSessionId, rfqId, quote.quoteId(), instrumentId,
            side, execPrice, execQty);
        // T-0301: each fill goes to its owner's session whatever the anonymization strategy;
        // anonymization only decides which identities the other side is shown.
        publisher.publishTradeExecuted(quote.dealerSessionId(), rfqId, quote.quoteId(), instrumentId,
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

        // T-0302: the counter reaches the dealer as QuoteResponse QuoteRespType 2, both prices.
        publisher.publishDealerNotice(quote.dealerSessionId(), rfqId, targetQuoteId, instrumentId,
            RfqEventPublisher.RESP_COUNTER, command.bidPrice(), command.askPrice(), "");

        quoteCollector.markCountered(quote.dealerSessionId());
    }

    /// Handles requester PASS (QuoteResponse QuoteRespType 6). Moves to CANCELLED: the requester
    /// is told (QuoteStatus 4, Canceled All) and every invited dealer gets QuoteResponse 6 (Pass).
    ///
    /// @param publisher outbound event publisher
    public void onRequesterPass(final RfqEventPublisher publisher) {
        if (isTerminal()) {
            return;
        }
        this.state = RfqSessionState.CANCELLED;
        publisher.publishRfqEnded(requesterSessionId, rfqId, RfqEventPublisher.QS_CANCELED_ALL,
            "The requester passed");
        noticeToEveryDealer(publisher, RfqEventPublisher.RESP_PASS, "The requester passed");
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
        if (state == RfqSessionState.QUOTES_PRESENTED || state == RfqSessionState.NEGOTIATING) {
            publisher.publishQuoteExpired(requesterSessionId, rfqId, quoteId);
        }

        if (state == RfqSessionState.QUOTES_PRESENTED
                && quoteCollector.tradeableQuoteCount() == 0) {
            this.state = RfqSessionState.EXPIRED;
            publisher.publishRfqEnded(requesterSessionId, rfqId, RfqEventPublisher.QS_EXPIRED,
                "All quotes expired");
            noticeToEveryDealer(publisher, RfqEventPublisher.RESP_EXPIRED, "All quotes expired");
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
        publisher.publishRfqEnded(requesterSessionId, rfqId, RfqEventPublisher.QS_EXPIRED,
            "Selection timeout expired");
        noticeToEveryDealer(publisher, RfqEventPublisher.RESP_EXPIRED, "Selection timeout expired");
    }

    /// Negotiation timeout fired while in NEGOTIATING (idempotent).
    ///
    /// @param publisher outbound event publisher
    public void onNegotiationTimeout(final RfqEventPublisher publisher) {
        if (state != RfqSessionState.NEGOTIATING) {
            return;
        }
        this.state = RfqSessionState.EXPIRED;
        publisher.publishRfqEnded(requesterSessionId, rfqId, RfqEventPublisher.QS_EXPIRED,
            "Negotiation timeout expired");
        noticeToEveryDealer(publisher, RfqEventPublisher.RESP_EXPIRED, "Negotiation timeout expired");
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
            endWithoutQuotes(publisher);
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
                endWithoutQuotes(publisher);
            }
        } else if (state == RfqSessionState.QUOTES_PRESENTED
                && quoteCollector.tradeableQuoteCount() == 0) {
            this.state = RfqSessionState.EXPIRED;
            endWithoutQuotes(publisher);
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

    /// T-0302: the RFQ ended with no tradeable quote left: the requester (QuoteStatus 7) and
    /// every invited dealer (QuoteResponse 3) are told.
    private void endWithoutQuotes(final RfqEventPublisher publisher) {
        publisher.publishRfqEnded(requesterSessionId, rfqId, RfqEventPublisher.QS_EXPIRED,
            "No tradeable quotes remaining");
        noticeToEveryDealer(publisher, RfqEventPublisher.RESP_EXPIRED, "No tradeable quotes remaining");
    }

    /// T-0302: a QuoteResponse to every invited dealer, naming its live quote when it has one.
    private void noticeToEveryDealer(final RfqEventPublisher publisher, final int quoteRespType,
                                     final String text) {
        for (int i = 0; i < invitedCount; i++) {
            int dealer = invitedDealers[i];
            QuoteEntry quote = quoteCollector.liveQuoteOf(dealer);
            publisher.publishDealerNotice(dealer, rfqId, quote != null ? quote.quoteId() : 0, instrumentId,
                quoteRespType, 0, 0, text);
        }
    }

    /// T-0302 (api-contracts "The end of an RFQ"): when the RFQ trades, each other invited dealer is
    /// told it was done away (QuoteResponse 5) or, with done-away notices off (the feedback level
    /// `NONE`), a dealer with a live quote is told only that it was removed (QuoteStatus 6).
    private void notifyNonWinners(final int winnerSessionId,
                                  final RfqEventPublisher publisher,
                                  final boolean doneAwayNotification) {
        for (int i = 0; i < invitedCount; i++) {
            int dealer = invitedDealers[i];
            if (dealer == winnerSessionId) {
                continue;
            }
            QuoteEntry quote = quoteCollector.liveQuoteOf(dealer);
            if (doneAwayNotification) {
                publisher.publishDealerNotice(dealer, rfqId, quote != null ? quote.quoteId() : 0, instrumentId,
                    RfqEventPublisher.RESP_DONE_AWAY, 0, 0, "Done away");
            } else if (quote != null) {
                publisher.publishQuoteStatusUpdate(dealer, rfqId, quote.quoteId(),
                    RfqEventPublisher.QS_REMOVED_FROM_MARKET, null);
            }
        }
    }

    /// T-0302: why a quote cannot be taken, or `null`. A buyer needs an offer, a seller a bid, a
    /// two-way request both, each above 0.
    private @Nullable String sideProblem(final long bid, final long offer) {
        if (side != 1 && offer <= 0) {
            return side == 0 ? "OfferPx is required: the requester buys" : "Both BidPx and OfferPx are required";
        }
        if (side != 0 && bid <= 0) {
            return side == 1 ? "BidPx is required: the requester sells" : "Both BidPx and OfferPx are required";
        }
        return null;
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
