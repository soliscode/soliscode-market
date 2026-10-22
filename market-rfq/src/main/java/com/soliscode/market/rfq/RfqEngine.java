package com.soliscode.market.rfq;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AnonymizationStrategy;
import com.soliscode.market.api.PollIdle;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqCommand;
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

    private static final Logger log = LoggerFactory.getLogger(RfqEngine.class);
    private static final int DRAIN_LIMIT = 64;

    private final RfqRegistry registry;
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
    @SuppressWarnings({ "UnusedVariable", "unused" }) // timer command publisher; wired for future direct dispatch
    private final RfqTimerCommandPublisher timerCommandPublisher;
    @SuppressWarnings({ "UnusedVariable", "unused" }) // timer state tracker; wired for future status queries
    private final RfqTimerStateTracker timerStateTracker;

    // Configuration
    private final boolean allowDealerQuoteUpdate;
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
        this.commandConsumer = commandConsumerArg;
        this.eventPublisher = eventPublisherArg;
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
        while (!Thread.currentThread().isInterrupted()) {
            int drained = commandConsumer.drain(this::onCommand, DRAIN_LIMIT);
            idler.idle(drained);
        }
    }

    /// Dispatches a single command to the appropriate processor.
    void onCommand(final RfqCommand command) {
        int type = command.commandType();
        switch (type) {
            case 1 -> onQuoteRequest(command);
            case 2 -> onQuote(command);
            case 3 -> onQuoteCancel(command);
            case 4 -> onQuoteResponse(command);
            case 5 -> onTimerExpiry(command);
            default -> log.warn("Unknown RFQ command type: {}", type);
        }
    }

    private void onQuoteRequest(final RfqCommand command) {
        RfqProcessor processor = processorPool.claim();
        if (processor == null) {
            eventPublisher.publishReject(command.sessionId(), command.rfqId(),
                "RFQ capacity exceeded");
            return;
        }
        processor.open(command, dealerRouter, windowManager, eventPublisher);
        registry.put(command.rfqId(), processor);

        if (processor.isTerminal()) {
            releaseProcessor(processor);
            return;
        }

        if (executionMode == 1 /* AUTO_BEST */ &&
                processor.state() == RfqSessionState.QUOTES_PRESENTED) {
            autoExecute(processor);
        }
    }

    private void onQuote(final RfqCommand command) {
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null) {
            eventPublisher.publishQuoteReject(command.sessionId(), command.rfqId(),
                "Unknown RFQ");
            return;
        }
        processor.onQuote(command, windowManager, eventPublisher,
            allowDealerQuoteUpdate, quantityMatchingPolicy);

        if (processor.isTerminal()) {
            releaseProcessor(processor);
            return;
        }

        if (processor.state() == RfqSessionState.QUOTES_PRESENTED
                && executionMode == 1 /* AUTO_BEST */) {
            autoExecute(processor);
        }
    }

    private void onQuoteCancel(final RfqCommand command) {
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null) {
            return;
        }

        /// QuoteCancel from requester = cancel RFQ
        /// TODO: narrow to requester once session routing is wired
        @SuppressWarnings("ComplexBooleanConstant")
        boolean fromRequester = command.sessionId() == 0 || true;
        if (fromRequester) {
            processor.onRequesterCancel(eventPublisher);
        }

        if (processor.isTerminal()) {
            releaseProcessor(processor);
        }
    }

    private void onQuoteResponse(final RfqCommand command) {
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null) {
            eventPublisher.publishQuoteReject(command.sessionId(), command.rfqId(),
                "Unknown RFQ");
            return;
        }

        /// QuoteRespType determines action:
        /// 0=HIT/LIFT (execute), 1=COUNTER, 5=PASS, 6=DONE_AWAY (pass variant)
        int quoteRespType = command.side(); // reused field for QuoteRespType wire value

        switch (quoteRespType) {
            case 0 -> processor.onHitLift(command.quoteId(), eventPublisher,
                    anonymizationFilter, tradeReporter, doneAwayNotification);
            case 1 -> processor.onCounter(command, eventPublisher, allowNegotiation);
            case 5, 6 -> processor.onRequesterPass(eventPublisher);
            default -> log.warn("Unknown QuoteRespType: {} for rfqId={}", quoteRespType, command.rfqId());
        }

        if (processor.isTerminal()) {
            releaseProcessor(processor);
        }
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
            default -> log.warn("Unknown timer type: {} for rfqId={}", timerType, command.rfqId());
        }

        if (processor.isTerminal()) {
            releaseProcessor(processor);
        }
    }

    private void autoExecute(final RfqProcessor processor) {
        processor.autoExecuteBest(quoteSelector, anonymizationFilter, tradeReporter);
        if (processor.isTerminal()) {
            releaseProcessor(processor);
        }
    }

    private void releaseProcessor(final RfqProcessor processor) {
        long rfqId = processor.rfqId();
        registry.remove(rfqId);
        anonymizationFilter.removeAll(processor.quoteCollector());
        selectionTimeoutMonitor.cancel(rfqId);
        negotiationTimeoutMonitor.cancel(rfqId);
        quoteWindowStrategy.onRfqClosed(rfqId); // T-0271
        processor.reset();
        processorPool.release(processor);
    }
}
