# Test Design: Feature 007 — Stop Order Trigger

> Source: docs/system-design/features/007-stop-order-trigger/requirements.md, docs/system-design/features/007-stop-order-trigger/design.md, docs/tech-design/features/007-stop-order-trigger.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Class | Module | Category | AC Coverage |
|-------|--------|----------|-------------|
| `StopListTriggerTest` | `market-matching` | Unit | AC-ST-01, AC-ST-02, AC-ST-03, AC-ST-04, AC-ST-08, AC-ST-09, AC-ST-16 |
| `StopListCascadeTest` | `market-matching` | Unit | AC-ST-10, AC-ST-21, AC-ST-22 |
| `StopListNotionalGuardTest` | `market-matching` | Unit | AC-ST-17, AC-ST-18, AC-ST-19 |
| `StopListCancelReplaceTest` | `market-matching` | Unit | AC-ST-11, AC-ST-12, AC-ST-20, AC-ST-23 |
| `StopEntryPoolTest` | `market-matching` | Unit | Pool lifecycle |
| `InstrumentProcessorStopTriggerTest` | `market-matching` | Unit | AC-ST-05, AC-ST-06, AC-ST-07 |
| `StopOrderTopologyBCTest` | `market-matching` | Unit | AC-ST-13, AC-ST-14, AC-ST-15, AC-ST-16 |
| `StopTriggerIntegrationTest` | `market-matching` | Integration | AC-ST-13, AC-ST-14 |
| `StopTriggerBenchmark` | `market-matching` | JMH | N-02, N-03 |
| `StopOrderSystemTest` | `market-system-tests` | System | AC-ST-32, AC-ST-33 — covers `stopOrderTwoNewReportsOnTrigger` (buy stop-limit trigger end-to-end via FIX), `stopOrderAcceptedNotInBook` (acceptance with no book visibility), `cancelStopOrderWhileRestingInStopList` (cancel of resting stop). Sell-stop and stop-market system tests are present but `@Disabled` due to test-isolation interference; behavior is covered at unit level. |

All test classes reside in `com.soliscode.market.matching` under the `market-matching` module's test source root. No Spring context is required for any unit test. Integration tests for Topology B/C use in-process fakes for the sequencer transport; they do not require a running Chronicle Queue instance.

---

## Fixtures and Builders

### `StopListFixtures`

Reusable factory methods for constructing `StopList` instances under various configurations:

```java
// Topology A (default, primaryRole=true, limits at defaults)
static StopList defaultStopList(StopEntryPool pool, ClobMatchingEngine engine)

// Topology B/C primary role
static StopList primaryStopList(StopEntryPool pool, int cascadeLimit, int fanOutLimit)

// Topology B/C standby role
static StopList standbyStopList(StopEntryPool pool)

// With notional guard enabled
static StopList stopListWithNotionalGuard(StopEntryPool pool, long maxNotional)
```

### `StopEntryBuilder`

Fluent builder wrapping `StopEntry` field initialisation to reduce boilerplate in test bodies:

```java
StopEntryBuilder.buyStop(orderId, stopPrice)
    .quantity(100)
    .accountId(42)
    .firmId(7)
    .sessionId(1)
    .entryNanos(System.nanoTime())
    .build();

StopEntryBuilder.sellStop(orderId, stopPrice)
    .limitPrice(limitPx)   // produces STOP_LIMIT type
    .quantity(50)
    .build();
```

Key design points: `build()` claims a `StopEntry` from an injected `StopEntryPool`; the builder does not allocate a separate object.

### `MutableMatchingCommandFixtures`

Pre-populated `MutableMatchingCommand` instances for common scenarios:

```java
static MutableMatchingCommand buyStopCommand(long orderId, long stopPrice, long qty)
static MutableMatchingCommand sellStopLimitCommand(long orderId, long stopPrice, long limitPrice, long qty)
static MutableMatchingCommand cancelCommand(long orderId)
static MutableMatchingCommand cancelReplaceCommand(long orderId, long newStopPrice, long newQty)
```

### `CapturingMatchingEngine`

A test double implementing `ClobMatchingEngine` that:

- Records each `submit()` call in a `List<MutableMatchingCommand>` (copies, not references, because the flyweight buffer is overwritten)
- Returns configurable sweep results (`sweepHighPx`, `sweepLowPx`) to drive cascade scenarios
- Exposes `submittedCommands()` for assertion

### `CapturingSessionTransport`

A test double implementing `Transport<?, MatchingEvent>` (outbound session SPSC) that records all `send()` calls to a `List<MatchingEvent>`. Assertions use `assertThat(transport.events()).extracting("execType")`.

### `CapturingSequencerTransport`

A test double implementing `Transport<MatchingCommand, ?>` (inbound sequencer) that records all `send()` calls. Used to verify synthetic command submission in Topology B/C primary and to verify non-submission in standby.

