# Test Design: Feature 025 — Peg Orders

> Source: docs/system-design/features/025-peg-orders/requirements.md, design.md, docs/tech-design/features/025-peg-orders.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Decisions

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Test infrastructure decomposition | Single `PegOrderTestFixture` class owning `InstrumentProcessor`, `OrderBook`, `DormantPegList`, and all index state with helper methods for every scenario type — one central test harness for all matching-layer peg tests | Peg order tests all require the same wired `InstrumentProcessor`; centralising the setup eliminates duplicate boilerplate, ensures consistent clock/pool/config initialisation, and makes every scenario immediately comparable |
| Mocking strategy for `BestPriceCache` | Mockito mock of `BestPriceCache` — stub `isPriceAvailable()` to return the desired boolean; zero setup overhead | `isPriceAvailable()` is a pure predicate over cached state; Mockito stubbing lets each test declare exactly which instrument/type combinations are considered available without constructing actual book state in the session layer |
| Coverage placement for `computeEffectivePrice` | Extract to a package-private static helper and test it directly with a parameterized table of `(pegType, side, bestBid, bestAsk, offset, cap)` → expectedPrice inputs; also test through `InstrumentProcessor` for integration coverage | `computeEffectivePrice` is pure computation with no side effects; a parameterized unit table gives exhaustive boundary coverage at minimal cost; the `InstrumentProcessor`-level tests then confirm the result is used correctly in context |
| Test strategy for reprice cascade | Expose a package-private `lastCascadeDepthReached()` accessor on `InstrumentProcessor` to assert depth limit firing without coupling to log output format; supplement with a log appender for the WARN message | The depth counter is internal state; a dedicated accessor makes assertions explicit and refactor-safe; the log appender test independently validates the required WARN message text (AC-PEG-49) |
| Property-based test scope for AC-PEG-50 | Hand-written deterministic seeded random stress test using `java.util.Random` in a single JUnit 5 method — no new dependency | AC-PEG-50 requires "no crossed book" after a large variety of operations; a seeded random generator produces reproducible sequences of mixed peg and regular operations without QuickCheck or Jqwik on the classpath |
| Integration test boundary for phase-transition ACs | Test at `InstrumentProcessor` level by directly submitting `MutableMatchingCommand` with `commandType=StateTransition` — no Spring context | Phase transitions are handled entirely in `market-matching`; the `InstrumentProcessor` already dispatches `StateTransition` commands; driving the test at this boundary eliminates infrastructure overhead and stays within the matching-layer isolation law |
| Test class organization | Four to six focused classes by behavioral theme: `PegOrderValidationTest`, `PegOrderRepricingTest`, `PegOrderDormancyTest`, `PegOrderCascadeTest`, `PegOrderFIXTranslationTest` | Grouping by behavioral theme keeps individual classes short enough to scan, aligns one class per developer concern, and allows focused rerun (e.g., `mvn test -Dtest=PegOrderDormancyTest`) |

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `PegOrderValidationTest` | `com.soliscode.market.session` | Unit | 20 | Pre-trade validation rules: toggle, TIF, order type, offset mode, enabled-types, price band, FIX mapping |
| `PegOrderRepricingTest` | `com.soliscode.market.matching` | Unit | 20 | Effective price computation, reprice passes, time priority, price cap, market data |
| `PegOrderDormancyTest` | `com.soliscode.market.matching` | Unit + Integration | 15 | Dormant lifecycle: ACCEPT_AND_HOLD, REJECT, crossing prevention, phase transitions, cancel-on-disconnect |
| `PegOrderCascadeTest` | `com.soliscode.market.matching` | Unit | 6 | Reprice cascade logic, depth limit, WARN logging |
| `PegOrderFIXTranslationTest` | `com.soliscode.market.session` | Unit | 8 | FIX tag 1094/211/1096 parsing, OrderContext echo, ExecutionReport echo, MatchingCommand field population |
| `PegOrderStressTest` | `com.soliscode.market.matching` | Property-based | 1 | No-crossed-book invariant under mixed random operations |
| `PegEffectivePriceComputationTest` | `com.soliscode.market.matching` | Unit (parameterized) | 1 (30+ cases) | `computeEffectivePrice` boundary and combinatorial table |
| `PegOrderBenchmark` | `com.soliscode.market.matching` | JMH | 2 | Throughput and latency of reprice pass under steady-state load |

---

## Fixtures and Builders

### PegOrderTestFixture

**Purpose:** Single shared test harness for all matching-layer peg tests. Constructs a fully wired `InstrumentProcessor` with real `OrderBook`, `DormantPegList`, peg index arrays, `OrderStatePool`, `DormantEntryPool`, and a monotonic clock stub. Provides helper methods for submitting commands and asserting book state without repeated boilerplate.

**Used by:** `PegOrderRepricingTest`, `PegOrderDormancyTest`, `PegOrderCascadeTest`, `PegOrderStressTest`

**Key methods:**

```java
// Construction helpers
PegOrderTestFixture withPegEnabled(boolean enabled)
PegOrderTestFixture withOffsetMode(OffsetMode mode)
PegOrderTestFixture withUnavailableRefAction(UnavailableRefAction action)
PegOrderTestFixture withNonContPhaseAction(NonContPhaseAction action)
PegOrderTestFixture withCascadeDepthLimit(int limit)
PegOrderTestFixture withEnabledTypes(PegType... types)
PegOrderTestFixture withTickSize(long tickSize)        // raw units; 0.01 at the venue scale is 10_000_000L

// Command submission
long submitLimitOrder(Side side, long price, long qty)
long submitPegOrder(Side side, PegType pegType, int offset, long cap, long qty)
long submitPegIcebergOrder(Side side, PegType pegType, int offset, long cap, long displayQty, long hiddenQty)
void cancelOrder(long orderId)
void cancelReplaceOrder(long orderId, PegType newPegType, int newOffset, long newCap, long newQty)
void cancelReplaceQtyOnly(long orderId, long newQty)
void submitStateTransition(TradingState newState)

// Book interrogation
long bestBid()
long bestAsk()
long priceOf(long orderId)           // current effective price in the book; throws if dormant
boolean isDormant(long orderId)
int dormantCount()
int restingPegCount(int subArrayIndex)    // size of pegIndex sub-array
int lastCascadeDepth()               // delegates to InstrumentProcessor.lastCascadeDepthReached()

// Assertion helpers
void assertBookNotCrossed()
void assertOrderAtTailOf(long orderId, long priceLevel)   // orderId is last in the deque at priceLevel
void assertOrderBeforeInQueue(long earlierOrderId, long laterOrderId, long priceLevel)
```

