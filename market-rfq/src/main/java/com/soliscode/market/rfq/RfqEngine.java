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

import com.soliscode.market.api.AnonymizationStrategy;
import com.soliscode.market.api.PollIdle;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandLog;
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
    /// @param size the quote's size, or 0
    /// @param text why it ended
    private record Ended(long rfqId, long quoteId, int instrumentId, boolean dealer, long bid, long offer,
                         long size, String text) { }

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
    private record Unrecorded(OpenAtRestart open, int outcome, String text, long tradeId, long quoteId, long price,
                              long quantity) { }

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
    private final SelectionTimeoutMonitor selectionTimeoutMonitor;
    private final NegotiationTimeoutMonitor negotiationTimeoutMonitor;
    private final QuoteSelector quoteSelector;
    private final AnonymizationFilter anonymizationFilter;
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
    private final boolean doneAwayNotification;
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
    /// @param anonymizationStrategy dealer identity strategy
    /// @param dealerRouterArg resolves eligible dealers per instrument
    /// @param tradeReporterArg trade fill reporter
    /// @param leaseHolderArg HA lease holder for primary/standby
    /// @param timerCommandPublisherArg synthetic timer command publisher
    /// @param quoteTypeEnforcerArg QuoteType validation policy
    /// @param maxConcurrentRfqs registry capacity
    /// @param allowDealerQuoteUpdateArg allow quote replacement
    /// @param allowNegotiationArg enable counter-offer negotiation
    /// @param doneAwayNotificationArg notify losing dealers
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
            final AnonymizationStrategy anonymizationStrategy,
            final DealerRouter dealerRouterArg,
            final RfqTradeReporter tradeReporterArg,
            final RfqLeaseHolder leaseHolderArg,
            final RfqTimerCommandPublisher timerCommandPublisherArg,
            final QuoteTypeEnforcer quoteTypeEnforcerArg,
            final int maxConcurrentRfqs,
            final boolean allowDealerQuoteUpdateArg,
            final boolean allowNegotiationArg,
            final boolean doneAwayNotificationArg,
            final int quantityMatchingPolicyArg,
            final int executionModeArg,
            final int selectionTimeoutSeconds,
            final int negotiationTimeoutSeconds,
            final long maxTimerSeconds) {
        this(processorPoolArg, commandConsumerArg, eventPublisherArg, windowStrategy, selectionStrategy,
                anonymizationStrategy, dealerRouterArg, tradeReporterArg, leaseHolderArg, timerCommandPublisherArg,
                quoteTypeEnforcerArg, maxConcurrentRfqs, allowDealerQuoteUpdateArg, allowNegotiationArg,
                doneAwayNotificationArg, quantityMatchingPolicyArg, executionModeArg, selectionTimeoutSeconds,
                negotiationTimeoutSeconds, maxTimerSeconds, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock (T-0218).
    ///
    /// @param processorPoolArg see the constructor without a clock
    /// @param commandConsumerArg see the constructor without a clock
    /// @param eventPublisherArg see the constructor without a clock
    /// @param windowStrategy see the constructor without a clock
    /// @param selectionStrategy see the constructor without a clock
    /// @param anonymizationStrategy see the constructor without a clock
    /// @param dealerRouterArg see the constructor without a clock
    /// @param tradeReporterArg see the constructor without a clock
    /// @param leaseHolderArg see the constructor without a clock
    /// @param timerCommandPublisherArg see the constructor without a clock
    /// @param quoteTypeEnforcerArg see the constructor without a clock
    /// @param maxConcurrentRfqs see the constructor without a clock
    /// @param allowDealerQuoteUpdateArg see the constructor without a clock
    /// @param allowNegotiationArg see the constructor without a clock
    /// @param doneAwayNotificationArg see the constructor without a clock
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
            final AnonymizationStrategy anonymizationStrategy,
            final DealerRouter dealerRouterArg,
            final RfqTradeReporter tradeReporterArg,
            final RfqLeaseHolder leaseHolderArg,
            final RfqTimerCommandPublisher timerCommandPublisherArg,
            final QuoteTypeEnforcer quoteTypeEnforcerArg,
            final int maxConcurrentRfqs,
            final boolean allowDealerQuoteUpdateArg,
            final boolean allowNegotiationArg,
            final boolean doneAwayNotificationArg,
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
        this.doneAwayNotification = doneAwayNotificationArg;
        this.quantityMatchingPolicy = quantityMatchingPolicyArg;
        this.executionMode = executionModeArg;

        this.registry = new RfqRegistry(maxConcurrentRfqs * 2);
        this.terminalScratch = new ArrayList<>(maxConcurrentRfqs);
        this.sweepScratch = new ArrayList<>(maxConcurrentRfqs);
        this.quoteWindowStrategy = windowStrategy;
        this.windowManager =
                new QuoteWindowManager(windowStrategy, timerCommandPublisherArg, maxTimerSeconds, clockArg);
        this.quoteExpiryMonitor = new PerQuoteExpiryMonitor(timerCommandPublisherArg);
        this.selectionTimeoutMonitor =
                new SelectionTimeoutMonitor(timerCommandPublisherArg, selectionTimeoutSeconds, clockArg);
        this.negotiationTimeoutMonitor =
                new NegotiationTimeoutMonitor(timerCommandPublisherArg, negotiationTimeoutSeconds, clockArg);
        this.quoteSelector = new QuoteSelector(selectionStrategy);
        this.anonymizationFilter = new AnonymizationFilter(anonymizationStrategy);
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
            long rfqId = event.rfqId();
            switch (event.eventType()) {
                case RfqEvent.REQUEST_ACCEPTED -> {
                    latestRfqId = Math.max(latestRfqId, rfqId);
                    openAtRestart.put(rfqId, new OpenAtRestart(rfqId, event.instrumentId(), event.participantId(),
                        event.transactTimeMs()));
                }
                case RfqEvent.REQUEST_REJECTED -> latestRfqId = Math.max(latestRfqId, rfqId);
                case RfqEvent.INVITATION -> {
                    OpenAtRestart open = openAtRestart.get(rfqId);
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
                case RfqEvent.RFQ_ENDED, RfqEvent.TRADE_EXECUTED -> {
                    // The RFQ's first end is its requester's: the requester is told before any dealer.
                    OpenAtRestart open = openAtRestart.remove(rfqId);
                    if (open != null && event.schemaVersion() >= BEST_EXECUTION_SCHEMA_VERSION) {
                        unrecorded.put(rfqId, unrecordedOf(open, event));
                    }
                }
                case RfqEvent.BEST_EXECUTION -> unrecorded.remove(rfqId);
                case RfqEvent.ENDED_RECORD -> {
                    ArrayDeque<Ended> ended = endedOf(event.participantId());
                    if (ended != null) {
                        ended.addLast(new Ended(rfqId, event.quoteId(), event.instrumentId(), event.side() == 1,
                            event.price(), event.offerPrice(), event.quantity(), event.text()));
                    }
                }
                default -> {
                    // nothing to recover
                }
            }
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

    /// T-0309: what an RFQ's end gives its partial record.
    private static Unrecorded unrecordedOf(final OpenAtRestart open, final RfqEvent end) {
        if (end.eventType() == RfqEvent.TRADE_EXECUTED) {
            return new Unrecorded(open, RfqBestExecutionView.OUTCOME_TRADED, "", end.tradeId(), end.quoteId(),
                end.price(), end.quantity());
        }
        int outcome = switch (end.status()) {
            case RfqEventPublisher.QS_CANCELED_ALL -> RfqBestExecutionView.OUTCOME_CANCELLED;
            case RfqEventPublisher.QS_REMOVED_FROM_MARKET -> VENUE_RESTARTED.equals(end.text())
                ? RfqBestExecutionView.OUTCOME_VENUE_RESTARTED : RfqBestExecutionView.OUTCOME_ENDED_BY_VENUE;
            default -> RfqBestExecutionView.OUTCOME_EXPIRED;
        };
        return new Unrecorded(open, outcome, end.text(), 0L, 0L, 0L, 0L);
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
                u.quoteId(), u.price(), u.quantity(), endMs));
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
                                           final long quantity, final long endMs) {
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
            price, quantity, 0L, 0L, dealers.size(), 0, 0, 0, 0, 0, true, null, null, null, dealers, List.of());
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
            remember(open.requester, new Ended(open.rfqId, 0L, open.instrumentId, false, 0L, 0L, 0L,
                VENUE_RESTARTED));
            eventPublisher.publishRestartEnded(open.requester, open.rfqId, open.instrumentId, false,
                VENUE_RESTARTED);
            for (final int dealer : open.dealers) {
                remember(dealer, new Ended(open.rfqId, 0L, open.instrumentId, true, 0L, 0L, 0L, VENUE_RESTARTED));
                eventPublisher.publishRestartEnded(dealer, open.rfqId, open.instrumentId, true, VENUE_RESTARTED);
            }
            // T-0309 (decision 5): a partial record, until RQ-10 (#310) rebuilds open RFQs.
            eventPublisher.publishBestExecution(partialRecord(open, RfqBestExecutionView.OUTCOME_VENUE_RESTARTED,
                VENUE_RESTARTED, 0L, 0L, 0L, 0L, eventPublisher.commandTimeMs()));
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
            e.bid(), e.offer(), e.size(), e.text());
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

    private void onQuote(final RfqCommand command) {
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null) {
            // T-0303: the RFQ has ended (the session layer knows every RFQ it opened).
            eventPublisher.publishQuoteStatusUpdate(command.sessionId(), command.rfqId(), command.quoteId(), 5,
                "Quote window has closed");
            return;
        }
        // T-0303 (Feature 011 Rule Q-S-6): a quote's ValidUntilTime must be in the future and, while
        // quoting is open, no later than the RFQ's ExpireTime.
        long validUntil = command.expireTimeMs();
        if (validUntil > 0 && validUntil <= clock.millis()) {
            eventPublisher.publishQuoteStatusUpdate(command.sessionId(), command.rfqId(), command.quoteId(), 5,
                "ValidUntilTime (62) has passed");
            return;
        }
        if (validUntil > 0 && processor.state() == RfqSessionState.OPEN
                && validUntil > processor.windowCloseTimeEpochMs()) {
            eventPublisher.publishQuoteStatusUpdate(command.sessionId(), command.rfqId(), command.quoteId(), 5,
                "ValidUntilTime (62) is after the RFQ's ExpireTime");
            return;
        }
        boolean accepted = processor.onQuote(command, windowManager, eventPublisher,
            allowDealerQuoteUpdate, quantityMatchingPolicy);
        if (accepted && validUntil > 0) {
            timerCommandPublisher.scheduleQuoteExpiry(command.rfqId(), command.quoteId(), validUntil);
        }
        afterCommand(processor);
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
        if (processor == null) {
            // T-0303 (api-contracts "RFQ over FIX 4.4", Refusals): the RFQ has ended (traded, expired,
            // passed or ended by the venue); an acceptance is answered with an ExecutionReport reject
            // that echoes its QuoteRespID.
            if (command.side() == 0 /* hit/lift */) {
                eventPublisher.publishResponseRejected(command.sessionId(), command.rfqId(), command.quoteId(),
                    command.instrumentId(), -1, "Quote no longer active: the RFQ has ended", command.requestRef());
            } else {
                eventPublisher.publishQuoteReject(command.sessionId(), command.rfqId(), "The RFQ has ended");
            }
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
        int quoteRespType = command.side(); // reused field for QuoteRespType wire value

        switch (quoteRespType) {
            case 0 -> processor.onHitLift(command.quoteId(), eventPublisher,
                    tradeReporter, doneAwayNotification, clock.millis(), command.requestRef(), risk);
            case 1 -> processor.onCounter(command, eventPublisher, allowNegotiation);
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
            case 2 -> processor.onQuoteExpired(command.quoteId(), eventPublisher);
            case 3 -> processor.onSelectionTimeout(eventPublisher);
            case 4 -> processor.onNegotiationTimeout(eventPublisher);
            default -> LOG.warn("Unknown timer type: {} for rfqId={}", timerType, command.rfqId());
        }
        afterCommand(processor);
    }

    /// T-0303: a dealer declines to quote (QuoteRequestReject, reason 10).
    private void onDealerPass(final RfqCommand command) {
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
                    REQUESTER_DISCONNECTED));
                processor.endByVenue(REQUESTER_DISCONNECTED, eventPublisher);
            } else if (withdraw && dealer != 0) {
                QuoteEntry live = processor.isInvited(dealer) ? processor.quoteCollector().liveQuoteOf(dealer) : null;
                if (live != null) {
                    remember(participant, new Ended(processor.rfqId(), live.quoteId(), processor.instrumentId(), true,
                        live.bidPrice(), live.askPrice(), live.quantity(), DEALER_DISCONNECTED));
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
                    && (rfq == 0 || processor.rfqId() == rfq)) {
                reports[0] += processor.reportStatus(command.sessionId(), command.dealerId(), quote,
                    command.requestRef(), eventPublisher);
            }
        });
        ArrayDeque<Ended> ended = endedByParticipant.containsKey(command.participantId())
            ? endedOf(command.participantId()) : null;
        if (ended != null) {
            int asDealer = command.dealerId() != 0 ? command.dealerId() : command.sessionId();
            for (final Ended e : ended) {
                if ((instrument == 0 || e.instrumentId() == instrument) && (rfq == 0 || e.rfqId() == rfq)
                        && (quote == 0 || e.quoteId() == quote)) {
                    eventPublisher.publishStatusReport(e.dealer() ? asDealer : command.sessionId(), e.rfqId(),
                        e.quoteId(), e.instrumentId(), RfqEventPublisher.QS_REMOVED_FROM_MARKET, e.bid(), e.offer(),
                        e.size(), 0L, e.text(), command.requestRef());
                    reports[0]++;
                }
            }
        }
        // Not the RFQ's id: a session with no part in it must learn nothing of it (its instrument
        // among them). The session layer echoes the QuoteID the request named.
        if (reports[0] == 0) {
            eventPublisher.publishStatusReport(command.sessionId(), 0, 0, instrument,
                RfqEventPublisher.QS_QUOTE_NOT_FOUND, 0, 0, 0, command.requestRef());
        }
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
                processor.autoExecuteBest(quoteSelector, tradeReporter, eventPublisher, doneAwayNotification,
                    clock.millis(), risk);
            } else if (processor.armSelectionOnce()) {
                selectionTimeoutMonitor.arm(processor.rfqId());
            }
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

    /// T-0309 (RQ-9): every RFQ that opened passes here when it ends; its best-execution record is
    /// completed and journaled before the processor is reset. A refused request has none.
    private void releaseProcessor(final RfqProcessor processor) {
        long rfqId = processor.rfqId();
        if (processor.finishBestExecution(quoteSelector, participantOfTarget, eventPublisher.commandTimeMs())) {
            eventPublisher.publishBestExecution(processor.bestExecution());
        }
        registry.remove(rfqId);
        anonymizationFilter.removeAll(processor.quoteCollector());
        selectionTimeoutMonitor.cancel(rfqId);
        negotiationTimeoutMonitor.cancel(rfqId);
        quoteWindowStrategy.onRfqClosed(rfqId); // T-0271
        processor.reset();
        processorPool.release(processor);
    }
}
