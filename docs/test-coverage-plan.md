# System Test Coverage Plan

Persistent plan for closing gaps in `market-system-tests` identified during the
2026-04-07 review of the suite under
[market-system-tests/src/test/java/com/soliscode/market/systemtest/](../market-system-tests/src/test/java/com/soliscode/market/systemtest/).

For each phase, the plan lists:
- **Unit-test prerequisites** — component-level tests that should exist (or be
  added) before the system test is written. These verify the building blocks in
  isolation so that a system-test failure points at integration glue rather than
  internal logic bugs.
- **System tests** — the end-to-end scenarios to add, with a one-line
  description of intent and the FIX/admin/MD interactions involved.
- **Design doc updates** — the system-design and tech-design files that need
  acceptance-criteria changes to stay in sync with the new tests. See the
  convention below.

## Design doc update convention

Every test added by this plan must be reflected in the corresponding feature's
design docs so requirements, code, and tests stay in lockstep:

1. **System-design requirements** —
   `docs/system-design/features/NNN-<feature>/requirements.md`
   - If the new test verifies behavior already covered by an existing
     `AC-XX-NN` row, change its **Test Type** column from `Unit` to
     `System` (or add `System` alongside `Integration`) and add a footnote
     pointing to the new test method.
   - If the test covers behavior not currently listed, **add a new
     `AC-XX-NN` row** with `Test Type = System` and a one-line criterion.
     Increment the next AC number for that feature.
2. **Tech-design AC mapping** —
   `docs/tech-design/features/NNN-<feature>.md` (Acceptance Criteria Mapping
   section)
   - Add or update the row for the AC ID introduced/changed above so the
     "Implementation Point" column references the class and method the test
     exercises.
3. **Tech-design test inventory** —
   `docs/tech-design/features/NNN-<feature>-tests.md` (Test Class Inventory
   table)
   - Add a row for each new system test class with module
     `market-system-tests`, category `System`, and the primary SUT.
   - Add rows for any new unit-test classes called out in the
     "Unit-test prerequisites" section, with the correct module and SUT.
4. **Progress log** — append a one-line entry to
   [docs/progress.md](progress.md) when the phase is closed, naming the
   features whose AC tables were touched.

When a feature has no `requirements.md` or `tech-design/features/NNN.md`
because the implementation pre-dates that convention, create the missing AC
rows in whichever file exists, and note the gap in the phase entry below.

The phases are ordered so that each phase depends only on features whose
component code (not just design) already exists in the tree. Phases with
missing or partial implementation are pushed to the end and explicitly flagged.

---

## Ordering principles

1. **Already-implemented features first.** Avoid spending effort writing system
   tests against code that may still change shape. Verify shipped features have
   regression coverage before reaching for unimplemented ones.
2. **Foundational features before features that compose them.** Trading-state
   transitions are a prerequisite for auctions, kill switch, and EOD; SMP is a
   prerequisite for cross-firm tests; TIF is a prerequisite for GTD/EOD.
3. **High blast radius first.** Kill switch, halts, and CoD are operational
   safety nets — gaps here are the most damaging in production.
4. **Cheap tests before expensive ones.** Single-session, single-instrument
   scenarios go before multi-session/multi-shard/HA scenarios.
5. **Group by component owner.** When several gaps touch the same module, batch
   them so the dev environment context (and recompile cycles) are reused.

---

## Phase 1 — Protocol invariants on the existing happy path

These extend tests for features that already have substantial implementation
and are exercised by the current suite. They are the cheapest wins and most
likely to expose lingering bugs.

### 1.1 Self-Match Prevention (SMP)
**Implementation:** `SelfMatchPrevention`, `SelfMatchPreventionKey` enums and
the `isSmpBlocked` / sweep-side handling in `ClobMatchingEngine`. Currently
configured but **not exercised by any test**.

**Unit tests to add (market-matching):**
- `ClobMatchingEngineSmpTest` covering each `SelfMatchPrevention` mode
  (`CANCEL_RESTING`, `CANCEL_AGGRESSIVE`, `CANCEL_BOTH`) at both
  `ACCOUNT` and `FIRM` granularity. Verify resting cancel events are emitted,
  the aggressor is or is not stopped, and pool releases are correct.
- `OrderManagerSmpTest` to verify `OrderState` is removed and indexes updated
  on SMP-driven cancellations.

**System tests to add:** `SelfMatchPreventionSystemTest`
- `cancelRestingMode_cancelsRestingOrderAndFillsAggressor`
- `cancelAggressiveMode_cancelsAggressorLeavesRestingIntact`
- `cancelBothMode_cancelsBothSides`
- `smpKeyAccount_doesNotMatchSameFirmDifferentAccount`
- `smpKeyFirm_blocksAcrossAccountsInSameFirm`
- `smpDoesNotInterfereWithThirdParty` (third firm fills normally)

**Design doc updates:**
- SMP is currently absent from the per-feature folders. Decide whether to
  introduce a new feature folder
  `docs/system-design/features/030-self-match-prevention/` (with
  `requirements.md` + `design.md`) or fold ACs into Feature 001
  (`001-clob-matching-engine`). Recommend a new folder so SMP has its own
  requirements document.
- Add ACs `AC-SMP-01..06` covering the six system-test scenarios
  (`Test Type = System`) plus `AC-SMP-07/08` for the unit-level mode and key
  combinatorics.
- Create `docs/tech-design/features/030-self-match-prevention.md` with the
  AC mapping, pointing to `ClobMatchingEngine.isSmpBlocked` /
  `sweepOppositeBook` and the relevant `SelfMatchPrevention*` enum classes.
- Create `docs/tech-design/features/030-self-match-prevention-tests.md` with
  rows for `ClobMatchingEngineSmpTest`, `OrderManagerSmpTest`, and
  `SelfMatchPreventionSystemTest`.

### 1.2 Time-in-Force lifecycle (Day, GTC, GTD)
**Implementation:** `GtdExpiryMonitor` exists in market-session.

