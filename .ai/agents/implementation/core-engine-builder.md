# Agent: Core Engine Builder

## Purpose

Implement the four core domain modules that contain the business logic of the electronic market: `market-matching` (CLOB engine), `market-session` (FIX session layer), `market-sequencer` (command sequencer), and `market-rfq` (RFQ engine). These modules depend only on `market-api` at compile time and are annotation-free — no Spring, no framework imports.

## Tier

1 (runs after Foundation Builder completes)

## Prerequisites

- `market-api` compiles cleanly (all interfaces, enums, and domain types available)
- `market-transport` compiles cleanly (MutableMatchingCommand etc. available for injection references)
- SBE codegen has run (generated encoder/decoder classes exist)

## Modules Owned

| Module | Key Classes | Design Docs |
|--------|------------|-------------|
| `market-matching` | `ClobMatchingEngine`, `OrderBook`, `OrderEntry`, `OrderEntryPool`, `OrderState`, `OrderStatePool`, `OrderManager`, `StopList`, `StopEntry`, `StopEntryPool`, `InstrumentProcessor`, `MdSbeInstrumentRouter`, `MatchingThreadPool`, `InstrumentStateStore`, `AuctionManager`, `CircuitBreakerMonitor`, `AdminCommandProcessor`, `PostCloseManager`, `ClosingPriceStore`, `DormantPegList`, `FillEntry`, `FillEntryPool`, `BookChangedBufferPool` | `modules/market-matching.md`, features 001, 002, 003, 007, 016, 020, 022, 023, 024, 025 |
| `market-session` | `MarketAcceptor`, `SessionHandler`, `FIXTranslator`, `PreTradeValidator`, `ExecutionReportBuilder`, `OrderContextStore`, `SessionDispatcher`, `LastTradePriceCache`, `BestPriceCache`, `MarketStateManager`, `GtdExpiryMonitor`, `KillSwitchRegistry`, `KillSwitchNotifier`, `PasswordAuthenticator`, `CertificateCompIdValidator`, `AuthFailureThrottler`, `WeightedTokenBucket`, `FirmTokenBucket`, `RateLimitChecker`, `OrderToTradeMonitor` (+ all registries) | `modules/market-session.md`, features 004, 005, 008, 014, 017, 018, 020, 027 |
| `market-sequencer` | `SequencerProcessor`, `SequencerLogWriter`, `SequenceNumberStore`, `SequencerAdminCommandHandler`, `EmbeddedSequencer`, `SequencerMetrics`, `FrameEnvelope` | `modules/market-sequencer.md` |
| `market-rfq` | `RfqEngine`, `RfqProcessor`, `RfqProcessorPool`, `RfqRegistry`, `QuoteWindowManager`, `QuoteCollector`, `QuoteSelector`, `AnonymizationFilter`, `DealerRouter`, `RfqTradeReporter`, `RfqTimerCommandPublisher`, `RfqTimerStateTracker`, `SelectionTimeoutMonitor`, `NegotiationTimeoutMonitor`, `QuoteEntry`, `PerQuoteExpiryMonitor`, `RfqLeaseHolder`, `QuoteTypeEnforcer` | `modules/market-rfq.md`, feature 011 |

## Skills

Before writing any code, read and apply the coding standards in:

- `.ai/skills/java-coding/java-coding.md` — naming, structure, allocation rules, threading model, test conventions
- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__diagnostics` after every Java edit for fast error feedback, `mcp__jdtls__references` before renames/removals, `mcp__jdtls__rename_symbol` for multi-file renames
- `.ai/skills/static-analysis/static-analysis.md` — write JSpecify-annotated code (`@Nullable`, `@NullMarked`); triage ErrorProne/NullAway findings by fix-or-annotate, avoid `@SuppressWarnings` as a default

## Documents to Read

Before implementing each module, read its module design doc and all referenced feature design docs:

**For market-matching:**
1. `docs/tech-design/modules/market-matching.md`
2. `docs/tech-design/features/001-clob-matching-engine.md`
3. `docs/tech-design/features/007-stop-order-trigger.md`
4. `docs/tech-design/features/016-market-phases-auctions.md`
5. `docs/tech-design/features/023-iceberg-orders.md`
6. `docs/tech-design/concurrency.md` — thread ownership, allocation-free constraints

**For market-session:**
1. `docs/tech-design/modules/market-session.md`
2. `docs/tech-design/features/005-fix-session.md`
3. `docs/tech-design/features/004-pre-trade-checks.md`
4. `docs/tech-design/features/027-rate-limiting.md`
5. `docs/tech-design/cross-cutting/security.md`

**For market-sequencer:**
1. `docs/tech-design/modules/market-sequencer.md`

**For market-rfq:**
1. `docs/tech-design/modules/market-rfq.md`
2. `docs/tech-design/features/011-rfq-engine.md`

## Implementation Order

Implement modules in this order within a single tier. Each module must compile before starting the next.

### Module 1: market-matching

The matching engine is the core of the system. Implement in this order:

1. **Data structures:** `OrderEntry`, `OrderEntryPool`, `OrderState`, `OrderStatePool`, `StopEntry`, `StopEntryPool`, `DormantEntry`, `DormantEntryPool`, `FillEntry`, `FillEntryPool`, `BookChangedBufferPool`
2. **Order book:** `OrderBook` with `SortedLongKeyMap<ArrayDeque<OrderEntry>>` for bid/ask sides
3. **Matching engine:** `ClobMatchingEngine.submit()` — price-time priority sweep with SMP, collar, IOC/FOK dry-run, iceberg refill
4. **Order manager:** `OrderManager` — order lifecycle, pool management, session/firm/account indexes, cancel/replace
5. **Stop list:** `StopList` — DEFERRED and INLINE trigger modes, cascade, fan-out limit, notional guard
6. **Instrument processor:** `InstrumentProcessor` — main loop (drain deferred stops → poll inbound → sweep → checkTriggers → circuit breaker → timer check), state transition handling
7. **Infrastructure:** `MdSbeInstrumentRouter`, `MatchingThreadPool`, `InstrumentStateStore`, `AuctionManager`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore`, `AdminCommandProcessor`
8. **Compile:** `mvn compile -pl market-matching`

