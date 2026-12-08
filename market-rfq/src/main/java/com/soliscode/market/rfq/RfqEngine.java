/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

import org.agrona.collections.Long2ObjectHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.PollIdle;
import com.soliscode.market.api.Quote;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandLog;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqSessionState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.WeightedStrategy;

/// RFQ lifecycle engine. Single-threaded command processing.
///
/// Owns the command consumer loop and dispatches to per-RFQ processors. All mutable state is accessed
/// exclusively from the consumer thread -- no locking.
///
/// ADR 065 (T-0310): the engine is replayable from its command log. Every decision it makes while
/// applying a command reads the command's logged time ([RfqEventPublisher#commandTimeMs]), never a clock;
/// every deadline is a function of logged values and is held in the state, and a timer's expiry, which
/// carries its deadline, is applied only when it matches one the RFQ still holds; an RFQ's facts travel in
/// its QuoteRequest entry and a participant's in its logon; the engine numbers the participants and gives
/// the RFQ ids, quote ids and response references from counters in its state, and checks and resolves the
/// clients' own ids. A start ([#start]) replays the command log into the engine with every event compared
/// with the journal's, then logs and applies the start command.
///
/// Thread safety: NOT thread-safe. The consumer thread is the sole accessor. Timer signals arrive via the
/// inbound transport and are processed on the consumer thread.
public class RfqEngine {

    /// T-0363: the reasons a disconnect ends an RFQ or a quote, in Text.
    static final String REQUESTER_DISCONNECTED = "Requester disconnected";
    static final String DEALER_DISCONNECTED = "Quote withdrawn: the dealer disconnected";
    /// ADR 048: the reason an RFQ open at a restart ended, in Text.
    static final String VENUE_RESTARTED = "Venue restarted";
    /// ADR 065 (section 4): the refusals of a client's id used again, as the session layer gave them.
    static final String DUPLICATE_QUOTE_REQ_ID = "Duplicate QuoteReqID: ";
    static final String USED_QUOTE_ID = "QuoteID %s has already been used";
    static final String USED_QUOTE_RESP_ID = "QuoteRespID %s has already been used";
    static final String UNKNOWN_QUOTE_ID = "Unknown QuoteID: ";
    /// ADR 065: the CompID prefix of a session that sent a command with no logon before it.
    static final String IMPLICIT_COMP_ID = "#";
    /// ADR 065 (section 6): the refusal of a trade whose risk check was not answered in time.
    static final String RISK_CHECK_UNAVAILABLE = "Risk check unavailable";
    /// ADR 065: `market.rfq.risk.answer-timeout`'s default, until a start command sets the run's.
    static final long DEFAULT_RISK_ANSWER_TIMEOUT_MS = 2_000L;
    /// ADR 065: the refusal's text of a requester's verdict that carries none.
    static final String RISK_REFUSED = "Refused by the risk checks";

    private static final Logger LOG = LoggerFactory.getLogger(RfqEngine.class);
    private static final int DRAIN_LIMIT = 64;
    /// ADR 065: no trade is printed during a replay, nor for the events a start writes.
    private static final RfqTradeReporter NO_PRINT = RfqTradeReporter.none();
    private static final String NOT_CONTINUOUS = "Instrument not available for RFQ: not in continuous trading";
    private static final String LIMIT_EXCEEDED =
        "Concurrent RFQ limit exceeded for this requester+instrument combination";

