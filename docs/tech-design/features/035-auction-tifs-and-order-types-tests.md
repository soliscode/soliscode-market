# Test Design: Feature 035 — Auction TIFs and Order Types

> Source: `docs/system-design/features/035-auction-tifs-and-order-types/requirements.md`,
> `docs/system-design/features/035-auction-tifs-and-order-types/design.md`,
> `docs/tech-design/features/035-auction-tifs-and-order-types.md`,
> `docs/tech-design/features/016-market-phases-auctions-tests.md`,
> `docs/tech-design/features/029-end-of-day-processing-tests.md`,
> `docs/tech-design/reference/build-and-test.md`,
> `docs/tech-design/reference/test-topology-matrix.md`
>
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Decisions

| ID | Decision |
|----|----------|
| TT-1 | New unit test class `AuctionPendingQueueTest` in `market-matching/src/test/java/com/soliscode/market/matching/` — covers two-partition + FIFO + tombstone semantics (T1-2): `addOpening` / `addClosing`, partition isolation under `drainOpening` / `drainClosing`, FIFO drain order, `remove(long)` against either partition with tombstone left in LongArrayList, in-place compaction when `tombstoneCount > size/2`, pre-sized backing maps from `pending-queue-capacity`. JVM-portable allocation-free assertion: structural test that no `Iterator` implementation is instantiated during drain — use a wrapper / subclass that flags any Iterator construction (replaces the JVM-dependent `ThreadMXBean.getThreadAllocatedBytes` approach). |
| TT-2 | New unit test class `InstrumentStateStoreFreezeTest` in `market-matching/src/test/java/com/soliscode/market/matching/` — covers `isNewOrderFrozen()` / `isCancelFrozen()` for: COLLECTING + within window, COLLECTING + outside window, UNCROSSING, non-auction state. Parameterised by freeze-millis values 0, 1000, 5000. |
| TT-3 | Extend `FIXTranslatorNewOrderTest` with new methods covering: legacy `OrdType=M + TIF=OPG`, modern `OrdType=2 + TIF=OPG`, OrdType=M with no TIF (defaults rejected with `OrdRejReason=11` per T1-1), legacy `OrdType=C + TIF=CLO`, modern `OrdType=1 + TIF=CLO`, GTC pass-through (TIF=1 no longer SuppressWarnings). |
| TT-4 | New unit test class `PreTradeValidatorAuctionTifTest` in `market-session/src/test/java/com/soliscode/market/session/` — covers TIF/OrdType coherence and price-presence violations (rejected with `OrdRejReason=11` per T1-1), STRICT-policy phase gates (MOO outside PRE_OPEN rejected with literal `OrdRejReason=4` — FIX 4.4 TooLateToEnter), MOO with Price rejected, LOO with no Price rejected. |
| TT-5 | New unit test class `InstrumentProcessorAuctionPendingQueueTest` in `market-matching/src/test/java/com/soliscode/market/matching/` — covers routing decisions: STRICT MOO during PRE_OPEN → BOOK, STRICT MOO during CONTINUOUS → REJECT (with stale-cache counter increment + WARN log per T1-6), STAGED MOC during CONTINUOUS → QUEUE (closing partition), STAGED MOO during CONTINUOUS → QUEUE (opening partition), STAGED MOC during PRE_CLOSE → BOOK, drain at CONTINUOUS→PRE_CLOSE transition. |
| TT-6 | New unit test class `InstrumentProcessorAuctionFreezeTest` in `market-matching/src/test/java/com/soliscode/market/matching/` — covers new-order rejection during freeze window (`OrdRejReason=4`), cancel rejection during COLLECTION freeze window (`CxlRejReason=99` text "Auction freeze in effect"), cancel during UNCROSSING rejected with distinct text "Book frozen during uncrossing" per T1-1, regardless of freeze-millis. |
| TT-7 | New unit test class `InstrumentProcessorResidualExpiryTest` in `market-matching/src/test/java/com/soliscode/market/matching/` — covers residual MOO/LOO at OPENING_AUCTION→CONTINUOUS expired, residual MOC/LOC at CLOSING_AUCTION→POST_CLOSE expired. |
| TT-8 | New system test class `AuctionTifsSystemTest` in `market-system-tests/src/test/java/com/soliscode/market/systemtest/` (Topology A) — end-to-end coverage of MOO/LOO/MOC/LOC under STRICT and STAGED policies through to fill in the auction crossing. ACs covered include the wire-observable outcome of every rule. Topology C port: `TopologyCAuctionTifsSystemTest` extending `TopologyCRelaySystemTest`. |
| TT-9 | New system test class `GtcPersistenceSystemTest` in `market-system-tests/src/test/java/com/soliscode/market/systemtest/` (Topology A) — covers GTC survives session disconnect/reconnect, GTC survives CANCEL_ALL_DAY (EOD), GTC ownership across logon (re-association via senderCompID). Topology C port: `TopologyCGtcPersistenceSystemTest`. |
| TT-10 | Extend `SessionRecoverySystemTest` with new method `gtc_orderRestored_afterProcessRestart()` covering the matching-side recovery path through `MatchingRecoveryCoordinator`. |
| TT-11 | Extend `EodResetSystemTest` with new method `cancelAllDay_preservesGtcOrders()` to verify GTC is not caught in the EOD sweep — this AC is partially covered today but make it explicit for AC-traceability. |
| TT-12 | Extend `MarketPhasesAuctionsSystemTest` with two new methods: one for `freezeMillis_blocksNewOrders_withinWindow` and one for `freezeMillis_blocksCancels_withinWindow`. Topology C ports added similarly. |
| TT-13 | No new JMH benchmark — Feature 035 changes do not affect the matching hot-path sweep; existing benchmarks (e.g. `OrderBookBench`) remain valid. The only allocation-sensitive new code is the `AuctionPendingQueue` drain, covered by TT-1's allocation-counting assertion at unit-test scope. |
| TT-14 | New tests are tagged `@Tag("system")` for system tests, no tag for unit tests (consistent with existing project convention; see `build-and-test.md`). |
| TT-15 | New unit test class `AuctionPriceUtilTest` in `market-matching/src/test/java/com/soliscode/market/matching/` (T1-3a) — covers `AuctionPriceUtil.effectivePriceFor`: MOO buy → `Long.MAX_VALUE`, MOC buy → `Long.MAX_VALUE`, MOO sell → `Long.MIN_VALUE`, MOC sell → `Long.MIN_VALUE`, LIMIT/IOC/FOK/STOP_LIMIT/LOO/LOC → `entry.price()`. |
| TT-16 | New unit test class `OrderTypeRequiresParticipantPriceTest` (or extension on `OrderTypeTest`) in `market-api/src/test/java/com/soliscode/market/api/` (T1-3b) — single parameterised method `should_returnCorrectRequiresParticipantPrice_forEveryOrderType` over all 10 `OrderType` values. |
| TT-17 | Extend `SessionTradingStateCacheTest` (T1-6) with `should_returnLatestSubPhase_when_phaseChangeEventReceived` and `should_returnUncrossDeadline_when_phaseChangeEventReceived`; cover the new `PhaseSnapshot`-keyed map and the `updateFromPhaseChange(...)` updater. |
| TT-18 | New unit test class `TradingSchedulerTest` (T1-7) in `market-app/src/test/java/com/soliscode/market/app/` — covers next-fire computation, multi-instrument scheduling, and time-advancement determinism via injected `Clock` (`Clock.fixed(...)`). New unit test class `AuctionUncrossDeadlineCalculatorTest` in `market-matching/src/test/java/com/soliscode/market/matching/` covering the local-time → nano-clock conversion. |
| TT-19 | Update `AuctionTifsSystemTest` and `TopologyCAuctionTifsSystemTest` (T1-7) to drive the full opening-and-closing-auction cycle via the production `TradingScheduler` with `Clock.fixed` time advancement. AC-013 through AC-038 are now end-to-end against the production pipeline (no `AuctionStateAdminCommand` shortcuts). |

---

## Test Class Inventory