### `InMemoryLeaseHolder`

Already defined in `market-matching` (`InMemoryLeaseManager`). Tests construct `LeaseHolder` instances directly with an in-memory implementation; no etcd dependency in unit tests.

---

## Unit Tests

### `StopListTriggerTest`

**Setup:** `StopList` in Topology A mode (primaryRole=true, cascadeDepthLimit=8, fanOutLimit=50, maxNotional=0). `CapturingMatchingEngine` returns sentinel high/low values indicating no cascade fills. `CapturingSessionTransport` for event capture.

---

**`buyStop_triggersWhen_highPxGreaterThanOrEqualToStopPx`** (AC-ST-01)

Arrange: add a buy stop at `stopPrice=10200`. Call `checkTriggers(highPx=10200, lowPx=10100, depth=1)`.

Assert: `capturingEngine.submittedCommands()` has exactly one entry; `orderType == MARKET`; `orderId` matches original.

---

**`buyStop_doesNotTrigger_when_highPxBelowStopPx`** (AC-ST-01 negative)

Arrange: add a buy stop at `stopPrice=10200`. Call `checkTriggers(highPx=10199, lowPx=10100, depth=1)`.

Assert: `capturingEngine.submittedCommands()` is empty.

---

**`sellStop_triggersWhen_lowPxLessThanOrEqualToStopPx`** (AC-ST-02)

Arrange: add a sell stop at `stopPrice=9800`. Call `checkTriggers(highPx=10000, lowPx=9800, depth=1)`.

Assert: one synthetic command submitted; `orderType == MARKET`; `side == SELL`.

---

**`sellStop_doesNotTrigger_when_lowPxAboveStopPx`** (AC-ST-02 negative)

Arrange: add a sell stop at `stopPrice=9800`. Call `checkTriggers(highPx=10000, lowPx=9801, depth=1)`.

Assert: no commands submitted.

---

**`triggeredStop_convertsToMarketOrder`** (AC-ST-03)

Arrange: buy stop order (`orderType=STOP`). Trigger with `highPx >= stopPx`.

Assert: synthetic command has `orderType == MARKET`, `stopPrice == 0`, `price == 0`, same `orderId`, same `quantity`, same `accountId`, same `firmId`.

---

**`triggeredStopLimit_convertsToLimitOrder`** (AC-ST-04)

Arrange: buy stop-limit with `stopPrice=10200`, `limitPrice=10210`. Trigger with `highPx=10200`.

Assert: synthetic command has `orderType == LIMIT`, `price == 10210`, `stopPrice == 0`.

---

**`topologyA_triggeredPending_immediatelyAdvancesToRemoved`** (AC-ST-16)

Arrange: Topology A `StopList`. Add one buy stop; trigger. After `checkTriggers` returns:

Assert: `stopList.getTriggeredPendingCount() == 0`; `stopList.size() == 0`; pool has reclaimed the entry (`pool.available()` equals initial capacity).

---

**`buyStops_resubmitted_in_ascendingStopPriceOrder`** (AC-ST-08)

Arrange: add three buy stops at `stopPrice=100`, `150`, `200` in reverse insertion order (200 first, 100 last). Call `checkTriggers(highPx=250, ...)`.

Assert: `capturingEngine.submittedCommands()` ordered by `stopPrice`: 100, 150, 200 (ascending).

---

**`buyStops_fifoWithinPriceLevel`** (AC-ST-08 — FIFO tiebreaker)

Arrange: add two buy stops at the same `stopPrice=150`, inserting entry A before entry B (distinct `entryNanos`). Trigger.

Assert: command for entry A precedes command for entry B in submission order.

---

**`sellStops_resubmitted_in_descendingStopPriceOrder`** (AC-ST-09)

Arrange: add three sell stops at `stopPrice=200`, `150`, `100`. Call `checkTriggers(highPx=250, lowPx=50, ...)`.

Assert: submission order is `stopPrice=200, 150, 100` (descending).

---

**`multiLevelBuySweep_triggersAllIntermediateStops`** (edge case)

Arrange: buy stops at `stopPrice=102` and `stopPrice=104`. Call `checkTriggers(highPx=105, lowPx=100)`.

Assert: both stops triggered (two synthetic commands submitted).

---

**`partiallyTriggered_onlyStopsAtOrBelowHighPx_triggered`** (boundary)

Arrange: buy stops at `stopPrice=100`, `200`, `300`. Call `checkTriggers(highPx=200, ...)`.

Assert: two commands submitted (100, 200); stop at 300 remains in `stopList`; `stopList.size() == 1`.

---

### `StopListCascadeTest`

**Setup:** `CapturingMatchingEngine` is configured to return fill results on the first submission (simulating the triggered order sweeping the book), which in turn drives the recursive `checkTriggers` call from the test fixture. The cascade wiring is exercised by calling `checkTriggers` with explicit depth increments via the test harness.

