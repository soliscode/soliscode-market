# Test Design: Feature 011 — RFQ Engine

> Source: docs/system-design/features/011-rfq-engine/requirements.md, docs/system-design/features/011-rfq-engine/design.md, docs/tech-design/features/011-rfq-engine.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH
> Module under test: `market-rfq` (primary); secondary coverage in `market-session` (RFQ translation), `market-api` (strategy interfaces), `market-app` (config validation)

---

## Test Class Inventory

### market-rfq

| Test Class | Type | Scope |
|------------|------|-------|
| `RfqProcessorPoolTest` | Unit | Pool claim/release/exhaustion/reset protocol |
| [`RfqEngineEndToEndTest`](../../../market-rfq/src/test/java/com/soliscode/market/rfq/RfqEngineEndToEndTest.java) | Unit | Phase 9 — drives `RfqEngine.onCommand` through full QuoteRequest → Quote → HIT_LIFT lifecycle (AC-RFQ-33), pool exhaustion reject (AC-RFQ-87), requester PASS (AC-RFQ-39), requester QuoteCancel from OPEN (AC-RFQ-40). Uses W-4 (FirstResponseStrategy) so no timer thread is required. |
| [`RfqEngineDisclosureTest`](../../../market-rfq/src/test/java/com/soliscode/market/rfq/RfqEngineDisclosureTest.java) | Unit | T-0313 — drives `RfqEngine` under each disclosure model and asserts which events carry a `counterpartyId` (FULL_DISCLOSURE: invitation, quotes, status answers, fills; POST_TRADE: fills only; ANONYMOUS: none); the anonymous minimum (658=8) on single requests and lists; a list mixing models refused as a whole (658=99); an RFQ keeps the model it opened under. AC-RFQ-31, 32, 144 to 147. |
| [`ArtioRfqResponsePollerPartiesTest`](../../../market-session/src/test/java/com/soliscode/market/session/ArtioRfqResponsePollerPartiesTest.java) | Unit | T-0313 — the poller turns `counterpartyId` into Parties (453): PartyRole 35 to the requester, 13 on the invitation, 17 on the dealer's fill; a session with no firm named by its CompID; no counterparty, or an unknown one, names no one. |
| [`RfqDisclosureSystemTest`](../../../market-system-tests/src/test/java/com/soliscode/market/systemtest/RfqDisclosureSystemTest.java) | System | T-0313 — profile `topology-a-rfq-disclosure`, `ForkGroup3Suite`: each model over the FIX wire, a group's model, the anonymous minimum, lists, and a runtime change applying to the next RFQ. |
| [`RfqProcessorPoolDispatchTest`](../../../market-rfq/src/test/java/com/soliscode/market/rfq/RfqProcessorPoolDispatchTest.java) | Unit | Phase 9 — exercises `RfqEngine` ↔ `RfqProcessorPool` interaction: claim consumes one slot per OPEN RFQ, release on terminal state (EXECUTED / CANCELLED), distinct in-flight processors verified via a `RecordingPool` test wrapper that fails if the pool re-issues an in-flight processor. |
| `RfqSystemTest` | System | **DEFERRED — Phase 9**: blocked on five wiring gaps documented in [`011-rfq-engine.md` § Phase 9 wiring gaps](011-rfq-engine.md#phase-9-wiring-gaps-system-test-deferral) and the Phase 9 progress entry. Planned scenarios: `rfqCreateRespondSelectExecuteHappyPath`, `rfqQuoteAnonymization`, `rfqTimeoutWithNoResponsesExpired`, `rfqCancellationByInitiator`, `rfqMinDealerWindowStrategyPicksBestSubset`, `rfqDoneAwayResponseHandled`. |
| `RfqProcessorStateTransitionTest` | Unit | Complete `RfqSessionState` state machine — all legal and illegal transitions |
| `QuoteCollectorTest` | Unit | Add/replace/withdraw/pass; state tracking; reset |
| `QuoteTypeEnforcerTest` | Unit | QT-1: require-spec, default assignment, invalid value rejection |
| `QuoteWindowManagerTest` | Unit | W-1..W-4 strategies via `QuoteWindowStrategy` mock |
| `TimerWindowStrategyTest` | Unit | W-1 timer deadline calculation; `ExpireTime` override and cap |
| `MinDealerWindowStrategyTest` | Unit | W-2 threshold; indicative quotes do not count; timer fallback |
| `RequesterControlledStrategyTest` | Unit | W-3 window stays open; Eager EXPIRED override |
| `FirstResponseStrategyTest` | Unit | W-4 single-quote closure; multi-dealer rejection |
| `BestPriceStrategyTest` | Unit | QP-1 sort order BUY/SELL; time-order tiebreak |
| `BestPriceAndSizeStrategyTest` | Unit | Price-first; size tiebreak |
| `WeightedStrategyTest` | Unit | Normalization at window close; BUY vs SELL inversion; weight validation |
| `DealerRouterTest` | Unit | Per-instrument allowlist; global fallback; W-4 multi-dealer rejection |
| `QuoteSelectorTest` | Unit | ACTIVE_TRADEABLE first; ACTIVE_INDICATIVE appended; delegates to strategy |
| `PerQuoteExpiryMonitorTest` | Unit | ValidUntilTime < windowClose fires QUOTE_EXPIRED; ValidUntilTime == windowClose is cancelled by window-close |
| `SelectionTimeoutMonitorTest` | Unit | Timer arms on QUOTES_PRESENTED entry; resets on re-entry from NEGOTIATING; cancels on HIT_LIFT/PASS/cancel |
| `NegotiationTimeoutMonitorTest` | Unit | Arms on NEGOTIATING entry; revert to ACTIVE_TRADEABLE on fire; mutual cancel with selection timer |
| `RfqRegistryTest` | Unit | rfqId→processor index; secondary requester+instrument index; removal on terminal state |
| `RfqEngineCommandDispatchTest` | Unit | commandType routing to correct handler; unknown commandType handling |
| `RfqEngineNewRfqTest` | Unit | Pool claim; OPEN entry; DEALER_INVITED and RFQ_ACCEPTED_ACK events published |
| `RfqEngineQuoteSubmissionTest` | Unit | SUBMIT_QUOTE routing to correct RfqProcessor; unknown rfqId rejection |
| `RfqEngineTimerExpiryTest` | Unit | WINDOW_EXPIRED dispatched; QUOTE_EXPIRED dispatched; SELECTION_TIMEOUT dispatched; NEGOTIATION_TIMEOUT dispatched |
| `RfqEngineWithdrawAllTest` | Unit | WITHDRAW_ALL_QUOTES iterates all RfqProcessors for dealer; each processor notified |
| `RfqEngineAutoExecuteTest` | Unit | AUTO_BEST: top-ranked ACTIVE_TRADEABLE selected; NON_WINNER_NOTIFY emitted |
| `RfqTradeReporterTest` | Unit | FillEvent pool claim on TRADE_EXECUTED; source=RFQ; non-blocking offer; drop on full queue |
| `RfqTimerCommandPublisherTest` | Unit | Pre-allocated command frames; queued to MPSC without allocation |
| `RfqTimerStateTrackerTest` | Unit | FIRED_PENDING recorded on standby timer fire; flushed on lease acquisition; cleared after flush |
| `RfqLeaseHolderTopologyATest` | Unit | InMemoryLeaseManager always held; isHeld() always true |

### market-session (RFQ additions)

| Test Class | Type | Scope |
|------------|------|-------|
| `FIXTranslatorRfqTest` | Unit | QuoteRequest → RfqCommand(QUOTE_REQUEST); Quote → RfqCommand(QUOTE); QuoteCancel → RfqCommand(QUOTE_CANCEL); QuoteResponse routing by QuoteRespType; unsupported QuoteRespType → BusinessMessageReject |
| `PreTradeValidatorRfqRulesTest` | Unit | RF-1 through RF-6; rejection messages and reason codes |
| `ParticipantRegistryRfqTest` | Unit | isRequester/isDealer/isRfqEnabled; rfqCancelOnDisconnect per session |
| `InstrumentRegistryTradingModeTest` | Unit | tradingMode field; rfqQuoteWindowType override; rfqDealerList |
| `SessionHandlerRfqEventDrainTest` | Unit | RfqEvent → FIX message mapping for all 12 eventTypes |
| `PendingWithdrawAllRegistryTest` | Unit | register/clear; Logon gating for dealer with pending withdraw |

### market-app (config validation)

| Test Class | Type | Scope |
|------------|------|-------|
| `MarketConfigValidatorRfqTest` | Unit | All RFQ startup FATALs and WARNs; batch error reporting |

### Integration tests (market-rfq + market-session wired)

| Test Class | Type | Scope |
|------------|------|-------|
| `MultiDealerRfqExplicitModeIntegrationTest` | Integration | Full workflow: QuoteRequest → dealer quotes → QUOTES_PRESENTED → HIT_LIFT → EXECUTED |
| `SingleDealerRfqFirstResponseIntegrationTest` | Integration | W-4 + EXPLICIT: first quote closes window; requester accepts |
| `AutoBestRfqIntegrationTest` | Integration | W-1 + AUTO_BEST: top-ranked quote auto-executed on window close |
| `RfqExpiredNoTradeableQuotesIntegrationTest` | Integration | Window closes with 0 ACTIVE_TRADEABLE quotes → EXPIRED |
| `RfqNegotiationRoundTripIntegrationTest` | Integration | QUOTES_PRESENTED → COUNTER → dealer update → back to QUOTES_PRESENTED → HIT_LIFT |
| `RfqCancelledByRequesterIntegrationTest` | Integration | QuoteCancel from requester while OPEN / QUOTES_PRESENTED / NEGOTIATING |
| `DealerCancelOnDisconnectIntegrationTest` | Integration | Dealer disconnect → WITHDRAW_ALL_QUOTES → affected RFQs transition; PendingWithdrawAll gating |
| `RfqIsolationFromClobIntegrationTest` | Integration | BOTH-mode instrument: RFQ trade does not affect order book; CLOB fill does not affect open RFQ |

### JMH Benchmarks (market-rfq)

| Benchmark Class | Scope |
|-----------------|-------|
| `RfqEngineNewRfqBenchmark` | NEW_RFQ command throughput; pool claim/release cycle |
| `QuoteCollectorBenchmark` | addOrReplace throughput under contention-free single-thread scenario |
| `RfqEngineEndToEndBenchmark` | Full per-command processing time: NEW_RFQ through EXECUTED |

---

## Fixtures and Builders

### RfqCommandBuilder

Fluent builder for `RfqCommand` test instances (using `MutableRfqCommand` POJO equivalent):

```java
RfqCommand cmd = RfqCommandBuilder.newQuoteRequest()
    .rfqId(1001L)
    .sessionId(5)
    .instrumentId(42)
    .side(RfqSide.BUY)
    .quantity(10_000_00L)   // 10,000 in fixed-point
    .build();
```

Key factory methods: `newQuoteRequest()`, `newQuote()`, `newQuoteCancel()`, `newQuoteResponse(QuoteRespType)`, `newTimerExpiry(TimerType, long rfqId)`, `newWithdrawAllQuotes(int dealerSessionId)`.

### QuoteEntryBuilder

```java
QuoteEntry entry = QuoteEntryBuilder.tradeable()
    .quoteId(9001L)
    .dealerSessionId(7)
    .bidPrice(10050_0000L)
    .askPrice(10055_0000L)
    .quantity(10_000_00L)
    .build();

QuoteEntry indicative = QuoteEntryBuilder.indicative()
    .quoteId(9002L)
    .dealerSessionId(8)
    .build();
```

### RfqProcessorFixture

Pre-wired `RfqProcessor` in a given state with collaborators set up via Mockito:

```java
RfqProcessorFixture fixture = RfqProcessorFixture.inState(RfqSessionState.QUOTES_PRESENTED)
    .withRfqId(1001L)
    .withRequesterId(5)
    .withInstrumentId(42)
    .withQuote(QuoteEntryBuilder.tradeable().quoteId(9001L).dealerSessionId(7).build())
    .withQuote(QuoteEntryBuilder.indicative().quoteId(9002L).dealerSessionId(8).build())
    .build();
// fixture.processor()        → RfqProcessor under test
// fixture.eventPublisher()   → Mockito mock RfqEventPublisher
// fixture.quoteCollector()   → actual QuoteCollector (pre-populated)
```

### RfqEngineFixture

Full `RfqEngine` wired with mock collaborators; timer thread replaced with a `ManualClock` that advances on demand:

```java
RfqEngineFixture engine = RfqEngineFixture.builder()
    .maxConcurrentRfqs(64)
    .executionMode(ExecutionMode.EXPLICIT)
    .quoteWindowStrategy(new TimerWindowStrategy(30_000))
    .quoteSelectionStrategy(new BestPriceStrategy())
    .build();
// engine.submitCommand(RfqCommand)  → synchronous dispatch (no consumer thread)
// engine.advanceClock(millis)       → fires expired timers
// engine.capturedEvents()           → List<RfqEvent> published so far
```

### ConfigFixtures

Static factory methods for `RfqProperties` test instances:

```java
RfqProperties explicitTimer()     // EXPLICIT + TIMER(30s)
RfqProperties autoBestTimer()     // AUTO_BEST + TIMER(30s)
RfqProperties autoBestW4()        // AUTO_BEST + FIRST_RESPONSE — invalid combo caught by validator
RfqProperties weighted(double pw, double sw)  // WEIGHTED strategy with given weights
```

---

## Unit Tests

### RfqProcessorPoolTest

| Method | AC | Assertion |
|--------|-----|-----------|
| `claim_returnsInstanceFromPool` | AC-RFQ-87 | Returned instance is non-null; pool size decrements |
| `claim_exhaustion_returnsNull` | AC-RFQ-87 | After claiming `maxConcurrentRfqs` times, next claim returns null without allocating |
| `release_returnsProcessorToPool` | — | Pool size increments after release |
| `release_callsReset` | — | `RfqProcessor.state()` is `CLOSED` after release; rfqId field is 0 |
| `release_rejectsUnresetProcessor` | — | Releasing a processor still in OPEN throws `IllegalStateException` |
| `topologyA_exhaustionFallback` | N-10 | In Topology A, exhaustion returns a new instance with WARN (not null) |

### RfqProcessorStateTransitionTest

These tests use `RfqProcessorFixture` with a manually-controlled `QuoteCollector` and a mock `RfqEventPublisher`. All state tests call the processor directly (no engine thread).

| Method | AC | Assertion |
|--------|-----|-----------|
| `newRfqCommand_transitionsToOpen` | AC-RFQ-02 | State == OPEN after `open()` |
| `openToQuotesPresented_onWindowClose_withTradeableQuotes` | AC-RFQ-06, QP-1 | State == QUOTES_PRESENTED; `QUOTES_PRESENTED` events published per quote in ranked order |
| `openToExpired_onWindowClose_zeroTradeableQuotes` | AC-RFQ-20 | State == EXPIRED; RFQ_EXPIRED event published; Text="No tradeable quotes received" |
| `openToExpired_eagerExpiry_allDealersTerminal` | RF-LC | State == EXPIRED immediately when all dealers PASSED/WITHDRAWN before timer; Text="All dealers have passed or withdrawn" |
| `openToCancelled_onQuoteCancel` | AC-RFQ-39 | State == CANCELLED; RFQ_CANCELLED published to requester and all active-quote dealers |
| `quotesPresented_hitLift_tradeable_transitions_to_executed` | AC-RFQ-33 | State == EXECUTED; TRADE_EXECUTED event to requester and winning dealer |
| `quotesPresented_hitLift_indicative_rejected` | AC-RFQ-24, QT-2 | State unchanged; QUOTE_REJECTED event; Text="Quote is indicative only" |
| `quotesPresented_hitLift_withdrawn_rejected` | AC-RFQ-34, TE-3 | State unchanged; QUOTE_REJECTED; Text="Quote no longer active" |
| `quotesPresented_counter_tradeable_transitions_to_negotiating` | AC-RFQ-43 | State == NEGOTIATING; COUNTER_RECEIVED event published to targeted dealer |
| `quotesPresented_counter_indicative_rejected` | — | QUOTE_REJECTED; Text="Cannot counter an indicative quote" |
| `quotesPresented_requesterPass_transitions_to_cancelled` | AC-RFQ-39 | State == CANCELLED |
| `negotiating_dealerUpdatesQuote_back_to_quotesPresented` | AC-RFQ-43 | State == QUOTES_PRESENTED; re-ranked quote set published |
| `negotiating_hitLift_otherDealer_transitions_to_executed` | AC-RFQ-51 | State == EXECUTED; trade with non-counter-target dealer |
| `negotiating_requesterCancel_transitions_to_cancelled` | AC-RFQ-52 | State == CANCELLED |
| `negotiating_windowTimer_transitions_to_expired` | AC-RFQ-55 | State == EXPIRED when window timer fires while NEGOTIATING |
| `negotiating_secondCounter_rejected` | AC-RFQ-44 | BusinessMessageReject; Text="Counter already outstanding" |
| `negotiating_counterOnIndicative_rejected` | — | QUOTE_REJECTED; Text="Cannot counter an indicative quote" |
| `open_hitLift_rejected_quotesNotPresented` | AC-RFQ-81, TE-10 | BusinessMessageReject; Text contains "Quotes have not been presented" |
| `open_counter_rejected_quotesNotPresented` | AC-RFQ-82, TE-10 | BusinessMessageReject; Text contains "Quotes have not been presented" |
| `quotesPresented_quoteSubmission_rejected_tooLateToEnter` | AC-RFQ-07, Q-S-1 | QUOTE_REJECTED; QuoteRejectReason=4 |
| `windowExpired_idempotent_whenNotOpen` | AC-RFQ-55 | No state change when WINDOW_EXPIRED arrives after already EXPIRED |
| `rfqAcceptanceAck_publishedOnOpen` | RF-LC | RFQ_ACCEPTED_ACK event published to requester on open; QuoteStatus=16 |
| `quotesPresented_cover_informational_noStateChange` | AC-RFQ-42, TE-7 | State remains QUOTES_PRESENTED; no error |
| `negotiating_cover_rejected` | — | BusinessMessageReject; Text="COVER not permitted while NEGOTIATING" |
| `negotiating_negTimerFires_withRemainingQuotes_back_to_quotesPresented` | AC-RFQ-45, AC-RFQ-54 | State == QUOTES_PRESENTED; countered dealer's quote reverts to ACTIVE_TRADEABLE |
| `negotiating_negTimerFires_zeroQuotes_transitions_to_expired` | AC-RFQ-54a | State == EXPIRED |
| `quotesPresented_selectionTimeout_transitions_to_expired` | AC-RFQ-57 | State == EXPIRED; RFQ_EXPIRED event |
| `selectionTimer_resets_on_reentry_from_negotiating` | AC-RFQ-58 | Selection timer restarted from scratch after returning to QUOTES_PRESENTED |
| `negotiationEnabled_false_counter_rejected` | — | BusinessMessageReject; Text="Negotiation is not enabled" |

### QuoteCollectorTest

| Method | AC | Assertion |
|--------|-----|-----------|
| `addQuote_tradeable_stateIsActiveTradeable` | AC-RFQ-06 | Quote state == ACTIVE_TRADEABLE |
| `addQuote_indicative_stateIsActiveIndicative` | QT-1 | Quote state == ACTIVE_INDICATIVE |
| `replaceQuote_whenUpdateAllowed_replacesEntry` | AC-RFQ-15, Q-S-2 | New price visible; old quoteId replaced |
| `replaceQuote_whenUpdateDisabled_rejects` | AC-RFQ-16, Q-S-2 | Returns rejection reason DUPLICATE_QUOTE |
| `passDealer_movesToPassed_cannotResubmit` | AC-RFQ-18, AC-RFQ-19, Q-S-4 | State == PASSED; subsequent addOrReplace returns ALREADY_PASSED |
| `withdrawDealer_movesToWithdrawn` | AC-RFQ-17, Q-S-3 | State == WITHDRAWN |
| `tradeableCount_onlyCountsActiveTradeable` | W-2 | Indicative quotes not counted |
| `snapshotActiveQuotes_excludesPassedWithdrawnExpired` | QP-1 | Only ACTIVE_TRADEABLE and ACTIVE_INDICATIVE in snapshot |
| `reset_clearsAllState` | — | tradeableCount==0; no active quotes after reset |
| `reset_onlyClearsUsedEntries_notAllSlots` | N-10 | Reset loop bounded by `count`, not array length |

### QuoteTypeEnforcerTest

| Method | AC | Assertion |
|--------|-----|-----------|
| `quotePresentWithType_tradeable_accepted` | AC-RFQ-21, QT-1 | Type preserved verbatim |
| `quotePresentWithType_indicative_accepted` | AC-RFQ-21 | Type preserved verbatim |
| `quoteAbsentType_requireSpec_true_rejected` | AC-RFQ-22, QT-1 | Returns rejection; Text="QuoteType required" |
| `quoteAbsentType_requireSpec_false_defaultTradeable` | AC-RFQ-23 | Type assigned TRADEABLE |
| `quoteAbsentType_requireSpec_false_defaultIndicative` | — | Type assigned INDICATIVE |
| `quoteInvalidTypeValue_rejected` | QT-1 | QuoteRejectReason=0; type not 0, 1, or 2 |
| `quoteType2_restrictedTradeable_treatedAsTradeable` | QT-1 | State == ACTIVE_TRADEABLE; type 2 fully supported |

### QuoteWindowManagerTest (strategy-agnostic)

| Method | AC | Assertion |
|--------|-----|-----------|
| `openWindow_armsTimerWithDeadline` | AC-RFQ-09 | `scheduleWindowExpiry` called with correct epoch ms |
| `openWindow_expireTimeOverride_cappedAtMax` | AC-RFQ-10, AC-RFQ-11 | Deadline == min(requesterExpiry, maxTimerSeconds from now) |
| `openWindow_expireTimeOverride_withinMax_used` | AC-RFQ-10 | Requester deadline used when within cap |
| `onQuoteReceived_delegatesToStrategy_returnsTrue_closesWindow` | W-2 | Window-close event submitted when strategy returns true |
| `onQuoteReceived_delegatesToStrategy_returnsFalse_windowStaysOpen` | W-1, W-3 | No window-close event when strategy returns false |
| `cancelWindowTimers_removesDeadlines_beforeSnapshot` | Q-S-6 | Per-quote timers cancelled before `snapshotActiveQuotes()` |

### BestPriceStrategyTest

| Method | AC | Assertion |
|--------|-----|-----------|
| `buyRfq_ranksByAskAscending` | AC-RFQ-30, QP-1 | Lowest ask price first |
| `sellRfq_ranksByBidDescending` | QP-1 | Highest bid price first |
| `tieBreak_bySubmissionTimeAscending` | QP-1 | Earlier quote wins on price tie |
| `indicativesAppendedAfterTradeables` | QP-1 | All ACTIVE_TRADEABLE precede all ACTIVE_INDICATIVE |
| `emptyTradeableSet_returnsEmptyList` | QP-1 | No NPE; empty result |

### WeightedStrategyTest

| Method | AC | Assertion |
|--------|-----|-----------|
| `normalizationComputedAtWindowClose` | QP-1 | Score stable after quote set snapshot; late updates have no effect |
| `buyRfq_lowerAskScoresHigher` | QP-1 | Price normalization inverted for BUY |
| `sellRfq_higherBidScoresHigher` | QP-1 | Price normalization not inverted for SELL |
| `singleQuote_scoreIs1_0` | — | No division-by-zero |
| `allSamePrice_priceScore_notNaN` | — | Degenerate normalization (range=0) returns defined score |

### PerQuoteExpiryMonitorTest

| Method | AC | Assertion |
|--------|-----|-----------|
| `validUntilBeforeWindowClose_firesQuoteExpiredSynthetic` | AC-RFQ-28, Q-S-6 | QUOTE_EXPIRED synthetic command published when validUntilTime passes |
| `validUntilEqualsWindowClose_timerCancelled_notFired` | Q-S-6 | No QUOTE_EXPIRED_EARLY event; window-close takes precedence |
| `cancelAllForRfq_removesAllTimersForRfqId` | Q-S-6 | After cancel, no expired events emitted for that rfqId |
| `reSubmittedQuote_replacesTimerEntry` | Q-S-6 | Old timer entry replaced; only new entry fires |

### PreTradeValidatorRfqRulesTest

| Method | AC | Assertion |
|--------|-----|-----------|
| `rf1_orderModeInstrument_quoteRequestRejected` | AC-RFQ-01, RF-1 | QuoteRequestReject; QuoteReqRejReason=1 |
| `rf1_rfqModeInstrument_quoteRequestAccepted` | — | No rejection |
| `rf1_bothModeInstrument_quoteRequestAccepted` | AC-RFQ-48 | No rejection |
| `rf2_dealerSendsQuoteRequest_rejected` | AC-RFQ-03, RF-2 | QuoteRequestReject; QuoteReqRejReason=5 |
| `rf2_requesterSendsQuote_rejected` | AC-RFQ-04, RF-2 | QuoteStatusReport; QuoteStatus=5 |
| `rf3_dealerNotInAllowlist_quoteRejected` | AC-RFQ-05, RF-3 | QuoteStatusReport; QuoteStatus=5; QuoteRejectReason=9 |
| `rf3_dealerInAllowlist_accepted` | — | No rejection |
| `rf3_noAllowlist_allDealersAccepted` | — | No rejection |
| `rf4_duplicateQuoteReqId_rejected` | RF-D-1 | QuoteRequestReject; QuoteReqRejReason=99; Text contains "Duplicate QuoteReqID" |
| `rf4_reusedIdAfterTerminalState_accepted` | RF-D-1 | No rejection when previous RFQ is terminal |
| `rf5_concurrentRfqLimitExceeded_rejected` | RF-D-2 | QuoteRequestReject; QuoteReqRejReason=99; Text contains "Concurrent RFQ limit exceeded" |
| `rf5_limitDisabled_zero_always_accepted` | RF-D-2 | No rejection when limit=0 |
| `rf6_notionalCapExceeded_rejected` | RF-N-1D | QuoteRequestReject |
| `rf6_notionalWithinCap_accepted` | — | No rejection |

### FIXTranslatorRfqTest

| Method | AC | Assertion |
|--------|-----|-----------|
| `quoteRequest_validFields_producesRfqCommand` | AC-RFQ-08, RF-FIX | commandType=QUOTE_REQUEST; rfqId, sessionId, instrumentId, side, quantity mapped |
| `quoteRequest_missingSymbol_rejected` | — | BusinessMessageReject or QuoteRequestReject |
| `quote_tradeable_producesRfqCommandQuote` | — | commandType=QUOTE; bidPrice, askPrice, quantity, quoteType, validUntilTime mapped |
| `quote_withQuoteStatus11_producesPassCommand` | Q-S-4 | commandType=QUOTE; pass flag set in command |
| `quoteCancel_producesWithdrawCommand` | Q-S-3 | commandType=QUOTE_CANCEL |
| `quoteResponse_hitLift_producesAcceptCommand` | TE-1 | commandType=QUOTE_RESPONSE; respType=HIT_LIFT |
| `quoteResponse_counter_producesCounterCommand` | NEG | commandType=QUOTE_RESPONSE; respType=COUNTER |
| `quoteResponse_pass_producesPassCommand` | AC-RFQ-39 | commandType=QUOTE_RESPONSE; respType=PASS |
| `quoteResponse_type3_expired_businessMessageReject` | AC-RFQ-70, TE-9 | BusinessMessageReject; Text contains "QuoteRespType=3 not supported" |
| `quoteResponse_type5_doneAway_businessMessageReject` | AC-RFQ-71, TE-9 | BusinessMessageReject |
| `quoteResponse_type7_end_businessMessageReject` | AC-RFQ-72, TE-9 | BusinessMessageReject; Text contains "QuoteRespType=7 not supported" |
| `quoteResponse_informationalCover_notForwarded` | TE-7 | No RfqCommand produced; no BusinessMessageReject |

### SessionHandlerRfqEventDrainTest

| Method | AC | Assertion |
|--------|-----|-----------|
| `dealerInvited_producesQuoteStatusReport_active` | RF-LC | FIX 35=AI; QuoteStatus=16; QuoteReqID (tag 131) echoed |
| `quoteAck_producesQuoteStatusReport_accepted` | AC-RFQ-06 | 35=AI; QuoteStatus=0 |
| `quoteRejected_producesQuoteStatusReport_rejected` | — | 35=AI; QuoteStatus=5 |
| `quoteExpiredEarly_producesQuoteStatusReport_expired` | AC-RFQ-28 | 35=AI; QuoteStatus=7 |
| `quotesPresented_producesOneReportPerQuote_inRankedOrder` | QP-2 | N QuoteStatusReports; QuoteReqID tag 131 present on each |
| `quotesPresented_includesValidUntilTime_whenDealerProvided` | QP-2 | tag 62 present when dealer provided it |
| `quotesPresented_omitsValidUntilTime_whenAbsent` | QP-2 | tag 62 absent |
| `tradeExecuted_requester_producesExecutionReport` | AC-RFQ-33 | 35=8; ExecType=F; requester sessionId targeted |
| `tradeExecuted_dealer_producesExecutionReport` | AC-RFQ-33 | 35=8; ExecType=F; winning dealer sessionId targeted |
| `nonWinnerNotify_doneAwayEnabled_producesQuoteResponse` | AC-RFQ-36, TE-5 | 35=AJ; QuoteRespType=5 DoneAway |
| `nonWinnerNotify_doneAwayDisabled_producesQuoteStatusExpired` | AC-RFQ-37 | 35=AI; QuoteStatus=7 |
| `rfqExpired_producesQuoteStatusReport` | AC-RFQ-20 | 35=AI to requester |
| `rfqCancelled_producesQuoteStatusReport_toAllParties` | AC-RFQ-39 | 35=AI to requester and each active-quote dealer |
| `rfqAcceptedAck_producesQuoteStatusReport_active` | RF-LC | 35=AI; QuoteStatus=16 to requester |
| `counterReceived_producesQuoteResponse_toDealer` | AC-RFQ-43 | 35=AJ; QuoteRespType=2 to targeted dealer |
| `quoteRequestReject_producesQuoteRequestReject` | AC-RFQ-87 | 35=AG to requester |

### MarketConfigValidatorRfqTest

| Method | AC | Assertion |
|--------|-----|-----------|
| `autoBest_plus_requesterClose_global_fatalError` | AC-RFQ-88 | Startup rejected; message contains "incompatible with quote-window-type=REQUESTER_CLOSE" |
| `autoBest_plus_requesterClose_perInstrument_fatalError` | AC-RFQ-88 | Startup rejected even when only one instrument has W-3 override |
| `autoBest_plus_allowNegotiation_fatalError` | AC-RFQ-88 | Startup rejected; "AUTO_BEST is incompatible with allow-negotiation=true" |
| `autoBest_plus_indicativeDefault_fatalError` | QT-1 | Startup rejected; message mentions "AUTO_BEST will never execute" |
| `weighted_missingPriceWeight_fatalError` | AC-RFQ-89 | Startup rejected; mentions "price-weight and size-weight are required" |
| `weighted_missingSizeWeight_fatalError` | AC-RFQ-89 | Startup rejected |
| `doneAwayFalse_multiDealer_warnOnly` | AC-RFQ-90 | No startup failure; WARN log message produced |
| `autoBest_dealerQuantity_warnOnly` | — | No startup failure; WARN log message produced |
| `selectionTimeout_lessThan_negotiationTimeout_warnOnly` | — | No startup failure; WARN emitted |
| `minDealerCount_exceeds_eligible_dealers_warnOnly` | W-2 | No startup failure; WARN emitted per affected instrument |
| `validConfig_explicitTimer_noErrors` | — | No errors or warnings |
| `allErrors_reportedTogether` | — | Both FATAL errors reported in single batch; not fail-fast |

---

## Integration Tests

### Test Setup

All integration tests use `RfqEngineFixture` wired in Topology A mode (`InProcessTransport`, no Chronicle Queue). The `ManualClock` controls timer advancement. A test-local `MpscArrayQueue` stands in for the real inbound transport; events are captured in a `CopyOnWriteArrayList<RfqEvent>` by the mock `RfqEventPublisher`.

No Spring context is started in integration tests. All wiring is manual Java construction. This satisfies N-06 (independently unit-testable layers).

### MultiDealerRfqExplicitModeIntegrationTest

AC coverage: AC-RFQ-02, AC-RFQ-06, AC-RFQ-09, AC-RFQ-25, AC-RFQ-31, AC-RFQ-33, AC-RFQ-36, success criterion SC-15.

**`fullWorkflow_timerWindow_bestPrice_anonymous`**

Scenario: requester opens RFQ; 2 dealers submit tradeable quotes; timer fires; QUOTES_PRESENTED with anonymous ids; requester hits best quote; EXECUTED; non-winner notified.

Steps and assertions:
1. Submit `RfqCommand(QUOTE_REQUEST, rfqId=1001, instrumentId=1, side=BUY, qty=100)`
   - Assert: state == OPEN; RFQ_ACCEPTED_ACK event to requester (QuoteStatus=16); DEALER_INVITED event × 2
2. Submit `RfqCommand(QUOTE, rfqId=1001, dealerSession=7, askPrice=10050, qty=100, quoteType=TRADEABLE)`
   - Assert: QUOTE_ACK event to dealer 7
3. Submit `RfqCommand(QUOTE, rfqId=1001, dealerSession=8, askPrice=10045, qty=100, quoteType=TRADEABLE)`
   - Assert: QUOTE_ACK event to dealer 8
4. Advance clock past window close
   - Assert: state == QUOTES_PRESENTED; QUOTES_PRESENTED events × 2 to requester; lower ask (10045) ranked first; no event names the other side (`counterpartyId` 0, the default ANONYMOUS model)
5. Submit `RfqCommand(QUOTE_RESPONSE, rfqId=1001, quoteId=<best quote id>, respType=HIT_LIFT)`
   - Assert: state == EXECUTED; TRADE_EXECUTED events to requester and dealer 8; NON_WINNER_NOTIFY to dealer 7; processor returned to pool (rfqId entry removed from RfqRegistry)

**`eagerExpired_allDealersPassed`**

Scenario: both dealers pass before timer; RFQ expires immediately.

Steps: submit 2 PASS commands; assert state == EXPIRED without clock advance; Text="All dealers have passed or withdrawn".

### RfqNegotiationRoundTripIntegrationTest

AC coverage: AC-RFQ-43, AC-RFQ-44, AC-RFQ-45, AC-RFQ-51.

**`counter_dealerUpdatesQuote_hitLift_executed`**

Steps:
1. Open RFQ; dealer 7 submits tradeable quote (askPrice=10050)
2. Clock advance → QUOTES_PRESENTED; requester receives quote
3. COUNTER: state == NEGOTIATING; COUNTER_RECEIVED to dealer 7
4. Dealer 7 resubmits (askPrice=10040): state == QUOTES_PRESENTED; re-ranked quote set published
5. HIT_LIFT on updated quote: state == EXECUTED

**`counter_negTimerFires_quotesRemain_back_to_quotesPresented`**

Steps 1–3 same as above; advance neg timer; assert state == QUOTES_PRESENTED; dealer 7 quote reverts to ACTIVE_TRADEABLE.

**`negotiating_hitLift_otherDealer`** (AC-RFQ-51)

Steps: open; 2 tradeable quotes; QUOTES_PRESENTED; COUNTER on dealer 7; while NEGOTIATING, HIT_LIFT on dealer 8's quote; EXECUTED against dealer 8 immediately.

### RfqIsolationFromClobIntegrationTest

AC coverage: AC-RFQ-48, RF-TM, SC-17.

**`rfqFill_doesNotAffectOrderBook`**

Uses a mock `MatchingEngine` spy that records all calls. Submits and executes an RFQ for an instrument in BOTH mode. Asserts the spy receives zero calls — no interaction with the CLOB engine.

**`clobFill_doesNotAffectOpenRfqSession`**

Opens an RFQ for instrument in BOTH mode. Submits a synthetic `MatchingEvent(FILL)` for the same instrument to `BookChangeConsumer.drainFillEvents()`. Asserts the RFQ registry still shows the RFQ as OPEN with all quotes intact.

**`lastTradePrice_rfqFill_updatesRfqSlotOnly`**

After RFQ EXECUTED event, asserts `LastTradePriceCache.rfqLastPx` is updated and `LastTradePriceCache.clobLastPx` is unchanged.

### DealerCancelOnDisconnectIntegrationTest

AC coverage: AC-RFQ-60 through AC-RFQ-68, DC-2, DC-3.

**`dealerDisconnect_withdrawsAllQuotes_affectedRfqsExpire`**

Steps:
1. Open 2 RFQs (rfqId=1001, 1002); dealer 7 has an ACTIVE_TRADEABLE quote in both
2. Simulate dealer 7 logout: `WITHDRAW_ALL_QUOTES` command for sessionId=7
3. Assert: dealer 7 quote WITHDRAWN in both processors
4. RFQ 1001 has no remaining tradeable quotes → EXPIRED
5. RFQ 1002 has dealer 8's quote remaining → state unchanged (still OPEN or QUOTES_PRESENTED)
6. PendingWithdrawAllRegistry entry cleared after all quotes resolved

**`pendingWithdrawAll_gatesLogon`**

Step 1: dealer logout → PendingWithdrawAllRegistry.register(7)
Step 2: dealer 7 attempts Logon → rejected
Step 3: WITHDRAW_ALL_QUOTES processed → registry cleared
Step 4: dealer 7 attempts Logon → accepted

---

## Performance Tests (JMH)

All benchmarks run in `market-rfq` module after `mvn package`. Execute with:

```bash
java -jar market-rfq/target/benchmarks.jar -f 1 -wi 5 -i 10
```

### RfqEngineNewRfqBenchmark

**Measurement:** throughput of `NEW_RFQ` commands including pool claim + state initialization.

```java
// State: pre-populated RfqEngine with pool of 1024 RfqProcessors; each iteration sends
// one QUOTE_REQUEST followed by one QUOTE_CANCEL (immediately returns processor to pool)
@Benchmark
@BenchmarkMode(Mode.Throughput)
public void newRfqAndCancel(BenchmarkState state) {
    state.engine.submitCommand(state.quoteRequestCmd);
    state.engine.submitCommand(state.quoteCancelCmd);
}
```

Target: no heap allocation per iteration (verified with `-prof gc`); throughput >= 200,000 operations/second on a single-threaded scenario (pool claim is O(1) array pop).

### QuoteCollectorBenchmark

**Measurement:** throughput of `addOrReplace()` for a 3-dealer scenario.

```java
@Benchmark
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public void addThreeQuotes(BenchmarkState state) {
    state.collector.addOrReplace(state.q1);
    state.collector.addOrReplace(state.q2);
    state.collector.addOrReplace(state.q3);
    state.collector.reset();
}
```

Target: average time < 500 ns for 3 dealers; zero allocation.

### RfqEngineEndToEndBenchmark

**Measurement:** end-to-end processing latency for a complete single-dealer RFQ: NEW_RFQ → QUOTE → WINDOW_EXPIRED → HIT_LIFT.

```java
@Benchmark
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public RfqEvent endToEnd(BenchmarkState state) {
    state.engine.submitCommand(state.newRfqCmd);
    state.engine.submitCommand(state.quoteCmd);
    state.engine.submitCommand(state.windowExpiredCmd);
    return state.engine.submitCommand(state.hitLiftCmd);  // returns TRADE_EXECUTED event
}
```

Target: average end-to-end processing time < 10 µs per complete RFQ (4 commands); latency measured excludes transport and FIX parsing (engine-only path).

### Allocation Verification

All three benchmarks must show `gc.alloc.rate.norm == 0` (zero bytes allocated per operation) when run with `-prof gc` in Topology B/C mode. Topology A relaxation (N-10) permits pool-exhaustion allocations; the benchmark runs in Topology B/C mode with a pre-sized pool large enough that exhaustion never occurs during the measurement interval.

---

## Acceptance Criteria Coverage

| AC | Description | Test Class | Test Method |
|----|-------------|-----------|-------------|
| AC-RFQ-01 | RF-1 trading mode | `PreTradeValidatorRfqRulesTest` | `rf1_orderModeInstrument_quoteRequestRejected` |
| AC-RFQ-02 | RFQ enters OPEN | `RfqProcessorStateTransitionTest` | `newRfqCommand_transitionsToOpen` |
| AC-RFQ-03 | RF-PR dealer cannot request | `PreTradeValidatorRfqRulesTest` | `rf2_dealerSendsQuoteRequest_rejected` |
| AC-RFQ-04 | RF-PR requester cannot quote | `PreTradeValidatorRfqRulesTest` | `rf2_requesterSendsQuote_rejected` |
| AC-RFQ-05 | RF-3 allowlist | `PreTradeValidatorRfqRulesTest` | `rf3_dealerNotInAllowlist_quoteRejected` |
| AC-RFQ-06 | Q-S-1 quote accepted | `RfqProcessorStateTransitionTest`, `QuoteCollectorTest` | `openToQuotesPresented_onWindowClose_withTradeableQuotes`, `addQuote_tradeable_stateIsActiveTradeable` |
| AC-RFQ-07 | Q-S-1 too late | `RfqProcessorStateTransitionTest` | `quotesPresented_quoteSubmission_rejected_tooLateToEnter` |
| AC-RFQ-08 | RF-FIX dual ports | `FIXTranslatorRfqTest` | `quoteRequest_validFields_producesRfqCommand` |
| AC-RFQ-09 | W-1 timer | `QuoteWindowManagerTest`, `TimerWindowStrategyTest` | `openWindow_armsTimerWithDeadline` |
| AC-RFQ-10 | W-1 ExpireTime override | `QuoteWindowManagerTest` | `openWindow_expireTimeOverride_withinMax_used` |
| AC-RFQ-11 | W-1 ExpireTime cap | `QuoteWindowManagerTest` | `openWindow_expireTimeOverride_cappedAtMax` |
| AC-RFQ-12 | W-2 min-dealer | `MinDealerWindowStrategyTest` | multiple |
| AC-RFQ-13 | W-3 requester-controlled | `RequesterControlledStrategyTest`, `RfqProcessorStateTransitionTest` | multiple |
| AC-RFQ-14 | W-4 first-response | `FirstResponseStrategyTest` | multiple |
| AC-RFQ-15 | Q-S-2 update allowed | `QuoteCollectorTest` | `replaceQuote_whenUpdateAllowed_replacesEntry` |
| AC-RFQ-16 | Q-S-2 update disallowed | `QuoteCollectorTest` | `replaceQuote_whenUpdateDisabled_rejects` |
| AC-RFQ-17 | Q-S-3 withdrawal | `QuoteCollectorTest` | `withdrawDealer_movesToWithdrawn` |
| AC-RFQ-18 | Q-S-4 dealer pass | `QuoteCollectorTest` | `passDealer_movesToPassed_cannotResubmit` |
| AC-RFQ-19 | Q-S-4 cannot resubmit after pass | `QuoteCollectorTest` | `passDealer_movesToPassed_cannotResubmit` |
| AC-RFQ-20 | QT-2 zero tradeable at close | `RfqProcessorStateTransitionTest` | `openToExpired_onWindowClose_zeroTradeableQuotes` |
| AC-RFQ-21 | QT-1 explicit QuoteType accepted | `QuoteTypeEnforcerTest` | `quotePresentWithType_tradeable_accepted` |
| AC-RFQ-22 | QT-1 absent type + require=true rejected | `QuoteTypeEnforcerTest` | `quoteAbsentType_requireSpec_true_rejected` |
| AC-RFQ-23 | QT-1 absent type + require=false uses default | `QuoteTypeEnforcerTest` | `quoteAbsentType_requireSpec_false_defaultTradeable` |
| AC-RFQ-24 | QT-2 HIT_LIFT on indicative rejected | `RfqProcessorStateTransitionTest` | `quotesPresented_hitLift_indicative_rejected` |
| AC-RFQ-25 | QP-1 ranking | `BestPriceStrategyTest`, `QuoteSelectorTest` | multiple |
| AC-RFQ-26 | Q-S-6 ValidUntilTime validation | `RfqProcessorStateTransitionTest` | (quote submission with future validUntilTime > windowClose rejected) |
| AC-RFQ-27 | Q-S-6 accepted when <= windowClose | `PerQuoteExpiryMonitorTest` | `validUntilBeforeWindowClose_firesQuoteExpiredSynthetic` |
| AC-RFQ-28 | Q-S-6 per-quote expiry fires | `PerQuoteExpiryMonitorTest` | `validUntilBeforeWindowClose_firesQuoteExpiredSynthetic` |
| AC-RFQ-29 | Q-S-6 validUntilTime == windowClose uses window-close precedence | `PerQuoteExpiryMonitorTest` | `validUntilEqualsWindowClose_timerCancelled_notFired` |
| AC-RFQ-30 | QP-1 BEST_PRICE | `BestPriceStrategyTest` | `buyRfq_ranksByAskAscending`, `sellRfq_ranksByBidDescending` |
| AC-RFQ-31 | QP-2 ANONYMOUS | `RfqEngineDisclosureTest`, `RfqDisclosureSystemTest` | `anonymousNamesNoOneOnAnyEvent`, `anonymousNamesNoOneOnAnyMessage` |
| AC-RFQ-32 | QP-2 POST_TRADE | `RfqEngineDisclosureTest`, `ArtioRfqResponsePollerPartiesTest`, `RfqDisclosureSystemTest` | `postTradeNamesNoOneWhileQuotingAndEachSideOnTheFill`, `theFillsNameTheDealerToTheRequesterAndTheRequesterToTheDealerAsContraFirm`, `postTradeNamesEachSideOnlyOnTheFills` |
| AC-RFQ-33 | TE-1 HIT_LIFT → ExecutionReport | `RfqProcessorStateTransitionTest`, `SessionHandlerRfqEventDrainTest` | `quotesPresented_hitLift_tradeable_transitions_to_executed`, `tradeExecuted_requester_producesExecutionReport` |
| AC-RFQ-34 | TE-3 withdrawn quote | `RfqProcessorStateTransitionTest` | `quotesPresented_hitLift_withdrawn_rejected` |
| AC-RFQ-35 | TE-2 AUTO_BEST | `RfqEngineAutoExecuteTest` | multiple |
| AC-RFQ-36 | TE-5 done-away notification | `SessionHandlerRfqEventDrainTest` | `nonWinnerNotify_doneAwayEnabled_producesQuoteResponse` |
| AC-RFQ-37 | TE-5 done-away disabled → Expired | `SessionHandlerRfqEventDrainTest` | `nonWinnerNotify_doneAwayDisabled_producesQuoteStatusExpired` |
| AC-RFQ-38 | TE-5 non-winner list | `RfqProcessorStateTransitionTest` | (all non-winner dealers notified) |
| AC-RFQ-39 | TE-6 requester PASS | `RfqProcessorStateTransitionTest` | `quotesPresented_requesterPass_transitions_to_cancelled` |
| AC-RFQ-40 | TE-6 QuoteCancel | `RfqProcessorStateTransitionTest` | `openToCancelled_onQuoteCancel` |
| AC-RFQ-41 | TE-6 PASS while NEGOTIATING | `RfqProcessorStateTransitionTest` | `negotiating_requesterCancel_transitions_to_cancelled` |
| AC-RFQ-42 | TE-7 COVER informational | `RfqProcessorStateTransitionTest` | `quotesPresented_cover_informational_noStateChange` |
| AC-RFQ-43 | NEG negotiation, COUNTER | `RfqProcessorStateTransitionTest`, `RfqNegotiationRoundTripIntegrationTest` | multiple |
| AC-RFQ-44 | NEG second counter rejected | `RfqProcessorStateTransitionTest` | `negotiating_secondCounter_rejected` |
| AC-RFQ-45 | NEG negotiation timer | `NegotiationTimeoutMonitorTest` | multiple |
| AC-RFQ-46 | MD-1 trade print | `RfqTradeReporterTest` | (FillEvent source=RFQ published) |
| AC-RFQ-47 | MD-3 last price RFQ slot | `RfqIsolationFromClobIntegrationTest` | `lastTradePrice_rfqFill_updatesRfqSlotOnly` |
| AC-RFQ-48 | RF-TM BOTH mode isolation | `RfqIsolationFromClobIntegrationTest` | `rfqFill_doesNotAffectOrderBook` |
| AC-RFQ-49 | QP-3 requester selects any tradeable | (covered by HIT_LIFT on non-best quote test) | `quotesPresented_hitLift_tradeable_transitions_to_executed` (using non-best quoteId) |
| AC-RFQ-50 | W-4 + dealer pass → EXPIRED | `FirstResponseStrategyTest` | `w4_dealerPass_triggersEagerExpired` |
| AC-RFQ-51 | NEG → EXECUTED via other dealer | `RfqNegotiationRoundTripIntegrationTest` | `negotiating_hitLift_otherDealer` |
| AC-RFQ-52 | NEG → CANCELLED via QuoteCancel | `RfqProcessorStateTransitionTest` | `negotiating_requesterCancel_transitions_to_cancelled` |
| AC-RFQ-53 | NEG → CANCELLED via PASS | `RfqProcessorStateTransitionTest` | `negotiating_requesterCancel_transitions_to_cancelled` |
| AC-RFQ-54 | NEG timer, quotes remain | `RfqNegotiationRoundTripIntegrationTest` | `counter_negTimerFires_quotesRemain_back_to_quotesPresented` |
| AC-RFQ-54a | NEG timer, 0 quotes | `RfqProcessorStateTransitionTest` | `negotiating_negTimerFires_zeroQuotes_transitions_to_expired` |
| AC-RFQ-55 | Window timer backstop during NEG | `RfqProcessorStateTransitionTest` | `negotiating_windowTimer_transitions_to_expired` |
| AC-RFQ-56 | Dealer responds to stale counter | `RfqProcessorStateTransitionTest` | (quote submission after terminal state ignored) |
| AC-RFQ-57 | TE-8 selection timeout fires → EXPIRED | `RfqProcessorStateTransitionTest` | `quotesPresented_selectionTimeout_transitions_to_expired` |
| AC-RFQ-58 | TE-8 selection timer resets on NEGOTIATING re-entry | `RfqProcessorStateTransitionTest` | `selectionTimer_resets_on_reentry_from_negotiating` |
| AC-RFQ-59 | DC-1 requester disconnect | `DealerCancelOnDisconnectIntegrationTest` | (requester logout → CANCEL_RFQ) |
| AC-RFQ-60–68 | DC-2, DC-3 dealer CoD | `DealerCancelOnDisconnectIntegrationTest` | multiple |
| AC-RFQ-69 | Sequential processing | `RfqEngineCommandDispatchTest` | (single-thread assertion; no concurrent modification) |
| AC-RFQ-70 | TE-9 QuoteRespType=3 | `FIXTranslatorRfqTest` | `quoteResponse_type3_expired_businessMessageReject` |
| AC-RFQ-71 | TE-9 QuoteRespType=5 | `FIXTranslatorRfqTest` | `quoteResponse_type5_doneAway_businessMessageReject` |
| AC-RFQ-72 | TE-9 QuoteRespType=7 | `FIXTranslatorRfqTest` | `quoteResponse_type7_end_businessMessageReject` |
| AC-RFQ-73 | NEG second COUNTER different dealer | `RfqProcessorStateTransitionTest` | `negotiating_secondCounter_rejected` |
| AC-RFQ-74–80 | TE-4 quantity matching policies | `RfqProcessorStateTransitionTest` | (separate sub-test group for EXACT, DEALER_QUANTITY, MINIMUM) |
| AC-RFQ-81 | TE-10 premature HIT_LIFT in OPEN | `RfqProcessorStateTransitionTest` | `open_hitLift_rejected_quotesNotPresented` |
| AC-RFQ-82 | TE-10 premature COUNTER in OPEN | `RfqProcessorStateTransitionTest` | `open_counter_rejected_quotesNotPresented` |
| AC-RFQ-83 | TE-10 HIT_LIFT in OPEN (W-1) | `RfqProcessorStateTransitionTest` | (covered by AC-RFQ-81) |
| AC-RFQ-84 | TE-10 HIT_LIFT in OPEN (W-2/W-4) | `RfqProcessorStateTransitionTest` | (same test parameterized for each strategy) |
| AC-RFQ-85 | Q-S-1 quote in QUOTES_PRESENTED | `RfqProcessorStateTransitionTest` | `quotesPresented_quoteSubmission_rejected_tooLateToEnter` |
| AC-RFQ-86 | Q-S-1 update in QUOTES_PRESENTED | `RfqProcessorStateTransitionTest` | (same test; update also rejected after window close) |
| AC-RFQ-87 | Pool exhaustion message | `RfqProcessorPoolTest`, `RfqEngineNewRfqTest` | `claim_exhaustion_returnsNull`, (engine rejects with QuoteRequestReject) |
| AC-RFQ-88 | AUTO_BEST + W-3 FATAL | `MarketConfigValidatorRfqTest` | `autoBest_plus_requesterClose_global_fatalError` |
| AC-RFQ-89 | WEIGHTED missing weights FATAL | `MarketConfigValidatorRfqTest` | `weighted_missingPriceWeight_fatalError` |
| AC-RFQ-90 | done-away=false + multi-dealer WARN | `MarketConfigValidatorRfqTest` | `doneAwayFalse_multiDealer_warnOnly` |

---

## Test Configuration

### Maven Surefire Configuration

Unit tests (all classes not matching `*IntegrationTest`) run in the standard Surefire phase. Integration tests run in the `failsafe` phase via the `maven-failsafe-plugin` (or a custom `test` profile with `groups = "integration"`). JMH benchmarks are excluded from CI unless explicitly triggered.

```xml
<!-- market-rfq/pom.xml (test dependencies) -->
<dependency>
    <groupId>org.junit.jupiter</groupId>
    <artifactId>junit-jupiter</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.assertj</groupId>
    <artifactId>assertj-core</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.mockito</groupId>
    <artifactId>mockito-core</artifactId>
    <scope>test</scope>
</dependency>
```

JUnit 5 tags used:

| Tag | Applied To |
|-----|-----------|
| `unit` | All unit tests |
| `integration` | All integration tests |
| `benchmark` | JMH benchmark wrappers |
| `state-machine` | `RfqProcessorStateTransitionTest` methods (useful for regression focus) |
| `config-validation` | `MarketConfigValidatorRfqTest` methods |

### ManualClock

A test-only injectable clock used by `QuoteWindowManager`, `PerQuoteExpiryMonitor`, `SelectionTimeoutMonitor`, and `NegotiationTimeoutMonitor`. Implements a common `RfqClock` interface that returns `currentTimeMillis()`. In tests, `ManualClock.advanceMillis(long)` moves the clock forward deterministically.

The real implementation calls `System.currentTimeMillis()` directly (per framework-patterns.md §3: quote window granularity is seconds, not nanoseconds).

```java
// Test-only
class ManualClock implements RfqClock {
    private long nowMs;
    public long currentTimeMillis() { return nowMs; }
    public void advanceMillis(long delta) { nowMs += delta; }
}
```

### Allocation Checking

For tests that verify N-10 (allocation-free hot path), use a simple allocation probe:

```java
// Wrap assertion with ThreadMXBean or a custom AllocationTracker
// that samples before and after the operation under test
AllocationTracker.assertZeroAllocations(() -> {
    engine.submitCommand(quoteRequestCmd);
    engine.submitCommand(quoteCancelCmd);
});
```

An alternative is to use JMH with `-prof gc` in the benchmarks (the definitive allocation check). Unit-level allocation tests are best-effort; benchmark tests are authoritative.

---

## Gaps and Risks

### Gap 1 — QuoteReqID Echoing Across All Outbound Messages

Rule RF-LC requires `QuoteReqID` (tag 131) to be echoed in every `QuoteStatusReport`. The `RfqProcessor` stores `rfqReqId` on open. Tests verify this field is present in `DEALER_INVITED`, `QUOTE_ACK`, `QUOTES_PRESENTED`, `RFQ_EXPIRED`, `RFQ_CANCELLED`, and `RFQ_ACCEPTED_ACK` events. If `SessionHandler` omits tag 131 from any FIX message type, FIX 4.4 compliance breaks and some clients may not correlate responses correctly. A dedicated test in `SessionHandlerRfqEventDrainTest` checks tag 131 presence for every eventType.

### Gap 2 — W-4 + AUTO_BEST Atomic Step

The design specifies that W-4 + AUTO_BEST processes window-close and auto-execution in a single atomic step with no synthetic `TIMER_EXPIRY` command. This path is not exercised by any timer-driven test. `FirstResponseStrategyTest` must include a case that verifies no `TIMER_EXPIRY` command is submitted to the publisher when this path fires. If a `TIMER_EXPIRY` is emitted in error, Topology B/C standby replay would attempt to re-execute the trade.

### Gap 3 — Standby Timer Flush Idempotency

`RfqTimerStateTrackerTest` covers the flush protocol but the idempotency guarantee (duplicate synthetic command rejected by state machine) is tested only at the unit level. The integration test for `onWindowExpired` idempotency should include a scenario where the WINDOW_EXPIRED command arrives twice (simulating a primary crash after submitting but before the standby processed it). The `RfqProcessorStateTransitionTest.windowExpired_idempotent_whenNotOpen` covers this at the unit level; no integration test covers it yet. This is a risk for Topology B/C correctness.

### Gap 4 — TE-4 Quantity Matching Policies (AC-RFQ-74..80)

Seven ACs cover quantity matching (EXACT, DEALER_QUANTITY, MINIMUM). The test inventory marks these as a sub-test group in `RfqProcessorStateTransitionTest`, but the specific failure messages (e.g., "Quoted quantity must match requested quantity" for EXACT violation) are not individually enumerated. These should be expanded into explicit test methods before implementation. Risk: underspecified edge cases around AUTO_BEST + MINIMUM quantity capping.

### Gap 5 — ValidUntilTime Serialization Precision

`FIXTranslatorRfqTest` tests that `ValidUntilTime` (tag 62) is parsed to epoch ms. FIX 4.4 `UTCTimestamp` format has second precision; millisecond precision is a FIX 5.0 extension. The test must verify that the translator rounds to the nearest second boundary and does not leave sub-second jitter that could cause `dealerValidUntilTime <= windowCloseTime` comparisons to flip across runs. This edge case affects AC-RFQ-29 and Q-S-6 behaviour.

### Gap 6 — No Spring Context Integration Test

There is no `@SpringBootTest` covering `market-app` RFQ wiring. The config validation tests exercise `MarketConfigValidator` in isolation. An application context smoke test that starts Topology A with RFQ enabled and asserts `RecoveryHealthIndicator` reaches UP would catch wiring errors not visible to unit tests. This is a known gap; it is deferred to a separate market-app integration test suite.

### Gap 7 — RfqRegistry Secondary Index Under Concurrent RFQ Limit

RF-D-2 enforcement relies on the `(requesterSessionId << 32 | instrumentId) → rfqId[]` secondary index in `RfqRegistry`. Tests in `RfqRegistryTest` cover insertion and removal. However, the boundary condition — exactly at the configured limit — and the behavior when `max-concurrent-rfqs-per-requester-instrument=0` (disabled) are not explicitly enumerated. These should be added to `PreTradeValidatorRfqRulesTest` as `rf5_atLimit_lastEntryAccepted` and `rf5_limitDisabled_zero_always_accepted`.