| Test Class | Package | Category | Tests (rough) | Status | Purpose |
|------------|---------|----------|---------------|--------|---------|
| `AuctionPendingQueueTest` | `com.soliscode.market.matching` | unit | 12 | new | Two-partition + tombstone + FIFO drain semantics (T1-2): `addOpening`/`addClosing`/`drainOpening`/`drainClosing`/`remove`/`contains`/`size`/`clear`; tombstone skip & in-place compaction; pre-sized backing maps; structural Iterator-allocation assertion |
| `AuctionPriceUtilTest` | `com.soliscode.market.matching` | unit | 5 | new (T1-3a) | `effectivePriceFor` for MOO buy/sell, MOC buy/sell, and limit-style order types |
| `AuctionUncrossDeadlineCalculatorTest` | `com.soliscode.market.matching` | unit | 4 | new (T1-7) | Local-time → nano-clock conversion against `Clock.fixed(...)` |
| `TradingSchedulerTest` | `com.soliscode.market.app` | unit | 8 | new (T1-7) | Next-fire computation; multi-instrument scheduling; time-advancement determinism via injected `Clock`; emits `STATE_TRANSITION` commands |
| `OrderTypeRequiresParticipantPriceTest` | `com.soliscode.market.api` | unit | 1 (parameterised over all 10 OrderTypes) | new (T1-3b) | `should_returnCorrectRequiresParticipantPrice_forEveryOrderType` |
| `SessionTradingStateCacheTest` | `com.soliscode.market.session` | unit | +2 | extended (T1-6) | `should_returnLatestSubPhase_when_phaseChangeEventReceived`, `should_returnUncrossDeadline_when_phaseChangeEventReceived` |
| `InstrumentStateStoreFreezeTest` | `com.soliscode.market.matching` | unit | 14 | new | `isNewOrderFrozen()` / `isCancelFrozen()` matrix across COLLECTING/UNCROSSING/non-auction × freeze-millis ∈ {0,1000,5000} |
| `FIXTranslatorNewOrderTest` | `com.soliscode.market.session` | unit | +8 | extended | Legacy/modern OrdType+TIF decoding for MOO/LOO/MOC/LOC; GTC pass-through |
| `PreTradeValidatorAuctionTifTest` | `com.soliscode.market.session` | unit | 22 | new | TIF/OrdType coherence matrix (Rule WIRE-2); STRICT phase gates; MOO/LOO/MOC/LOC price-presence checks |
| `PreTradeValidatorTifTest` | `com.soliscode.market.session` | unit | +2 | extended | Confirm OPG/CLO TIFs no longer rejected at TIF-feature gate |
| `PreTradeValidatorInstrumentStateTest` | `com.soliscode.market.session` | unit | +1 | extended | LOO during CONTINUOUS under STRICT rejected with `Auction TIF not valid in current trading phase` |
| `InstrumentProcessorAuctionPendingQueueTest` | `com.soliscode.market.matching` | unit | 14 | new | Routing decision under STRICT vs STAGED × phase × order type; drain at COLLECTING entry |
| `InstrumentProcessorAuctionFreezeTest` | `com.soliscode.market.matching` | unit | 10 | new | Freeze rejection at command-processing time; deadline-relative arithmetic; UNCROSSING always rejects |
| `InstrumentProcessorResidualExpiryTest` | `com.soliscode.market.matching` | unit | 8 | new | Residual MOO/LOO expired after OPENING_AUCTION uncross; residual MOC/LOC expired after CLOSING_AUCTION uncross; partial-fill remainder expired |
| `InstrumentProcessorStateTransitionTest` | `com.soliscode.market.matching` | unit | +2 | extended | Drain on CONTINUOUS→PRE_CLOSE; drain on CLOSED→PRE_OPEN |
| `OrderContextStoreTest` | `com.soliscode.market.session` | unit | +3 | extended (T1-5) | `findByCompIdAndClOrdId` canonical lookup; senderCompID populated by replay; new sessionId resolves via SessionRegistry mapping refresh |
| `InstrumentProcessorAuctionPendingQueueTest` (matching-layer stale-cache addendum) | `com.soliscode.market.matching` | unit | +1 | extended (T1-6) | `should_emitStaleCacheCounter_when_matchingLayerRejectsPhaseInDefenceInDepth` — submit NEW_ORDER for STRICT MOO with deliberately stale `SessionTradingStateCache` while `InstrumentStateStore` is in `CONTINUOUS`; assert wire rejection matches session-layer rejection wire output exactly (`OrdRejReason=4` + same Text), `market.matching.auction.stale_cache_rejections` Micrometer counter increments by 1, WARN log emitted |
| `FeatureCatalogTest` | `com.soliscode.market.api` | unit | +3 | extended | MOO/LOO/MOC/LOC + OPG/CLO flip to IMPLEMENTED; GTX remains Unimplemented |
| `AuctionTifsSystemTest` | `com.soliscode.market.systemtest` | system | 24 | new | E2E MOO/LOO/MOC/LOC under STRICT and STAGED through to auction fill; coherence error wire-shape; freeze-window rejection wire-shape (Topology A) |
| `TopologyCAuctionTifsSystemTest` | `com.soliscode.market.systemtest` | system | 24 | new | Topology C port of `AuctionTifsSystemTest` extending `TopologyCRelaySystemTest` |
| `GtcPersistenceSystemTest` | `com.soliscode.market.systemtest` | system | 7 | new | GTC survives session disconnect/reconnect; survives CANCEL_ALL_DAY; cross-session ownership re-association via senderCompID (Topology A) |
| `TopologyCGtcPersistenceSystemTest` | `com.soliscode.market.systemtest` | system | 7 | new | Topology C port of `GtcPersistenceSystemTest` |
| `SessionRecoverySystemTest` | `com.soliscode.market.systemtest` | system | +1 | extended | `gtc_orderRestored_afterProcessRestart()` — full recovery path including MatchingRecoveryCoordinator + EventLogCatchUpReader |
| `EodResetSystemTest` | `com.soliscode.market.systemtest` | system | +1 | extended | `cancelAllDay_preservesGtcOrders()` — explicit AC-traceability for AC-043 |
| `TopologyCEodResetSystemTest` | `com.soliscode.market.systemtest` | system | +1 | extended | Topology C port |
| `MarketPhasesAuctionsSystemTest` | `com.soliscode.market.systemtest` | system | +2 | extended | `freezeMillis_blocksNewOrders_withinWindow`, `freezeMillis_blocksCancels_withinWindow` |
| `TopologyCMarketPhasesAuctionsSystemTest` | `com.soliscode.market.systemtest` | system | +2 | extended | Topology C ports of the two freeze-window methods |

**Totals:** 12 new test classes (8 unit, 4 system including 2 Topology C ports), 9 extended test classes.

---

## Fixtures and Builders

### `NewOrderSingleBuilder` (existing, no changes required)

The existing builder already exposes raw setters for `OrdType` and `TimeInForce`, so the new wire-form combinations exercised in `FIXTranslatorNewOrderTest` and the system tests can be expressed without builder changes:

```
NewOrderSingleBuilder.buyLimit()
    .withOrdType('M')           // legacy market
    .withTimeInForce('2')       // OPG
    .withSymbol("AAPL")
    .build()

NewOrderSingleBuilder.buyLimit()
    .withOrdType('2')           // modern limit
    .withTimeInForce('2')       // OPG
    .withPrice(100.50)
    .build()
```

A small ergonomic helper `NewOrderSingleBuilder.asMooLegacy()`, `.asMooModern()`, `.asLoo()`, `.asMocLegacy()`, `.asMocModern()`, `.asLoc()` is added to keep system-test bodies readable. These are thin wrappers on the existing setters; they are documented in the builder Javadoc but not separate fixtures.

### `OrderCancelReplaceRequestBuilder` (existing, no changes required)

No extension needed — cancels for auction-only orders share the standard wire shape; only the resolved order on the server side differs.

### `AuctionPendingQueueFixture`

**Purpose:** Builds a pre-loaded `AuctionPendingQueue` for unit tests, with a configured mix of opening- and closing-bound entries.

```
AuctionPendingQueueFixture
    .withOpeningBound(orderId1, orderId2, ...)
    .withClosingBound(orderId3, ...)
    .build()
```

**Used by:** `AuctionPendingQueueTest`, `InstrumentProcessorAuctionPendingQueueTest`, `InstrumentProcessorResidualExpiryTest`.

### `AllocCountingConsumer` (TT-1) — JVM-portable per T1-2

Test helper implementing the `AuctionPendingQueue` drain consumer interface plus a wrapper / subclass of `org.agrona.collections.Long2ObjectHashMap` that flags any `Iterator` instantiation during drain. The previous `ThreadMXBean.getThreadAllocatedBytes` approach was JVM-dependent (HotSpot only); per T1-2 this fixture now uses a structural assertion:

- Pre-allocates a fixed-size `long[]` to hold drained order ids in FIFO order.
- Wraps each backing `Long2ObjectHashMap` so any call site that requests an `Iterator` (via `entrySet().iterator()`, `values().iterator()`, etc.) sets a fail flag the test asserts is unset after `drainOpening` / `drainClosing` returns.
- Works on every JVM (HotSpot, OpenJ9, GraalVM CE) without `Assumptions.assumeTrue(...)` skips.

Used solely by `AuctionPendingQueueTest`.

### `FreezeDeadlineSupplier`

**Purpose:** Test-only `LongSupplier` that returns the next configured uncross deadline (in nanoseconds), allowing freeze tests to position "now" relative to "uncross deadline" deterministically without sleeping. Mirrors the `FakeClock` pattern from Feature 016 (`docs/tech-design/features/016-market-phases-auctions-tests.md`, "Time Representation" section).

```
FreezeDeadlineSupplier supplier = new FreezeDeadlineSupplier();
supplier.setDeadlineNanos(NOW + Duration.ofSeconds(6).toNanos());
// processor.processCommand(...) — sees 6s until uncross
supplier.setDeadlineNanos(NOW + Duration.ofSeconds(4).toNanos());
// processor.processCommand(...) — sees 4s until uncross
```

**Used by:** `InstrumentStateStoreFreezeTest`, `InstrumentProcessorAuctionFreezeTest`. System-tests (`AuctionTifsSystemTest`, `MarketPhasesAuctionsSystemTest`) use the production `TradingScheduler` deadline source via a YAML profile (see Test Configuration).

### `MatchingCommandBuilder` (existing, extended)

Add factory for auction TIFs:

```
MatchingCommandBuilder.newOrder(int instrumentId)
    .moo()                  // sets ordType=MOO, tif=OPG, price=0
    .loo().price(p)         // sets ordType=LOO, tif=OPG, price=p
    .moc()
    .loc().price(p)
```

Used by all matching-layer unit tests added under TT-1, TT-2, TT-5, TT-6, TT-7.

### `MatchingEventCaptor` (existing)

Add an assertion helper for the new expiry event:

```
captor.assertExpiryEvent()
    .hasOrderId(id)
    .hasText("Auction order expired — no fill at uncross")
    .hasExecType(ExecType.Expired)
```

---

## Unit Tests

### `AuctionPendingQueueTest` (TT-1)

