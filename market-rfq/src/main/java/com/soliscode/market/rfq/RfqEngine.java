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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.PollIdle;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandLog;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.api.RfqSessionState;
import com.soliscode.market.api.VenueClock;

/// RFQ lifecycle engine. Single-threaded command processing.
///
/// Owns the command consumer loop and dispatches to per-RFQ processors.
/// All mutable state (RfqRegistry, QuoteWindowManager, PerQuoteExpiryMonitor)
/// is accessed exclusively from the consumer thread -- no locking.
///
/// Thread safety: NOT thread-safe. The consumer thread is the sole accessor.
/// Timer signals arrive via the inbound transport (sequenced in Topology B/C,
/// queued in Topology A) and are processed on the consumer thread.
public class RfqEngine {

    /// T-0363: the reasons a disconnect ends an RFQ or a quote, in Text.
    static final String REQUESTER_DISCONNECTED = "Requester disconnected";
    static final String DEALER_DISCONNECTED = "Quote withdrawn: the dealer disconnected";
    /// ADR 048: the reason an RFQ open at a restart ended, in Text.
    static final String VENUE_RESTARTED = "Venue restarted";
    /// T-0309: the journal schema version from which every RFQ's end is followed by its best-execution
    /// record in the same command ([#recover]'s crash rule).
    static final int BEST_EXECUTION_SCHEMA_VERSION = 11;

    private static final Logger LOG = LoggerFactory.getLogger(RfqEngine.class);
    private static final int DRAIN_LIMIT = 64;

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

    /// ADR 048: an RFQ the journal shows open at a restart: its requester and the dealers it invited,
    /// by participant id. T-0309: and its open time (`REQUEST_ACCEPTED`'s, 0 in an older entry) and,
    /// from its invitations, the request's side, quantity and QuoteType, for its partial
    /// best-execution record.
    private static final class OpenAtRestart {
        final long rfqId;
        final int instrumentId;
        final int requester;
        final long openTimeMs;
        final List<Integer> dealers = new ArrayList<>();
        int side;
        long quantity;
        int quoteType = 1;

        OpenAtRestart(final long rfqIdArg, final int instrumentIdArg, final int requesterArg,
                      final long openTimeMsArg) {
            this.rfqId = rfqIdArg;
            this.instrumentId = instrumentIdArg;
            this.requester = requesterArg;
            this.openTimeMs = openTimeMsArg;
        }
    }

    /// T-0309 (crash rule): an RFQ whose end the journal holds with no best-execution record after it.
    ///
    /// @param open the RFQ, as its acceptance and invitations gave it
    /// @param outcome the outcome code
    /// @param text the Text the requester was told
    /// @param tradeId the trade's id, or 0
    /// @param quoteId the quote traded, or 0
    /// @param price the trade's price, or 0
    /// @param quantity the trade's quantity, or 0
    /// @param tradeSide the side the requester took (T-0312), a `TRADE_SIDE_` code
    private record Unrecorded(OpenAtRestart open, int outcome, String text, long tradeId, long quoteId, long price,
                              long quantity, int tradeSide) { }

    private final RfqRegistry registry;
    /// T-0301: RFQs that ended during a dealer's "withdraw all", released after the scan.
    private final List<RfqProcessor> terminalScratch;
    /// T-0308 (design "Risk for both sides"): the RFQs a sweep for blocked dealers' quotes visits; its
    /// own, as the sweep runs outside [#forEachLive].
    private final List<RfqProcessor> sweepScratch;
    /// T-0301 (Feature 011 Rule RF-D-2): the limit on live RFQs per requester and instrument; 0 = none.
    /// The venue sets it from `market.rfq.max-concurrent-rfqs-per-requester-instrument` (default 1).
    private int maxPerRequesterInstrument;
    private final RfqProcessorPool processorPool;
    private final RfqCommandConsumer commandConsumer;
    private final RfqEventPublisher eventPublisher;
    private final QuoteWindowManager windowManager;
    private final QuoteWindowStrategy quoteWindowStrategy;
    // RFQ timer-subsystem dependency, consumed indirectly via timerStateTracker
    @SuppressWarnings({ "UnusedVariable", "unused" })
    private final PerQuoteExpiryMonitor quoteExpiryMonitor;
    /// T-0361: the furthest ahead a quote's expiry timer is armed (`max-timer-seconds`), in ms.
    private final long quoteTimerHorizonMs;
    private final SelectionTimeoutMonitor selectionTimeoutMonitor;
    private final NegotiationTimeoutMonitor negotiationTimeoutMonitor;
    private final QuoteSelector quoteSelector;
    private final DealerRouter dealerRouter;
    @SuppressWarnings({ "UnusedVariable", "unused" }) // Feature 029 quote-type enforcement, not yet wired
    private final QuoteTypeEnforcer quoteTypeEnforcer;
    private final RfqTradeReporter tradeReporter;
    @SuppressWarnings({ "UnusedVariable", "unused" }) // HA lease holder, consumed indirectly via timer subsystem
    private final RfqLeaseHolder leaseHolder;
    private final RfqTimerCommandPublisher timerCommandPublisher;
    @SuppressWarnings({ "UnusedVariable", "unused" }) // timer state tracker; wired for future status queries
    private final RfqTimerStateTracker timerStateTracker;

    /// T-0303: the venue clock, for the quotes' ValidUntilTime.
    private final VenueClock clock;
    /// T-0303: the dealers logged on, when the session layer reports logons and disconnects
    /// ([#trackDealerSessions]); only they are invited. Otherwise every eligible dealer is.
    private final Set<Integer> onlineDealers = new HashSet<>();
    /// T-0305: every dealer the session layer has reported, logged on or not.
    private final Set<Integer> reportedDealers = new HashSet<>();
    /// T-0304: [#onlineDealers] as an array, for an RFQ whose instrument names no dealer list;
    /// rebuilt only after a dealer logs on or off.
    private int[] onlineDealerIds = new int[0];
    private boolean onlineDealerIdsStale;
    private boolean trackDealerSessions;
    /// T-0311 (RQ-11): the firms behind the dealers, the relationships and the bounds; see
    /// [#setDealerPolicy].
    private DealerPolicy dealerPolicy = DealerPolicy.OPEN;
    /// T-0308 (Feature 011 Rule RK): both sides' risk, checked before each trade; none unless set.
    private RfqRisk risk = RfqRisk.none();
    /// T-0303 (Feature 011 Rule RF-TS): instruments out of continuous trading. The session layer
    /// checks the state before it sends a QuoteRequest; this closes the window between that check
    /// and the instrument's close reaching the engine.
    private final Set<Integer> closedInstruments = new HashSet<>();
    /// [#isDealerOnline], held once so that opening an RFQ allocates no predicate.
    private final IntPredicate dealerOnline = this::isDealerOnline;
    /// T-0355 (RQ-21): how lists are decided and timed; see [#setListSettings].
    private RfqListSettings listSettings = RfqListSettings.DEFAULTS;
    /// T-0355: the one view of a list's line as a single request's command, reused for every line.
    private final LineView lineView = new LineView();
    /// T-0355: per line of the list being decided, its processor (`null` when the engine refused the
    /// line before claiming one) and its refusal; grown only when a longer list is first seen.
    private @Nullable RfqProcessor[] listProcessors = new RfqProcessor[16];
    private int[] listReasons = new int[16];
    private String[] listTexts = new String[16];
    /// T-0355: the dealers invited to some line of a list whose dealers get one QuoteRequest, in the
    /// order first met; grown only when needed.
    private int[] listDealers = new int[64];
    /// T-0303: whether an instrument's quotes are presented `SEALED` (when quoting closes) rather
    /// than `LIVE`; by default every instrument's are `LIVE`.
    private IntPredicate sealedPresentation = instrumentId -> false;