---

**`cascadeDepthLimit_defersRemainingStops`** (AC-ST-10)

Arrange: `cascadeDepthLimit=2`. Construct a scenario where the original sweep triggers stop A (depth 1), stop A's fills trigger stop B (depth 2), and stop B's fills would trigger stop C (depth 3). Call `checkTriggers` with recursive depth simulation.

Assert: stop C remains in `RESTING`; `stopList.getDeferredStopCount() == 1`; WARNING logged (verify via `LogCaptor` or similar).

---

**`cascadeDepthLimit_doesNotAffectOriginalTriggerLevel`** (AC-ST-10 — depth 1 is never deferred)

Arrange: `cascadeDepthLimit=1`. Trigger two buy stops directly from the original sweep (depth=1, multiple entries).

Assert: both stops submitted at depth 1; neither is deferred.

---

**`fanOutLimit_defersExcessStopsAtSamePriceLevel`** (AC-ST-21)

Arrange: `fanOutLimit=3`. Add five buy stops at the same `stopPrice=100`. Call `checkTriggers(highPx=100, depth=1)`.

Assert: exactly 3 synthetic commands submitted; 2 stops remain in `RESTING`; `stopList.getDeferredStopCount() == 2`; WARNING logged.

---

**`fanOutLimit_deferredStops_triggerOnNextQualifyingFill`** (AC-ST-21 — subsequent trigger)

Arrange: `fanOutLimit=3`, five buy stops at `stopPrice=100`. After first `checkTriggers` defers 2 entries, call `checkTriggers` again with the same `highPx`.

Assert: the two remaining stops are submitted in the second call.

---

**`fanOutAndCascadeDepthLimits_areIndependent`** (AC-ST-22)

Arrange: `fanOutLimit=2`, `cascadeDepthLimit=2`. Configure a cascade that reaches the cascade depth limit. Also trigger fan-out deferral at depth 1.

Assert: cascade depth WARNING is logged independently of the fan-out WARNING; both appear in the log output; reducing `fanOutLimit` below `cascadeDepthLimit` does not suppress the cascade warning.

---

**`cascadeReportOrdering_fillsBeforeNextTriggerNew`** (design requirement — execution report ordering)

Arrange: two-level cascade. `CapturingSessionTransport` captures all events.

Assert: all `ExecType=FILL` events from sweep A appear before `ExecType=NEW` (trigger) for stop B; `ExecType=NEW` for stop B appears before any fills from stop B's sweep.

---

### `StopListNotionalGuardTest`

**Setup:** `StopList` with `stopTriggerMaxNotional=5_000_000`. `CapturingSessionTransport` for event capture. `CapturingMatchingEngine`.

---

**`notionalGuard_cancelsStop_whenNotionalExceedsCap`** (AC-ST-17)

Arrange: buy stop, `quantity=10_000`, triggered at `highPx=600` (estimated notional = 6,000,000 > 5,000,000).

Assert: no synthetic command submitted; one `ExecType=CANCELLED` event emitted with `ordRejReason=3`; stop pool entry reclaimed.

---

**`notionalGuard_allowsStop_whenNotionalBelowCap`** (AC-ST-18)

Arrange: buy stop, `quantity=8_000`, triggered at `highPx=600` (estimated notional = 4,800,000 < 5,000,000).

Assert: one synthetic command submitted; no cancellation event emitted.

---

**`notionalGuard_disabled_whenMaxNotionalIsZero`** (AC-ST-19)

Arrange: `stopTriggerMaxNotional=0`. Buy stop, `quantity=1_000_000`, triggered at `highPx=1_000_000`.

Assert: synthetic command submitted without any notional check; no cancellation event.

---

**`notionalGuard_usesTriggerPriceNotLimitPrice_forStopLimit`** (notional guard spec)

Arrange: `stopTriggerMaxNotional=5_000_000`. Stop-limit buy, `quantity=100`, `stopPrice=600`, `limitPrice=620`, triggered at `highPx=600` (estimated notional = 60,000 which is within cap).

Assert: synthetic command submitted (the guard uses `highPx=600`, not `limitPrice=620`).

---

**`notionalGuard_sellStop_usesLowPxAsTriggerPrice`** (design requirement — sell stop uses lowPx)

Arrange: `stopTriggerMaxNotional=5_000_000`. Sell stop, `quantity=10_000`, `stopPrice=600`, triggered when `lowPx=600` (notional = 6,000,000 > cap).

Assert: stop cancelled; `ExecType=CANCELLED` emitted.

---

### `StopListCancelReplaceTest`

**Setup:** `StopList` in Topology A mode. `CapturingSessionTransport`. `OrderManager` constructed with the stop list, a `StopEntryPool`, and an `OrderStatePool`.