| Method | Assertion |
|--------|-----------|
| `should_addToOpeningPartition_when_addOpeningCalled` | After `addOpening(id, entry)`, `contains(id)` returns true; opening map size incremented; closing partition untouched |
| `should_addToClosingPartition_when_addClosingCalled` | After `addClosing(id, entry)`, `contains(id)` returns true; closing map size incremented; opening partition untouched |
| `should_drainOpeningOnly_when_drainOpeningCalled` | After `addOpening(...)` × 3 and `addClosing(...)` × 2, `drainOpening(sink)` invokes the sink exactly 3 times with opening entries; closing partition still contains all 2 entries |
| `should_drainClosingOnly_when_drainClosingCalled` | Mirror of above — closing partition fully drained, opening partition intact |
| `should_drainInFifoOrder_when_multipleEntriesAdded` | `drainOpening` invokes the sink in the order entries were added via `addOpening` (verified by capturing entry orderIds in a list) |
| `should_skipTombstones_when_drainAfterRemove` | Add A, B, C via `addOpening`; `remove(B)`; `drainOpening` invokes sink for A and C only — never for B |
| `should_compactList_when_tombstoneRatioExceedsHalf` | Add 4 entries, remove 3 (ratio > 0.5) → assert internal LongArrayList size shrinks to 1 (compaction ran); subsequent `drainOpening` still yields the surviving entry |
| `should_preAllocateBackingMaps_when_constructedWithCapacity` | Construction with `pendingQueueCapacity=4096` pre-sizes both `Long2ObjectHashMap` partitions and both `LongArrayList` partitions to 4096 — verified by reflection or by inserting 4096 entries without rehash |
| `should_returnNull_when_removeNonExistentId` | `remove(unknownId)` returns null; both partitions unchanged |
| `should_clearBothPartitions_when_clearCalled` | After `clear()`, both maps and both LongArrayLists are empty; tombstone counts reset to 0 |
| `should_notAllocateIterator_when_drainOpeningCalled` | Structural assertion: a wrapper `Long2ObjectHashMap` subclass flags any `Iterator` instantiation; drain must complete with zero flags. JVM-portable (does not depend on `ThreadMXBean.getThreadAllocatedBytes`) |
| `should_handleCapacityGrowth_when_exceedingInitialCapacity` | Adding > initial capacity entries works without exception; FIFO preserved across rehash |

### `InstrumentStateStoreFreezeTest` (TT-2)

Parameterised over `freezeMillis ∈ {0, 1000, 5000}` and `state ∈ {COLLECTING, UNCROSSING, CONTINUOUS, PRE_OPEN}`.

| Method | Assertion |
|--------|-----------|
| `should_returnFalse_when_freezeMillisIsZero` | `isNewOrderFrozen()` returns false in every state when `new-order-freeze-millis=0` |
| `should_returnFalse_when_outsideFreezeWindow` | COLLECTING + (deadline - now) > freezeMillis returns false |
| `should_returnTrue_when_withinFreezeWindow` | COLLECTING + (deadline - now) <= freezeMillis returns true |
| `should_returnTrue_when_subPhaseIsUncrossing` | UNCROSSING returns true regardless of freezeMillis (book-frozen rule) |
| `should_returnFalse_when_stateIsContinuous` | CONTINUOUS returns false regardless of freezeMillis |
| `should_returnFalse_when_stateIsPreOpenAndNoUpcomingDeadline` | PRE_OPEN with no scheduled uncross returns false |
| `should_evaluateCancelFreezeIndependently_when_bothKnobsConfigured` | `isCancelFrozen()` and `isNewOrderFrozen()` use independent thresholds |
| `should_returnTrueOnEdgeAtExactDeadline_when_withinWindow` | `(deadline - now) == freezeMillis` returns true (inclusive lower edge of freeze) |
| `should_returnFalseOneNanoOutsideWindow_when_outsideWindow` | `(deadline - now) == freezeMillis + 1ns` returns false (exclusive upper edge) |
| `should_useCancelFreezeMillis_when_evaluatingCancel` | Cancel freeze uses `cancel-freeze-millis`, not `new-order-freeze-millis` |
| `should_handleAsymmetricKnobs_when_cancelFreezeLargerThanNewOrderFreeze` | `cancel-freeze-millis=30000` + `new-order-freeze-millis=0`: at deadline-15s cancel frozen, new-order accepted |

### `FIXTranslatorNewOrderTest` (extension, TT-3)

| Method | Assertion |
|--------|-----------|
| `should_decodeAsMoo_when_legacyOrdTypeMWithTifOpg` | Translated `MatchingCommand` has `ordType=MOO`, `tif=OPG`, `price=0` |
| `should_decodeAsMoo_when_modernOrdType1WithTifOpg` | Translated command has `ordType=MOO`, `tif=OPG` |
| `should_decodeAsLoo_when_modernOrdType2WithTifOpgAndPrice` | Translated command has `ordType=LOO`, `tif=OPG`, populated `price` |
| `should_rejectAtTranslator_when_legacyOrdTypeMWithoutTif` | Translation produces a synthetic rejection `OrdRejReason=11`, `Text="OrdType=M with TIF=DAY is ambiguous; specify TIF=OPG for opening auction"` |
| `should_decodeAsMoc_when_legacyOrdTypeCWithTifClo` | Translated command has `ordType=MOC`, `tif=CLO`, `price=0` |
| `should_decodeAsMoc_when_modernOrdType1WithTifClo` | Translated command has `ordType=MOC`, `tif=CLO` |
| `should_decodeAsLoc_when_modernOrdType2WithTifCloAndPrice` | Translated command has `ordType=LOC`, `tif=CLO`, populated `price` |
| `should_passThroughGtc_when_tifIs1` | Translated command has `tif=GTC`; no `@SuppressWarnings("unimplemented")` produced; no rejection |

### `PreTradeValidatorAuctionTifTest` (TT-4)

Uses real `PreTradeValidator` with stub `MarketStateStore`. Coherence-check tests run with state set to `CONTINUOUS` to confirm coherence runs first.

| Method | Assertion |
|--------|-----------|
| `should_acceptOpgTif_when_orderTypeIsMoo` | No rejection; pass-through |
| `should_acceptOpgTif_when_orderTypeIsLoo` | No rejection |
| `should_rejectOpgTif_when_orderTypeIsLimit` | Rejection with `OrdRejReason=11` (UnsupportedOrderCharacteristic), `Text="TIF=OPG only valid for MOO/LOO order types"` |
| `should_rejectOpgTif_when_orderTypeIsStop` | Same rejection text; `OrdRejReason=11` |
| `should_acceptCloTif_when_orderTypeIsMoc` | No rejection |
| `should_acceptCloTif_when_orderTypeIsLoc` | No rejection |
| `should_rejectCloTif_when_orderTypeIsLimit` | `OrdRejReason=11`, `Text="TIF=CLO only valid for MOC/LOC order types"` |
| `should_rejectMooWithPrice_when_priceIsPopulated` | `OrdRejReason=11`, `Text="MOO requires no Price"` |
| `should_rejectLooWithoutPrice_when_priceIsZero` | `OrdRejReason=11`, `Text="LOO requires Price"` |
| `should_rejectMocWithPrice_when_priceIsPopulated` | `OrdRejReason=11`, `Text="MOC requires no Price"` |
| `should_rejectLocWithoutPrice_when_priceIsZero` | `OrdRejReason=11`, `Text="LOC requires Price"` |
| `should_rejectLegacyOrdTypeC_when_tifIsDay` | `OrdRejReason=11`, `Text="OrdType=C requires TIF=CLO"` |
| `should_rejectLegacyOrdTypeC_when_tifIsIoc` | Same rejection; `OrdRejReason=11` |
| `should_runCoherenceBeforePhase_when_mooSubmittedDuringContinuousWithDayTif` | Returned rejection text identifies coherence error (e.g. "MOO requires TIF=OPG") with `OrdRejReason=11`, not phase error with `OrdRejReason=4` |
| `should_acceptMooInPreOpen_when_strictPolicy` | No rejection (STRICT) |
| `should_rejectMooInContinuous_when_strictPolicy` | Literal `OrdRejReason=4` (FIX 4.4 TooLateToEnter), `Text="Auction TIF not valid in current trading phase"` |
| `should_rejectMooInUncrossing_when_strictPolicy` | Same: `OrdRejReason=4`, same Text |
| `should_rejectLocInContinuous_when_strictPolicy` | Same: `OrdRejReason=4`, same Text |
| `should_acceptMocInPreClose_when_strictPolicy` | No rejection |
| `should_acceptMooInOpeningCollecting_when_strictPolicy` | No rejection |
| `should_acceptMooInContinuous_when_stagedPolicy` | No rejection — staged routing happens at matching layer |
| `should_rejectMooInClosed_when_stagedPolicy` | Phase enforcement still rejects regardless of policy |

### `PreTradeValidatorTifTest` (extension)

| Method | Assertion |
|--------|-----------|
| `should_acceptOpgTif_when_tifFeatureFlippedImplemented` | OPG no longer rejected at TIF-feature gate (was previously Unimplemented) |
| `should_acceptCloTif_when_tifFeatureFlippedImplemented` | CLO no longer rejected at TIF-feature gate |

> Per T1-1, every assertion in this class that previously expected `OrdRejReason=8` for coherence checks or `OrdRejReason=2` for price-presence has been updated to `OrdRejReason=11`; phase-acceptance checks under STRICT now expect literal `OrdRejReason=4` (FIX 4.4 TooLateToEnter).

### `PreTradeValidatorInstrumentStateTest` (extension)

| Method | Assertion |
|--------|-----------|
| `should_rejectLooInContinuous_when_strictPolicyAndStateIsContinuous` | Literal `OrdRejReason=4` (FIX 4.4 TooLateToEnter), `Text="Auction TIF not valid in current trading phase"` |

### `InstrumentProcessorAuctionPendingQueueTest` (TT-5)

Uses a constructed `InstrumentProcessor` with stub `OrderManager` (Mockito), real `InstrumentStateStore`, and real `AuctionPendingQueue`.