**Notes:** The fixture uses `MutableMatchingCommand` (package-accessible) and drives `InstrumentProcessor.processCommand()` directly. The clock stub (`MonotonicClock`) returns strictly increasing values so timestamp ordering can be asserted. Pool sizes default to 1024. `PegConfig` is constructed from the `with*()` builder calls.

---

### PegValidationTestFixture

**Purpose:** Minimal harness for session-layer `PreTradeValidator` and `FIXTranslator` tests. Constructs a `PreTradeValidator` with configurable `PegConfig`, a Mockito-mocked `BestPriceCache`, a Mockito-mocked `SessionTradingStateCache`, and a stub `InstrumentRegistry` with a single instrument (tick size = 100L, price band enabled with reference = 10_000_000L, width = 200 bps).

**Used by:** `PegOrderValidationTest`, `PegOrderFIXTranslationTest`

**Key methods:**

```java
PegValidationTestFixture withPegEnabled(boolean enabled)
PegValidationTestFixture withOffsetMode(OffsetMode mode)
PegValidationTestFixture withUnavailableRefAction(UnavailableRefAction action)
PegValidationTestFixture withNonContPhaseAction(NonContPhaseAction action)
PegValidationTestFixture withEnabledTypes(PegType... types)
PegValidationTestFixture withInstrumentPhase(TradingState phase)
PegValidationTestFixture withBestPriceAvailable(PegType type, Side side, boolean available)

// Validation entry point
ValidationResult validate(NewOrderRequest request)    // returns either ACCEPTED or a RejectionReason record
ValidationResult validateReplace(CancelReplaceRequest request)

// FIX message builders (returns QuickFIX/J Message objects)
quickfix.Message buildNewOrderSingle(Side side, int pegPriceType, int offsetTicks, String capPrice)
quickfix.Message buildCancelReplace(String origClOrdId, Side side, int pegPriceType, int offsetTicks, String capPrice)
```

---

### LogCaptureExtension

**Purpose:** JUnit 5 extension that registers an in-memory Log4j2 appender before each test and exposes captured log events. Used by `PegOrderCascadeTest` to assert the WARN message text when the cascade depth limit fires.

**Used by:** `PegOrderCascadeTest`

**Key methods:**

```java
List<String> warnMessages()
boolean hasWarnContaining(String fragment)
void clear()
```

---

## Unit Tests

### PegOrderValidationTest

**Tests:** Session-layer `PreTradeValidator` validation steps for peg orders (steps 1a, 5a, 6a, 8a, 9a, 9b, 10a, 11a, 14a).

**Mocks:** `BestPriceCache` (Mockito), `SessionTradingStateCache` (Mockito)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_reject_when_pegEnabled_false_and_pegType_nonNone` | `peg.enabled=false`, order has `PegPriceType=5` | Step 1a; `OrdRejReason=11`, text "Peg orders not enabled" — AC-PEG-22 (master toggle) |
| `should_accept_when_pegEnabled_false_and_pegType_none` | `peg.enabled=false`, non-peg limit order | Step 1a does not fire; order passes through |
| `should_reject_ioc_tif_on_peg_order` | `TimeInForce=3` (IOC) with `PegPriceType=5` | Step 5a; `OrdRejReason=0`, text "Peg orders do not support IOC or FOK" — AC-PEG-17 |
| `should_reject_fok_tif_on_peg_order` | `TimeInForce=4` (FOK) with `PegPriceType=5` | Step 5a; `OrdRejReason=0` — AC-PEG-18 |
| `should_accept_day_tif_on_peg_order` | `TimeInForce=0` (Day) with `PegPriceType=5` | Step 5a does not fire |
| `should_accept_gtc_tif_on_peg_order` | `TimeInForce=1` (GTC) with `PegPriceType=5` | Step 5a does not fire |
| `should_reject_market_order_type_with_peg` | `OrdType=1` (Market) with `PegPriceType=5` | Step 6a; `OrdRejReason=11`, text "Peg not supported for this order type" — AC-PEG-19 |
| `should_reject_stop_order_type_with_peg` | `OrdType=3` (Stop) with `PegPriceType=5` | Step 6a; `OrdRejReason=11` — AC-PEG-20 |
| `should_reject_stop_limit_order_type_with_peg` | `OrdType=4` (StopLimit) with `PegPriceType=5` | Step 6a; `OrdRejReason=11` — AC-PEG-21 |
| `should_reject_peg_type_not_in_enabled_set` | `enabledTypes=[BID_PEG,ASK_PEG]`, order submits `MID_PEG` | Step 8a; `OrdRejReason=11`, text "Peg type not supported on this instrument" — AC-PEG-22 |
| `should_accept_peg_type_in_enabled_set` | `enabledTypes=[BID_PEG,MID_PEG]`, order submits `MID_PEG` | Step 8a does not fire |
| `should_reject_peg_order_during_non_continuous_phase_when_reject_mode` | `nonContPhaseAction=REJECT`, instrument in `PRE_OPEN`, peg order | Step 9a; `OrdRejReason=2`, text "Peg orders not permitted in current market phase" — AC-PEG-33 |
| `should_accept_peg_order_during_continuous_phase_when_reject_mode` | `nonContPhaseAction=REJECT`, instrument in `CONTINUOUS` | Step 9a does not fire |
| `should_reject_peg_order_when_reference_unavailable_and_reject_mode` | `unavailableRefAction=REJECT`, `BestPriceCache.isPriceAvailable()` returns false | Step 9b; `OrdRejReason=2`, text "Reference price unavailable for peg order" — AC-PEG-24 |
| `should_accept_peg_order_when_reference_available_and_reject_mode` | `unavailableRefAction=REJECT`, `BestPriceCache.isPriceAvailable()` returns true | Step 9b does not fire |
| `should_reject_nonzero_offset_in_no_offset_mode` | `offsetMode=NO_OFFSET`, `pegOffset=1` | Step 10a; `OrdRejReason=11`, text "Peg offset not permitted in NO_OFFSET mode" — AC-PEG-12 |
| `should_reject_negative_offset_in_positive_only_mode` | `offsetMode=POSITIVE_ONLY`, `pegOffset=-1` | Step 10a; `OrdRejReason=11`, text "Negative peg offset not permitted in POSITIVE_ONLY mode" — AC-PEG-13 |
| `should_accept_positive_offset_in_positive_only_mode` | `offsetMode=POSITIVE_ONLY`, `pegOffset=+2` | Step 10a does not fire |
| `should_reject_non_whole_tick_offset` | `tickSize=100`, `pegOffset=1` (meaning 1 raw unit, not a whole 0.01 tick) — offset raw value is not a multiple of tick size | Step 10a; `OrdRejReason=0`, text "Peg offset must be a whole number of ticks" — AC-PEG-14 |
| `should_reject_cap_outside_price_band` | `pegLimitPrice` set outside band reference ± width; price band enabled | Step 11a; `OrdRejReason=3` — AC-PEG-28 |
| `should_accept_uncapped_peg_regardless_of_reference_vs_band` | `pegLimitPrice=0` (no cap), reference price would be outside band | Step 11a skipped (no cap); order accepted — AC-PEG-29 |
| `should_reject_on_cancel_replace_with_peg_type_not_in_enabled_set` | `OrderCancelReplaceRequest` changes `PegPriceType` to a disabled type | Step 14a; `CxlRejReason=0` |

---

### PegEffectivePriceComputationTest

**Tests:** Package-private `computeEffectivePrice` static helper in `InstrumentProcessor` via a parameterized JUnit 5 `@ParameterizedTest` with a `@MethodSource` providing the input table.

**Mocks:** None — pure computation.

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_compute_correct_effective_price` (parameterized, ~30 cases) | Full table below | All reference-price derivation, offset application, cap clamping, and midpoint rounding cases |