    /// T-0363: an RFQ (`quoteId` 0) or a quote that a participant's disconnect ended.
    ///
    /// @param rfqId the RFQ
    /// @param quoteId the venue's id of the quote withdrawn, or 0 for the RFQ
    /// @param instrumentId the instrument
    /// @param dealer whether the participant was the RFQ's dealer rather than its requester
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param bidSize the size stated at the quote's bid, or 0 (T-0358: each side's own)
    /// @param offerSize the size stated at its offer, or 0
    /// @param text why it ended
    private record Ended(long rfqId, long quoteId, int instrumentId, boolean dealer, long bid, long offer,
                         long bidSize, long offerSize, String text) { }

    private final RfqRegistry registry;
    /// T-0301: RFQs that ended during a walk, released after it.
    private final List<RfqProcessor> terminalScratch;
    /// T-0308: the RFQs a sweep for blocked dealers' quotes visits.
    private final List<RfqProcessor> sweepScratch;
    /// T-0301 (Feature 011 Rule RF-D-2): the limit on live RFQs per requester and instrument; 0 = none.
    private int maxPerRequesterInstrument;
    private final RfqProcessorPool processorPool;
    private final RfqCommandConsumer commandConsumer;
    private final RfqEventPublisher eventPublisher;
    private final QuoteWindowManager windowManager;
    /// T-0361: the furthest ahead a quote's expiry timer is armed, in ms.
    private long quoteTimerHorizonMs;
    private final SelectionTimeoutMonitor selectionTimeoutMonitor;
    private final NegotiationTimeoutMonitor negotiationTimeoutMonitor;
    /// The venue's quote selector for the run; ADR 065: an RFQ keeps the one it opened under.
    private QuoteSelector quoteSelector;
    private final QuoteTypeEnforcer quoteTypeEnforcer;
    private final RfqTradeReporter tradeReporter;
    @SuppressWarnings({ "UnusedVariable", "unused" }) // HA lease holder, consumed indirectly via the publisher
    private final @Nullable RfqLeaseHolder leaseHolder;
    private final RfqTimerCommandPublisher timerCommandPublisher;

    /// The venue clock: read once per command, to stamp the time the command is logged with.
    private final VenueClock clock;
    /// ADR 065 (section 4): the participants, numbered from their CompIDs, and their live sessions.
    private final RfqParticipants participants = new RfqParticipants();
    /// ADR 065: the clients' own ids seen.
    private final RfqClientIds clientIds = new RfqClientIds();
    /// ADR 065 (section 3): the facts of the request being opened, as its entry carries them.
    private final EntryPolicy entryPolicy = new EntryPolicy(participants);
    /// T-0303: the dealers logged on, by participant number; only they are invited when
    /// [#trackDealerSessions]. Ordered, so that "every dealer" is in participant order.
    private final Set<Integer> onlineDealers = new TreeSet<>();
    /// T-0305: every dealer a logon has reported, logged on or not.
    private final Set<Integer> reportedDealers = new HashSet<>();
    private int[] onlineDealerIds = new int[0];
    private boolean onlineDealerIdsStale;
    private boolean trackDealerSessions;
    /// ADR 065 (section 6): the RFQs whose risk check is asked and not yet answered, by check id; the checks
    /// asked by the command being applied; the day's cut, held for the selections under way at it.
    private final Long2ObjectHashMap<RfqProcessor> pendingChecks = new Long2ObjectHashMap<>();
    private int checksInCommand;
    private final RfqDayCut dayCut = new RfqDayCut();
    /// ADR 065 (section 3): the run's limit on live RFQs (`market.rfq.max-concurrent-rfqs`).
    private int maxLiveRfqs = Integer.MAX_VALUE;
    /// T-0303 (Feature 011 Rule RF-TS): instruments out of continuous trading.
    private final Set<Integer> closedInstruments = new HashSet<>();
    private final IntPredicate dealerOnline = this::isDealerOnline;
    /// T-0355 (RQ-21): how lists are decided and timed.
    private RfqListSettings listSettings = RfqListSettings.DEFAULTS;
    /// T-0355, ADR 065: the one view of a request (or a list's line) with the ids the engine gave it.
    private final RequestView requestView = new RequestView();
    private @Nullable RfqProcessor[] listProcessors = new RfqProcessor[16];
    private int[] listReasons = new int[16];
    private String[] listTexts = new String[16];
    private long[] listLineIds = new long[16];
    private int[] listDealers = new int[64];

    /// T-0363: what a participant's disconnects ended, by its participant number.
    private final Map<Integer, ArrayDeque<Ended>> endedByParticipant = new HashMap<>();
    /// Rule DC-3: the withdrawals on disconnect that wait for a pending check.
    private final DealerWithdrawals withdrawals;
    /// ADR 048: cleared by [#stop]: the loop ends between commands, never in the middle of one.
    private volatile boolean running = true;
    /// ADR 048: the RFQ command log, and the number of the last command taken.
    private RfqCommandLog commandLog = RfqCommandLog.NONE;
    private long lastSeqNo;
    /// T-0309: the quote-selection strategy's name and when this run started, in every record. ADR 065: the
    /// run's start is the logged time of its start command.
    private String selectionStrategyName = "";
    private long venueStartTimeMs;
    /// ADR 065 (section 4): the counters the engine gives ids from; the highest RFQ id given is
    /// [#nextRfqId].
    private long nextRfqId;
    private long nextQuoteId;
    private long nextResponseRef;
    /// T-0363: how many of the latest RFQs are remembered.
    private long rememberedRfqs = Long.MAX_VALUE;
    /// ADR 065: the run's risk answer timeout (section 6), and dealer-limit action.
    private long riskAnswerTimeoutMs = DEFAULT_RISK_ANSWER_TIMEOUT_MS;
    private boolean withdrawOnDealerLimit;

    // Configuration for the run (ADR 065: the start command's)
    private boolean allowDealerQuoteUpdate;
    private boolean allowNegotiation;
    private int quantityMatchingPolicy;  // 0=EXACT, 1=DEALER_QUANTITY, 2=MINIMUM
    private int executionMode;           // 0=EXPLICIT, 1=AUTO_BEST

    /// Constructs the engine on the system clock. All dependencies are injected by `market-app`; the run's
    /// settings then come from the start command ([#start]).
    ///
    /// @param processorPoolArg pre-allocated pool of RFQ processors
    /// @param commandConsumerArg inbound command drain source
    /// @param eventPublisherArg outbound event publisher
    /// @param selectionStrategy quote selection/ranking strategy, until a start command names one
    /// @param tradeReporterArg trade fill reporter
    /// @param leaseHolderArg HA lease holder for primary/standby
    /// @param timerCommandPublisherArg synthetic timer command publisher
    /// @param quoteTypeEnforcerArg QuoteType validation policy
    /// @param maxConcurrentRfqs registry capacity
    /// @param allowDealerQuoteUpdateArg allow quote replacement
    /// @param allowNegotiationArg enable counter-offer negotiation
    /// @param quantityMatchingPolicyArg 0=EXACT, 1=DEALER_QUANTITY, 2=MINIMUM
    /// @param executionModeArg 0=EXPLICIT, 1=AUTO_BEST
    /// @param selectionTimeoutSeconds selection phase timeout (0 disables)
    /// @param negotiationTimeoutSeconds negotiation phase timeout (0 disables)
    /// @param maxTimerSeconds upper bound on any timer duration
    public RfqEngine(
            final RfqProcessorPool processorPoolArg,
            final RfqCommandConsumer commandConsumerArg,
            final RfqEventPublisher eventPublisherArg,
            final QuoteSelectionStrategy selectionStrategy,
            final RfqTradeReporter tradeReporterArg,
            final @Nullable RfqLeaseHolder leaseHolderArg,
            final RfqTimerCommandPublisher timerCommandPublisherArg,
            final QuoteTypeEnforcer quoteTypeEnforcerArg,
            final int maxConcurrentRfqs,
            final boolean allowDealerQuoteUpdateArg,
            final boolean allowNegotiationArg,
            final int quantityMatchingPolicyArg,
            final int executionModeArg,
            final int selectionTimeoutSeconds,
            final int negotiationTimeoutSeconds,
            final long maxTimerSeconds) {
        this(processorPoolArg, commandConsumerArg, eventPublisherArg, selectionStrategy, tradeReporterArg,
                leaseHolderArg, timerCommandPublisherArg, quoteTypeEnforcerArg, maxConcurrentRfqs,
                allowDealerQuoteUpdateArg, allowNegotiationArg, quantityMatchingPolicyArg, executionModeArg,
                selectionTimeoutSeconds, negotiationTimeoutSeconds, maxTimerSeconds, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock, which stamps each command's logged time.
    ///
    /// @param processorPoolArg see the constructor without a clock
    /// @param commandConsumerArg see the constructor without a clock
    /// @param eventPublisherArg see the constructor without a clock
    /// @param selectionStrategy see the constructor without a clock
    /// @param tradeReporterArg see the constructor without a clock
    /// @param leaseHolderArg see the constructor without a clock
    /// @param timerCommandPublisherArg see the constructor without a clock
    /// @param quoteTypeEnforcerArg see the constructor without a clock
    /// @param maxConcurrentRfqs see the constructor without a clock
    /// @param allowDealerQuoteUpdateArg see the constructor without a clock
    /// @param allowNegotiationArg see the constructor without a clock
    /// @param quantityMatchingPolicyArg see the constructor without a clock
    /// @param executionModeArg see the constructor without a clock
    /// @param selectionTimeoutSeconds see the constructor without a clock
    /// @param negotiationTimeoutSeconds see the constructor without a clock
    /// @param maxTimerSeconds see the constructor without a clock
    /// @param clockArg the venue clock
    public RfqEngine(
            final RfqProcessorPool processorPoolArg,
            final RfqCommandConsumer commandConsumerArg,
            final RfqEventPublisher eventPublisherArg,
            final QuoteSelectionStrategy selectionStrategy,
            final RfqTradeReporter tradeReporterArg,
            final @Nullable RfqLeaseHolder leaseHolderArg,
            final RfqTimerCommandPublisher timerCommandPublisherArg,
            final QuoteTypeEnforcer quoteTypeEnforcerArg,
            final int maxConcurrentRfqs,
            final boolean allowDealerQuoteUpdateArg,
            final boolean allowNegotiationArg,
            final int quantityMatchingPolicyArg,
            final int executionModeArg,
            final int selectionTimeoutSeconds,
            final int negotiationTimeoutSeconds,
            final long maxTimerSeconds,
            final VenueClock clockArg) {
        this.processorPool = processorPoolArg;
        this.clock = clockArg;
        this.commandConsumer = commandConsumerArg;
        this.eventPublisher = eventPublisherArg;
        this.withdrawals = new DealerWithdrawals(eventPublisherArg::publishWithdrawalsDone);
        // T-0305: nothing but an ExecutionReport is published to a dealer that is away (#298).
        eventPublisherArg.setAwayDealer(p -> trackDealerSessions && reportedDealers.contains(p)
                && !onlineDealers.contains(p));
        // ADR 065: the engine names each event's target by its participant number, which the event carries;
        // it goes to the participant's live session, if any.
        eventPublisherArg.setParticipantOf(RfqEngine::sameParticipant);
        eventPublisherArg.setTargetOf(participants::sessionOf);
        this.tradeReporter = tradeReporterArg;
        this.leaseHolder = leaseHolderArg;
        this.timerCommandPublisher = timerCommandPublisherArg;
        this.quoteTypeEnforcer = quoteTypeEnforcerArg;
        this.allowDealerQuoteUpdate = allowDealerQuoteUpdateArg;
        this.allowNegotiation = allowNegotiationArg;
        this.quantityMatchingPolicy = quantityMatchingPolicyArg;
        this.executionMode = executionModeArg;

        this.registry = new RfqRegistry(maxConcurrentRfqs * 2);
        this.terminalScratch = new ArrayList<>(maxConcurrentRfqs);
        this.sweepScratch = new ArrayList<>(maxConcurrentRfqs);
        this.windowManager = new QuoteWindowManager(maxTimerSeconds);
        this.quoteTimerHorizonMs = Math.max(1L, maxTimerSeconds) * 1000L;
        this.selectionTimeoutMonitor = new SelectionTimeoutMonitor(selectionTimeoutSeconds);
        this.negotiationTimeoutMonitor = new NegotiationTimeoutMonitor(negotiationTimeoutSeconds);
        this.quoteSelector = new QuoteSelector(selectionStrategy);
    }

    /// ADR 065: an event's participant is its target, the engine naming each target by participant number.
    private static int sameParticipant(final int target) {
        return target;
    }

    /// Main processing loop. Called from the consumer thread.
    /// Drains the inbound transport and dispatches each command.
    public void run() {
        final PollIdle.Idler idler = PollIdle.newIdler();
        while (running && !Thread.currentThread().isInterrupted()) {
            int drained = commandConsumer.drain(this::onCommand, DRAIN_LIMIT);
            idler.idle(drained);
        }
    }

    /// ADR 048: numbers the command, logs it with the venue time, then applies it at that time.
    ///
    /// @param command the command
    void onCommand(final RfqCommand command) {
        long seqNo = ++lastSeqNo;
        long timeMs = clock.millis();
        commandLog.append(seqNo, timeMs, command);
        eventPublisher.beginCommand(seqNo, timeMs);
        apply(command);
    }

    /// ADR 048: stops the loop of [#run] after the command being applied, so that no command is half
    /// logged or half journaled.
    public void stop() {
        running = false;
    }

    /// T-0309 (RQ-9): the best-execution record's quote slots and the strategy's name, for the processors
    /// that are free; tests call it before the first command, a start command sets it for its run.
    ///
    /// @param maxQuotes the quotes listed per RFQ, at least `market.rfq.max-dealers`
    /// @param selectionStrategy the quote-selection strategy's name
    void configureBestExecution(final int maxQuotes, final String selectionStrategy) {
        this.selectionStrategyName = selectionStrategy;
        processorPool.forEach(p -> {
            if (p.state() == null) {
                p.configureBestExecution(maxQuotes, selectionStrategy, venueStartTimeMs);
            }
        });
    }

    /// ADR 048: sets the RFQ command log; the numbering continues from its last command.
    ///
    /// @param logArg the log
    public void setCommandLog(final RfqCommandLog logArg) {
        this.commandLog = logArg;
        this.lastSeqNo = logArg.lastSeqNo();
    }

    /// ADR 048: the number of the last command taken; for tests.
    ///
    /// @return the number
    long lastSeqNo() {
        return lastSeqNo;
    }

    // --- ADR 065 (section 5): the start ---------------------------------------------------------------

    /// ADR 065 (section 5): the start, before the engine takes any other command. The command log is replayed
    /// from its start into the engine with every event it makes compared with the journal's, one by one,
    /// and not written (nothing printed, no timer armed); events past the journal's end are written,
    /// unprinted. A difference, or events left in the journal past the replay's end, refuse the start. Then
    /// the start command is logged and applied: it carries `settings` (the run's venue settings and restart
    /// mode), clears the sessions of the run before and, under END, ends every RFQ still open, under REBUILD
    /// keeps them and re-arms their timers.
    ///
    /// @param log the command log, read from its start
    /// @param journal a reader of the event journal from its start
    /// @param comparator how an event made is compared with the journal's
    /// @param settings the run's settings
    /// @throws RfqReplayMismatchException when the replay does not match the journal
    public void start(final RfqCommandSource log, final RfqEventReader journal, final RfqEventComparator comparator,
                      final RfqRunSettings settings) {
        replay(log, journal, comparator);
        onCommand(new RfqStartCommand(settings));
    }

    /// ADR 065 (section 5): a start's replay, without its start command; the tests' replay check runs it alone.
    ///
    /// @param log the command log, read from its start
    /// @param journal a reader of the event journal from its start
    /// @param comparator how an event made is compared with the journal's
    void replay(final RfqCommandSource log, final RfqEventReader journal, final RfqEventComparator comparator) {
        eventPublisher.beginReplay(journal, comparator);
        long[] replayed = {0L};
        log.forEach((seqNo, timeMs, command) -> {
            lastSeqNo = seqNo;
            eventPublisher.beginCommand(seqNo, timeMs);
            apply(command);
            replayed[0]++;
        });
        long written = eventPublisher.replayWritten();
        eventPublisher.endReplay();
        if (replayed[0] > 0) {
            LOG.info("RFQ start: {} command(s) replayed, {} event(s) checked against the journal, {} written past "
                + "its end; {} RFQ(s) open", replayed[0], eventPublisher.replayCompared(), written, registry.size());
        }
    }

    /// ADR 065 (section 5): the start command applied: its run's settings, its start time; the run before's
    /// sessions, dealers online and session numbers cleared, without the disconnect rules; under END each RFQ
    /// still open ends, "Venue restarted" (ADR 048 section 5); under REBUILD they go on. Outside a replay the
    /// timers of what remains are armed.
    private void onStart(final RfqCommand command) {
        RfqRunSettings settings = command.runSettings();
        if (settings != null) {
            applyRunSettings(settings);
        }
        venueStartTimeMs = eventPublisher.commandTimeMs();
        participants.clearSessions();
        clientIds.clearSessions();
        onlineDealers.clear();
        onlineDealerIdsStale = true;
        if (settings == null || settings.restartMode() == RfqRunSettings.RESTART_END) {
            endEveryOpenRfq();
        }
        if (!eventPublisher.replaying()) {
            rearmTimers();
        }
    }

    /// ADR 048 section 5 (END): each RFQ still open ends, "Venue restarted", told to its requester and to
    /// every dealer it invited by participant, and kept for their QuoteStatusRequests (T-0363).
    private void endEveryOpenRfq() {
        long now = eventPublisher.commandTimeMs();
        dayCut.forgetDeferred(); // every selection waiting for a cut's marker ends here
        forEachLive(processor -> {
            long rfqId = processor.rfqId();
            int instrumentId = processor.instrumentId();
            int requester = processor.requesterSessionId();
            remember(requester, new Ended(rfqId, 0L, instrumentId, false, 0L, 0L, 0L, 0L, VENUE_RESTARTED));
            eventPublisher.publishRestartEnded(requester, rfqId, instrumentId, false, VENUE_RESTARTED);
            for (int i = 0; i < processor.invitedCount(); i++) {
                int dealer = processor.invitedDealer(i);
                remember(dealer, new Ended(rfqId, 0L, instrumentId, true, 0L, 0L, 0L, 0L, VENUE_RESTARTED));
                eventPublisher.publishRestartEnded(dealer, rfqId, instrumentId, true, VENUE_RESTARTED);
            }
            processor.endByRestart(VENUE_RESTARTED, now);
            endPendingCheck(processor);
        });
    }

    /// ADR 065 (section 6): an RFQ with a pending check ended at a start (END): the check ends, journaled
    /// (`RISK_RESOLVED`, ended) when it was asked, and the day's cut stops waiting for it.
    private void endPendingCheck(final RfqProcessor processor) {
        RfqSelection selection = processor.selection();
        if (!selection.pending()) {
            return;
        }
        if (selection.asked()) {
            pendingChecks.remove(selection.checkId());
            eventPublisher.publishRiskResolved(selection.checkId(), processor.rfqId(), RfqEvent.RISK_ENDED);
        }
        boolean beforeCut = selection.beforeCut();
        selection.dropWaiting(withdrawals::applied); // the RFQ has ended: no quote of it is live
        selection.reset();
        if (beforeCut) {
            cutSelectionEnded();
        }
    }

    /// ADR 065 (section 2): after a replay, every deadline the state holds is armed: the windows still
    /// open, each live quote's expiry, the selection and reply windows. One already past fires at the timer
    /// thread's next pass.
    private void rearmTimers() {
        long now = eventPublisher.commandTimeMs();
        registry.forEach(processor -> {
            long rfqId = processor.rfqId();
            if (processor.quotingOpen()) {
                timerCommandPublisher.scheduleWindowExpiry(rfqId, processor.windowCloseTimeEpochMs());
            }
            for (final Quote q : processor.quoteCollector().collectAllActiveQuotes()) {
                long validUntil = ((QuoteEntry) q).validUntilTime();
                if (validUntil > 0) {
                    timerCommandPublisher.scheduleQuoteExpiry(rfqId, q.quoteId(),
                        Math.min(validUntil, now + quoteTimerHorizonMs));
                }
            }
            // A deadline is held only while it can fire: the selection's in QUOTES_PRESENTED (a counter raises
            // the generation), the reply window's while the counter is outstanding (cleared with it).
            if (processor.held().selectionDeadlineMs() > 0) {
                timerCommandPublisher.scheduleSelectionTimeout(rfqId, processor.held().selectionDeadlineMs(),
                    processor.selectionGeneration());
            }
            if (processor.held().negotiationDeadlineMs() > 0) {
                timerCommandPublisher.scheduleNegotiationTimeout(rfqId, processor.held().negotiationDeadlineMs(),
                    processor.counterQuoteId());
            }
            // ADR 065 (section 6): a check asked and not answered keeps its timer.
            RfqSelection selection = processor.selection();
            if (selection.asked()) {
                timerCommandPublisher.scheduleRiskTimeout(rfqId, selection.deadlineMs(), selection.checkId());
            }
        });
    }

    /// ADR 065 (section 3): the run's venue settings, from its start command.
    private void applyRunSettings(final RfqRunSettings s) {
        applyCapacities(s.maxConcurrentRfqs(), s.maxDealers());
        this.maxPerRequesterInstrument = Math.max(0, s.maxPerRequesterInstrument());
        windowManager.setMaxTimerSeconds(s.maxTimerSeconds());
        windowManager.setMinTimerSeconds(s.minWindowSeconds());
        this.quoteTimerHorizonMs = s.quoteTimerHorizonMs() > 0 ? s.quoteTimerHorizonMs()
            : Math.max(1L, s.maxTimerSeconds()) * 1000L;
        selectionTimeoutMonitor.setTimeoutSeconds(s.selectionTimeoutSeconds());
        negotiationTimeoutMonitor.setTimeoutSeconds(s.negotiationTimeoutSeconds());
        this.riskAnswerTimeoutMs = s.riskAnswerTimeoutMs() > 0 ? s.riskAnswerTimeoutMs()
            : DEFAULT_RISK_ANSWER_TIMEOUT_MS;
        this.allowNegotiation = s.allowNegotiation();
        this.allowDealerQuoteUpdate = s.allowDealerQuoteUpdate();
        this.quantityMatchingPolicy = s.quantityMatchingPolicy();
        this.executionMode = s.executionMode();
        quoteTypeEnforcer.configure(s.requireQuoteTypeSpecification(), s.defaultQuoteType(),
            s.requestDefaultQuoteType());
        this.quoteSelector = new QuoteSelector(switch (s.selectionStrategy()) {
            case RfqRunSettings.SELECTION_BEST_PRICE_AND_SIZE -> new BestPriceAndSizeStrategy();
            case RfqRunSettings.SELECTION_WEIGHTED -> new WeightedStrategy(s.priceWeight(), s.sizeWeight());
            default -> new BestPriceStrategy();
        });
        String name = switch (s.selectionStrategy()) {
            case RfqRunSettings.SELECTION_BEST_PRICE_AND_SIZE -> "BEST_PRICE_AND_SIZE";
            case RfqRunSettings.SELECTION_WEIGHTED -> "WEIGHTED";
            default -> "BEST_PRICE";
        };
        configureBestExecution(s.bestExecutionMaxQuotes(), name);
        this.listSettings = new RfqListSettings(s.listRejectWholeList(), s.listWholeListInvitation(),
            s.listQuoteWindowSeconds(), s.listSelectionTimeoutSeconds());
        setRememberedRfqs(s.rememberedRfqs());
        this.trackDealerSessions = s.trackDealerSessions();
        this.withdrawOnDealerLimit = s.dealerLimitAction() == RfqRunSettings.DEALER_LIMIT_WITHDRAW_QUOTE;
    }

    /// ADR 065 (section 3): the run's capacities. The pool grows here, at a start, never while trading.
    private void applyCapacities(final int maxConcurrentRfqs, final int maxDealers) {
        this.maxLiveRfqs = maxConcurrentRfqs > 0 ? maxConcurrentRfqs : Integer.MAX_VALUE;
        processorPool.ensureCapacity(maxConcurrentRfqs, maxDealers);
        if (maxDealers > 0) {
            processorPool.forEach(p -> p.dealerLimit(maxDealers));
        }
    }

    /// ADR 065: the run's risk answer timeout, from its start command; for tests.
    ///
    /// @return the timeout, ms
    long riskAnswerTimeoutMs() {
        return riskAnswerTimeoutMs;
    }

    /// ADR 065: the logged time of the run's start command (the best-execution records' venue start).
    ///
    /// @return epoch ms, 0 before any start command
    long venueStartTimeMs() {
        return venueStartTimeMs;
    }

    /// T-0363, ADR 048: keeps what ended for the participant's QuoteStatusRequests, and journals it.
    private void remember(final int participantId, final Ended e) {
        ArrayDeque<Ended> ended = endedOf(participantId);
        if (ended == null) {
            return;
        }
        ended.addLast(e);
        eventPublisher.publishEndedRecord(participantId, e.rfqId(), e.quoteId(), e.instrumentId(), e.dealer(),
            e.bid(), e.offer(), e.bidSize(), e.offerSize(), e.text());
    }

    /// Dispatches a single command to the appropriate handler.
    private void apply(final RfqCommand command) {
        checksInCommand = 0;
        int type = command.commandType();
        switch (type) {
            case 1 -> onQuoteRequest(command);
            case 2 -> onQuote(command);
            case 3 -> onQuoteCancel(command);
            case 4 -> onQuoteResponse(command);
            case 5 -> onTimerExpiry(command);
            case 6 -> onDealerPass(command);
            case 7 -> onSessionDown(command);
            case 8 -> onSessionUp(command);
            case 9 -> onInstrumentClosed(command);
            case 10 -> onStatusRequest(command);
            case 11 -> closedInstruments.remove(command.instrumentId());
            case 12 -> onStart(command);
            // T-0307 (ADR 049): the end of a business date, for settlement; no RFQ changes.
            case 13 -> onEodCut(command.quantity());
            case 14 -> onRiskAnswer(command);
            default -> LOG.warn("Unknown RFQ command type: {}", type);
        }
    }

    /// ADR 065: the trade reporter, none while a start replays (nothing is printed twice).
    private RfqTradeReporter reporter() {
        return eventPublisher.replaying() ? NO_PRINT : tradeReporter;
    }

    private long now() {
        return eventPublisher.commandTimeMs();
    }

    private boolean isDealerOnline(final int dealer) {
        return !trackDealerSessions || onlineDealers.contains(dealer);
    }

    // Identity, not equality: processors are pooled and reused.
    @SuppressWarnings("ReferenceEquality")
    private boolean isRegistered(final RfqProcessor processor) {
        return registry.get(processor.rfqId()) == processor;
    }

    /// ADR 065 (section 6): a trade refused for the dealer's limits withdraws its quote; tests set it before
    /// the first command, a start command for its run.
    ///
    /// @param withdraw `true` for `WITHDRAW_QUOTE`
    void setWithdrawOnDealerLimit(final boolean withdraw) {
        this.withdrawOnDealerLimit = withdraw;
    }

    // --- ADR 065 (section 4): participants, ids, context records --------------------------------------

    /// The participant behind a session: its logon's, or, for a session that sent a command with no logon
    /// before it, one numbered now under the session's own name.
    private int participantOfSession(final int session) {
        if (session == 0) {
            return 0;
        }
        int participant = participants.participantOf(session);
        if (participant == 0) {
            participant = numberParticipant(IMPLICIT_COMP_ID + session);
            participants.logon(session, participant, RfqParticipants.Facts.NONE);
        }
        return participant;
    }

    /// Numbers a CompID; the first time, a `PARTICIPANT` record is journaled.
    private int numberParticipant(final String compId) {
        int before = participants.count();
        int participant = participants.number(compId);
        if (participants.count() > before) {
            eventPublisher.publishParticipant(participant, compId);
        }
        return participant;
    }

    /// The context record of a command echoing a client's id (none for an empty id).
    private void context(final int participant, final int kind, final String clientId, final long venueId,
                         final long rfqId) {
        if (!clientId.isEmpty()) {
            eventPublisher.publishContext(participant, kind, clientId, venueId, rfqId);
        }
    }

    /// A new RFQ (or list) id; the clients' ids of RFQs no longer remembered are forgotten.
    private long newRfqId() {
        long id = ++nextRfqId;
        if (rememberedRfqs < id) {
            clientIds.forgetUpTo(id - rememberedRfqs);
        }
        return id;
    }

    /// T-0363, ADR 065: the highest RFQ id given (T-0355: a list's highest line id); for tests.
    ///
    /// @return the RFQ id
    long latestRfqId() {
        return nextRfqId;
    }

    /// ADR 065: the highest quote id given; for tests.
    ///
    /// @return the quote id
    long latestQuoteId() {
        return nextQuoteId;
    }

    /// ADR 065: the highest response reference given; for tests.
    ///
    /// @return the reference
    long latestResponseRef() {
        return nextResponseRef;
    }

    /// ADR 065: the participant number of a CompID, 0 when no logon named it; for tests.
    ///
    /// @param compId the CompID
    /// @return the number, or 0
    int participantNumber(final String compId) {
        return participants.numberOf(compId);
    }

    /// ADR 065: the live sessions and their participants; for tests.
    ///
    /// @return session number to participant
    Map<Integer, Integer> liveSessions() {
        return participants.sessions();
    }

    /// ADR 065: the dealers logged on, by participant number; for tests.
    ///
    /// @return the dealers
    int[] onlineDealers() {
        return onlineDealerIds().clone();
    }

    // --- QuoteRequest ---------------------------------------------------------------------------------

    private void onQuoteRequest(final RfqCommand command) {
        int session = command.sessionId();
        int requester = participantOfSession(session);
        String clientId = command.clientId().toString();
        if (!clientId.isEmpty() && clientIds.quoteReqIdUsed(session, clientId)) {
            context(requester, RfqEvent.CLIENT_ID_QUOTE_REQ_ID, clientId, 0L, 0L);
            refuseDuplicateRequest(command, requester, DUPLICATE_QUOTE_REQ_ID + clientId);
            return;
        }
        if (command.lineCount() > 0) {
            onQuoteList(command, session, requester, clientId);
            return;
        }
        long rfqId = newRfqId();
        if (!clientId.isEmpty()) {
            clientIds.claimQuoteReqId(session, clientId, rfqId);
        }
        context(requester, RfqEvent.CLIENT_ID_QUOTE_REQ_ID, clientId, rfqId, rfqId);
        int instrumentId = command.instrumentId();
        String refusal = requestRefusal(requester, instrumentId);
        if (refusal != null) {
            eventPublisher.publishRequestRejected(requester, rfqId, instrumentId, refusalReason(refusal), refusal);
            return;
        }
        RfqProcessor processor = claimProcessor();
        if (processor == null) {
            eventPublisher.publishRequestRejected(requester, rfqId, instrumentId, RfqEventPublisher.REJECT_OTHER,
                "RFQ capacity exceeded");
            return;
        }
        entryPolicy.set(command, command.instrumentTerms());
        configureForOpen(processor, instrumentId, 0L);
        requestView.wrap(command, -1, rfqId, 0);
        if (processor.prepare(requestView, requester, entryPolicy.router(), dealerOnline, onlineDealerIds(),
                entryPolicy)) {
            processor.commit(windowManager, eventPublisher, true);
            scheduleWindow(processor);
        } else {
            processor.refusePrepared(eventPublisher);
        }
        registry.put(rfqId, processor);
        afterCommand(processor);
    }

    /// A duplicate QuoteReqID refused: a single request's QuoteRequestReject, or a list's, each line.
    private void refuseDuplicateRequest(final RfqCommand command, final int requester, final String text) {
        int lines = command.lineCount();
        if (lines == 0) {
            eventPublisher.publishRequestRejected(requester, 0L, command.instrumentId(), RfqEventPublisher.REJECT_OTHER,
                text);
            return;
        }
        for (int i = 0; i < lines; i++) {
            eventPublisher.publishRequestRejected(requester, 0L, command.lineInstrumentId(i),
                RfqEventPublisher.REJECT_OTHER, text, i, lines);
        }
    }

    /// The engine's own refusals of a request before any processor: the instrument closed, the
    /// requester's limit on live RFQs (T-0301, Feature 011 Rule RF-D-2).
    private @Nullable String requestRefusal(final int requester, final int instrumentId) {
        if (closedInstruments.contains(instrumentId)) {
            return NOT_CONTINUOUS;
        }
        if (maxPerRequesterInstrument > 0 && liveRfqs(requester, instrumentId) >= maxPerRequesterInstrument) {
            return LIMIT_EXCEEDED;
        }
        return null;
    }

    /// ADR 065 (section 3): a free processor, unless the run's limit on live RFQs is reached.
    private @Nullable RfqProcessor claimProcessor() {
        return processorPool.claimed() >= maxLiveRfqs ? null : processorPool.claim();
    }

    private static int refusalReason(final String refusal) {
        return refusal.equals(NOT_CONTINUOUS) ? RfqEventPublisher.REJECT_EXCHANGE_CLOSED
            : RfqEventPublisher.REJECT_EXCEEDS_LIMIT;
    }

    /// What every processor is told before it is prepared: the run's best-execution identity, how it
    /// presents and executes (from the entry's terms and the run), and (ADR 065) the venue settings that act
    /// on an open RFQ, which it keeps for its life.
    private void configureForOpen(final RfqProcessor processor, final int instrumentId, final long listId) {
        processor.identifyBestExecution(selectionStrategyName, venueStartTimeMs);
        processor.configure(entryPolicy.sealedPresentation(instrumentId), executionMode == 1 /* AUTO_BEST */,
            quantityMatchingPolicy);
        processor.listId(listId);
        int listTimeout = listSettings.selectionTimeoutSeconds();
        long selectionTimeout = listId != 0 && listTimeout >= 0 ? listTimeout * 1000L
            : selectionTimeoutMonitor.timeoutMs();
        processor.held().capture(allowNegotiation, allowDealerQuoteUpdate, selectionTimeout, withdrawOnDealerLimit,
            quoteSelector);
    }

    /// T-0355 (RQ-21, Feature 011 design "Lists"): decides an RFQ list in one step. Every line is checked as
    /// a single request is, its dealers chosen, before any is opened or answered. ADR 065: the list's id and
    /// its lines' from the engine's RFQ counter, the list's first.
    private void onQuoteList(final RfqCommand command, final int session, final int requester,
                             final String clientId) {
        int lines = command.lineCount();
        ensureListScratch(lines);
        long listId = newRfqId();
        for (int i = 0; i < lines; i++) {
            listLineIds[i] = newRfqId();
        }
        if (!clientId.isEmpty()) {
            clientIds.claimQuoteReqId(session, clientId, listId);
        }
        context(requester, RfqEvent.CLIENT_ID_QUOTE_REQ_ID, clientId, listId, listId);
        int firstFailure = -1;
        int firstListFailure = -1;
        for (int i = 0; i < lines; i++) {
            listProcessors[i] = null;
            listReasons[i] = 0;
            listTexts[i] = "";
            if (!prepareLine(command, requester, listId, i)) {
                if (firstFailure < 0) {
                    firstFailure = i;
                }
                RfqProcessor processor = listProcessors[i];
                if (firstListFailure < 0 && processor != null && processor.refusalIsTheLists()) {
                    firstListFailure = i;
                }
            }
        }
        // T-0313: one disclosure model a list; the list's refusal, before any line's.
        int mixed = firstOtherModel(command, lines);
        if (mixed > 0) {
            listReasons[mixed] = RfqEventPublisher.REJECT_OTHER;
            listTexts[mixed] = "lines " + command.lineNumber(0) + " and " + command.lineNumber(mixed)
                + " have different disclosure models";
            refuseList(command, requester, lines, mixed);
        } else if (firstFailure >= 0 && listSettings.rejectWholeList()) {
            refuseList(command, requester, lines, firstFailure);
        } else if (firstListFailure >= 0) {
            refuseList(command, requester, lines, firstListFailure);
        } else {
            openList(command, requester, lines);
        }
    }

    /// T-0355: a list not refused as a whole: each line that passed opens and each that did not is refused,
    /// in line order, then the invitations under `invitation: WHOLE_LIST`.
    private void openList(final RfqCommand command, final int requester, final int lines) {
        boolean inviteNow = !listSettings.wholeListInvitation();
        for (int i = 0; i < lines; i++) {
            RfqProcessor processor = listProcessors[i];
            if (listReasons[i] != 0) {
                if (processor != null) {
                    processor.refusePrepared(eventPublisher);
                    registry.put(processor.rfqId(), processor);
                    afterCommand(processor);
                } else {
                    eventPublisher.publishRequestRejected(requester, listLineIds[i], command.lineInstrumentId(i),
                        listReasons[i], listTexts[i]);
                }
                listProcessors[i] = null;
            } else if (processor != null) {
                processor.commit(windowManager, eventPublisher, inviteNow);
                scheduleWindow(processor);
                registry.put(processor.rfqId(), processor);
            }
        }
        if (!inviteNow) {
            inviteByDealer(lines);
        }
        for (int i = 0; i < lines; i++) {
            RfqProcessor processor = listProcessors[i];
            if (processor != null) {
                afterCommand(processor);
                listProcessors[i] = null;
            }
        }
    }

    /// T-0313: the first line whose disclosure model differs from the first line's; 0 when all agree.
    private int firstOtherModel(final RfqCommand command, final int lines) {
        RfqDisclosure first = lineModel(command, 0);
        for (int i = 1; i < lines; i++) {
            if (lineModel(command, i) != first) {
                return i;
            }
        }
        return 0;
    }

    private RfqDisclosure lineModel(final RfqCommand command, final int line) {
        RfqProcessor processor = listProcessors[line];
        if (processor != null) {
            return processor.disclosure();
        }
        RfqInstrumentTerms terms = command.lineInstrumentTerms(line);
        return (terms != null ? terms : EntryPolicy.DEFAULT_TERMS).disclosure();
    }

    /// T-0355: the checks of one line, as a single request's, and its processor's.
    private boolean prepareLine(final RfqCommand command, final int requester, final long listId, final int line) {
        int instrumentId = command.lineInstrumentId(line);
        String refusal = requestRefusal(requester, instrumentId);
        if (refusal != null) {
            return failLine(line, refusalReason(refusal), refusal);
        }
        RfqProcessor processor = claimProcessor();
        if (processor == null) {
            return failLine(line, RfqEventPublisher.REJECT_OTHER, "RFQ capacity exceeded");
        }
        listProcessors[line] = processor;
        entryPolicy.set(command, command.lineInstrumentTerms(line));
        configureForOpen(processor, instrumentId, listId);
        requestView.wrap(command, line, listLineIds[line], listSettings.quoteWindowSeconds());
        if (!processor.prepare(requestView, requester, entryPolicy.router(), dealerOnline, onlineDealerIds(),
                entryPolicy)) {
            listReasons[line] = processor.refusalReason();
            listTexts[line] = processor.refusalText();
            return false;
        }
        return true;
    }

    private boolean failLine(final int line, final int reason, final String text) {
        listReasons[line] = reason;
        listTexts[line] = text;
        return false;
    }

    /// T-0355: a list refused as a whole: every processor released unopened, every line refused as one group.
    private void refuseList(final RfqCommand command, final int requester, final int lines, final int firstFailure) {
        for (int i = 0; i < lines; i++) {
            RfqProcessor processor = listProcessors[i];
            if (processor != null) {
                processor.abandon();
                processor.reset();
                processorPool.release(processor);
                listProcessors[i] = null;
            }
        }
        int reason = listReasons[firstFailure];
        String text = "Line " + command.lineNumber(firstFailure) + ": " + listTexts[firstFailure];
        for (int i = 0; i < lines; i++) {
            eventPublisher.publishRequestRejected(requester, listLineIds[i], command.lineInstrumentId(i), reason, text,
                i, lines);
        }
    }

    /// T-0355: under `invitation: WHOLE_LIST`, each dealer's invitations to the lines that opened, one group
    /// a dealer, the dealers in the order first met, each group in line order.
    private void inviteByDealer(final int lines) {
        int dealers = 0;
        for (int i = 0; i < lines; i++) {
            RfqProcessor processor = listProcessors[i];
            if (processor == null) {
                continue;
            }
            for (int d = 0; d < processor.invitedCount(); d++) {
                int dealer = processor.invitedDealer(d);
                if (indexOf(listDealers, dealers, dealer) < 0) {
                    if (dealers == listDealers.length) {
                        listDealers = Arrays.copyOf(listDealers, dealers * 2);
                    }
                    listDealers[dealers++] = dealer;
                }
            }
        }
        for (int k = 0; k < dealers; k++) {
            int dealer = listDealers[k];
            int size = 0;
            for (int i = 0; i < lines; i++) {
                if (indexOfInvited(listProcessors[i], dealer) >= 0) {
                    size++;
                }
            }
            int index = 0;
            for (int i = 0; i < lines; i++) {
                RfqProcessor processor = listProcessors[i];
                int slot = indexOfInvited(processor, dealer);
                if (processor != null && slot >= 0) {
                    processor.publishInvitation(slot, index++, size, eventPublisher);
                }
            }
        }
    }

    private static int indexOf(final int[] values, final int count, final int value) {
        for (int k = 0; k < count; k++) {
            if (values[k] == value) {
                return k;
            }
        }
        return -1;
    }

    private static int indexOfInvited(final @Nullable RfqProcessor processor, final int dealer) {
        if (processor == null) {
            return -1;
        }
        for (int d = 0; d < processor.invitedCount(); d++) {
            if (processor.invitedDealer(d) == dealer) {
                return d;
            }
        }
        return -1;
    }

    private void ensureListScratch(final int lines) {
        if (listProcessors.length < lines) {
            int size = Math.max(lines, listProcessors.length * 2);
            listProcessors = new @Nullable RfqProcessor[size];
            listReasons = new int[size];
            listTexts = new String[size];
            listLineIds = new long[size];
        }
    }

    /// T-0355: whether an id is a list's (no RFQ has it) with a live line, for a command naming it.
    private boolean hasLiveLineOf(final long listId) {
        boolean[] found = {false};
        registry.forEach(processor -> {
            if (!processor.isTerminal() && processor.listId() == listId) {
                found[0] = true;
            }
        });
        return found[0];
    }

    /// T-0355, ADR 065: a single request, or one line of an RFQ list, seen as a single request's
    /// QuoteRequest under the RFQ id the engine gave it; reused for every request ([#wrap]). A line without
    /// ExpireTime closes as if it had one `market.rfq.list.quote-window-seconds` from the request (the
    /// command's logged time), where that is set. The requester is the engine's participant, which the
    /// processor is given; the view names no participant of its own.
    private final class RequestView implements RfqCommand {
        private @Nullable RfqCommand request;
        private int line;
        private long rfqId;
        private long expireTimeMs;

        void wrap(final RfqCommand requestArg, final int lineArg, final long rfqIdArg, final int windowSeconds) {
            this.request = requestArg;
            this.line = lineArg;
            this.rfqId = rfqIdArg;
            if (lineArg < 0) {
                this.expireTimeMs = requestArg.expireTimeMs();
            } else {
                long sent = requestArg.lineExpireTimeMs(lineArg);
                this.expireTimeMs = sent != 0 || windowSeconds <= 0 ? sent : now() + windowSeconds * 1000L;
            }
        }

        private RfqCommand request() {
            RfqCommand wrapped = request;
            if (wrapped == null) {
                throw new IllegalStateException("No request wrapped");
            }
            return wrapped;
        }

        private boolean single() {
            return line < 0;
        }

        @Override public int commandType() { return 1; }
        @Override public int sessionId() { return request().sessionId(); }
        @Override public int side() { return single() ? request().side() : request().lineSide(line); }
        @Override public int timerType() { return 0; }
        @Override public int quoteType() {
            return single() ? request().quoteType() : request().lineQuoteType(line);
        }
        @Override public long rfqId() { return rfqId; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() {
            return single() ? request().instrumentId() : request().lineInstrumentId(line);
        }
        @Override public long bidPrice() { return 0L; }
        @Override public long askPrice() { return 0L; }
        @Override public long bidQuantity() { return 0L; }
        @Override public long askQuantity() { return 0L; }
        @Override public long quantity() {
            return single() ? request().quantity() : request().lineQuantity(line);
        }
        @Override public long expireTimeMs() { return expireTimeMs; }
        @Override public int firmId() { return request().firmId(); }
        @Override public int accountId() {
            return single() ? request().accountId() : request().lineAccountId(line);
        }
        @Override public int namedDealerCount() {
            return single() ? request().namedDealerCount() : request().lineNamedDealerCount(line);
        }
        @Override public int namedDealer(final int index) {
            return single() ? request().namedDealer(index) : request().lineNamedDealer(line, index);
        }
    }

    // --- Quotes ---------------------------------------------------------------------------------------

    private void onQuote(final RfqCommand command) {
        int session = command.sessionId();
        int dealer = participantOfSession(session);
        long rfqId = command.rfqId();
        String clientId = command.clientId().toString();
        if (!clientId.isEmpty() && clientIds.quoteIdUsed(dealer, session, clientId)) {
            context(dealer, RfqEvent.CLIENT_ID_QUOTE_ID, clientId, 0L, rfqId);
            eventPublisher.publishQuoteStatusUpdate(dealer, rfqId, 0L, RfqEventPublisher.QS_REJECTED,
                String.format(USED_QUOTE_ID, clientId));
            return;
        }
        long quoteId = ++nextQuoteId;
        if (!clientId.isEmpty()) {
            clientIds.claimQuoteId(dealer, clientId, rfqId, quoteId);
        }
        context(dealer, RfqEvent.CLIENT_ID_QUOTE_ID, clientId, quoteId, rfqId);
        RfqProcessor processor = registry.get(rfqId);
        if (processor == null) {
            eventPublisher.publishQuoteStatusUpdate(dealer, rfqId, quoteId, 5, "Quote window has closed");
            return;
        }
        if (processor.selection().actsOnHeld(dealer, 0L)) {
            // ADR 065 (section 6): the held quote's update waits for the risk answer.
            await(processor, RfqSelection.WAIT_QUOTE, command, dealer, quoteId, false, "");
            return;
        }
        applyQuote(processor, command, dealer, quoteId);
        afterCommand(processor);
    }

    /// A dealer's quote on an open RFQ, under the venue's id the engine gave it: its ValidUntilTime checked,
    /// then taken, and its expiry timer armed.
    private void applyQuote(final RfqProcessor processor, final RfqCommand command, final int dealer,
                            final long quoteId) {
        long validUntil = command.expireTimeMs();
        String invalid = validityRefusal(processor, validUntil);
        if (invalid != null) {
            eventPublisher.publishQuoteStatusUpdate(dealer, processor.rfqId(), quoteId, 5, invalid);
            return;
        }
        boolean accepted = processor.onQuote(command, dealer, quoteId, windowManager, eventPublisher,
            processor.held().allowsQuoteUpdate(), quantityMatchingPolicy);
        if (accepted && validUntil > 0) {
            armQuoteExpiry(processor.rfqId(), quoteId, validUntil);
        }
    }

    /// T-0303 (Feature 011 Rule Q-S-6): a quote's ValidUntilTime must be after the logged time and, while
    /// quoting is open, no later than the RFQ's ExpireTime where its quote life is END_AT_CLOSE (T-0361).
    private @Nullable String validityRefusal(final RfqProcessor processor, final long validUntil) {
        if (validUntil <= 0) {
            return null;
        }
        if (validUntil <= now()) {
            return "ValidUntilTime (62) has passed";
        }
        if (processor.quotingOpen() && processor.quotesEndAtClose()
                && validUntil > processor.windowCloseTimeEpochMs()) {
            return "ValidUntilTime (62) is after the RFQ's ExpireTime";
        }
        return null;
    }

    /// T-0361: arms a quote's expiry timer at its ValidUntilTime, or the horizon from the logged time if that
    /// comes first; armed again when it fires before the ValidUntilTime. Nothing is armed during a replay.
    private void armQuoteExpiry(final long rfqId, final long quoteId, final long validUntil) {
        if (!eventPublisher.replaying()) {
            timerCommandPublisher.scheduleQuoteExpiry(rfqId, quoteId,
                Math.min(validUntil, now() + quoteTimerHorizonMs));
        }
    }

    /// ADR 065: arms an RFQ just opened at its window's deadline (none during a replay); the window manager
    /// caps every close, so there always is one.
    private void scheduleWindow(final RfqProcessor processor) {
        long close = processor.windowCloseTimeEpochMs();
        if (!eventPublisher.replaying()) {
            timerCommandPublisher.scheduleWindowExpiry(processor.rfqId(), close);
        }
    }

    /// T-0361, ADR 065: a quote's expiry timer fired; the quote expires if its ValidUntilTime is not after
    /// the logged time, else (the timer was armed at the horizon) the timer is armed again.
    private void onQuoteExpiryTimer(final RfqProcessor processor, final long rfqId, final long quoteId) {
        long validUntil = processor.liveQuoteValidUntil(quoteId);
        if (validUntil > now()) {
            armQuoteExpiry(rfqId, quoteId, validUntil);
            return;
        }
        processor.onQuoteExpired(quoteId, eventPublisher);
    }

    /// T-0301 (ADR 047): a QuoteCancel is the dealer's. It withdraws the dealer's quote named (ADR 065: by
    /// its own QuoteID, or the venue's), or its live quote on the RFQ named (quote id 0), or on every RFQ.
    private void onQuoteCancel(final RfqCommand command) {
        int dealer = participantOfSession(command.sessionId());
        long rfqId = command.rfqId();
        long quoteId = command.quoteId();
        String named = command.quoteClientId().toString();
        if (!named.isEmpty()) {
            RfqClientIds.DealerQuote own = clientIds.quote(dealer, named);
            if (own == null) {
                context(dealer, RfqEvent.CLIENT_ID_QUOTE_ID, named, 0L, rfqId); // refused: its answer echoes it
                eventPublisher.publishQuoteStatusUpdate(dealer, rfqId, 0L, RfqEventPublisher.QS_QUOTE_NOT_FOUND,
                    UNKNOWN_QUOTE_ID + named);
                return;
            }
            rfqId = own.rfqId();
            quoteId = own.quoteId();
        }
        if (rfqId == 0) {
            forEachLive(processor -> dealerCancel(processor, dealer, 0L, false));
            return;
        }
        RfqProcessor processor = registry.get(rfqId);
        if (processor == null && quoteId == 0 && hasLiveLineOf(rfqId)) {
            // T-0355: Cancel All naming a list's id: the dealer's live quotes on every line of it.
            long listId = rfqId;
            forEachLive(line -> {
                if (line.listId() == listId) {
                    dealerCancel(line, dealer, 0L, false);
                }
            });
            return;
        }
        if (processor == null) {
            eventPublisher.publishQuoteStatusUpdate(dealer, rfqId, quoteId, RfqEventPublisher.QS_QUOTE_NOT_FOUND,
                "Unknown RFQ");
            return;
        }
        dealerCancel(processor, dealer, quoteId, true);
        afterCommand(processor);
    }

    /// A dealer's cancel on one RFQ; ADR 065 (section 6): a cancel of the quote a pending check holds waits.
    private void dealerCancel(final RfqProcessor processor, final int dealer, final long quoteId,
                              final boolean acknowledgeMissing) {
        if (processor.selection().actsOnHeld(dealer, quoteId)) {
            await(processor, RfqSelection.WAIT_CANCEL, null, dealer, quoteId, acknowledgeMissing, "");
            return;
        }
        processor.onDealerCancel(dealer, quoteId, eventPublisher, acknowledgeMissing);
    }

    /// T-0301: the requester's live RFQs on the instrument.
    private int liveRfqs(final int requester, final int instrumentId) {
        int[] live = {0};
        registry.forEach(processor -> {
            if (!processor.isTerminal() && processor.isRequester(requester)
                    && processor.instrumentId() == instrumentId) {
                live[0]++;
            }
        });
        return live[0];
    }

    /// T-0301 (Feature 011 Rule RF-D-2): sets the limit on live RFQs per requester and instrument; tests set
    /// it before the first command, a start command for its run.
    ///
    /// @param limit the limit; 0 for none
    void setMaxConcurrentRfqsPerRequesterInstrument(final int limit) {
        this.maxPerRequesterInstrument = limit;
    }

    private void onQuoteResponse(final RfqCommand command) {
        int session = command.sessionId();
        int participant = participantOfSession(session);
        long rfqId = command.rfqId();
        int code = command.side(); // the engine's code
        boolean dealerAnswer = code == RfqCommand.RESPONSE_DEALER_ACCEPTS
                || code == RfqCommand.RESPONSE_DEALER_DECLINES;
        String clientId = command.clientId().toString();
        if (!clientId.isEmpty() && clientIds.quoteRespIdUsed(session, participant, clientId)) {
            context(participant, RfqEvent.CLIENT_ID_QUOTE_RESP_ID, clientId, 0L, rfqId);
            refuseUsedResponseId(command, participant, dealerAnswer, String.format(USED_QUOTE_RESP_ID, clientId));
            return;
        }
        long ref = ++nextResponseRef;
        if (!clientId.isEmpty()) {
            clientIds.claimQuoteRespId(session, clientId, rfqId);
        }
        context(participant, RfqEvent.CLIENT_ID_QUOTE_RESP_ID, clientId, ref, rfqId);
        RfqProcessor processor = registry.get(rfqId);
        if (processor == null) {
            respondOnEnded(command, participant, code, dealerAnswer, ref);
            return;
        }
        if (dealerAnswer) {
            dealerAnswer(processor, command, participant, ref);
            afterCommand(processor);
            return;
        }
        // T-0301: only the RFQ's requester may hit, counter or pass.
        if (!processor.isRequester(participant)) {
            eventPublisher.publishQuoteReject(participant, rfqId, "Only the RFQ's requester may respond to its quotes");
            return;
        }
        if (processor.selection().pending()) {
            respondWhileSelecting(processor, command, code, ref);
            return;
        }
        switch (code) {
            case 0 -> processor.onHitLift(command.quoteId(), eventPublisher, now(), ref, command.responseSide(),
                    command.quantity());
            case 1 -> processor.onCounter(command, ref, eventPublisher, processor.held().allowsNegotiation(), now());
            case 6 -> processor.onRequesterPass(eventPublisher);
            default -> LOG.warn("Unknown QuoteRespType: {} for rfqId={}", code, rfqId);
        }
        afterCommand(processor);
    }

    /// T-0357 (Feature 011 design "Counters"): the countered dealer accepts (2) or declines (3); ADR 065
    /// (section 6): refused "Selection in progress" while the RFQ's risk check is pending.
    private void dealerAnswer(final RfqProcessor processor, final RfqCommand command, final int participant,
                              final long ref) {
        if (processor.selection().pending()) {
            processor.refuseWhileSelecting(2, participant, command.quoteId(), ref, 0, eventPublisher);
        } else if (command.side() == RfqCommand.RESPONSE_DEALER_ACCEPTS) {
            processor.onCounterAccepted(participant, command.quoteId(), command.bidPrice(), ref, now(),
                eventPublisher);
        } else {
            processor.onCounterDeclined(participant, command.quoteId(), eventPublisher);
        }
    }

    /// ADR 065 (section 6): the requester's response on an RFQ whose risk check is pending: an acceptance or
    /// a counter is refused "Selection in progress"; its pass waits for the answer.
    private void respondWhileSelecting(final RfqProcessor processor, final RfqCommand command, final int code,
                                       final long ref) {
        if (code == 6 /* pass */) {
            await(processor, RfqSelection.WAIT_REQUESTER_PASS, null, processor.requesterSessionId(), 0L, false, "");
        } else {
            processor.refuseWhileSelecting(code == 1 ? 1 : 0, 0, command.quoteId(), ref, command.responseSide(),
                eventPublisher);
        }
    }

    /// ADR 065: a QuoteRespID used again, refused as the session layer refused it: an ExecutionReport reject
    /// to a requester, a QuoteStatusReport 5 to a dealer.
    private void refuseUsedResponseId(final RfqCommand command, final int participant, final boolean dealerAnswer,
                                      final String text) {
        if (dealerAnswer) {
            eventPublisher.publishQuoteStatusUpdate(participant, command.rfqId(), command.quoteId(),
                RfqEventPublisher.QS_REJECTED, text);
        } else {
            eventPublisher.publishResponseRejected(participant, command.rfqId(), command.quoteId(),
                command.instrumentId(), namedSide(command), text, 0L);
        }
    }

    private static int namedSide(final RfqCommand command) {
        int named = command.responseSide();
        return named == RfqCommand.RESPONSE_SIDE_BUY ? 0 : named == RfqCommand.RESPONSE_SIDE_SELL ? 1 : -1;
    }

    /// T-0303 (api-contracts "RFQ over FIX 4.4", Refusals): a response on an RFQ that has ended.
    private void respondOnEnded(final RfqCommand command, final int participant, final int code,
                                final boolean dealerAnswer, final long ref) {
        if (code == 0 /* hit/lift */) {
            eventPublisher.publishResponseRejected(participant, command.rfqId(), command.quoteId(),
                command.instrumentId(), namedSide(command), "Quote no longer active: the RFQ has ended", ref);
        } else if (dealerAnswer) {
            RfqProcessor.refuseAnswerOnEnded(eventPublisher, participant, command.rfqId(), command.quoteId());
        } else {
            eventPublisher.publishCounterStatus(participant, command.rfqId(), 0L, RfqEventPublisher.QS_REJECTED,
                "The RFQ has ended", ref);
        }
    }

    /// ADR 065 (section 2): a timer's expiry, applied only when it matches a deadline the RFQ still holds
    /// (a quote's: when its ValidUntilTime is not after the logged time); any other is passed over. Section 6:
    /// a risk check's timeout; while a check is pending, the RFQ's timers (window, selection, reply window, the
    /// held quote's expiry) wait for its answer.
    private void onTimerExpiry(final RfqCommand command) {
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null) {
            return; // RFQ already terminal
        }
        int timerType = command.timerType();
        if (timerType == RfqTimerCommandPublisher.RISK_TIMEOUT) {
            onRiskTimeout(processor, command.quoteId(), command.expireTimeMs());
            return;
        }
        RfqSelection selection = processor.selection();
        if (selection.pending() && (timerType != 2 || command.quoteId() == selection.quoteId())) {
            await(processor, RfqSelection.WAIT_TIMER, command, 0, command.quoteId(), false, "");
            return;
        }
        applyTimer(processor, command);
        afterCommand(processor);
    }

    private void applyTimer(final RfqProcessor processor, final RfqCommand command) {
        long deadline = command.expireTimeMs();
        int timerType = command.timerType();
        switch (timerType) {
            case 1 -> {
                if (deadline == 0L || deadline == processor.windowCloseTimeEpochMs()) {
                    processor.onWindowExpired(eventPublisher);
                }
            }
            case 2 -> onQuoteExpiryTimer(processor, command.rfqId(), command.quoteId());
            // T-0357: a selection timer carries its selection generation, a reply window its countered quote.
            case 3 -> processor.onSelectionTimeout(command.quoteId(), deadline, eventPublisher);
            case 4 -> processor.onNegotiationTimeout(command.quoteId(), deadline, eventPublisher);
            default -> LOG.warn("Unknown timer type: {} for rfqId={}", timerType, command.rfqId());
        }
    }

    /// T-0303: a dealer declines to quote (QuoteRequestReject, reason 10).
    private void onDealerPass(final RfqCommand command) {
        int dealer = participantOfSession(command.sessionId());
        int lines = command.lineCount();
        if (lines > 0) {
            // T-0355: a pass of several lines of a list, each line by its RFQ id.
            for (int i = 0; i < lines; i++) {
                RfqProcessor line = registry.get(command.lineRfqId(i));
                if (line != null) {
                    dealerPass(line, dealer);
                    afterCommand(line);
                }
            }
            return;
        }
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null) {
            return; // the RFQ has ended: nothing to decline
        }
        dealerPass(processor, dealer);
        afterCommand(processor);
    }

    /// ADR 065 (section 6): the held dealer's pass, which withdraws the held quote, waits for the answer.
    private void dealerPass(final RfqProcessor processor, final int dealer) {
        if (processor.selection().actsOnHeld(dealer, 0L)) {
            await(processor, RfqSelection.WAIT_DEALER_PASS, null, dealer, 0L, false, "");
        } else {
            processor.onDealerPass(dealer, eventPublisher);
        }
    }

    // --- Sessions -------------------------------------------------------------------------------------

    /// T-0303 (Feature 011 Rules DC-1, DC-2): a session went down. The RFQs its participant requested end; as
    /// a dealer it is no longer invited, and its live quotes are withdrawn when its `rfq-cancel-on-disconnect`
    /// is on ([RfqCommand#side] 1). T-0363: what it ended is kept under the participant. ADR 065: the session's
    /// handle and its clients' ids of this logon are forgotten.
    private void onSessionDown(final RfqCommand command) {
        int session = command.sessionId();
        int participant = participants.participantOf(session);
        if (participant == 0) {
            return;
        }
        boolean dealer = participants.factsOf(participant).deals();
        boolean withdraw = command.side() == 1 && dealer;
        if (dealer) {
            onlineDealerIdsStale |= onlineDealers.remove(participant);
        }
        int[] waiting = {0};
        forEachLive(processor -> {
            boolean selecting = processor.selection().pending();
            if (processor.isRequester(participant)) {
                if (selecting) {
                    await(processor, RfqSelection.WAIT_REQUESTER_DOWN, null, participant, 0L, false, "");
                } else {
                    requesterDown(processor, participant);
                }
            } else if (withdraw) {
                if (processor.selection().actsOnHeld(participant, 0L)) {
                    await(processor, RfqSelection.WAIT_DEALER_DOWN, null, participant, 0L, false, "");
                    waiting[0]++;
                } else {
                    dealerDown(processor, participant);
                }
            }
        });
        ArrayDeque<Ended> ended = endedByParticipant.get(participant);
        if (ended != null && ended.isEmpty()) {
            endedByParticipant.remove(participant);
        }
        if (withdraw) {
            withdrawals.disconnected(participant, waiting[0]);
        }
        participants.logoff(session);
        clientIds.forgetSession(session);
    }

    /// T-0303 (Rule DC-1): the requester disconnected: its RFQ ends, kept under the participant (T-0363).
    private void requesterDown(final RfqProcessor processor, final int participant) {
        if (processor.isTerminal()) {
            return;
        }
        remember(participant, new Ended(processor.rfqId(), 0L, processor.instrumentId(), false, 0L, 0L, 0L, 0L,
            REQUESTER_DISCONNECTED));
        processor.endByVenue(REQUESTER_DISCONNECTED, eventPublisher);
    }

    /// T-0303 (Rule DC-2): the dealer disconnected with `rfq-cancel-on-disconnect` on: its live quote is
    /// withdrawn, kept under the participant (T-0363).
    private void dealerDown(final RfqProcessor processor, final int participant) {
        QuoteEntry live = processor.isInvited(participant) && !processor.isTerminal()
            ? processor.quoteCollector().liveQuoteOf(participant) : null;
        if (live != null) {
            remember(participant, new Ended(processor.rfqId(), live.quoteId(), processor.instrumentId(), true,
                live.bidPrice(), live.askPrice(), live.statedBidQuantity(), live.statedOfferQuantity(),
                DEALER_DISCONNECTED));
        }
        processor.onDealerDown(participant, eventPublisher);
    }

    /// T-0363: what the participant's disconnects ended and the venue still remembers, created when absent;
    /// `null` for an unknown participant (0).
    private @Nullable ArrayDeque<Ended> endedOf(final int participantId) {
        if (participantId == 0) {
            return null;
        }
        ArrayDeque<Ended> ended = endedByParticipant.computeIfAbsent(participantId, k -> new ArrayDeque<>());
        ended.removeIf(e -> e.rfqId() <= nextRfqId - rememberedRfqs);
        return ended;
    }

    /// T-0363: sets how many of the latest RFQs are remembered (ADR 044); tests set it before the first
    /// command, a start command for its run.
    ///
    /// @param count the number of RFQs remembered
    void setRememberedRfqs(final long count) {
        this.rememberedRfqs = Math.max(1L, count);
    }

    /// T-0303, ADR 065 (section 4): a session logged on. Its CompID is numbered (the first time, with a
    /// `PARTICIPANT` record), the session mapped to the participant, and the facts its logon carries kept;
    /// as a dealer it is invited to the RFQs opened from now on.
    private void onSessionUp(final RfqCommand command) {
        int session = command.sessionId();
        String compId = command.compId().toString();
        int participant = numberParticipant(compId.isEmpty() ? IMPLICIT_COMP_ID + session : compId);
        participants.logon(session, participant,
            new RfqParticipants.Facts(command.firmId(), command.firmDeals(), command.accountId()));
        clientIds.forgetSession(session);
        if (command.firmDeals()) {
            reportedDealers.add(participant);
            onlineDealerIdsStale |= onlineDealers.add(participant);
        }
    }

    /// T-0304: the dealers logged on, as an array in participant order; rebuilt after a logon or logoff only.
    private int[] onlineDealerIds() {
        if (onlineDealerIdsStale) {
            int[] ids = new int[onlineDealers.size()];
            int i = 0;
            for (final int dealer : onlineDealers) {
                ids[i++] = dealer;
            }
            onlineDealerIds = ids;
            onlineDealerIdsStale = false;
        }
        return onlineDealerIds;
    }

    /// T-0303 (Feature 011 Rule RF-TS): the instrument left continuous trading; its open RFQs end.
    private void onInstrumentClosed(final RfqCommand command) {
        String reason = command.side() == 1 ? "Instrument halted" : "Instrument closed";
        int instrumentId = command.instrumentId();
        closedInstruments.add(instrumentId);
        forEachLive(processor -> {
            if (processor.instrumentId() != instrumentId) {
                return;
            }
            if (processor.selection().pending()) {
                await(processor, RfqSelection.WAIT_CLOSED, null, 0, 0L, false, reason);
            } else {
                processor.endByVenue(reason, eventPublisher);
            }
        });
    }

    /// T-0303 (api-contracts "RFQ over FIX 4.4", 9): a QuoteStatusRequest. One report per live quote of the
    /// participant's own RFQs, or of its own quotes, on the instrument named (0: any); QuoteStatus 9 when
    /// there is none. T-0363: also one per open RFQ of its own and per RFQ or quote a disconnect ended.
    /// ADR 065: a quote named by the dealer's own QuoteID is found by it; the QuoteID named, as sent, is
    /// journaled under the request's reference, for an answer that finds nothing.
    private void onStatusRequest(final RfqCommand command) {
        int participant = participantOfSession(command.sessionId());
        long ref = ++nextResponseRef;
        int instrument = command.instrumentId();
        String clientId = command.clientId().toString();
        context(participant, RfqEvent.CLIENT_ID_QUOTE_STATUS_REQ_ID, clientId, ref, command.rfqId());
        long rfq = command.rfqId();
        long quote = command.quoteId();
        String named = command.quoteClientId().toString(); // as sent
        context(participant, RfqEvent.CLIENT_ID_STATUS_QUOTE_ID, named, ref, rfq);
        // The dealer's own QuoteID first, as the gateway read it before: one shaped like a venue id
        // (`Q` and digits) is still its own, though the gateway may not yet have read its context.
        RfqClientIds.DealerQuote own = named.isEmpty() ? null : clientIds.quote(participant, named);
        if (own != null) {
            rfq = own.rfqId();
            quote = own.quoteId();
        } else if (!named.isEmpty() && rfq == 0L && quote == 0L) {
            eventPublisher.publishStatusReport(participant, 0, 0, instrument, RfqEventPublisher.QS_QUOTE_NOT_FOUND,
                0, 0, 0, 0L, UNKNOWN_QUOTE_ID + named, ref);
            return;
        }
        long rfqNamed = rfq;
        long quoteNamed = quote;
        int[] reports = {0};
        registry.forEach(processor -> {
            if ((instrument == 0 || processor.instrumentId() == instrument)
                    && (rfqNamed == 0 || processor.rfqId() == rfqNamed || processor.listId() == rfqNamed)) {
                reports[0] += processor.reportStatus(participant, participant, quoteNamed, ref, eventPublisher);
            }
        });
        reports[0] += reportEnded(command, participant, rfqNamed, quoteNamed, ref);
        if (reports[0] == 0) {
            eventPublisher.publishStatusReport(participant, 0, 0, instrument, RfqEventPublisher.QS_QUOTE_NOT_FOUND, 0,
                0, 0, ref);
        }
    }

    /// T-0363: the reports (QuoteStatus 6) of the participant's RFQs and quotes a disconnect ended.
    private int reportEnded(final RfqCommand command, final int participant, final long rfq, final long quote,
                            final long ref) {
        ArrayDeque<Ended> ended = endedByParticipant.containsKey(participant) ? endedOf(participant) : null;
        if (ended == null) {
            return 0;
        }
        int instrument = command.instrumentId();
        int reports = 0;
        for (final Ended e : ended) {
            if ((instrument == 0 || e.instrumentId() == instrument)
                    && (rfq == 0 || e.rfqId() == rfq || isLineOf(command, e.rfqId()))
                    && (quote == 0 || e.quoteId() == quote)) {
                eventPublisher.publishStatusReport(participant, e.rfqId(), e.quoteId(), e.instrumentId(),
                    RfqEventPublisher.QS_REMOVED_FROM_MARKET, e.bid(), e.offer(), e.bidSize(), e.offerSize(), 0L,
                    e.text(), ref, 0, 0L, 0);
                reports++;
            }
        }
        return reports;
    }

    private static boolean isLineOf(final RfqCommand command, final long rfqId) {
        for (int i = 0; i < command.lineCount(); i++) {
            if (command.lineRfqId(i) == rfqId) {
                return true;
            }
        }
        return false;
    }

    /// Runs `action` on every live RFQ, in RFQ id order, then releases those it ended.
    private void forEachLive(final Consumer<RfqProcessor> action) {
        terminalScratch.clear();
        registry.forEach(processor -> {
            if (!processor.isTerminal()) {
                action.accept(processor);
            }
            terminalScratch.add(processor);
        });
        for (final RfqProcessor processor : terminalScratch) {
            afterCommand(processor);
        }
        terminalScratch.clear();
    }

    /// T-0303: what follows a command on an RFQ. An RFQ that has ended is released. One that awaits the
    /// requester's choice is executed against its best quote under AUTO_BEST (Rule TE-2), or has its
    /// selection deadline set and armed (Rule TE-8), by the execution mode the RFQ opened under (section 3).
    /// ADR 065: each deadline from the logged time and the timeout the RFQ opened under, held by the RFQ;
    /// armed only outside a replay. Section 6: a trade the command held has its risk check asked (or
    /// deferred behind a day's cut); while a check is pending nothing else is armed.
    private void afterCommand(final RfqProcessor processor) {
        if (!processor.isTerminal() && !processor.selection().pending()) {
            if (processor.autoBest() && processor.state() == RfqSessionState.QUOTES_PRESENTED) {
                processor.autoExecuteBest(Objects.requireNonNullElse(processor.held().selector(), quoteSelector),
                    eventPublisher, now());
            }
            armSelectionTimers(processor);
        }
        RfqSelection selection = processor.selection();
        if (selection.pending() && !selection.asked() && !selection.deferred()) {
            beginCheck(processor);
        }
        if (processor.isTerminal() && isRegistered(processor)) {
            releaseProcessor(processor);
        }
    }

    /// The selection deadline when the RFQ entered `QUOTES_PRESENTED` (EXPLICIT), and a counter's reply
    /// window, each from the logged time.
    private void armSelectionTimers(final RfqProcessor processor) {
        if (processor.isTerminal() || processor.selection().pending()) {
            return;
        }
        if (!processor.autoBest() && processor.takeSelectionDue()) {
            long deadline = SelectionTimeoutMonitor.deadline(now(), processor.held().selectionTimeoutMs());
            processor.held().selectionDeadlineMs(deadline);
            if (deadline > 0 && !eventPublisher.replaying()) {
                timerCommandPublisher.scheduleSelectionTimeout(processor.rfqId(), deadline,
                    processor.selectionGeneration());
            }
        }
        if (processor.takeReplyWindowDue()) {
            // T-0357 (design "Counters"): the reply window, else the RFQ's selection timeout.
            long reply = negotiationTimeoutMonitor.timeoutMs();
            long deadline = NegotiationTimeoutMonitor.deadline(now(),
                reply > 0 ? reply : processor.held().selectionTimeoutMs());
            processor.held().negotiationDeadlineMs(deadline);
            if (deadline > 0 && !eventPublisher.replaying()) {
                timerCommandPublisher.scheduleNegotiationTimeout(processor.rfqId(), deadline,
                    processor.counterQuoteId());
            }
        }
    }

    // --- ADR 065 (section 6): risk asked of the gateway ---------------------------------------------------

    /// An effect on an RFQ whose check is pending waits for the answer, at this command's logged time.
    private void await(final RfqProcessor processor, final int kind, final @Nullable RfqCommand command,
                       final int participant, final long quoteId, final boolean flag, final String text) {
        processor.selection().await(new RfqSelection.Waiting(kind, now(), command, participant, quoteId, flag,
            text));
    }

    /// A trade the RFQ holds: its check is asked now, or, while a day's cut is held for selections under way
    /// before it, when the cut's marker is written.
    private void beginCheck(final RfqProcessor processor) {
        RfqSelection selection = processor.selection();
        if (dayCut.held() && !selection.beforeCut()) {
            selection.defer();
            dayCut.defer(processor);
        } else {
            ask(processor);
        }
    }

    /// Asks the requester's gateway to check the trade the RFQ holds: a check id from this command's number,
    /// the `RISK_CHECK` record, and the answer's timer.
    private void ask(final RfqProcessor processor) {
        RfqSelection selection = processor.selection();
        long checkId = (lastSeqNo << 16) | ++checksInCommand;
        long deadline = now() + riskAnswerTimeoutMs;
        selection.asked(checkId, deadline);
        pendingChecks.put(checkId, processor);
        int dealer = selection.dealer();
        eventPublisher.publishRiskCheck(
            new RfqEventPublisher.RiskCheckIds(checkId, processor.rfqId(), selection.quoteId(),
                processor.instrumentId()),
            new RfqEventPublisher.RiskLeg(processor.requesterSessionId(), selection.requesterFirm(),
                selection.requesterAccount(), selection.side(), selection.price(), selection.quantity()),
            new RfqEventPublisher.RiskLeg(dealer, participants.factsOf(dealer).firmId(), selection.dealerAccount(),
                selection.side() == 0 ? 1 : 0, selection.price(), selection.quantity()));
        if (!eventPublisher.replaying()) {
            timerCommandPublisher.scheduleRiskTimeout(processor.rfqId(), deadline, checkId);
        }
    }

    /// The gateway's answer, in log order; one for a check not pending (answered, timed out, ended) is passed
    /// over.
    private void onRiskAnswer(final RfqCommand command) {
        RfqProcessor processor = pendingChecks.get(command.checkId());
        if (processor == null) {
            return;
        }
        int verdict = command.riskVerdict();
        String text = command.riskText();
        resolve(processor, verdict, text.isEmpty() ? defaultRefusal(verdict) : text, command.blockedScopeKind(),
            command.blockedScopeId());
    }

    private static String defaultRefusal(final int verdict) {
        return switch (verdict) {
            case RfqCommand.RISK_DEALER_BLOCKED -> RfqRiskCheck.DEALER_BLOCKED_TEXT;
            case RfqCommand.RISK_DEALER_LIMIT -> RfqRiskCheck.DEALER_LIMIT_TEXT;
            default -> RISK_REFUSED;
        };
    }

    /// The check's timer fired: applied only when the check is still pending at that deadline. The trade is
    /// refused, "Risk check unavailable".
    private void onRiskTimeout(final RfqProcessor processor, final long checkId, final long deadline) {
        RfqSelection selection = processor.selection();
        if (!selection.asked() || selection.checkId() != checkId || selection.deadlineMs() != deadline) {
            return;
        }
        resolve(processor, RfqCommand.RISK_REQUESTER_LIMIT, RISK_CHECK_UNAVAILABLE, RfqCommand.BLOCKED_SCOPE_NONE, 0);
    }

    /// A pending check ends: the held trade executes or is refused, `RISK_RESOLVED` follows; on a blocked
    /// dealer its quotes inside the blocked scope are withdrawn on every RFQ (Rule RK-5); then the effects that
    /// waited are applied, each at its own logged time; then, if the RFQ can still trade, AUTO_BEST goes on;
    /// and a day's cut waiting for the selection is told when it has ended.
    private void resolve(final RfqProcessor processor, final int verdict, final String text, final int scopeKind,
                         final int scopeId) {
        RfqSelection selection = processor.selection();
        long checkId = selection.checkId();
        int heldDealer = selection.dealer();
        pendingChecks.remove(checkId);
        if (verdict == RfqCommand.RISK_PASS) {
            processor.executeHeld(eventPublisher, reporter(), checkId);
            eventPublisher.publishRiskResolved(checkId, processor.rfqId(), RfqEvent.RISK_TRADED);
        } else {
            processor.refuseHeld(verdict, text, eventPublisher);
            eventPublisher.publishRiskResolved(checkId, processor.rfqId(), RfqEvent.RISK_REFUSED);
        }
        selection.release();
        if (verdict == RfqCommand.RISK_DEALER_BLOCKED) {
            withdrawBlockedScope(scopeKind, scopeId, heldDealer, processor);
        }
        applyWaiting(processor);
        boolean beforeCut = selection.beforeCut();
        afterCommand(processor);
        if (beforeCut && !(isRegistered(processor) && selection.pending())) {
            selection.beforeCut(false);
            cutSelectionEnded();
        }
    }

    /// Rule RK-5: every live quote inside the blocked scope is withdrawn on every RFQ, by the dealer's logon
    /// facts and each quote's account; a quote a pending check holds is withdrawn after its own answer. The RFQ
    /// whose answer this is goes on only after its waiting effects (`resolving`).
    private void withdrawBlockedScope(final int kind, final int id, final int heldDealer,
                                      final RfqProcessor resolving) {
        Predicate<QuoteEntry> inScope = switch (kind) {
            case RfqCommand.BLOCKED_SCOPE_PARTICIPANT -> q -> q.dealerSessionId() == id;
            case RfqCommand.BLOCKED_SCOPE_FIRM ->
                q -> id != 0 && participants.factsOf(q.dealerSessionId()).firmId() == id;
            case RfqCommand.BLOCKED_SCOPE_ACCOUNT -> q -> id != 0 && q.accountId() == id;
            default -> q -> q.dealerSessionId() == heldDealer;
        };
        sweepScratch.clear();
        registry.forEach(sweepScratch::add);
        for (final RfqProcessor processor : sweepScratch) {
            if (!isRegistered(processor)) {
                continue;
            }
            if (processor.withdrawInScope(inScope, eventPublisher)) {
                await(processor, RfqSelection.WAIT_VENUE_WITHDRAW, null, 0, processor.selection().quoteId(), false,
                    "");
            }
            if (!processor.equals(resolving)) {
                afterCommand(processor);
            }
        }
        sweepScratch.clear();
    }

    /// The effects that waited for the check, in log order, each at its own logged time and each answered as
    /// it would have been; the command's own time is restored after.
    private void applyWaiting(final RfqProcessor processor) {
        long commandTime = now();
        RfqSelection selection = processor.selection();
        for (RfqSelection.Waiting w = selection.nextWaiting(); w != null; w = selection.nextWaiting()) {
            eventPublisher.applyAt(w.timeMs());
            applyWaitingEffect(processor, w);
            armSelectionTimers(processor);
        }
        eventPublisher.applyAt(commandTime);
    }

    private void applyWaitingEffect(final RfqProcessor processor, final RfqSelection.Waiting w) {
        RfqCommand command = w.command();
        switch (w.kind()) {
            case RfqSelection.WAIT_QUOTE -> applyQuote(processor, Objects.requireNonNull(command), w.participant(),
                w.quoteId());
            case RfqSelection.WAIT_CANCEL -> processor.onDealerCancel(w.participant(), w.quoteId(), eventPublisher,
                w.flag());
            case RfqSelection.WAIT_DEALER_PASS -> processor.onDealerPass(w.participant(), eventPublisher);
            case RfqSelection.WAIT_DEALER_DOWN -> {
                dealerDown(processor, w.participant());
                withdrawals.applied(w.participant());
            }
            case RfqSelection.WAIT_REQUESTER_PASS -> processor.onRequesterPass(eventPublisher);
            case RfqSelection.WAIT_REQUESTER_DOWN -> requesterDown(processor, w.participant());
            case RfqSelection.WAIT_CLOSED -> processor.endByVenue(w.text(), eventPublisher);
            case RfqSelection.WAIT_TIMER -> applyTimer(processor, Objects.requireNonNull(command));
            case RfqSelection.WAIT_VENUE_WITHDRAW -> processor.withdrawByVenueAfterWait(w.quoteId(), eventPublisher);
            default -> processor.onWindowExpired(eventPublisher); // WAIT_WINDOW_CLOSE
        }
    }

    // --- ADR 065 (section 6): the day's cut waits for the selections before it -------------------------------

    /// T-0307 (ADR 049): the end of a business date. ADR 065: applied while selections are under way (a check
    /// asked and pending), the cut is held, its marker journaled when the last of them has ended.
    private void onEodCut(final long date) {
        int[] underWay = {0};
        if (!dayCut.held()) {
            registry.forEach(processor -> {
                if (processor.selection().asked()) {
                    processor.selection().beforeCut(true);
                    underWay[0]++;
                }
            });
        }
        dayCut.apply(date, underWay[0], eventPublisher::publishEodCut);
    }

    /// A selection under way at the held cut ended; the last writes the marker, then asks the checks of the
    /// selections that entered while it was held, in the order they entered.
    private void cutSelectionEnded() {
        for (final RfqProcessor processor : dayCut.selectionEnded(eventPublisher::publishEodCut)) {
            if (isRegistered(processor) && processor.selection().deferred()) {
                ask(processor);
            }
        }
    }

    /// ADR 065: whether a day's cut is held; for tests.
    ///
    /// @return `true` while held
    boolean cutHeld() {
        return dayCut.held();
    }

    /// ADR 065: the risk checks asked and not yet answered; for tests (a digest of the state).
    ///
    /// @return how many
    int pendingCheckCount() {
        return pendingChecks.size();
    }

    /// T-0303: whether only the dealers logged on are invited; tests set it before the first command, a start
    /// command for its run.
    ///
    /// @param track `true` to invite only dealers logged on
    void setTrackDealerSessions(final boolean track) {
        this.trackDealerSessions = track;
    }

    /// T-0303: whether a dealer may revise its quote; tests set it before the first command.
    ///
    /// @param allow `true` to let a dealer's new quote replace its live one
    void setAllowDealerQuoteUpdate(final boolean allow) {
        this.allowDealerQuoteUpdate = allow;
    }

    /// T-0355: how lists are decided and timed; tests set it before the first command.
    ///
    /// @param settings the list settings
    void setListSettings(final RfqListSettings settings) {
        this.listSettings = settings;
    }

    /// T-0361: the shortest window a request's ExpireTime may give; tests set it before the first command.
    ///
    /// @param seconds the minimum, 0 or more
    void setMinWindowSeconds(final long seconds) {
        windowManager.setMinTimerSeconds(seconds);
    }

    /// T-0357: a live RFQ's processor, for tests; `null` when it has ended.
    ///
    /// @param rfqId the RFQ
    /// @return its processor, or `null`
    @Nullable RfqProcessor processorOf(final long rfqId) {
        return registry.get(rfqId);
    }

    /// ADR 065: calls `action` with every RFQ open, in RFQ id order; for tests (a digest of the state).
    ///
    /// @param action the action
    void forEachOpen(final Consumer<RfqProcessor> action) {
        registry.forEach(action);
    }

    /// ADR 065 (T-0310): what a replay rebuilds that no other accessor shows, for the tests' replay check: the
    /// counters, the participants, the clients' ids, the dealers online and reported, the closed instruments,
    /// the ended records, the pending checks and the day's cut.
    ///
    /// @return the digest
    String stateDigest() {
        return "ids=" + nextRfqId + '/' + nextQuoteId + '/' + nextResponseRef + " start=" + venueStartTimeMs
            + "\n" + participants + "\n" + clientIds + "\nonline=" + onlineDealers + " reported="
            + new TreeSet<>(reportedDealers) + " closed=" + new TreeSet<>(closedInstruments) + "\nended="
            + new TreeMap<>(endedByParticipant) + " withdrawing=" + withdrawals + "\nchecks="
            + new TreeSet<>(pendingChecks.keySet()) + " cut=" + dayCut;
    }

    /// T-0309 (RQ-9): every RFQ that opened passes here when it ends; its best-execution record is completed
    /// and journaled before the processor is reset. A refused request has none.
    private void releaseProcessor(final RfqProcessor processor) {
        long rfqId = processor.rfqId();
        if (processor.finishBestExecution(Objects.requireNonNullElse(processor.held().selector(), quoteSelector),
                RfqEngine::sameParticipant, eventPublisher.commandTimeMs())) {
            eventPublisher.publishBestExecution(processor.bestExecution());
        }
        registry.remove(rfqId);
        windowManager.onRfqClosed(rfqId); // T-0271
        processor.reset();
        processorPool.release(processor);
    }
}