| Method | Assertion |
|--------|-----------|
| `should_routeMooToBook_when_strictAndStateIsPreOpen` | Order added to `OrderBook`; `AuctionPendingQueue` empty; `ExecType=New` event |
| `should_routeMooToBook_when_strictAndStateIsOpeningCollecting` | Order added to `OrderBook`; queue empty |
| `should_rejectMoo_when_strictAndStateIsContinuous` | Rejection event with literal `OrdRejReason=4` and Text "Auction TIF not valid in current trading phase"; book and queue both unchanged |
| `should_rejectMoo_when_strictAndStateIsUncrossing` | Rejection event; book and queue unchanged |
| `should_routeMooToQueue_when_stagedAndStateIsContinuous` | `auctionPendingQueue.addOpening` invoked; book unchanged; `ExecType=New` event |
| `should_routeMocToQueue_when_stagedAndStateIsContinuous` | `auctionPendingQueue.addClosing` invoked; book unchanged |
| `should_routeMocToBook_when_stagedAndStateIsPreClose` | Order added to `OrderBook` directly (drain path or direct insert) |
| `should_drainClosingBoundQueue_when_transitionContinuousToPreClose` | `auctionPendingQueue.drainClosing(insertClosingIntoBookSink)` invoked; closing-bound entries appear in `OrderBook` in FIFO order before any new commands process; opening partition untouched |
| `should_drainOpeningBoundQueue_when_transitionClosedToPreOpen` | `auctionPendingQueue.drainOpening(insertOpeningIntoBookSink)` invoked; opening-bound entries appear in `OrderBook` in FIFO order; closing partition untouched |
| `should_assignFreshTimestamp_when_drainEntersBook` | Drained order's `OrderEntry.entryTimeNanos` reflects drain time, not original arrival time |
| `should_rejectStagedOrder_when_stagedAndStateIsClosed` | Rejection with `OrdRejReason=4` (matches Feature 016 phase rules) |
| `should_rejectStagedOrder_when_stagedAndStateIsHalted` | Rejection with `OrdRejReason=4` |
| `should_rejectStagedOrder_when_stagedAndStateIsSuspended` | Rejection with `OrdRejReason=4` |
| `should_drainBeforeAuctionStrategyRuns_when_collectingTransitionsToUncrossing` | When auction strategy runs, staged orders are visible in book |
| `should_emitStaleCacheCounter_when_matchingLayerRejectsPhaseInDefenceInDepth` | Submit NEW_ORDER for STRICT MOO with deliberately stale `SessionTradingStateCache` while `InstrumentStateStore` is in `CONTINUOUS`; assert wire rejection equals session-layer rejection (`OrdRejReason=4`, same Text); `market.matching.auction.stale_cache_rejections` Micrometer counter increments by 1 (tags `instrumentId`, `orderType=MOO`, `entryPolicy=STRICT`); WARN log line "matching-layer phase rejection (session cache lag): ..." emitted |

### `InstrumentProcessorAuctionFreezeTest` (TT-6)

Uses `FreezeDeadlineSupplier` to position "now" relative to scheduled uncross deadline.

| Method | Assertion |
|--------|-----------|
| `should_acceptNewOrder_when_freezeMillisIsZero` | `new-order-freeze-millis=0`: order accepted in COLLECTING |
| `should_rejectNewOrder_when_withinNewOrderFreezeWindow` | Deadline 4s away, freeze=5000ms: rejection with literal `OrdRejReason=4` (FIX 4.4 TooLateToEnter), `Text="Auction freeze in effect"` |
| `should_acceptNewOrder_when_outsideNewOrderFreezeWindow` | Deadline 6s away, freeze=5000ms: order accepted |
| `should_rejectNewOrder_inUncrossing_when_freezeMillisIsZero` | Existing book-frozen rule still applies; rejection with `OrdRejReason=4` |
| `should_rejectCancel_when_withinCancelFreezeWindow` | Deadline 9s away, cancel-freeze=10000ms; subPhase=COLLECTION: rejection with `CxlRejReason=99` (`CxlRejReason.OTHER`), `Text="Auction freeze in effect"` |
| `should_acceptCancel_when_outsideCancelFreezeWindow` | Deadline 11s away, cancel-freeze=10000ms: cancel accepted |
| `should_rejectCancel_inUncrossing_when_cancelFreezeMillisIsZero` | Cancel rejected in UNCROSSING regardless of freeze setting; rejection with `CxlRejReason=99` and DISTINCT text `"Book frozen during uncrossing"` per T1-1 |
| `should_freezeAllOrderTypesUniformly_when_freezeWindowActive` | DAY, GTC, MOO, LOO, MOC all rejected within freeze window |
| `should_useIndependentFreezeKnobs_when_cancelFreezeMillisDifferentFromNewOrderFreezeMillis` | At deadline-15s with `cancel-freeze=30000` and `new-order-freeze=0`: cancel rejected, new-order accepted |
| `should_evaluateFreezeBeforeStagedRouting_when_stagedPolicyAndWithinFreezeWindow` | STAGED MOO during CONTINUOUS within freeze window: rejection with freeze text, NOT routed to queue |

### `InstrumentProcessorResidualExpiryTest` (TT-7)

| Method | Assertion |
|--------|-----------|
| `should_expireResidualLoo_when_openingAuctionUncrossingCompletesAndPriceDoesNotCross` | LOO with non-crossing limit: `ExecType=Expired` event; `Text="Auction order expired — no fill at uncross"`; order not in book post-uncross |
| `should_expireResidualMoo_when_partiallyFilledAtUncross` | Partial-fill MOO: filled qty produces fill events; remainder produces single `ExecType=Expired` event |
| `should_expireResidualMoc_when_closingAuctionCompletes` | Resting MOC unmatched after closing uncross: `ExecType=Expired` |
| `should_expireResidualLoc_when_priceDoesNotCross` | LOC with non-crossing limit: `ExecType=Expired` |
| `should_expireAllAuctionOnlyOrders_when_closingAuctionHasNoCrossing` | All MOC/LOC awaiting uncross expired with `ExecType=Expired` |
| `should_notExpireDayOrLimit_when_uncrossCompletes` | Resting DAY limits remain in book after uncross |
| `should_clearAuctionPendingQueue_when_transitionToClosed` | Any residual queue entries expired before `CANCEL_ALL_DAY` runs (no overnight survival) |
| `should_emitExpireEventInOrderOfBookPosition_when_multipleResidualsExpire` | Expiry events ordered by price-time priority |

### `InstrumentProcessorStateTransitionTest` (extension)

| Method | Assertion |
|--------|-----------|
| `should_drainClosingBoundQueueIntoBook_when_transitionContinuousToPreClose` | Staged closing-bound entries inserted into book before any new commands |
| `should_drainOpeningBoundQueueIntoBook_when_transitionClosedToPreOpen` | Staged opening-bound entries inserted into book before any new commands |

### `OrderContextStoreTest` (extension)

| Method | Assertion |
|--------|-----------|
| `should_findByCompIdAndClOrdId_when_lookupByCompIdAndClOrdId` | T1-5 canonical lookup: `findByCompIdAndClOrdId(senderCompID, clOrdID)` returns the `OrderContext` for any order owned by that senderCompID |
| `should_resolveAcrossNewSessionId_when_sessionRegistryRefreshesMapping` | After `SessionRegistry` refreshes its `compId → sessionId` mapping at logon, `findByCompIdAndClOrdId` still resolves the order — no re-association method exists; the mapping refresh IS the re-binding |
| `should_populateSenderCompId_when_eventLogCatchUpReplaysFromDurableLog` | `EventLogCatchUpReader.catchUp()` populates `MutableOrderContext.senderCompID` from the audit-enrichment fields in the durable `MatchingCommand` event log |

### `FeatureCatalogTest` (extension)

| Method | Assertion |
|--------|-----------|
| `should_reportImplemented_when_orderTypeIsMooOrLooOrMocOrLoc` | All four `OrderTypeFeature` values return `IMPLEMENTED` |
| `should_reportImplemented_when_tifIsOpgOrClo` | Both `TifFeature.OPG` and `TifFeature.CLO` return `IMPLEMENTED` |
| `should_remainUnimplemented_when_tifIsGtx` | `TifFeature.GTX` returns `Unimplemented(...)` |

---

## Integration / System Tests

### `AuctionTifsSystemTest` (TT-8, Topology A)

End-to-end via FIX: `NewOrderSingle` → matching → `ExecutionReport`. Per T1-7, the production `TradingScheduler` (TD-22) drives the full opening-and-closing auction cycle; tests use `Clock.fixed(...)` time advancement (no `AuctionStateAdminCommand` shortcut, no real wall-clock sleeps). AC-013 through AC-038 are exercised end-to-end against the production pipeline. Two profile variants run via `@Nested` classes: `Strict` (`application-test-strict.yml`) and `Staged` (`application-test-staged.yml`).

Extends `TopologyASystemTest` (project base class).