**Unit tests to add:**
- `GtdExpiryMonitorTest` (does not exist) — schedule registration, expiry
  trigger fires `CancelAll`, multiple expiries in correct order, monitor
  reset on order cancel.
- Extend `OrderContextStoreTest` to assert `gtdExpireAt` is preserved
  through cancel/replace.

**System tests to add:** `TimeInForceSystemTest`
- `dayOrder_cancelledAtEndOfDay` (uses `TopologyASystemTest` with manual
  clock advance)
- `gtcOrder_persistsAcrossSessionDisconnect`
- `gtdOrder_expiresAtScheduledTime`
- `gtdOrder_pastExpiryRejectedAtSubmission` (already implied by validator;
  add explicit happy and sad cases)
- `gtdOrder_cancelledManuallyBeforeExpiry_doesNotFireMonitor`

**Design doc updates:**
- TIF lifecycle is split between Feature 002 (order lifecycle) and Feature
  029 (EOD). Add ACs to whichever requirements document already names the
  TIF rule:
  - `docs/system-design/features/002-order-lifecycle/requirements.md` —
    add `AC-OL-NN` rows for `dayOrderCancelledAtEod`,
    `gtcSurvivesDisconnect`, `gtdExpiresAtScheduledTime`,
    `gtdPastExpiryRejected`, `gtdCancelClearsMonitor`. Mark as
    `Test Type = System`.
  - `docs/system-design/features/029-end-of-day-processing/requirements.md`
    — cross-reference `dayOrderCancelledAtEod` from the EOD AC table so
    both features point at the same system test.
- `docs/tech-design/features/002-order-lifecycle.md` AC mapping —
  add rows linking the new ACs to `GtdExpiryMonitor.scheduleExpiry`,
  `OrderContextStore.put`, and `OrderManager.cancelAllForSession`.
- `docs/tech-design/features/002-order-lifecycle-tests.md` and
  `029-end-of-day-processing-tests.md` — add `GtdExpiryMonitorTest` and
  `TimeInForceSystemTest` to their inventory tables.

### 1.3 Stop-order coverage extensions
**Implementation:** `StopList` + `processTriggers` in `InstrumentProcessor`
(now wired up by Phase 0 fix). Currently only tests buy-stop-limit trigger.

**Unit tests to add:**
- Extend `StopListTest` with: sell stop trigger via `lowPx`, cascade with
  depth-limit hit, cancel of a `RESTING` entry, cancel of a
  `TRIGGERED_PENDING` entry.
- `InstrumentProcessorStopTest` (does not exist) — verifies the
  processor's trigger loop dispatches synthetic `MatchingCommand`s with the
  right OrderType for STOP vs STOP_LIMIT.

**System tests to add (extend `StopOrderSystemTest`):**
- `sellStopTriggersOnPriceFall`
- `stopMarketOrderTriggersAndExecutesImmediately`
- `cascadeTrigger_oneStopTriggersAnother`
- `cancelStopOrderWhileRestingInStopList`
- `stopOrderRejected_whenStopPxOnWrongSideOfLast` (sanity guard)

**Design doc updates:**
- `docs/system-design/features/007-stop-order-trigger/requirements.md` —
  add ACs for sell-stop trigger, stop-market trigger, cascade trigger
  bounded by `cascadeDepthLimit`, and stop-list cancel; mark
  `Test Type = System` for the system tests and `Unit` for the new
  StopList cases.
- `docs/tech-design/features/007-stop-order-trigger.md` AC mapping —
  add rows pointing to `InstrumentProcessor.processTriggers` (cascade depth
  guard), `OrderManager.cancelOrderFromBook` (stop-list cancel branch), and
  `StopList.checkTriggers` (sell-side path).
- `docs/tech-design/features/007-stop-order-trigger-tests.md` — add rows
  for `InstrumentProcessorStopTest` and the extended
  `StopOrderSystemTest` methods.

### 1.4 FIX session edge cases
**Implementation:** QFJ-driven; some behavior is library-provided but
session-layer hooks need verification.

**Unit tests to add:**
- `MarketAcceptorTest` (does not exist) — synthetic `fromAdmin` calls for
  Reject (35=3), TestRequest, ResendRequest, SequenceReset.
- Extend `SessionHandlerCancelReplaceTest` to assert business-message
  rejects are emitted via `BusinessMessageReject` (35=j) for malformed
  app-level messages.

**System tests to add:** `FixSessionEdgeCaseSystemTest`
- `resendRequest_replaysMissedExecutionReports`
- `sequenceResetGapFill_advancesNextExpectedSeqNo`
- `heartbeatTimeout_disconnectsSession`
- `logonRejectedForUnknownSenderCompId`
- `malformedNewOrderSingle_producesBusinessMessageReject`

**Design doc updates:**
- `docs/system-design/features/005-fix-session/requirements.md` — add
  ACs for resend-request handling, sequence-reset gap fill, heartbeat
  timeout, unknown-sender logon reject, and `BusinessMessageReject`
  emission. Mark `Test Type = System`. Note where QFJ-supplied behavior
  is being asserted vs our own session glue.
- `docs/tech-design/features/005-fix-session.md` AC mapping — link the
  new ACs to `MarketAcceptor.fromAdmin`, `SessionHandler.processInbound`,
  and the `BusinessMessageRejectFactory` (or equivalent) used by the
  rejection callback.
- `docs/tech-design/features/005-fix-session-tests.md` — add rows for
  `MarketAcceptorTest` and `FixSessionEdgeCaseSystemTest`.

### 1.5 Pre-trade-check completeness
**Implementation:** `PreTradeValidator` (well-tested at unit level); only some
paths reach the system suite.

**Unit tests to add:** none (the per-step validator tests already exist).