Parameterized input table (representative rows — implement all):

| # | pegType | side | bestBid | bestAsk | tickSize | offset | cap | expectedResult |
|---|---------|------|---------|---------|----------|--------|-----|----------------|
| 1 | BID_PEG | BUY | 100_00 | 101_00 | 100 | 0 | 0 | 100_00 — AC-PEG-01 |
| 2 | ASK_PEG | SELL | 100_00 | 101_00 | 100 | 0 | 0 | 101_00 — AC-PEG-02 |
| 3 | MID_PEG | BUY | 100_00 | 100_04 | 1_00 | 0 | 0 | 100_02 (even spread, exact midpoint) — AC-PEG-05 |
| 4 | MID_PEG | BUY | 100_00 | 100_03 | 1_00 | 0 | 0 | 100_01 (odd spread, rounds down) — AC-PEG-06 |
| 5 | MID_PEG | SELL | 100_00 | 100_03 | 1_00 | 0 | 0 | 100_02 (odd spread, rounds up) — AC-PEG-07 |
| 6 | MARKET_PEG | BUY | 100_00 | 101_00 | 100 | 0 | 0 | PRICE_ABSENT (100_00 < 101_00 but 101_00 >= bestAsk) — wait: offset=0 so rawPrice=101_00 >= 101_00 → ABSENT — AC-PEG-08 |
| 7 | MARKET_PEG | BUY | 100_00 | 101_00 | 100 | -1 | 0 | 100_99 (100_00 + (-1 * 100) = 100_99 < 101_00, active) — AC-PEG-09 |
| 8 | MARKET_PEG | SELL | 100_00 | 101_00 | 100 | 0 | 0 | PRICE_ABSENT (100_00 <= 100_00) — AC-PEG-10 |
| 9 | BID_PEG | BUY | 100_00 | 101_00 | 100 | +2 | 0 | 100_02 (reference=100_00 + 2*100=200 = 100_02) — AC-PEG-11 |
| 10 | BID_PEG | BUY | 100_75 | 101_00 | 100 | 0 | 100_50 | 100_50 (cap binding: 100_75 > 100_50) — AC-PEG-15 |
| 11 | BID_PEG | BUY | 100_25 | 101_00 | 100 | 0 | 100_50 | 100_25 (cap not binding: 100_25 < 100_50) — AC-PEG-16 |
| 12 | BID_PEG | BUY | 0 | 101_00 | 100 | 0 | 0 | PRICE_ABSENT (no best bid) |
| 13 | ASK_PEG | SELL | 100_00 | 0 | 100 | 0 | 0 | PRICE_ABSENT (no best ask) |
| 14 | MID_PEG | BUY | 0 | 101_00 | 100 | 0 | 0 | PRICE_ABSENT (mid requires both sides) |
| 15 | MID_PEG | SELL | 100_00 | 0 | 100 | 0 | 0 | PRICE_ABSENT |
| 16 | BID_PEG | BUY | 100_00 | 101_00 | 100 | -1000 | 0 | PRICE_ABSENT (extreme negative offset produces non-positive price) |
| 17 | MID_PEG | BUY | 100_00 | 100_00 | 100 | 0 | 0 | PRICE_ABSENT (zero spread; midpoint = bestAsk, dormant per crossing) |
| 18 | ASK_PEG | SELL | 100_00 | 101_00 | 100 | -1 | 101_50 | 100_99 (cap=101_50 is floor for sell; 100_99 > 101_50? No: 100_99 < 101_50, cap is a floor → rawPrice=max(100_99, 101_50)=101_50; wait: offset=-1 → 101_00 - 100 = 100_99 which is < cap 101_50; cap is floor for sells so result = 101_50) |

---

### PegOrderRepricingTest

**Tests:** Reprice pass logic, time priority after reprice, price cap during reprice, market data output, cancel/replace on peg orders. Uses `PegOrderTestFixture`.