    /// T-0363: what a participant's disconnects ended, by its [RfqCommand#participantId]: its RFQs
    /// ended and its quotes withdrawn, reported to its QuoteStatusRequests on later logons for as long
    /// as the venue remembers the RFQ ([#setRememberedRfqs]). Written at a disconnect only.
    private final Map<Integer, ArrayDeque<Ended>> endedByParticipant = new HashMap<>();
    /// ADR 048: cleared by [#stop]: the loop ends between commands, never in the middle of one.
    private volatile boolean running = true;
    /// ADR 048: the RFQ command log, and the number of the last command taken.
    private RfqCommandLog commandLog = RfqCommandLog.NONE;
    private long lastSeqNo;
    /// ADR 048: each requester session's and dealer's participant id, as its commands give it,
    /// stamped on the events to it.
    private final Map<Integer, Integer> participantByTarget = new HashMap<>();
    /// ADR 048: the RFQs the RFQ event journal shows open at start-up ([#recover]), ended by the
    /// restart command.
    private final Map<Long, OpenAtRestart> openAtRestart = new HashMap<>();
    /// T-0309: the RFQs [#recover] found ended with no best-execution record after the end, in journal
    /// order.
    private final Map<Long, Unrecorded> unrecorded = new LinkedHashMap<>();
    /// T-0309: a target's participant id, 0 when not known; one instance, so that mapping a record's
    /// dealers allocates no lambda.
    private final IntUnaryOperator participantOfTarget = this::participantOf;
    /// T-0309: the quote-selection strategy's name and when this run started, in every record.
    private String selectionStrategyName = "";
    private long venueStartTimeMs;
    /// T-0363: the highest RFQ id opened, and how many of the latest RFQs the session layer remembers.
    private long latestRfqId;
    private long rememberedRfqs = Long.MAX_VALUE;

    // Configuration
    private boolean allowDealerQuoteUpdate;
    private final boolean allowNegotiation;
    private final int quantityMatchingPolicy;  // 0=EXACT, 1=DEALER_QUANTITY, 2=MINIMUM
    private final int executionMode;           // 0=EXPLICIT, 1=AUTO_BEST