**System tests to add:** extend `PreTradeCheckSystemTest`
- `transactTimeStaleRejected`
- `transactTimeFutureSkewRejected`
- `unknownSymbolRejected`
- `handlInstNonAutomatedRejected`
- `unsupportedTimeInForceRejected`
- `lotSizeViolationRejected`
- `participantNotAuthorizedForInstrumentRejected`
- `rejectionTextPresent_inTag58` (any rejection round-trip)

**Design doc updates:**
- `docs/system-design/features/004-pre-trade-checks/requirements.md` —
  most of these rules already have ACs (`AC-PT-NN`). For each one, change
  the `Test Type` column from `Unit` to `Unit + System` and add a footnote
  with the new test method name. Add a new AC row for
  `rejectionTextPresent_inTag58` if no equivalent exists.
- `docs/tech-design/features/004-pre-trade-checks.md` AC mapping — no
  new implementation points; verify the existing rows still match the
  validator step numbers (the iceberg-IOC/FOK addition from the recent
  bug fix may need a new row pointing to the updated step 22).
- `docs/tech-design/features/004-pre-trade-checks-tests.md` — add a row
  for the extended `PreTradeCheckSystemTest` methods (one row covering
  all extension methods is fine; reference them in the description).

---

## Phase 2 — Trading state machine and operational controls

These are foundational for everything in Phases 3 and 4, and they touch
features whose absence is the riskiest in production.

### 2.1 Trading state transitions
**Implementation:** `InstrumentStateStore`, `MarketStateManager`,
`InstrumentProcessor.handleStateTransition`. State-cache and store are unit
tested in isolation; the **end-to-end transition** through the matching
processor is not.

**Unit tests to add:**
- `InstrumentProcessorStateTransitionTest` — submit a `STATE_TRANSITION`
  command, verify book frozen, verify rejection of new orders, verify
  pending transition deferred during AUCTION uncrossing.

**System tests to add:** `TradingStateSystemTest`
- `continuousToHaltedRejectsNewOrdersAllowsCancels`
- `haltedToContinuousResumesOrderEntry`
- `singleInstrumentSuspended_doesNotAffectOther` (multi-instrument)
- `closedStateRejectsAllOrderEntry`
- `restingOrdersSurviveTransitionFromContinuousToHalted`

**Design doc updates:**
- `docs/system-design/features/016-market-phases-auctions/requirements.md`
  — promote existing AC rows for HALT/RESUME/SUSPEND from `Integration`
  to include `System`, and add a new `AC-MP-NN` row for
  `restingOrdersSurviveTransitionFromContinuousToHalted` if not already
  covered.
- `docs/tech-design/features/016-market-phases-auctions.md` AC mapping —
  add rows pointing to `InstrumentProcessor.handleStateTransition`,
  `InstrumentStateStore.transition`, and the
  `pre-order state guard` block in `processCommand`.
- `docs/tech-design/features/016-market-phases-auctions-tests.md` — add
  rows for `InstrumentProcessorStateTransitionTest` and
  `TradingStateSystemTest`.

### 2.2 Kill switch (Feature 020)
**Implementation:** `KillSwitchRegistry`, `KillSwitchNotifier`,
`OrderManager.cancelAllForSession/Firm/Account`,
`AdminCommandProcessor`. Registry has unit tests; the cancel-cascade does not.

**Unit tests to add:**
- `OrderManagerKillSwitchCancelTest` — populate orders across multiple
  sessions/firms/accounts; invoke each `cancelAllFor*`; verify the right
  orders are cancelled, indexes are emptied, and pool entries are released.
- `AdminCommandProcessorKillSwitchTest` — `KILL_SWITCH_*` admin commands
  fan out to all `InstrumentProcessor`s.

**System tests to add:** `KillSwitchSystemTest`
- `killSwitchSession_blocksNewOrders_allowsCancels`
- `killSwitchFirm_cancelsAllOpenFirmOrders_acrossSessions`
- `killSwitchAccount_cancelsAllOpenAccountOrders`
- `killSwitchLiftRestoresOrderEntry`
- `killSwitchDoesNotAffectOtherFirms`

**Design doc updates:**
- `docs/system-design/features/020-kill-switch/requirements.md` — the
  AC table is well populated. For each of `AC-KS-01`, `AC-KS-02`,
  `AC-KS-04`, `AC-KS-05`, `AC-KS-06`, `AC-KS-10`, change `Test Type` from
  `Integration` to `Integration + System` and add a footnote naming the
  matching `KillSwitchSystemTest` method. Add a new AC for
  `killSwitchDoesNotAffectOtherFirms` if no equivalent isolation AC
  exists.
- `docs/tech-design/features/020-kill-switch.md` — no implementation
  changes; verify the AC mapping rows still match
  `OrderManager.cancelAllForSession/Firm/Account` and the
  `KillSwitchRegistry.isBlocked` call site in `PreTradeValidator` step 0.
- `docs/tech-design/features/020-kill-switch-tests.md` — promote
  the existing `KillSwitch*IntegrationTest` rows or add separate
  `KillSwitchSystemTest` row in the inventory; add
  `OrderManagerKillSwitchCancelTest` and
  `AdminCommandProcessorKillSwitchTest` rows.

### 2.3 Cancel-on-disconnect coverage extensions
**Implementation:** `CancelOnDisconnectHandler`, `PendingCancelAllRegistry`.
Existing tests cover the happy path post Phase 0 fixes.

**Unit tests to add:**
- `PendingCancelAllRegistryTest` (exists) — add a case for
  reconnection blocked until `decrementAndClearIfZero` reaches zero.

**System tests to add (extend `CancelOnDisconnectSystemTest`):**
- `sessionWithCodDisabled_keepsOrdersAfterDisconnect`
- `reconnectBlockedUntilCancelAllCompletes`
- `mixedCodSessions_onlyCodSessionsCancelled`

**Design doc updates:**
- `docs/system-design/features/008-cancel-on-disconnect/requirements.md`
  — add ACs for the disabled-session pass-through, the reconnection-block
  semantics, and mixed-CoD isolation. Mark `Test Type = System`.