| Method | Flow |
|--------|------|
| `should_acceptMooLegacy_when_strictAndPreOpen_andFillAtOpeningUncross` | Submit `OrdType=M`, `TIF=2`, `Symbol=AAPL`, sell 100 @ market in PRE_OPEN; opposite limit-buy resting at 100; OPENING_AUCTION uncross fires; `ExecutionReport ExecType=Trade Px=100 Qty=100` (AC-007) |
| `should_acceptMooModern_when_strictAndPreOpen_andFillAtOpeningUncross` | Submit `OrdType=1`, `TIF=2`; same uncross outcome (AC-013) |
| `should_acceptLoo_when_strictAndOpeningCollecting_andFillAtOpeningUncross` | Submit `OrdType=2`, `TIF=2`, `Price=99` during COLLECTING; uncross at 100 includes LOO fill (LOO@99 buying — non-crossing for sell side; rephrase per scenario) (AC-014, AC-009) |
| `should_rejectMoo_when_strictAndContinuous` | Submit MOO during CONTINUOUS: `ExecutionReport ExecType=Reject OrdRejReason=4 Text="Auction TIF not valid in current trading phase"` (AC-015) |
| `should_rejectLoc_when_strictAndContinuous` | LOC during CONTINUOUS rejected with `OrdRejReason=4` and auction-phase text (AC-017) |
| `should_crossMooBuyAtClearingPrice_when_marketHasAsks` (T1-3a) | Submit MOO buy 100 in PRE_OPEN; opposite-side ask resting at 102; opening uncross fires; `ExecutionReport ExecType=Trade Px=102 Qty=100` — verifies `AuctionPriceUtil.effectivePriceFor` returns `Long.MAX_VALUE` for MOO buy |
| `should_crossMocSellAtClearingPrice_when_marketHasBids` (T1-3a) | Submit MOC sell 100 in PRE_CLOSE; opposite-side bid resting at 98; closing uncross fires; `ExecutionReport ExecType=Trade Px=98 Qty=100` — verifies effective price `Long.MIN_VALUE` for MOC sell |
| `should_unmarkLooBelowClearingPrice_andExpireResidual` (T1-3a) | Submit LOO buy 100@90 in PRE_OPEN; opposite ask resting at 100; opening uncross clears at 100; LOO does not fill (90 < 100); `ExecutionReport ExecType=Expired` after uncross |
| `should_acceptMocLegacy_when_strictAndPreClose_andFillAtClosingUncross` | Submit `OrdType=C`, `TIF=5` during PRE_CLOSE; closing uncross fills (AC-008, AC-016) |
| `should_acceptMocModern_when_strictAndPreClose_andFillAtClosingUncross` | Submit `OrdType=1`, `TIF=5`; same outcome |
| `should_acceptLoc_when_strictAndPreClose_andFillAtClosingUncross` | `OrdType=2`, `TIF=5`, populated Price (AC-010) |
| `should_rejectAuctionOrder_when_strictAndUncrossing` | Submit MOO during OPENING_AUCTION UNCROSSING sub-phase: rejected with `OrdRejReason=4` (AC-018) |
| `should_rejectMooWithPrice_when_priceFieldPopulated` | `OrdType=1` + `TIF=2` + Price=100: rejected with `OrdRejReason=11`, `Text="MOO requires no Price"` (AC-003) |
| `should_rejectLooWithoutPrice_when_priceFieldMissing` | `OrdType=2` + `TIF=2` + no Price: rejected with `OrdRejReason=11`, `Text="LOO requires Price"` (AC-004) |
| `should_rejectMocWithPrice_when_priceFieldPopulated` | `OrdRejReason=11`, `Text="MOC requires no Price"` (AC-005) |
| `should_rejectLocWithoutPrice_when_priceFieldMissing` | `OrdRejReason=11`, `Text="LOC requires Price"` (AC-006) |
| `should_rejectOpgOnLimitOrder_when_tifIncoherent` | `OrdType=2 + TIF=2` with no Price → `OrdRejReason=11` "LOO requires Price"; `OrdType=Stop + TIF=2` → `OrdRejReason=11` "TIF=OPG only valid for MOO/LOO order types" (AC-001) |
| `should_rejectCloOnLimitOrder_when_tifIncoherent` | `OrdType=Stop + TIF=5` rejected with `OrdRejReason=11` and CLO text (AC-002) |
| `should_rejectLegacyCWithDayTif_when_coherenceCheck` | `OrdType=C + TIF=0` rejected with `OrdRejReason=11` "OrdType=C requires TIF=CLO" (AC-011) |
| `should_runCoherenceBeforePhase_when_mooDayDuringContinuous` | MOO with non-OPG TIF in CONTINUOUS returns coherence error (`OrdRejReason=11`), not phase error (`OrdRejReason=4`) (AC-012) |
| `should_stageLooInQueue_when_stagedAndContinuous_andFillAtNextOpeningUncross` (Staged) | Submit LOO during CONTINUOUS: immediate `ExecType=New`; depth-of-book broadcast unchanged; at next OPENING_AUCTION, fill produced (AC-019, AC-025, AC-027) |
| `should_stageMocInQueue_when_stagedAndContinuous_andFillAtClosingUncross` (Staged) | MOC accepted with `ExecType=New`; held in queue; closing uncross fills (AC-020, AC-026) |
| `should_rejectStagedOrder_when_stagedAndClosedOrHaltedOrSuspended` (Staged) | Rejections with `OrdRejReason=4` in CLOSED/HALTED/SUSPENDED (AC-021) |
| `should_expireLoo_when_priceDoesNotCrossOpeningAuctionPrice` | LOO buy@95 with auction price 100: `ExecType=Expired` Text="Auction order expired — no fill at uncross" (AC-022) |
| `should_expirePartialMoo_when_partialFill` | MOO sell 200 with 100 buy@market resting; 100 filled, 100 expired (AC-023) |
| `should_expireStagedMoc_when_uncrossHasNoCrossing` (Staged) | Staged MOC with no opposite side: `ExecType=Expired` after closing uncross (AC-024) |
| `should_cancelStagedMoc_when_inAuctionPendingQueue` (Staged) | Submit MOC; cancel before drain: `ExecType=Canceled` (AC-029) |
| `should_cancelMocAfterDrain_when_inOrderBook` (Staged) | Submit MOC; transition to PRE_CLOSE drains; cancel after drain: `ExecType=Canceled` via book-cancel path (AC-030) |
| `should_acceptNewOrder_when_freezeMillisIsZero` | `new-order-freeze-millis=0`: orders accepted throughout COLLECTING (AC-031) |
| `should_rejectNewOrder_when_withinFreezeWindow` | `new-order-freeze-millis=5000`: order at deadline-4s rejected with `OrdRejReason=4` Text "Auction freeze in effect"; at deadline-6s accepted (AC-032) |
| `should_rejectNewOrder_inUncrossing_when_freezeMillisIsZero` | Order during UNCROSSING rejected with `OrdRejReason=4` (AC-033) |
| `should_acceptCancel_when_cancelFreezeMillisIsZero` | Cancels accepted in COLLECTING; rejected with `CxlRejReason=99` Text "Book frozen during uncrossing" in UNCROSSING (AC-034) |
| `should_rejectCancel_when_withinCancelFreezeWindow` | `cancel-freeze-millis=10000`: cancel at deadline-9s (subPhase=COLLECTION) rejected with `CxlRejReason=99`, `Text="Auction freeze in effect"`; at deadline-11s accepted (AC-035) |
| `should_rejectCancel_inUncrossing_when_cancelFreezeMillisIsZero` | Cancel during UNCROSSING rejected with `CxlRejReason=99` and DISTINCT text "Book frozen during uncrossing" (per T1-1) regardless of freeze (AC-036) |
| `should_freezeAllOrderTypes_when_withinFreezeWindow` | `new-order-freeze-millis=5000`: DAY, GTC, LOO, MOC all rejected within window with `OrdRejReason=4` and same Text (AC-037) |
| `should_useIndependentFreezeKnobs_when_asymmetricFreeze` | `cancel-freeze=30000`, `new-order-freeze=0`: at deadline-15s, cancel rejected, new order accepted (AC-038) |

### `TopologyCAuctionTifsSystemTest` (TT-8, Topology C)

Mirrors `AuctionTifsSystemTest` extending `TopologyCRelaySystemTest`. The same 32 test method names and flows apply. Verifies the auction TIF/order-type behaviour in the relay topology where matching events traverse SBE-encoded Chronicle Queue + relay → consumer path.

Per `test-topology-matrix.md`, only the most representative scenarios per AC are mirrored — specifically those where SBE field encoding is at risk. The Topology C class is structured as a thin extension that re-runs every method via the parent harness; the test author can `@Disabled` any pure-validation cases that add no SBE coverage value (coherence rejections, freeze rejections — these go through the same Reject path as existing tests). Acceptance: at minimum the wire-shape tests for MOO/LOO/MOC/LOC encoding (AC-007 through AC-010, AC-013, AC-014, AC-016) and the staged drain scenarios (AC-019, AC-026, AC-027) are exercised in Topology C.

### `GtcPersistenceSystemTest` (TT-9, Topology A)

Extends `TopologyASystemTest`. Uses the live FIX session layer; orchestrates session disconnect/reconnect via the test harness's session-control helpers. Per T1-4, GTC carry-over default flips to `true` (F-029 ADR-019), so this test class no longer needs an explicit YAML profile setting `gtc-carry-over: true` — that is the default.