---

**`cancelReplace_stopPxChange_resetsEntryNanos`** (AC-ST-11 — both priority modes)

Arrange: add buy stop, record `entry.entryNanos`. Apply `CANCEL_REPLACE` changing only `stopPrice`. Check under both `RESET_ON_ANY_CHANGE` and `PRESERVE_ON_DECREASE_ONLY` modes.

Assert: in both modes, `entryNanos` is reset; stop is removed from old price bucket and inserted into new price bucket; `ExecType=REPLACE` emitted.

---

**`cancelReplace_quantityDecreaseOnly_preservesEntryNanos_preserveMode`** (AC-ST-12)

Arrange: `cancelReplacePriority=PRESERVE_ON_DECREASE_ONLY`. Add buy stop with `quantity=100`. Apply `CANCEL_REPLACE` with `quantity=80` (no `StopPx` change).

Assert: `entryNanos` unchanged; stop remains in same price bucket; `ExecType=REPLACE` emitted.

---

**`cancelReplace_quantityDecreaseOnly_resetsEntryNanos_resetMode`** (AC-ST-12 — reset mode)

Arrange: `cancelReplacePriority=RESET_ON_ANY_CHANGE`. Apply same quantity decrease as above.

Assert: `entryNanos` reset; stop remains in same bucket (no price change); `ExecType=REPLACE` emitted.

---

**`cancelReplace_limitPxChange_resetsEntryNanos_inBothModes`** (AC-ST-20)

Arrange: stop-limit buy, `stopPrice=10200`, `limitPrice=10205`. Apply `CANCEL_REPLACE` changing only `limitPrice` to `10210` (no `StopPx` change, no quantity change). Test under both `PRESERVE_ON_DECREASE_ONLY` and `RESET_ON_ANY_CHANGE`.

Assert: in both modes, `entryNanos` is reset; stop remains in same `stopPrice` bucket; `ExecType=REPLACE` emitted; new `limitPrice=10210` is reflected in the updated `StopEntry`.

---

**`cancelReplace_quantityIncrease_resetsEntryNanos_preserveMode`** (AC-ST-12 inverse)

Arrange: `cancelReplacePriority=PRESERVE_ON_DECREASE_ONLY`. Apply `CANCEL_REPLACE` with `quantity=120` (increase from 100).

Assert: `entryNanos` reset (quantity increase is not a decrease-only scenario); `ExecType=REPLACE` emitted.

---

**`cancel_restingStop_removesFromStopListAndEmitsCancelled`** (cancel resting stop)

Arrange: add buy stop. Apply `CANCEL` command.

Assert: stop removed from `stopList`; `stopList.size() == 0`; `ExecType=CANCELLED` emitted; pool entry reclaimed.

---

**`cancelReplace_triggeredPartiallyFilledStopLimit_handledAsNormalClobCancel`** (AC-ST-23)

Arrange: stop-limit buy order triggered and partially filled — now resting as a `LIMIT` order in the CLOB book (i.e., `stopList` entry is `REMOVED`, `OrderState.orderType == LIMIT`). Apply `CANCEL_REPLACE`.

Assert: `OrderManager.process()` routes to CLOB cancel/replace path (not stop-list path); `ExecType=REPLACE` emitted; resting quantity updated; stop list is not consulted (size remains 0).

---

### `StopEntryPoolTest`

**`claim_and_release_roundtrip`**

Assert: `claim()` returns non-null; `available()` decrements; after `release()` and `reset()`, `available()` returns to initial value.

---

**`pool_exhaustion_returnsNull`**

Arrange: pool capacity=2; claim twice.

Assert: third `claim()` returns null.

---

**`released_entry_fieldsAreReset`**

Arrange: claim an entry; populate all fields; release back to pool; claim again.

Assert: all fields are zero/default on re-claim.

---

### `InstrumentProcessorStopTriggerTest`

**Setup:** Full `InstrumentProcessor` under test with a real `StopList`, a `CapturingMatchingEngine`, and a `CapturingSessionTransport`. `OrderManager` wired with both pools. Topology A (no sequencer).

---

**`acceptedStopOrder_emitsFirstExecTypeNew_withOriginalOrdType`** (AC-ST-05 — acceptance report)

Arrange: submit `commandType=NEW_ORDER`, `orderType=STOP`, `side=BUY` to `InstrumentProcessor`.

Assert: one `ExecType=NEW` event emitted to session transport; `ordType == STOP`; `leavesQty == quantity`; `cumQty == 0`; no synthetic command submitted to matching engine.

---

**`triggeredStopOrder_emitsSecondExecTypeNew_withConvertedOrdType`** (AC-ST-05 — trigger report)

Arrange: add buy stop. Drive a fill sweep that crosses the stop price.