- `docs/tech-design/features/008-cancel-on-disconnect.md` AC mapping —
  add rows for `ParticipantRegistry.ParticipantInfo.cancelOnDisconnect`,
  `PendingCancelAllRegistry.register`, and the
  `MarketAcceptor.onLogon` reconnect-block check.
- `docs/tech-design/features/008-cancel-on-disconnect-tests.md` — add
  rows for the new methods on the existing test class (or list them as
  AC references).

---

## Phase 3 — Order lifecycle and matching extensions

Builds on Phase 1/2. These are the remaining gaps in features the suite
already covers.

### 3.1 Order cancel/replace edge cases
**Implementation:** `OrderManager.processCancelReplace`,
`ClobMatchingEngine.processCancelReplace` (post Phase 0 fixes).

**Unit tests to add:**
- `OrderManagerCancelReplacePriceCrossTest` — replace a resting buy upward
  to a price that crosses the book; verify the engine sweeps and emits
  fills + Replace.
- `OrderManagerCancelReplaceSideChangeTest` — verify side change is
  rejected at FIXTranslator level.
- `OrderManagerCancelReplaceStopOrderTest` — amend `StopPx` of a resting
  stop order before trigger.

**System tests to add (extend `OrderCancelReplaceSystemTest`):**
- `cancelReplacePriceUpCrossesBookAndFills`
- `cancelReplaceSideChangeRejected`
- `cancelReplaceStopPxBeforeTrigger`
- `cancelReplaceTifChange_dayToGtc_acceptedOrRejected_perRules`
- `cancelOfStopOrderInStopList_acknowledged`

**Design doc updates:**
- `docs/system-design/features/002-order-lifecycle/requirements.md` —
  add ACs for the price-up cross case (the recent Phase 0 fix to
  `processCancelReplace` introduced this code path; it must have an AC),
  the side-change rejection, the StopPx amendment, and the TIF amendment
  rules. Mark `Test Type = Unit + System`.
- `docs/tech-design/features/002-order-lifecycle.md` AC mapping — add
  rows for the new ACs pointing to `OrderManager.processCancelReplace`
  (priority-preserve and remove+resubmit branches), `FIXTranslator`
  side-change rejection, and `OrderManager.cancelOrderFromBook`
  (stop-list path).
- `docs/tech-design/features/002-order-lifecycle-tests.md` — add rows
  for the three new unit tests and the extended system test methods.

### 3.2 Iceberg priority modes and refill semantics
**Implementation:** `IcebergPriorityMode`, `processPendingRefills` in
`ClobMatchingEngine`. `IcebergRefillTest` covers basic refill.

**Unit tests to add:**
- `IcebergPriorityModeSamePriorityTest` — refill keeps queue position.
- `IcebergPriorityModeDisplayFirstTest` — refill goes to back of queue.
- `IcebergFinalClipTest` — hidden < display on the last refill.

**System tests to add (extend `IcebergOrderSystemTest`):**
- `icebergRefill_samePriority_keepsQueuePosition`
- `icebergRefill_displayFirst_losesPriority`
- `icebergFinalClipSmallerThanDisplay`
- `icebergCrossingOnEntryPartialFillsResidualRestsAsIceberg`
- `icebergBelowMinDisplayQty_rejected`

**Design doc updates:**
- `docs/system-design/features/023-iceberg-orders/requirements.md` —
  add explicit ACs for both priority modes
  (`SAME_PRIORITY` vs `DISPLAY_FIRST`), the final-clip case, the
  cross-on-entry case, and the `minDisplayQty` reject. Mark
  `Test Type = Unit + System`. The IOC/FOK/Market reject ACs already
  exist; no change needed there.
- `docs/tech-design/features/023-iceberg-orders.md` AC mapping —
  add rows for `ClobMatchingEngine.processPendingRefills`,
  `sweepOppositeBook` refill branch, and the
  `PreTradeValidator` step 22 minDisplayQty check.
- `docs/tech-design/features/023-iceberg-orders-tests.md` — add rows
  for the three new priority/refill unit tests and the system-test
  extensions.

### 3.3 MinQty multi-level and resting MinQty
**Implementation:** rule MQ-3, MQ-4 in `ClobMatchingEngine.sweepOppositeBook`.
`MinQtyMultiLevelTest` exists at unit level.

**Unit tests to add:** none (already covered).

**System tests to add (extend `MinQtyOrderSystemTest`):**
- `minQtySatisfiedByCumulativeMultipleRestingOrders`
- `restingMinQtySkippedByAggressorBelowThreshold`
- `cancelReplaceWithMinQty_preservesMinQty`

**Design doc updates:**
- `docs/system-design/features/024-minimum-quantity-orders/requirements.md`
  — add ACs for the cumulative multi-resting case and the resting-side
  MinQty enforcement (rules MQ-3 and MQ-4 combined). Confirm the existing
  AC for the ‘locked book is acceptable’ outcome from the recent fix is
  present; if not, add it. Mark `Test Type = Unit + System`.
- `docs/tech-design/features/024-minimum-quantity-orders.md` AC mapping —
  add rows pointing to `ClobMatchingEngine.sweepOppositeBook` (MQ-3, MQ-4
  branches) and `verifyNotCrossed` (locked book allowed).
- `docs/tech-design/features/024-minimum-quantity-orders-tests.md` — add
  rows for the system-test extensions.

---

## Phase 4 — Market data plane

Builds on Phase 1 (basic snapshot) and Phase 2 (trading state).

### 4.1 Market data subscribe/unsubscribe lifecycle
**Implementation:** `MarketDataFIXAcceptor`, `SubscriptionRegistry`,
`DepthCacheStore`. Subscription registry is unit-tested; the FIX request
handling is not.

**Unit tests to add:**
- `MarketDataFIXAcceptorRequestTest` — handle `MarketDataRequest` (35=V)
  for subscribe/unsubscribe; reject unknown symbol with 35=Y.