| Method | Flow |
|--------|------|
| `should_queryGtcOrder_when_sessionReconnectsWithinTradingDay` | Submit GTC limit; disconnect FIX session; reconnect same logon; submit `OrderStatusRequest` for the GTC's `ClOrdID`: `ExecutionReport` with current state returned (AC-039) |
| `should_matchAgainstRestingGtc_when_aggressiveOrderArrivesDuringDisconnect` | Resting GTC bid; disconnect owner session; second session sells aggressively against GTC; fill produced and routed to GTC owner's session log (verified post-reconnect) (AC-040) |
| `should_preserveGtcOrders_when_cancelAllDayRunsAtEod` | Submit DAY + GTC; trigger EOD `CANCEL_ALL_DAY`; DAY orders cancelled, GTC remains (AC-043) |
| `should_acceptCrossSessionGtcQuery_when_loggedInOnNewTcpConnection` | Submit GTC; full disconnect and new session creation with same senderCompID (potentially new session-id); `OrderStatusRequest` returns the GTC's state without "not found" (AC-044) |
| `should_acceptCrossSessionGtcCancel_when_loggedInOnNewTcpConnection` | Same setup; `OrderCancelRequest` succeeds with `ExecType=Canceled` (AC-045) |
| `should_findOrderByCompIdAndClOrdId_afterProcessRestart_withNewSessionId` | T1-5 replacement for the old `should_reAssociateGtcBySenderCompId_when_sessionIdRegeneratedAtLogon` AC-046 method: submit GTC; force process restart so a new sessionId is generated for the same senderCompID at next logon; `OrderStatusRequest` resolves via `OrderContextStore.findByCompIdAndClOrdId(senderCompID, clOrdID)` and returns the GTC's state without "not found" (AC-046) |
| `gtc_cancellable_acrossProcessRestart_byOriginalCompId` | T1-5 (Topology B/C-targeted variant): submit GTC; force process restart; reconnect with same senderCompID on a new TCP session; `OrderCancelRequest` succeeds via the canonical `findByCompIdAndClOrdId` lookup; `ExecType=Canceled` returned |
| `stagedAuctionOrder_cancellable_acrossProcessRestart_byOriginalCompId` | T1-5 (Topology B/C-targeted variant): submit STAGED MOC during CONTINUOUS so it sits in `AuctionPendingQueue`; force process restart before drain; reconnect; `OrderCancelRequest` resolves via `findByCompIdAndClOrdId` and removes the entry from the recovered queue; `ExecType=Canceled` returned |
| `should_reportImplementedFeatures_when_queryingFeatureCatalog` | FIX query of feature catalog (Feature 034 surface) returns MOO/LOO/MOC/LOC/OPG/CLO IMPLEMENTED, GTX Unimplemented (AC-047, AC-048, AC-049) |

### `TopologyCGtcPersistenceSystemTest` (TT-9, Topology C)

Mirrors `GtcPersistenceSystemTest` extending `TopologyCRelaySystemTest`. Verifies cross-session GTC ownership and re-association in a topology that exercises the SBE-encoded session-id wire fields.

### `SessionRecoverySystemTest` (extension, TT-10)

| Method | Flow |
|--------|------|
| `should_restoreGtcOrder_when_processRestarts` | Submit GTC limit; submit DAY limit at higher priority; force process restart; verify both sides recover via `MatchingRecoveryCoordinator` (matching state) and `EventLogCatchUpReader` (session state); GTC remains in book at original price-time priority (AC-041); subsequent participant cancel of the GTC succeeds (AC-042) |

### `EodResetSystemTest` (extension, TT-11)

| Method | Flow |
|--------|------|
| `should_preserveGtcOrders_when_cancelAllDayRuns` | Submit DAY + GTC at multiple price levels; trigger EOD reset (`runAdminCut`); assert DAY orders all cancelled (`ExecType=Canceled`); GTC orders remain in book; market data depth reflects only GTC (AC-043 — explicit traceability) |

### `TopologyCEodResetSystemTest` (extension)

Mirrors the new `should_preserveGtcOrders_when_cancelAllDayRuns` method.

### `MarketPhasesAuctionsSystemTest` (extension, TT-12)

| Method | Flow |
|--------|------|
| `should_blockNewOrders_when_withinFreezeWindow` | Configure `new-order-freeze-millis=5000`; submit DAY limit at deadline-4s during COLLECTING: rejection with literal `OrdRejReason=4` (FIX 4.4 TooLateToEnter), `Text="Auction freeze in effect"` |
| `should_blockCancels_when_withinCancelFreezeWindow` | Configure `cancel-freeze-millis=10000`; cancel at deadline-9s during COLLECTION rejected with `CxlRejReason=99`, `Text="Auction freeze in effect"` (and during UNCROSSING with distinct text "Book frozen during uncrossing" per T1-1) |

### `TopologyCMarketPhasesAuctionsSystemTest` (extension)

Mirrors the two freeze-window methods above.

---

## Performance Tests (JMH)

Per TT-13: **no new JMH benchmarks added in this feature.**

Rationale:
- The matching hot path (`OrderBook.match` sweep, `ClobMatchingEngine`) is not modified by Feature 035. Existing `OrderBookBench` and `MatchingHotPathBench` benchmarks remain valid and continue to provide hot-path coverage.
- New code in `AuctionPendingQueue.drain()` runs only at COLLECTING-phase entry — at most twice per instrument per day. It is not on any latency-critical path. Allocation correctness is verified at unit-test scope by `AuctionPendingQueueTest.should_notAllocateIterator_when_drainOpeningCalled`.
- New freeze-window evaluation in `InstrumentProcessor.processCommand` is a single nanosecond comparison plus a boolean check — no measurable hot-path overhead.