    /// Constructs the engine. All dependencies are injected by `market-app`.
    /// No framework annotations.
    ///
    /// @param processorPoolArg pre-allocated pool of RFQ processors
    /// @param commandConsumerArg inbound command drain source
    /// @param eventPublisherArg outbound event publisher
    /// @param windowStrategy quote window strategy
    /// @param selectionStrategy quote selection/ranking strategy
    /// @param dealerRouterArg resolves eligible dealers per instrument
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
            final QuoteWindowStrategy windowStrategy,
            final QuoteSelectionStrategy selectionStrategy,
            final DealerRouter dealerRouterArg,
            final RfqTradeReporter tradeReporterArg,
            final RfqLeaseHolder leaseHolderArg,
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
        this(processorPoolArg, commandConsumerArg, eventPublisherArg, windowStrategy, selectionStrategy,
                dealerRouterArg, tradeReporterArg, leaseHolderArg, timerCommandPublisherArg,
                quoteTypeEnforcerArg, maxConcurrentRfqs, allowDealerQuoteUpdateArg, allowNegotiationArg,
                quantityMatchingPolicyArg, executionModeArg, selectionTimeoutSeconds,
                negotiationTimeoutSeconds, maxTimerSeconds, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock (T-0218).
    ///
    /// @param processorPoolArg see the constructor without a clock
    /// @param commandConsumerArg see the constructor without a clock
    /// @param eventPublisherArg see the constructor without a clock
    /// @param windowStrategy see the constructor without a clock
    /// @param selectionStrategy see the constructor without a clock
    /// @param dealerRouterArg see the constructor without a clock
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
            final QuoteWindowStrategy windowStrategy,
            final QuoteSelectionStrategy selectionStrategy,
            final DealerRouter dealerRouterArg,
            final RfqTradeReporter tradeReporterArg,
            final RfqLeaseHolder leaseHolderArg,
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
        // T-0305: nothing but an ExecutionReport is published to a dealer that is away (#298).
        eventPublisherArg.setAwayDealer(target -> trackDealerSessions && reportedDealers.contains(target)
                && !onlineDealers.contains(target));
        // ADR 048: every event names its target's participant, so it reaches it after a restart.
        eventPublisherArg.setParticipantOf(participantOfTarget);
        // T-0309: until configureBestExecution says otherwise, the run started now.
        this.venueStartTimeMs = clockArg.millis();
        processorPoolArg.forEach(p -> p.identifyBestExecution(selectionStrategyName, venueStartTimeMs));
        // T-0304: an instrument that names no dealer list (DealerRouter.EVERY_DEALER) is quoted by
        // every dealer logged on; the processor is given them (onlineDealerIds) with the list.
        this.dealerRouter = dealerRouterArg;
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
        this.quoteWindowStrategy = windowStrategy;
        this.windowManager =
                new QuoteWindowManager(windowStrategy, timerCommandPublisherArg, maxTimerSeconds, clockArg);
        this.quoteExpiryMonitor = new PerQuoteExpiryMonitor(timerCommandPublisherArg);
        this.quoteTimerHorizonMs = Math.max(1L, maxTimerSeconds) * 1000L;
        this.selectionTimeoutMonitor =
                new SelectionTimeoutMonitor(timerCommandPublisherArg, selectionTimeoutSeconds, clockArg);
        this.negotiationTimeoutMonitor =
                new NegotiationTimeoutMonitor(timerCommandPublisherArg, negotiationTimeoutSeconds, clockArg);
        this.quoteSelector = new QuoteSelector(selectionStrategy);
        this.timerStateTracker = new RfqTimerStateTracker();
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

    /// ADR 048: numbers the command, logs it with the venue time, then applies it.
    ///
    /// @param command the command
    void onCommand(final RfqCommand command) {
        long seqNo = ++lastSeqNo;
        long timeMs = clock.millis();
        commandLog.append(seqNo, timeMs, command);
        eventPublisher.beginCommand(seqNo, timeMs);
        int participant = command.participantId();
        if (participant != 0) {
            if (command.dealerId() != 0) {
                participantByTarget.put(command.dealerId(), participant);
            }
            if (command.sessionId() != 0) {
                participantByTarget.put(command.sessionId(), participant);
            }
        }
        apply(command);
    }

    /// ADR 048: a target's participant id, as its commands gave it; 0 when not known.
    private int participantOf(final int target) {
        return participantByTarget.getOrDefault(target, 0);
    }

    /// ADR 048: stops the loop of [#run] after the command being applied, so that no command is half
    /// logged or half journaled.
    public void stop() {
        running = false;
    }

    /// T-0309 (RQ-9): the best-execution record's settings, before [#recover] and [#run]: every pooled
    /// processor's log gets `maxQuotes` quote slots (`market.rfq.best-execution.max-quotes`), and each
    /// record names the strategy and this run's start. Without this call: the larger of 64 and the
    /// dealer capacity, no strategy name, and the engine's construction time.
    ///
    /// @param maxQuotes the quotes listed per RFQ, at least `market.rfq.max-dealers`
    /// @param selectionStrategy the quote-selection strategy's name (`market.rfq.quote-selection.strategy`)
    /// @param venueStartMs when this run of the RFQ engine started, epoch milliseconds
    public void configureBestExecution(final int maxQuotes, final String selectionStrategy, final long venueStartMs) {
        this.selectionStrategyName = selectionStrategy;
        this.venueStartTimeMs = venueStartMs;
        processorPool.forEach(p -> p.configureBestExecution(maxQuotes, selectionStrategy, venueStartMs));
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

    /// ADR 048: reads the RFQ event journal of the last runs, before any command is taken: which RFQs
    /// were open (accepted, not yet ended or traded, whether or not the session layer had sent their
    /// events), whom each invited, and what disconnects and restarts ended (T-0363), for as long as
    /// the venue remembers the RFQ.
    ///
    /// T-0309 (crash rule): an RFQ whose end (`RFQ_ENDED` to its requester, or its first fill), written
    /// under schema version 11 or later, has no `BEST_EXECUTION` after it gets a partial record,
    /// journaled here before any command, after a lone leg's repair.
    ///
    /// @param reader a reader from the journal's start
    /// @return the position of the journal's last event read; T-0307: where a lone leg was repaired,
    ///     the position before the lone leg, so that a poller starting there reads both legs
    public long recover(final RfqEventReader reader) {
        RfqEvent event;
        // T-0307: the journal's last event, and whether it is a fill's first leg without its second.
        RfqEvent lone = null;
        long beforeLone = 0L;
        long previous = 0L;
        while ((event = reader.poll()) != null) {
            if (event.eventType() == RfqEvent.TRADE_EXECUTED) {
                if (lone != null && lone.tradeId() == event.tradeId()) {
                    lone = null;
                } else {
                    lone = event;
                    beforeLone = previous;
                }
            } else {
                lone = null;
            }
            previous = reader.position();
            recoverEvent(event);
        }
        // Remembered ones only (ADR 044), as at a disconnect.
        endedByParticipant.values().forEach(d -> d.removeIf(e -> e.rfqId() <= latestRfqId - rememberedRfqs));
        endedByParticipant.values().removeIf(ArrayDeque::isEmpty);
        if (!openAtRestart.isEmpty()) {
            LOG.info("RFQ restart: {} RFQ(s) were open", openAtRestart.size());
        }
        long tail = reader.position();
        long start = tail;
        if (lone != null && lone.tradeId() != 0L && repairLoneLeg(lone)) {
            // A first poller start reads both legs, the lone one and its repair, together.
            start = beforeLone;
        }
        journalUnrecorded();
        return start;
    }

    /// ADR 048: what one journaled event tells [#recover].
    private void recoverEvent(final RfqEvent event) {
        long rfqId = event.rfqId();
        switch (event.eventType()) {
            case RfqEvent.REQUEST_ACCEPTED -> {
                latestRfqId = Math.max(latestRfqId, rfqId);
                openAtRestart.put(rfqId, new OpenAtRestart(rfqId, event.instrumentId(), event.participantId(),
                    event.transactTimeMs()));
            }
            case RfqEvent.REQUEST_REJECTED -> latestRfqId = Math.max(latestRfqId, rfqId);
            case RfqEvent.INVITATION -> recoverInvitation(event);
            case RfqEvent.RFQ_ENDED, RfqEvent.TRADE_EXECUTED -> {
                // The RFQ's first end is its requester's: the requester is told before any dealer.
                OpenAtRestart open = openAtRestart.remove(rfqId);
                if (open != null && event.schemaVersion() >= BEST_EXECUTION_SCHEMA_VERSION) {
                    unrecorded.put(rfqId, unrecordedOf(open, event));
                }
            }
            case RfqEvent.BEST_EXECUTION -> unrecorded.remove(rfqId);
            case RfqEvent.ENDED_RECORD -> recoverEnded(event);
            default -> {
                // nothing to recover
            }
        }
    }

    /// T-0363: an invitation of an RFQ open at the restart: its terms from the first, its dealers.
    private void recoverInvitation(final RfqEvent event) {
        OpenAtRestart open = openAtRestart.get(event.rfqId());
        if (open != null) {
            if (open.dealers.isEmpty()) {
                open.side = event.side();
                open.quantity = event.quantity();
                open.quoteType = event.quoteType();
            }
            if (event.participantId() != 0) {
                open.dealers.add(event.participantId());
            }
        }
    }

    /// T-0363: an RFQ or quote a disconnect or restart ended, remembered for its participant.
    private void recoverEnded(final RfqEvent event) {
        ArrayDeque<Ended> ended = endedOf(event.participantId());
        if (ended != null) {
            // T-0358: each side's size; an entry before T-0358 has its one size in quantity.
            boolean perSide = event.bidSize() > 0 || event.offerSize() > 0;
            ended.addLast(new Ended(event.rfqId(), event.quoteId(), event.instrumentId(), event.side() == 1,
                event.price(), event.offerPrice(), perSide ? event.bidSize() : event.quantity(),
                perSide ? event.offerSize() : event.quantity(), event.text()));
        }
    }

    /// T-0309: what an RFQ's end gives its partial record.
    private static Unrecorded unrecordedOf(final OpenAtRestart open, final RfqEvent end) {
        if (end.eventType() == RfqEvent.TRADE_EXECUTED) {
            // T-0312: the requester's leg, journaled first, names the side it took (a leg written before
            // T-0312 names a two-way request's 2, which traded as a sell).
            return new Unrecorded(open, RfqBestExecutionView.OUTCOME_TRADED, "", end.tradeId(), end.quoteId(),
                end.price(), end.quantity(), RfqBestExecutionView.tradeSideOf(end.side() == 0 ? 0 : 1));
        }
        int outcome = switch (end.status()) {
            case RfqEventPublisher.QS_CANCELED_ALL -> RfqBestExecutionView.OUTCOME_CANCELLED;
            case RfqEventPublisher.QS_REMOVED_FROM_MARKET -> VENUE_RESTARTED.equals(end.text())
                ? RfqBestExecutionView.OUTCOME_VENUE_RESTARTED : RfqBestExecutionView.OUTCOME_ENDED_BY_VENUE;
            default -> RfqBestExecutionView.OUTCOME_EXPIRED;
        };
        return new Unrecorded(open, outcome, end.text(), 0L, 0L, 0L, 0L, RfqBestExecutionView.TRADE_SIDE_NONE);
    }

    /// T-0309 (crash rule): a partial record for each RFQ [#recover] found ended without one, ending at
    /// the last logged command's time.
    private void journalUnrecorded() {
        if (unrecorded.isEmpty()) {
            return;
        }
        long endMs = commandLog.lastTimestampMs();
        for (final Unrecorded u : unrecorded.values()) {
            eventPublisher.publishBestExecution(partialRecord(u.open(), u.outcome(), u.text(), u.tradeId(),
                u.quoteId(), u.price(), u.quantity(), u.tradeSide(), endMs));
        }
        if (eventPublisher.publishing()) {
            LOG.warn("RFQ restart: {} RFQ(s) ended without a best-execution record; partial records journaled",
                unrecorded.size());
        } else {
            LOG.info("RFQ restart: {} RFQ(s) ended without a best-execution record; none journaled without the "
                + "lease", unrecorded.size());
        }
        unrecorded.clear();
    }

    /// T-0309: a partial best-execution record (incomplete) of an RFQ the engine lost: what the journal
    /// kept of its request and dealers, no quotes.
    private RfqBestExecution partialRecord(final OpenAtRestart open, final int outcome, final String text,
                                           final long tradeId, final long quoteId, final long price,
                                           final long quantity, final int tradeSide, final long endMs) {
        List<RfqBestExecution.Dealer> dealers = new ArrayList<>(open.dealers.size());
        for (final int dealer : open.dealers) {
            dealers.add(new RfqBestExecution.Dealer(dealer, 0, false, false, 0L, null));
        }
        long open0 = open.openTimeMs;
        return new RfqBestExecution(venueStartTimeMs, open.rfqId, open.instrumentId, open.side, open.quantity,
            open.quoteType, open.requester, 0, 0,
            executionMode == 1 ? RfqBestExecutionView.MODE_AUTO_BEST : RfqBestExecutionView.MODE_EXPLICIT,
            sealedPresentation.test(open.instrumentId) ? RfqBestExecutionView.PRESENTATION_SEALED
                : RfqBestExecutionView.PRESENTATION_LIVE,
            selectionStrategyName, open0, 0L, endMs, open0 > 0L ? endMs - open0 : 0L, outcome, text, tradeId, quoteId,
            price, quantity, tradeSide, 0L, 0L, dealers.size(), 0, 0, 0, 0, 0, true, null, null, null, dealers,
            List.of());
    }

    /// T-0307 (ADR 049): the journal ends with a trade's requester leg alone (the process stopped
    /// between the two appends). The dealer's leg is journaled from the logged QUOTE command that
    /// leg names, the last one logged before the command that executed (whose number the trade id
    /// carries): its sender is the dealer, with its participant id and account; the price, quantity
    /// and time are the leg's, the side the other. Not printed: market data is told live only.
    private boolean repairLoneLeg(final RfqEvent lone) {
        final long executedBy = RfqEventPublisher.executedBy(lone.tradeId());
        final RfqCommand[] quote = new RfqCommand[1];
        commandLog.scan((seqNo, command) -> {
            if (seqNo >= executedBy) {
                return false;
            }
            if (command.commandType() == 2 /* QUOTE */ && command.quoteId() == lone.quoteId()) {
                quote[0] = command;
            }
            return true;
        });
        RfqCommand dealer = quote[0];
        if (dealer == null) {
            LOG.warn("RFQ restart: trade {} of RFQ {} has one leg in the journal and no logged quote {}: left alone",
                lone.tradeId(), lone.rfqId(), lone.quoteId());
            return false;
        }
        eventPublisher.publishRepairedLeg(dealer.sessionId(), dealer.participantId(), lone, dealer.accountId());
        LOG.warn("RFQ restart: trade {} of RFQ {} had one leg in the journal; the dealer's leg is journaled",
            lone.tradeId(), lone.rfqId());
        return true;
    }

    /// ADR 048 (`market.rfq.restart.open-rfqs` END): logs and applies the restart command, before
    /// any other command: each RFQ [#recover] found open ends, "Venue restarted".
    public void restart() {
        onCommand(new RestartCommand());
    }

    /// The restart command ([com.soliscode.market.api.RfqCommandType#VENUE_RESTARTED]).
    private record RestartCommand() implements RfqCommand {
        @Override public int commandType() { return 12; }
        @Override public int sessionId() { return 0; }
        @Override public int side() { return 0; }
        @Override public int timerType() { return 0; }
        @Override public int quoteType() { return 0xFF; }
        @Override public long rfqId() { return 0L; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return 0; }
        @Override public long bidPrice() { return 0L; }
        @Override public long askPrice() { return 0L; }
        @Override public long bidQuantity() { return 0L; }
        @Override public long askQuantity() { return 0L; }
        @Override public long quantity() { return 0L; }
    }

    /// ADR 048 (`market.rfq.restart.open-rfqs` END): the venue restarted; each RFQ that was open ends,
    /// "Venue restarted", told to its requester and to every dealer it invited, and kept for their
    /// QuoteStatusRequests (T-0363).
    private void onVenueRestarted() {
        for (final OpenAtRestart open : openAtRestart.values()) {
            remember(open.requester, new Ended(open.rfqId, 0L, open.instrumentId, false, 0L, 0L, 0L, 0L,
                VENUE_RESTARTED));
            eventPublisher.publishRestartEnded(open.requester, open.rfqId, open.instrumentId, false,
                VENUE_RESTARTED);
            for (final int dealer : open.dealers) {
                remember(dealer, new Ended(open.rfqId, 0L, open.instrumentId, true, 0L, 0L, 0L, 0L,
                    VENUE_RESTARTED));
                eventPublisher.publishRestartEnded(dealer, open.rfqId, open.instrumentId, true, VENUE_RESTARTED);
            }
            // T-0309 (decision 5): a partial record, until RQ-10 (#310) rebuilds open RFQs.
            eventPublisher.publishBestExecution(partialRecord(open, RfqBestExecutionView.OUTCOME_VENUE_RESTARTED,
                VENUE_RESTARTED, 0L, 0L, 0L, 0L, RfqBestExecutionView.TRADE_SIDE_NONE, eventPublisher.commandTimeMs()));
        }
        openAtRestart.clear();
    }

    /// T-0363, ADR 048: keeps what ended for the participant's QuoteStatusRequests, and journals it so
    /// that a restart does not forget it.
    private void remember(final int participantId, final Ended e) {
        ArrayDeque<Ended> ended = endedOf(participantId);
        if (ended == null) {
            return;
        }
        ended.addLast(e);
        eventPublisher.publishEndedRecord(participantId, e.rfqId(), e.quoteId(), e.instrumentId(), e.dealer(),
            e.bid(), e.offer(), e.bidSize(), e.offerSize(), e.text());
    }

    /// Dispatches a single command to the appropriate processor.
    private void apply(final RfqCommand command) {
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
            case 12 -> onVenueRestarted();
            // T-0307 (ADR 049): the end of a business date, for settlement; no RFQ changes.
            case 13 -> eventPublisher.publishEodCut(command.quantity());
            default -> LOG.warn("Unknown RFQ command type: {}", type);
        }
        sweepBlockedDealers();
    }

    private boolean isDealerOnline(final int dealer) {
        return !trackDealerSessions || onlineDealers.contains(dealer);
    }

    // Identity, not equality: processors are pooled and reused, so the registry may hold another
    // RFQ's processor under this id once this one is released.
    @SuppressWarnings("ReferenceEquality")
    private boolean isRegistered(final RfqProcessor processor) {
        return registry.get(processor.rfqId()) == processor;
    }

    /// T-0308 (Rule RK-5): after a command whose risk checks found a dealer unable to trade, its live
    /// quotes on every open RFQ are withdrawn by the venue. Runs once the command's processor has
    /// returned, outside any iteration of the registry, until no new blocked dealer is found.
    private void sweepBlockedDealers() {
        BlockedDealers blocked = risk.blocked();
        for (int pass = 0; !blocked.isEmpty() && pass < 4; pass++) {
            blocked.clear();
            sweepScratch.clear();
            registry.forEach(sweepScratch::add);
            for (final RfqProcessor processor : sweepScratch) {
                if (isRegistered(processor) && processor.sweepBlocked(risk, eventPublisher)) {
                    afterCommand(processor);
                }
            }
            sweepScratch.clear();
        }
        blocked.clear();
    }

    /// T-0308 (Feature 011 Rule RK): sets the risk check made on both sides of each trade.
    ///
    /// @param check the risk check
    /// @param withdrawOnDealerLimit `true` when a trade refused for the dealer's limits withdraws its
    ///        quote (`market.rfq.risk.dealer-limit-refusal: WITHDRAW_QUOTE`)
    public void setRiskCheck(final RfqRiskCheck check, final boolean withdrawOnDealerLimit) {
        this.risk = new RfqRisk(check, new BlockedDealers(), withdrawOnDealerLimit);
    }

    private void onQuoteRequest(final RfqCommand command) {
        if (command.lineCount() > 0) {
            onQuoteList(command);
            return;
        }
        latestRfqId = Math.max(latestRfqId, command.rfqId());
        if (closedInstruments.contains(command.instrumentId())) {
            eventPublisher.publishRequestRejected(command.sessionId(), command.rfqId(), command.instrumentId(),
                RfqEventPublisher.REJECT_EXCHANGE_CLOSED,
                "Instrument not available for RFQ: not in continuous trading");
            return;
        }
        // T-0301 (Feature 011 Rule RF-D-2): at most this many live RFQs per requester and
        // instrument (0 = no limit).
        if (maxPerRequesterInstrument > 0
                && liveRfqs(command.sessionId(), command.instrumentId()) >= maxPerRequesterInstrument) {
            eventPublisher.publishRequestRejected(command.sessionId(), command.rfqId(), command.instrumentId(),
                RfqEventPublisher.REJECT_EXCEEDS_LIMIT,
                "Concurrent RFQ limit exceeded for this requester+instrument combination");
            return;
        }
        RfqProcessor processor = processorPool.claim();
        if (processor == null) {
            eventPublisher.publishRequestRejected(command.sessionId(), command.rfqId(), command.instrumentId(),
                RfqEventPublisher.REJECT_OTHER, "RFQ capacity exceeded");
            return;
        }
        processor.configure(sealedPresentation.test(command.instrumentId()), executionMode == 1 /* AUTO_BEST */,
            quantityMatchingPolicy);
        processor.open(command, dealerRouter, dealerOnline, onlineDealerIds(), dealerPolicy, windowManager,
            eventPublisher);
        registry.put(command.rfqId(), processor);
        afterCommand(processor);
    }

    /// T-0355 (RQ-21, Feature 011 design "Lists"): sets how RFQ lists are decided and timed.
    ///
    /// @param settings the list settings
    public void setListSettings(final RfqListSettings settings) {
        this.listSettings = settings;
    }

    /// T-0361 (Feature 011 Rule W-1): the shortest window a request's ExpireTime may give dealers,
    /// `market.rfq.quote-window.min-timer-seconds`; a closer ExpireTime is raised to it. 0, none, unless set.
    ///
    /// @param seconds the minimum, 0 or more
    public void setMinWindowSeconds(final long seconds) {
        windowManager.setMinTimerSeconds(seconds);
    }

    /// T-0363: the highest RFQ id taken (T-0355: a list's highest line id, never the list's); for
    /// tests.
    long latestRfqId() {
        return latestRfqId;
    }

    /// T-0355 (RQ-21, Feature 011 design "Lists", "Where each part runs"): decides an RFQ list in one
    /// step. Every line is checked as a single request is, its dealers chosen, before any is opened
    /// or answered. Under `reject-mode: INVALID_LINES` each line that passed opens and each that did
    /// not is refused, in line order; under `WHOLE_LIST` a line that did not pass refuses every line,
    /// as one group of refusals, and no processor is kept. Under `invitation: WHOLE_LIST` the lines
    /// open without invitations, which follow as one group a dealer, in line order.
    ///
    /// T-0379 (design "Lists", "Named dealers on a list"): on a list naming dealers, a line refused
    /// for want of its dealers ([RfqProcessor#refusalIsTheLists]) refuses the list as a whole, whatever
    /// the reject mode.
    private void onQuoteList(final RfqCommand command) {
        int lines = command.lineCount();
        ensureListScratch(lines);
        int firstFailure = -1;
        int firstListFailure = -1;
        for (int i = 0; i < lines; i++) {
            latestRfqId = Math.max(latestRfqId, command.lineRfqId(i));
            listProcessors[i] = null;
            listReasons[i] = 0;
            listTexts[i] = "";
            if (!prepareLine(command, i)) {
                if (firstFailure < 0) {
                    firstFailure = i;
                }
                RfqProcessor processor = listProcessors[i];
                if (firstListFailure < 0 && processor != null && processor.refusalIsTheLists()) {
                    firstListFailure = i;
                }
            }
        }
        // T-0313 (design "Disclosure models", "A list"): one model a list, compared on every line of the
        // command, whatever its own prepare decided; the list's refusal, before any line's.
        int mixed = firstOtherModel(command, lines);
        if (mixed > 0) {
            listReasons[mixed] = RfqEventPublisher.REJECT_OTHER;
            listTexts[mixed] = "lines " + command.lineNumber(0) + " and " + command.lineNumber(mixed)
                + " have different disclosure models";
            refuseList(command, lines, mixed);
            return;
        }
        if (firstFailure >= 0 && listSettings.rejectWholeList()) {
            refuseList(command, lines, firstFailure);
            return;
        }
        if (firstListFailure >= 0) {
            refuseList(command, lines, firstListFailure);
            return;
        }
        openList(command, lines);
    }

    /// T-0355: a list [#onQuoteList] did not refuse as a whole: each line that passed opens and each
    /// that did not is refused, in line order, then the invitations under `invitation: WHOLE_LIST`.
    private void openList(final RfqCommand command, final int lines) {
        boolean inviteNow = !listSettings.wholeListInvitation();
        for (int i = 0; i < lines; i++) {
            RfqProcessor processor = listProcessors[i];
            if (listReasons[i] != 0) {
                if (processor != null) {
                    processor.refusePrepared(eventPublisher);
                    registry.put(processor.rfqId(), processor);
                    afterCommand(processor);
                } else {
                    eventPublisher.publishRequestRejected(command.sessionId(), command.lineRfqId(i),
                        command.lineInstrumentId(i), listReasons[i], listTexts[i]);
                }
                listProcessors[i] = null;
            } else if (processor != null) {
                processor.commit(windowManager, eventPublisher, inviteNow);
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

    /// T-0313: the first line of the command whose disclosure model differs from the first line's; 0
    /// when every line has the same. A line's model is the one its processor kept at `prepare`, the one
    /// it would open under, so a change of the setting meanwhile can't hide a difference; a line that
    /// claimed no processor (it never opens) is resolved here.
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
        return processor != null ? processor.disclosure() : dealerPolicy.disclosure(command.lineInstrumentId(line));
    }

    /// T-0355: the checks of one line, as [#onQuoteRequest] makes them for a single request, and its
    /// processor's; the line's processor and refusal kept in the list scratch.
    private boolean prepareLine(final RfqCommand command, final int line) {
        int instrumentId = command.lineInstrumentId(line);
        if (closedInstruments.contains(instrumentId)) {
            return failLine(line, RfqEventPublisher.REJECT_EXCHANGE_CLOSED,
                "Instrument not available for RFQ: not in continuous trading");
        }
        if (maxPerRequesterInstrument > 0
                && liveRfqs(command.sessionId(), instrumentId) >= maxPerRequesterInstrument) {
            return failLine(line, RfqEventPublisher.REJECT_EXCEEDS_LIMIT,
                "Concurrent RFQ limit exceeded for this requester+instrument combination");
        }
        RfqProcessor processor = processorPool.claim();
        if (processor == null) {
            return failLine(line, RfqEventPublisher.REJECT_OTHER, "RFQ capacity exceeded");
        }
        listProcessors[line] = processor;
        processor.configure(sealedPresentation.test(instrumentId), executionMode == 1 /* AUTO_BEST */,
            quantityMatchingPolicy);
        processor.listId(command.rfqId());
        long nowMs = eventPublisher.commandTimeMs() > 0 ? eventPublisher.commandTimeMs() : clock.millis();
        lineView.wrap(command, line, nowMs, listSettings.quoteWindowSeconds());
        if (!processor.prepare(lineView, dealerRouter, dealerOnline, onlineDealerIds(), dealerPolicy)) {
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

    /// T-0355: a list refused as a whole: every processor it claimed released unopened, and every line
    /// refused as one group, with the first refusal's reason, "Line k: " and its text.
    private void refuseList(final RfqCommand command, final int lines, final int firstFailure) {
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
        // T-0379: the line's number in the request, past its index when the session layer refused lines.
        String text = "Line " + command.lineNumber(firstFailure) + ": " + listTexts[firstFailure];
        for (int i = 0; i < lines; i++) {
            eventPublisher.publishRequestRejected(command.sessionId(), command.lineRfqId(i),
                command.lineInstrumentId(i), reason, text, i, lines);
        }
    }

    /// T-0355: under `invitation: WHOLE_LIST`, each dealer's invitations to the lines that opened, one
    /// group of consecutive events a dealer, the dealers in the order first met, each group in line
    /// order.
    private void inviteByDealer(final int lines) {
        int dealers = 0;
        for (int i = 0; i < lines; i++) {
            RfqProcessor processor = listProcessors[i];
            if (processor == null) {
                continue;
            }
            for (int d = 0; d < processor.invitedCount(); d++) {
                int dealer = processor.invitedDealer(d);
                boolean seen = false;
                for (int k = 0; k < dealers; k++) {
                    if (listDealers[k] == dealer) {
                        seen = true;
                        break;
                    }
                }
                if (!seen) {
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

    /// T-0355: one line of an RFQ list seen as a single request's QuoteRequest; reused for every line
    /// ([#wrap]), so that deciding a list copies no command. A line without ExpireTime closes as if it
    /// had one `market.rfq.list.quote-window-seconds` from the request, where that is set.
    private static final class LineView implements RfqCommand {
        private @Nullable RfqCommand list;
        private int line;
        private long expireTimeMs;

        void wrap(final RfqCommand listArg, final int lineArg, final long nowMs, final int windowSeconds) {
            this.list = listArg;
            this.line = lineArg;
            long sent = listArg.lineExpireTimeMs(lineArg);
            this.expireTimeMs = sent != 0 || windowSeconds <= 0 ? sent : nowMs + windowSeconds * 1000L;
        }

        private RfqCommand list() {
            RfqCommand wrapped = list;
            if (wrapped == null) {
                throw new IllegalStateException("No list wrapped");
            }
            return wrapped;
        }

        @Override public int commandType() { return RfqCommandType.QUOTE_REQUEST.wireValue(); }
        @Override public int sessionId() { return list().sessionId(); }
        @Override public int side() { return list().lineSide(line); }
        @Override public int timerType() { return 0; }
        @Override public int quoteType() { return list().lineQuoteType(line); }
        @Override public long rfqId() { return list().lineRfqId(line); }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return list().lineInstrumentId(line); }
        @Override public long bidPrice() { return 0L; }
        @Override public long askPrice() { return 0L; }
        @Override public long bidQuantity() { return 0L; }
        @Override public long askQuantity() { return 0L; }
        @Override public long quantity() { return list().lineQuantity(line); }
        @Override public long expireTimeMs() { return expireTimeMs; }
        @Override public int dealerId() { return list().dealerId(); }
        @Override public int participantId() { return list().participantId(); }
        @Override public int firmId() { return list().firmId(); }
        @Override public int accountId() { return list().lineAccountId(line); }
        @Override public int namedDealerCount() { return list().lineNamedDealerCount(line); }
        @Override public int namedDealer(final int index) { return list().lineNamedDealer(line, index); }
    }

    private void onQuote(final RfqCommand command) {
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null) {
            // T-0303: the RFQ has ended (the session layer knows every RFQ it opened).
            eventPublisher.publishQuoteStatusUpdate(command.sessionId(), command.rfqId(), command.quoteId(), 5,
                "Quote window has closed");
            return;
        }
        // T-0303 (Feature 011 Rule Q-S-6): a quote's ValidUntilTime must be in the future and, while
        // quoting is open, no later than the RFQ's ExpireTime where its quote life is END_AT_CLOSE (T-0361;
        // under PAST_CLOSE, the default, the quote may stay good after the close).
        long validUntil = command.expireTimeMs();
        if (validUntil > 0 && validUntil <= clock.millis()) {
            eventPublisher.publishQuoteStatusUpdate(command.sessionId(), command.rfqId(), command.quoteId(), 5,
                "ValidUntilTime (62) has passed");
            return;
        }
        // T-0357: while quoting is open, also during a counter.
        if (validUntil > 0 && processor.quotingOpen() && processor.quotesEndAtClose()
                && validUntil > processor.windowCloseTimeEpochMs()) {
            eventPublisher.publishQuoteStatusUpdate(command.sessionId(), command.rfqId(), command.quoteId(), 5,
                "ValidUntilTime (62) is after the RFQ's ExpireTime");
            return;
        }
        boolean accepted = processor.onQuote(command, windowManager, eventPublisher,
            allowDealerQuoteUpdate, quantityMatchingPolicy);
        if (accepted && validUntil > 0) {
            armQuoteExpiry(command.rfqId(), command.quoteId(), validUntil);
        }
        afterCommand(processor);
    }

    /// T-0361: arms a quote's expiry timer at its ValidUntilTime, or `max-timer-seconds` from now if that
    /// comes first; the timer is armed again when it fires before the ValidUntilTime. Expiry timers are
    /// never cancelled, so this bounds how long an ended RFQ's timers stay queued, whatever a quote's
    /// ValidUntilTime (under quote life PAST_CLOSE it has no upper bound).
    private void armQuoteExpiry(final long rfqId, final long quoteId, final long validUntil) {
        timerCommandPublisher.scheduleQuoteExpiry(rfqId, quoteId,
            Math.min(validUntil, clock.millis() + quoteTimerHorizonMs));
    }

    /// T-0361: a quote's expiry timer fired; the quote expires if its ValidUntilTime has passed, else (the
    /// timer was armed at the horizon) the timer is armed again.
    private void onQuoteExpiryTimer(final RfqProcessor processor, final long rfqId, final long quoteId) {
        long validUntil = processor.liveQuoteValidUntil(quoteId);
        if (validUntil > clock.millis()) {
            armQuoteExpiry(rfqId, quoteId, validUntil);
            return;
        }
        processor.onQuoteExpired(quoteId, eventPublisher);
    }

    /// T-0301 (ADR 047): a QuoteCancel is the dealer's. It withdraws the dealer's quote named, or
    /// its live quote on the RFQ named (quote id 0), or on every RFQ (RFQ id 0). A requester ends its
    /// RFQ with QuoteResponse Pass; the session layer refuses a requester's QuoteCancel.
    private void onQuoteCancel(final RfqCommand command) {
        int dealer = command.sessionId();
        if (command.rfqId() == 0) {
            forEachLive(processor -> processor.onDealerCancel(dealer, 0, eventPublisher, false));
            return;
        }
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null && command.quoteId() == 0 && hasLiveLineOf(command.rfqId())) {
            // T-0355: Cancel All naming a list's id: the dealer's live quotes on every line of it.
            long listId = command.rfqId();
            forEachLive(line -> {
                if (line.listId() == listId) {
                    line.onDealerCancel(dealer, 0, eventPublisher, false);
                }
            });
            return;
        }
        if (processor == null) {
            eventPublisher.publishQuoteStatusUpdate(dealer, command.rfqId(), command.quoteId(),
                9 /* Quote Not Found */, "Unknown RFQ");
            return;
        }
        processor.onDealerCancel(dealer, command.quoteId(), eventPublisher, true);
        afterCommand(processor);
    }

    /// T-0301: the requester's live RFQs on the instrument.
    private int liveRfqs(final int requesterSessionId, final int instrumentId) {
        int[] live = {0};
        registry.forEach(processor -> {
            if (!processor.isTerminal() && processor.isRequester(requesterSessionId)
                    && processor.instrumentId() == instrumentId) {
                live[0]++;
            }
        });
        return live[0];
    }

    /// T-0301 (Feature 011 Rule RF-D-2): sets the limit on live RFQs per requester and instrument.
    ///
    /// @param limit the limit; 0 for none
    public void setMaxConcurrentRfqsPerRequesterInstrument(final int limit) {
        this.maxPerRequesterInstrument = limit;
    }

    private void onQuoteResponse(final RfqCommand command) {
        RfqProcessor processor = registry.get(command.rfqId());
        int code = command.side(); // the engine's code, below
        boolean dealerAnswer = code == RfqCommand.RESPONSE_DEALER_ACCEPTS
                || code == RfqCommand.RESPONSE_DEALER_DECLINES;
        if (processor == null) {
            // T-0303 (api-contracts "RFQ over FIX 4.4", Refusals): the RFQ has ended (traded, expired,
            // passed or ended by the venue); an acceptance is answered with an ExecutionReport reject
            // that echoes its QuoteRespID.
            if (code == 0 /* hit/lift */) {
                // T-0312: with the side the hit named (0 buy, 1 sell), else -1 for the request's.
                int named = command.responseSide();
                eventPublisher.publishResponseRejected(command.sessionId(), command.rfqId(), command.quoteId(),
                    command.instrumentId(), named == RfqCommand.RESPONSE_SIDE_BUY ? 0
                        : named == RfqCommand.RESPONSE_SIDE_SELL ? 1 : -1,
                    "Quote no longer active: the RFQ has ended", command.requestRef());
            } else if (dealerAnswer) {
                // T-0357: a dealer's answer to a counter, about its own quote.
                RfqProcessor.refuseAnswerOnEnded(eventPublisher, command.sessionId(), command.rfqId(),
                    command.quoteId());
            } else {
                eventPublisher.publishCounterStatus(command.sessionId(), command.rfqId(), 0L,
                    RfqEventPublisher.QS_REJECTED, "The RFQ has ended", command.requestRef());
            }
            return;
        }
        // T-0357 (Feature 011 design "Counters"): the countered dealer accepts (2) or declines (3).
        if (dealerAnswer) {
            if (code == RfqCommand.RESPONSE_DEALER_ACCEPTS) {
                processor.onCounterAccepted(command.sessionId(), command.quoteId(), command.bidPrice(),
                    command.requestRef(), clock.millis(), eventPublisher, tradeReporter, risk);
            } else {
                processor.onCounterDeclined(command.sessionId(), command.quoteId(), eventPublisher);
            }
            afterCommand(processor);
            return;
        }
        // T-0301: only the RFQ's requester may hit, counter or pass.
        if (!processor.isRequester(command.sessionId())) {
            eventPublisher.publishQuoteReject(command.sessionId(), command.rfqId(),
                "Only the RFQ's requester may respond to its quotes");
            return;
        }

        // QuoteRespType determines action:
        // 0=HIT/LIFT (execute), 1=COUNTER, 6=PASS (T-0302: DoneAway is never a requester's pass;
        // the session layer refuses QuoteRespTypes other than 1, 2 and 6)
        int quoteRespType = code;

        switch (quoteRespType) {
            case 0 -> processor.onHitLift(command.quoteId(), eventPublisher,
                    tradeReporter, clock.millis(), command.requestRef(), risk, command.responseSide(),
                    command.quantity());
            case 1 -> processor.onCounter(command, eventPublisher, allowNegotiation, clock.millis());
            case 6 -> processor.onRequesterPass(eventPublisher);
            default -> LOG.warn("Unknown QuoteRespType: {} for rfqId={}", quoteRespType, command.rfqId());
        }
        afterCommand(processor);
    }

    private void onTimerExpiry(final RfqCommand command) {
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null) {
            return; // RFQ already terminal
        }

        int timerType = command.timerType();
        switch (timerType) {
            case 1 -> processor.onWindowExpired(eventPublisher);
            case 2 -> onQuoteExpiryTimer(processor, command.rfqId(), command.quoteId());
            // T-0357: a selection timer carries its selection generation, a reply window its countered quote.
            case 3 -> processor.onSelectionTimeout(command.quoteId(), eventPublisher);
            case 4 -> processor.onNegotiationTimeout(command.quoteId(), eventPublisher);
            default -> LOG.warn("Unknown timer type: {} for rfqId={}", timerType, command.rfqId());
        }
        afterCommand(processor);
    }

    /// T-0303: a dealer declines to quote (QuoteRequestReject, reason 10).
    private void onDealerPass(final RfqCommand command) {
        int lines = command.lineCount();
        if (lines > 0) {
            // T-0355: a pass of several lines of a list, each line by its RFQ id.
            for (int i = 0; i < lines; i++) {
                RfqProcessor line = registry.get(command.lineRfqId(i));
                if (line != null) {
                    line.onDealerPass(command.sessionId(), eventPublisher);
                    afterCommand(line);
                }
            }
            return;
        }
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null) {
            return; // the RFQ has ended: nothing to decline
        }
        processor.onDealerPass(command.sessionId(), eventPublisher);
        afterCommand(processor);
    }

    /// T-0303 (Feature 011 Rules DC-1, DC-2): a session went down. The RFQs it requested end; as a
    /// dealer it is no longer invited, and its live quotes are withdrawn when its
    /// `rfq-cancel-on-disconnect` is on ([RfqCommand#side] 1), after which the session layer is
    /// told so that the dealer may log on again (Rule DC-3). T-0363: what it ended is kept under the
    /// participant, for its QuoteStatusRequests on a later logon.
    private void onSessionDown(final RfqCommand command) {
        int requester = command.sessionId();
        int dealer = command.dealerId();
        boolean withdraw = command.side() == 1;
        if (dealer != 0) {
            reportedDealers.add(dealer);
            onlineDealerIdsStale |= onlineDealers.remove(dealer);
        }
        int participant = command.participantId();
        forEachLive(processor -> {
            if (processor.isRequester(requester)) {
                remember(participant, new Ended(processor.rfqId(), 0L, processor.instrumentId(), false, 0L, 0L, 0L,
                    0L, REQUESTER_DISCONNECTED));
                processor.endByVenue(REQUESTER_DISCONNECTED, eventPublisher);
            } else if (withdraw && dealer != 0) {
                QuoteEntry live = processor.isInvited(dealer) ? processor.quoteCollector().liveQuoteOf(dealer) : null;
                if (live != null) {
                    remember(participant, new Ended(processor.rfqId(), live.quoteId(), processor.instrumentId(), true,
                        live.bidPrice(), live.askPrice(), live.statedBidQuantity(), live.statedOfferQuantity(),
                        DEALER_DISCONNECTED));
                }
                processor.onDealerDown(dealer, eventPublisher);
            }
        });
        ArrayDeque<Ended> ended = endedByParticipant.get(participant);
        if (ended != null && ended.isEmpty()) {
            endedByParticipant.remove(participant);
        }
        // ADR 048: the session is gone; its id is the next logon's (a dealer keeps its dealer id).
        participantByTarget.remove(requester);
        if (withdraw && dealer != 0) {
            eventPublisher.publishWithdrawalsDone(dealer);
        }
    }

    /// T-0363: what the participant's disconnects ended and the venue still remembers, created when
    /// absent; `null` for an unknown participant (id 0).
    private @Nullable ArrayDeque<Ended> endedOf(final int participantId) {
        if (participantId == 0) {
            return null;
        }
        ArrayDeque<Ended> ended = endedByParticipant.computeIfAbsent(participantId, k -> new ArrayDeque<>());
        ended.removeIf(e -> e.rfqId() <= latestRfqId - rememberedRfqs);
        return ended;
    }

    /// T-0363: sets how many of the latest RFQs the session layer remembers the ids of (ADR 044); what
    /// a disconnect ended is reported for as long as its RFQ is among them.
    ///
    /// @param count the number of RFQs remembered
    public void setRememberedRfqs(final long count) {
        this.rememberedRfqs = Math.max(1L, count);
    }

    /// T-0303: a session logged on; as a dealer it is invited to the RFQs opened from now on.
    private void onSessionUp(final RfqCommand command) {
        if (command.dealerId() != 0) {
            reportedDealers.add(command.dealerId());
            onlineDealerIdsStale |= onlineDealers.add(command.dealerId());
        }
    }

    /// T-0304: the dealers logged on, as an array; rebuilt after a logon or logoff only.
    private int[] onlineDealerIds() {
        if (onlineDealerIdsStale) {
            int[] ids = new int[onlineDealers.size()];
            int i = 0;
            for (final int dealer : onlineDealers) {
                ids[i++] = dealer;
            }
            Arrays.sort(ids);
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
            if (processor.instrumentId() == instrumentId) {
                processor.endByVenue(reason, eventPublisher);
            }
        });
    }

    /// T-0303 (api-contracts "RFQ over FIX 4.4", 9): a QuoteStatusRequest. One report per live
    /// quote of the session's own RFQs, or of its own quotes, on the instrument named (0: any);
    /// QuoteStatus 9 when there is none. T-0363: also one per open RFQ of the session's own, as
    /// requester or invited dealer, and one per RFQ or quote of the participant's that a disconnect
    /// ended (QuoteStatus 6); narrowed to one RFQ by [RfqCommand#rfqId], to one quote by
    /// [RfqCommand#quoteId].
    private void onStatusRequest(final RfqCommand command) {
        int instrument = command.instrumentId();
        long rfq = command.rfqId();
        long quote = command.quoteId();
        int[] reports = {0};
        registry.forEach(processor -> {
            if ((instrument == 0 || processor.instrumentId() == instrument)
                    && (rfq == 0 || processor.rfqId() == rfq || processor.listId() == rfq)) {
                // T-0355: a list's id names its lines (also carried as the command's lines).
                reports[0] += processor.reportStatus(command.sessionId(), command.dealerId(), quote,
                    command.requestRef(), eventPublisher);
            }
        });
        reports[0] += reportEnded(command);
        // Not the RFQ's id: a session with no part in it must learn nothing of it (its instrument
        // among them). The session layer echoes the QuoteID the request named.
        if (reports[0] == 0) {
            eventPublisher.publishStatusReport(command.sessionId(), 0, 0, instrument,
                RfqEventPublisher.QS_QUOTE_NOT_FOUND, 0, 0, 0, command.requestRef());
        }
    }

    /// T-0363: [#onStatusRequest]'s reports (QuoteStatus 6) of the participant's RFQs and quotes a
    /// disconnect ended, narrowed as the request is.
    ///
    /// @return how many reports were sent
    private int reportEnded(final RfqCommand command) {
        ArrayDeque<Ended> ended = endedByParticipant.containsKey(command.participantId())
            ? endedOf(command.participantId()) : null;
        if (ended == null) {
            return 0;
        }
        int instrument = command.instrumentId();
        long rfq = command.rfqId();
        long quote = command.quoteId();
        int reports = 0;
        int asDealer = command.dealerId() != 0 ? command.dealerId() : command.sessionId();
        for (final Ended e : ended) {
            if ((instrument == 0 || e.instrumentId() == instrument)
                    && (rfq == 0 || e.rfqId() == rfq || isLineOf(command, e.rfqId()))
                    && (quote == 0 || e.quoteId() == quote)) {
                eventPublisher.publishStatusReport(e.dealer() ? asDealer : command.sessionId(), e.rfqId(),
                    e.quoteId(), e.instrumentId(), RfqEventPublisher.QS_REMOVED_FROM_MARKET, e.bid(), e.offer(),
                    e.bidSize(), e.offerSize(), 0L, e.text(), command.requestRef(), 0, 0L, 0);
                reports++;
            }
        }
        return reports;
    }

    /// T-0355: whether `rfqId` is one of the lines a command naming a list carries.
    private static boolean isLineOf(final RfqCommand command, final long rfqId) {
        for (int i = 0; i < command.lineCount(); i++) {
            if (command.lineRfqId(i) == rfqId) {
                return true;
            }
        }
        return false;
    }

    /// Runs `action` on every live RFQ, then releases those it ended.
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

    /// T-0303: what follows a command on an RFQ. An RFQ that has ended is released. One that awaits
    /// the requester's choice is executed against its best quote under AUTO_BEST (Rule TE-2), or
    /// has its selection timeout armed (Rule TE-8).
    private void afterCommand(final RfqProcessor processor) {
        if (!processor.isTerminal() && processor.state() == RfqSessionState.QUOTES_PRESENTED) {
            if (executionMode == 1 /* AUTO_BEST */) {
                processor.autoExecuteBest(quoteSelector, tradeReporter, eventPublisher,
                    clock.millis(), risk);
            } else if (processor.takeSelectionDue()) {
                // T-0357: armed on each entry to QUOTES_PRESENTED, for its full duration, its generation
                // carried so that one armed before a counter is stale.
                selectionTimeoutMonitor.arm(processor.rfqId(), selectionTimeoutMs(processor),
                    processor.selectionGeneration());
            }
        }
        if (!processor.isTerminal() && processor.takeReplyWindowDue()) {
            // T-0357 (design "Counters"): the reply window, else the RFQ's selection timeout.
            long reply = negotiationTimeoutMonitor.timeoutMs();
            negotiationTimeoutMonitor.arm(processor.rfqId(), processor.counterQuoteId(),
                reply > 0 ? reply : selectionTimeoutMs(processor));
        }
        if (processor.isTerminal() && isRegistered(processor)) {
            releaseProcessor(processor);
        }
    }

    /// T-0311 (RQ-11): the firms behind the dealers, the requester firms' relationships and the
    /// instruments' bounds on the dealer firms a request reaches; [DealerPolicy#OPEN] unless set.
    ///
    /// @param policy the dealer policy
    public void setDealerPolicy(final DealerPolicy policy) {
        this.dealerPolicy = policy;
    }

    /// T-0303: whether the session layer reports dealers' logons and disconnects; when it does, only
    /// the dealers logged on are invited to an RFQ.
    ///
    /// @param track `true` to invite only dealers logged on
    public void setTrackDealerSessions(final boolean track) {
        this.trackDealerSessions = track;
    }

    /// T-0303: which instruments' quotes are presented `SEALED`; the others' are `LIVE`.
    ///
    /// @param sealed whether an instrument's quotes are presented sealed
    public void setSealedPresentation(final IntPredicate sealed) {
        this.sealedPresentation = sealed;
    }

    /// T-0303: whether a dealer may revise its quote (`market.rfq.allow-dealer-quote-update`).
    ///
    /// @param allow `true` to let a dealer's new quote replace its live one
    public void setAllowDealerQuoteUpdate(final boolean allow) {
        this.allowDealerQuoteUpdate = allow;
    }

    /// T-0357: a live RFQ's processor, for tests; `null` when it has ended.
    ///
    /// @param rfqId the RFQ
    /// @return its processor, or `null`
    @Nullable RfqProcessor processorOf(final long rfqId) {
        return registry.get(rfqId);
    }

    /// T-0355 (Rule LS-4): a line's own selection timeout (0 sets none), else the venue's; in milliseconds.
    private long selectionTimeoutMs(final RfqProcessor processor) {
        int listTimeout = listSettings.selectionTimeoutSeconds();
        return processor.listId() != 0 && listTimeout >= 0 ? listTimeout * 1000L : selectionTimeoutMonitor.timeoutMs();
    }

    /// T-0309 (RQ-9): every RFQ that opened passes here when it ends; its best-execution record is
    /// completed and journaled before the processor is reset. A refused request has none.
    private void releaseProcessor(final RfqProcessor processor) {
        long rfqId = processor.rfqId();
        if (processor.finishBestExecution(quoteSelector, participantOfTarget, eventPublisher.commandTimeMs())) {
            eventPublisher.publishBestExecution(processor.bestExecution());
        }
        registry.remove(rfqId);
        selectionTimeoutMonitor.cancel(rfqId);
        negotiationTimeoutMonitor.cancel(rfqId);
        quoteWindowStrategy.onRfqClosed(rfqId); // T-0271
        processor.reset();
        processorPool.release(processor);
    }
}