**Mocks:** None — uses real `InstrumentProcessor` wiring.

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_restBuyPrimaryPegAtBestBidOnSubmission` | Book has resting bid at 100_00; submit BID_PEG buy | Order rests at 100_00 in book — AC-PEG-01 |
| `should_restSellPrimaryPegAtBestAskOnSubmission` | Book has resting ask at 101_00; submit ASK_PEG sell | Order rests at 101_00 — AC-PEG-02 |
| `should_repriceBuyPrimaryPegWhenBestBidMoves` | BID_PEG at 100_00; new limit bid at 100_50 is submitted (becomes new best bid) | Peg repriced to 100_50; new timestamp assigned — AC-PEG-03 |
| `should_repriceBuyPrimaryPegThroughTwoSuccessiveMoves` | Best bid: 100_00 → 100_50 (reprice) → 100_25 (reprice again) | Final effective price = 100_25 — AC-PEG-04 |
| `should_placePegAtTailAfterReprice_earlierLimitFillsFirst` | Limit order A at 100_50 rests first; BID_PEG later reprices to 100_50 | A fills before peg order when sell order crosses 100_50 — AC-PEG-30 |
| `should_notRequeuePegWhenRepricedToSameLevel` | BID_PEG at 100_00; best bid moves away then returns to 100_00 | On second reprice to 100_00: no re-queuing; peg remains at original queue position — AC-PEG-31 |
| `should_applyCap_whenReferenceExceedsCap_buy` | BID_PEG with cap=100_50; best bid moves to 100_75 | Effective price = 100_50 (cap binding) — AC-PEG-15 |
| `should_notApplyCap_whenReferenceBelowCap_buy` | BID_PEG with cap=100_50; best bid moves to 100_25 | Effective price = 100_25 (cap not binding) — AC-PEG-16 |
| `should_computeMidpointWithEvenSpread` | Best bid=100_00, best ask=100_04; submit MID_PEG buy | Effective price = 100_02 — AC-PEG-05 |
| `should_computeMidpointWithOddSpread_buyRoundsDown` | Best bid=100_00, best ask=100_03; submit MID_PEG buy | Effective price = 100_01 — AC-PEG-06 |
| `should_computeMidpointWithOddSpread_sellRoundsUp` | Best bid=100_00, best ask=100_03; submit MID_PEG sell | Effective price = 100_02 — AC-PEG-07 |
| `should_applyOffsetToReference_anyOffsetMode` | `offsetMode=ANY_OFFSET`; BID_PEG buy, offset=+2, best bid=100_00 | Effective price = 100_02 — AC-PEG-11 |
| `should_fillPegOrderNormallyWhenAggressiveSellCrossesEffectivePrice` | BID_PEG at 100_00 rests in book; aggressive sell at 100_00 submitted | Fill generated; peg order fills — AC-PEG-51 |
| `should_applySmpToPegOrders` | BID_PEG buy and matching sell both have same `accountId`; SMP mode = CANCEL_AGGRESSIVE | SMP fires; aggressive order cancelled — AC-PEG-52 |
| `should_showPegOrderAtEffectivePriceInBookChanged` | BID_PEG rests at 100_00 | `BookChanged` event aggregates peg at 100_00; no peg-type metadata in event — AC-PEG-37 |
| `should_showRemovalFromOldLevelAndAdditionAtNewLevelInBookChanged_afterReprice` | BID_PEG at 100_00 reprices to 100_50 | `BookChanged` reflects 100_00 removed, 100_50 added — AC-PEG-38 |
| `should_includeOnlyDisplayedClipInBookChanged_forPegIceberg` | Peg-iceberg with displayQty=100, hiddenQty=400; repriced | `BookChanged` aggregates only 100 at effective price; hidden reserve not visible — AC-PEG-39 |
| `should_repricePegIcebergOrder_displayedClipRepositioned` | Peg-iceberg reprices; hidden reserve quantity unchanged | Display clip at new price; `hiddenQty` in `OrderState` unchanged — AC-PEG-39 (reprice aspect) |
| `should_cancelReplace_pegType_triggerReprice` | Resting BID_PEG cancel/replaced to MID_PEG | New peg type applied; repriced to midpoint; order at tail of new level with new timestamp — AC-PEG-34 |
| `should_cancelReplace_offsetChange_reinsertsAtTail` | Resting BID_PEG with offset=0 cancel/replaced to offset=+1 (ANY_OFFSET mode) | Offset change causes reinsertion at tail of new effective price; not treated as pure qty decrease — AC-PEG-35 |
| `should_cancelReplace_qtyDecreaseOnly_preservesQueuePosition` | `cancelReplacePriority=PRESERVE_ON_DECREASE_ONLY`; BID_PEG qty reduced, no peg param changes | Queue position preserved; timestamp unchanged — AC-PEG-36 |

---

### PegOrderDormancyTest

**Tests:** Dormant lifecycle: ACCEPT_AND_HOLD placement, activation, market peg crossing prevention, phase transitions, cancel-on-disconnect. Uses `PegOrderTestFixture`.

**Mocks:** None — real `InstrumentProcessor`.

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_holdDormant_acceptAndHold_buyPrimaryPeg_whenBidSideEmpty` | `unavailableRefAction=ACCEPT_AND_HOLD`; buy BID_PEG submitted when bid side empty | ExecType=New emitted; `isDormant(orderId)=true`; not in book — AC-PEG-23 |
| `should_activateDormantBuyPrimaryPeg_whenFirstBidAppears` | Following above: submit a regular limit bid | Dormant BID_PEG activates silently at best bid price; `isDormant=false`; rests in book — AC-PEG-23 |
| `should_holdDormant_acceptAndHold_midpointPeg_whenOnlyOneSideExists` | Bid side present, ask side empty; submit MID_PEG buy | Dormant (mid requires both sides) — AC-PEG-25 |
| `should_activateDormantMidpointPeg_whenBothSidesExist` | Add ask to above scenario | Activates at computed midpoint — AC-PEG-25 |
| `should_holdDormant_marketPegBuy_withZeroOffset` | `offsetMode=ANY_OFFSET`; submit MARKET_PEG buy, offset=0; best ask=101_00 | Dormant: effective price=101_00 >= bestAsk — AC-PEG-08 |
| `should_activateMarketPegBuy_whenSpreadWidens` | Above scenario; then ask moves to 102_00 leaving room | Still dormant (offset=0 → effective=102_00=bestAsk); no — demonstrates that with offset=0 market peg can never activate (it equals bestAsk). Use offset=-1: activates at 101_99 < 102_00 — AC-PEG-27 |
| `should_holdDormant_marketPegSell_withZeroOffset` | MARKET_PEG sell, offset=0; best bid=100_00 | Dormant: effective price=100_00 <= bestBid — AC-PEG-10 |
| `should_moveRestingMarketPegToDormant_whenBestAskDropsToEqualEffectivePrice` | MARKET_PEG buy with offset=-1 resting at 100_99; best ask moves from 101_00 to 100_99+1=101_00 (no change) — more precisely: best ask narrows from 101_00 to 100_00; effectivePrice=99_99 which is now >= bestAsk? No. Scenario: MARKET_PEG buy, offset=-1, initially bestAsk=101_00, effective=100_99 (active). Then bestAsk drops to 101_00 — no effect. Change scenario: offset=0; bestAsk drops to equal computed price. I.e. best ask starts at 101_00 + buffer, market peg active because of offset; later ask moves down to meet effective price | Peg moved to dormant without fill — AC-PEG-26 |
| `should_holdDormant_phaseTransition_toPREOPEN_holdDormantMode` | `nonContPhaseAction=HOLD_DORMANT`; resting BID_PEG; submit StateTransition to PRE_OPEN | Peg moved to dormant; not in book; no execution report — AC-PEG-32 |
| `should_reactivateDormantPegs_onReturnToContinuous` | Following above: submit StateTransition to CONTINUOUS | BID_PEG activates at current effective price — AC-PEG-32 |
| `should_cancelDormantPegOrder_viaDirectCancel` | BID_PEG in dormant state; cancel command submitted | ExecType=Cancelled; leavesQty=0; removed from DormantPegList |
| `should_cancelDormantPegOrder_viaCancelAll` | MARKET_PEG in dormant state; CancelAll submitted | Dormant peg cancelled with ExecType=Cancelled; leavesQty=0 — AC-PEG-47 (related) |
| `should_cancelDayPegAtMarketClose` | Day BID_PEG resting; simulate market close CancelAll | ExecType=Cancelled — AC-PEG-45 (matching-layer aspect) |
| `should_cancelDormantDayPegAtMarketClose` | Day BID_PEG in dormant state; simulate market close CancelAll | ExecType=Cancelled — AC-PEG-47 |
| `should_rejectPegOrderDuringNonContinuousPhase_rejectMode` | `nonContPhaseAction=REJECT`; instrument in PRE_OPEN; new peg order submitted via matching command | Matching layer places in dormant (safe fallback); no rejection at matching layer (rejection happens in session — this tests the HOLD_DORMANT fallback in the matching layer when phase is non-continuous) |