If production data later shows the residual-expiry sweep is allocating per-fill, add a targeted benchmark `AuctionResidualExpiryBench` in `market-matching`. Tracked as a follow-up note in the Gaps section.

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Type |
|-------|-----------|----------------|------|
| AC-001 | `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_rejectOpgTif_when_orderTypeIsLimit`, `should_rejectOpgTif_when_orderTypeIsStop`, `should_rejectOpgOnLimitOrder_when_tifIncoherent` | Unit/System |
| AC-002 | `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_rejectCloTif_when_orderTypeIsLimit`, `should_rejectCloOnLimitOrder_when_tifIncoherent` | Unit/System |
| AC-003 | `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_rejectMooWithPrice_when_priceIsPopulated`, `should_rejectMooWithPrice_when_priceFieldPopulated` | Unit/System |
| AC-004 | `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_rejectLooWithoutPrice_when_priceIsZero`, `should_rejectLooWithoutPrice_when_priceFieldMissing` | Unit/System |
| AC-005 | `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_rejectMocWithPrice_when_priceIsPopulated`, `should_rejectMocWithPrice_when_priceFieldPopulated` | Unit/System |
| AC-006 | `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_rejectLocWithoutPrice_when_priceIsZero`, `should_rejectLocWithoutPrice_when_priceFieldMissing` | Unit/System |
| AC-007 | `FIXTranslatorNewOrderTest`, `AuctionTifsSystemTest` | `should_decodeAsMoo_when_legacyOrdTypeMWithTifOpg`, `should_acceptMooLegacy_when_strictAndPreOpen_andFillAtOpeningUncross` | Unit/System |
| AC-008 | `FIXTranslatorNewOrderTest`, `AuctionTifsSystemTest` | `should_decodeAsMoc_when_legacyOrdTypeCWithTifClo`, `should_acceptMocLegacy_when_strictAndPreClose_andFillAtClosingUncross` | Unit/System |
| AC-009 | `FIXTranslatorNewOrderTest`, `AuctionTifsSystemTest` | `should_decodeAsLoo_when_modernOrdType2WithTifOpgAndPrice`, `should_acceptLoo_when_strictAndOpeningCollecting_andFillAtOpeningUncross` | Unit/System |
| AC-010 | `FIXTranslatorNewOrderTest`, `AuctionTifsSystemTest` | `should_decodeAsLoc_when_modernOrdType2WithTifCloAndPrice`, `should_acceptLoc_when_strictAndPreClose_andFillAtClosingUncross` | Unit/System |
| AC-011 | `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_rejectLegacyOrdTypeC_when_tifIsDay`, `should_rejectLegacyOrdTypeC_when_tifIsIoc`, `should_rejectLegacyCWithDayTif_when_coherenceCheck` | Unit/System |
| AC-012 | `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_runCoherenceBeforePhase_when_mooSubmittedDuringContinuousWithDayTif`, `should_runCoherenceBeforePhase_when_mooDayDuringContinuous` | Unit/System |
| AC-013 | `InstrumentProcessorAuctionPendingQueueTest`, `AuctionTifsSystemTest` | `should_routeMooToBook_when_strictAndStateIsPreOpen`, `should_acceptMooModern_when_strictAndPreOpen_andFillAtOpeningUncross` | Unit/System |
| AC-014 | `InstrumentProcessorAuctionPendingQueueTest`, `AuctionTifsSystemTest` | `should_routeMooToBook_when_strictAndStateIsOpeningCollecting`, `should_acceptLoo_when_strictAndOpeningCollecting_andFillAtOpeningUncross` | Unit/System |
| AC-015 | `InstrumentProcessorAuctionPendingQueueTest`, `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_rejectMoo_when_strictAndStateIsContinuous`, `should_rejectMooInContinuous_when_strictPolicy`, `should_rejectMoo_when_strictAndContinuous` | Unit/System |
| AC-016 | `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_acceptMocInPreClose_when_strictPolicy`, `should_acceptMocLegacy_when_strictAndPreClose_andFillAtClosingUncross` | Unit/System |
| AC-017 | `PreTradeValidatorAuctionTifTest`, `PreTradeValidatorInstrumentStateTest`, `AuctionTifsSystemTest` | `should_rejectLocInContinuous_when_strictPolicy`, `should_rejectLooInContinuous_when_strictPolicyAndStateIsContinuous`, `should_rejectLoc_when_strictAndContinuous` | Unit/System |
| AC-018 | `InstrumentProcessorAuctionPendingQueueTest`, `PreTradeValidatorAuctionTifTest`, `AuctionTifsSystemTest` | `should_rejectMoo_when_strictAndStateIsUncrossing`, `should_rejectMooInUncrossing_when_strictPolicy`, `should_rejectAuctionOrder_when_strictAndUncrossing` | Unit/System |
| AC-019 | `InstrumentProcessorAuctionPendingQueueTest`, `AuctionTifsSystemTest` | `should_routeMooToQueue_when_stagedAndStateIsContinuous`, `should_stageLooInQueue_when_stagedAndContinuous_andFillAtNextOpeningUncross` | Unit/System |
| AC-020 | `InstrumentProcessorAuctionPendingQueueTest`, `AuctionTifsSystemTest` | `should_routeMocToQueue_when_stagedAndStateIsContinuous`, `should_stageMocInQueue_when_stagedAndContinuous_andFillAtClosingUncross` | Unit/System |
| AC-021 | `InstrumentProcessorAuctionPendingQueueTest`, `AuctionTifsSystemTest` | `should_rejectStagedOrder_when_stagedAndStateIsClosed`, `should_rejectStagedOrder_when_stagedAndStateIsHalted`, `should_rejectStagedOrder_when_stagedAndStateIsSuspended`, `should_rejectStagedOrder_when_stagedAndClosedOrHaltedOrSuspended` | Unit/System |
| AC-022 | `InstrumentProcessorResidualExpiryTest`, `AuctionTifsSystemTest` | `should_expireResidualLoo_when_openingAuctionUncrossingCompletesAndPriceDoesNotCross`, `should_expireLoo_when_priceDoesNotCrossOpeningAuctionPrice` | Unit/System |
| AC-023 | `InstrumentProcessorResidualExpiryTest`, `AuctionTifsSystemTest` | `should_expireResidualMoo_when_partiallyFilledAtUncross`, `should_expirePartialMoo_when_partialFill` | Unit/System |
| AC-024 | `InstrumentProcessorResidualExpiryTest`, `AuctionTifsSystemTest` | `should_clearAuctionPendingQueue_when_transitionToClosed`, `should_expireStagedMoc_when_uncrossHasNoCrossing` | Unit/System |
| AC-025 | `AuctionTifsSystemTest` | `should_stageLooInQueue_when_stagedAndContinuous_andFillAtNextOpeningUncross` (depth-of-book assertion) | System |
| AC-026 | `InstrumentProcessorAuctionPendingQueueTest`, `InstrumentProcessorStateTransitionTest`, `AuctionTifsSystemTest` | `should_drainClosingBoundQueue_when_transitionContinuousToPreClose`, `should_drainClosingBoundQueueIntoBook_when_transitionContinuousToPreClose`, `should_stageMocInQueue_when_stagedAndContinuous_andFillAtClosingUncross` | Unit/System |
| AC-027 | `InstrumentProcessorAuctionPendingQueueTest`, `InstrumentProcessorStateTransitionTest`, `AuctionTifsSystemTest` | `should_drainOpeningBoundQueue_when_transitionClosedToPreOpen`, `should_drainOpeningBoundQueueIntoBook_when_transitionClosedToPreOpen`, `should_stageLooInQueue_when_stagedAndContinuous_andFillAtNextOpeningUncross` | Unit/System |
| AC-028 | `InstrumentProcessorAuctionPendingQueueTest` | `should_assignFreshTimestamp_when_drainEntersBook` | Unit |
| AC-029 | `AuctionTifsSystemTest` | `should_cancelStagedMoc_when_inAuctionPendingQueue` | System |
| AC-030 | `AuctionTifsSystemTest` | `should_cancelMocAfterDrain_when_inOrderBook` | System |
| AC-031 | `InstrumentProcessorAuctionFreezeTest`, `InstrumentStateStoreFreezeTest`, `AuctionTifsSystemTest` | `should_acceptNewOrder_when_freezeMillisIsZero`, `should_returnFalse_when_freezeMillisIsZero`, `should_acceptNewOrder_when_freezeMillisIsZero` (system) | Unit/System |
| AC-032 | `InstrumentProcessorAuctionFreezeTest`, `InstrumentStateStoreFreezeTest`, `AuctionTifsSystemTest`, `MarketPhasesAuctionsSystemTest` | `should_rejectNewOrder_when_withinNewOrderFreezeWindow`, `should_acceptNewOrder_when_outsideNewOrderFreezeWindow`, `should_returnTrue_when_withinFreezeWindow`, `should_rejectNewOrder_when_withinFreezeWindow`, `should_blockNewOrders_when_withinFreezeWindow` | Unit/System |
| AC-033 | `InstrumentProcessorAuctionFreezeTest`, `AuctionTifsSystemTest` | `should_rejectNewOrder_inUncrossing_when_freezeMillisIsZero`, `should_rejectNewOrder_inUncrossing_when_freezeMillisIsZero` (system) | Unit/System |
| AC-034 | `InstrumentProcessorAuctionFreezeTest`, `AuctionTifsSystemTest` | `should_acceptCancel_when_outsideCancelFreezeWindow`, `should_rejectCancel_inUncrossing_when_cancelFreezeMillisIsZero`, `should_acceptCancel_when_cancelFreezeMillisIsZero` | Unit/System |
| AC-035 | `InstrumentProcessorAuctionFreezeTest`, `AuctionTifsSystemTest`, `MarketPhasesAuctionsSystemTest` | `should_rejectCancel_when_withinCancelFreezeWindow`, `should_acceptCancel_when_outsideCancelFreezeWindow`, `should_rejectCancel_when_withinCancelFreezeWindow` (system), `should_blockCancels_when_withinCancelFreezeWindow` | Unit/System |
| AC-036 | `InstrumentProcessorAuctionFreezeTest`, `AuctionTifsSystemTest` | `should_rejectCancel_inUncrossing_when_cancelFreezeMillisIsZero`, `should_rejectCancel_inUncrossing_when_cancelFreezeMillisIsZero` (system) | Unit/System |
| AC-037 | `InstrumentProcessorAuctionFreezeTest`, `AuctionTifsSystemTest` | `should_freezeAllOrderTypesUniformly_when_freezeWindowActive`, `should_freezeAllOrderTypes_when_withinFreezeWindow` | Unit/System |
| AC-038 | `InstrumentProcessorAuctionFreezeTest`, `InstrumentStateStoreFreezeTest`, `AuctionTifsSystemTest` | `should_useIndependentFreezeKnobs_when_cancelFreezeMillisDifferentFromNewOrderFreezeMillis`, `should_handleAsymmetricKnobs_when_cancelFreezeLargerThanNewOrderFreezeMillis`, `should_useIndependentFreezeKnobs_when_asymmetricFreeze` | Unit/System |
| AC-039 | `GtcPersistenceSystemTest`, `TopologyCGtcPersistenceSystemTest` | `should_queryGtcOrder_when_sessionReconnectsWithinTradingDay` | System |
| AC-040 | `GtcPersistenceSystemTest` | `should_matchAgainstRestingGtc_when_aggressiveOrderArrivesDuringDisconnect` | System |
| AC-041 | `SessionRecoverySystemTest` | `should_restoreGtcOrder_when_processRestarts` | System |
| AC-042 | `SessionRecoverySystemTest` | `should_restoreGtcOrder_when_processRestarts` (cancel sub-assertion) | System |
| AC-043 | `EodResetSystemTest`, `TopologyCEodResetSystemTest`, `GtcPersistenceSystemTest` | `should_preserveGtcOrders_when_cancelAllDayRuns`, `should_preserveGtcOrders_when_cancelAllDayRunsAtEod` | System |
| AC-044 | `GtcPersistenceSystemTest`, `TopologyCGtcPersistenceSystemTest` | `should_acceptCrossSessionGtcQuery_when_loggedInOnNewTcpConnection` | System |
| AC-045 | `GtcPersistenceSystemTest`, `TopologyCGtcPersistenceSystemTest` | `should_acceptCrossSessionGtcCancel_when_loggedInOnNewTcpConnection` | System |
| AC-046 | `GtcPersistenceSystemTest`, `OrderContextStoreTest` | `should_findOrderByCompIdAndClOrdId_afterProcessRestart_withNewSessionId`, `should_findByCompIdAndClOrdId_when_lookupByCompIdAndClOrdId`, `should_resolveAcrossNewSessionId_when_sessionRegistryRefreshesMapping`, `should_populateSenderCompId_when_eventLogCatchUpReplaysFromDurableLog`, `gtc_cancellable_acrossProcessRestart_byOriginalCompId`, `stagedAuctionOrder_cancellable_acrossProcessRestart_byOriginalCompId` | Unit/System |
| AC-047 | `FeatureCatalogTest`, `GtcPersistenceSystemTest` | `should_reportImplemented_when_orderTypeIsMooOrLooOrMocOrLoc`, `should_reportImplementedFeatures_when_queryingFeatureCatalog` | Unit/System |
| AC-048 | `FeatureCatalogTest`, `GtcPersistenceSystemTest`, `PreTradeValidatorTifTest` | `should_reportImplemented_when_tifIsOpgOrClo`, `should_acceptOpgTif_when_tifFeatureFlippedImplemented`, `should_acceptCloTif_when_tifFeatureFlippedImplemented`, `should_reportImplementedFeatures_when_queryingFeatureCatalog` | Unit/System |
| AC-049 | `FeatureCatalogTest`, `GtcPersistenceSystemTest` | `should_remainUnimplemented_when_tifIsGtx`, `should_reportImplementedFeatures_when_queryingFeatureCatalog` (GTX assertion) | Unit/System |

All 49 acceptance criteria (AC-001 through AC-049) are covered.

---

## Test Configuration

### Topology

System tests run on Topology A (default) and Topology C (relay) per the existing project pattern. Unit tests are topology-agnostic.

### YAML profiles

Two new system-test profile files are added under `market-system-tests/src/test/resources/`:

**`application-test-strict.yml`**

```yaml
market:
  matching:
    auction:
      entry-policy: STRICT
      new-order-freeze-millis: 0
      cancel-freeze-millis: 0
```

**`application-test-staged.yml`**

```yaml
market:
  matching:
    auction:
      entry-policy: STAGED
      new-order-freeze-millis: 0
      cancel-freeze-millis: 0
```

**`application-test-freeze.yml`** (used by freeze-window scenarios in `AuctionTifsSystemTest` and `MarketPhasesAuctionsSystemTest`)

```yaml
market:
  matching:
    auction:
      entry-policy: STRICT
      new-order-freeze-millis: 5000
      cancel-freeze-millis: 10000
```

**`application-test-freeze-asymmetric.yml`** (used by AC-038)

