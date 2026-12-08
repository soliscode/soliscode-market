/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqSessionState;
import com.soliscode.market.api.Side;

/// Per-RFQ state machine managing the lifecycle of a single RFQ session.
///
/// States: OPEN -> QUOTES_PRESENTED -> NEGOTIATING -> EXECUTED | EXPIRED | CANCELLED. T-0357: a counter
/// moves OPEN (under `LIVE`) or QUOTES_PRESENTED to NEGOTIATING, and its end back to OPEN while quoting
/// is open ([#quotingOpen]), else QUOTES_PRESENTED (Feature 011 design "Counters").
///
/// T-0303 (Feature 011 RQ-3): the requester is shown each quote as it arrives (`LIVE`) or all of
/// them when quoting closes (`SEALED`), and under `LIVE` may accept one while quoting is still
/// open. Each invited dealer is "done" once it has passed, withdrawn or let its quote expire with
/// none live; when every dealer is done the RFQ ends at once (eager expiry), and the end of an RFQ
/// is told to the requester and to every dealer not done.
///
/// Pooled: once terminal, `reset()` clears all fields and the instance goes back to `RfqProcessorPool`.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the owning RfqEngine consumer thread.
public class RfqProcessor {

    /// T-0342: the refusal of an indicative quote on a request for tradeable quotes.
    static final String INDICATIVE_REFUSED =
        "Indicative quote refused: the request asked for tradeable quotes (QuoteType 1)";

    /// T-0308 (Rule RK-6): the text of a quote the venue withdraws.
    static final String WITHDRAWN_BY_VENUE = "Withdrawn by the venue";
    /// T-0308 (Rule RK-7): AUTO_BEST found no quote whose trade passes the risk checks.
    static final String NO_QUOTE_WITHIN_LIMITS = "No quote within the risk limits";
    /// ADR 065 (T-0310, section 6): an acceptance or counter answer on an RFQ whose risk check is pending.
    static final String SELECTION_IN_PROGRESS = "Selection in progress";

    /// T-0357 (Feature 011 design "Counters"): FIX 4.4's QuoteType 3, a quote answering a counter.
    static final int QUOTE_TYPE_COUNTER = 3;
    static final String COUNTER_TYPE_REFUSED = "QuoteType 3 (Counter) answers a counter";
    static final String INDICATIVE_ANSWER_REFUSED = "A counter is answered by a firm quote: QuoteType 0 is refused";
    static final String COUNTERED_HIT_REFUSED = "The quote is countered: await the dealer's answer";
    static final String NO_COUNTER_OUTSTANDING = "No counter outstanding on this quote";
    static final String COUNTER_NOT_TRADED = "The counter could not be traded";
    static final String COUNTER_NOT_TRADED_LOWER = "the counter could not be traded";
    static final String COUNTER_EXPIRED = "Counter expired: the quote stands";
    static final String COUNTER_OUTSTANDING = "Counter outstanding";

    /// T-0312 (RQ-12, Feature 011 design "Two-way requests and size disclosure").
    static final String SIDE_REQUIRED = "Side (54) is required on a two-way request: 1 (Buy) or 2 (Sell)";
    static final String TWO_WAY_AUTO_BEST_REFUSED = "A two-way request needs the requester's acceptance: the venue "
        + "executes against the best quote (AUTO_BEST)";
    static final String SIZE_NOT_SHOWN =
        "The size is not shown on this RFQ: quote without BidSize, OfferSize or OrderQty";

    private static final int[] NO_DEALERS = new int[0];

    private long rfqId;
    private int requesterSessionId;
    /// T-0307: the requester's account, from its QuoteRequest's Account (1); 0 when none.
    private int requesterAccountId;
    /// T-0308: the requester's firm, from its QuoteRequest (the session layer's, at the request), for
    /// the risk check; 0 when none.
    private int requesterFirmId;
    private int instrumentId;
    private int side;                         // RfqSide wire value
    private long requestedQuantity;
    /// When quoting closes (epoch ms, venue clock): on the invitations and the acknowledgement.
    private long windowCloseTimeEpochMs;
    private @Nullable RfqSessionState state;
    /// T-0357 (Feature 011 design "Counters"): the counter outstanding: the countered quote and its dealer
    /// (0 when none), the counter's price (its offer on a buy, its bid on a sell), and the session layer's
    /// reference of the requester's counter (its QuoteRespID).
    private int counterDealer;
    private long counterQuoteId;
    private long counterPrice;
    private long counterRef;
    /// T-0312: the side the outstanding counter trades, 0 buy or 1 sell: the request's on a one-way request,
    /// the one the counter named on a two-way request.
    private int counterSide;
    /// T-0357: whether quoting is still open, apart from the state: a counter under `LIVE` may come while
    /// it is, and the RFQ is `NEGOTIATING` then.
    private boolean quotingOpen;
    /// T-0357: the selection generation, raised on each arming of the selection timer and on entering
    /// `NEGOTIATING`; a selection timer of an older one is stale.
    private long selectionGeneration;
    /// T-0357: whether the selection timer is to be armed (the RFQ entered `QUOTES_PRESENTED`), and the
    /// reply window (a counter was taken), by the engine after the command.
    private boolean selectionDue;
    private boolean replyWindowDue;
    /// T-0308 (Rule RK-7): what the last AUTO_BEST search ([#findBest]) found besides its quote.
    private final AutoBestSearch search = new AutoBestSearch();

    /// T-0303: quotes are shown to the requester when quoting closes (`SEALED`), not as they
    /// arrive (`LIVE`). Unconfigured processors present sealed, as before T-0303.
    private boolean sealed = true;
    /// T-0303: the venue executes against the best quote when quoting closes (AUTO_BEST); the
    /// requester is shown no quote and may not accept one. ADR 065 (section 3): set at open, kept across a
    /// `REBUILD`; the engine's automatic selection and selection timer read it ([#autoBest()]).
    private boolean autoBest;
    /// T-0304 (Feature 011 Rule TE-4): how a quote's size is matched against the request: 0 EXACT
    /// (the default), 1 DEALER_QUANTITY, 2 MINIMUM.
    private int quantityPolicy;
    /// T-0304: the requester's own dealer id, when its session may also quote; never invited to
    /// its own RFQ. 0 when it has none.
    private int requesterDealerId;
    /// T-0342 (Feature 011 Rule QT-1): what the request asked for: 1 tradeable quotes only, 0
    /// indicative ones as well.
    private int requestedQuoteType = 1;

    private final QuoteCollector quoteCollector;
    private final QuoteTypeEnforcer quoteTypeEnforcer;
    /// T-0301: the dealers invited to this RFQ; only they may quote on it.
    private final int[] invitedDealers;
    /// T-0303: per invited dealer, whether it has passed, withdrawn or let its quote expire.
    private final boolean[] dealerDone;
    /// T-0303: per invited dealer, whether it has passed (a pass is final).
    private final boolean[] dealerPassed;
    private int invitedCount;
    /// T-0355: the firm of each invited dealer, the distinct firms invited, and what [#prepare] keeps
    /// for [#commit] or [#refusePrepared].
    private final int[] invitedFirmIds;
    private int invitedFirmCount;
    private long requestedExpireTimeMs;
    private int requesterParticipantId;
    /// T-0313 (RQ-13): the RFQ's disclosure model, resolved when it opens and kept for its life.
    private RfqDisclosure disclosure = RfqDisclosure.ANONYMOUS;
    /// T-0314 (RQ-14): what the RFQ's losing dealers learn, resolved when it opens and kept for its life.
    private RfqDealerFeedback feedback = RfqDealerFeedback.TRADED_AWAY;
    /// T-0312 (RQ-12): whether the RFQ's invitations tell dealers the size, resolved when it opens and kept
    /// for its life.
    private boolean showSize = true;
    /// T-0358 (design "Partial sizes"): the smallest size a quote may state and an acceptance take, resolved
    /// when it opens and kept for its life; 0 for none.
    private long minQuoteSize;
    /// T-0361: whether a quote's ValidUntilTime may fall after quoting closes; kept for the RFQ's life.
    private RfqQuoteLife quoteLife = RfqQuoteLife.PAST_CLOSE;
    /// T-0358: the size the outstanding counter trades, for the dealer's accept.
    private long counterQuantity;
    private int refusalReason;
    private String refusalText = "";
    /// T-0379: whether [#prepare]'s refusal is the list's, for a line of a list naming dealers.
    private boolean refusalIsTheLists;
    /// T-0355: the list the RFQ is a line of; 0 for a single request.
    private long listId;

    /// ADR 065 (T-0310): its window, the venue settings captured at its open and the deadlines it holds.
    private final RfqHeld held = new RfqHeld();
    /// ADR 065 (section 6): the trade held while its risk check is pending, and what waits for it.
    private final RfqSelection selection;
    /// ADR 065 (section 3): the run's most dealers on one RFQ (`market.rfq.max-dealers`), at most the
    /// processor's dealer slots.
    private int dealerLimit;

    /// T-0311: whom to invite.
    private final DealerCandidates dealerCandidates;

    /// T-0309 (RQ-9): this RFQ's best-execution record as it is captured; see [#finishBestExecution].
    private final BestExecutionLog bestExecution;

    /// Creates a processor with the given dealer capacity and quote type enforcer.
    ///
    /// @param maxDealers maximum concurrent dealers per RFQ
    /// @param quoteTypeEnforcerArg QuoteType validation policy
    public RfqProcessor(final int maxDealers, final QuoteTypeEnforcer quoteTypeEnforcerArg) {
        this.quoteCollector = new QuoteCollector(maxDealers);
        this.quoteTypeEnforcer = quoteTypeEnforcerArg;
        this.invitedDealers = new int[maxDealers];
        this.invitedFirmIds = new int[maxDealers];
        this.dealerDone = new boolean[maxDealers];
        this.dealerPassed = new boolean[maxDealers];
        this.dealerCandidates = new DealerCandidates(maxDealers);
        this.bestExecution = new BestExecutionLog(BestExecutionLog.defaultMaxQuotes(maxDealers), maxDealers);
        this.selection = new RfqSelection(maxDealers);
        this.dealerLimit = maxDealers;
        this.state = null; // uninitialized until open()
    }

    /// ADR 065 (T-0310, section 3): the run's most dealers on one RFQ; the processor invites at most this
    /// many, and never more than its dealer slots.
    ///
    /// @param maxDealers the run's `market.rfq.max-dealers`
    void dealerLimit(final int maxDealers) {
        this.dealerLimit = Math.max(1, Math.min(maxDealers, invitedDealers.length));
    }

    int dealerCapacity() {
        return invitedDealers.length;
    }

    /// T-0309 (RQ-9): the best-execution log's quote slots (`market.rfq.best-execution.max-quotes`)
    /// and what names this run in each record; at start-up only, while the processor is free.
    ///
    /// @param maxQuotes the quotes listed per RFQ, at least 1
    /// @param selectionStrategy the venue's quote-selection strategy's name
    /// @param venueStartTimeMs when this run of the RFQ engine started
    public void configureBestExecution(final int maxQuotes, final String selectionStrategy,
                                       final long venueStartTimeMs) {
        bestExecution.resize(maxQuotes);
        bestExecution.identify(selectionStrategy, venueStartTimeMs);
    }

    /// T-0309: what names this run in each record, the quote slots kept.
    ///
    /// @param selectionStrategy the venue's quote-selection strategy's name
    /// @param venueStartTimeMs when this run of the RFQ engine started
    void identifyBestExecution(final String selectionStrategy, final long venueStartTimeMs) {
        bestExecution.identify(selectionStrategy, venueStartTimeMs);
    }

    /// T-0309 (RQ-9, Feature 011 design "Where it is captured: the engine"): completes this RFQ's
    /// best-execution record in place, before [#reset] and while its quotes are intact: the ranks over
    /// the standing quotes, the cover, the counts, the dealers' participant ids. Allocates nothing.
    ///
    /// @param selector the venue's quote selector, for the strategy rank
    /// @param participantOf a dealer's participant id (the engine's), 0 when not known
    /// @param endTimeMs the ending command's time, when the RFQ recorded no end of its own
    /// @return `true` if the RFQ was opened and so has a record ([#bestExecution]); a refused request
    ///     has none
    public boolean finishBestExecution(final QuoteSelector selector, final IntUnaryOperator participantOf,
                                       final long endTimeMs) {
        if (!bestExecution.opened()) {
            return false;
        }
        long sizeCap = quantityPolicy == 2 /* MINIMUM */ ? requestedQuantity : Long.MAX_VALUE;
        bestExecution.finish(quoteCollector, selector, side, sizeCap, participantOf, endTimeMs);
        return true;
    }