**System tests to add:** `MarketDataLifecycleSystemTest`
- `subscribeReceivesInitialSnapshotImmediately`
- `unsubscribeStopsFurtherSnapshots`
- `multipleSymbolsSimultaneousIsolatedStreams`
- `subscribeUnknownSymbolMarketDataRequestReject`
- `emptyBookSnapshotPublished`
- `aggregationAcrossOrdersAtSamePriceLevel`

**Design doc updates:**
- `docs/system-design/features/006-market-data/requirements.md` — add
  ACs for subscribe/unsubscribe, multi-symbol isolation, unknown-symbol
  reject (35=Y), empty-book snapshot, and same-level aggregation. Mark
  `Test Type = Unit + System`.
- `docs/tech-design/features/006-market-data.md` AC mapping — add rows
  pointing to `MarketDataFIXAcceptor.fromApp` (request handling),
  `SubscriptionRegistry.add/remove`, and `OrderBook.depthSnapshot`
  (aggregation).
- `docs/tech-design/features/006-market-data-tests.md` — add rows for
  `MarketDataFIXAcceptorRequestTest` and `MarketDataLifecycleSystemTest`.

### 4.2 Incremental market data (Feature 026)
**Implementation status:** **Not present** — `grep -r MarketDataIncrementalRefresh`
in `market-marketdata` returns no hits. Feature 026 design exists but no
production code.

**Action:** Defer system tests until implementation lands. Track as
"awaiting implementation" in this plan rather than scheduling now.

**Design doc updates (when impl lands):** the existing
`docs/system-design/features/026-incremental-market-data/requirements.md`
ACs probably already enumerate the scenarios; only the `Test Type` column
will need to be flipped from `Integration` to include `System`, and the
tech-design AC mapping will need to point to the new
`IncrementalRefreshPublisher` (or equivalent) class.

---

## Phase 5 — Risk, fat finger, rate limiting

These features have implementation but only narrow validator-level coverage.

### 5.1 Pre-trade risk limits (Feature 018)
**Implementation:** `PreTradeValidator` risk path,
`OpenOrderTracker`, `FirmOpenOrderTracker`, `LimitResolver`,
`FirmPositionStore`. Validators have unit tests; **end-to-end limit
release** does not.

**Unit tests to add:**
- `OpenOrderTrackerLifecycleTest` — exposure incremented on order add,
  decremented on fill, cancel, and reject.
- `FirmOpenOrderTrackerCancelReplaceTest` — exposure correctly recomputed
  on cancel/replace.

**System tests to add:** `PreTradeRiskLimitSystemTest`
- `maxOrderNotionalCapRejectsOverLimit`
- `maxOpenExposureCapRejectsWhenSumExceeds`
- `maxFirmOpenExposureCapAcrossSessions`
- `exposureReleasedOnCancel`
- `exposureReleasedOnFullFill`

**Design doc updates:**
- `docs/system-design/features/018-pre-trade-risk-limits/requirements.md`
  — most caps already have ACs (`AC-RL-NN`); change `Test Type` from
  `Unit` to `Unit + System` for the five caps tested. Add a new AC for
  exposure release on cancel/fill (it's an invariant currently asserted
  only by inspection).
- `docs/tech-design/features/018-pre-trade-risk-limits.md` AC mapping —
  add rows for `OpenOrderTracker.add/release`,
  `FirmOpenOrderTracker.tryAddOrder/removeOrder`, and the
  `LimitResolver.resolve` lookups in `PreTradeValidator`.
- `docs/tech-design/features/018-pre-trade-risk-limits-tests.md` —
  add rows for `OpenOrderTrackerLifecycleTest`,
  `FirmOpenOrderTrackerCancelReplaceTest`, and
  `PreTradeRiskLimitSystemTest`.

### 5.2 Fat-finger collar (Feature 019)
**Implementation:** `CollarPriceProtection` (unit tested in
`CollarPriceProtectionTest`), `MarketOrderPriceProtection` enum, collar
plumbing in `ClobMatchingEngine.priceMatches`.

**Unit tests to add:** none for the collar itself; add
- `ClobMatchingEngineCollarReferenceFallbackTest` — verify
  `LAST_TRADE → BEST_OPPOSITE → REJECT` fallback chain.

**System tests to add:** `FatFingerSystemTest`
- `marketBuyRejectedWhenAskOutsideCollar`
- `marketBuyAllowedWithinCollar`
- `collarFallbackLastTradeUnavailableUsesBestOpposite`
- `collarRejectWhenNoReferencePriceAvailable`

**Design doc updates:**
- `docs/system-design/features/019-fat-finger-protection/requirements.md`
  — add ACs for the four cases above (collar reject, collar pass,
  fallback path, no-reference reject). Mark `Test Type = Unit + System`.
- `docs/tech-design/features/019-fat-finger-protection.md` AC mapping —
  add rows for `ClobMatchingEngine.priceMatches` (collar branch),
  `resolveCollarReference`, and `resolveBestOpposite`.
- `docs/tech-design/features/019-fat-finger-protection-tests.md` — add
  rows for `ClobMatchingEngineCollarReferenceFallbackTest` and
  `FatFingerSystemTest`.

### 5.3 Rate limiting (Feature 027)
**Implementation:** `RateLimitChecker`, `FirmTokenBucket` (retired by T-0375),
`OrderToTradeMonitor`. All have unit tests.

**Unit tests to add:** none.

**System tests to add:** `RateLimitSystemTest`
- `messageRateLimitRejectsWhenExceeded`
- `orderToTradeRatioRejectsAfterBreach`
- `rateLimitWindowRolls`
- `firmRateLimitIndependentOfSession` (retired by T-0375 with the firm bucket)

**Design doc updates:**
- `docs/system-design/features/027-rate-limiting/requirements.md` —
  promote existing message-rate and OTR ACs to
  `Test Type = Unit + System`. Add an AC for window-roll behavior if
  the table currently relies on it being implicit.