---

### PegOrderCascadeTest

**Tests:** Reprice cascade: multi-hop repricing, depth limit enforcement, WARN logging, deferred reprice on next event. Uses `PegOrderTestFixture` and `LogCaptureExtension`.

**Mocks:** Log appender via `LogCaptureExtension`.

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_cascadeReprice_pegARepricesToNewBestBid_pegBFollows` | Two BID_PEG orders; a regular limit order is cancelled causing best bid to change; PegA reprices to new best, becoming new best bid; PegB reprices to follow PegA | Cascade of depth 2 resolves to stable state — AC-PEG-48 |
| `should_stopCascadeAtDepthLimit_andLogWarn` | `cascadeDepthLimit=2`; configure scenario with 3+ cascade hops (3 BID_PEG orders referencing each other's movement) | Cascade stops at depth 2; remaining peg orders not yet repriced; `lastCascadeDepth()=2`; WARN logged — AC-PEG-49 |
| `should_containWarnMessage_whenCascadeDepthLimitReached` | Same as above | `LogCaptureExtension.hasWarnContaining("cascade depth limit")` = true; message includes instrument ID and count of deferred orders — AC-PEG-49 (log aspect) |
| `should_deferredOrders_repriceOnNextBookChangingEvent` | After cascade depth limit fires leaving 1 deferred order; a new limit order is submitted (any book change) | Previously deferred peg order now reprices correctly — AC-PEG-49 (defer-then-reprice aspect) |
| `should_notTriggerRepricePasses_whenBestBidAndAskUnchanged` | Submit a mid-book limit order that does not change best bid or ask | No reprice pass executed; peg index iteration count = 0 (verify via `lastCascadeDepth()=0` and `restingPegCount` unchanged) |
| `should_cascadeDepthCounter_resetPerCommand` | Trigger cascade to depth limit on command N; submit another book-changing command N+1 | Cascade depth counter resets; N+1 runs fresh passes from depth 0 |

---

### PegOrderFIXTranslationTest

**Tests:** `FIXTranslator` peg field extraction, `mapPegPriceType()`, `ExecutionReportBuilder` echo behaviour, `MatchingCommand` field population. Uses `PegValidationTestFixture` and direct QuickFIX/J message construction.

**Mocks:** `OrderContextStore` (Mockito), `BestPriceCache` (Mockito)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_mapPegPriceType5_buySide_toBidPeg` | `NewOrderSingle` with tag 1094=5, side=BUY | `MutableMatchingCommand.pegType()` = `BID_PEG.wireValue` — AC-PEG-40 |
| `should_mapPegPriceType5_sellSide_toAskPeg` | tag 1094=5, side=SELL | `pegType()` = `ASK_PEG.wireValue` — AC-PEG-41 |
| `should_mapPegPriceType2_toMidPeg` | tag 1094=2, any side | `pegType()` = `MID_PEG.wireValue` |
| `should_mapPegPriceType4_toMarketPeg` | tag 1094=4, any side | `pegType()` = `MARKET_PEG.wireValue` |
| `should_reject_unsupportedPegPriceType` | tag 1094=99 (unsupported value) | `OrdRejReason=11`, text "Unsupported PegPriceType value" — AC-PEG-42 |
| `should_populatePegFieldsInMatchingCommand_forPegOrder` | New peg order with offset=2, cap=100_50 | `MutableMatchingCommand` has `pegType!=0`, `pegOffset=2`, `pegLimitPrice=100_50`; non-peg order has all zeros — AC-PEG-44 |
| `should_echoTagsInExecutionReport_forPegOrder` | `ExecutionReportBuilder.build()` called for a peg order with offset=2, cap=101_00 | `ExecutionReport` contains tag 1094 (PegPriceType), tag 211=2 (PegOffsetValue), tag 1096 (PegLimitPrice) — AC-PEG-43 |
| `should_omitOffsetTag_inExecutionReport_whenOffsetZero` | Peg order with offset=0 | Tag 211 absent from `ExecutionReport` |

---

## Integration Tests

### PegOrderPhaseTransitionIT

**Scope:** `InstrumentProcessor` integration test — submits `StateTransition` commands directly. No Spring context. Exercises HOLD_DORMANT phase entry and reactivation across the full state machine path.