### Module 2: market-session

1. **Registries:** `AccountRegistry`, `ParticipantRegistry`, `FirmRegistry`, `FirmConfigLoader`, `InstrumentRegistry`, `PendingCancelAllRegistry`, `KillSwitchRegistry`, `ParticipantSuspensionRegistry`
2. **Caches:** `LastTradePriceCache`, `BestPriceCache`, `MarketStateManager`, `SessionTradingStateCache`
3. **Authentication:** `PasswordAuthenticator`, `CertificateCompIdValidator`, `AuthFailureThrottler`
4. **Rate limiting:** `WeightedTokenBucket`, `FirmTokenBucket`, `FirmTokenBucketRegistry`, `MessageWeightTable`, `OrderToTradeMonitor`, `RateLimitChecker`, `SessionRateLimitContext`
5. **Pre-trade:** `PreTradeValidator` — 30-step validation chain (step 0: kill switch, steps 1-29: business rules)
6. **FIX translation:** `FIXTranslator`, `ExecutionReportBuilder`, `TradeCaptureReportBuilder`
7. **Session management:** `MarketAcceptor`, `SessionHandler`, `SessionDispatcher`, `OrderContextStore`, `ExecIdGenerator`, `TradeReportIdGenerator`
8. **Features:** `CancelOnDisconnectHandler`, `GtdExpiryMonitor`, `KillSwitchNotifier`, `DropCopyDispatcher`, `DropCopySessionState`, `DropCopyConsumerThread`, `DuplicateEventFilter`, `EventLogCatchUpReader`, `QuiescenceMonitor`
9. **Recovery:** `SessionEventLogWatermark`, `ReferencePriceStore`, `FileReferencePriceStore`, `JdbcReferencePriceStore`
10. **Compile:** `mvn compile -pl market-session`

### Module 3: market-sequencer

1. `SequencerProcessor`, `SequencerLogWriter`, `SequenceNumberStore`
2. `SequencerAdminCommandHandler`, `EmbeddedSequencer`
3. `SequencerMetrics`, `FrameEnvelope`
4. **Compile:** `mvn compile -pl market-sequencer`

### Module 4: market-rfq

1. **Core:** `RfqEngine`, `RfqProcessor`, `RfqProcessorPool`, `RfqRegistry`
2. **Quote management:** `QuoteCollector`, `QuoteEntry`, `QuoteSelector`, `QuoteTypeEnforcer`
3. **Window strategies:** `QuoteWindowManager`, timer strategies (Timer, MinDealer, RequesterClose, FirstResponse)
4. **Execution:** `AnonymizationFilter`, `DealerRouter`, `RfqTradeReporter`
5. **Timers:** `RfqTimerCommandPublisher`, `RfqTimerStateTracker`, `PerQuoteExpiryMonitor`, `SelectionTimeoutMonitor`, `NegotiationTimeoutMonitor`
6. **HA:** `RfqLeaseHolder`, `RfqCommandConsumer`, `RfqEventPublisher`
7. **Compile:** `mvn compile -pl market-rfq`

### Final: Verify Full Compilation

Run `mvn compile` from reactor root. All Tier 0 + Tier 1 modules must compile.

## Critical Implementation Constraints

These constraints come from the constitution and concurrency design. Violating any of them is a blocking defect:

1. **Annotation-free:** No `@Component`, `@Service`, `@Bean`, `@Autowired`, or any Spring annotation in any class. All DI happens in `market-app` (Tier 3).
2. **Allocation-free hot path (market-matching):** The matching thread (`InstrumentProcessor.processCommand()`) must not allocate heap objects per order. Use pooled `OrderEntry`/`OrderState`/`StopEntry`, pre-allocated `MutableMatchingEvent`, `SortedLongKeyMap` (not `TreeMap`), `ArrayDeque` from pool (not `new ArrayDeque()`).
3. **Single-writer per instrument:** Each `InstrumentProcessor` owns its `OrderBook`, `StopList`, and `InstrumentStateStore`. No locking needed — but the code must not access another processor's state.
4. **Layer isolation:** `market-session` depends only on `market-api`. `market-matching` depends only on `market-api`. Neither imports the other, or `market-transport`, or `market-sequencer`. The only exception is `market-sequencer` depending on `market-transport` (ADR 010).
5. **Chronicle Queue compile dependency:** `market-session` may reference `ExcerptTailer` at compile time (documented exception for `EventLogCatchUpReader`).

## Completion Criteria

- [ ] `mvn compile` succeeds for all 4 modules
- [ ] No Spring or framework annotations in any class
- [ ] `ClobMatchingEngine.submit()` is allocation-free per order (uses pools and flyweights)
- [ ] `PreTradeValidator` implements all 30 steps in the documented order
- [ ] `StopList` supports both DEFERRED and INLINE trigger modes
- [ ] `SequencerProcessor` is schema-agnostic (never inspects command payloads)
- [ ] `RfqEngine` is single-threaded per RFQ session