    /// T-0309: this RFQ's best-execution record, complete once [#finishBestExecution] has run; reused
    /// by the next RFQ after [#reset].
    ///
    /// @return the record's view
    public RfqBestExecutionView bestExecution() {
        return bestExecution;
    }

    /// T-0309: the log itself, for tests.
    BestExecutionLog bestExecutionLog() {
        return bestExecution;
    }

    boolean autoBest() { return autoBest; }

    /// T-0303: how this RFQ runs; set by the engine before [#open]. T-0304 (Feature 011 Rule TE-4): with the
    /// quantity policy.
    ///
    /// @param sealedArg whether quotes are shown when quoting closes (`SEALED`) rather than as they arrive
    /// @param autoBestArg whether the venue executes against the best quote (AUTO_BEST)
    /// @param quantityPolicyArg 0 EXACT, 1 DEALER_QUANTITY, 2 MINIMUM
    public void configure(final boolean sealedArg, final boolean autoBestArg, final int quantityPolicyArg) {
        this.sealed = sealedArg;
        this.autoBest = autoBestArg;
        this.quantityPolicy = quantityPolicyArg;
    }

    /// Opens a new RFQ session from a QuoteRequest command, inviting every eligible dealer.
    ///
    /// @param command the QuoteRequest command
    /// @param dealerRouter resolves eligible dealers
    /// @param windowManager manages the quote collection window
    /// @param publisher outbound event publisher
    public void open(final RfqCommand command, final DealerRouter dealerRouter,
                     final QuoteWindowManager windowManager, final RfqEventPublisher publisher) {
        open(command, dealerRouter, dealer -> true, windowManager, publisher);
    }

    /// Opens a new RFQ session from a QuoteRequest command.
    ///
    /// T-0303: only the eligible dealers that are logged on are invited (api-contracts "RFQ over
    /// FIX 4.4", 10). The window closes at the request's ExpireTime when it gives one, capped by
    /// the window manager.
    ///
    /// @param command the QuoteRequest command
    /// @param dealerRouter resolves eligible dealers
    /// @param online whether a dealer is logged on
    /// @param windowManager manages the quote collection window
    /// @param publisher outbound event publisher
    public void open(final RfqCommand command, final DealerRouter dealerRouter, final IntPredicate online,
                     final QuoteWindowManager windowManager, final RfqEventPublisher publisher) {
        open(command, dealerRouter, online, NO_DEALERS, DealerPolicy.OPEN, windowManager, publisher);
    }

    /// Opens a new RFQ session from a QuoteRequest command, inviting the dealers Feature 011's design
    /// "Dealer selection" (T-0311, RQ-11) gives: the instrument's list (or every dealer logged on), the
    /// firms named or else those the requester firm's relationships allow, never the requester's own
    /// firm, filled firm by firm up to the capacity, within the instrument's bounds and Rule W-4.
    ///
    /// @param command the QuoteRequest command
    /// @param dealerRouter resolves eligible dealers
    /// @param online whether a dealer is logged on
    /// @param everyDealer the dealers logged on, for an instrument whose router answers
    ///     [DealerRouter#EVERY_DEALER]
    /// @param policy the firms behind the dealers, the relationships and the bounds
    /// @param windowManager manages the quote collection window
    /// @param publisher outbound event publisher
    public void open(final RfqCommand command, final DealerRouter dealerRouter, final IntPredicate online,
                     final int[] everyDealer, final DealerPolicy policy, final QuoteWindowManager windowManager,
                     final RfqEventPublisher publisher) {
        if (prepare(command, command.sessionId(), dealerRouter, online, everyDealer, policy)) {
            commit(windowManager, publisher, true);
        } else {
            refusePrepared(publisher);
        }
    }

    /// T-0355 (RQ-21): the first half of [#open]: every check and the choice of dealers, without
    /// publishing, opening a window or a best-execution record. A refusal is kept for
    /// [#refusePrepared]; an RFQ that passes is opened by [#commit]. ADR 065 (T-0310): for the requester
    /// `requester` (its RFQ participant number, the engine's), never invited to its own RFQ.
    ///
    /// @param command the QuoteRequest command, or a view of one line of a list
    /// @param requester the requester, as the engine knows it
    /// @param dealerRouter resolves eligible dealers
    /// @param online whether a dealer is logged on
    /// @param everyDealer the dealers logged on, for an instrument whose router answers
    ///     [DealerRouter#EVERY_DEALER]
    /// @param policy the firms behind the dealers, the relationships and the bounds
    /// @return `true` if the RFQ may open
    public boolean prepare(final RfqCommand command, final int requester, final DealerRouter dealerRouter,
                           final IntPredicate online, final int[] everyDealer, final DealerPolicy policy) {
        capture(command, requester, policy);
        // T-0312: under AUTO_BEST nothing can choose a two-way request's side; the line's own refusal.
        if (side == 2 && autoBest) {
            return fail(RfqEventPublisher.REJECT_OTHER, TWO_WAY_AUTO_BEST_REFUSED);
        }
        int[] resolved = dealerRouter.resolveEligibleDealers(instrumentId);
        if (DealerRouter.isNoDealerList(resolved)) {
            // T-0352: with market.rfq.no-dealer-list REJECT, an instrument naming no list is refused.
            return fail(RfqEventPublisher.REJECT_NO_MARKET, "No dealer list for this instrument");
        }
        boolean listed = !DealerRouter.isEveryDealer(resolved);
        int[] dealers = listed ? resolved : everyDealer;
        int requesterFirm = command.firmId();
        // T-0379 (design "Lists", "Named dealers on a list"): on a line of a list naming dealers, a
        // refusal that follows from the named firms alone is the list's, checked first; one that
        // depends on the instrument's list or on who is logged on is the line's.
        if (command.namedDealerCount() > 0 && !namedDealersPass(command, requesterFirm, listed, dealers, policy)) {
            return false;
        }
        dealerCandidates.collect(command, dealers, requesterSessionId, requesterDealerId, requesterFirm, online,
            policy);
        long invited = dealerCandidates.invite(rfqId, dealerLimit, invitedDealers, dealerDone, dealerPassed);
        invitedCount = (int) (invited >>> 16);
        return invitedPass((int) (invited & 0xFFFF), policy);
    }

    /// T-0355: the request's terms and the instrument's policy, kept for the RFQ's life; the refusal
    /// and the invitations cleared.
    private void capture(final RfqCommand command, final int requester, final DealerPolicy policy) {
        this.rfqId = command.rfqId();
        this.requesterSessionId = requester;
        this.requesterAccountId = command.accountId();
        this.requesterFirmId = command.firmId();
        selection.requester(requesterFirmId, requesterAccountId);
        this.instrumentId = command.instrumentId();
        this.side = command.side();
        this.requestedQuantity = command.quantity();
        this.requesterDealerId = command.dealerId();
        this.requestedQuoteType = quoteTypeEnforcer.requestedQuoteType(command);
        this.requestedExpireTimeMs = command.expireTimeMs();
        this.requesterParticipantId = command.participantId() != 0 ? command.participantId() : requester;
        this.disclosure = policy.disclosure(command.instrumentId());
        this.feedback = policy.dealerFeedback(command.instrumentId());
        this.showSize = policy.showsSize(command.instrumentId());
        this.minQuoteSize = policy.minQuoteSize(command.instrumentId());
        this.quoteLife = policy.quoteLife(command.instrumentId());
        held.window(policy.windowType(command.instrumentId()), policy.windowDurationMs(command.instrumentId()),
            policy.windowMinDealers(command.instrumentId()));
        this.refusalReason = 0;
        this.refusalText = "";
        this.refusalIsTheLists = false;
        invitedCount = 0;
        invitedFirmCount = 0;
    }

    /// T-0379: the checks of a request naming dealers: the list's refusals (from the named firms alone)
    /// first, then the line's (a named firm with no dealer on the instrument's list).
    private boolean namedDealersPass(final RfqCommand command, final int requesterFirm, final boolean listed,
                                     final int[] dealers, final DealerPolicy policy) {
        int named = command.namedDealerCount();
        int max = policy.maxDealers(instrumentId);
        if (named > max) {
            return failForTheList(RfqEventPublisher.REJECT_NO_MARKET,
                "More dealers named (" + named + ") than this instrument's maximum (" + max + ")");
        }
        for (int i = 0; i < named; i++) {
            int firm = command.namedDealer(i);
            if (!DealerChoice.mayAsk(firm, requesterFirm, policy)) {
                return failForTheList(RfqEventPublisher.REJECT_NOT_AUTHORIZED,
                    "Dealer firm " + firm + " may not be asked");
            }
        }
        int namedMin = policy.minDealers(instrumentId);
        if (named < namedMin) {
            return failForTheList(RfqEventPublisher.REJECT_NO_MARKET,
                "Fewer dealers than this instrument's minimum (" + namedMin + "): " + named + " can be asked");
        }
        // T-0313 (Feature 011 design "Disclosure models"): an anonymous request names enough firms.
        int anonymousMin = policy.anonymousMinDealers(instrumentId);
        if (disclosure == RfqDisclosure.ANONYMOUS && named < anonymousMin) {
            return failForTheList(RfqEventPublisher.REJECT_NO_MARKET,
                DealerChoice.tooFewForAnonymity(named, anonymousMin));
        }
        if (named > 1 && policy.singleDealerWindow(instrumentId)) {
            return failForTheList(RfqEventPublisher.REJECT_OTHER,
                "FIRST_RESPONSE window type requires a single-dealer RFQ");
        }
        for (int i = 0; i < named; i++) {
            int firm = command.namedDealer(i);
            if (listed && !DealerChoice.hasListedDealer(firm, dealers, policy)) {
                return fail(RfqEventPublisher.REJECT_NOT_AUTHORIZED, "Dealer firm " + firm + " may not be asked");
            }
        }
        return true;
    }

    /// The checks on the dealers invited, of `firms` firms: the line's refusals, since who is logged
    /// on decides them. An RFQ that passes keeps each invited dealer's firm.
    private boolean invitedPass(final int firms, final DealerPolicy policy) {
        // T-0302 (Feature 011 Rule RF-7): an RFQ no dealer may answer is refused, not opened.
        if (invitedCount == 0) {
            return fail(RfqEventPublisher.REJECT_NO_MARKET, "No eligible dealers for this instrument");
        }
        int min = policy.minDealers(instrumentId);
        if (firms < min) {
            return fail(RfqEventPublisher.REJECT_NO_MARKET,
                "Fewer dealers than this instrument's minimum (" + min + "): " + firms + " can be asked");
        }
        // T-0313: an anonymous request reaches enough firms; who is logged on decides, so it is the line's.
        int anonymousMin = policy.anonymousMinDealers(instrumentId);
        if (disclosure == RfqDisclosure.ANONYMOUS && firms < anonymousMin) {
            return fail(RfqEventPublisher.REJECT_NO_MARKET, DealerChoice.tooFewForAnonymity(firms, anonymousMin));
        }
        if (firms > 1 && policy.singleDealerWindow(instrumentId)) {
            return fail(RfqEventPublisher.REJECT_OTHER, "FIRST_RESPONSE window type requires a single-dealer RFQ");
        }
        invitedFirmCount = firms;
        for (int i = 0; i < invitedCount; i++) {
            invitedFirmIds[i] = policy.firmOf(invitedDealers[i]);
        }
        return true;
    }