Assert: two `ExecType=NEW` events total for the same `orderId`; first has `ordType=STOP`; second has `ordType=MARKET`; second event appears before any fill events from the triggered order's sweep.

---

**`triggeredStopMarket_isExemptFromPriceCollar`** (AC-ST-06)

Arrange: configure price-protection collar with `collarWidthBps > 0`. Add buy stop. Trigger.

Assert: synthetic command submitted to engine with a flag or order type indicating collar exemption; matching engine does not reject the order for collar violation. (Verify by checking the engine receives the command and the test double does not record a rejection event from the collar path.)

---

**`smpApplied_toTriggeredStop_usingSameAccountId`** (AC-ST-07)

Arrange: configure `SMP=CANCEL_AGGRESSIVE`. Add a resting sell limit with `accountId=42`. Add buy stop with `accountId=42`. Trigger the buy stop.

Assert: synthetic command carries `accountId=42`; matching engine produces `ExecType=CANCELLED` for the aggressive triggered buy (SMP match); no fill events emitted.

---

**`triggerExecTypeNew_emittedBefore_sweepFillReports`** (execution report ordering invariant)

Arrange: add buy stop with `stopPrice=100`. Place resting sells at 101, 102. Drive a fill sweep with `highPx=105`.

Assert: examining `capturingSessionTransport.events()` in order — the trigger `ExecType=NEW` for the stop order appears before any `ExecType=PARTIAL_FILL` or `ExecType=FILL` from the triggered order's sweep.

---

### `StopOrderTopologyBCTest`

**Setup:** `StopList` configured in Topology B/C mode using explicit `primaryRole` flag. `CapturingSequencerTransport` for the sequencer outbound. `CapturingSessionTransport` for session events. `InMemoryLeaseHolder`.

---

**`standby_doesNotSubmitSyntheticCommand_onTrigger`** (AC-ST-13)

Arrange: `StopList` with `primaryRole=false`. Add buy stop. Call `checkTriggers(highPx >= stopPx, ...)`.

Assert: `capturingSequencerTransport.sentCommands()` is empty; stop advances to `TRIGGERED_PENDING`; `stopList.getTriggeredPendingCount() == 1`.

---

**`standby_triggeredPendingStop_advancesToRemovedOnSyntheticCommandApplied`** (AC-ST-13 — sequencer log arrival)

Arrange: standby `StopList` with one stop in `TRIGGERED_PENDING`. Call `stopList.onSyntheticCommandApplied(orderId)`.

Assert: `getTriggeredPendingCount() == 0`; pool entry reclaimed.

---

**`primary_submitsInitialSyntheticCommand_andAdvancesToTriggeredPending`**

Arrange: `StopList` with `primaryRole=true`. Add buy stop. Trigger.

Assert: `capturingSequencerTransport.sentCommands()` has one entry; stop is in `TRIGGERED_PENDING`; `triggeredPendingCount == 1`.

---

**`failoverPromotion_flushesAllTriggeredPendingStops`** (AC-ST-14)

Arrange: `StopList` with `primaryRole=false` (standby). Trigger two stops; both advance to `TRIGGERED_PENDING`. Then call `stopList.flushTriggeredPending(capturingSequencerTransport, syntheticCommandTemplate)`.

Assert: two commands sent to `capturingSequencerTransport`; both commands have correct field values matching the original stop entries.

---

**`failoverPromotion_flushedCommands_inPriorityOrder`** (AC-ST-14 — priority ordering preserved on flush)

Arrange: two buy stops at `stopPx=100` and `stopPx=150`, both in `TRIGGERED_PENDING`. Call `flushTriggeredPending`.

Assert: command for `stopPx=100` precedes command for `stopPx=150` (ascending buy stop priority).

---

**`duplicateSyntheticCommand_rejectedIdempotently`** (AC-ST-15)

Arrange: `StopList` with stop in `TRIGGERED_PENDING`. Drive scenario where `OrderManager` receives the synthetic command but rejects it (order already in `WORKING` state). Call `stopList.onSyntheticCommandApplied(orderId)`.

Assert: `getTriggeredPendingCount() == 0`; pool entry reclaimed; no duplicate `ExecType=NEW` or fill events emitted; no exception thrown.

---

**`topologyA_triggeredPendingState_isTransient`** (AC-ST-16 — explicit state-machine verification)

Arrange: Topology A `StopList`. Add stop. During `checkTriggers`: observe that the stop enters `TRIGGERED_PENDING` and immediately advances to `REMOVED` within the same call (state is never observable as `TRIGGERED_PENDING` after `checkTriggers` returns).

Assert: after `checkTriggers` returns: `getTriggeredPendingCount() == 0`; `size() == 0`; entry returned to pool.

---

## Integration Tests

### `StopTriggerIntegrationTest`