**Setup:** `PegOrderTestFixture` with `nonContPhaseAction=HOLD_DORMANT`, multiple resting peg orders of different types.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_dormantAllPegOrders_onEntryToPreOpen` | Multiple BID_PEG and MID_PEG resting; StateTransition to PRE_OPEN submitted | All pegs removed from book; all in DormantPegList; pegIndex sub-arrays empty; no execution reports — AC-PEG-32 |
| `should_reactivateAllEligiblePegs_onReturnToContinuous` | Following above; best bid/ask present; StateTransition to CONTINUOUS | All pegs with available reference activate silently at computed effective price; pegIndex repopulated — AC-PEG-32 |
| `should_keepRemainingDormant_whenReferenceStillUnavailableOnReactivation` | On CONTINUOUS return, one MID_PEG has no ask side | That order stays dormant; other pegs activate — AC-PEG-32 (partial activation) |
| `should_cancelDayPegAtMarketClose` | Day BID_PEG resting; CancelAll with session scope submitted | ExecType=Cancelled; order removed — AC-PEG-45 |
| `should_cancelDormantPegAtMarketClose` | Dormant (HOLD_DORMANT phase) BID_PEG; CancelAll submitted | ExecType=Cancelled; removed from DormantPegList — AC-PEG-47 |

---

### PegOrderGtdExpiryIT

**Scope:** Session-layer `GtdExpiryMonitor` integration — tests that GTD peg orders (both resting and dormant) are expired at their expiry time.

**Setup:** Stub `GtdExpiryMonitor` with an overridable clock; inject peg orders with past `expireAt`.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_expireGtdPegOrder_atExpireTime` | GTD BID_PEG with `expireDate` in the past; `GtdExpiryMonitor` scan runs | ExecType=Expired; order cancelled — AC-PEG-46 |
| `should_expireDormantGtdPegOrder_atExpireTime` | Dormant GTD BID_PEG with past `expireAt` | ExecType=Expired; removed from DormantPegList — (GTD dormant expiry edge case per requirements) |

---

## Performance Tests (JMH)

### PegOrderRepriceBenchmark

**Target:** `InstrumentProcessor` reprice pass throughput under steady-state load with resting peg orders.

**Metric:** Throughput (ops/s) and average/p99 latency of `processCommand()` when the book-changing operation triggers a reprice pass.

**Baseline:** Feature 001 CLOB benchmark without peg orders (no reprice overhead); peg reprice overhead must be < 10% additional latency per operation at k=50 resting peg orders.

**Benchmark methods:**

```java
@Benchmark
@BenchmarkMode(Mode.Throughput)
public void repriceThroughput_with50PegOrders(BenchmarkState state) {
    // state.fixture has 50 BID_PEG orders resting at current best bid
    // Each iteration: submit a new limit bid at best+1 (triggers reprice of all 50)
    // then cancel it (restores best bid, triggers reprice back)
}

@Benchmark
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public void repriceLatency_cascadeDepth2(BenchmarkState state) {
    // state.fixture has 2 layers of BID_PEG orders that cascade
    // Each iteration: book-changing event, measure time to stable state
}
```

**JVM setup:** ZGC (`-XX:+UseZGC -XX:+ZGenerational`), 8 GB heap (`-Xms8g -Xmx8g`), 5 warmup iterations, 10 measurement iterations, 1 fork.

**Run command (after `mvn package`):**