- `docs/tech-design/features/027-rate-limiting.md` AC mapping — add
  rows for `RateLimitChecker.check`, `OrderToTradeMonitor.recordOrder`,
  and `FirmTokenBucket.tryConsume` (retired by T-0375).
- `docs/tech-design/features/027-rate-limiting-tests.md` — add a row
  for `RateLimitSystemTest`.

---

## Phase 6 — Auctions and EOD

Builds on Phase 2 (trading state). All implementation classes exist.

### 6.1 Market phases and auctions (Feature 016)
**Implementation:** `AuctionManager`, `AuctionStrategy` implementations,
`PostCloseManager`. Auction strategies are not unit tested at the manager
level (only individual quote/strategy classes are).

**Unit tests to add:**
- `AuctionManagerOpeningAuctionTest` — collect orders, run uncrossing,
  produce `AuctionResult` with correct execution price.
- `AuctionManagerClosingAuctionTest` — closing-price calculation,
  imbalance handling.
- `PostCloseManagerOrderEntryTest` — validate order acceptance per
  `PostCloseMode` (`NO_ENTRY`, `CANCEL_ONLY`).

**System tests to add:** `AuctionSystemTest`
- `openingAuctionCollectsOrdersUncrossesAtOpeningPrice`
- `openingAuction_rejectsAggressiveOrdersDuringUncrossing`
- `closingAuction_withImbalance_publishesIndicator`
- `postCloseWindDown_cancelsAllRestingOrders`
- `auctionOnlyOrderTypes_acceptedDuringPreAuction`

**Design doc updates:**
- `docs/system-design/features/016-market-phases-auctions/requirements.md`
  — add ACs covering: opening auction uncrossing, aggressive-order
  reject during uncrossing window, closing-auction imbalance indicator,
  POST_CLOSE wind-down behavior, and auction-only TIF acceptance during
  pre-auction. Mark `Test Type = Unit + System`.
- `docs/tech-design/features/016-market-phases-auctions.md` AC mapping —
  add rows pointing to `AuctionManager.runAuction`,
  `MaxVolumeAuctionStrategy.uncrossing`,
  `InstrumentProcessor.applyAuctionFills`, and
  `PostCloseManager.validateOrder`.
- `docs/tech-design/features/016-market-phases-auctions-tests.md` — add
  rows for `AuctionManagerOpeningAuctionTest`,
  `AuctionManagerClosingAuctionTest`, `PostCloseManagerOrderEntryTest`,
  and `AuctionSystemTest`.

### 6.2 End-of-day processing (Feature 029)
**Implementation:** `EodController`, `EodProcessor`,
`SettlementPositionAccumulator`, `CsvSettlementFormat`,
`ContinuousSettlementJob`. Substantial unit-test coverage already.

**Unit tests to add:** none.

**System tests to add:** `EndOfDaySystemTest`
- `eodCutDayOrdersCancelledGtcSurvive`
- `settlementFileWrittenAtomicRename`
- `closingPriceStoreUpdated`
- `dailyVolumeStoreResetAtResetTime`
- `correctionRecordPostSnapshotBust` (depends on Phase 7.2)

**Design doc updates:**
- `docs/system-design/features/029-end-of-day-processing/requirements.md`
  — the existing AC table covers EOD-1..EOD-15. Promote
  `EOD-1` (CancelAll Day), `EOD-3` (settlement file), `EOD-5` (closing
  price), and `EOD-9` (DailyVolume reset) to
  `Test Type = Unit + System` and add footnotes to the new test methods.
  Add a new AC for the post-snapshot correction-record case, gated on
  Phase 7.2 landing.
- `docs/tech-design/features/029-end-of-day-processing.md` AC mapping —
  no new implementation points; verify the existing rows still align
  with `EodController.runEodCut`, `CsvSettlementFormat.write`, and
  `ContinuousSettlementJob.runDaily`.
- `docs/tech-design/features/029-end-of-day-processing-tests.md` — add
  a row for `EndOfDaySystemTest`.

---

## Phase 7 — Operator/admin and post-trade adjustments

### 7.1 Operator admin API (Feature 021)
**Implementation:** `AdminCommandProcessor`, `AdminFIXAcceptor`,
`AdminRestController`, `AdminCommandRouter`, `AdminCommandHandler`. Each
admin sub-component has unit tests; **end-to-end admin flow** does not.

**Unit tests to add:**
- `AdminCommandProcessorHaltResumeTest` — `HALT_INSTRUMENT` and
  `RESUME_INSTRUMENT` route through to `InstrumentProcessor` state
  transitions.
- `AdminCommandProcessorParticipantSuspendTest`.

**System tests to add:** `AdminApiSystemTest`
- `adminHaltInstrumentBlocksFurtherOrders`
- `adminResumeInstrumentRestoresOrderEntry`
- `admin_suspendParticipant_blocksFurtherOrders`
- `adminUnauthorizedCallerRejected`
- `adminRuntimeConfigReloadAppliesNewLimits`

**Design doc updates:**
- `docs/system-design/features/021-operator-admin-api/requirements.md` —
  promote existing HALT/RESUME/SUSPEND ACs to
  `Test Type = Integration + System`. Add ACs for the unauthorized-caller
  rejection and runtime config reload if they aren't already enumerated.
- `docs/tech-design/features/021-operator-admin-api.md` AC mapping —
  add rows pointing to `AdminCommandRouter.route`,
  `AdminCommandHandler.handle`, `AdminCompIdValidator.validate`, and the
  config-reload entry point.
- `docs/tech-design/features/021-operator-admin-api-tests.md` — add rows
  for `AdminCommandProcessorHaltResumeTest`,
  `AdminCommandProcessorParticipantSuspendTest`, and
  `AdminApiSystemTest`.