Integration scope: `InstrumentProcessor` + real `StopList` + real `OrderManager` + `ClobMatchingEngine` + in-process transport fakes. No Spring context. No Chronicle Queue. `LeaseHolder` backed by `InMemoryLeaseManager`.

---

**`stopBuy_triggersAndFillsCompletely_endToEnd`**

Arrange: place a resting sell limit at price 100, qty 50. Submit a buy stop at `stopPrice=100`, qty=50. Submit an aggressive market sell that fills at price 100 (drives `highPx=100`).

Assert: session transport receives (in order): `ExecType=NEW` (stop acceptance), fill events for the aggressive sell, `ExecType=NEW` (stop trigger, `OrdType=MARKET`), `ExecType=FILL` for the triggered buy stop; order book is empty after all fills.

---

**`stopLimit_triggersAndRestsInBook_whenLimitNotMet`**

Arrange: no resting sells at or below the limit price. Submit stop-limit buy with `stopPrice=100`, `limitPrice=95`. Drive a fill sweep with `highPx=102`.

Assert: trigger `ExecType=NEW` emitted (`OrdType=LIMIT`, `Price=95`); order rests in bids book at price 95; book is not crossed.

---

**`cascadeTwoLevels_correctFillAndReportOrdering`**

Arrange: configure two buy stops — stop A at `stopPx=100`, stop B at `stopPx=105`. Place resting sells at multiple levels. Drive original aggressive sell that fills at 103 (`highPx=103`): triggers stop A (market buy). Stop A's sweep fills at 106 (`highPx=106`): triggers stop B.

Assert: full event sequence order: fills from original aggressive sell, trigger New(A), fills from stop A, trigger New(B), fills from stop B. No crossed book at any point.

---

**`standby_to_primary_failover_withTriggeredPendingStops`** (AC-ST-14 — integration)

Arrange: `InstrumentProcessor` starts as standby. Drive a fill sweep that triggers a buy stop; standby advances stop to `TRIGGERED_PENDING`, does not submit to sequencer. Simulate lease acquisition (call `flushTriggeredPending` path).

Assert: after promotion, synthetic command is submitted to sequencer transport; when that command is applied back via `onSyntheticCommandApplied`, `TRIGGERED_PENDING` count drops to zero; the subsequent fill events are correct.

---

**`cancelOnDisconnect_cancelsRestingStop`** (integration with Feature 008)

Arrange: add resting stop for session 5. Call `OrderManager.cancelAll(5)`.

Assert: stop removed from `StopList`; `ExecType=CANCELLED` emitted for the stop order; pool entry reclaimed.

---

## Performance Tests (JMH)

### `StopTriggerBenchmark`

Location: `market-matching/src/test/java/com/soliscode/market/matching/StopTriggerBenchmark.java`

Run command: `java -jar market-matching/target/benchmarks.jar StopTriggerBenchmark -f 1 -wi 5 -i 10`

All benchmarks operate in steady-state with pre-warmed JIT (5 warm-up iterations). Pool pre-populated to avoid pool-claim latency contamination.

---

**`checkTriggers_singleStop_noConvert`**

Measures `checkTriggers` cost when one stop is present but `highPx` is below the stop price (no trigger). Represents the common hot path case.

Target: < 100 ns (single cache-hot iteration over `SortedLongKeyMap`).

---

**`checkTriggers_singleStopTriggered_topologyA`**

Measures end-to-end cost of `checkTriggers` triggering one buy stop: stop identified, trigger event written to SPSC (captured by `CapturingSessionTransport` to prevent I/O), synthetic command submitted to `CapturingMatchingEngine`.

Target: < 500 ns per trigger on a warm JIT, single core, no GC pressure.

---

**`checkTriggers_tenStopsTriggered_topologyA`**

Measures `checkTriggers` with 10 buy stops at the same price level all triggering simultaneously (fan-out = 10 < default limit). No cascade.

Target: < 2,000 ns total (≤ 200 ns per stop amortised).

---

**`checkTriggers_fanOutAtLimit`**

`fanOutLimit=50`. Benchmark with exactly 50 stops at one price level. Measures worst-case single-level fan-out processing.

Target: confirm throughput does not degrade super-linearly relative to single-stop baseline; per-stop cost should remain < 200 ns.

---

**`checkTriggers_allocationFree_topologyBC`** (N-03 validation)

Verify allocation-free behaviour of `checkTriggers` in a Topology B/C standby scenario (no `engine.submit()` call; stops advance to `TRIGGERED_PENDING` only). Use JMH `-prof gc` to confirm `gc.alloc.rate.norm` is 0 bytes per operation in steady state.

---

**`stopList_add_and_remove_throughput`**

Measures `stopList.add()` + `stopList.remove()` round-trip cost. Baseline for stop order lifecycle overhead.