```yaml
market:
  matching:
    auction:
      entry-policy: STRICT
      new-order-freeze-millis: 0
      cancel-freeze-millis: 30000
```

Per the user's auto-memory, any nested record in `MarketProperties.Auction` must carry `@ConstructorBinding` to avoid silent null binding under mixed CLI+YAML sources.

### Time Representation

Unit tests use `FreezeDeadlineSupplier` (a `LongSupplier`) injected into `InstrumentStateStore` and `InstrumentProcessor` to position "now" relative to the auction uncross deadline without sleeping. Production code passes `tradingScheduler::nextUncrossDeadlineNanos`; tests pass a controllable supplier.

System tests inject `Clock.fixed(...)` into the production `TradingScheduler` (T1-7 / TD-22) and advance it deterministically via `clock.advance(Duration.ofSeconds(...))` between scheduled phase boundaries. This replaces both the previous "accelerated phase times + Awaitility" approach and the test-only `AuctionStateAdminCommand` shortcut — system tests now exercise the same code path that drives production. AC-013 through AC-038 are end-to-end against the production pipeline.

### JUnit 5 Tags

| Tag | Meaning |
|-----|---------|
| (none) | Unit tests — fast, no I/O |
| `@Tag("system")` | System tests — run with full Spring context and FIX session layer |

System tests are excluded from the default `mvn test` run via the existing project surefire configuration; run via `mvn verify` or `mvn test -Dgroups=system`.

### Test Package Structure

```
market-matching/src/test/java/com/soliscode/market/matching/
  AuctionPendingQueueTest.java
  AuctionPriceUtilTest.java                   # T1-3a
  AuctionUncrossDeadlineCalculatorTest.java   # T1-7
  InstrumentStateStoreFreezeTest.java
  InstrumentProcessorAuctionPendingQueueTest.java
  InstrumentProcessorAuctionFreezeTest.java
  InstrumentProcessorResidualExpiryTest.java
  fixtures/
    AuctionPendingQueueFixture.java
    AllocCountingConsumer.java                # JVM-portable Iterator-flagging wrapper (T1-2)
    FreezeDeadlineSupplier.java

market-session/src/test/java/com/soliscode/market/session/
  PreTradeValidatorAuctionTifTest.java
  (extensions to FIXTranslatorNewOrderTest, PreTradeValidatorTifTest,
   PreTradeValidatorInstrumentStateTest, OrderContextStoreTest,
   SessionTradingStateCacheTest)               # +T1-6 PhaseSnapshot

market-api/src/test/java/com/soliscode/market/api/
  OrderTypeRequiresParticipantPriceTest.java   # T1-3b
  (extension to FeatureCatalogTest)

market-app/src/test/java/com/soliscode/market/app/
  TradingSchedulerTest.java                    # T1-7

market-system-tests/src/test/java/com/soliscode/market/systemtest/
  AuctionTifsSystemTest.java
  TopologyCAuctionTifsSystemTest.java
  GtcPersistenceSystemTest.java
  TopologyCGtcPersistenceSystemTest.java
  (extensions to SessionRecoverySystemTest, EodResetSystemTest,
   TopologyCEodResetSystemTest, MarketPhasesAuctionsSystemTest,
   TopologyCMarketPhasesAuctionsSystemTest)

market-system-tests/src/test/resources/
  application-test-strict.yml
  application-test-staged.yml
  application-test-freeze.yml
  application-test-freeze-asymmetric.yml
```

---

## Gaps and Risks

### Gaps

| Gap | Description | Mitigation |
|-----|-------------|-----------|
| Cross-session GTC ownership re-association | RESOLVED by T1-5: `OrderContextStore` is now re-keyed by senderCompID with a canonical `findByCompIdAndClOrdId(senderCompID, clOrdID)` lookup. The conditional `reassociateBySenderCompID(...)` method is removed entirely; `SessionRegistry`'s logon-time mapping refresh IS the re-binding. `GtcPersistenceSystemTest.should_findOrderByCompIdAndClOrdId_afterProcessRestart_withNewSessionId` covers the canonical case directly; no `@Disabled` gate remains. | Removed gate; tests are unconditional. |
| Freeze-window UNCROSSING deterministic time | Freeze unit tests rely on `FreezeDeadlineSupplier` for deterministic deadline arithmetic. Per T1-7, system tests now drive the production `TradingScheduler` with `Clock.fixed(...)` time advancement — no `Thread.sleep`, no `Awaitility` polling for phase transitions, no jitter. The unit tests still carry the precision-sensitive nano-edge coverage; system tests carry the end-to-end integration coverage against the production pipeline. | Covered by the `FreezeDeadlineSupplier` fixture (unit) and `Clock.fixed(...)` injection into `TradingScheduler` (system). |
| Allocation-free drain measurement | RESOLVED by T1-2: TT-1's `should_notAllocateIterator_when_drainOpeningCalled` is now a structural assertion (a wrapper / subclass of `Long2ObjectHashMap` flags any `Iterator` instantiation during drain). Works on every JVM without `Assumptions.assumeTrue(...)` skips. | None required; structural assertion is JVM-portable. |
| Topology B coverage | This feature has no Topology B counterpart per the test-topology-matrix scope (auction TIFs are not yet in the B mirror set). | Acceptable — Topology C exercises the SBE-encoded relay path which is the highest-value coverage gap for these new fields. Topology B coverage can be added later if a regression is observed. |
| Market-data depth assertion in STAGED mode (AC-025) | The system test asserts that depth-of-book broadcast does not include staged orders. This crosses into `market-marketdata`. The assertion uses a market-data subscriber within the same Topology A context; it does not exercise the full `market-marketdata` SBE path. | Topology C port of `AuctionTifsSystemTest` extends this assertion across the relay; full market-data SBE coverage is owned by Feature 006-aligned tests. |

### Risks

| Risk | Likelihood | Impact | Mitigation |
|------|-----------|--------|-----------|
| Coherence-vs-phase ordering regression | Medium | Validator could regress to running phase check first; would break AC-012 | `should_runCoherenceBeforePhase_when_mooSubmittedDuringContinuousWithDayTif` pins the order; document it as a structural invariant in the validator class Javadoc |
| Drain-on-transition dropped during refactor | Medium | Staged orders never reach the book; auction has nothing to match | Two-layer coverage: `InstrumentProcessorAuctionPendingQueueTest.should_drainClosingBoundQueue_when_transitionContinuousToPreClose` (unit) and `AuctionTifsSystemTest.should_stageMocInQueue_when_stagedAndContinuous_andFillAtClosingUncross` (system) |
| Freeze-window evaluation off-by-one | Medium | Freeze rejects 1ns too early or 1ns too late | `InstrumentStateStoreFreezeTest.should_returnTrueOnEdgeAtExactDeadline_when_withinWindow` and `should_returnFalseOneNanoOutsideWindow_when_outsideWindow` pin the inclusive lower / exclusive upper boundary |
| GTC re-association loses fill notifications during disconnect | Medium | Owner reconnects, session log replay misses fills produced during disconnect | `GtcPersistenceSystemTest.should_matchAgainstRestingGtc_when_aggressiveOrderArrivesDuringDisconnect` covers exactly this — relies on existing `EventLogCatchUpReader.catchUp()` rails (Feature 009) |
| `AuctionPendingQueue` partition leak across days | Low | Stale entries from yesterday's queue participate in today's auction | `InstrumentProcessorResidualExpiryTest.should_clearAuctionPendingQueue_when_transitionToClosed` pins clear-on-CLOSED behaviour |

---

## Change Log

| Date | Sweep | Summary |
|------|-------|---------|
| 2026-05-04 | T1-1 .. T1-7 design-review fixes | T1-1: every assertion that referenced `OrdRejReason=8` for coherence/phase or `OrdRejReason=2` for price-presence updated to FIX-spec-correct values — `OrdRejReason=11` for coherence + price-presence, literal `OrdRejReason=4` (FIX 4.4 TooLateToEnter) for STRICT phase-acceptance and new-order freeze, `CxlRejReason=99` for both cancel-freeze paths with distinct text ("Auction freeze in effect" vs "Book frozen during uncrossing"). T1-2: `AuctionPendingQueueTest` rewritten for two-partition + tombstone + FIFO semantics with the new `addOpening`/`addClosing`/`drainOpening`/`drainClosing` API; allocation-counting assertion now structural and JVM-portable (Iterator-flagging wrapper). T1-3a: new `AuctionPriceUtilTest`; new MOO/MOC/LOO uncross scenarios in `AuctionTifsSystemTest`. T1-3b: new `OrderTypeRequiresParticipantPriceTest` (parameterised over all 10 OrderTypes). T1-4: `GtcPersistenceSystemTest` no longer needs an explicit `gtc-carry-over: true` profile (default flipped). T1-5: `OrderContextStoreTest` updated to canonical `findByCompIdAndClOrdId` API; AC-046 method renamed to `should_findOrderByCompIdAndClOrdId_afterProcessRestart_withNewSessionId`; new `gtc_cancellable_acrossProcessRestart_byOriginalCompId` and `stagedAuctionOrder_cancellable_acrossProcessRestart_byOriginalCompId` tests for Topology B/C. T1-6: `SessionTradingStateCacheTest` extended with `PhaseSnapshot` assertions; new `should_emitStaleCacheCounter_when_matchingLayerRejectsPhaseInDefenceInDepth` in `InstrumentProcessorAuctionPendingQueueTest`. T1-7: new `TradingSchedulerTest` and `AuctionUncrossDeadlineCalculatorTest`; `AuctionTifsSystemTest` and `TopologyCAuctionTifsSystemTest` updated to drive the production `TradingScheduler` with `Clock.fixed(...)` advancement (no `AuctionStateAdminCommand` shortcut). |