    /// T-0355: the second half of [#open], after [#prepare] passed: the RFQ opens, its window and its
    /// best-execution record with it, and the requester is told; the dealers are invited too unless
    /// `inviteNow` is `false`, when the engine invites them itself ([#publishInvitation]).
    ///
    /// @param windowManager manages the quote collection window
    /// @param publisher outbound event publisher
    /// @param inviteNow whether to publish the invitations here
    public void commit(final QuoteWindowManager windowManager, final RfqEventPublisher publisher,
                       final boolean inviteNow) {
        this.state = RfqSessionState.OPEN;
        this.quotingOpen = true;
        this.windowCloseTimeEpochMs = windowManager.openWindow(rfqId, instrumentId, held.windowType(),
            held.windowDurationMs(), requestedExpireTimeMs, publisher.commandTimeMs());
        // T-0309: the log opens only here; a refused request makes no record.
        bestExecution.open(rfqId, instrumentId, side, requestedQuantity, requestedQuoteType, requesterParticipantId,
            requesterFirmId, requesterAccountId,
            autoBest ? RfqBestExecutionView.MODE_AUTO_BEST : RfqBestExecutionView.MODE_EXPLICIT,
            sealed ? RfqBestExecutionView.PRESENTATION_SEALED : RfqBestExecutionView.PRESENTATION_LIVE,
            invitedFirmCount, publisher.commandTimeMs());
        for (int i = 0; i < invitedCount; i++) {
            bestExecution.invite(invitedDealers[i], invitedFirmIds[i]);
        }
        publisher.publishRequestAccepted(requesterSessionId, rfqId, instrumentId, windowCloseTimeEpochMs);
        if (inviteNow) {
            for (int i = 0; i < invitedCount; i++) {
                invite(i, 0, 0, publisher);
            }
        }
    }

    /// T-0355: refuses the request [#prepare] refused: QuoteRequestReject, and the RFQ ends unopened.
    ///
    /// @param publisher outbound event publisher
    public void refusePrepared(final RfqEventPublisher publisher) {
        refuse(publisher, refusalReason, refusalText);
    }

    /// T-0355: ends an RFQ that [#prepare] passed or refused without telling anyone, for a list
    /// refused as a whole; the engine then releases it unopened.
    public void abandon() {
        invitedCount = 0;
        this.state = RfqSessionState.CANCELLED;
    }

    /// T-0355: the QuoteRequestRejectReason (658) of the refusal [#prepare] made.
    ///
    /// @return the reason, or 0 when it passed
    public int refusalReason() {
        return refusalReason;
    }

    /// T-0355: the Text of the refusal [#prepare] made.
    ///
    /// @return the text, or empty when it passed
    public String refusalText() {
        return refusalText;
    }

    /// T-0379 (design "Lists", "Named dealers on a list"): whether the refusal [#prepare] made is the
    /// list's rather than the line's: on a request naming dealers, one that follows from the named
    /// firms alone (a firm the requester may not ask; more named than the instrument's maximum, fewer
    /// than its minimum, more than one under Rule W-4). Only a line of a list acts on it.
    ///
    /// @return `true` when the refusal refuses the line's list as a whole
    public boolean refusalIsTheLists() {
        return refusalIsTheLists;
    }

    /// T-0355: the number of dealers invited, after [#prepare].
    ///
    /// @return the count
    public int invitedCount() {
        return invitedCount;
    }

    /// T-0355: the dealer invited at `index`, after [#prepare].
    ///
    /// @param index from 0 to [#invitedCount] less one
    /// @return the dealer's id
    public int invitedDealer(final int index) {
        return invitedDealers[index];
    }

    /// T-0355: publishes the invitation of the dealer at `index` as the event at `groupIndex` of a
    /// group of `groupSize` (the dealer's lines of a list whose dealers get one QuoteRequest).
    ///
    /// @param index the dealer's index among the invited
    /// @param groupIndex the event's place in the group
    /// @param groupSize the group's size
    /// @param publisher outbound event publisher
    public void publishInvitation(final int index, final int groupIndex, final int groupSize,
                                  final RfqEventPublisher publisher) {
        invite(index, groupIndex, groupSize, publisher);
    }

    /// T-0312: every invitation is published here, with the true size and, when the RFQ hides it, the
    /// flag that leaves OrderQty out (`RfqEvent.INVITATION_SIZE_HIDDEN`).
    private void invite(final int index, final int groupIndex, final int groupSize,
                        final RfqEventPublisher publisher) {
        publisher.publishInvitation(invitedDealers[index], rfqId, instrumentId, side, requestedQuantity,
            windowCloseTimeEpochMs, requestedQuoteType, groupIndex, groupSize, requesterWhileQuoting(), !showSize);
    }

    /// T-0312 (RQ-12): whether the RFQ's invitations tell dealers the size, from [#prepare] on.
    ///
    /// @return `true` when the size is shown
    public boolean showsSize() {
        return showSize;
    }

    /// T-0355: the list the RFQ is a line of; 0 for a single request.
    ///
    /// @return the list's id, or 0
    public long listId() {
        return listId;
    }

    /// T-0355: sets the list the RFQ is a line of, before [#prepare].
    ///
    /// @param listIdArg the list's id, or 0
    public void listId(final long listIdArg) {
        this.listId = listIdArg;
    }

    /// T-0313 (RQ-13): the RFQ's disclosure model, from [#prepare] on.
    ///
    /// @return the model
    public RfqDisclosure disclosure() {
        return disclosure;
    }

    /// T-0313: the requester's participant id when the model names it while quoting, else 0.
    private int requesterWhileQuoting() {
        return disclosure.namesWhileQuoting() ? requesterParticipantId : 0;
    }

    /// T-0313: the dealer's participant id when the model names it while quoting, else 0.
    private int dealerWhileQuoting(final int dealer, final RfqEventPublisher publisher) {
        return disclosure.namesWhileQuoting() ? publisher.participantOf(dealer) : 0;
    }

    private boolean failForTheList(final int reason, final String text) {
        fail(reason, text);
        this.refusalIsTheLists = true;
        return false;
    }

    private boolean fail(final int reason, final String text) {
        invitedCount = 0;
        this.refusalReason = reason;
        this.refusalText = text;
        return false;
    }

    private void refuse(final RfqEventPublisher publisher, final int reason, final String text) {
        invitedCount = 0;
        this.state = RfqSessionState.CANCELLED;
        publisher.publishRequestRejected(requesterSessionId, rfqId, instrumentId, reason, text);
    }