```bash
java -jar market-matching/target/benchmarks.jar PegOrderRepriceBenchmark -f 1 -wi 5 -i 10
```

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-PEG-01 | `PegOrderRepricingTest`, `PegEffectivePriceComputationTest` | `should_restBuyPrimaryPegAtBestBidOnSubmission`, parameterized row 1 | Buy BID_PEG rests at best bid |
| AC-PEG-02 | `PegOrderRepricingTest`, `PegEffectivePriceComputationTest` | `should_restSellPrimaryPegAtBestAskOnSubmission`, parameterized row 2 | Sell ASK_PEG rests at best ask |
| AC-PEG-03 | `PegOrderRepricingTest` | `should_repriceBuyPrimaryPegWhenBestBidMoves` | Reprice on best bid change; new timestamp; tail position |
| AC-PEG-04 | `PegOrderRepricingTest` | `should_repriceBuyPrimaryPegThroughTwoSuccessiveMoves` | Two successive best bid changes |
| AC-PEG-05 | `PegOrderRepricingTest`, `PegEffectivePriceComputationTest` | `should_computeMidpointWithEvenSpread`, parameterized row 3 | Even spread; exact midpoint |
| AC-PEG-06 | `PegOrderRepricingTest`, `PegEffectivePriceComputationTest` | `should_computeMidpointWithOddSpread_buyRoundsDown`, parameterized row 4 | Odd spread; buy rounds down |
| AC-PEG-07 | `PegOrderRepricingTest`, `PegEffectivePriceComputationTest` | `should_computeMidpointWithOddSpread_sellRoundsUp`, parameterized row 5 | Odd spread; sell rounds up |
| AC-PEG-08 | `PegOrderDormancyTest`, `PegEffectivePriceComputationTest` | `should_holdDormant_marketPegBuy_withZeroOffset`, parameterized row 6 | Market peg buy, offset=0, dormant |
| AC-PEG-09 | `PegEffectivePriceComputationTest` | parameterized row 7 | Market peg buy, offset=-1, active at bestAsk-1 |
| AC-PEG-10 | `PegOrderDormancyTest`, `PegEffectivePriceComputationTest` | `should_holdDormant_marketPegSell_withZeroOffset`, parameterized row 8 | Market peg sell, offset=0, dormant |
| AC-PEG-11 | `PegOrderRepricingTest`, `PegEffectivePriceComputationTest` | `should_applyOffsetToReference_anyOffsetMode`, parameterized row 9 | Positive offset in ANY_OFFSET mode |
| AC-PEG-12 | `PegOrderValidationTest` | `should_reject_nonzero_offset_in_no_offset_mode` | OrdRejReason=11, NO_OFFSET mode |
| AC-PEG-13 | `PegOrderValidationTest` | `should_reject_negative_offset_in_positive_only_mode` | OrdRejReason=11, POSITIVE_ONLY mode |
| AC-PEG-14 | `PegOrderValidationTest` | `should_reject_non_whole_tick_offset` | OrdRejReason=0, fractional tick |
| AC-PEG-15 | `PegOrderRepricingTest`, `PegEffectivePriceComputationTest` | `should_applyCap_whenReferenceExceedsCap_buy`, parameterized row 10 | Cap binding: rests at cap |
| AC-PEG-16 | `PegOrderRepricingTest`, `PegEffectivePriceComputationTest` | `should_notApplyCap_whenReferenceBelowCap_buy`, parameterized row 11 | Cap not binding: rests at reference |
| AC-PEG-17 | `PegOrderValidationTest` | `should_reject_ioc_tif_on_peg_order` | OrdRejReason=0, IOC |
| AC-PEG-18 | `PegOrderValidationTest` | `should_reject_fok_tif_on_peg_order` | OrdRejReason=0, FOK |
| AC-PEG-19 | `PegOrderValidationTest` | `should_reject_market_order_type_with_peg` | OrdRejReason=11, Market OrdType |
| AC-PEG-20 | `PegOrderValidationTest` | `should_reject_stop_order_type_with_peg` | OrdRejReason=11, Stop |
| AC-PEG-21 | `PegOrderValidationTest` | `should_reject_stop_limit_order_type_with_peg` | OrdRejReason=11, StopLimit |
| AC-PEG-22 | `PegOrderValidationTest` | `should_reject_pegEnabled_false_and_pegType_nonNone`, `should_reject_peg_type_not_in_enabled_set` | Master toggle and per-type enabled-set |
| AC-PEG-23 | `PegOrderDormancyTest` | `should_holdDormant_acceptAndHold_buyPrimaryPeg_whenBidSideEmpty`, `should_activateDormantBuyPrimaryPeg_whenFirstBidAppears` | ACCEPT_AND_HOLD dormant → activate |
| AC-PEG-24 | `PegOrderValidationTest` | `should_reject_peg_order_when_reference_unavailable_and_reject_mode` | OrdRejReason=2, REJECT mode |
| AC-PEG-25 | `PegOrderDormancyTest` | `should_holdDormant_acceptAndHold_midpointPeg_whenOnlyOneSideExists`, `should_activateDormantMidpointPeg_whenBothSidesExist` | MID_PEG dormancy and activation |
| AC-PEG-26 | `PegOrderDormancyTest` | `should_moveRestingMarketPegToDormant_whenBestAskDropsToEqualEffectivePrice` | Crossing prevention on reprice |
| AC-PEG-27 | `PegOrderDormancyTest` | `should_activateMarketPegBuy_whenSpreadWidens` | Dormant market peg activates |
| AC-PEG-28 | `PegOrderValidationTest` | `should_reject_cap_outside_price_band` | OrdRejReason=3, price band |
| AC-PEG-29 | `PegOrderValidationTest` | `should_accept_uncapped_peg_regardless_of_reference_vs_band` | Band check skipped for uncapped peg |
| AC-PEG-30 | `PegOrderRepricingTest` | `should_placePegAtTailAfterReprice_earlierLimitFillsFirst` | Time priority: earlier limit fills first |
| AC-PEG-31 | `PegOrderRepricingTest` | `should_notRequeuePegWhenRepricedToSameLevel` | No re-queue on same price |
| AC-PEG-32 | `PegOrderPhaseTransitionIT` | `should_dormantAllPegOrders_onEntryToPreOpen`, `should_reactivateAllEligiblePegs_onReturnToContinuous` | HOLD_DORMANT phase cycle |
| AC-PEG-33 | `PegOrderValidationTest` | `should_reject_peg_order_during_non_continuous_phase_when_reject_mode` | OrdRejReason=2, REJECT mode phase |
| AC-PEG-34 | `PegOrderRepricingTest` | `should_cancelReplace_pegType_triggerReprice` | Cancel/replace changes peg type |
| AC-PEG-35 | `PegOrderRepricingTest` | `should_cancelReplace_offsetChange_reinsertsAtTail` | Offset change is not a qty-only decrease |
| AC-PEG-36 | `PegOrderRepricingTest` | `should_cancelReplace_qtyDecreaseOnly_preservesQueuePosition` | PRESERVE_ON_DECREASE_ONLY semantics |
| AC-PEG-37 | `PegOrderRepricingTest` | `should_showPegOrderAtEffectivePriceInBookChanged` | BookChanged at effective price; peg not disclosed |
| AC-PEG-38 | `PegOrderRepricingTest` | `should_showRemovalFromOldLevelAndAdditionAtNewLevelInBookChanged_afterReprice` | BookChanged after reprice |
| AC-PEG-39 | `PegOrderRepricingTest` | `should_includeOnlyDisplayedClipInBookChanged_forPegIceberg`, `should_repricePegIcebergOrder_displayedClipRepositioned` | Peg-iceberg market data and reprice |
| AC-PEG-40 | `PegOrderFIXTranslationTest` | `should_mapPegPriceType5_buySide_toBidPeg` | PegPriceType=5 buy → BID_PEG |
| AC-PEG-41 | `PegOrderFIXTranslationTest` | `should_mapPegPriceType5_sellSide_toAskPeg` | PegPriceType=5 sell → ASK_PEG |
| AC-PEG-42 | `PegOrderFIXTranslationTest` | `should_reject_unsupportedPegPriceType` | OrdRejReason=11, unknown value |
| AC-PEG-43 | `PegOrderFIXTranslationTest` | `should_echoTagsInExecutionReport_forPegOrder`, `should_omitOffsetTag_inExecutionReport_whenOffsetZero` | Tags 1094/211/1096 echoed |
| AC-PEG-44 | `PegOrderFIXTranslationTest` | `should_populatePegFieldsInMatchingCommand_forPegOrder` | MatchingCommand peg fields |
| AC-PEG-45 | `PegOrderPhaseTransitionIT` | `should_cancelDayPegAtMarketClose` | Day peg cancelled at close |
| AC-PEG-46 | `PegOrderGtdExpiryIT` | `should_expireGtdPegOrder_atExpireTime` | GTD peg expired by GtdExpiryMonitor |
| AC-PEG-47 | `PegOrderPhaseTransitionIT`, `PegOrderGtdExpiryIT` | `should_cancelDormantPegAtMarketClose`, `should_expireDormantGtdPegOrder_atExpireTime` | Dormant peg cancelled at close; dormant GTD expired |
| AC-PEG-48 | `PegOrderCascadeTest` | `should_cascadeReprice_pegARepricesToNewBestBid_pegBFollows` | Two-hop cascade; stable state |
| AC-PEG-49 | `PegOrderCascadeTest` | `should_stopCascadeAtDepthLimit_andLogWarn`, `should_containWarnMessage_whenCascadeDepthLimitReached`, `should_deferredOrders_repriceOnNextBookChangingEvent` | Depth limit + WARN log + deferred reprice |
| AC-PEG-50 | `PegOrderStressTest` | `should_neverCrossBook_underMixedRandomPegAndRegularOperations` | No-crossed-book property |
| AC-PEG-51 | `PegOrderRepricingTest` | `should_fillPegOrderNormallyWhenAggressiveSellCrossesEffectivePrice` | Peg fills when crossed |
| AC-PEG-52 | `PegOrderRepricingTest` | `should_applySmpToPegOrders` | SMP applies to peg orders |

