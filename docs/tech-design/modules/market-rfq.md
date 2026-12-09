# market-rfq Module Design

> Java design for the `market-rfq` module -- the RFQ lifecycle engine. Manages quote collection, selection, disclosure, and execution for Request-for-Quote workflows. Runs on a dedicated FIX 4.4 port, fully isolated from the CLOB matching engine.

**Package:** `com.soliscode.market.rfq`

---

## 1. Module Constraints

| Constraint | Rationale |
|-----------|-----------|
| Annotation-free | No Spring, no QuickFIX/J, no SBE annotations. All framework wiring happens in `market-app`. |
| Depends only on `market-api` | Compile-time dependency on `market-api` only. Never references a `Transport` or `Codec` implementation. Transports are injected by `market-app` at startup. |
| Single-threaded command processing | All `RfqCommand` messages are consumed and dispatched on a single thread. No locking on `RfqProcessor` state. |
| Allocation-free hot path (Topology B/C) | Pre-allocated `RfqProcessor` pool, pre-allocated `DirectBuffer`s for outbound events, Agrona `LongHashMap` for allocation-free maps. Same principle as N-03 for the matching engine, though RFQ latency requirements are less strict. |
| Full isolation from order book | No compile-time or runtime dependency on `market-matching`. RFQ quotes and CLOB orders share no liquidity. RFQ executed prices do not trigger CLOB stop orders (segmented `LastTradePriceCache`). |

---

## 2. Package Structure

```
com.soliscode.market.rfq/
    RfqEngine.java
    RfqCommandConsumer.java
    RfqEventPublisher.java
    RfqProcessor.java
    RfqRegistry.java
    QuoteCollector.java
    QuoteEntry.java
    QuoteTypeEnforcer.java
    QuoteSelector.java
    QuoteWindowManager.java
    PerQuoteExpiryMonitor.java
    SelectionTimeoutMonitor.java
    NegotiationTimeoutMonitor.java
    DealerPolicy.java
    DealerRouter.java
    RfqTradeReporter.java
    RfqLeaseHolder.java
    RfqTimerCommandPublisher.java
    RfqTimerStateTracker.java
    RfqProcessorPool.java
    RfqParticipants.java          (T-0310)
    RfqClientIds.java             (T-0310)
    DealerWithdrawals.java        (T-0310)
    EntryPolicy.java              (T-0310)
    DealerCandidates.java         (T-0311; T-0310 reads the entry)
    RfqHeld.java                  (T-0310)
    RfqSelection.java             (T-0310)
    RfqDayCut.java                (T-0310)
    RfqStartCommand.java          (T-0310)
    RfqCommandSource.java         (T-0310)
    RfqEventComparator.java       (T-0310)
    RfqReplayMismatchException.java (T-0310)
    strategy/
        TimerWindowStrategy.java
        MinDealerWindowStrategy.java
        RequesterControlledStrategy.java
        FirstResponseStrategy.java
        BestPriceStrategy.java
        BestPriceAndSizeStrategy.java
        WeightedStrategy.java
```

---

## 3. Class Inventory