Target: < 200 ns per add+remove at steady state with pre-allocated pools.

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Category |
|-------|-----------|----------------|----------|
| AC-ST-01 | `StopListTriggerTest` | `buyStop_triggersWhen_highPxGreaterThanOrEqualToStopPx`, `buyStop_doesNotTrigger_when_highPxBelowStopPx` | Unit |
| AC-ST-02 | `StopListTriggerTest` | `sellStop_triggersWhen_lowPxLessThanOrEqualToStopPx`, `sellStop_doesNotTrigger_when_lowPxAboveStopPx` | Unit |
| AC-ST-03 | `StopListTriggerTest` | `triggeredStop_convertsToMarketOrder` | Unit |
| AC-ST-04 | `StopListTriggerTest` | `triggeredStopLimit_convertsToLimitOrder` | Unit |
| AC-ST-05 | `InstrumentProcessorStopTriggerTest` | `acceptedStopOrder_emitsFirstExecTypeNew_withOriginalOrdType`, `triggeredStopOrder_emitsSecondExecTypeNew_withConvertedOrdType` | Unit |
| AC-ST-06 | `InstrumentProcessorStopTriggerTest` | `triggeredStopMarket_isExemptFromPriceCollar` | Unit |
| AC-ST-07 | `InstrumentProcessorStopTriggerTest` | `smpApplied_toTriggeredStop_usingSameAccountId` | Unit |
| AC-ST-08 | `StopListTriggerTest` | `buyStops_resubmitted_in_ascendingStopPriceOrder`, `buyStops_fifoWithinPriceLevel` | Unit |
| AC-ST-09 | `StopListTriggerTest` | `sellStops_resubmitted_in_descendingStopPriceOrder` | Unit |
| AC-ST-10 | `StopListCascadeTest` | `cascadeDepthLimit_defersRemainingStops`, `cascadeDepthLimit_doesNotAffectOriginalTriggerLevel` | Unit |
| AC-ST-11 | `StopListCancelReplaceTest` | `cancelReplace_stopPxChange_resetsEntryNanos` | Unit |
| AC-ST-12 | `StopListCancelReplaceTest` | `cancelReplace_quantityDecreaseOnly_preservesEntryNanos_preserveMode`, `cancelReplace_quantityDecreaseOnly_resetsEntryNanos_resetMode`, `cancelReplace_quantityIncrease_resetsEntryNanos_preserveMode` | Unit |
| AC-ST-13 | `StopOrderTopologyBCTest`, `StopTriggerIntegrationTest` | `standby_doesNotSubmitSyntheticCommand_onTrigger`, `standby_triggeredPendingStop_advancesToRemovedOnSyntheticCommandApplied` | Unit + Integration |
| AC-ST-14 | `StopOrderTopologyBCTest`, `StopTriggerIntegrationTest` | `failoverPromotion_flushesAllTriggeredPendingStops`, `failoverPromotion_flushedCommands_inPriorityOrder`, `standby_to_primary_failover_withTriggeredPendingStops` | Unit + Integration |
| AC-ST-15 | `StopOrderTopologyBCTest` | `duplicateSyntheticCommand_rejectedIdempotently` | Unit |
| AC-ST-16 | `StopListTriggerTest`, `StopOrderTopologyBCTest` | `topologyA_triggeredPending_immediatelyAdvancesToRemoved`, `topologyA_triggeredPendingState_isTransient` | Unit |
| AC-ST-17 | `StopListNotionalGuardTest` | `notionalGuard_cancelsStop_whenNotionalExceedsCap`, `notionalGuard_sellStop_usesLowPxAsTriggerPrice` | Unit |
| AC-ST-18 | `StopListNotionalGuardTest` | `notionalGuard_allowsStop_whenNotionalBelowCap` | Unit |
| AC-ST-19 | `StopListNotionalGuardTest` | `notionalGuard_disabled_whenMaxNotionalIsZero` | Unit |
| AC-ST-20 | `StopListCancelReplaceTest` | `cancelReplace_limitPxChange_resetsEntryNanos_inBothModes` | Unit |
| AC-ST-21 | `StopListCascadeTest` | `fanOutLimit_defersExcessStopsAtSamePriceLevel`, `fanOutLimit_deferredStops_triggerOnNextQualifyingFill` | Unit |
| AC-ST-22 | `StopListCascadeTest` | `fanOutAndCascadeDepthLimits_areIndependent` | Unit |
| AC-ST-23 | `StopListCancelReplaceTest` | `cancelReplace_triggeredPartiallyFilledStopLimit_handledAsNormalClobCancel` | Unit |

---

## Test Configuration

### Build integration

All unit and integration test classes live in `market-matching/src/test/java/com/soliscode/market/matching/`. JMH benchmarks live in `market-matching/src/test/java/com/soliscode/market/matching/bench/` and are excluded from the `test` phase via a Maven Surefire exclude pattern. The benchmark shaded JAR is produced by the existing `maven-shade-plugin` configuration in `market-matching/pom.xml`.