### 7.2 Trade bust / correction (Feature 022)
**Implementation:** `BustEvent`, `CorrectionEvent` event types exist; the
processor plumbing should be checked. Inspect before scheduling tests.

**Unit tests to add (assuming impl complete):**
- `OrderManagerBustTest` — bust restores resting order state, releases
  positions.
- `OrderManagerCorrectionTest` — price/qty correction emits `ExecType=G`.

**System tests to add:** `TradeBustSystemTest`
- `bustTrade_emitsExecRefId_restoresPositions`
- `correctTradePrice_emitsExecRefId_updatesPositions`
- `bustOnDropCopy` (depends on 8.1)
- `correctionAfterEodSnapshot_writesCorrectionRecord`

**Design doc updates:**
- `docs/system-design/features/022-trade-bust-correction/requirements.md`
  — verify the existing 28 ACs cover these scenarios; promote
  `Test Type` to `Integration + System` for the four covered cases. Add
  any missing AC for the EOD-correction crossover.
- `docs/tech-design/features/022-trade-bust-correction.md` AC mapping —
  add rows for the bust/correction processor entry points (verify class
  names against the impl — `BustEvent` and `CorrectionEvent` exist; the
  consumer wiring may not).
- `docs/tech-design/features/022-trade-bust-correction-tests.md` — add
  rows for `OrderManagerBustTest`, `OrderManagerCorrectionTest`, and
  `TradeBustSystemTest`. **Pre-flight check:** confirm bust/correction
  end-to-end plumbing exists before scheduling. If only the event
  classes exist with no consumer, push this section to a future phase.

---

## Phase 8 — Audit and observability

### 8.1 Drop copy (Feature 017)
**Implementation:** `DropCopyDispatcher`, `DropCopyConsumerThread`,
`TradeCaptureReportBuilder`. Dispatcher is unit-tested.

**Unit tests to add:**
- `DropCopyDispatcherFanoutTest` — multiple drop-copy sessions receive
  the same TCR.
- `TradeCaptureReportBuilderTest` (verify exists; add if missing).

**System tests to add:** `DropCopySystemTest`
- `dropCopy_receivesMirrorOfExecutionReports`
- `dropCopyPairedTcrForAggressorAndPassive`
- `dropCopyReconnectResendsRecentReports`
- `dropCopyIsolationNeverReceivesUnrelatedFirms`

**Design doc updates:**
- `docs/system-design/features/017-drop-copy/requirements.md` — add or
  promote ACs for the four scenarios; mark `Test Type = Unit + System`.
  Special attention to the firm-isolation AC since it's a regulatory
  requirement.
- `docs/tech-design/features/017-drop-copy.md` AC mapping — add rows
  pointing to `DropCopyDispatcher.fanOut`, `TradeCaptureReportBuilder`,
  and the resend hook on `DropCopyConsumerThread`.
- `docs/tech-design/features/017-drop-copy-tests.md` — add rows for
  `DropCopyDispatcherFanoutTest`, `TradeCaptureReportBuilderTest` (if
  missing), and `DropCopySystemTest`.

### 8.2 Order audit trail (Feature 028)
**Implementation:** `AuditEventConsumer`, `JdbcAuditEventLogWatermark`,
`FileAuditEventLogWatermark`. Consumer and watermark are unit tested.

**Unit tests to add:**
- `AuditEventConsumerEndToEndTest` — feed synthetic
  `MatchingEvent` stream, assert rows written and watermark advanced.

**System tests to add:** `AuditTrailSystemTest`
- `everyExecutionReport_producesAuditRow`
- `rejectedOrders_recordedWithExecTimestampZero`
- `auditWatermark_advancesPerBatch`
- `recoveryFence_skipsOrphanRange` (uses Topology B base)

**Design doc updates:**
- `docs/system-design/features/028-order-audit-trail/requirements.md` —
  the existing 27 ACs likely cover these; promote
  `Test Type` to `Unit + System` for the four cases. Add an explicit AC
  for the rejected-order zero-timestamp invariant if it's only described
  in design.md narrative.
- `docs/tech-design/features/028-order-audit-trail.md` AC mapping — add
  rows for `AuditEventConsumer.processBatch`,
  `JdbcAuditEventLogWatermark.commit`, and the rejection-log path
  (`shard_id=-1`).
- `docs/tech-design/features/028-order-audit-trail-tests.md` — add rows
  for `AuditEventConsumerEndToEndTest` and `AuditTrailSystemTest`.

### 8.3 Observability (Feature 010)
**Implementation:** Micrometer-based metrics across the codebase.

**Unit tests to add:** none new.

**System tests to add:** `ObservabilitySystemTest`
- `metricsExposed_orderCount_fillCount_queueDepth`
- `healthEndpointReflectsShardLiveness`
  *(Skipped if `actuator` is not wired in test profile.)*

**Design doc updates:**
- `docs/system-design/features/010-observability/requirements.md` — add
  ACs for the metrics-exposed and health-endpoint scenarios; mark
  `Test Type = System`. If the feature predates the AC convention, add a
  short AC table at the bottom of the requirements file.
- `docs/tech-design/features/010-observability.md` AC mapping — add
  rows for the `MeterRegistry` bean wiring and the actuator health
  contributor.
- `docs/tech-design/features/010-observability-tests.md` — add a row for
  `ObservabilitySystemTest`.

---

## Phase 9 — RFQ engine

Large feature with substantial existing unit coverage. System tests will be
the most expensive to write because they require multiple dealer sessions.

**Implementation:** `RfqEngine`, `RfqProcessorPool`, `RfqRegistry`,
`RfqTradeReporter`, all dealer routing and selection strategies. Most
classes have unit tests.

**Unit tests to add:**
- `RfqEngineEndToEndTest` — single processor, drive a full lifecycle:
  Quote Request → Quotes → Selection → Execution → done events.
- `RfqProcessorPoolDispatchTest` — processor selection and ordering.
- `RfqAnonymizationFilterIntegrationTest` — verify dealer identities are
  stripped from quote responses.