    /// T-0301: whether the dealer was invited to quote on this RFQ.
    ///
    /// @param dealerSessionId the id the engine knows the dealer by
    /// @return `true` if invited
    public boolean isInvited(final int dealerSessionId) {
        return indexOf(dealerSessionId) >= 0;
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

    /// T-0303: when quoting closes (epoch ms, venue clock).
    ///
    /// @return the window's close
    public long windowCloseTimeEpochMs() {
        return windowCloseTimeEpochMs;
    }

    /// T-0361: whether this RFQ refuses a quote's ValidUntilTime after quoting's close (its quote life,
    /// resolved when it opened, is [RfqQuoteLife#END_AT_CLOSE]).
    ///
    /// @return `true` if a quote must end by quoting's close
    public boolean quotesEndAtClose() {
        return quoteLife.endsAtClose();
    }

    /// T-0303: whether the requester sees the quotes now: under `LIVE` as they arrive, under
    /// `SEALED` once quoting has closed; never under AUTO_BEST.
    ///
    /// @return `true` when the requester has been, or is being, shown the live quotes
    public boolean quotesVisibleToRequester() {
        return !autoBest && (!sealed || !quotingOpen);
    }

    /// T-0303: whether the selection timeout is to be armed now; T-0357: each time the RFQ enters
    /// `QUOTES_PRESENTED`, the first time and on each return from a counter, with a new selection
    /// generation ([#selectionGeneration]), which the timer carries.
    ///
    /// @return `true` when the engine should arm it
    public boolean takeSelectionDue() {
        if (!selectionDue || state != RfqSessionState.QUOTES_PRESENTED) {
            return false;
        }
        selectionDue = false;
        selectionGeneration++;
        return true;
    }

    /// T-0357: the current selection generation; a selection timer of another is stale.
    ///
    /// @return the generation
    public long selectionGeneration() {
        return selectionGeneration;
    }

    /// T-0357: whether a counter was just taken, so that the engine arms its reply window on
    /// [#counterQuoteId].
    ///
    /// @return `true` once per counter
    public boolean takeReplyWindowDue() {
        if (!replyWindowDue || state != RfqSessionState.NEGOTIATING) {
            replyWindowDue = false;
            return false;
        }
        replyWindowDue = false;
        return true;
    }

    /// T-0357: whether quoting is still open, whatever the state (a counter under `LIVE` may come while it is).
    ///
    /// @return `true` while quoting is open
    boolean quotingOpen() {
        return quotingOpen;
    }

    /// T-0357: the countered quote, while a counter is outstanding; 0 otherwise.
    ///
    /// @return the quote id, or 0
    public long counterQuoteId() {
        return counterQuoteId;
    }

    /// Processes an incoming Quote from a dealer.
    ///
    /// @param command the Quote command
    /// @param windowManager manages the quote collection window
    /// @param publisher outbound event publisher
    /// @param allowDealerQuoteUpdate whether quote replacement is allowed
    /// @param quantityMatchingPolicy 0=EXACT, 1=DEALER_QUANTITY, 2=MINIMUM
    /// @return `true` if the quote was accepted
    public boolean onQuote(final RfqCommand command, final QuoteWindowManager windowManager,
                           final RfqEventPublisher publisher,
                           final boolean allowDealerQuoteUpdate, final int quantityMatchingPolicy) {
        return onQuote(command, command.sessionId(), command.quoteId(), windowManager, publisher,
            allowDealerQuoteUpdate, quantityMatchingPolicy);
    }

    /// ADR 065 (T-0310): as [#onQuote(RfqCommand, QuoteWindowManager, RfqEventPublisher, boolean, int)], from
    /// the dealer `dealer` (its RFQ participant number), the quote under the venue's id `quoteId`, which the
    /// engine gave it.
    ///
    /// @param command the Quote command
    /// @param dealer the dealer, as the engine knows it
    /// @param quoteId the venue's id for the quote
    /// @param windowManager manages the quote collection window
    /// @param publisher outbound event publisher
    /// @param allowDealerQuoteUpdate whether quote replacement is allowed
    /// @param quantityMatchingPolicy 0=EXACT, 1=DEALER_QUANTITY, 2=MINIMUM
    /// @return `true` if the quote was accepted
    public boolean onQuote(final RfqCommand command, final int dealer, final long quoteId,
                           final QuoteWindowManager windowManager, final RfqEventPublisher publisher,
                           final boolean allowDealerQuoteUpdate, final int quantityMatchingPolicy) {
        int slot = indexOf(dealer);
        if (slot < 0) {
            publisher.publishQuoteStatusUpdate(dealer, rfqId,
                quoteId, 5 /* Rejected */, "Not invited to quote on this RFQ");
            return false;
        }
        // T-0357: the countered dealer's quote, while its counter is outstanding, is its re-quote; it is
        // taken whether or not quoting is still open. Other quotes only while quoting is open.
        boolean answer = state == RfqSessionState.NEGOTIATING && dealer == counterDealer;
        if (isTerminal() || (!quotingOpen && !answer)) {
            publisher.publishQuoteStatusUpdate(dealer, rfqId, quoteId, 5 /* Rejected */,
                "Quote window has closed");
            return false;
        }

        int quoteType = quoteTypeEnforcer.enforceQuoteType(command);
        String refusal = RfqRefusals.quoteType(quoteType, answer, requestedQuoteType);
        if (refusal == null) {
            refusal = RfqRefusals.quoteTerms(command, quantityMatchingPolicy, showSize, side, requestedQuantity,
                minQuoteSize);
        }
        if (refusal != null) {
            publisher.publishQuoteStatusUpdate(dealer, rfqId, quoteId, 5 /* Rejected */, refusal);
            return false;
        }
        return takeQuote(command, dealer, quoteId, slot, quoteType, answer, windowManager, publisher,
            allowDealerQuoteUpdate);
    }

    /// Takes a quote that passed [#onQuote]'s checks, unless the collector refuses it.
    private boolean takeQuote(final RfqCommand command, final int dealer, final long quoteId, final int slot,
                              final int quoteType, final boolean answer, final QuoteWindowManager windowManager,
                              final RfqEventPublisher publisher, final boolean allowDealerQuoteUpdate) {
        long orderQty = command.quantity();
        // T-0312: a side without a size is for the requested size (api-contracts, Quote: "Absent: the
        // requested quantity"); T-0358: each side on its own, and the quote ranked by the requester's side.
        long statedBid = QuoteSizes.stated(command.bidQuantity(), orderQty);
        long statedOffer = QuoteSizes.stated(command.askQuantity(), orderQty);
        long bidSize = QuoteSizes.taken(statedBid, requestedQuantity);
        long offerSize = QuoteSizes.taken(statedOffer, requestedQuantity);
        long size = side == 0 ? offerSize : side == 1 ? bidSize : Math.max(bidSize, offerSize);

        QuoteEntry previous = quoteCollector.liveQuoteOf(dealer);
        long previousId = previous != null ? previous.quoteId() : 0L;
        boolean accepted = quoteCollector.addOrReplace(
            dealer, quoteId, command.bidPrice(),
            command.askPrice(), size, quoteType,
            command.expireTimeMs(), allowDealerQuoteUpdate || answer);

        if (!accepted) {
            publisher.publishQuoteStatusUpdate(dealer, rfqId,
                quoteId, 5 /* Rejected */,
                quoteCollector.lastRejectReason());
            return false;
        }
        dealerDone[slot] = false;
        bestExecution.quoteAccepted(dealer, quoteId, quoteType, command.bidPrice(), command.askPrice(),
            bidSize, offerSize, command.expireTimeMs(), publisher.commandTimeMs());
        // T-0307: the dealer's account goes with the quote it is on, revised with it; T-0358: and each side's
        // sizes.
        QuoteEntry taken = quoteCollector.getByQuoteId(quoteId);
        if (taken != null) {
            taken.accountId(command.accountId());
            taken.sizes(bidSize, offerSize, statedBid, statedOffer);
        }
        publisher.publishQuoteStatusUpdate(dealer, rfqId,
            quoteId, 0 /* Accepted */, null);
        // T-0357: a re-quote ends the counter; the requester is shown it with its counter's QuoteRespID.
        long answered = 0L;
        if (answer) {
            answered = counterRef;
            endCounter(publisher, null);
        }

        // T-0303: under LIVE, and once quoting has closed, the requester sees each quote as it
        // arrives; a revision replaces the quote it was shown.
        if (quotesVisibleToRequester()) {
            showTaken(previousId, quoteId, answered, publisher);
        }

        if (quotingOpen && windowManager.onQuoteReceived(rfqId, held.windowType(), held.windowMinDealers(),
                quoteCollector.tradeableQuoteCount())) {
            closeWindowOnQuote(publisher);
        }
        return true;
    }

    /// Quoting closes on a quote received; ADR 065 (section 6): it waits while a risk check is pending.
    private void closeWindowOnQuote(final RfqEventPublisher publisher) {
        if (selection.pending()) {
            selection.await(new RfqSelection.Waiting(RfqSelection.WAIT_WINDOW_CLOSE, publisher.commandTimeMs(), null,
                0, 0L, false, ""));
        } else {
            closeWindow(publisher);
        }
    }

    /// T-0303: shows the requester a quote just taken, replacing the dealer's previous one when the
    /// quote revised it; `answered` is the counter's reference when the quote answers one, else 0.
    private void showTaken(final long previousId, final long quoteId, final long answered,
                           final RfqEventPublisher publisher) {
        if (previousId != 0L && previousId != quoteId) {
            publisher.publishQuoteStatusUpdate(requesterSessionId, rfqId, previousId,
                RfqEventPublisher.QS_REMOVED_FROM_MARKET, "Quote revised by the dealer");
        }
        QuoteEntry shown = quoteCollector.getByQuoteId(quoteId);
        if (shown != null) {
            present(shown, publisher, answered);
        }
    }

    /// Closes the quote window. Transitions to QUOTES_PRESENTED or EXPIRED.
    ///
    /// T-0302 (Rule QP-2): on QUOTES_PRESENTED the requester is shown every live quote, each as a
    /// Quote (35=S) under the venue's QuoteID. T-0303: only under `SEALED`; under `LIVE` it has
    /// seen them already, and under AUTO_BEST it sees none.
    void closeWindow(final RfqEventPublisher publisher) {
        boolean shownAlready = quotesVisibleToRequester();
        this.quotingOpen = false;
        bestExecution.quotingClosed(publisher.commandTimeMs());
        if (quoteCollector.tradeableQuoteCount() == 0) {
            endRfq(RfqSessionState.EXPIRED, RfqEventPublisher.QS_EXPIRED, "No tradeable quotes received", publisher);
            noticeToEveryDealer(publisher, RfqEventPublisher.RESP_EXPIRED, RfqEventPublisher.QS_EXPIRED,
            "No tradeable quotes received");
            return;
        }
        // T-0357: quoting closing during a counter leaves the RFQ negotiating; the counter needed the
        // quotes shown, so there is nothing to present.
        if (state == RfqSessionState.NEGOTIATING) {
            return;
        }
        this.state = RfqSessionState.QUOTES_PRESENTED;
        this.selectionDue = true;
        if (!shownAlready && !autoBest) {
            for (final Quote quote : quoteCollector.collectAllActiveQuotes()) {
                present((QuoteEntry) quote, publisher);
            }
        }
    }

    /// Handles HIT_LIFT from the requester (QuoteResponse 694=1).
    ///
    /// - T-0303: under `LIVE` a quote may be accepted while quoting is open; under `SEALED` only once it
    ///   has closed; under AUTO_BEST never. A quote past its ValidUntilTime cannot be accepted.
    /// - T-0308 (Rule RK), ADR 065 (T-0310, section 6): both sides' risk is checked before the trade: the
    ///   trade is held ([#selection]) until the engine's check is answered ([#executeHeld], [#refuseHeld]).
    /// - T-0312 (RQ-12): `responseSide` is the side the hit named: on a two-way request the side the
    ///   requester takes, required; on a one-way request the request's side (the session layer has checked
    ///   it).
    /// - T-0358 (design "Partial sizes"): `quantity` is the hit's OrderQty, at least the smaller of the
    ///   minimum and the quote's tradeable size on the side taken, and at most that size; 0 for the
    ///   tradeable size.
    ///
    /// @param quoteId the quote to execute against
    /// @param publisher outbound event publisher
    /// @param nowMs the venue's time (epoch ms), or 0 not to check the quote's validity
    /// @param responseRef the session layer's reference of the acceptance, echoed on its answer
    /// @param responseSide the hit's Side: [RfqCommand#RESPONSE_SIDE_BUY], [RfqCommand#RESPONSE_SIDE_SELL] or
    ///     [RfqCommand#RESPONSE_SIDE_NONE]
    /// @param quantity the hit's OrderQty, or 0
    public void onHitLift(final long quoteId, final RfqEventPublisher publisher,
                          final long nowMs, final long responseRef, final int responseSide,
                          final long quantity) {
        // T-0312: the side the requester takes; a refusal names the side the hit named.
        int tradeSide = tradeSideOf(responseSide);
        int refusalSide = tradeSide >= 0 ? tradeSide : side;
        String refusal = RfqRefusals.acceptance(autoBest, tradeSide, state, sealed);
        if (refusal != null) {
            refuseAcceptance(quoteId, responseRef, refusal, refusalSide, publisher);
            return;
        }

        QuoteEntry quote = quoteCollector.getByQuoteId(quoteId);
        if (quote == null || !quote.isTradeable()) {
            refuseAcceptance(quoteId, responseRef, "Quote no longer active", refusalSide, publisher);
            return;
        }
        if (RfqRefusals.expiredAt(quote, nowMs)) {
            refuseAcceptance(quoteId, responseRef, "Quote no longer active: its ValidUntilTime has passed",
                refusalSide, publisher);
            onQuoteExpired(quoteId, publisher);
            return;
        }

        if (state == RfqSessionState.NEGOTIATING && quoteId == counterQuoteId) {
            refuseAcceptance(quoteId, responseRef, COUNTERED_HIT_REFUSED, refusalSide, publisher);
            return;
        }
        hitQuote(quote, tradeSide, quantity, publisher, responseRef);
    }

    /// [#onHitLift] on a live, tradeable quote not under counter: its price and the size, then the trade
    /// held for its risk check. `tradeSide` is the side the requester takes, so also the refusal's side.
    private void hitQuote(final QuoteEntry quote, final int tradeSide, final long quantity,
                          final RfqEventPublisher publisher, final long responseRef) {
        long quoteId = quote.quoteId();
        int refusalSide = tradeSide;
        long execPrice = resolveExecPrice(quote, tradeSide);
        // T-0302: nothing executes at price 0, nor on a side the quote does not offer.
        if (execPrice <= 0) {
            refuseAcceptance(quoteId, responseRef, "The quote has no price on the side the requester trades",
                refusalSide, publisher);
            return;
        }
        // T-0358: the acceptance's OrderQty, at most the quote's tradeable size and at least the minimum.
        long tradeable = resolveExecQuantity(quote, tradeSide);
        String sizeRefusal = QuoteSizes.acceptanceRefusal(quantity, tradeable, minQuoteSize);
        if (sizeRefusal != null) {
            refuseAcceptance(quoteId, responseRef, sizeRefusal, refusalSide, publisher);
            return;
        }
        long execQty = QuoteSizes.toTrade(quantity, tradeable);
        selection.hold(RfqSelection.HIT, quote, execPrice, execQty, tradeSide, responseRef, 0L, refusalSide);
    }

    /// T-0308 (Rule RK-6): after a trade the risk check refused with `verdict`, a quote whose dealer
    /// can't trade (or, under `WITHDRAW_QUOTE`, whose trade the dealer's limits refused) is withdrawn by
    /// the venue, and the RFQ settled.
    private void withdrawOnDealerRefusal(final int verdict, final QuoteEntry quote,
                                         final RfqEventPublisher publisher) {
        if (verdict == RfqCommand.RISK_DEALER_BLOCKED
                || (verdict == RfqCommand.RISK_DEALER_LIMIT && held.withdrawOnDealerLimit())) {
            withdrawByVenue(quote, publisher);
            afterQuoteGone(publisher, "No tradeable quotes remaining");
        }
    }

    /// T-0357 (Feature 011 design "Counters", Rule NEG): the requester counters a quote it was shown,
    /// once quoting has closed or, under `LIVE`, while it is open. The counter is passed on to the
    /// quote's dealer alone (QuoteResponse 2: its price, the side it trades, and the size unless the RFQ
    /// hides it; T-0312: on a two-way request the side the counter names, required); the RFQ is
    /// `NEGOTIATING` until the dealer answers, the quote goes, or the reply window passes. One counter at a
    /// time, one per dealer. A refusal is a QuoteStatusReport 5 to the
    /// requester carrying its counter's QuoteRespID.
    ///
    /// @param command the counter: the quote, the price in `askPrice` on a buy and `bidPrice` on a sell,
    ///     the side named ([RfqCommand#responseSide]), the size or 0
    /// @param ref the counter's reference (ADR 065: the engine's), echoed on its answers
    /// @param publisher outbound event publisher
    /// @param allowNegotiation whether negotiation is enabled
    /// @param nowMs the venue's time (epoch ms), or 0 not to check the quote's validity
    public void onCounter(final RfqCommand command, final long ref, final RfqEventPublisher publisher,
                          final boolean allowNegotiation, final long nowMs) {
        String refusal = RfqRefusals.counter(allowNegotiation, autoBest, state, sealed);
        if (refusal != null) {
            refuseCounter(ref, refusal, publisher);
            return;
        }
        long targetQuoteId = command.quoteId();
        QuoteEntry quote = quoteCollector.getByQuoteId(targetQuoteId);
        if (quote == null || !quote.isActive()) {
            refuseCounter(ref, "Quote no longer active", publisher);
            return;
        }
        if (!quote.isTradeable()) {
            refuseCounter(ref, "Cannot counter an indicative quote", publisher);
            return;
        }
        if (RfqRefusals.expiredAt(quote, nowMs)) {
            refuseCounter(ref, "Quote no longer active: its ValidUntilTime has passed", publisher);
            onQuoteExpired(targetQuoteId, publisher);
            return;
        }
        if (quoteCollector.wasCountered(quote.dealerSessionId())) {
            refuseCounter(ref, "A dealer is countered once per RFQ", publisher);
            return;
        }
        counterQuote(command, ref, quote, publisher);
    }

    /// [#onCounter] on a live, tradeable quote whose dealer was not countered yet: the side, the price and
    /// the size checked, then the counter passed on and the RFQ negotiating.
    private void counterQuote(final RfqCommand command, final long ref, final QuoteEntry quote,
                              final RfqEventPublisher publisher) {
        long targetQuoteId = command.quoteId();
        // T-0312: on a two-way request the counter names the side it trades; its price is that side's.
        int tradeSide = tradeSideOf(command.responseSide());
        if (tradeSide < 0) {
            refuseCounter(ref, SIDE_REQUIRED, publisher);
            return;
        }
        long price = tradeSide == 0 ? command.askPrice() : command.bidPrice();
        if (price <= 0) {
            refuseCounter(ref, "The counter has no price on the side the requester trades", publisher);
            return;
        }
        // T-0358: a counter may be for part of the quote, at least the minimum.
        long size = resolveExecQuantity(quote, tradeSide);
        String sizeRefusal = QuoteSizes.acceptanceRefusal(command.quantity(), size, minQuoteSize);
        if (sizeRefusal != null) {
            refuseCounter(ref, sizeRefusal, publisher);
            return;
        }
        long counterSize = QuoteSizes.toTrade(command.quantity(), size);

        this.state = RfqSessionState.NEGOTIATING;
        this.counterDealer = quote.dealerSessionId();
        this.counterQuoteId = targetQuoteId;
        this.counterPrice = price;
        this.counterSide = tradeSide;
        this.counterQuantity = counterSize;
        this.counterRef = ref;
        this.replyWindowDue = true;
        // The selection timer is suspended while negotiating: one armed before is stale from now on.
        this.selectionDue = false;
        this.selectionGeneration++;
        held.selectionDeadlineMs(0L);
        quoteCollector.markCountered(quote.dealerSessionId());
        // T-0312: one price on the side the counter trades; no size when the RFQ hides it. T-0358: unless the
        // counter is for part of the quote, a size the dealer must know and the requester chose to tell.
        publisher.publishCounter(quote.dealerSessionId(), rfqId, targetQuoteId, instrumentId, tradeSide, price,
            0L, showSize || counterSize < size ? counterSize : 0L);
    }

    /// T-0357: the countered dealer accepts the counter (its QuoteResponse 1 on its own quote): the trade
    /// is done at the counter's price, both sides' risk checked first (Rule RK) as on a hit: ADR 065
    /// (T-0310), the trade is held ([#selection]) until the engine's check is answered.
    ///
    /// @param dealer the id the engine knows the dealer by
    /// @param quoteId the dealer's quote named
    /// @param price the Price (44) the dealer sent, or 0
    /// @param dealerRef the session layer's reference of the dealer's QuoteRespID, or 0
    /// @param nowMs the venue's time (epoch ms), or 0 not to check the quote's validity
    /// @param publisher outbound event publisher
    public void onCounterAccepted(final int dealer, final long quoteId, final long price, final long dealerRef,
                                  final long nowMs, final RfqEventPublisher publisher) {
        if (!isCounterOf(dealer, quoteId)) {
            refuseDealerAnswer(dealer, quoteId, NO_COUNTER_OUTSTANDING, publisher);
            return;
        }
        if (price > 0 && price != counterPrice) {
            refuseDealerAnswer(dealer, quoteId, "Price (44) is not the counter's price", publisher);
            return;
        }
        QuoteEntry quote = quoteCollector.getByQuoteId(quoteId);
        if (quote == null || !quote.isTradeable()) {
            refuseDealerAnswer(dealer, quoteId, NO_COUNTER_OUTSTANDING, publisher);
            return;
        }
        if (RfqRefusals.expiredAt(quote, nowMs)) {
            refuseDealerAnswer(dealer, quoteId, "Quote no longer active: its ValidUntilTime has passed", publisher);
            onQuoteExpired(quoteId, publisher);
            return;
        }
        // T-0358: the counter's size.
        selection.hold(RfqSelection.COUNTER, quote, counterPrice, counterQuantity, counterSide, counterRef,
            dealerRef, counterSide);
    }

    /// T-0357: the countered dealer declines the counter (its QuoteResponse 6 on its own quote): the counter
    /// ends and its quote stands at its own price.
    ///
    /// @param dealer the id the engine knows the dealer by
    /// @param quoteId the dealer's quote named
    /// @param publisher outbound event publisher
    public void onCounterDeclined(final int dealer, final long quoteId, final RfqEventPublisher publisher) {
        if (!isCounterOf(dealer, quoteId)) {
            refuseDealerAnswer(dealer, quoteId, NO_COUNTER_OUTSTANDING, publisher);
            return;
        }
        endCounter(publisher, "Counter declined: the quote stands");
    }

    /// T-0357: a dealer answered a counter on an RFQ that has ended: QuoteStatusReport 5 about its quote.
    ///
    /// @param publisher outbound event publisher
    /// @param dealer the id the engine knows the dealer by
    /// @param rfqId the RFQ named
    /// @param quoteId the dealer's quote named
    static void refuseAnswerOnEnded(final RfqEventPublisher publisher, final int dealer, final long rfqId,
                                    final long quoteId) {
        publisher.publishQuoteStatusUpdate(dealer, rfqId, quoteId, RfqEventPublisher.QS_REJECTED, "The RFQ has ended");
    }

    /// Handles requester PASS (QuoteResponse QuoteRespType 6). Moves to CANCELLED: the requester
    /// is told (QuoteStatus 4, Canceled All) and every invited dealer gets QuoteResponse 6 (Pass).
    ///
    /// @param publisher outbound event publisher
    public void onRequesterPass(final RfqEventPublisher publisher) {
        if (isTerminal()) {
            return;
        }
        endRfq(RfqSessionState.CANCELLED, RfqEventPublisher.QS_CANCELED_ALL, "The requester passed", publisher);
        noticeToEveryDealer(publisher, RfqEventPublisher.RESP_PASS, RfqEventPublisher.QS_CANCELED_ALL,
            "The requester passed");
    }

    /// T-0303 (api-contracts "RFQ over FIX 4.4", 7 and 10): the venue ends the RFQ, because the
    /// requester disconnected or the instrument left continuous trading. The requester is told
    /// (QuoteStatus 6, Removed from Market) and every dealer not done (QuoteResponse 6), with the
    /// reason.
    ///
    /// @param reason the reason, in Text
    /// @param publisher outbound event publisher
    public void endByVenue(final String reason, final RfqEventPublisher publisher) {
        if (isTerminal()) {
            return;
        }
        endRfq(RfqSessionState.CANCELLED, RfqEventPublisher.QS_REMOVED_FROM_MARKET, reason, publisher);
        noticeToEveryDealer(publisher, RfqEventPublisher.RESP_PASS, RfqEventPublisher.QS_REMOVED_FROM_MARKET,
            reason);
    }

    /// Timer-driven window close (idempotent: no-op if not OPEN).
    ///
    /// @param publisher outbound event publisher
    public void onWindowExpired(final RfqEventPublisher publisher) {
        // T-0357: quoting may close while a counter is outstanding; the RFQ stays negotiating.
        if (!quotingOpen || isTerminal()) {
            return;
        }
        closeWindow(publisher);
    }

    /// T-0361: the ValidUntilTime of the live quote `quoteId`, for its expiry timer.
    ///
    /// @param quoteId the quote
    /// @return its ValidUntilTime, epoch ms; 0 when it has none or is no longer live
    public long liveQuoteValidUntil(final long quoteId) {
        QuoteEntry quote = quoteCollector.getByQuoteId(quoteId);
        return quote != null && quote.isActive() && !isTerminal() ? quote.validUntilTime() : 0L;
    }

    /// Timer-driven individual quote expiry (its ValidUntilTime passed).
    ///
    /// T-0303: the dealer is told (QuoteStatus 7), and the requester when it was shown the quote.
    /// While quoting is open the dealer may quote again; the RFQ ends at once when no dealer is
    /// left. Once quoting has closed, the RFQ ends when no tradeable quote is left.
    ///
    /// @param quoteId the expired quote identifier
    /// @param publisher outbound event publisher
    public void onQuoteExpired(final long quoteId, final RfqEventPublisher publisher) {
        QuoteEntry quote = quoteCollector.getByQuoteId(quoteId);
        if (quote == null || !quote.isActive() || isTerminal()) {
            return;
        }
        boolean visible = quotesVisibleToRequester();
        int dealer = quote.dealerSessionId();
        quoteCollector.expireQuote(quoteId);
        markDone(dealer);
        // T-0309: an expired quote ends at its ValidUntilTime, whatever found it.
        bestExecution.quoteEnded(quoteId, RfqBestExecutionView.END_EXPIRED,
            quote.validUntilTime() > 0 ? quote.validUntilTime() : publisher.commandTimeMs());
        publisher.publishQuoteExpired(dealer, rfqId, quoteId);
        if (visible) {
            publisher.publishQuoteExpired(requesterSessionId, rfqId, quoteId);
        }
        if (state == RfqSessionState.NEGOTIATING && quoteId == counterQuoteId) {
            endCounter(publisher, null);
        }
        afterQuoteGone(publisher, "All quotes expired");
    }

    /// The selection timeout fired while in QUOTES_PRESENTED (idempotent). T-0357: the timer of an older
    /// selection generation (armed before a counter, Rule NEG item 4) is stale; ADR 065 (T-0310): so is one
    /// whose deadline `deadlineMs` is not the selection deadline the RFQ holds (0: any).
    ///
    /// @param generation the timer's selection generation
    /// @param deadlineMs the timer's deadline, or 0
    /// @param publisher outbound event publisher
    public void onSelectionTimeout(final long generation, final long deadlineMs, final RfqEventPublisher publisher) {
        if (state != RfqSessionState.QUOTES_PRESENTED || generation != selectionGeneration
                || (deadlineMs != 0L && deadlineMs != held.selectionDeadlineMs())) {
            return;
        }
        endRfq(RfqSessionState.EXPIRED, RfqEventPublisher.QS_EXPIRED, "Selection timeout expired", publisher);
        noticeToEveryDealer(publisher, RfqEventPublisher.RESP_EXPIRED, RfqEventPublisher.QS_EXPIRED,
            "Selection timeout expired");
    }

    /// T-0357 (Rule NEG item 6, Feature 011 design "Counters"): the reply window of the counter on
    /// `quoteId` passed. If that counter is still outstanding it ends and the quote stands: the dealer and
    /// the requester are told (QuoteStatusReport 0, "Counter expired: the quote stands"). The RFQ stays
    /// open. A timer for a counter that has ended is stale.
    ///
    /// @param quoteId the countered quote the timer was armed on
    /// @param deadlineMs the timer's deadline (ADR 065: applied only when it is the one the RFQ holds), or 0
    /// @param publisher outbound event publisher
    public void onNegotiationTimeout(final long quoteId, final long deadlineMs, final RfqEventPublisher publisher) {
        if (state != RfqSessionState.NEGOTIATING || quoteId != counterQuoteId
                || (deadlineMs != 0L && deadlineMs != held.negotiationDeadlineMs())) {
            return;
        }
        publisher.publishQuoteStatusUpdate(counterDealer, rfqId, quoteId, RfqEventPublisher.QS_ACCEPTED,
            COUNTER_EXPIRED);
        endCounter(publisher, COUNTER_EXPIRED);
    }

    /// T-0301: a dealer's QuoteCancel. Withdraws the dealer's quote named (`quoteId`), or its live
    /// quote on this RFQ (`quoteId` 0). The dealer is told (QuoteStatus 1, Canceled for Symbol, or
    /// 4, Canceled All; 9, Quote Not Found, when it has no such quote), and the requester, when it
    /// was shown the quote, that it was removed (QuoteStatus 6).
    ///
    /// @param dealerSessionId the id the engine knows the dealer by
    /// @param quoteId the quote, or 0 for the dealer's live quote
    /// @param publisher outbound event publisher
    /// @param acknowledgeMissing whether to report "not found" when the dealer has no live quote
    public void onDealerCancel(final int dealerSessionId, final long quoteId, final RfqEventPublisher publisher,
                               final boolean acknowledgeMissing) {
        QuoteEntry quote = quoteId != 0 ? quoteCollector.getByQuoteId(quoteId)
                : quoteCollector.liveQuoteOf(dealerSessionId);
        if (quote == null || quote.dealerSessionId() != dealerSessionId || !quote.isActive() || isTerminal()) {
            if (acknowledgeMissing) {
                publisher.publishQuoteStatusUpdate(dealerSessionId, rfqId, quoteId,
                    9 /* Quote Not Found */, "No live quote of this dealer");
            }
            return;
        }
        long withdrawn = quote.quoteId();
        publisher.publishQuoteStatusUpdate(dealerSessionId, rfqId, withdrawn,
            quoteId != 0 ? 1 /* Canceled for Symbol */ : 4 /* Canceled All */, null);
        withdraw(dealerSessionId, withdrawn, "Quote withdrawn by the dealer",
            RfqBestExecutionView.END_WITHDRAWN_BY_DEALER, publisher);
    }

    /// T-0303 (Feature 011 Rule Q-S-4, api-contracts "RFQ over FIX 4.4", 3): a dealer declines to
    /// quote (QuoteRequestReject, reason 10). It takes no further part: a live quote of its is
    /// withdrawn (the requester is told when it was shown it), and it may not quote again.
    ///
    /// @param dealerSessionId the id the engine knows the dealer by
    /// @param publisher outbound event publisher
    public void onDealerPass(final int dealerSessionId, final RfqEventPublisher publisher) {
        int slot = indexOf(dealerSessionId);
        if (slot < 0) {
            publisher.publishQuoteReject(dealerSessionId, rfqId, "Not invited to quote on this RFQ");
            return;
        }
        if (isTerminal() || dealerPassed[slot]) {
            return;
        }
        dealerPassed[slot] = true;
        bestExecution.dealerPassed(dealerSessionId, publisher.commandTimeMs());
        QuoteEntry live = quoteCollector.liveQuoteOf(dealerSessionId);
        boolean visible = quotesVisibleToRequester();
        quoteCollector.passByDealer(dealerSessionId);
        dealerDone[slot] = true;
        if (live != null && visible) {
            publisher.publishQuoteStatusUpdate(requesterSessionId, rfqId, live.quoteId(),
                RfqEventPublisher.QS_REMOVED_FROM_MARKET, "The dealer passed");
        }
        if (state == RfqSessionState.NEGOTIATING && dealerSessionId == counterDealer) {
            endCounter(publisher, null);
        }
        if (live != null) {
            afterQuoteGone(publisher, "No tradeable quotes remaining");
        } else {
            endIfNoDealerLeft(publisher);
        }
    }

    /// T-0303 (Feature 011 Rule DC-2): the dealer disconnected and its `rfq-cancel-on-disconnect` is
    /// on. Its live quote is withdrawn; the dealer is not told (it is away), the requester is when it
    /// was shown the quote.
    ///
    /// @param dealerSessionId the id the engine knows the dealer by
    /// @param publisher outbound event publisher
    public void onDealerDown(final int dealerSessionId, final RfqEventPublisher publisher) {
        if (isTerminal() || indexOf(dealerSessionId) < 0) {
            return;
        }
        QuoteEntry live = quoteCollector.liveQuoteOf(dealerSessionId);
        if (live == null) {
            return;
        }
        withdraw(dealerSessionId, live.quoteId(), RfqEngine.DEALER_DISCONNECTED,
            RfqBestExecutionView.END_DEALER_DISCONNECTED, publisher);
    }

    /// Auto-execute against the best tradeable quote (AUTO_BEST mode).
    ///
    /// T-0303 (Feature 011 Rule TE-2): the requester and the winning dealer receive their fills and the other
    /// dealers their notices, as for an explicit acceptance; a quote whose ValidUntilTime has passed by
    /// `nowMs` expires first. With both sides' risk checked (T-0308, Rule RK-7; ADR 065, T-0310, section 6):
    /// the ranked quotes are tried in turn, each held ([#selection]) while the engine's check of it is
    /// pending; a refusal ([#refuseHeld]) brings the search back here for the next quote not yet tried, a
    /// requester that can't trade stops it. With none passing, the RFQ ends with no trade.
    ///
    /// @param selector quote selector for ranking
    /// @param publisher outbound event publisher
    /// @param nowMs the venue's time (epoch ms), or 0 not to check validity
    public void autoExecuteBest(final QuoteSelector selector, final RfqEventPublisher publisher, final long nowMs) {
        if (state != RfqSessionState.QUOTES_PRESENTED || selection.pending()) {
            return;
        }
        if (selection.startSearch()) {
            search.start();
        }
        if (nowMs > 0) {
            Quote[] live = quoteCollector.collectAllActiveQuotes().toArray(new Quote[0]);
            for (final Quote q : live) {
                QuoteEntry entry = (QuoteEntry) q;
                if (entry.validUntilTime() > 0 && nowMs >= entry.validUntilTime()) {
                    onQuoteExpired(entry.quoteId(), publisher);
                }
            }
            if (state != RfqSessionState.QUOTES_PRESENTED) {
                selection.endSearch();
                return; // the last tradeable quote expired: the RFQ has ended
            }
        }
        QuoteEntry next = search.requesterBlocked() ? null : nextCandidate(selector);
        if (next == null) {
            selection.endSearch();
            endWithNoTrade(publisher);
            return;
        }
        selection.markTried(indexOf(next.dealerSessionId()), next.quoteId());
        selection.hold(RfqSelection.AUTO_BEST, next, resolveExecPrice(next, side), resolveExecQuantity(next, side),
            side, 0L, 0L, side);
    }

    /// T-0308 (Rule RK-7), ADR 065: the best ranked tradeable quote, priced on the side traded, that this
    /// search has not tried, or `null`.
    private @Nullable QuoteEntry nextCandidate(final QuoteSelector selector) {
        // T-0304: under MINIMUM a quote's size counts as at most the requested quantity.
        long sizeCap = quantityPolicy == 2 /* MINIMUM */ ? requestedQuantity : Long.MAX_VALUE;
        // QuoteSelector returns a ranked list; the first entry is the best.
        for (final Quote candidate : selector.selectAndRank(quoteCollector, side, sizeCap)) {
            // T-0312: a two-way request is refused under AUTO_BEST, so the request's side is the one traded.
            if (candidate instanceof QuoteEntry entry && entry.isTradeable() && resolveExecPrice(entry, side) > 0) {
                search.tradeable();
                if (!selection.triedQuote(indexOf(entry.dealerSessionId()), entry.quoteId())) {
                    return entry;
                }
            }
        }
        return null;
    }

    /// T-0308 (Rule RK-7): the AUTO_BEST RFQ ends with no trade: no tradeable quote, or none within
    /// limits, with the requester's refusal or else the dealer's text, from the search.
    private void endWithNoTrade(final RfqEventPublisher publisher) {
        if (!search.foundTradeable()) {
            endRfq(RfqSessionState.EXPIRED, RfqEventPublisher.QS_EXPIRED, "No tradeable quotes received",
                publisher);
            noticeToEveryDealer(publisher, RfqEventPublisher.RESP_EXPIRED, RfqEventPublisher.QS_EXPIRED,
            "No tradeable quotes received");
            return;
        }
        endRfq(RfqSessionState.EXPIRED, RfqEventPublisher.QS_EXPIRED, NO_QUOTE_WITHIN_LIMITS + ": " + search.why(),
            publisher);
        noticeToEveryDealer(publisher, RfqEventPublisher.RESP_EXPIRED, RfqEventPublisher.QS_EXPIRED,
            NO_QUOTE_WITHIN_LIMITS);
    }

    /// ADR 065 (T-0310, section 6): the trade held while its risk check is pending, and what waits for it.
    ///
    /// @return the selection
    RfqSelection selection() {
        return selection;
    }

    /// ADR 065 (section 6): the risk check passed: the held trade executes, its legs carrying the check.
    ///
    /// @param publisher outbound event publisher
    /// @param reporter trade fill reporter
    /// @param checkId the check that passed
    void executeHeld(final RfqEventPublisher publisher, final RfqTradeReporter reporter, final long checkId) {
        QuoteEntry quote = quoteCollector.getByQuoteId(selection.quoteId());
        if (quote == null || isTerminal()) {
            return; // nothing that waited can take the held quote away; kept for safety
        }
        if (selection.kind() == RfqSelection.COUNTER) {
            clearCounter();
        }
        execute(quote, selection.price(), selection.quantity(), publisher, reporter, selection.responseRef(),
            selection.dealerRef(), selection.side(), checkId);
    }

    /// ADR 065 (section 6): the risk check refused the held trade (or its answer did not come): today's
    /// refusal path. A hit is refused with `text`; a counter's acceptance is refused to the dealer and the
    /// counter ends; an AUTO_BEST candidate is passed over (the engine then resumes the search). A quote whose
    /// dealer can't trade, or under `WITHDRAW_QUOTE` whose dealer's limits refused it, is withdrawn.
    ///
    /// @param verdict the `RISK_` verdict of [RfqCommand], or [RfqCommand#RISK_REQUESTER_LIMIT] for a timeout
    /// @param text the refusal's text
    /// @param publisher outbound event publisher
    void refuseHeld(final int verdict, final String text, final RfqEventPublisher publisher) {
        QuoteEntry quote = quoteCollector.getByQuoteId(selection.quoteId());
        if (quote == null || isTerminal()) {
            return;
        }
        boolean dealerSide = verdict == RfqCommand.RISK_DEALER_BLOCKED || verdict == RfqCommand.RISK_DEALER_LIMIT;
        switch (selection.kind()) {
            case RfqSelection.HIT -> refuseAcceptance(quote.quoteId(), selection.responseRef(), text,
                selection.refusalSide(), publisher);
            case RfqSelection.COUNTER -> {
                // After Rule RK-4: neither side is told the other's reason.
                refuseDealerAnswer(quote.dealerSessionId(), quote.quoteId(), dealerSide ? text : COUNTER_NOT_TRADED,
                    publisher);
                endCounter(publisher, "Counter ended: " + (dealerSide ? COUNTER_NOT_TRADED_LOWER : text));
            }
            default -> {
                if (dealerSide) {
                    search.dealerRefused();
                } else {
                    search.requesterRefused(verdict, text);
                }
            }
        }
        if (selection.kind() == RfqSelection.AUTO_BEST) {
            if (verdict == RfqCommand.RISK_DEALER_BLOCKED
                    || (verdict == RfqCommand.RISK_DEALER_LIMIT && held.withdrawOnDealerLimit())) {
                withdrawByVenue(quote, publisher); // the search settles the RFQ
            }
            return;
        }
        withdrawOnDealerRefusal(verdict, quote, publisher);
    }

    /// ADR 065 (section 6): a response while the RFQ's risk check is pending, refused "Selection in
    /// progress": the requester's hit (`what` 0) or counter (1), or a dealer's answer to a counter (2).
    ///
    /// @param what 0 a hit, 1 a counter, 2 a dealer's answer
    /// @param dealer the dealer answering, for `what` 2
    /// @param quoteId the quote named
    /// @param ref the hit's or counter's reference
    /// @param responseSide the side named
    /// @param publisher outbound event publisher
    void refuseWhileSelecting(final int what, final int dealer, final long quoteId, final long ref,
                              final int responseSide, final RfqEventPublisher publisher) {
        int tradeSide = tradeSideOf(responseSide);
        switch (what) {
            case 0 -> refuseAcceptance(quoteId, ref, SELECTION_IN_PROGRESS, tradeSide >= 0 ? tradeSide : side,
                publisher);
            case 1 -> refuseCounter(ref, SELECTION_IN_PROGRESS, publisher);
            default -> refuseDealerAnswer(dealer, quoteId, SELECTION_IN_PROGRESS, publisher);
        }
    }

    /// T-0308 (Rule RK-5), ADR 065 (section 6): withdraws by the venue each live quote of this RFQ inside a
    /// blocked scope, but the quote a pending check holds (whose withdrawal waits), then settles the RFQ.
    ///
    /// @param inScope whether a quote is inside the blocked scope
    /// @param publisher outbound event publisher
    /// @return `true` if the held quote is inside the scope, so that its withdrawal must wait
    boolean withdrawInScope(final Predicate<QuoteEntry> inScope, final RfqEventPublisher publisher) {
        if (isTerminal()) {
            return false;
        }
        boolean withdrew = false;
        boolean heldInScope = false;
        Quote[] live = quoteCollector.collectAllActiveQuotes().toArray(new Quote[0]);
        for (final Quote q : live) {
            QuoteEntry entry = (QuoteEntry) q;
            if (!inScope.test(entry)) {
                continue;
            }
            if (selection.pending() && entry.quoteId() == selection.quoteId()) {
                heldInScope = true;
            } else {
                withdrawByVenue(entry, publisher);
                withdrew = true;
            }
        }
        if (withdrew) {
            afterQuoteGone(publisher, "No tradeable quotes remaining");
        }
        return heldInScope;
    }

    /// ADR 065 (section 6): the held quote withdrawn by the venue, after its wait (its dealer blocked by
    /// another check's answer), if it is still live.
    ///
    /// @param quoteId the quote
    /// @param publisher outbound event publisher
    void withdrawByVenueAfterWait(final long quoteId, final RfqEventPublisher publisher) {
        QuoteEntry quote = quoteCollector.getByQuoteId(quoteId);
        if (quote == null || !quote.isActive() || isTerminal()) {
            return;
        }
        withdrawByVenue(quote, publisher);
        afterQuoteGone(publisher, "No tradeable quotes remaining");
    }

    /// T-0308 (Rule RK-6): the venue withdraws a dealer's live quote. The dealer is told QuoteStatus 6
    /// (Removed from Market), and the requester when it was shown the quote. Unlike [#withdraw] the RFQ
    /// is not settled here: the caller does that once its withdrawals are done.
    private void withdrawByVenue(final QuoteEntry quote, final RfqEventPublisher publisher) {
        int dealer = quote.dealerSessionId();
        long withdrawn = quote.quoteId();
        boolean visible = quotesVisibleToRequester();
        quoteCollector.withdrawByDealer(dealer);
        markDone(dealer);
        bestExecution.quoteEnded(withdrawn, RfqBestExecutionView.END_WITHDRAWN_BY_VENUE, publisher.commandTimeMs());
        publisher.publishQuoteStatusUpdate(dealer, rfqId, withdrawn, RfqEventPublisher.QS_REMOVED_FROM_MARKET,
            WITHDRAWN_BY_VENUE);
        if (visible) {
            publisher.publishQuoteStatusUpdate(requesterSessionId, rfqId, withdrawn,
                RfqEventPublisher.QS_REMOVED_FROM_MARKET, WITHDRAWN_BY_VENUE);
        }
        if (state == RfqSessionState.NEGOTIATING && dealer == counterDealer) {
            endCounter(publisher, null);
        }
    }

    /// T-0303 (api-contracts "RFQ over FIX 4.4", 9): reports the live quotes a QuoteStatusRequest
    /// asks about: to the requester, the quotes it has been shown on its RFQ; to a dealer, its own
    /// live quote. T-0363: and, unless one quote is asked about, the RFQ itself: to the requester
    /// its RFQ open (QuoteStatus 0), to an invited dealer its invitation open (0) or passed on (11),
    /// with when quoting closes while it is open.
    ///
    /// @param requester the asking session as a requester
    /// @param dealer the asking session as a dealer, or 0
    /// @param quoteId the quote asked about, or 0 for all
    /// @param requestRef the session layer's reference of the request
    /// @param publisher outbound event publisher
    /// @return how many reports were sent
    public int reportStatus(final int requester, final int dealer, final long quoteId, final long requestRef,
                            final RfqEventPublisher publisher) {
        if (isTerminal()) {
            return 0;
        }
        long closes = quotingOpen ? windowCloseTimeEpochMs : 0L;
        int reports = requester == requesterSessionId ? reportToRequester(quoteId, requestRef, closes, publisher) : 0;
        int slot = dealer != 0 ? indexOf(dealer) : -1;
        if (slot >= 0) {
            reports += reportToDealer(dealer, slot, quoteId, requestRef, closes, publisher);
        }
        return reports;
    }

    /// T-0363: [#reportStatus] to the requester: its RFQ open unless one quote is asked about, and the
    /// quotes it has been shown (the one asked about, or all).
    private int reportToRequester(final long quoteId, final long requestRef, final long closes,
                                  final RfqEventPublisher publisher) {
        int reports = 0;
        if (quoteId == 0) {
            publisher.publishStatusReport(requesterSessionId, rfqId, 0, instrumentId,
                RfqEventPublisher.QS_ACCEPTED, 0, 0, 0, closes, "", requestRef);
            reports++;
        }
        if (quotesVisibleToRequester()) {
            for (final Quote q : quoteCollector.collectAllActiveQuotes()) {
                if (quoteId == 0 || q.quoteId() == quoteId) {
                    QuoteEntry e = (QuoteEntry) q;
                    publisher.publishStatusReport(requesterSessionId, rfqId, q.quoteId(), instrumentId,
                        RfqEventPublisher.QS_ACCEPTED, q.bidPrice(), q.askPrice(), e.statedBidQuantity(),
                        e.statedOfferQuantity(), 0L, countered(q.quoteId()) ? COUNTER_OUTSTANDING : "",
                        requestRef, dealerWhileQuoting(q.dealerSessionId(), publisher), 0L, 0);
                    reports++;
                }
            }
        }
        return reports;
    }

    /// T-0363: [#reportStatus] to an invited dealer (at `slot`): its invitation open or passed on unless
    /// one quote is asked about, and its own live quote (when it is the one asked about, or all).
    private int reportToDealer(final int dealer, final int slot, final long quoteId, final long requestRef,
                               final long closes, final RfqEventPublisher publisher) {
        int reports = 0;
        if (quoteId == 0) {
            publisher.publishStatusReport(dealer, rfqId, 0, instrumentId,
                dealerPassed[slot] ? RfqEventPublisher.QS_PASS : RfqEventPublisher.QS_ACCEPTED, 0, 0, 0,
                dealerPassed[slot] ? 0L : closes, "", requestRef, requesterWhileQuoting());
            reports++;
        }
        QuoteEntry own = quoteCollector.liveQuoteOf(dealer);
        if (own != null && (quoteId == 0 || own.quoteId() == quoteId)) {
            // T-0357: a countered quote's answer says so, with the counter's price (Price, 44).
            boolean countered = countered(own.quoteId());
            publisher.publishStatusReport(dealer, rfqId, own.quoteId(), instrumentId,
                RfqEventPublisher.QS_ACCEPTED, own.bidPrice(), own.askPrice(), own.statedBidQuantity(),
                own.statedOfferQuantity(), 0L, countered ? COUNTER_OUTSTANDING : "", requestRef, 0,
                countered ? counterPrice : 0L, countered ? counterSide : 0);
            reports++;
        }
        return reports;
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

    /// T-0342: what the request asked for: 1 tradeable quotes only, 0 indicative ones as well.
    ///
    /// @return 0 or 1
    public int requestedQuoteType()                    { return requestedQuoteType; }

    /// Returns the RFQ identifier for this session.
    ///
    /// @return the RFQ ID
    public long rfqId()                     { return rfqId; }

    /// Returns the quote collector for this session.
    ///
    /// @return the quote collector
    QuoteCollector quoteCollector()         { return quoteCollector; }

    /// ADR 065 (T-0310): what the RFQ holds from its open: its window, the venue settings captured then
    /// ([RfqHeld#capture]) and its deadlines.
    ///
    /// @return the held state
    public RfqHeld held() {
        return held;
    }

    /// ADR 048 §5, ADR 065 (`END`): the venue started again and the RFQ ends with it, "Venue restarted": the
    /// engine has told its requester and dealers; the best-execution record's outcome is set here.
    ///
    /// @param text the reason, in Text
    /// @param timeMs the start command's logged time
    public void endByRestart(final String text, final long timeMs) {
        if (isTerminal()) {
            return;
        }
        this.state = RfqSessionState.CANCELLED;
        bestExecution.ended(RfqBestExecutionView.OUTCOME_VENUE_RESTARTED, text, timeMs);
    }

    /// Resets all fields. Called before returning to pool.
    public void reset() {
        this.rfqId = 0;
        this.requesterSessionId = 0;
        this.requesterAccountId = 0;
        this.requesterFirmId = 0;
        this.instrumentId = 0;
        this.side = 0;
        this.requestedQuantity = 0;
        this.windowCloseTimeEpochMs = 0;
        this.state = null;
        clearCounter();
        this.quotingOpen = false;
        this.selectionGeneration = 0;
        this.selectionDue = false;
        for (int i = 0; i < invitedCount; i++) {
            dealerDone[i] = false;
            dealerPassed[i] = false;
        }
        this.invitedCount = 0;
        this.sealed = true;
        this.autoBest = false;
        this.quantityPolicy = 0;
        this.requesterDealerId = 0;
        this.requestedQuoteType = 1;
        this.invitedFirmCount = 0;
        this.requestedExpireTimeMs = 0;
        this.requesterParticipantId = 0;
        this.disclosure = RfqDisclosure.ANONYMOUS;
        this.feedback = RfqDealerFeedback.TRADED_AWAY;
        this.showSize = true;
        this.minQuoteSize = 0L;
        this.quoteLife = RfqQuoteLife.PAST_CLOSE;
        this.counterQuantity = 0L;
        this.refusalReason = 0;
        this.refusalIsTheLists = false;
        this.refusalText = "";
        this.listId = 0;
        this.held.reset();
        this.selection.reset();
        this.quoteCollector.reset();
        this.bestExecution.reset();
    }

    // --- private helpers ---

    private int indexOf(final int dealerSessionId) {
        for (int i = 0; i < invitedCount; i++) {
            if (invitedDealers[i] == dealerSessionId) {
                return i;
            }
        }
        return -1;
    }

    private void markDone(final int dealerSessionId) {
        int slot = indexOf(dealerSessionId);
        if (slot >= 0) {
            dealerDone[slot] = true;
        }
    }

    /// T-0303 (api-contracts "RFQ over FIX 4.4", Refusals): an acceptance refused is an
    /// ExecutionReport reject to the requester.
    /// T-0312: `refusalSide` is the side the hit named (0 buy, 1 sell), else the request's.
    private void refuseAcceptance(final long quoteId, final long responseRef, final String reason,
                                  final int refusalSide, final RfqEventPublisher publisher) {
        publisher.publishResponseRejected(requesterSessionId, rfqId, quoteId, instrumentId, refusalSide, reason,
            responseRef);
    }

    private void present(final QuoteEntry quote, final RfqEventPublisher publisher) {
        present(quote, publisher, 0L);
    }

    /// T-0357: `answered` is the reference of the requester's counter a re-quote answers, else 0.
    private void present(final QuoteEntry quote, final RfqEventPublisher publisher, final long answered) {
        publisher.publishQuotePresented(requesterSessionId, rfqId, quote.quoteId(), instrumentId,
            quote.bidPrice(), quote.askPrice(), quote.statedBidQuantity(), quote.statedOfferQuantity(),
            quote.quoteType(), quote.validUntilTime(), dealerWhileQuoting(quote.dealerSessionId(), publisher),
            answered);
    }

    /// T-0357: whether the quote is countered now.
    private boolean countered(final long quoteId) {
        return state == RfqSessionState.NEGOTIATING && quoteId == counterQuoteId;
    }

    /// T-0357: whether `dealer`'s quote `quoteId` has the counter outstanding on it.
    private boolean isCounterOf(final int dealer, final long quoteId) {
        return state == RfqSessionState.NEGOTIATING && quoteId == counterQuoteId && dealer == counterDealer;
    }

    /// T-0357: the counter's state cleared.
    private void clearCounter() {
        this.counterDealer = 0;
        this.counterQuoteId = 0L;
        this.counterPrice = 0L;
        this.counterSide = 0;
        this.counterQuantity = 0L;
        this.counterRef = 0L;
        this.replyWindowDue = false;
        held.negotiationDeadlineMs(0L);
    }

    /// T-0357 (Feature 011 design "Counters"): the counter outstanding ends with no trade. The RFQ returns
    /// to `OPEN` while quoting is open, else to `QUOTES_PRESENTED`, where the selection timer is armed
    /// afresh (Rule NEG item 4). With `text`, the requester is told about the countered quote
    /// (QuoteStatusReport 0, its counter's QuoteRespID): the quote stands.
    private void endCounter(final RfqEventPublisher publisher, final @Nullable String text) {
        if (state != RfqSessionState.NEGOTIATING) {
            return;
        }
        long quoteId = counterQuoteId;
        long ref = counterRef;
        clearCounter();
        if (quotingOpen) {
            this.state = RfqSessionState.OPEN;
        } else {
            this.state = RfqSessionState.QUOTES_PRESENTED;
            this.selectionDue = true;
        }
        if (text != null) {
            publisher.publishCounterStatus(requesterSessionId, rfqId, quoteId, RfqEventPublisher.QS_ACCEPTED, text,
                ref);
        }
    }

    /// T-0357: a counter refused: QuoteStatusReport 5 to the requester about the RFQ, with its counter's
    /// QuoteRespID.
    private void refuseCounter(final long ref, final String text, final RfqEventPublisher publisher) {
        publisher.publishCounterStatus(requesterSessionId, rfqId, 0L, RfqEventPublisher.QS_REJECTED, text, ref);
    }

    /// T-0357: a dealer's answer to a counter refused: QuoteStatusReport 5 about its quote.
    private void refuseDealerAnswer(final int dealer, final long quoteId, final String text,
                                    final RfqEventPublisher publisher) {
        publisher.publishQuoteStatusUpdate(dealer, rfqId, quoteId, RfqEventPublisher.QS_REJECTED, text);
    }

    /// T-0303: withdraws the dealer's live quote and settles what follows: the requester is told
    /// when it was shown the quote, an outstanding counter to the dealer lapses, and the RFQ ends
    /// when nothing tradeable or no dealer is left.
    private void withdraw(final int dealerSessionId, final long quoteId, final String reason, final int end,
                          final RfqEventPublisher publisher) {
        boolean visible = quotesVisibleToRequester();
        quoteCollector.withdrawByDealer(dealerSessionId);
        markDone(dealerSessionId);
        bestExecution.quoteEnded(quoteId, end, publisher.commandTimeMs());
        if (visible) {
            publisher.publishQuoteStatusUpdate(requesterSessionId, rfqId, quoteId,
                RfqEventPublisher.QS_REMOVED_FROM_MARKET, reason);
        }
        if (state == RfqSessionState.NEGOTIATING && dealerSessionId == counterDealer) {
            endCounter(publisher, null);
        }
        afterQuoteGone(publisher, "No tradeable quotes remaining");
    }

    /// T-0303: a quote stopped being live. While quoting is open the RFQ ends only when no dealer is
    /// left (eager expiry); after it has closed, when no tradeable quote is left.
    private void afterQuoteGone(final RfqEventPublisher publisher, final String reason) {
        if (isTerminal()) {
            return;
        }
        if (quotingOpen) {
            endIfNoDealerLeft(publisher);
        } else if ((state == RfqSessionState.QUOTES_PRESENTED || state == RfqSessionState.NEGOTIATING)
                && quoteCollector.tradeableQuoteCount() == 0) {
            endRfq(RfqSessionState.EXPIRED, RfqEventPublisher.QS_EXPIRED, reason, publisher);
            noticeToEveryDealer(publisher, RfqEventPublisher.RESP_EXPIRED, RfqEventPublisher.QS_EXPIRED,
            reason);
        }
    }

    /// T-0303 (Feature 011 Rule RF-LC, eager expiry): while quoting is open, the RFQ ends at once
    /// when every invited dealer has passed, withdrawn or let its quote expire, and no quote is
    /// live. The requester is told (QuoteStatus 7, "No quotes"); the dealers have each had their
    /// answer already.
    private void endIfNoDealerLeft(final RfqEventPublisher publisher) {
        if (!quotingOpen || isTerminal() || !quoteCollector.collectAllActiveQuotes().isEmpty()) {
            return;
        }
        for (int i = 0; i < invitedCount; i++) {
            if (!dealerDone[i]) {
                return;
            }
        }
        endRfq(RfqSessionState.EXPIRED, RfqEventPublisher.QS_EXPIRED, "No quotes", publisher);
    }

    /// T-0309: the RFQ ends with no trade: the state, the requester told (`publishRfqEnded`), and the
    /// best-execution record's outcome and text, from the QuoteStatus. Every end told to the requester
    /// passes here.
    private void endRfq(final RfqSessionState endState, final int quoteStatus, final String text,
                        final RfqEventPublisher publisher) {
        this.state = endState;
        publisher.publishRfqEnded(requesterSessionId, rfqId, quoteStatus, text);
        int outcome = switch (quoteStatus) {
            case RfqEventPublisher.QS_CANCELED_ALL -> RfqBestExecutionView.OUTCOME_CANCELLED;
            case RfqEventPublisher.QS_REMOVED_FROM_MARKET -> RfqBestExecutionView.OUTCOME_ENDED_BY_VENUE;
            default -> RfqBestExecutionView.OUTCOME_EXPIRED;
        };
        bestExecution.ended(outcome, text, publisher.commandTimeMs());
    }

    /// T-0357: `responseRef` is the reference of the requester's acceptance (its hit, or its counter the
    /// dealer accepted), `dealerRef` of the dealer's accept of a counter, each echoed on its own fill.
    /// T-0312: `tradeSide` is the side the requester takes, 0 buy or 1 sell; the dealer takes the other.
    /// T-0358: `execQty` is the size accepted: the acceptance's or the counter's OrderQty, else the quote's
    /// tradeable size on the side taken.
    private void execute(final QuoteEntry quote, final long execPrice, final long execQty,
                         final RfqEventPublisher publisher, final RfqTradeReporter reporter,
                         final long responseRef, final long dealerRef, final int tradeSide, final long checkId) {
        this.state = RfqSessionState.EXECUTED;

        // ADR 048: one trade id on both legs, numbered under the command that executed.
        long tradeId = publisher.nextTradeId();
        bestExecution.executed(quote.quoteId(), tradeId, execPrice, execQty, publisher.commandTimeMs(), quoteCollector,
            RfqBestExecutionView.tradeSideOf(tradeSide));
        // ADR 065 (section 6): the gateway counted the trade in flight under its check when it passed it.
        // T-0301: each fill goes to its owner's session whatever the disclosure model; T-0313: the model
        // decides whether each names the other side.
        boolean named = disclosure.namesOnTheFill();
        publisher.publishTradeExecuted(requesterSessionId, rfqId, quote.quoteId(), instrumentId,
            tradeSide, execPrice, execQty, responseRef, tradeId, requesterAccountId,
            named ? publisher.participantOf(quote.dealerSessionId()) : 0, checkId);
        publisher.publishTradeExecuted(quote.dealerSessionId(), rfqId, quote.quoteId(), instrumentId,
            oppositeSide(tradeSide), execPrice, execQty, dealerRef, tradeId, quote.accountId(),
            named ? requesterParticipantId : 0, checkId);

        // T-0307 (Rule MD-1): the trade print, once, after both legs are journaled.
        reporter.reportTrade(instrumentId, tradeId, execPrice, execQty, tradeSide == 0, publisher.commandTimeMs());

        notifyNonWinners(quote.dealerSessionId(), execPrice, tradeSide, publisher);
    }

    /// T-0302: a QuoteResponse to every invited dealer, naming its live quote.
    /// T-0303: not to a dealer that is done (it passed, withdrew or let its quote expire, and has
    /// had its answer).
    /// T-0351: a dealer without a live quote is told by QuoteStatusReport (`quoteStatus`, the one
    /// the requester is told): FIX 4.4's QuoteResponse names a quote, not an RFQ.
    private void noticeToEveryDealer(final RfqEventPublisher publisher, final int quoteRespType,
                                     final int quoteStatus, final String text) {
        for (int i = 0; i < invitedCount; i++) {
            if (dealerDone[i]) {
                continue;
            }
            int dealer = invitedDealers[i];
            QuoteEntry quote = quoteCollector.liveQuoteOf(dealer);
            if (quote != null) {
                publisher.publishDealerNotice(dealer, rfqId, quote.quoteId(), instrumentId, quoteRespType, 0, 0,
                    text);
            } else {
                publisher.publishDealerRfqEnded(dealer, rfqId, instrumentId, quoteStatus, text);
            }
        }
    }

    /// T-0302 (api-contracts "The end of an RFQ"), T-0314 (RQ-14, "What losing dealers learn"): when the
    /// RFQ trades, each other invited dealer is told by the RFQ's dealer-feedback level:
    /// - `NONE`: a dealer with a live quote is told only that it was removed (QuoteStatus 6); one
    ///   without is told nothing;
    /// - `TRADED_AWAY`: QuoteResponse 5 (Done Away), naming its live quote;
    /// - `COVER`: QuoteResponse 4 (Cover) to the dealer of the cover quote (the best-execution record's,
    ///   Rule BX-3), 5 to the others;
    /// - `BEST`: as `COVER`, each QuoteResponse carrying the traded price.
    ///
    /// T-0351: under every level but `NONE`, a dealer without a live quote is told by QuoteStatusReport
    /// (QuoteStatus 6, Text "Done away"), since FIX 4.4's QuoteResponse names a quote. T-0303: a dealer
    /// that is done is not told again. No notice names the winner (T-0313).
    private void notifyNonWinners(final int winnerSessionId, final long tradedPrice, final int tradeSide,
                                  final RfqEventPublisher publisher) {
        long coverQuoteId = feedback.namesTheCover() ? bestExecution.coverAtTrade() : 0L;
        long price = feedback.givesThePrice() ? tradedPrice : 0L;
        for (int i = 0; i < invitedCount; i++) {
            int dealer = invitedDealers[i];
            if (dealer == winnerSessionId || dealerDone[i]) {
                continue;
            }
            QuoteEntry quote = quoteCollector.liveQuoteOf(dealer);
            if (!feedback.toldDoneAway()) {
                if (quote != null) {
                    publisher.publishQuoteStatusUpdate(dealer, rfqId, quote.quoteId(),
                        RfqEventPublisher.QS_REMOVED_FROM_MARKET, null);
                }
            } else if (quote == null) {
                // T-0351: a dealer without a quote is told by QuoteStatusReport (see noticeToEveryDealer).
                publisher.publishDealerRfqEnded(dealer, rfqId, instrumentId,
                    RfqEventPublisher.QS_REMOVED_FROM_MARKET, "Done away");
            } else if (coverQuoteId != 0L && quote.quoteId() == coverQuoteId) {
                publisher.publishDealerNotice(dealer, rfqId, quote.quoteId(), instrumentId,
                    RfqEventPublisher.RESP_COVER, price, 0, "Cover", tradeSide);
            } else {
                // T-0312: under BEST the traded price goes with the side the requester traded.
                publisher.publishDealerNotice(dealer, rfqId, quote.quoteId(), instrumentId,
                    RfqEventPublisher.RESP_DONE_AWAY, price, 0, "Done away", tradeSide);
            }
        }
    }

    /// T-0312: the quote's price on the side the requester takes: its offer for a buy, its bid for a sell.
    private static long resolveExecPrice(final QuoteEntry quote, final int tradeSide) {
        return tradeSide == 0 ? quote.askPrice() : quote.bidPrice(); // BUY hits ask
    }

    /// T-0304 (Feature 011 Rule TE-4): EXACT trades the requested quantity (which the quote
    /// matched); DEALER_QUANTITY the quote's; MINIMUM the smaller of the two. T-0358: on the side the
    /// requester takes, 0 buy (the offer) or 1 sell (the bid).
    private long resolveExecQuantity(final QuoteEntry quote, final int tradeSide) {
        return QuoteSizes.tradeable(quantityPolicy, quote.quantity(tradeSide == 0 ? Side.BUY : Side.SELL),
            requestedQuantity);
    }

    /// T-0312 (RQ-12): the side the requester takes, 0 buy or 1 sell: a one-way request's own; on a two-way
    /// request the side a hit or counter named ([RfqCommand#responseSide]), or -1 when it named none.
    private int tradeSideOf(final int responseSide) {
        if (side != 2) {
            return side;
        }
        return switch (responseSide) {
            case RfqCommand.RESPONSE_SIDE_BUY -> 0;
            case RfqCommand.RESPONSE_SIDE_SELL -> 1;
            default -> -1;
        };
    }

    private int oppositeSide(final int sideArg) {
        return (sideArg == 0) ? 1 : 0;
    }

}