Run unit tests only:

```bash
mvn test -pl market-matching
```

Run a single test class:

```bash
mvn test -pl market-matching -Dtest=StopListTriggerTest
```

Run benchmarks after package:

```bash
java -jar market-matching/target/benchmarks.jar StopTriggerBenchmark -f 1 -wi 5 -i 10
```

### Pool sizing for tests

All unit tests use a `StopEntryPool` with capacity 256. This is large enough to avoid exhaustion in any single test scenario. Tests that explicitly exercise exhaustion (none specified above, but covered by `StopEntryPoolTest`) use a capacity of 2 to force the boundary condition cheaply.

### JUnit 5 annotations

- `@Tag("unit")` on all unit test classes
- `@Tag("integration")` on `StopTriggerIntegrationTest`
- No `@SpringBootTest` on any test in `market-matching` — the module is annotation-free by design (layer isolation law)

### Deterministic time

`entryNanos` values in test fixtures are set explicitly (not via `System.nanoTime()`) to guarantee stable FIFO ordering in priority tests. Example: first stop uses `entryNanos=1000`, second uses `entryNanos=2000`.

### Asserting logged warnings

The cascade depth limit and fan-out limit paths emit WARNING-level log messages. Tests in `StopListCascadeTest` use a Log4j2 test appender (e.g. `ListAppender` configured via `log4j2-test.xml`) to capture log events without file I/O. The assertion checks that a WARNING with the expected instrument ID and deferred count substring appears.

---

## Gaps and Risks

| # | Gap / Risk | Severity | Mitigation |
|---|-----------|----------|------------|
| 1 | **Auction-uncross trigger path not directly unit-tested.** The `checkTriggers(auctionPx, auctionPx, depth=1)` call from `InstrumentProcessor` after an auction uncross is specified in design.md but no dedicated test class covers this path. The interaction with Feature 016 is deferred to that feature's test design. | Medium | Add `auctionUncross_triggersStopsAtAuctionPrice` to `StopTriggerIntegrationTest` when Feature 016 is implemented; note the dependency here so it is not forgotten. |
| 2 | **Halt-time `TRIGGERED_PENDING` stop behaviour (Topology B/C) is not tested.** design.md §TRIGGERED_PENDING Stops at Halt Time specifies that pending stops are handled identically to the failover promotion path when a halt command arrives. No test covers this ordering. | Medium | Add a test in `StopOrderTopologyBCTest`: submit a halt command while a stop is in `TRIGGERED_PENDING`; verify the synthetic command is applied before new order commands after resumption. |
| 3 | **`SnapshotWriter` / `SnapshotLoader` stop-list persistence not tested here.** Feature 009 owns snapshot testing; however, the requirement that `TRIGGERED_PENDING` entries survive a snapshot round-trip (so failover promotion after a crash can re-flush them) creates a correctness dependency. | High | Coordinate with the Feature 009 test design to include a test: snapshot a `StopList` with entries in `TRIGGERED_PENDING`, load the snapshot, verify `flushTriggeredPending` re-submits correctly. |
| 4 | **Triggered stop-market into empty book produces `ExecType=CANCELLED` (not `ExecType=REJECTED`).** This requirement (requirements.md edge case) is not covered by an explicit test in this design. A triggered stop always emits the trigger `ExecType=NEW` first; if the book is empty, `ClobMatchingEngine` cancels the residual. | Low | Add `triggeredStopMarket_intoEmptyBook_emitsCancelledNotRejected` to `InstrumentProcessorStopTriggerTest`. |
| 5 | **`TRIGGERED_PENDING` metric counter thread-safety.** `deferredStopCount` and `triggeredPendingCount` are written on the matching thread and read by the `MetricsReporter` thread. The design specifies Agrona volatile-safe counter protocol; the test design does not include a concurrency stress test for this. | Low | Verify via code review that counter writes use `CountersManager.setCounterValue()` (volatile write) not a plain field write. Add a comment in the test class referencing this constraint. |
| 6 | **`cancelAll(sessionId)` covering stop orders is tested via `StopTriggerIntegrationTest.cancelOnDisconnect_cancelsRestingStop` but only for one stop.** If the session has multiple stops at different price levels, the iteration must visit all. | Low | Extend the integration test to add three stops for the same session at different price levels; assert all three are cancelled. |
| 7 | **Worst-case burst JMH benchmark** (fan-out × cascade depth = 400) is not explicitly benchmarked. The existing benchmarks cover single-stop and 10-stop scenarios. The 400-submission case may surface unexpected latency cliffs. | Medium | Add `checkTriggers_worstCaseBurst_400Submissions` JMH benchmark; target: < 100 µs total (250 ns per synthetic submit × 400). |