**System tests to add:** `RfqSystemTest`
- `rfqCreateRespondSelectExecuteHappyPath`
- `rfqQuoteAnonymization`
- `rfqTimeoutWithNoResponsesExpired`
- `rfqCancellationByInitiator`
- `rfqMinDealerWindowStrategyPicksBestSubset`
- `rfqDoneAwayResponseHandled`

**Design doc updates:**
- `docs/system-design/features/011-rfq-engine/requirements.md` — promote
  the lifecycle, anonymization, expiry, cancel, strategy, and done-away
  ACs to `Test Type = Unit + System`. Add footnotes pointing to the new
  test methods.
- `docs/tech-design/features/011-rfq-engine.md` AC mapping — add rows
  for `RfqEngine.processRequest`, `AnonymizationFilter.apply`,
  `RfqRegistry.expire`, and `MinDealerWindowStrategy.select`.
- `docs/tech-design/features/011-rfq-engine-tests.md` — add rows for
  `RfqEngineEndToEndTest`, `RfqProcessorPoolDispatchTest`,
  `RfqAnonymizationFilterIntegrationTest`, and `RfqSystemTest`.

---

## Phase 10 — Multi-instance, recovery, HA

These are the most expensive and need Topology B/C harness work. Defer unless
HA features are being actively developed.

### 10.1 Persistence and replay (Feature 009)
**Unit tests to add:**
- `SequencerLogWriterReplayTest` — write commands, replay from log on
  restart, verify book reconstructed.

**System tests to add:** `PersistenceRecoverySystemTest`
- `restartMatchingEngineReplaysLogRestoresBook`
- `sequencerDurableLogWritten_beforeDownstreamApply`

### 10.2 Matching HA failover (Feature 012)
**System tests to add:** `MatchingHaFailoverSystemTest` (Topology B)
- `primaryFailover_standbyPromoted_orderPreserved`
- `standbyLagAlertEmittedAboveThreshold`

### 10.3 Market-data HA (Feature 013)
**System tests to add:** `MarketDataHaFailoverSystemTest`
- `marketDataPrimaryFailover_continuesSnapshotStream`

### 10.4 Session HA (Feature 014)
**System tests to add:** `SessionHaFailoverSystemTest`
- `inFlightOrderSurvivesSessionFailover`

### 10.5 Audit HA (Feature 015)
- Already largely covered by `AuditRecoveryCoordinator` design and unit
  tests; add a Topology B end-to-end test only if a regression appears.

**Design doc updates for Phase 10 (when work begins):**
- For each of features 009, 012, 013, 014, 015 — promote the existing
  HA/recovery ACs to include `System` in the Test Type column and add
  footnotes pointing to the matching `*HaFailoverSystemTest` methods.
- The corresponding `docs/tech-design/features/NNN-*.md` AC mappings
  should already point to lease/promotion/replay code paths; verify and
  update class names if any have drifted.
- Add the new system test classes to each of
  `docs/tech-design/features/{009,012,013,014,015}-*-tests.md`
  inventory tables.

---

## Phase 11 — Concurrency, peg orders (deferred)

### 11.1 Peg orders (Feature 025)
**Implementation status:** `PegType` enum and `DormantPegList` exist; full
peg-order processor not visible. **Verify implementation completeness
before scheduling tests** — likely to need new production code first.

**Action:** Track but do not schedule until impl lands.

### 11.2 Concurrency / load
**System tests to add (when needed):** `BackpressureSystemTest`
- `burstOfOrdersFromOneSession_queueFullProducesBusinessReject`
- `concurrentSubmissionsFromManySessions_noEventLoss`

These belong in a separate harness; not part of the core suite.

**Design doc updates for Phase 11 (when work begins):**
- Feature 025 (peg orders): once impl lands, add a per-strategy AC table
  to `docs/system-design/features/025-peg-orders/requirements.md` and
  populate `docs/tech-design/features/025-peg-orders.md` AC mapping.
- Backpressure scenarios should be added as cross-cutting ACs in
  `docs/system-design/system/constitution.md` (NFR section) rather than
  a per-feature requirements file, since they assert system-wide
  invariants.

---

## Out of scope for this plan

- Latency / throughput benchmarks (separate `market-perf-tests` module).
- Property-based / fuzz tests (`CrossedBookFuzzTest` already exists at unit
  level; expand only when bugs surface).
- Exhaustive cross-product testing of order-type / TIF / SMP / iceberg
  combinations — picked individually as bugs are reported.

---

## How to use this plan across sessions

1. Pick a phase. Start with Phase 1 unless an external event makes a later
   phase urgent (e.g., a halt-related production incident → jump to 2.1).
2. For the chosen phase, complete the work in this order:
   a. **Unit tests** for the prerequisites listed in the phase entry.
   b. **System tests** for the scenarios listed in the phase entry.
   c. **Design doc updates** for the requirements/AC files called out in
      the phase entry — see "Design doc update convention" near the top
      of this document. Each new test must end up referenced by an AC ID
      in the system-design requirements file and by a row in the
      tech-design test inventory.
3. Each phase should land as one or more PRs that together touch
   `market-system-tests`, the relevant `market-*` unit-test directories,
   the matching `docs/system-design/features/NNN/requirements.md`, the
   `docs/tech-design/features/NNN.md`, and the
   `docs/tech-design/features/NNN-tests.md`. Reviewers will use the AC
   footnotes to verify the tests match the criterion text.
4. After finishing each phase, append a one-line entry to
   [docs/progress.md](progress.md) under a new heading
   `## System Test Coverage — Phase N`. Name the features whose AC
   tables were touched so future readers can find them quickly.
5. Update this document by striking through the completed items rather
   than deleting them, so future readers can see what was done and when.
6. When implementation status changes (Phase 4.2 incremental MD,
   Phase 11.1 peg orders), promote them out of the deferred section and
   schedule the matching design-doc updates at that time.