---

## Test Configuration

The following YAML configuration is used as the baseline for `PegOrderTestFixture` and can be overridden per test via the `with*()` builder methods:

```yaml
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: false
  matching:
    order-state-pool-size: 1024
    cancel-replace-priority: PRESERVE_ON_DECREASE_ONLY
    self-match-prevention: NONE
    market-order-no-liquidity: CANCEL
    market-order-price-protection: NONE
    peg:
      enabled: true
      enabled-types: BID_PEG,ASK_PEG,MID_PEG,MARKET_PEG
      offset-mode: NO_OFFSET           # most tests override to ANY_OFFSET for offset scenarios
      unavailable-reference-action: ACCEPT_AND_HOLD
      non-continuous-phase-action: HOLD_DORMANT
      reprice-cascade-depth-limit: 8
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"        # a decimal (ADR 046); override per test for readability
      lowest-price: "0.0001"
      highest-price: "999999"
      min-qty: 1
      max-qty: 1000000
      lot-size: 1
      pb-enabled: true
      pb-reference: LAST_TRADE
      pb-width-bps: 500   # 5% band; used in price-cap band tests (AC-PEG-28, AC-PEG-29)
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: true
      allowed-instruments: "*"
```

**Notes for test authors:**

- Matching-layer tests work in raw units, so any consistent tick works: the tables above use a tick of `100` with prices like `100_00`, which read as "100.00" in ticks. At the venue scale (10⁹, ADR 046) a real 0.01 tick is `10_000_000` (`PriceScale.UNIT / 100`).
- For cascade tests, set `cascadeDepthLimit=2` or `3` to make cascade scenarios deterministic and fast.
- For price-cap band tests, use `pb-reference=LAST_TRADE` and inject a `LastTradePriceCache` stub returning a known value, or set `pb-enabled=false` on the `PegValidationTestFixture` and enable it only for AC-PEG-28/29.
- QuickFIX/J session settings for `PegOrderFIXTranslationTest` must include `checkUserDefinedFields=N` in the test session configuration to allow tags 1094 and 1096 to pass the FIX 4.4 DataDictionary check.

---

## Gaps and Risks

**Gap 1 — Snapshot persistence is not directly tested in this feature's test suite.** `SnapshotWriter` and `SnapshotLoader` extensions for `pegType`, `pegOffset`, `pegLimitPrice`, and `isDormant` fields are specified in the tech design but no snapshot round-trip test is included here. This should be covered in the Feature 009 (Persistence/Recovery) test suite when that feature is implemented; a note should be added to that test plan to include peg-order field round-tripping and dormant-order reconstruction from snapshot.

**Gap 2 — Recovery reprice pass (`runRecoveryRepricePasses`) has no dedicated test.** The design specifies a silent post-recovery reprice pass that repositions peg orders whose stored price diverged from the recovered book. This is an important correctness property. A test should be added to `PegOrderPhaseTransitionIT` or a dedicated `PegOrderRecoveryIT` that: (a) populates a book with peg orders, (b) serialises and deserialises `OrderState` with mismatched `currentPrice`, (c) calls the recovery pass, and (d) asserts peg orders are at their correct effective prices.

**Gap 3 — `BestPriceCache.isPriceAvailable()` test in REJECT mode is best-effort by design.** The requirements acknowledge that the session-layer check is best-effort (the matching layer may have a more current book state). Tests for step 9b validation therefore test the predicate logic of `isPriceAvailable()` rather than end-to-end correctness under race conditions. This is the correct scope for unit tests; the race is explicitly accepted by the design.

**Gap 4 — Peg-iceberg interaction is partially covered.** AC-PEG-39 is covered for displayed-clip visibility in `BookChanged` and for reprice repositioning. The interaction with iceberg refill logic (when the display clip fully fills, the hidden reserve refills, and whether the new clip inherits peg metadata for the next reprice) is a shared concern between Feature 023 and Feature 025 and should be coordinated with Feature 023's test plan.

**Gap 5 — SMP test (AC-PEG-52) depends on Feature 001 SMP implementation being complete.** The test in `PegOrderRepricingTest` uses `self-match-prevention=CANCEL_AGGRESSIVE`. If SMP is not yet implemented at the time these tests run, AC-PEG-52 will fail for the wrong reason. A `@DisabledIfSystemProperty` guard or a `@Tag("requires-smp")` marker should be added to allow the test to be excluded until SMP is available.

**Risk 1 — Cascade depth limit tests may be brittle if the cascade logic changes.** `PegOrderCascadeTest.should_stopCascadeAtDepthLimit_andLogWarn` depends on constructing a specific book configuration where exactly N cascade hops occur. If the reprice pass ordering changes (e.g., BID_PEG pass runs before MID_PEG), the number of hops per command may change. Tests should be written to verify the depth limit fires at or before the configured limit rather than asserting an exact depth value.

**Risk 2 — Clock stub must be strictly monotonic.** The `PegOrderTestFixture` monotonic clock stub must return a strictly larger value on every call to `nextNanos()`. If the stub returns the same value twice (e.g., due to a test using a constant), time-priority assertions in `should_placePegAtTailAfterReprice_earlierLimitFillsFirst` and related tests will be non-deterministic. The stub should use an `AtomicLong` counter rather than `System.nanoTime()`.

**Risk 3 — `PegOrderStressTest` reproducibility.** The seeded random stress test uses a fixed seed (e.g., `42L`) to ensure reproducibility across CI runs. The seed must be documented as a constant in the test class. If the test fails on a particular seed, a `@ParameterizedTest` with several seeds can be used to increase coverage without sacrificing reproducibility.