| Class | Responsibility |
|-------|---------------|
| `RfqEngine` | Top-level entry point. Owns the `RfqCommandConsumer` loop. Dispatches each `RfqCommand` to an `RfqProcessor` keyed on `rfqId`. Manages startup, shutdown, and lease-aware event routing. |
| `RfqCommandConsumer` | Drains `RfqCommand` messages from the inbound transport (MPSC queue in Topology A, `SequencerLogTransport` in Topology B/C). Delivers each command to `RfqEngine.onCommand()`. |
| `RfqEventPublisher` | Writes `RfqEvent` messages to the one MPSC outbound queue the session layer's `ArtioRfqResponsePoller` drains. Writes nothing on a standby (`isHeld()` false). T-0305: to a dealer the engine knows is away (`setAwayDealer`), it writes only ExecutionReports (`TRADE_EXECUTED`, `RESPONSE_REJECTED`) and `WITHDRAWALS_DONE` (api-contracts "RFQ over FIX 4.4", 10). |
| `RfqProcessor` | Per-RFQ state machine: OPEN -> QUOTES_PRESENTED -> NEGOTIATING -> EXECUTED / EXPIRED / CANCELLED. Orchestrates window management, quote collection, selection, disclosure, and execution for a single RFQ session. T-0313: keeps the RFQ's disclosure model from `prepare` and passes the counterparty on the events it names (section 5.11). Pooled and reset between sessions. |
| `RfqRegistry` | `LongHashMap<RfqProcessor>` mapping `rfqId -> RfqProcessor`. Entries removed on terminal state. Processor returned to pool on removal. |
| `RfqProcessorPool` | Fixed-size pool of pre-allocated `RfqProcessor` instances. Claim on `QuoteRequest`, release on terminal state. Pool exhaustion rejects with `QuoteRequestReject` (35=AG). |
| `QuoteCollector` | Per-RFQ quote set. Manages per-dealer state (ACTIVE_INDICATIVE, ACTIVE_TRADEABLE, PASSED, WITHDRAWN, QUOTE_EXPIRED). Handles add, replace, withdraw, and pass per Q-S-1..Q-S-6. Uses pre-allocated arrays sized to `max-dealers`. |
| `QuoteEntry` | Mutable value holder for a single dealer's quote within an RFQ session. Implements `Quote` interface from `market-api`. Holds quoteId, dealerSessionId, bidPrice, askPrice, quantity, quoteType, validUntilTime, and dealer state. |
| `QuoteTypeEnforcer` | Validates `QuoteType` (tag 537) on incoming `Quote` messages per QT-1. Assigns the configured default if absent and `require-dealer-specification=false`. |
| `QuoteSelector` | Applies the active `QuoteSelectionStrategy`. Ranks `ACTIVE_TRADEABLE` quotes first, appends `ACTIVE_INDICATIVE` quotes. Filters by quantity-matching policy. |
| `QuoteWindowManager` | Holds the active `QuoteWindowStrategy`. Records timer deadlines as absolute epoch timestamps. Fires window-close signals via `RfqTimerCommandPublisher`. |
| `PerQuoteExpiryMonitor` | `PriorityQueue<(validUntilEpochMs, quoteId, rfqId)>` on the timer thread. Fires `QUOTE_EXPIRED` synthetic commands via `RfqTimerCommandPublisher` when a quote's `ValidUntilTime` elapses before the window closes or, under quote life `PAST_CLOSE` (T-0361), after it. |
| `SelectionTimeoutMonitor` | Arms a per-RFQ timer on entering `QUOTES_PRESENTED` when `selection-timeout-seconds > 0`. Fires `SELECTION_TIMEOUT` synthetic command via `RfqTimerCommandPublisher`. |
| `NegotiationTimeoutMonitor` | T-0357: arms a counter's reply window (`negotiation-timeout-seconds`, else the RFQ's selection timeout) when a counter is taken, its `NEGOTIATION_TIMEOUT` command carrying the countered quote's id; on fire the counter ends and the quote stands (section 5.11a). |
| `DealerPolicy` | Interface the engine asks for an instrument's dealer bounds when an RFQ opens. T-0313: `disclosure(instrumentId)` (default `ANONYMOUS`) and `anonymousMinDealers(instrumentId)` (default 1). Implemented in `market-app` by `RfqDealerPolicy`. |
| `DealerRouter` | Resolves eligible dealers from per-instrument allowlist or global DEALER participant set. Returns a list of dealer session IDs to invite. |
| `RfqTradeReporter` | On `TRADE_EXECUTED`, claims a pre-allocated `FillEvent` from its pool, populates it (source=RFQ), and calls `fillEventQueue.offer(fillEvent)` (non-blocking; drops and increments `rfq.fill.dropped` if the queue is full). Also emits `LastTradePriceUpdate` to the session layer (updates RFQ venue slot in `LastTradePriceCache`). |
| `RfqLeaseHolder` | In Topology B/C: owns a `LeaseManager` (lease key `market/rfq/lease/shard-N`). Heartbeats on a background thread. Exposes `isHeld()` and `currentFencingToken()` to `RfqEngine`. In Topology A: wraps `InMemoryLeaseManager` (always held). |
| `RfqTimerCommandPublisher` | In primary role: submits synthetic `RfqCommand` frames (`WINDOW_EXPIRED`, `QUOTE_EXPIRED`, `SELECTION_TIMEOUT`, `NEGOTIATION_TIMEOUT`) to the RFQ sequencer when a timer fires. |
| `RfqTimerStateTracker` | In standby role: records timers as `FIRED_PENDING` when they fire. On lease acquisition, submits all `FIRED_PENDING` timer commands before resuming log tailing. Provides idempotency via `RfqProcessor` state machine. |
| `RfqParticipants` | T-0310 (ADR 065 §4): numbers each CompID the first time a logon names it, in log order (the RFQ participant number); maps the run's session numbers to participants; keeps each participant's logon facts (firm, whether it deals). |
| `RfqClientIds` | T-0310: the clients' own ids the engine has seen (a QuoteReqID and QuoteRespID per session, a dealer's QuoteID per participant), each with its RFQ and indexed by it, forgotten with the remembered RFQs whatever the order they were sent in; refuses repeats and finds a dealer's quote by its own QuoteID. |
| `EntryPolicy` | T-0310 (§3): presents the facts a QuoteRequest entry carries (instrument terms, dealer firms' facts, relationship policy) and the logons' facts to the processor as its `DealerPolicy` and `DealerRouter`, so the engine reads no resolver. |
| `DealerCandidates` | T-0311: whom an RFQ invites: the candidates in the list's order (since T-0310 the entry's CompIDs, sorted), one dealer a firm in an order rotated by the RFQ id, then the firms' further dealers. |
| `RfqHeld` | T-0310: what an RFQ holds beside its terms: its quote window, the venue settings that act on an open RFQ (captured at open), the selection and reply-window deadlines. |
| `RfqSelection` | T-0310 (§6): an RFQ's selection while its risk check is pending: both legs, the check id, and every later effect on the RFQ waiting in log order (`WAIT_*` kinds). |
| `DealerWithdrawals` | T-0310 (§6, Rule DC-3): a dealer's withdrawals on disconnect that wait for a pending check; its `WITHDRAWALS_DONE` (which opens the logon gate) is journaled when the last is applied or its RFQ ends at an `END` start. |
| `RfqDayCut` | T-0310 (§6): holds an `EOD_CUT` while selections are under way; writes its marker (and any later cut's) when the last ends, then asks the checks deferred behind it. |
| `RfqStartCommand` | T-0310 (§5): the start command (`VENUE_RESTARTED`) with the run's settings (`RfqRunSettings`, `market-api`). |
| `RfqCommandSource` | T-0310: the command log read from its start, for a start's replay. |
| `RfqEventComparator` | T-0310: how the replay compares an event it makes with the journal's (`market-app` wires one comparing encoded bytes; `FIELDS` compares fields, for tests). |
| `RfqReplayMismatchException` | T-0310: a start refused, the replay not matching the journal. |

Deleted by T-0310: `RfqRisk`, `BlockedDealers` (the risk check is asked of the gateway, below), `strategy/PerInstrumentWindowStrategy` (the window types' logic is in `QuoteWindowManager`, from the window the entry carries; the strategy classes remain as fallbacks for tests that drive a processor without an entry), and the dealer-id map.

---

## 4. Interface Contracts

### 4.1 Consumed Interfaces (from market-api)

| Interface | Usage |
|-----------|-------|
| `Transport<RfqCommand, RfqEvent>` | Inbound `RfqCommand` from session layer via MPSC queue. Outbound `RfqEvent` to session layer via per-session SPSC queues. |
| `RfqCommand` | Accessor interface for inbound commands. Flyweight in Topology B/C, POJO in Topology A. |
| `RfqEvent` | Accessor interface for outbound events. Flyweight in Topology B/C, POJO in Topology A. |
| `Quote` | Value object interface consumed by `QuoteSelectionStrategy.rank()`. Implemented by `QuoteEntry`. |
| `QuoteWindowStrategy` | Injected at startup. `onRfqOpened()` returns window deadline. `onQuoteReceived()` returns whether to close immediately. |
| `QuoteSelectionStrategy` | Injected at startup. `rank(quotes, side)` returns quotes in priority order. |
| `RfqDisclosure` | Enum of the disclosure models (T-0313), read per instrument through `DealerPolicy.disclosure`. `namesWhileQuoting()`, `namesOnTheFill()`. |
| `FillEvent` | Interface implemented by pool-allocated objects in `RfqTradeReporter`. Carries instrumentId, price, quantity, and source=RFQ (value 1) to the market-data consumer. |
| `LeaseManager` | Injected at startup. Used by `RfqLeaseHolder` for primary/standby coordination. |
| `RfqCommandType` | Enum discriminator for command dispatch. |
| `RfqEventType` | Enum discriminator for outbound event construction. |
| `RfqSessionState` | Enum for `RfqProcessor` state machine. |
| `RfqSide` | Extended side enum supporting BUY, SELL, TWO_WAY. |
| `TimerType` | Enum discriminator for synthetic timer commands. |

### 4.2 Provided Interfaces

| Interface | Consumer | Description |
|-----------|----------|-------------|
| `RfqEvent` producer | Session layer | Per-session SPSC queues carrying `QuoteRequestBroadcast`, `QuoteStatusUpdate`, `QuotePresented`, `TradeExecuted`, `RfqCancelled`, `QuoteExpired` events |
| `FillEvent` producer | Market data layer | *Superseded (T-0307): `RfqTradeReporter` offers each trade's print to an `RfqTradePrintSink` (`market-api`), in `market-app` the market-data module's `RfqTradePrintChannel`, drained by the MD event pump; see §5.15.* On execution, `RfqTradeReporter` offers a pre-allocated `FillEvent` (source=RFQ) to a `SpscArrayQueue<FillEvent>` (or `MpscArrayQueue` when CLOB fills are also active) wired by `market-app`; consumed by `BookChangeConsumer.drainFillEvents()` to update last-trade price and session statistics |
| `LastTradePriceUpdate` producer | Session layer | Updates RFQ venue slot in `LastTradePriceCache`. *As built (T-0307): the engine sends nothing; the session layer's RFQ response poller updates the slot from the journal's trade legs.* |

---

## 5. Class Details

### 5.1 RfqEngine

The top-level orchestrator. Constructed by `market-app` with all dependencies injected.

```java
/**
 * RFQ lifecycle engine. Single-threaded command processing.
 *
 * <p>Owns the command consumer loop and dispatches to per-RFQ processors.
 * All mutable state (RfqRegistry, QuoteWindowManager, PerQuoteExpiryMonitor)
 * is accessed exclusively from the consumer thread -- no locking.</p>
 *
 * <p>Thread safety: NOT thread-safe. The consumer thread is the sole accessor.
 * Timer signals arrive via the inbound transport (sequenced in Topology B/C,
 * queued in Topology A) and are processed on the consumer thread.</p>
 */
public class RfqEngine {

    private final RfqRegistry registry;
    private final RfqProcessorPool processorPool;
    private final RfqCommandConsumer commandConsumer;
    private final RfqEventPublisher eventPublisher;
    private final QuoteWindowManager windowManager;
    private final PerQuoteExpiryMonitor quoteExpiryMonitor;
    private final SelectionTimeoutMonitor selectionTimeoutMonitor;
    private final NegotiationTimeoutMonitor negotiationTimeoutMonitor;
    private final QuoteSelector quoteSelector;
    private final DealerRouter dealerRouter;
    private final QuoteTypeEnforcer quoteTypeEnforcer;
    private final RfqTradeReporter tradeReporter;
    private final RfqLeaseHolder leaseHolder;
    private final RfqTimerCommandPublisher timerCommandPublisher;
    private final RfqTimerStateTracker timerStateTracker;

    // Configuration
    private final boolean allowDealerQuoteUpdate;
    private final boolean allowNegotiation;
    // T-0314: what losing dealers learn is per RFQ, from DealerPolicy.dealerFeedback(instrumentId)
    private final int quantityMatchingPolicy;  // EXACT, DEALER_QUANTITY, MINIMUM
    private final int executionMode;            // EXPLICIT, AUTO_BEST

    /**
     * Constructs the engine. All dependencies are injected by market-app.
     * No framework annotations.
     */
    public RfqEngine(
            RfqProcessorPool processorPool,
            RfqCommandConsumer commandConsumer,
            RfqEventPublisher eventPublisher,
            QuoteWindowStrategy windowStrategy,
            QuoteSelectionStrategy selectionStrategy,
            DealerRouter dealerRouter,
            RfqTradeReporter tradeReporter,
            RfqLeaseHolder leaseHolder,
            RfqTimerCommandPublisher timerCommandPublisher,
            /* config values */
            boolean allowDealerQuoteUpdate,
            boolean allowNegotiation,
            int quantityMatchingPolicy,
            int executionMode,
            int selectionTimeoutSeconds,
            int negotiationTimeoutSeconds) {
        // ...
    }

    /**
     * Main processing loop. Called from the consumer thread.
     * Drains the inbound transport and dispatches each command.
     */
    public void run() {
        while (!Thread.currentThread().isInterrupted()) {
            int drained = commandConsumer.drain(this::onCommand, 64);
            if (drained == 0) {
                Thread.onSpinWait();
            }
        }
    }

    /**
     * Dispatches a single command to the appropriate processor.
     */
    void onCommand(RfqCommand command) {
        int type = command.commandType();
        switch (type) {
            case 1 -> onQuoteRequest(command);     // QUOTE_REQUEST
            case 2 -> onQuote(command);             // QUOTE
            case 3 -> onQuoteCancel(command);       // QUOTE_CANCEL
            case 4 -> onQuoteResponse(command);     // QUOTE_RESPONSE
            case 5 -> onTimerExpiry(command);        // TIMER_EXPIRY
            default -> { /* log unknown command type */ }
        }
    }

    private void onQuoteRequest(RfqCommand command) {
        RfqProcessor processor = processorPool.claim();
        if (processor == null) {
            // Pool exhausted -- reject with QuoteRequestReject
            eventPublisher.publishReject(command.sessionId(), command.rfqId(),
                "RFQ capacity exceeded");
            return;
        }
        processor.open(command, dealerRouter, windowManager, eventPublisher);
        registry.put(command.rfqId(), processor);

        if (executionMode == 1 /* AUTO_BEST */ &&
            processor.state() == RfqSessionState.QUOTES_PRESENTED) {
            // Window closed immediately (FIRST_RESPONSE) -- auto-execute
            autoExecute(processor);
        }
    }

    private void onQuote(RfqCommand command) {
        RfqProcessor processor = registry.get(command.rfqId());
        if (processor == null) {
            eventPublisher.publishQuoteReject(command.sessionId(), command.rfqId(),
                "Unknown RFQ");
            return;
        }
        processor.onQuote(command);

        // Check if window should close after this quote
        if (processor.state() == RfqSessionState.QUOTES_PRESENTED
                && executionMode == 1 /* AUTO_BEST */) {
            autoExecute(processor);
        }
    }

    // ... similar dispatch methods for onQuoteCancel, onQuoteResponse, onTimerExpiry

    private void autoExecute(RfqProcessor processor) {
        processor.autoExecuteBest(quoteSelector, tradeReporter);
        if (processor.isTerminal()) {
            releaseProcessor(processor);
        }
    }

    private void releaseProcessor(RfqProcessor processor) {
        long rfqId = processor.rfqId();
        registry.remove(rfqId);
        processor.reset();
        processorPool.release(processor);
    }
}
```

### 5.2 RfqProcessor

The per-RFQ state machine. Pooled and reused between sessions.

```java
/**
 * Per-RFQ state machine managing the lifecycle of a single RFQ session.
 *
 * <p>States: OPEN -> QUOTES_PRESENTED -> NEGOTIATING -> EXECUTED | EXPIRED | CANCELLED</p>
 *
 * <p>This class is pooled. After reaching a terminal state, {@code reset()} clears
 * all fields and the instance is returned to {@code RfqProcessorPool}.</p>
 *
 * <p>Thread safety: NOT thread-safe. Single-threaded access guaranteed by
 * the owning RfqEngine consumer thread.</p>
 */
public class RfqProcessor {

    private long rfqId;
    private int requesterSessionId;
    private int instrumentId;
    private int side;                          // RfqSide wire value
    private long requestedQuantity;
    private long windowCloseTimeEpochMs;
    private RfqSessionState state;
    private int counterTargetDealerSessionId;  // 0 when not NEGOTIATING
    private long counterTargetQuoteId;         // 0 when not NEGOTIATING

    private final QuoteCollector quoteCollector;
    private final QuoteTypeEnforcer quoteTypeEnforcer;

    public RfqProcessor(int maxDealers, QuoteTypeEnforcer quoteTypeEnforcer) {
        this.quoteCollector = new QuoteCollector(maxDealers);
        this.quoteTypeEnforcer = quoteTypeEnforcer;
        this.state = null; // uninitialized until open()
    }

    /**
     * Opens a new RFQ session from a QuoteRequest command.
     */
    public void open(RfqCommand command, DealerRouter dealerRouter,
                     QuoteWindowManager windowManager, RfqEventPublisher publisher) {
        this.rfqId = command.rfqId();
        this.requesterSessionId = command.sessionId();
        this.instrumentId = command.instrumentId();
        this.side = command.side();
        this.requestedQuantity = command.quantity();
        this.state = RfqSessionState.OPEN;

        // Determine window deadline
        this.windowCloseTimeEpochMs = windowManager.openWindow(rfqId, instrumentId, 0);

        // Invite eligible dealers
        int[] dealers = dealerRouter.resolveEligibleDealers(instrumentId);
        for (int dealerSessionId : dealers) {
            publisher.publishQuoteRequestBroadcast(
                dealerSessionId, rfqId, instrumentId, side, requestedQuantity);
        }
    }

    /**
     * Processes an incoming Quote from a dealer.
     */
    public void onQuote(RfqCommand command, QuoteWindowManager windowManager,
                        RfqEventPublisher publisher,
                        boolean allowDealerQuoteUpdate, int quantityMatchingPolicy) {
        if (state != RfqSessionState.OPEN && state != RfqSessionState.NEGOTIATING) {
            publisher.publishQuoteReject(command.sessionId(), rfqId,
                "RFQ not accepting quotes");
            return;
        }

        // Enforce QuoteType
        int quoteType = quoteTypeEnforcer.enforceQuoteType(command);
        if (quoteType < 0) {
            publisher.publishQuoteStatusUpdate(command.sessionId(), rfqId,
                command.quoteId(), 5 /* Rejected */, "QuoteType required");
            return;
        }

        // Validate quantity per TE-4
        if (!validateQuantityPolicy(command, quantityMatchingPolicy)) {
            publisher.publishQuoteStatusUpdate(command.sessionId(), rfqId,
                command.quoteId(), 5 /* Rejected */,
                "Quoted quantity must match requested quantity");
            return;
        }

        // Delegate to QuoteCollector (handles Q-S-1..Q-S-6)
        boolean accepted = quoteCollector.addOrReplace(
            command.sessionId(), command.quoteId(), command.bidPrice(),
            command.askPrice(), command.quantity(), quoteType,
            0 /* validUntilTime from command */, allowDealerQuoteUpdate);

        if (accepted) {
            publisher.publishQuoteStatusUpdate(command.sessionId(), rfqId,
                command.quoteId(), 0 /* Accepted */, null);

            // Check if window should close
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

    /**
     * Closes the quote window. Transitions to QUOTES_PRESENTED or EXPIRED.
     */
    void closeWindow(RfqEventPublisher publisher) {
        if (quoteCollector.tradeableQuoteCount() == 0) {
            this.state = RfqSessionState.EXPIRED;
            publisher.publishRfqExpired(requesterSessionId, rfqId,
                "No tradeable quotes received");
            notifyAllDealersExpired(publisher);
            return;
        }

        this.state = RfqSessionState.QUOTES_PRESENTED;
        // Quote presentation happens in RfqEngine via QuoteSelector; each quote shown
        // names the dealer only under FULL_DISCLOSURE (T-0313)
    }

    /**
     * Handles HIT_LIFT from the requester.
     */
    public void onHitLift(long quoteId, RfqEventPublisher publisher,
                          RfqTradeReporter reporter) {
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

        // If NEGOTIATING, HIT_LIFT must target a different dealer than the counter
        if (state == RfqSessionState.NEGOTIATING
                && quote.dealerSessionId() == counterTargetDealerSessionId) {
            publisher.publishQuoteReject(requesterSessionId, rfqId,
                "Cannot hit/lift counter-targeted dealer; await counter response");
            return;
        }

        // Execute trade
        long execPrice = resolveExecPrice(quote);
        long execQty = resolveExecQuantity(quote);

        this.state = RfqSessionState.EXECUTED;

        // Notify requester and winning dealer
        publisher.publishTradeExecuted(requesterSessionId, rfqId, instrumentId,
            side, execPrice, execQty);
        // T-0313: both fills go to their owners; each names the other side
        // (the event's counterpartyId) only when the model's namesOnTheFill() is true
        publisher.publishTradeExecuted(quote.dealerSessionId(), rfqId, instrumentId,
            oppositeSide(side), execPrice, execQty);

        // Report trade to market data and session layer price cache
        reporter.reportTrade(instrumentId, execPrice, execQty);

        // Notify non-selected dealers
        notifyNonWinners(quote.dealerSessionId(), execPrice, publisher);
    }

    /**
     * Handles COUNTER from the requester (NEG rules). (A sketch from before T-0357; the counter as
     * built, with the dealer's answers and the reply window, is section 5.11a.)
     */
    public void onCounter(RfqCommand command, RfqEventPublisher publisher,
                          boolean allowNegotiation) {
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

        // Check that this dealer has not already been countered
        if (quoteCollector.wasCountered(quote.dealerSessionId())) {
            publisher.publishQuoteReject(requesterSessionId, rfqId,
                "Second counter to same dealer not permitted");
            return;
        }

        this.state = RfqSessionState.NEGOTIATING;
        this.counterTargetDealerSessionId = quote.dealerSessionId();
        this.counterTargetQuoteId = targetQuoteId;

        // Forward counter to the targeted dealer
        publisher.publishCounterReceived(quote.dealerSessionId(), rfqId,
            targetQuoteId, command.bidPrice(), command.askPrice(), command.quantity());

        quoteCollector.markCountered(quote.dealerSessionId());
    }

    /**
     * Handles QuoteCancel from the requester. Moves to CANCELLED.
     */
    public void onRequesterCancel(RfqEventPublisher publisher) {
        if (isTerminal()) return;
        this.state = RfqSessionState.CANCELLED;
        notifyAllDealersExpired(publisher);
    }

    /**
     * Handles requester PASS (QuoteRespType=6). Moves to CANCELLED.
     */
    public void onRequesterPass(RfqEventPublisher publisher) {
        if (isTerminal()) return;
        this.state = RfqSessionState.CANCELLED;
        notifyAllDealersExpired(publisher);
    }

    /**
     * Timer-driven window close.
     */
    public void onWindowExpired(RfqEventPublisher publisher) {
        if (state != RfqSessionState.OPEN) return; // idempotent
        closeWindow(publisher);
    }

    /**
     * Timer-driven individual quote expiry.
     */
    public void onQuoteExpired(long quoteId, RfqEventPublisher publisher) {
        QuoteEntry quote = quoteCollector.getByQuoteId(quoteId);
        if (quote == null || !quote.isActive()) return;
        quoteCollector.expireQuote(quoteId);
        publisher.publishQuoteExpired(quote.dealerSessionId(), rfqId, quoteId);

        // If no tradeable quotes remain in OPEN, let window timer handle EXPIRED
        // If in QUOTES_PRESENTED, check if any tradeable quotes remain
        if (state == RfqSessionState.QUOTES_PRESENTED
                && quoteCollector.tradeableQuoteCount() == 0) {
            this.state = RfqSessionState.EXPIRED;
            publisher.publishRfqExpired(requesterSessionId, rfqId,
                "All quotes expired");
        }
    }

    /**
     * Selection timeout fired while in QUOTES_PRESENTED.
     */
    public void onSelectionTimeout(RfqEventPublisher publisher) {
        if (state != RfqSessionState.QUOTES_PRESENTED) return;
        this.state = RfqSessionState.EXPIRED;
        publisher.publishRfqExpired(requesterSessionId, rfqId,
            "Selection timeout expired");
        notifyAllDealersExpired(publisher);
    }

    /**
     * Negotiation timeout fired while in NEGOTIATING.
     */
    public void onNegotiationTimeout(RfqEventPublisher publisher) {
        if (state != RfqSessionState.NEGOTIATING) return;
        this.state = RfqSessionState.EXPIRED;
        publisher.publishRfqExpired(requesterSessionId, rfqId,
            "Negotiation timeout expired");
        publisher.publishRfqExpired(counterTargetDealerSessionId, rfqId,
            "Negotiation timeout expired");
        notifyAllDealersExpired(publisher);
    }

    /**
     * Handles dealer disconnect (rfq-cancel-on-disconnect=true).
     */
    public void onDealerWithdrawAll(int dealerSessionId, RfqEventPublisher publisher) {
        quoteCollector.withdrawByDealer(dealerSessionId);

        if (state == RfqSessionState.NEGOTIATING
                && dealerSessionId == counterTargetDealerSessionId) {
            // Counter target disconnected -- return to QUOTES_PRESENTED or EXPIRED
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

    /**
     * Auto-execute against the best tradeable quote (AUTO_BEST mode).
     */
    public void autoExecuteBest(QuoteSelector selector,
                                RfqTradeReporter reporter) {
        // delegated from RfqEngine when executionMode=AUTO_BEST
    }

    public boolean isTerminal() {
        return state == RfqSessionState.EXECUTED
            || state == RfqSessionState.EXPIRED
            || state == RfqSessionState.CANCELLED;
    }

    public RfqSessionState state() { return state; }
    public long rfqId() { return rfqId; }

    /**
     * Resets all fields. Called before returning to pool.
     */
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
        this.quoteCollector.reset();
    }

    // --- private helpers ---

    private void notifyAllDealersExpired(RfqEventPublisher publisher) {
        quoteCollector.forEachActiveDealer(dealerSessionId ->
            publisher.publishQuoteStatusExpired(dealerSessionId, rfqId));
    }

    // T-0314 (Feature 011 design "What losing dealers learn"): by the RFQ's dealer-feedback level,
    // kept from prepare. The cover is the best-execution log's, worked out at the trade.
    private void notifyNonWinners(int winnerSessionId, long tradedPrice,
                                  RfqEventPublisher publisher) {
        long cover = feedback.namesTheCover() ? bestExecution.coverAtTrade() : 0L;
        long price = feedback.givesThePrice() ? tradedPrice : 0L;
        for (each invited dealer that is not the winner and not done) {
            QuoteEntry quote = quoteCollector.liveQuoteOf(dealer);
            if (!feedback.toldDoneAway()) {          // NONE
                if (quote != null) publisher.publishQuoteStatusUpdate(dealer, rfqId, quote.quoteId(), 6, null);
            } else if (quote == null) {              // never quoted
                publisher.publishDealerRfqEnded(dealer, rfqId, instrumentId, 6, "Done away");
            } else if (quote.quoteId() == cover) {   // COVER, BEST
                publisher.publishDealerNotice(dealer, rfqId, quote.quoteId(), instrumentId, 4, price, 0, "Cover");
            } else {
                publisher.publishDealerNotice(dealer, rfqId, quote.quoteId(), instrumentId, 5, price, 0, "Done away");
            }
        }
    }

    private long resolveExecPrice(QuoteEntry quote) {
        return (side == 0) ? quote.askPrice() : quote.bidPrice(); // BUY hits ask
    }

    private long resolveExecQuantity(QuoteEntry quote) {
        // TE-4 quantity matching policy delegated from RfqEngine config
        return requestedQuantity; // simplified; actual impl branches on policy
    }

    private int oppositeSide(int side) {
        return (side == 0) ? 1 : 0;
    }

    private boolean validateQuantityPolicy(RfqCommand command, int quantityMatchingPolicy) {
        if (quantityMatchingPolicy == 0 /* EXACT */) {
            return command.quantity() == requestedQuantity;
        }
        return true; // DEALER_QUANTITY and MINIMUM accept any quantity
    }
}
```

### 5.3 RfqProcessorPool

```java
/**
 * Fixed-size pool of pre-allocated RfqProcessor instances.
 *
 * <p>Bounded by {@code market.rfq.max-concurrent-rfqs} (default: 1024).
 * If the pool is exhausted, {@code claim()} returns null and the
 * QuoteRequest is rejected.</p>
 *
 * <p>Thread safety: single-threaded access from the RFQ consumer thread.</p>
 */
public class RfqProcessorPool {

    private final RfqProcessor[] pool;
    private int top;

    public RfqProcessorPool(int maxConcurrentRfqs, int maxDealers,
                            QuoteTypeEnforcer enforcer) {
        this.pool = new RfqProcessor[maxConcurrentRfqs];
        for (int i = 0; i < maxConcurrentRfqs; i++) {
            pool[i] = new RfqProcessor(maxDealers, enforcer);
        }
        this.top = maxConcurrentRfqs;
    }

    /** Returns null if pool exhausted. */
    public RfqProcessor claim() {
        if (top == 0) return null;
        return pool[--top];
    }

    /** Returns the processor to the pool after reset(). */
    public void release(RfqProcessor processor) {
        pool[top++] = processor;
    }

    public int available() { return top; }
}
```

### 5.4 QuoteCollector

```java
/**
 * Per-RFQ quote set. Maintains per-dealer state and enforces Q-S-1..Q-S-6.
 *
 * <p>Uses pre-allocated arrays sized to {@code maxDealers}. No heap allocation
 * after construction. Reset between RFQ sessions.</p>
 *
 * <p>Thread safety: NOT thread-safe. Single-threaded access from RfqProcessor.</p>
 */
public class QuoteCollector {

    private final QuoteEntry[] entries;  // pre-allocated
    private int count;
    private int tradeableCount;
    private String lastRejectReason;

    // Parallel arrays for O(1) dealer lookup
    private final int[] dealerSessionIds;
    private final int[] dealerToIndex;   // sparse index by dealerSessionId
    private final boolean[] passedDealers;
    private final boolean[] counteredDealers;

    public QuoteCollector(int maxDealers) {
        this.entries = new QuoteEntry[maxDealers];
        for (int i = 0; i < maxDealers; i++) {
            entries[i] = new QuoteEntry();
        }
        this.dealerSessionIds = new int[maxDealers];
        this.dealerToIndex = new int[65536]; // sparse by sessionId
        this.passedDealers = new boolean[65536];
        this.counteredDealers = new boolean[65536];
    }

    /**
     * Adds or replaces a quote from a dealer.
     * @return true if accepted, false if rejected (reason in lastRejectReason)
     */
    public boolean addOrReplace(int dealerSessionId, long quoteId,
                                long bidPrice, long askPrice, long quantity,
                                int quoteType, long validUntilTime,
                                boolean allowUpdate) {
        // Q-S-4: check if dealer has PASSED
        if (passedDealers[dealerSessionId]) {
            lastRejectReason = "Dealer has passed; cannot resubmit";
            return false;
        }

        int existingIdx = dealerToIndex[dealerSessionId];
        if (existingIdx > 0 && entries[existingIdx - 1].isActive()) {
            // Q-S-2: existing active quote
            if (!allowUpdate) {
                lastRejectReason = "Duplicate quote; updates not allowed";
                return false;
            }
            // Replace existing
            QuoteEntry existing = entries[existingIdx - 1];
            if (existing.isTradeable()) tradeableCount--;
            existing.update(quoteId, bidPrice, askPrice, quantity,
                           quoteType, validUntilTime);
            if (existing.isTradeable()) tradeableCount++;
            return true;
        }

        // New quote from this dealer
        if (count >= entries.length) {
            lastRejectReason = "Maximum dealer capacity reached";
            return false;
        }

        QuoteEntry entry = entries[count];
        entry.set(dealerSessionId, quoteId, bidPrice, askPrice, quantity,
                  quoteType, validUntilTime);
        dealerSessionIds[count] = dealerSessionId;
        dealerToIndex[dealerSessionId] = count + 1; // 1-based
        count++;
        if (entry.isTradeable()) tradeableCount++;
        return true;
    }

    public void passByDealer(int dealerSessionId) {
        passedDealers[dealerSessionId] = true;
        int idx = dealerToIndex[dealerSessionId];
        if (idx > 0 && entries[idx - 1].isActive()) {
            if (entries[idx - 1].isTradeable()) tradeableCount--;
            entries[idx - 1].markPassed();
        }
    }

    public void withdrawByDealer(int dealerSessionId) {
        int idx = dealerToIndex[dealerSessionId];
        if (idx > 0 && entries[idx - 1].isActive()) {
            if (entries[idx - 1].isTradeable()) tradeableCount--;
            entries[idx - 1].markWithdrawn();
        }
    }

    public void expireQuote(long quoteId) {
        QuoteEntry entry = getByQuoteId(quoteId);
        if (entry != null && entry.isActive()) {
            if (entry.isTradeable()) tradeableCount--;
            entry.markExpired();
        }
    }

    public QuoteEntry getByQuoteId(long quoteId) {
        for (int i = 0; i < count; i++) {
            if (entries[i].quoteId() == quoteId) return entries[i];
        }
        return null;
    }

    public int tradeableQuoteCount() { return tradeableCount; }

    public String lastRejectReason() { return lastRejectReason; }

    public boolean wasCountered(int dealerSessionId) {
        return counteredDealers[dealerSessionId];
    }

    public void markCountered(int dealerSessionId) {
        counteredDealers[dealerSessionId] = true;
    }

    /**
     * Iterates over all dealers with active quotes (ACTIVE_TRADEABLE or
     * ACTIVE_INDICATIVE), invoking the callback for each.
     */
    public void forEachActiveDealer(java.util.function.IntConsumer callback) {
        for (int i = 0; i < count; i++) {
            if (entries[i].isActive()) {
                callback.accept(entries[i].dealerSessionId());
            }
        }
    }

    /**
     * Returns all active tradeable quotes as a list for ranking.
     * The returned list is pre-allocated and reused.
     */
    public java.util.List<Quote> collectTradeableQuotes() {
        // ...
    }

    /**
     * Returns all active quotes (tradeable + indicative) for presentation.
     */
    public java.util.List<Quote> collectAllActiveQuotes() {
        // ...
    }

    public void reset() {
        for (int i = 0; i < count; i++) {
            int sid = dealerSessionIds[i];
            dealerToIndex[sid] = 0;
            passedDealers[sid] = false;
            counteredDealers[sid] = false;
            entries[i].reset();
        }
        count = 0;
        tradeableCount = 0;
        lastRejectReason = null;
    }
}
```

### 5.5 QuoteEntry

```java
/**
 * Mutable value holder for a single dealer's quote within an RFQ session.
 * Implements the {@code Quote} interface from market-api for use with
 * strategy interfaces.
 *
 * <p>Pre-allocated and reset between RFQ sessions -- no per-quote heap
 * allocation.</p>
 */
public class QuoteEntry implements Quote {

    private int dealerSessionId;
    private long quoteId;
    private long bidPrice;
    private long askPrice;
    private long quantity;
    private int quoteType;       // 0=Indicative, 1=Tradeable
    private long validUntilTime; // epoch ms, 0 = no expiry
    private int state;           // 0=ACTIVE_INDICATIVE, 1=ACTIVE_TRADEABLE,
                                 // 2=PASSED, 3=WITHDRAWN, 4=QUOTE_EXPIRED

    // Quote interface accessors
    @Override public long quoteId() { return quoteId; }
    @Override public int dealerSessionId() { return dealerSessionId; }
    @Override public long bidPrice() { return bidPrice; }
    @Override public long askPrice() { return askPrice; }
    @Override public long quantity() { return quantity; }

    public boolean isActive() {
        return state == 0 || state == 1;
    }

    public boolean isTradeable() {
        return state == 1;
    }

    public void set(int dealerSessionId, long quoteId, long bidPrice,
                    long askPrice, long quantity, int quoteType,
                    long validUntilTime) {
        this.dealerSessionId = dealerSessionId;
        this.quoteId = quoteId;
        this.bidPrice = bidPrice;
        this.askPrice = askPrice;
        this.quantity = quantity;
        this.quoteType = quoteType;
        this.validUntilTime = validUntilTime;
        this.state = (quoteType == 0) ? 0 : 1;
    }

    public void update(long quoteId, long bidPrice, long askPrice,
                       long quantity, int quoteType, long validUntilTime) {
        set(this.dealerSessionId, quoteId, bidPrice, askPrice, quantity,
            quoteType, validUntilTime);
    }

    public void markPassed()    { this.state = 2; }
    public void markWithdrawn() { this.state = 3; }
    public void markExpired()   { this.state = 4; }

    public void reset() {
        this.dealerSessionId = 0;
        this.quoteId = 0;
        this.bidPrice = 0;
        this.askPrice = 0;
        this.quantity = 0;
        this.quoteType = 0;
        this.validUntilTime = 0;
        this.state = 0;
    }
}
```

### 5.6 RfqCommandConsumer

```java
/**
 * Drains RfqCommand messages from the inbound transport.
 *
 * <p>In Topology A: reads from MpscArrayQueue directly.
 * In Topology B/C: reads from SequencerLogTransport (sequenced commands).</p>
 *
 * <p>Thread safety: single-reader on the RFQ consumer thread.</p>
 */
public class RfqCommandConsumer {

    private final Transport<RfqCommand, RfqEvent> transport;

    public RfqCommandConsumer(Transport<RfqCommand, RfqEvent> transport) {
        this.transport = transport;
    }

    /**
     * Drains up to {@code limit} commands, passing each to the handler.
     * @return the number of commands drained
     */
    public int drain(java.util.function.Consumer<RfqCommand> handler, int limit) {
        return transport.drain(handler::accept, limit);
    }
}
```

### 5.7 RfqEventPublisher

```java
/**
 * Publishes RfqEvent messages to per-session SPSC queues.
 *
 * <p>Same routing pattern as MatchingEvent dispatch: the target session's
 * SPSC queue is selected by {@code targetSessionId}.</p>
 *
 * <p>In Topology B/C, checks {@code isHeld()} before each write to prevent
 * stale primary from producing events. In standby mode, writes to a null sink.</p>
 *
 * <p>Thread safety: called from the RFQ consumer thread only.</p>
 */
public class RfqEventPublisher {

    private final java.util.function.IntFunction<Transport<RfqCommand, RfqEvent>>
        sessionTransportLookup;
    private final RfqLeaseHolder leaseHolder;

    public void publishQuoteRequestBroadcast(int targetSessionId, long rfqId,
            int instrumentId, int side, long quantity) { /* ... */ }

    public void publishQuoteStatusUpdate(int targetSessionId, long rfqId,
            long quoteId, int quoteStatus, String text) { /* ... */ }

    public void publishQuotePresented(int targetSessionId, long rfqId,
            long quoteId, int instrumentId, int side, long price,
            long quantity) { /* ... */ }

    public void publishTradeExecuted(int targetSessionId, long rfqId,
            int instrumentId, int side, long price, long quantity) { /* ... */ }

    public void publishRfqCancelled(int targetSessionId, long rfqId,
            int reason) { /* ... */ }

    public void publishRfqExpired(int targetSessionId, long rfqId,
            String text) { /* ... */ }

    public void publishQuoteExpired(int targetSessionId, long rfqId,
            long quoteId) { /* ... */ }

    // T-0302, T-0314: a QuoteResponse to a dealer (counter 2, expired 3, cover 4, done away 5, pass 6);
    // on 4 and 5 `bid` is the traded price under dealer-feedback BEST (Price 44), else 0.
    public void publishDealerNotice(int dealer, long rfqId, long quoteId, int instrumentId,
            int quoteRespType, long bid, long offer, String text) { /* ... */ }

    public void publishCounterReceived(int targetSessionId, long rfqId,
            long quoteId, long bidPrice, long askPrice, long quantity) { /* ... */ }

    public void publishReject(int targetSessionId, long rfqId,
            String text) { /* ... */ }

    public void publishQuoteReject(int targetSessionId, long rfqId,
            String text) { /* ... */ }

    public void publishQuoteStatusExpired(int targetSessionId, long rfqId) { /* ... */ }
}
```

### 5.8 QuoteWindowManager

```java
/**
 * Manages quote window lifecycle for all active RFQs.
 *
 * <p>Holds the active {@code QuoteWindowStrategy} (injected at startup).
 * Records timer deadlines as absolute epoch-millisecond timestamps.
 * Fires window-close signals via {@code RfqTimerCommandPublisher}.</p>
 *
 * <p>Thread safety: called from the RFQ consumer thread (openWindow,
 * onQuoteReceived). Timer scheduling is delegated to the timer thread;
 * timer-fire signals arrive on the consumer thread via the inbound transport.</p>
 */
public class QuoteWindowManager {

    private final QuoteWindowStrategy strategy;
    private final RfqTimerCommandPublisher timerPublisher;
    private final long maxTimerSeconds;

    public QuoteWindowManager(QuoteWindowStrategy strategy,
                              RfqTimerCommandPublisher timerPublisher,
                              long maxTimerSeconds) {
        this.strategy = strategy;
        this.timerPublisher = timerPublisher;
        this.maxTimerSeconds = maxTimerSeconds;
    }

    /**
     * Opens a new window for an RFQ. Returns the absolute deadline epoch ms.
     * Schedules a timer if the strategy produces a time-based deadline.
     */
    public long openWindow(long rfqId, int instrumentId, long requestedExpiry) {
        long deadline = strategy.onRfqOpened(rfqId, instrumentId, requestedExpiry);

        // Cap at max-timer-seconds
        long maxDeadline = System.currentTimeMillis() + maxTimerSeconds * 1000;
        if (deadline > maxDeadline) {
            deadline = maxDeadline;
        }

        if (deadline != Long.MAX_VALUE) {
            timerPublisher.scheduleWindowExpiry(rfqId, deadline);
        }
        return deadline;
    }

    /**
     * Called after each quote is received. Returns true if the window should
     * close immediately (e.g., FIRST_RESPONSE or MIN_DEALER threshold met).
     */
    public boolean onQuoteReceived(long rfqId, int tradeableQuoteCount) {
        return strategy.onQuoteReceived(rfqId, tradeableQuoteCount);
    }
}
```

### 5.9 QuoteWindowStrategy Implementations

All strategy implementations reside in `com.soliscode.market.rfq.strategy`.

```java
/**
 * Closes the window after a configured duration.
 * The deadline is set in onRfqOpened() and the timer fires via the
 * timer thread -> RfqTimerCommandPublisher -> sequencer -> consumer thread.
 */
public class TimerWindowStrategy implements QuoteWindowStrategy {

    private final long timerSeconds;

    public TimerWindowStrategy(long timerSeconds) {
        this.timerSeconds = timerSeconds;
    }

    @Override
    public long onRfqOpened(long rfqId, int instrumentId, long requestedExpiry) {
        if (requestedExpiry > 0) {
            return requestedExpiry; // requester-supplied, will be capped by manager
        }
        return System.currentTimeMillis() + timerSeconds * 1000;
    }

    @Override
    public boolean onQuoteReceived(long rfqId, int quoteCount) {
        return false; // timer only -- never closes early on quote receipt
    }
}
```

```java
/**
 * Closes when minDealerCount tradeable quotes are received.
 * A timer acts as the outer bound.
 */
public class MinDealerWindowStrategy implements QuoteWindowStrategy {

    private final int minDealerCount;
    private final long timerSeconds;

    public MinDealerWindowStrategy(int minDealerCount, long timerSeconds) {
        this.minDealerCount = minDealerCount;
        this.timerSeconds = timerSeconds;
    }

    @Override
    public long onRfqOpened(long rfqId, int instrumentId, long requestedExpiry) {
        return System.currentTimeMillis() + timerSeconds * 1000;
    }

    @Override
    public boolean onQuoteReceived(long rfqId, int quoteCount) {
        return quoteCount >= minDealerCount;
    }
}
```

```java
/**
 * Window stays open until the requester sends a QuoteResponse or QuoteCancel.
 * A maximum timer still applies as a safety bound.
 */
public class RequesterControlledStrategy implements QuoteWindowStrategy {

    private final long maxTimerSeconds;

    @Override
    public long onRfqOpened(long rfqId, int instrumentId, long requestedExpiry) {
        return System.currentTimeMillis() + maxTimerSeconds * 1000;
    }

    @Override
    public boolean onQuoteReceived(long rfqId, int quoteCount) {
        return false; // requester controls close
    }
}
```

```java
/**
 * Single-dealer mode. Closes immediately on first quote or pass.
 */
public class FirstResponseStrategy implements QuoteWindowStrategy {

    private final long maxTimerSeconds;

    @Override
    public long onRfqOpened(long rfqId, int instrumentId, long requestedExpiry) {
        return System.currentTimeMillis() + maxTimerSeconds * 1000;
    }

    @Override
    public boolean onQuoteReceived(long rfqId, int quoteCount) {
        return true; // close on first response
    }
}
```

### 5.10 QuoteSelectionStrategy Implementations

```java
/**
 * Ranks quotes by price only. For BUY RFQs, lowest ask wins.
 * For SELL RFQs, highest bid wins. Ties broken by submission time
 * (earlier quote wins -- index order in QuoteCollector).
 */
public class BestPriceStrategy implements QuoteSelectionStrategy {

    @Override
    public java.util.List<Quote> rank(java.util.List<Quote> quotes, Side side) {
        quotes.sort((a, b) -> {
            long pa = (side == Side.BUY) ? a.askPrice() : a.bidPrice();
            long pb = (side == Side.BUY) ? b.askPrice() : b.bidPrice();
            if (side == Side.BUY) {
                return Long.compare(pa, pb); // ascending ask (lowest wins)
            } else {
                return Long.compare(pb, pa); // descending bid (highest wins)
            }
        });
        return quotes;
    }
}
```

```java
/**
 * Ranks by price first, then by quantity (largest wins among equal prices).
 */
public class BestPriceAndSizeStrategy implements QuoteSelectionStrategy {

    @Override
    public java.util.List<Quote> rank(java.util.List<Quote> quotes, Side side) {
        quotes.sort((a, b) -> {
            long pa = (side == Side.BUY) ? a.askPrice() : a.bidPrice();
            long pb = (side == Side.BUY) ? b.askPrice() : b.bidPrice();
            int priceCompare = (side == Side.BUY)
                ? Long.compare(pa, pb)
                : Long.compare(pb, pa);
            if (priceCompare != 0) return priceCompare;
            return Long.compare(b.quantity(), a.quantity()); // larger qty wins
        });
        return quotes;
    }
}
```

```java
/**
 * Configurable weighted ranking combining price and size.
 * Score = priceWeight * normalizedPrice + sizeWeight * normalizedSize
 */
public class WeightedStrategy implements QuoteSelectionStrategy {

    private final double priceWeight;
    private final double sizeWeight;

    public WeightedStrategy(double priceWeight, double sizeWeight) {
        this.priceWeight = priceWeight;
        this.sizeWeight = sizeWeight;
    }

    @Override
    public java.util.List<Quote> rank(java.util.List<Quote> quotes, Side side) {
        // Compute min/max for normalization, then score and sort
        // ...
        return quotes;
    }
}
```

### 5.11 Disclosure (T-0313, RQ-13)

*As built.* Replaces the never-wired `AnonymizationStrategy` classes, `AnonymizationFilter` and
`RfqStage`, all removed. Feature 011 design, "Disclosure models", is the full description.

- **The model** is the market-api enum `RfqDisclosure`: `FULL_DISCLOSURE`, `ANONYMOUS` (the default)
  or `POST_TRADE`. `RfqProcessor.prepare` reads it, and the anonymous minimum, through
  `DealerPolicy.disclosure(instrumentId)` and `anonymousMinDealers(instrumentId)`. The RFQ keeps both
  for its life.
- **The counterparty.** On the invitation, the quotes shown, the status answers restating them and
  the fills, `RfqProcessor` passes the other side's participant id when the model names it, else 0.
  `RfqEventPublisher` has overloads taking a `counterparty`, and `participantOf(target)` gives a
  target's participant id. The event carries it as `RfqEvent.counterpartyId()`.
- **The anonymous minimum.** Under `ANONYMOUS`, a request reaching fewer dealer firms than the
  minimum is refused: QuoteRequestReject 658=8, "Too few dealers for an anonymous request: k can be
  asked, at least m are needed".
- **Lists.** `RfqEngine.onQuoteList` refuses a list whose lines resolve to different models as a
  whole: 658=99, "Line k: lines j and k have different disclosure models".
- **Allocation.** One enum read per RFQ at `prepare`, one more int on the event. No map.

The session layer turns the counterparty into Parties (453) (market-session.md).

### 5.11a Counters (T-0357, RQ-18)

Feature 011 design "Counters". `RfqProcessor` keeps the counter outstanding (the countered quote and
dealer, its price, its side (T-0312; T-0357 kept a two-way counter's offer instead), the requester's reference) and whether quoting is still
open (`quotingOpen`), apart from the state. A counter (`onCounter`) moves OPEN (under `LIVE`) or
QUOTES_PRESENTED to NEGOTIATING; the dealer's accept (`onCounterAccepted`, the trade at the counter's
price after the risk check), re-quote (`onQuote` from the countered dealer), decline (`onCounterDeclined`)
or the reply window (`onNegotiationTimeout(quoteId)`) end it, as do a withdrawal, a pass or an expiry of
the countered quote (`endCounter`): the RFQ returns to OPEN while quoting is open, else to
QUOTES_PRESENTED, where the selection timer is armed again with a new selection generation
(`takeSelectionDue`, `selectionGeneration`). The engine arms the reply window (`takeReplyWindowDue`) for
`negotiation-timeout-seconds`, else the RFQ's selection timeout. The commands are QUOTE_RESPONSE, the
dealer's answers by `RfqCommand.RESPONSE_DEALER_ACCEPTS` and `RESPONSE_DEALER_DECLINES`.

### 5.11b Two-way requests and size disclosure (T-0312, RQ-12)

Feature 011 design "Two-way requests and size disclosure". `RfqProcessor` keeps the request's side
(`side`, 2 for two-way) and passes the side the requester takes as a parameter: `onHitLift` from the
command's `responseSide` (the request's own on a one-way request; none on a two-way request is refused,
`SIDE_REQUIRED`), `onCounter` keeps it as `counterSide` for `onCounterAccepted`. `resolveExecPrice`,
the risk check, `execute` and `BestExecutionLog.executed` take it; the requester's fill carries it.
`prepare` refuses a two-way request under AUTO_BEST (`TWO_WAY_AUTO_BEST_REFUSED`, 658=99) and keeps
`showSize` from `DealerPolicy.showsSize`; `invite` publishes every invitation with the true quantity,
flagged `RfqEvent.INVITATION_SIZE_HIDDEN` when the size is hidden. `onQuote` takes a sizeless quote for
the requested size and, with the size hidden under EXACT, refuses a stated one (`SIZE_NOT_SHOWN`);
`QuoteEntry.statedQuantity` was what status answers and the quote shown restate (per side since T-0358, 5.11c). `DealerChoice` holds the
static dealer-choice rules (`mayAsk`, `hasListedDealer`, `isNamed`, `tooFewForAnonymity`).

### 5.11c Partial sizes (T-0358)

Feature 011 design "Partial sizes". `QuoteSizes` holds the size rules, static and allocation-free but for
a refusal's text: a side's stated size (its own BidSize or OfferSize, else OrderQty), the size it is
taken for (stated, else the requested size), the tradeable size per quantity policy, the quote's floor
(the minimum; with the size shown the smaller of it and the requested size; stated sizes only) and the
acceptance's (the smaller of the minimum and the tradeable size). `prepare` keeps `minQuoteSize` from
`DealerPolicy.minQuoteSize`. `onQuote` checks each side the requester may take
(`QuoteSizes.quoteRefusal`) and sets `QuoteEntry.sizes(bid, offer, statedBid, statedOffer)`;
`QuoteEntry.quantity(Side)` is the side's size, which `BestPriceAndSizeStrategy` and `WeightedStrategy`
rank on (`Quote.quantity(Side)`, by default `quantity()`). `resolveExecQuantity(quote, tradeSide)` is per
side. `onHitLift(…, quantity)` (one method; its convenience overloads, used only by the engine, went to
keep RfqProcessor under 2,000 lines) and `onCounter` bound the command's OrderQty
(`QuoteSizes.acceptanceRefusal`); the counter keeps `counterQuantity` for `onCounterAccepted`; `execute`
takes the size to trade. The publisher's `publishQuotePresented`, `publishStatusReport` and
`publishEndedRecord` take each side's size; the engine's remembered `Ended` quote keeps both, read back
from `ENDED_RECORD`'s BidSize and OfferSize (an older entry, both 0, from its quantity).

### 5.11d Client- and dealer-set timers (T-0361)

Feature 011 design "Timers set by the requester and the dealer". `QuoteWindowManager` holds the
minimum (`setMinTimerSeconds`, from `RfqEngine.setMinWindowSeconds`): `openWindow` raises a requested
expiry above 0 to now plus the minimum before the strategy sees it, then caps the deadline at
`max-timer-seconds` as before. `RfqProcessor.prepare` keeps the RFQ's `RfqQuoteLife` from
`DealerPolicy.quoteLife`; `RfqEngine.onQuote` refuses a ValidUntilTime after the close while quoting is
open only when `quotesEndAtClose()`. Expiry timers are never cancelled, so `RfqEngine.armQuoteExpiry`
arms one at `min(ValidUntilTime, now + max-timer-seconds)`; when it fires, `onQuoteExpiryTimer` expires
the quote only if `liveQuoteValidUntil` has passed, else arms it again. `RfqTimerCommandPublisher.TimerEntry`
orders equal deadlines by timer type (window close 1, quote expiry 2, selection 3, reply window 4), so a
ValidUntilTime equal to the close keeps the quote for the close. One enum and one comparison per RFQ;
a re-armed timer is one timer entry.

### 5.12 (removed)

Was `AnonymizationFilter`, removed by T-0313 (section 5.11).

### 5.13 DealerRouter

```java
/**
 * Resolves eligible dealers for an incoming QuoteRequest.
 *
 * <p>Uses per-instrument dealer allowlists (from config) when present.
 * Falls back to all participants with DEALER or BOTH role.</p>
 *
 * <p>Thread safety: read-only after construction. Dealer lists are loaded
 * from config at startup and not modified at runtime.</p>
 */
public class DealerRouter {

    // instrumentId -> array of eligible dealer sessionIds
    private final java.util.Map<Integer, int[]> instrumentDealerMap;
    private final int[] allDealers;  // fallback when no per-instrument list

    public DealerRouter(java.util.Map<Integer, int[]> instrumentDealerMap,
                        int[] allDealers) {
        this.instrumentDealerMap = instrumentDealerMap;
        this.allDealers = allDealers;
    }

    /**
     * Returns the array of eligible dealer session IDs for the given instrument.
     */
    public int[] resolveEligibleDealers(int instrumentId) {
        int[] perInstrument = instrumentDealerMap.get(instrumentId);
        return (perInstrument != null) ? perInstrument : allDealers;
    }
}
```

### 5.14 QuoteTypeEnforcer

```java
/**
 * Validates QuoteType (tag 537) on incoming Quote messages per QT-1.
 *
 * <p>If require-dealer-specification is true and QuoteType is absent,
 * returns -1 (rejection). If require-dealer-specification is false and
 * QuoteType is absent, applies the configured default.</p>
 */
public class QuoteTypeEnforcer {

    private final boolean requireSpecification;
    private final int defaultQuoteType; // 0=INDICATIVE, 1=TRADEABLE

    public QuoteTypeEnforcer(boolean requireSpecification, int defaultQuoteType) {
        this.requireSpecification = requireSpecification;
        this.defaultQuoteType = defaultQuoteType;
    }

    /**
     * Enforces QuoteType policy.
     * @return the effective QuoteType (0 or 1), or -1 if rejected
     */
    public int enforceQuoteType(RfqCommand command) {
        // Reads quoteType from RfqCommand.quoteType() (offset 5, uint8).
        // 255 (0xFF) = FIX tag 537 absent from inbound Quote; apply QT-1 policy.
        // See market-api.md §4.7 for the full field encoding contract.
        int quoteType = extractQuoteType(command);
        if (quoteType < 0) {
            // Not specified
            if (requireSpecification) return -1;
            return defaultQuoteType;
        }
        return quoteType;
    }

    private int extractQuoteType(RfqCommand command) {
        int raw = command.quoteType();  // reads uint8 from offset 5 of RfqCommand
        if (raw == 0xFF) return -1;     // 255 = absent from FIX message
        // raw is already the FIX wire value: 0=Indicative, 1=Tradeable, 2=RestrictedTradeable
        return raw;
    }
}
```

### 5.15 RfqTradeReporter

**As built (T-0307, ADR 049 §5).** `RfqTradeReporter(RfqTradePrintSink sink, BooleanSupplier leaseHeld)`;
`none()` prints nothing. `reportTrade(instrumentId, tradeId, price, quantity, requesterBought,
transactTimeMs)` is called on the engine thread once per trade, after both legs are journaled, and
offers the print to the sink (`RfqTradePrintSink.offer`) only while the engine holds its lease. A
`false` from the sink (full) is counted and logged at most once a second. There is no fill-event
pool, no session transport and no `LastTradePriceUpdate`: the session layer reads every other
copy of the trade from the RFQ event journal. A leg journaled by the start-up repair is not
printed. `RfqEvent.TRADE_EXECUTED` carries `accountId` and `transactTimeMs` (the time
`RfqEngine.onCommand` logs with the command, passed to `RfqEventPublisher.beginCommand`). The
description below is the earlier design.

**Purpose:** Emits trade reports on RFQ execution to the market-data fill queue and the session layer's last-trade-price cache.

**Thread safety:** Single-threaded — called exclusively from the RFQ consumer thread.

**Dependencies (constructor):**
- `SpscArrayQueue<FillEvent> fillEventQueue` — wired by `market-app`; carries fills to the market-data consumer thread. `null` when neither `LAST_TRADE` nor `SESSION_STATS` field groups are enabled.
- `Transport<?, ?> sessionTransport` — for emitting `LastTradePriceUpdate` to the session layer.
- `FillEvent[] fillEventPool` — fixed-size array of pre-allocated `FillEvent` instances, pre-populated by `market-app` at startup. Pool size equals `market.rfq.max-concurrent-rfqs` (one outstanding fill at a time per RFQ session is the upper bound).
- `AtomicLong fillsDropped` — Agrona off-heap counter incremented when the queue is full (shared with the `rfq.fill.dropped` metric slot).

```java
/**
 * Emits trade reports on RFQ execution.
 *
 * <p>On TRADE_EXECUTED:
 * <ol>
 *   <li>Claims a pre-allocated {@code FillEvent} from the pool and populates
 *       it with instrumentId, price, quantity, and source=RFQ (source value 1).</li>
 *   <li>Calls {@code fillEventQueue.offer(fillEvent)}. The offer is non-blocking:
 *       if the queue is full, the {@code FillEvent} is returned to the pool and
 *       {@code fillsDropped} is incremented (drop-on-full semantics). No exception
 *       is thrown and no retry occurs -- market-data last-trade updates are
 *       best-effort on the hot path.</li>
 *   <li>Emits {@code LastTradePriceUpdate} to the session layer via
 *       {@code sessionTransport} (updates the RFQ venue slot in
 *       {@code LastTradePriceCache}).</li>
 * </ol>
 *
 * <p>If {@code fillEventQueue} is {@code null} (field groups disabled), steps 1
 * and 2 are skipped entirely -- no pool access, no queue interaction.</p>
 *
 * <p>Quote prices are never published to market data (MD-2).</p>
 *
 * <p>Thread safety: NOT thread-safe. Single-threaded access from the RFQ consumer
 * thread. The {@code SpscArrayQueue} enforces the single-producer contract.</p>
 */
public class RfqTradeReporter {

    private final org.jctools.queues.SpscArrayQueue<FillEvent> fillEventQueue; // null if disabled
    private final Transport<?, ?> sessionTransport;
    private final FillEvent[] fillEventPool;
    private int fillEventPoolTop;
    private final org.agrona.concurrent.AtomicBuffer fillsDroppedCounter; // off-heap Agrona counter

    public RfqTradeReporter(
            org.jctools.queues.SpscArrayQueue<FillEvent> fillEventQueue,
            Transport<?, ?> sessionTransport,
            FillEvent[] fillEventPool,
            org.agrona.concurrent.AtomicBuffer fillsDroppedCounter) {
        this.fillEventQueue = fillEventQueue;
        this.sessionTransport = sessionTransport;
        this.fillEventPool = fillEventPool;
        this.fillEventPoolTop = fillEventPool.length;
        this.fillsDroppedCounter = fillsDroppedCounter;
    }

    /**
     * Reports a completed RFQ trade.
     *
     * @param instrumentId  integer instrument identifier
     * @param price         execution price, fixed-point × 10⁹
     * @param quantity      executed quantity
     * @param side          RFQ side wire value (used for session-layer update)
     */
    public void reportTrade(int instrumentId, long price, long quantity, int side) {
        if (fillEventQueue != null) {
            if (fillEventPoolTop > 0) {
                FillEvent event = fillEventPool[--fillEventPoolTop];
                // populate fields: instrumentId, price, quantity, source=1 (RFQ)
                boolean offered = fillEventQueue.offer(event);
                if (!offered) {
                    // Queue full -- return to pool and record drop
                    fillEventPool[fillEventPoolTop++] = event;
                    fillsDroppedCounter.getAndAddLong(0, 1L);
                }
                // On successful offer, the market-data consumer is responsible
                // for returning the FillEvent to the pool after reading it.
            } else {
                // Pool exhausted (should not occur under normal sizing) -- count as drop
                fillsDroppedCounter.getAndAddLong(0, 1L);
            }
        }
        // Emit LastTradePriceUpdate to session layer (RFQ venue slot)
        // sessionTransport.publish(lastTradePriceUpdate);
    }
}
```

**Pool sizing and lifecycle note:** The `FillEvent` pool is pre-allocated by `market-app` at startup with capacity equal to `market.rfq.max-concurrent-rfqs`. Each call to `reportTrade` claims one pool slot. The market-data consumer (`BookChangeConsumer.drainFillEvents()`) reads the event and returns the object to the pool via a callback or a companion return queue wired by `market-app`. This keeps the hot path allocation-free.

**Queue type note:** Because both the CLOB matching thread(s) and the RFQ consumer thread may write fills to the market-data thread simultaneously, `market-app` selects the queue type at startup:
- If only RFQ fills are possible (`market.matching.enabled=false`): `SpscArrayQueue<FillEvent>`.
- If both CLOB and RFQ fills are possible: `MpscArrayQueue<FillEvent>`.

`RfqTradeReporter` always receives a `SpscArrayQueue`-typed field (declared as such), and `market-app` injects an `MpscArrayQueue` (which is a subtype compatible via the `MessagePassingQueue` interface) when needed. The field declaration in `RfqTradeReporter` therefore uses the `org.jctools.queues.MessagePassingQueue<FillEvent>` interface to remain queue-type agnostic.

### 5.16 RfqLeaseHolder

```java
/**
 * Manages the RFQ-layer lease for primary/standby coordination.
 *
 * <p>In Topology A: wraps InMemoryLeaseManager (always held).
 * In Topology B/C: wraps EtcdLeaseManager with lease key
 * {@code market/rfq/lease/shard-N}.</p>
 *
 * <p>Heartbeats on a dedicated background thread. Exposes isHeld()
 * and currentFencingToken() for the RfqEngine consumer thread.</p>
 */
public class RfqLeaseHolder {

    private final LeaseManager leaseManager;
    private volatile long fencingToken = -1;

    public RfqLeaseHolder(LeaseManager leaseManager) {
        this.leaseManager = leaseManager;
    }

    public boolean isHeld() {
        return leaseManager.isHeld();
    }

    public long currentFencingToken() {
        return leaseManager.currentFencingToken();
    }

    /** Called on a background heartbeat thread. */
    public void heartbeat() {
        if (fencingToken >= 0) {
            leaseManager.heartbeat(fencingToken);
        }
    }

    public long tryAcquire() {
        long token = leaseManager.tryAcquire();
        if (token >= 0) {
            this.fencingToken = token;
        }
        return token;
    }

    public void release() {
        if (fencingToken >= 0) {
            leaseManager.release(fencingToken);
            fencingToken = -1;
        }
    }
}
```

### 5.17 RfqTimerCommandPublisher

```java
/**
 * In the primary role, schedules timer events and submits synthetic
 * RfqCommand frames to the RFQ sequencer when timers fire.
 *
 * <p>Timer deadlines are recorded as absolute epoch-millisecond timestamps.
 * The timer thread fires at the deadline, then this publisher submits the
 * synthetic command to the inbound transport (MPSC queue or sequencer).</p>
 *
 * <p>In standby role, this publisher is replaced by RfqTimerStateTracker.</p>
 */
public class RfqTimerCommandPublisher {

    private final Transport<RfqCommand, RfqEvent> sequencerTransport;
    private final java.util.PriorityQueue<TimerEntry> timerQueue;

    public void scheduleWindowExpiry(long rfqId, long deadlineEpochMs) {
        timerQueue.add(new TimerEntry(deadlineEpochMs, rfqId, 0,
            TimerType.WINDOW_EXPIRED.wireValue()));
    }

    public void scheduleQuoteExpiry(long rfqId, long quoteId,
                                     long deadlineEpochMs) {
        timerQueue.add(new TimerEntry(deadlineEpochMs, rfqId, quoteId,
            TimerType.QUOTE_EXPIRED.wireValue()));
    }

    public void scheduleSelectionTimeout(long rfqId, long deadlineEpochMs) {
        timerQueue.add(new TimerEntry(deadlineEpochMs, rfqId, 0,
            3 /* SELECTION_TIMEOUT */));
    }

    public void scheduleNegotiationTimeout(long rfqId, long deadlineEpochMs) {
        timerQueue.add(new TimerEntry(deadlineEpochMs, rfqId, 0,
            4 /* NEGOTIATION_TIMEOUT */));
    }

    /**
     * Called by the timer thread. Fires all expired timers.
     */
    public void fireExpired(long currentTimeMs) {
        while (!timerQueue.isEmpty()
                && timerQueue.peek().deadlineMs <= currentTimeMs) {
            TimerEntry entry = timerQueue.poll();
            // Submit synthetic RfqCommand to sequencer
            submitTimerCommand(entry);
        }
    }

    private record TimerEntry(long deadlineMs, long rfqId, long quoteId,
                              int timerType) implements Comparable<TimerEntry> {
        @Override
        public int compareTo(TimerEntry o) {
            return Long.compare(deadlineMs, o.deadlineMs);
        }
    }
}
```

### 5.18 RfqTimerStateTracker

```java
/**
 * In standby role: records timers as FIRED_PENDING when they fire locally.
 * On lease acquisition, submits all FIRED_PENDING timer commands to the
 * RFQ sequencer before resuming log tailing.
 *
 * <p>Provides idempotency via the RfqProcessor state machine: if the
 * previous primary had already submitted the synthetic command, the
 * duplicate is rejected because the RFQ is already in a terminal or
 * later state.</p>
 */
public class RfqTimerStateTracker {

    // Guarded by volatile flushing flag for cross-thread visibility.
    // T13 (rfq-timer) writes via recordFiredPending(); T12 (rfq-consumer) reads via flushToSequencer().
    // Memory ordering contract: T12 acquires the lease, then reads the volatile 'flushing' flag
    // (set to true by T12 itself). The volatile write-read pair establishes happens-before:
    // all T13 writes to 'firedPending' before T12 sets 'flushing=true' are visible to T12.
    // After T12 sets 'flushing=true', T13 must stop calling recordFiredPending() (checked by assert).
    private final java.util.List<PendingTimer> firedPending = new java.util.ArrayList<>();
    private volatile boolean flushing = false;

    /** Called by T13 (rfq-timer thread) in standby role. */
    public void recordFiredPending(long rfqId, long quoteId, int timerType) {
        assert !flushing : "recordFiredPending called after flush began";
        firedPending.add(new PendingTimer(rfqId, quoteId, timerType));
    }

    /**
     * Called by T12 (rfq-consumer thread) on lease acquisition.
     * Sets the flushing flag (volatile write) to establish happens-before with T13 writes,
     * then drains all pending timers and submits them to the sequencer.
     */
    public void flushToSequencer(Transport<RfqCommand, RfqEvent> transport) {
        flushing = true;  // volatile write: all T13 writes to firedPending are now visible
        for (PendingTimer pending : firedPending) {
            // Build and submit synthetic RfqCommand
        }
        firedPending.clear();
    }

    private record PendingTimer(long rfqId, long quoteId, int timerType) {}
}
```

### 5.19 QuoteSelector

```java
/**
 * Applies the active QuoteSelectionStrategy and prepares the ranked
 * quote list for presentation.
 *
 * <p>ACTIVE_TRADEABLE quotes are ranked first by the strategy.
 * ACTIVE_INDICATIVE quotes are appended after all tradeable quotes.</p>
 */
public class QuoteSelector {

    private final QuoteSelectionStrategy strategy;

    public QuoteSelector(QuoteSelectionStrategy strategy) {
        this.strategy = strategy;
    }

    /**
     * Ranks quotes from the collector and returns the ordered list.
     * Tradeable quotes ranked by strategy, indicative appended.
     */
    public java.util.List<Quote> selectAndRank(QuoteCollector collector, Side side) {
        java.util.List<Quote> tradeable = collector.collectTradeableQuotes();
        java.util.List<Quote> ranked = strategy.rank(tradeable, side);
        // Append indicative quotes
        // ...
        return ranked;
    }
}
```

---

## 6. Configuration

All RFQ configuration resides under the `market.rfq.*` namespace. Values are loaded by `market-app` from YAML or JDBC (per `market.config.source`).

```yaml
market:
  rfq:
    enabled: true                          # false = RFQ engine not started
    fix-port: 9879                         # FIX 4.4 RFQ acceptor port
    max-concurrent-rfqs: 1024              # RfqProcessorPool size
    max-dealers: 64                        # QuoteCollector pre-allocated array size

    quote-window:
      default-type: TIMER                  # TIMER | MIN_DEALER | REQUESTER_CLOSE | FIRST_RESPONSE
      timer-seconds: 30                    # default window duration
      max-timer-seconds: 120              # hard cap on requester-supplied ExpireTime
      min-dealer-count: 2                 # for MIN_DEALER strategy

    quote-type:
      require-dealer-specification: false  # true = Quote must include QuoteType tag
      default: TRADEABLE                   # INDICATIVE | TRADEABLE

    quote-selection:
      strategy: BEST_PRICE                # BEST_PRICE | BEST_PRICE_AND_SIZE | WEIGHTED
      weighted-price-weight: 0.7          # for WEIGHTED strategy
      weighted-size-weight: 0.3           # for WEIGHTED strategy

    anonymization:
      strategy: ANONYMOUS                 # FULL_DISCLOSURE | ANONYMOUS | POST_TRADE
      min-dealers: 1                      # fewest dealer firms an ANONYMOUS request must reach

    execution-mode: EXPLICIT              # EXPLICIT | AUTO_BEST
    quantity-matching: EXACT              # EXACT | DEALER_QUANTITY | MINIMUM
    allow-dealer-quote-update: true
    allow-negotiation: false
    negotiation-timeout-seconds: 0        # 0 = disabled
    selection-timeout-seconds: 0          # 0 = disabled
    dealer-feedback: TRADED_AWAY          # NONE, TRADED_AWAY, COVER, BEST (T-0314)

  instruments:
    - id: 1
      symbol: AAPL
      trading-mode: BOTH                  # ORDER | RFQ | BOTH
      rfq:
        quote-window-type: TIMER          # per-instrument override
        dealers:                          # optional per-instrument allowlist
          - DEALER_A
          - DEALER_B
```

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.rfq.enabled` | boolean | `false` | Whether the RFQ engine is started |
| `market.rfq.fix-port` | int | `9879` | FIX 4.4 RFQ acceptor port |
| `market.rfq.max-concurrent-rfqs` | int | `1024` | RfqProcessorPool capacity |
| `market.rfq.max-dealers` | int | `64` | Max dealers per RFQ (QuoteCollector array size) |
| `market.rfq.quote-window.default-type` | enum | `TIMER` | Default QuoteWindowStrategy |
| `market.rfq.quote-window.timer-seconds` | int | `30` | Default window duration |
| `market.rfq.quote-window.max-timer-seconds` | int | `120` | Hard cap on requester ExpireTime |
| `market.rfq.quote-window.min-timer-seconds` | int | `0` | Floor on requester ExpireTime, raised to it (T-0361) |
| `market.rfq.quote-life` | enum | `PAST_CLOSE` | Whether a ValidUntilTime may fall after quoting's close (T-0361); group and instrument override |
| `market.rfq.quote-window.min-dealer-count` | int | `2` | Threshold for MIN_DEALER strategy |
| `market.rfq.quote-type.require-dealer-specification` | boolean | `false` | Require QuoteType on Quote messages |
| `market.rfq.quote-type.default-value` | enum | `TRADEABLE` | Default QuoteType when absent |
| `market.rfq.quote-selection.strategy` | enum | `BEST_PRICE` | QuoteSelectionStrategy |
| `market.rfq.anonymization.strategy` | enum | `ANONYMOUS` | The venue's disclosure model (`RfqDisclosure`); a group's `rfq-anonymization-strategy` and an instrument's `rfq.anonymization-strategy` override it |
| `market.rfq.anonymization.min-dealers` | int | `1` | 1 to `max-dealers`; the fewest dealer firms an `ANONYMOUS` request must reach; a group's `rfq-anonymization-min-dealers` and an instrument's `rfq.anonymization-min-dealers` override it |
| `market.rfq.execution-mode` | enum | `EXPLICIT` | EXPLICIT or AUTO_BEST |
| `market.rfq.quantity-matching` | enum | `EXACT` | EXACT, DEALER_QUANTITY, or MINIMUM |
| `market.rfq.allow-dealer-quote-update` | boolean | `true` | Allow dealer to update existing quote |
| `market.rfq.allow-negotiation` | boolean | `false` | Enable single-round counter-quote |
| `market.rfq.negotiation-timeout-seconds` | int | `0` | 0 = disabled; positive = per-counter timeout |
| `market.rfq.selection-timeout-seconds` | int | `0` | 0 = disabled; positive = max seconds in QUOTES_PRESENTED |
| `market.rfq.dealer-feedback` | enum | `TRADED_AWAY` | What losing dealers learn: `NONE`, `TRADED_AWAY`, `COVER`, `BEST`; per group and instrument too (T-0314). Replaces `done-away-notification`, refused at start-up |

---

## 7. Metrics

All RFQ metrics use the `rfq.` prefix. Hot-path counters use Agrona off-heap counter slots (same pattern as the matching engine). The `MetricsReporter` bridge reads counter values on a background thread.

| Metric | Type | Description |
|--------|------|-------------|
| `rfq.sessions.active` | Gauge | Current number of non-terminal RFQ sessions |
| `rfq.sessions.opened` | Counter | Total QuoteRequests opened |
| `rfq.sessions.executed` | Counter | Total trades executed |
| `rfq.sessions.expired` | Counter | Total RFQs expired |
| `rfq.sessions.cancelled` | Counter | Total RFQs cancelled |
| `rfq.quotes.received` | Counter | Total quotes submitted by dealers |
| `rfq.quotes.accepted` | Counter | Total quotes accepted |
| `rfq.quotes.rejected` | Counter | Total quotes rejected |
| `rfq.quotes.withdrawn` | Counter | Total quotes withdrawn |
| `rfq.quotes.expired` | Counter | Total individual quotes expired (ValidUntilTime) |
| `rfq.window.close.latency.ns` | Histogram | Time from OPEN to QUOTES_PRESENTED |
| `rfq.execution.latency.ns` | Histogram | Time from QUOTES_PRESENTED to EXECUTED |
| `rfq.pool.available` | Gauge | Available RfqProcessor instances in pool |
| `rfq.pool.exhausted` | Counter | QuoteRequests rejected due to pool exhaustion |
| `queue.rfq.overflow` | Counter | RfqCommand queue overflow rejections |
| `rfq.lease.held` | Gauge | 1 if this instance holds the RFQ lease, 0 otherwise |
| `rfq.standby.lag` | Gauge | Standby lag behind primary in sequencer log entries |
| `rfq.timer.fired` | Counter | Total timer events fired (window + quote expiry) |
| `rfq.negotiation.started` | Counter | Total counter-quotes initiated |
| `rfq.negotiation.timeout` | Counter | Total negotiation timeouts |
| `rfq.selection.timeout` | Counter | Total selection timeouts |
| `rfq.fill.dropped` | Counter | FillEvent offers dropped because the fill queue was full (best-effort market-data update; does not affect trade settlement). *As built (T-0307): prints dropped are counted by `RfqTradeReporter` and `RfqTradePrintChannel` and logged; neither is a registered metric.* |

---

## 8. Module Dependencies

```mermaid
graph TD
    market_rfq["market-rfq"] --> market_api["market-api"]
```

### Compile-time Dependencies

| Dependency | Module | Purpose |
|-----------|--------|---------|
| `market-api` | `com.soliscode.market.api` | All domain types, interfaces, enums, strategy interfaces |

### Runtime Dependencies (provided by `market-app` injection)

| Dependency | Purpose |
|-----------|---------|
| JCTools | `MpscArrayQueue` (inbound RFQ commands), `SpscArrayQueue` (outbound per-session events) |
| Agrona | `LongHashMap` in `RfqRegistry` |
| etcd / jetcd (optional) | `EtcdLeaseManager` for Topology B/C lease coordination. **Note:** `market-rfq` never directly references `EtcdLeaseManager` or jetcd at compile time. `market-app` (`RfqConfiguration`) injects the `LeaseManager` interface; the concrete `EtcdLeaseManager` implementation lives in `market-matching` and is wired by `TopologyBCConfiguration`. jetcd is a transitive runtime dependency only. |

### What market-rfq does NOT depend on

| Excluded | Reason |
|----------|--------|
| `market-matching` | Full isolation: no shared state between order book and RFQ engine |
| `market-transport` | Transport implementations injected by `market-app`; compile-time isolation preserved |
| `market-session` | No direct dependency; session layer communicates via Transport interface only |
| Spring / QuickFIX/J | Annotation-free module; all framework wiring confined to `market-app` |

---

## 9. Threading Model

```
RFQ Consumer Thread (single)
    |
    +-- drains MpscArrayQueue (Topology A) or SequencerLogTransport (Topology B/C)
    +-- dispatches to RfqProcessor by rfqId
    +-- reads timer signals (sequenced alongside regular commands)
    +-- writes RfqEvent to per-session SpscArrayQueue via RfqEventPublisher

RFQ Timer Thread (single)
    |
    +-- shared by QuoteWindowManager, PerQuoteExpiryMonitor,
    |   SelectionTimeoutMonitor, NegotiationTimeoutMonitor
    +-- fires window-close, per-quote expiry, selection timeout,
    |   and negotiation timeout signals
    +-- primary: submits synthetic RfqCommand via RfqTimerCommandPublisher
    +-- standby: records FIRED_PENDING via RfqTimerStateTracker

RFQ Lease Heartbeat Thread (single, Topology B/C only)
    |
    +-- periodic heartbeat to etcd
    +-- updates RfqLeaseHolder cached state
```

**Key invariants:**

- The RFQ consumer thread is the sole accessor of all `RfqProcessor`, `RfqRegistry`, `QuoteCollector`, and `QuoteEntry` state. No locking.
- Timer signals are delivered as sequenced `RfqCommand` messages (via the RFQ sequencer in Topology B/C, or the MPSC queue in Topology A). They arrive on the consumer thread in the same command stream as client commands, guaranteeing deterministic ordering.
- The timer thread never directly modifies `RfqProcessor` state. It only publishes synthetic commands to the inbound transport.

---

## 10. Design Notes

### 10.1 Allocation-Free Hot Path

The `market-rfq` module follows the same allocation-free principle as `market-matching` for the command processing path in Topology B/C:

- **`RfqProcessor` pooling:** Fixed pool pre-allocated at startup. Claimed on `QuoteRequest`, returned on terminal state. No `new RfqProcessor()` during operation.
- **`QuoteCollector` reuse:** Each `RfqProcessor` owns a `QuoteCollector` that is `reset()` (not re-created) between sessions. Internal storage uses pre-allocated arrays.
- **`QuoteEntry` pre-allocation:** Each `QuoteCollector` pre-allocates `maxDealers` entries. Fields are set/reset in place.
- **Disclosure:** the model is an enum read once per RFQ at `prepare`; the counterparty is one int on the event (T-0313).
- **`RfqEvent` flyweight reuse:** Outbound events written to pre-allocated `DirectBuffer`s (same pattern as `MatchingEvent` in the matching layer).
- **Timer signals:** Pre-allocated `RfqCommand` objects from a per-thread pool; no allocation on the timer thread.

### 10.2 Idempotency for Timer Commands

Timer commands (window expiry, quote expiry, selection timeout, negotiation timeout) are idempotent by design. The `RfqProcessor` state machine checks the current state before applying a timer event:

- `WINDOW_EXPIRED` is a no-op if the processor is not in `OPEN` state.
- `QUOTE_EXPIRED` is a no-op if the quote is not in an active state.
- `SELECTION_TIMEOUT` is a no-op if the processor is not in `QUOTES_PRESENTED` state.
- `NEGOTIATION_TIMEOUT` is a no-op if the processor is not in `NEGOTIATING` state.

This guarantees correctness during failover: if the primary submitted a timer command before crashing and the standby submits the same command on lease acquisition, the duplicate has no effect.

### 10.3 Standby Replay and Timer Re-arming

On startup, a standby `RfqEngine` replays the entire RFQ sequencer log from the beginning. For each command:

1. `QUOTE_REQUEST` -- creates an `RfqProcessor`, opens the RFQ, and re-arms the window timer from the absolute epoch timestamp recorded in the log.
2. `QUOTE` with `ValidUntilTime` -- re-arms the per-quote expiry timer.
3. `WINDOW_EXPIRED` / `QUOTE_EXPIRED` -- advances the state machine normally.

After replay reaches the current tail, the standby is warm and all timers reflect the current state. Standby lag (distance behind primary) is monitored as `rfq.standby.lag`.

### 10.4 Cross-Trade Execution

When an RFQ executes, the RFQ engine does not directly modify the order book. Instead:

1. `RfqProcessor` computes the execution price and quantity.
2. `RfqEventPublisher` emits `TradeExecuted` events to both the requester and winning dealer sessions.
3. `RfqTradeReporter` offers the trade's print to its `RfqTradePrintSink` (non-blocking, drop-on-full), which the MD event pump drains (T-0307). Drop copy, the last price, daily volume, positions, audit, settlement and the event feed read the trade from the RFQ event journal.

The session layer's `ExecutionReportBuilder` translates `TradeExecuted` into FIX `ExecutionReport` (35=8, ExecType=Trade) for both sides.

### 10.5 RFQ Sequencer Separation

The RFQ engine has its own dedicated sequencer instance, completely separate from the matching-layer sequencer:

- Different process, different Chronicle Queue log, different shard namespace.
- The RFQ sequencer is schema-agnostic: it treats `RfqCommand` payloads as opaque byte blobs, prepends a sequence number, and appends the frame to the log.
- This separation ensures the RFQ engine can be scaled, deployed, and restarted independently of the matching engine.

### 10.6 FIX Session Layer Integration

The session layer (in `market-session`) is responsible for:

- Running a second QuickFIX/J acceptor on the RFQ port (FIX 4.4).
- Translating FIX messages (35=R, 35=S, 35=Z, 35=AJ) into `RfqCommand` messages.
- Translating `RfqEvent` messages into FIX responses (35=AI, 35=AG, 35=AJ, 35=8).
- Enforcing pre-trade validation rules RF-1..RF-6 before forwarding commands.
- Managing `ActiveRfqSet` to gate stale quote submissions after `QuoteCancel`.

The `market-rfq` module has no knowledge of FIX protocol details. All FIX translation is confined to `market-session`.

### 10.7 Risk for Both Sides (T-0308)

Feature 011 design "Risk for both sides", Rule RK. *Changed by T-0310 (10.10): the engine no longer
calls `RfqRiskCheck`; it asks the requester's gateway through the log. `RfqRisk`, `BlockedDealers` and
the sweep below are gone, and `RfqTradesInFlight` is keyed by check id. The rest describes T-0308.*

- **The port.** `RfqRiskCheck` (`market-api`): `check(...)` returns `PASS`, `REQUESTER_BLOCKED`, `REQUESTER_LIMIT`, `DEALER_BLOCKED` or `DEALER_LIMIT`, with `refusal()` the text; `dealerBlocked(dealerId, accountId)`; `executing(tradeId, ...)`. `RfqRiskCheck.NONE` passes everything.
- **The engine.** `RfqEngine.setRiskCheck(check, withdrawOnDealerLimit)` builds an `RfqRisk` (the check, an engine-owned `BlockedDealers`, the `dealer-limit-refusal` choice), passed to `RfqProcessor.onHitLift` and `autoExecuteBest` with each call.
  - `RfqProcessor.execute` calls `executing` between `nextTradeId()` and the first `publishTradeExecuted`, only while `RfqEventPublisher.publishing()`.
  - `withdrawByVenue` withdraws a quote without settling the RFQ (unlike `withdraw`); `sweepBlocked` withdraws every live quote `dealerBlocked` names and settles the RFQ.
  - `RfqEngine.apply` ends with `sweepBlockedDealers()`: while `BlockedDealers` is not empty (at most four passes), every RFQ in the registry, copied first to a scratch list of its own, is swept and passed to `afterCommand`.
- **The implementation.** `RfqPreTradeRisk` (`market-session`) with `RfqTradesInFlight`: the order path's `LimitResolver`, `PositionStore`, `DailyVolumeStore`, `KillSwitchRegistry`, `MembershipService` and notional basis; the in-flight sums are read before the stores. `RfqTradeDownstream.setSettled` calls `RfqPreTradeRisk.settled(tradeId)` after both legs are counted.
- **Wiring.** `RfqConfiguration.rfqPreTradeRisk` (`market-app`): the requester's firm is the RFQ's own (`RfqCommand.firmId` at the request, kept by `RfqProcessor`), a dealer's from `RfqDealerPolicy.firmOf`, a dealer's session from the shared dealer-id map and `SessionRegistry.sessionIdForCompId` (concurrent since T-0308; a dealer id below `DealerListLoader.DEALER_ID_BASE` is a session id). `RfqProcessor.tradeSide()` passes the side the requester trades (a two-way request's 2 as a sell). `market.rfq.risk.dealer-limit-refusal` is read by `@Value` and parsed by `withdrawOnDealerLimit`.
- **Thread safety.** Every `RfqRiskCheck` call is on the engine thread; `settled` on the RFQ response poller's. `RfqTradesInFlight` holds one lock; the stores and the kill switch are read safely from any thread. Allocation: per RFQ trade (the tally's record), and per sweep pass (a method reference), never per order.

### 10.8 The Best-Execution Record (T-0309)

Feature 011 design "The best-execution record", Rule BX.

- **`BestExecutionLog`** (one per `RfqProcessor`, pre-allocated: `max-quotes` quote slots, `max-dealers` dealer slots, an arrival-order index) implements `RfqBestExecutionView` (`market-api`). `RfqProcessor`'s hooks fill it with the command's time (`RfqEventPublisher.commandTimeMs()`); every end the requester is told goes through `endRfq(state, quoteStatus, text, publisher)`. `finishBestExecution(selector, participantOf, endTimeMs)` ranks in place (an insertion sort over index arrays for the price ranks; the selector's order, standing quotes only, for the strategy rank), sets the cover and the counts, and returns `false` for a log never opened (a refused request).
- **`RfqEngine.releaseProcessor`** finishes the log and calls `RfqEventPublisher.publishBestExecution(view)`: the lease checked, one reused event object appended straight to the journal (no participant stamping, no away-dealer filter). `configureBestExecution(maxQuotes, strategyName, venueStartMs)` sizes every pooled processor's log (`RfqProcessorPool.forEach`). `onVenueRestarted` and `recover`'s crash rule journal partial `RfqBestExecution` records (once per start). *(T-0310: gone; the start's replay holds every RFQ whole, so a start under END writes complete records, and the replay writes one a crash lost.)*
- **Strategies** (`BestPriceStrategy`, `BestPriceAndSizeStrategy`, `WeightedStrategy`) hold one mutable comparator each and sort with `QuoteSort`, a stable insertion sort over `get`/`set`: no allocation per call, for AUTO_BEST too; one instance per engine, consumer thread only.
- **Allocation.** `BestExecutionAllocationTest` pins zero bytes for finishing, ranking and publishing a record. `participantByTarget` (a `HashMap<Integer, Integer>`) boxes ids above 127 on lookup, as every event's participant stamping already does (a known N-10 gap, as is the publisher's `new Event(...)` per event).

### 10.9 RFQ Lists (T-0355)

Feature 011 design "Lists", Rule RF-LS.

- **One command, one step.** A QUOTE_REQUEST with `lineCount() > 0` is a list: `rfqId` is the list's id, which no RFQ has, and each line carries its own RFQ id. `RfqEngine.onQuoteList` views each line through one reused `LineView` (an `RfqCommand` that reads line *i* of the list command; no copy of the command a line), checks it as a single request (closed instrument, the per-requester cap, the pool), then `RfqProcessor.prepare` (the processor's checks and dealer selection, publishing nothing). A line without ExpireTime gets the list's window (`RfqListSettings.quoteWindowSeconds`) as its expiry, from the command's time.
- **Reject modes.** `INVALID_LINES`: each prepared line is committed (`commit`: OPEN, the window, the best-execution log, the acknowledgement) and each refused one refused (`refusePrepared`), in line order. `WHOLE_LIST`: one refused line releases every processor claimed (nothing registered, no window or record) and refuses every line as one group of REQUEST_REJECTED (`groupIndex`, `groupSize`), Text "Line k: " and the first refusal's.
- **Invitations.** Under `WHOLE_LIST` invitation `commit` publishes no invitation; once every line is committed the engine emits each dealer's invitations to its lines as one consecutive group, dealer by dealer, from a dealer × line scratch it grows only when a list needs more.
- **Commands naming a list's id**: QUOTE_CANCEL (Cancel All, `quoteId` 0) withdraws the dealer's quotes on every line of the list; STATUS_REQUEST answers for each line; a DEALER_PASS with a `lines` group passes each line. `latestRfqId` takes the highest line's id. A line's selection timeout is `RfqListSettings.selectionTimeoutSeconds` where 0 or more (`SelectionTimeoutMonitor.arm(rfqId, timeoutMs)`).
- **Named dealers (T-0379, Rule LS-6).** `RfqProcessor.prepare`, on a request naming dealers, first makes the checks that follow from the named firms alone (the maximum, each firm against the requester via `DealerPolicy.mayAsk`/`isDealerFirm`, the minimum and Rule W-4 on the number named) and marks their refusal `refusalIsTheLists()`; then each firm against the instrument's list, then the dealers logged on, whose refusals are the line's. `onQuoteList` refuses the whole list (`refuseList`) at the first line so marked, whatever the reject mode; "Line k" is `RfqCommand.lineNumber(i)`, the line's place in the request.
- **Wiring.** `RfqEngine.setListSettings(RfqListSettings)`, from `market.rfq.list.*` (`RfqListConfig` in `market-app`).

### 10.10 Replayable from Its Log (T-0310)

ADR 065; Feature 011 design "The engine replayable from its log".

- **The logged time.** `RfqEngine.onCommand` stamps each command once; every decision reads that time
  (`QuoteWindowManager`, the strategies and the two timeout monitors take `nowMs`). `TIMER_EXPIRY`
  carries its deadline (`expireTimeMs`) and is applied only when the RFQ holds it; `RfqHeld` keeps the
  selection deadline with its generation and the reply window's with its countered quote.
- **Facts from the entry.** A QUOTE_REQUEST carries `RfqInstrumentTerms` (`market-api`) per request or
  line, the dealer firms' facts and the relationship policy; `EntryPolicy` serves them to
  `RfqProcessor.prepare`. SESSION_UP carries CompID, firm and whether the firm deals (`RfqParticipants`).
  The run's settings come only from the start command (`applyRunSettings`).
- **Ids.** The engine's counters give the RFQ id (lists and lines from one counter), quote id and
  response reference; `RfqClientIds` checks the clients' ids. `RfqEventPublisher.publishParticipant`
  and `publishContext` journal `PARTICIPANT` and `RFQ_CONTEXT` records.
- **The start.** `RfqEngine.start(log, journal, comparator, settings)`: `replay` applies every logged
  command with the publisher in replay mode (each event compared with the journal's, none written,
  no print, no timer armed; events past the journal's end written unprinted;
  `RfqReplayMismatchException` on a difference or a journal left over); then the start command is
  logged and applied (`onStart`): the run before's sessions, online dealers and session numbers
  cleared, the run's settings applied, then `endEveryOpenRfq` (END) or nothing (REBUILD), and
  `rearmTimers` schedules every deadline held. `market-app`'s `RfqConfiguration.start` runs it before
  the response poller is built.
- **Order.** `RfqRegistry` walks go in RFQ id order (`forEach`, `forEachLive`), so the events do not
  depend on its capacity.
- **Risk.** At a hit, a counter's acceptance or an AUTO_BEST candidate the processor works out both
  legs into its `RfqSelection` (`RISK_PENDING`); the engine gives the check id
  (`(command number << 16) | n`), journals `RISK_CHECK` and has `RfqTimerCommandPublisher.scheduleRiskTimeout`
  arm the timeout (timer type 5). `RISK_ANSWER` (or the timeout, as `REQUESTER_LIMIT` with "Risk check
  unavailable") goes to `resolve`: `executeHeld` or `refuseHeld`, `RISK_RESOLVED`, the blocked scope's
  quotes withdrawn on every RFQ (`withdrawBlockedScope`), the waiting effects applied in order at their
  own times (`applyWaiting`), then `afterCommand` (AUTO_BEST's next candidate) and the day's cut
  (`RfqDayCut`). A stale or second answer, and a stale risk expiry, are passed over.
- **Threading.** Unchanged for the engine: one consumer thread owns all of the above. The timer thread
  never drops a due timer: one the queue refuses is kept and offered again at its next pass. The gateway's
  side (`market-session`): the RFQ response poller answers the checks (`RfqRiskAnswers`) and, at every
  pass, flushes every `RfqCommandOutbox` (the library thread's session commands, the risk answers, the
  venue's instrument and end-of-day commands) before reading new events.

---

### 10.11 On a Cluster of Its Own (T-0614)

ADR 066: the engine runs inside market-cluster's `RfqClusteredService` on RFQ's cluster (Topologies B and C, with
persistence, and orchestrated deployments); Topology A is as 10.10 says.

| Class | Responsibility |
|---|---|
| `RfqEngine` | `applyLogged(seqNo, timeMs, command)`: a command numbered and timed by the cluster. `setClustered(true)`: the start command applies the run's settings only (no `END`, no session cleared, no timer armed). `snapshot()` / `restore(byte[])` (a fresh engine) and `stateDigest()` / `canonicalState()` |
| `RfqTimers` | What the engine arms (window, quote expiry by dealer, selection, negotiation, risk) and `rfqEnded`. `RfqTimerCommandPublisher` (Topology A) and `KeyedRfqTimers` (a cluster) implement it |
| `KeyedRfqTimers` | Timers keyed by `(RFQ, kind)` and `(RFQ, dealer)`, a fresh correlation id per arming (the previous cancelled), an RFQ's keys cancelled at its end; `timerFired(id)` gives the `TIMER_EXPIRY` of a key's current id, else `null`. Its counter and keys are engine state. A `TimerPort` schedules and cancels the cluster's timers, and is not called while a snapshot is restored |
| `SessionsCleared`, `RfqSessionsClearing` | `SESSIONS_CLEARED` (type 15, made by the service at a producer's new epoch): `REBUILD` clears that producer's sessions; `END` ends its requesters' RFQs (DC-1, every invited dealer told), withdraws its dealers' quotes (DC-2), refuses a pending check holding such a quote as the dealer's (`DEALER_BLOCKED`, scope the participant), then clears. A session with no producer bits (off a matching cluster) is producer 1's (`RfqParticipants.producerOf`) |
| `RfqSnapshots`, `SnapshotOut`, `SnapshotIn` | The engine's state, every collection in id order: counters, run settings, participants, sessions and dealers, closed instruments, client ids, remembered RFQs, every open processor (quotes, deadlines, selection, pending check and waiting effects, best-execution log), held cuts, deferred withdrawals, `KeyedRfqTimers`. `RFQ_SNAPSHOT_VERSION` 1 with the RFQ schema version (20); another refuses the restore. T-0617: version 2, schema 21 (each held cut's venue command id, each RFQ's notional basis) |

**Risk per leg.** `RISK_ANSWER` names the legs it answers (`riskLegs`); the engine holds the trade until every leg is answered, the requester's leg deciding first (a dealer's refusal is acted on only once the requester's has passed).

**Tests.** `RfqReplayCheck` runs `RfqSnapshotCheck` after every engine test: snapshot, restore into a twin, compare bytes, digest and canonical state, then the same next commands to both, events compared byte for byte. `KeyedRfqTimersTest`, `RfqEngineClusterTest`, `RfqEngineSnapshotTest`.

### 10.12 Its Consumers on Its Output (T-0617)

ADR 067. Outside Topology A the engine writes no Chronicle log: `ChronicleRfqCommandLog`, `RfqCommandLog`, `ChronicleRfqEventJournal` and the engine start's replay from a command log on disk are gone (the replay machinery stays, run by the tests, which record commands with `RfqCommandRecorder`, test code). The engine's changes:

| Class | Change |
|---|---|
| `RfqInstrumentTerms` (market-api) | Carries the instrument's notional basis (price basis and multiplier), set by the gateway that sends the request (`RfqGatewayTerms`); a list's lines carry their own |
| `RfqEngine`, `RfqProcessor` | Keep each RFQ's basis (in the snapshot) and write it into both `TRADE_EXECUTED` legs; an `EOD_CUT`'s venue command id (in `rfqId`) goes into its marker's `tradeId` |
| `RfqDayCut` | Keeps each held cut's id with its date (snapshot version 2) |

A repeated cut is passed over by RFQ's cluster service, which never hands it to the engine (market-cluster). **Tests.** `RfqEngineSnapshotTest.theHeldCutsIdsAndTheNotionalBasisRoundTrip`, `.theNotionalBasisIsInTheStatesDigest`; the replay tests' golden data recorded again with a `PERCENT_OF_PAR` RFQ of multiplier 25 and a held cut with an id.

## Change Log

| Date | Change | Reason |
|------|--------|--------|
| 2026-03-18 | **AL-05: Replaced vague `RfqTradeReporter` market-data transport with `FillEvent` queue** — Updated §3 class inventory entry, §4.1 consumed interfaces (added `FillEvent`), §4.2 provided interfaces (replaced `RfqTradeEvent` row with `FillEvent` producer row), and §5.15 class detail to document: `SpscArrayQueue<FillEvent> fillEventQueue` wired by `market-app`; pre-allocated `FillEvent` pool on the RFQ thread; non-blocking `fillEventQueue.offer(fillEvent)` semantics; drop-on-full behaviour with `rfq.fill.dropped` counter increment; queue-type selection (`SpscArrayQueue` vs `MpscArrayQueue`) delegated to `market-app` based on whether both CLOB and RFQ fills are active. Also added `rfq.fill.dropped` metric to §7. | `FillEvent` interface is now defined in `market-api` (`com.soliscode.market.api.event.FillEvent`); the previous design left the market-data publication path undefined (AL-05 from synthesis review). |
