# Feature Implementation Design: 035 — Auction TIFs and Order Types

> Source: docs/system-design/features/035-auction-tifs-and-order-types/
> Status: Design complete (requirements.md and design.md finalised; implementation pending)

---

## Summary

This feature extends the venue's order taxonomy with two auction-only `TimeInForce` values (`OPG`, `CLO`), four auction-only `OrderType` values (`MOO`, `LOO`, `MOC`, `LOC`), a per-instrument `AuctionPendingQueue` for STAGED entry-policy mode, two independent venue freeze knobs, and verifies that `GTC` survives session disconnect, process restart, and the EOD `CANCEL_ALL_DAY` sweep. The auction state machine (Feature 016), `AuctionStrategy` uncrossing engine, and the per-instrument `matchingEnabled` gate are reused unchanged — this feature only adds routing, validation, and queue-drain hooks.

The central design constraint is preserving the allocation-free hot path: the new `AuctionPendingQueue` is a single-threaded Agrona `Long2ObjectHashMap<OrderEntry>` owned exclusively by `InstrumentProcessor`, drains via primitive `forEach` to avoid `Iterator` allocation, and pulls/returns `OrderEntry` flyweights through the existing `OrderEntryPool`. The freeze gates are single primitive comparisons against an existing deadline field on `InstrumentStateStore`. No new threads, no new locks, no per-order branching on the inner sweep loop.

---

## Decisions

| ID | Decision |
|----|----------|
| TD-1 | New `OrderType` enum values: `MOO(6)`, `LOO(7)`, `MOC(8)`, `LOC(9)` — sequential extension of LIMIT(0)…STOP_LIMIT(5). |
| TD-2 | New `TimeInForce` enum values: `OPG(2)`, `CLO(5)` — wire values match FIX 4.4 (slot in alongside DAY=0, GTC=1, IOC=3, FOK=4, GTD=6). |
| TD-3 | `AuctionPendingQueue` is a final class in `com.soliscode.market.matching` (package-private to match `OrderManager` style). Backing store: two `org.agrona.collections.Long2ObjectHashMap<OrderEntry>` partitions (`openingBound` for MOO/LOO, `closingBound` for MOC/LOC), each paired with an `org.agrona.collections.LongArrayList` (`openingOrder`, `closingOrder`) that records insertion order so drain is FIFO-deterministic. One instance per `InstrumentProcessor`, owned exclusively by it; no synchronization. Pre-sized at construction via `pending-queue-capacity` config (default 4096) — both maps and both LongArrayLists are pre-sized. |
| TD-3a | FIFO + tombstone semantics: each partition's `LongArrayList` is the source of insertion order; the corresponding `Long2ObjectHashMap` is the source of presence. `remove(long)` does an O(1) map-remove and leaves the orderId behind in the LongArrayList as a tombstone — the entry will be silently skipped on the next drain. When `tombstoneCount > size / 2` for a partition the LongArrayList is compacted in place (single linear pass; no allocation). Drain iterates the LongArrayList in insertion order, looks up each id in the corresponding map, skips tombstones (entries no longer in the map), calls `sink.accept(entry)` for each found entry, and clears both list and map at end. The compaction pass runs on the matching thread but is off the per-order continuous hot path because cancels of staged orders are rare; the tombstone strategy avoids any `ArrayList.remove(int)` shift cost on every cancel. |
| TD-4 | `AuctionPendingQueue` API: `void addOpening(long orderId, OrderEntry entry)`, `void addClosing(long orderId, OrderEntry entry)`, `@Nullable OrderEntry remove(long orderId)` (checks both partitions; O(1) map remove; leaves a tombstone in the corresponding LongArrayList; triggers compaction when `tombstoneCount > size / 2` for the affected partition), `boolean contains(long orderId)`, `int size()`, `void drainOpening(Consumer<OrderEntry> sink)`, `void drainClosing(Consumer<OrderEntry> sink)`, `void clear()`. Drains iterate the corresponding `LongArrayList` in insertion order; lookup is O(1) on the map; tombstones are skipped silently; both list and map are cleared at end. `OrderEntry` instances are flyweights from the existing `OrderEntryPool`. |
| TD-5 | `MarketProperties.Matching.Auction` nested record gains four fields: `EntryPolicy entryPolicy` (default `STRICT`), `long newOrderFreezeMillis` (default `0`), `long cancelFreezeMillis` (default `0`), `int pendingQueueCapacity` (default `4096`). `EntryPolicy` is an enum in `com.soliscode.market.api` with values `STRICT`, `STAGED`. Per the user's auto-memory ("Spring Boot nested-record binding fragile"), use `@ConstructorBinding` on the canonical constructor and provide a `@Value`-fallback Spring resolution path in `MatchingConfiguration`. |
| TD-6 | `InstrumentStateStore` gains `boolean isNewOrderFrozen(long nowNanos)` and `boolean isCancelFrozen(long nowNanos)`. Both consult the existing `auctionUncrossDeadlineNanos` field and the freeze-millis values passed in at construction. Returns `true` when `subPhase == COLLECTING && (deadlineNanos − nowNanos) ≤ freezeNanos`, OR `subPhase == UNCROSSING`. Returns `false` for non-auction states. |
| TD-7 | `InstrumentProcessor.processCommand` adds two gates: at NEW_ORDER, consult `stateStore.isNewOrderFrozen(System.nanoTime())` first; at CANCEL, consult `stateStore.isCancelFrozen(System.nanoTime())` first. Reject paths use existing `emitRejectedEvent` / `emitCancelRejectEvent` helpers. The freeze-gate check is a single primitive comparison — allocation-free. **As-built (T-0055):** the legacy `InstrumentStateStore(int, TradingState)` and `InstrumentProcessor(...)` constructors are retained; F-035 adds new overloads carrying `newOrderFreezeNanos` / `cancelFreezeNanos` (StateStore) and `entryPolicy` / `pendingQueueCapacity` (Processor). Legacy constructors delegate to the new ones with safe defaults (`0L` freeze windows, `EntryPolicy.STRICT`, `pendingQueueCapacity=4096`). |
| TD-8 | `InstrumentProcessor` routing for new-order with auction-only `OrderType` (MOO/LOO/MOC/LOC): a small switch on `(orderType, currentState, entryPolicy)` decides between (a) accept into book via existing path, (b) accept into `AuctionPendingQueue`, or (c) reject. Encoded as a private `RoutingDecision route(int orderType, TradingState state, EntryPolicy policy)` returning an enum `{BOOK, QUEUE, REJECT}`. |
| TD-9 | Cancel routing: `InstrumentProcessor.processCancel` checks `auctionPendingQueue.contains(orderId)` first; if true, removes from queue and emits the cancel event without touching the book. Else, existing path through `OrderManager`. |
| TD-10 | Drain trigger: `InstrumentProcessor.handleStateTransition` calls `auctionPendingQueue.drainOpening(insertOpeningIntoBookSink)` at `CLOSED→PRE_OPEN` and `auctionPendingQueue.drainClosing(insertClosingIntoBookSink)` at `CONTINUOUS→PRE_CLOSE`. The drain runs BEFORE `matchingEngine.setMatchingEnabled(false)` so the orders are visible to the auction strategy. The four `Consumer<OrderEntry>` sinks (`insertOpeningIntoBookSink`, `insertClosingIntoBookSink`, `expireOpeningStagedSink`, `expireClosingStagedSink`) are pre-allocated `final` fields on `InstrumentProcessor` captured at construction; never use method-reference lambdas at the drain call site (which would allocate per-transition). |
| TD-11 | Residual-expiry trigger: at `OPENING_AUCTION→CONTINUOUS` and `CLOSING_AUCTION→POST_CLOSE`, after `applyAuctionFills`, scan the book for any orders with `OrderType ∈ {MOO, LOO, MOC, LOC}` that were not fully filled and emit `ExecType=Expired` (text "Auction order expired — no fill at uncross") followed by removal from the book. The scan is bounded by the size of the auction-only orders (small subset); not on the continuous hot path. |
| TD-12 | `FIXTranslator.translateNewOrder`: add wire constants `FIX_TIF_OPG = 2`, `FIX_TIF_CLO = 5`; add `FIX_ORDTYPE_MOO_LEGACY = 'M'` (109), `FIX_ORDTYPE_MOC_LEGACY = 'C'` (67). Decode logic: a small `mapOrdTypeAndTifToInternal(int fixOrdType, int fixTif)` helper returns the internal `OrderType` value, handling both legacy `M/C + OPG/CLO` and modern `1/2 + OPG/CLO` forms. Remove `@SuppressWarnings("UnusedVariable")` on `FIX_TIF_GTC` (now wired). |
| TD-13 | `PreTradeValidator` gains a new check `validateAuctionTifOrdTypeCoherence(...)` invoked before the existing TIF feature gate. Rejection codes per T1-1: `OrdRejReason=11` (`OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC`) for both incoherent OrdType/TIF pairings and price-presence violations (LOO no Price, MOO with Price, LOC no Price, MOC with Price); `OrdRejReason=4` (literal int — "FIX 4.4 OrdRejReason=4 (TooLateToEnter)") for STRICT phase-acceptance violations and for new-order freeze-window rejections. Under STRICT, the validator consults `SessionTradingStateCache` (already exists) for the current per-instrument state — no new dependency. The `out.reason` is set on every rejection branch (including all four price-presence paths). |
| TD-14 | SBE schema impact: no schema change is required. **As-built (T-0055):** the SBE schema (`market-transport/src/main/resources/sbe/market-messages.xml`) does NOT define native SBE `<enum>` types for `OrderType`, `TimeInForce`, or `EventType`; all three are encoded as raw `uint8` fields on the wire. New Java enum values flow through automatically as new `uint8` integers without any schema edit. The original "additive enum-value extension" wording assumed an SBE-native enum encoding that does not exist in the current schema — leave as background context but treat the operative outcome as "no schema change, no `blockLength` bump, schema version unchanged, existing decoders forward-compatible." |
| TD-15 | Catalog flips: `OrderTypeFeature.{MOO,LOO,MOC,LOC}` and `TifFeature.{OPG,CLO}` change from `Unimplemented("T-0025")` to `IMPLEMENTED`. `TifFeature.GTX` stays `Unimplemented` (no task ID change — leave at `Unimplemented("T-0025")` or replace with a follow-up task tag — see TD-16). |
| TD-16 | GTX placeholder: leave `TifFeature.GTX` as `Unimplemented` but update its task tag to a new TBD task ID. Recommend leaving it as `Unimplemented("T-0025")` for now and noting in the doc that a follow-up BOARD task should reassign it once filed; do not block the implementation on the rename. |
| TD-17 | Cross-session GTC ownership: re-key `OrderContextStore` by `senderCompID` (per T1-5). `OrderContextStore` adds the canonical lookup `OrderContext findByCompIdAndClOrdId(String senderCompID, String clOrdID)`. `MutableOrderContext` adds `senderCompID` (String) as a first-class field; the existing `sessionId` field is retained as a routing hint that is refreshed at every logon. Any pre-existing `(sessionId, clOrdID)` lookup is removed (or kept only as a thin wrapper that resolves `sessionId → senderCompID` first via `SessionRegistry.compIdForSession(sessionId)` before delegating to the canonical lookup). `SessionRegistry` formalises `String compIdForSession(int sessionId)` and `int sessionIdForCompId(String senderCompID)` accessors and updates the `compId → sessionId` mapping on every incoming logon — no separate `reassociateBySenderCompID(...)` method exists; the mapping refresh is the re-binding. `FIXTranslator.translateCancelOrder(...)` resolves `senderCompID` from the requesting session, looks up the order via `findByCompIdAndClOrdId`, and delivers any `OrderCancelReject` via the current `sessionId`. `EventLogCatchUpReader.catchUp()` populates `MutableOrderContext.senderCompID` from the durable event log (the audit-enrichment fields in `MatchingCommand` already carry it). |
| TD-18 | MOO/MOC uncross effective price: a new package-private helper class `com.soliscode.market.matching.AuctionPriceUtil` exposes `static long effectivePriceFor(OrderEntry entry, int side)`. Returns `Long.MAX_VALUE` for an MOO/MOC buy (always crosses upward), `Long.MIN_VALUE` for an MOO/MOC sell (always crosses downward), and `entry.price()` otherwise. Used by `MaxVolumeAuctionStrategy` and `MaxVolumeMidpointAuctionStrategy` (see F-016) when computing crossing volume at each candidate clearing price. `OrderBook` is unchanged: MOO/MOC orders rest at `price=0` and sit at the bottom of the bid/ask side respectively; the auction strategy substitutes the effective price only during the uncross sweep. |
| TD-19 | `OrderType.requiresParticipantPrice()` flag: a new instance method on the `OrderType` enum returns `false` for `MARKET`, `STOP`, `MOO`, `MOC` and `true` for `LIMIT`, `IOC`, `FOK`, `STOP_LIMIT`, `LOO`, `LOC`. Centralises the price-required predicate so the F-035 coherence check, the F-016 strategy effective-price helper, and (separately) the F-004 P-1/P-2/P-3 pre-trade validators all consult the same source. Note: F-004's pre-trade validator implementations of P-1/P-2/P-3 will be updated by a separate agent to consult `orderType.requiresParticipantPrice()` instead of an explicit type list — that change is outside the scope of this feature. |
| TD-20 | New event type `PHASE_CHANGE` added to the `EventType` enum (`PHASE_CHANGE = 5`). No SBE schema edit required — `eventType` is a raw `uint8` on `MatchingEvent` (see TD-14). **As-built field reuse (T-0055):** `PHASE_CHANGE` reuses the existing `MatchingEvent` envelope with field-mapping: `eventType=5`; `orderId` low 32 bits = `instrumentId` (upper bits zero — `instrumentId & 0xFFFF_FFFFL`); `execType` = `TradingState.ordinal()` (raw); `fillPrice` = `AuctionSubPhase.ordinal()` (raw); `fillQuantity` = `auctionUncrossDeadlineNanos`; `executionTimestampNs` = `System.nanoTime()` at transition. `leavesQuantity`, `cumulativeQuantity`, `eventSeqNo`, `receiptTimestampNs`, `clOrdId` are zeroed. Producer: `InstrumentProcessor.emitPhaseChange` (called from `handleStateTransition`) via the existing per-session SPSC outbound transport. Consumer: `SessionResponsePoller` recognises `eventType==PHASE_CHANGE` and decodes the `execType` / `fillPrice` ordinals back to `TradingState` / `AuctionSubPhase` before calling `SessionTradingStateCache.updateFromPhaseChange(...)`. Replaces the previous "writes by scheduler/admin threads directly to the cache" arrangement — the matching layer is now the single source of truth and the session cache is updated only via this event. |
| TD-21 | `SessionTradingStateCache` extension: change the backing map from `ConcurrentHashMap<Integer, TradingState>` to `ConcurrentHashMap<Integer, PhaseSnapshot>`, where `PhaseSnapshot` is an immutable record `(TradingState state, AuctionSubPhase subPhase, long auctionUncrossDeadlineNanos, long updatedNanos)`. New API: `PhaseSnapshot snapshot(int instrumentId)`, `AuctionSubPhase getSubPhase(int instrumentId)`, `long getAuctionUncrossDeadlineNanos(int instrumentId)`, `void updateFromPhaseChange(int instrumentId, TradingState, AuctionSubPhase, long deadlineNanos, long transitionNanos)`. The existing `TradingState getState(int instrumentId)` continues to work. Both session-layer (`PreTradeValidator`) and matching-layer (`InstrumentProcessor.route`) phase rejections emit identical wire output: `OrdRejReason=4` (literal int, "FIX 4.4 OrdRejReason=4 (TooLateToEnter)") + Text "Auction TIF not valid in current trading phase". The matching-layer rejection additionally increments Micrometer counter `market.matching.auction.stale_cache_rejections` (tags `instrumentId`, `orderType`, `entryPolicy`) and emits a WARN log line `"matching-layer phase rejection (session cache lag): orderId={}, instrumentId={}, sessionState={}, matchingState={}, lagNanos={}"`. |
| TD-22 | `TradingScheduler` (Spring component in `market-app`): owns the per-instrument auction schedule timeline. Driven by a single `ScheduledExecutorService` thread shared across all instruments. Wall-clock-based, with a configurable `Clock` injection point so deterministic system tests advance time without sleeping. Produces `STATE_TRANSITION` commands via the existing transport into the sequencer when each scheduled phase boundary fires; the sequencer enqueues the command, `InstrumentProcessor.handleStateTransition` consumes it, runs queue drain, flips `matchingEnabled`, calls `AuctionStrategy` for UNCROSSING, expires residuals, calls `checkTriggers`, and emits the `PHASE_CHANGE` event. The existing test admin command `AuctionStateAdminCommand` is retained for unit-level testing of `InstrumentProcessor.handleStateTransition` in isolation; it is not used in production. **As-built command encoding (T-0055):** `STATE_TRANSITION` is a `MatchingCommand` (templateId=1), not an `AdminCommand`. The auction-uncross deadline is packed into the previously-unused `MatchingCommand.price` field (int64); the target `TradingState` is packed into `quantity` as its raw `ordinal()`; the target `AuctionSubPhase` is packed into `displayQuantity` using a `+1` sentinel (see "Wire-encoding conventions" in F-035 design.md). No SBE schema change was required — all reused fields already exist on `MatchingCommand`. |
| TD-23 | `AuctionUncrossDeadlineCalculator` (helper in `com.soliscode.market.matching`): computes `auctionUncrossDeadlineNanos` from the instrument schedule + current time. Used by `TradingScheduler` when constructing each `STATE_TRANSITION` command and by `InstrumentStateStore` when seeding the deadline field at COLLECTION entry. **As-built (T-0055):** the helper is `public final class` (not package-private as originally specified) because `market-app`'s `TradingScheduler` constructs it directly from outside the `com.soliscode.market.matching` package. |
| TD-24 | Per-instrument schedule YAML schema: keys live under `market.instruments.<instrumentId>.schedule.*` and cover `open-time`, `opening-uncross-time`, `pre-close-time`, `closing-uncross-time`, `post-close-end-time`, and the optional list `intraday-auction-times`. Sensible equity-style defaults apply when a key is omitted: `open-time=09:30`, `opening-uncross-time=09:30:30`, `pre-close-time=15:55`, `closing-uncross-time=16:00`, `post-close-end-time=16:30` (US/Eastern). All times are local times in the venue's configured `time-zone`; conversion to nanoseconds happens once per scheduled fire via `Clock`-aware logic in `TradingScheduler`. |

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-api` | Modified enums; new enum | `OrderType` extended (`MOO`, `LOO`, `MOC`, `LOC`); `TimeInForce` extended (`OPG`, `CLO`); new `EntryPolicy` enum; `OrderTypeFeature` and `TifFeature` catalog flips |
| `market-matching` | New classes; modified classes | New `AuctionPendingQueue` (two-partition + tombstone FIFO), package-private `RoutingDecision` enum, package-private `AuctionPriceUtil`, package-private `AuctionUncrossDeadlineCalculator`; modified `InstrumentProcessor` (pre-allocated `Consumer<OrderEntry>` sink fields + `STATE_TRANSITION` consumer + `PHASE_CHANGE` emitter + matching-layer phase rejection counter and WARN log), `InstrumentStateStore` (freeze predicates + deadline seeding) |
| `market-session` | Modified classes | `FIXTranslator` (decode legacy + modern auction forms; wire GTC; `translateCancelOrder` resolves senderCompID); `PreTradeValidator` (coherence check + STRICT phase gate sourcing `PhaseSnapshot` from `SessionTradingStateCache`); `OrderContextStore` (canonical `findByCompIdAndClOrdId` lookup); `MutableOrderContext` (new `senderCompID` field); `SessionRegistry` (`compIdForSession` / `sessionIdForCompId` accessors; logon refreshes mapping); `SessionTradingStateCache` (extended to `PhaseSnapshot`; new updater); `SessionHandler` (consumes `PHASE_CHANGE` events); `EventLogCatchUpReader.catchUp` (populates `senderCompID` on replay) |
| `market-transport` | SBE schema | Additive enum-value extension for `OrderType` and `TimeInForce`; new `EventType.PHASE_CHANGE` slot with `instrumentId`, `tradingState`, `auctionSubPhase`, `auctionUncrossDeadlineNanos`, `transitionNanos` payload; no `blockLength` bump on `MatchingCommand` / `MatchingEvent`; no schema version bump |
| `market-app` | Modified configuration record; new component | `MarketProperties.Matching` gains a nested `Auction` record carrying `entryPolicy`, `newOrderFreezeMillis`, `cancelFreezeMillis`, `pendingQueueCapacity`; `MarketProperties.Instruments[*]` gains a nested `Schedule` record (`open-time`, `opening-uncross-time`, `pre-close-time`, `closing-uncross-time`, `post-close-end-time`, `intraday-auction-times`); `MatchingConfiguration` wires the freeze values, queue capacity, and entry policy; new `TradingScheduler` Spring component (driven by a single `ScheduledExecutorService`, `Clock`-injected for tests) produces `STATE_TRANSITION` commands |

---

## SBE Wire Format Changes

This feature requires **no SBE schema edit**. The `MatchingCommand` and `MatchingEvent` block layouts are unchanged — no `blockLength` bump on either. The schema does not define native SBE `<enum>` types for `orderType`, `timeInForce`, or `eventType`; all three are encoded as raw `uint8` fields (see TD-14). New Java enum values flow through automatically as new `uint8` integers, so the sub-sections below describe the Java-side enum extensions that travel as raw wire integers — they are not edits to the SBE XML.

### `OrderType` enum extension

The Java `OrderType` enum (currently `LIMIT=0`, `MARKET=1`, `IOC=2`, `FOK=3`, `STOP=4`, `STOP_LIMIT=5`) is extended with four contiguous values:

| Value | Name |
|-------|------|
| 6 | MOO |
| 7 | LOO |
| 8 | MOC |
| 9 | LOC |

### `TimeInForce` enum extension

The Java `TimeInForce` enum (currently `DAY=0`, `GTC=1`, `IOC=3`, `FOK=4`, `GTD=6`) is extended with two values that intentionally match the FIX 4.4 wire values:

| Value | Name |
|-------|------|
| 2 | OPG |
| 5 | CLO |

### `EventType` extension — `PHASE_CHANGE` (TD-20)

A new `EventType` value `PHASE_CHANGE = 5` is added. Because `eventType` is a raw `uint8` on `MatchingEvent` (no native SBE enum), this is a Java-side enum addition only — no schema edit. The event payload reuses the existing `MatchingEvent` envelope with the following field-mapping (T-0055):

| `MatchingEvent` field | Carries | Encoding |
|-----------------------|---------|----------|
| `eventType` | event discriminator | `PHASE_CHANGE.wireValue()` = `5` |
| `orderId` | `instrumentId` | low 32 bits = `instrumentId & 0xFFFF_FFFFL`; upper bits zero |
| `execType` | `TradingState` | raw `ordinal()` (uint8) |
| `fillPrice` | `AuctionSubPhase` | raw `ordinal()` (int64-wide but small) |
| `fillQuantity` | `auctionUncrossDeadlineNanos` | int64 absolute `System.nanoTime()` deadline; `0` if not in COLLECTING |
| `executionTimestampNs` | transition timestamp | `System.nanoTime()` at transition |
| `leavesQuantity`, `cumulativeQuantity`, `eventSeqNo`, `receiptTimestampNs`, `clOrdId` | unused | zeroed |

The event is emitted by `InstrumentProcessor.emitPhaseChange` (called from `handleStateTransition`) whenever the trading state or sub-phase changes, via the existing per-session SPSC outbound transport. `SessionResponsePoller` recognises `eventType==PHASE_CHANGE`, decodes the `execType` and `fillPrice` ordinals back to `TradingState` / `AuctionSubPhase` (logging a warning on out-of-range ordinals), and forwards to `SessionTradingStateCache.updateFromPhaseChange(...)`. No `blockLength` bump because the `MatchingEvent` envelope already carries enough payload space.

### Forward-compatibility

Existing decoders that read `MatchingCommand` / `MatchingEvent` with the old enum dictionary will see the new enum values as their underlying `uint8` integers and route through their default branch. Recovery readers replaying old command logs do not encounter the new values (they were emitted before this feature shipped). Recovery readers replaying new logs see the new values via the regenerated SBE codec. The new `PHASE_CHANGE` event is forward-compatible: an older consumer (e.g. a snapshot tool) that does not recognise the eventType discards it without harm; the matching state remains authoritative on the matching side. No version-skew handling is required because the schema version is unchanged.

The `<types>` block is otherwise untouched.

---

## New Classes

### `com.soliscode.market.api.EntryPolicy` (new enum — `market-api`)

Venue-wide knob controlling whether MOO/LOO/MOC/LOC are accepted only in their auction's pre-phase or COLLECTING sub-phase (`STRICT`) or accepted at any time and held in the per-instrument `AuctionPendingQueue` until the next auction (`STAGED`).

```java
public enum EntryPolicy {
    /// Accept auction-only order types only in PRE_OPEN/PRE_CLOSE or
    /// the COLLECTING sub-phase of the corresponding auction.
    STRICT,
    /// Accept auction-only order types at any general-acceptance phase
    /// and hold them in the AuctionPendingQueue until the next auction.
    STAGED
}
```

**Module:** `market-api`
**Dependencies:** None

---

### `com.soliscode.market.matching.AuctionPendingQueue` (new class — `market-matching`)

Per-instrument single-threaded holding pen for MOO/LOO/MOC/LOC orders submitted under STAGED entry policy outside of their auction's pre-phase. Owned exclusively by the `InstrumentProcessor` for the instrument; never touched by another thread.

The queue is **explicitly partitioned** into opening-bound (MOO/LOO) and closing-bound (MOC/LOC) entries (TD-3, TD-3a). Each partition pairs an Agrona `Long2ObjectHashMap<OrderEntry>` (presence + O(1) lookup) with an Agrona `LongArrayList` (insertion order, FIFO drain). `remove(long)` does a map-remove and leaves a tombstone in the corresponding LongArrayList; tombstones are skipped silently on the next drain and compacted in place when the tombstone ratio exceeds 50% for a partition.

```java
final class AuctionPendingQueue {

    // Opening-bound partition (MOO, LOO)
    private final org.agrona.collections.Long2ObjectHashMap<OrderEntry> openingBound;
    private final org.agrona.collections.LongArrayList                  openingOrder;
    private int openingTombstones;

    // Closing-bound partition (MOC, LOC)
    private final org.agrona.collections.Long2ObjectHashMap<OrderEntry> closingBound;
    private final org.agrona.collections.LongArrayList                  closingOrder;
    private int closingTombstones;

    private final OrderEntryPool entryPool;

    AuctionPendingQueue(int pendingQueueCapacity, OrderEntryPool entryPool) {
        this.openingBound = new org.agrona.collections.Long2ObjectHashMap<>(pendingQueueCapacity, 0.65f);
        this.openingOrder = new org.agrona.collections.LongArrayList(pendingQueueCapacity, Long.MIN_VALUE);
        this.closingBound = new org.agrona.collections.Long2ObjectHashMap<>(pendingQueueCapacity, 0.65f);
        this.closingOrder = new org.agrona.collections.LongArrayList(pendingQueueCapacity, Long.MIN_VALUE);
        this.entryPool    = entryPool;
    }

    /// Insert an opening-bound (MOO/LOO) entry.
    void addOpening(long orderId, OrderEntry entry) {
        openingBound.put(orderId, entry);
        openingOrder.addLong(orderId);
    }

    /// Insert a closing-bound (MOC/LOC) entry.
    void addClosing(long orderId, OrderEntry entry) {
        closingBound.put(orderId, entry);
        closingOrder.addLong(orderId);
    }

    /// Remove the entry from whichever partition holds it.
    /// O(1) on the map; leaves a tombstone in the LongArrayList.
    /// Triggers in-place compaction when tombstoneCount > size/2.
    @org.jspecify.annotations.Nullable
    OrderEntry remove(long orderId) {
        OrderEntry e = openingBound.remove(orderId);
        if (e != null) {
            openingTombstones++;
            if (openingTombstones * 2 > openingOrder.size()) compact(openingOrder, openingBound, openingTombstones = 0);
            return e;
        }
        e = closingBound.remove(orderId);
        if (e != null) {
            closingTombstones++;
            if (closingTombstones * 2 > closingOrder.size()) compact(closingOrder, closingBound, closingTombstones = 0);
        }
        return e;
    }

    boolean contains(long orderId) { return openingBound.containsKey(orderId) || closingBound.containsKey(orderId); }
    int     size()                { return openingBound.size() + closingBound.size(); }

    /// Drain opening-bound entries in FIFO insertion order.
    /// Tombstones are skipped silently; both list and map are cleared at end.
    void drainOpening(java.util.function.Consumer<OrderEntry> sink) {
        drainPartition(openingOrder, openingBound, sink);
        openingTombstones = 0;
    }

    /// Drain closing-bound entries in FIFO insertion order.
    void drainClosing(java.util.function.Consumer<OrderEntry> sink) {
        drainPartition(closingOrder, closingBound, sink);
        closingTombstones = 0;
    }

    void clear() {
        openingBound.clear(); openingOrder.clear(); openingTombstones = 0;
        closingBound.clear(); closingOrder.clear(); closingTombstones = 0;
    }

    private static void drainPartition(
            org.agrona.collections.LongArrayList order,
            org.agrona.collections.Long2ObjectHashMap<OrderEntry> map,
            java.util.function.Consumer<OrderEntry> sink) {
        for (int i = 0, n = order.size(); i < n; i++) {
            long id = order.getLong(i);
            OrderEntry entry = map.get(id);
            if (entry != null) sink.accept(entry);   // skip tombstones silently
        }
        order.clear();
        map.clear();
    }

    /// In-place LongArrayList compaction: keep only ids still present in the map.
    private static void compact(
            org.agrona.collections.LongArrayList order,
            org.agrona.collections.Long2ObjectHashMap<OrderEntry> map,
            int newTombstoneCount /* always 0; assignment is for clarity */ ) {
        int write = 0;
        for (int read = 0, n = order.size(); read < n; read++) {
            long id = order.getLong(read);
            if (map.containsKey(id)) order.setLong(write++, id);
        }
        order.size(write);
    }
}
```

**Module:** `market-matching`
**Visibility:** Package-private (matches `OrderManager` style)
**Thread safety:** Single-threaded (matching thread for one instrument)
**Allocation contract:** Construction pre-sizes both maps and both LongArrayLists from the configured `pending-queue-capacity` (default 4096). `addOpening` / `addClosing` / `remove` / `contains` / `size` are O(1) primitive operations; `drainOpening` / `drainClosing` iterate the LongArrayList by primitive index — no `Iterator` allocation, no boxing. `OrderEntry` instances are flyweights from the existing `OrderEntryPool` — no per-order allocation. Tombstone compaction runs on the matching thread but is off the per-order continuous hot path because cancels of staged orders are rare.

---

### `com.soliscode.market.matching.RoutingDecision` (new enum — `market-matching`)

Package-private enum returned from the new-order routing helper inside `InstrumentProcessor`. Encodes the three possible outcomes of the `(orderType, currentState, entryPolicy)` switch.

```java
enum RoutingDecision {
    /// Route the order through the standard book-insertion path
    /// (existing OrderManager.acceptOrder + ClobMatchingEngine).
    BOOK,
    /// Route the order into the AuctionPendingQueue and emit ExecType=New.
    QUEUE,
    /// Reject with OrdRejReason=4 (FIX 4.4 TooLateToEnter) and Text
    /// "Auction TIF not valid in current trading phase". The matching-layer
    /// rejection additionally increments the
    /// `market.matching.auction.stale_cache_rejections` Micrometer counter and
    /// emits a WARN log line — this REJECT branch is the defence-in-depth path
    /// that fires only when SessionTradingStateCache lags behind authoritative
    /// matching state (TD-21).
    REJECT
}
```

**Module:** `market-matching`
**Visibility:** Package-private

---

### `com.soliscode.market.matching.AuctionPriceUtil` (new helper class — `market-matching`)

Centralises the "effective price" substitution for MOO/MOC entries during the auction uncross sweep (TD-18). MOO/MOC orders rest in the book at `price=0` (so they sort to the bottom of their respective sides during continuous trading); during the uncross, the auction strategy treats them as crossing at any candidate clearing price.

```java
final class AuctionPriceUtil {

    private AuctionPriceUtil() {}

    /// Effective limit price for a resting entry during the auction uncross.
    /// MOO/MOC buy resolves to `Long.MAX_VALUE` (always crosses upward);
    /// MOO/MOC sell resolves to `Long.MIN_VALUE` (always crosses downward);
    /// limit-style orders (LIMIT, LOO, LOC) return their stored `price()`.
    static long effectivePriceFor(OrderEntry entry, int side) {
        int ot = entry.orderType();
        if (ot == OrderType.MOO.wireValue() || ot == OrderType.MOC.wireValue()) {
            return side == Side.BUY.wireValue() ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return entry.price();
    }
}
```

**Module:** `market-matching`
**Visibility:** Package-private
**Used by:** `MaxVolumeAuctionStrategy`, `MaxVolumeMidpointAuctionStrategy` (F-016 strategy specs are updated by a separate agent to call this helper when computing crossing volume at each candidate clearing price). `OrderBook` itself is unchanged.

**As-built `OrderEntry` field addition (T-0055):** `effectivePriceFor` reads `entry.orderType()` to discriminate MOO/MOC from limit-style entries. To support this, F-035 chunk 2 added an `int orderType` field to `OrderEntry` (the resting-order flyweight) along with a getter `orderType()` and setter `orderType(int)`, and zeroed the field in `OrderEntry.reset()`. This is an in-memory schema change to the resting-order representation only — `OrderEntry` is not on the SBE wire — and was not previously called out as a field addition in the F-035 tech-design.

---

### `com.soliscode.market.matching.AuctionUncrossDeadlineCalculator` (new helper class — `market-matching`)

Helper used by `TradingScheduler` and `InstrumentStateStore` to compute `auctionUncrossDeadlineNanos` from the per-instrument schedule + current time (TD-23). Wraps the local-time → nano-clock conversion so freeze-window arithmetic and `PHASE_CHANGE` event emission stay in sync. **As-built (T-0055):** the class is `public final` (rather than package-private as TD-23 originally specified) so that `market-app`'s `TradingScheduler` can construct it from outside `com.soliscode.market.matching`.

```java
final class AuctionUncrossDeadlineCalculator {

    private final java.time.Clock     clock;
    private final java.time.ZoneId    zone;

    AuctionUncrossDeadlineCalculator(java.time.Clock clock, java.time.ZoneId zone) {
        this.clock = clock;
        this.zone  = zone;
    }

    /// Compute the next uncross deadline (in nanoseconds, monotonic-clock units)
    /// for the given instrument schedule and target phase boundary.
    long nextUncrossDeadlineNanos(InstrumentSchedule schedule, TradingState target, long nowNanos) {
        java.time.LocalTime boundary = switch (target) {
            case OPENING_AUCTION -> schedule.openingUncrossTime();
            case CLOSING_AUCTION -> schedule.closingUncrossTime();
            default              -> throw new IllegalArgumentException("not an uncross target: " + target);
        };
        long offsetMillis = java.time.Duration.between(java.time.LocalTime.now(clock.withZone(zone)), boundary).toMillis();
        return nowNanos + offsetMillis * 1_000_000L;
    }
}
```

**Module:** `market-matching`
**Visibility:** Package-private

---

### `com.soliscode.market.app.TradingScheduler` (new Spring component — `market-app`)

Single-threaded production driver for per-instrument auction schedules (TD-22, T1-7). Owns one `ScheduledExecutorService` (single thread) shared across all instruments. Each scheduled fire produces a `STATE_TRANSITION` command via the existing transport into the sequencer; `InstrumentProcessor.handleStateTransition` consumes it and runs the queue drain, `matchingEnabled` flip, `AuctionStrategy` uncross, residual expiry, `checkTriggers`, and `PHASE_CHANGE` emission.

```java
@org.springframework.stereotype.Component
final class TradingScheduler {

    private final java.util.concurrent.ScheduledExecutorService exec;
    private final java.time.Clock                               clock;
    private final java.time.ZoneId                              zone;
    private final InstrumentRegistry                            instruments;
    private final SequencerTransport                            transport;
    private final AuctionUncrossDeadlineCalculator              deadlines;

    TradingScheduler(java.time.Clock clock, java.time.ZoneId zone,
                     InstrumentRegistry instruments, SequencerTransport transport) {
        this.clock = clock;
        this.zone  = zone;
        this.instruments = instruments;
        this.transport   = transport;
        this.deadlines   = new AuctionUncrossDeadlineCalculator(clock, zone);
        this.exec        = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                r -> { Thread t = new Thread(r, "trading-scheduler"); t.setDaemon(true); return t; });
    }

    @jakarta.annotation.PostConstruct
    void start() {
        for (Instrument inst : instruments.all()) scheduleNextBoundary(inst);
    }

    /// Test hook: deterministic time advancement via injected Clock.
    /// Production passes `Clock.systemDefaultZone()`; tests pass `Clock.fixed(...)`.
    void onBoundary(int instrumentId, TradingState target) {
        long now           = System.nanoTime();
        long deadlineNanos = (target == TradingState.OPENING_AUCTION || target == TradingState.CLOSING_AUCTION)
                ? deadlines.nextUncrossDeadlineNanos(instruments.scheduleFor(instrumentId), target, now)
                : 0L;
        transport.send(MatchingCommand.stateTransition(instrumentId, target, deadlineNanos));
    }
}
```

**Module:** `market-app`
**Visibility:** Package-private (Spring `@Component`)
**Thread model:** Single dedicated daemon thread; all per-instrument timers are `schedule(...)` futures on that one executor.
**Test affordance:** The existing `AuctionStateAdminCommand` is retained for unit-level testing of `InstrumentProcessor.handleStateTransition` in isolation. Production system tests drive `TradingScheduler` directly with `Clock.fixed(...)` time advancement.

---

## Modified Classes

### `com.soliscode.market.api.OrderType` (enum extension)

Add four sequential enum constants and update the Javadoc on the enum to reference the auction TIFs they pair with.

```java
public enum OrderType {
    LIMIT(0),
    MARKET(1),
    IOC(2),
    FOK(3),
    STOP(4),
    STOP_LIMIT(5),
    /// Market On Open — paired with TIF=OPG. Carries no limit price.
    MOO(6),
    /// Limit On Open — paired with TIF=OPG. Carries a limit price.
    LOO(7),
    /// Market On Close — paired with TIF=CLO. Carries no limit price.
    MOC(8),
    /// Limit On Close — paired with TIF=CLO. Carries a limit price.
    LOC(9);
    // ...existing wireValue() body unchanged

    /// TD-19: True if this order type requires a participant-supplied limit
    /// Price field (FIX tag 44). Returns false for MARKET, STOP, MOO, MOC
    /// (price-less); true for LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC.
    /// Centralises the price-required predicate so coherence checks, auction
    /// effective-price helpers, and pre-trade P-1/P-2/P-3 validators all
    /// agree. F-004's pre-trade validator implementations of P-1/P-2/P-3
    /// will be updated by a separate agent to consult this flag instead of
    /// an explicit type list.
    public boolean requiresParticipantPrice() {
        return switch (this) {
            case MARKET, STOP, MOO, MOC                           -> false;
            case LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC            -> true;
        };
    }
}
```

---

### `com.soliscode.market.api.TimeInForce` (enum extension)

Add the two FIX 4.4 auction TIFs alongside existing values. Wire values match FIX exactly so no translation table is needed on the FIX boundary.

```java
public enum TimeInForce {
    DAY(0),
    GTC(1),
    /// At The Opening — auction TIF (FIX tag 59 = '2').
    OPG(2),
    IOC(3),
    FOK(4),
    /// At The Close — auction TIF (FIX tag 59 = '5').
    CLO(5),
    GTD(6);
    // ...existing wireValue() body unchanged
}
```

---

### `com.soliscode.market.api.features.OrderTypeFeature` (catalog flip)

Per Rule CAT-1 / AC-047, four entries flip from `Unimplemented("T-0025")` to `IMPLEMENTED`:

```java
MOO(FeatureStatus.IMPLEMENTED),
LOO(FeatureStatus.IMPLEMENTED),
MOC(FeatureStatus.IMPLEMENTED),
LOC(FeatureStatus.IMPLEMENTED),
```

`TRAILING_STOP`, `DISCRETIONARY`, `OCO`, `BRACKET` remain `Unimplemented("T-0030")`.

---

### `com.soliscode.market.api.features.TifFeature` (catalog flip)

Per Rule CAT-1 / AC-048 / AC-049, two entries flip; `GTX` stays unimplemented (TD-15, TD-16):

```java
OPG(FeatureStatus.IMPLEMENTED),
CLO(FeatureStatus.IMPLEMENTED),
GTX(new FeatureStatus.Unimplemented("T-0025"))   // unchanged for now; see TD-16
```

A follow-up BOARD task should reassign GTX's task tag to a new TBD ID; this implementation does not block on the rename.

---

### `com.soliscode.market.session.FIXTranslator` (modified)

#### New wire constants

```java
private static final int FIX_TIF_OPG          = 2;
private static final int FIX_TIF_CLO          = 5;
private static final int FIX_ORDTYPE_MOO_LEGACY = 'M';   // 77
private static final int FIX_ORDTYPE_MOC_LEGACY = 'C';   // 67
```

The `@SuppressWarnings("UnusedVariable")` on `FIX_TIF_GTC` is removed; GTC is now wired through `mapOrdTypeAndTifToInternal`.

#### New helper method

```java
/// Map a (FIX OrdType, FIX TIF) pair to an internal OrderType wire value.
/// Returns -1 when the pair does not correspond to an auction-only order
/// type; in that case the caller falls through to the existing
/// non-auction translation path.
///
/// Accepted auction pairings (per Rule WIRE-1):
///   ( 'M' , OPG ) -> MOO         (legacy MOO)
///   (  1  , OPG ) -> MOO         (modern MOO)
///   (  2  , OPG ) -> LOO         (modern LOO; Price required)
///   ( 'C' , CLO ) -> MOC         (legacy MOC)
///   (  1  , CLO ) -> MOC         (modern MOC)
///   (  2  , CLO ) -> LOC         (modern LOC; Price required)
private static int mapOrdTypeAndTifToInternal(int fixOrdType, int fixTif) {
    if (fixTif == FIX_TIF_OPG) {
        if (fixOrdType == FIX_ORDTYPE_MARKET || fixOrdType == FIX_ORDTYPE_MOO_LEGACY) return OrderType.MOO.wireValue();
        if (fixOrdType == FIX_ORDTYPE_LIMIT)                                          return OrderType.LOO.wireValue();
    }
    if (fixTif == FIX_TIF_CLO) {
        if (fixOrdType == FIX_ORDTYPE_MARKET || fixOrdType == FIX_ORDTYPE_MOC_LEGACY) return OrderType.MOC.wireValue();
        if (fixOrdType == FIX_ORDTYPE_LIMIT)                                          return OrderType.LOC.wireValue();
    }
    return -1;
}
```

`translateNewOrder` calls this helper after parsing `fixOrdType` and `fixTif` (around the existing line ~239 where `fixTif` is read). When the helper returns a non-negative value, the result is used as the `MatchingCommand.orderType`; the existing OrdType-feature gate is then evaluated against the corresponding `OrderTypeFeature` (`MOO`, `LOO`, `MOC`, or `LOC`) rather than against the wire `OrdType` value. When the helper returns `-1`, control falls through to the existing translation path unchanged.

#### `mapOrdTypeToFeature` extension

```java
case FIX_ORDTYPE_MOO_LEGACY -> OrderTypeFeature.MOO;
case FIX_ORDTYPE_MOC_LEGACY -> OrderTypeFeature.MOC;
```

Plus the modern pairings: when `mapOrdTypeAndTifToInternal` produced an auction OrderType, the corresponding `OrderTypeFeature` is selected directly via a small `mapInternalOrderTypeToFeature(int internalOrderType)` helper (sibling to the existing `mapOrdTypeToFeature`).

#### `mapTifToFeature` extension

```java
case FIX_TIF_OPG -> TifFeature.OPG;
case FIX_TIF_CLO -> TifFeature.CLO;
```

#### Reverse mapping in `replaceOrder` path (~line 668)

The existing reverse-mapping switch around line 668 (which builds an outbound `OrdType` for a cancel-replace) is extended so that internal `MOO`/`LOO`/`MOC`/`LOC` map back to the `OrdType` value the participant submitted. Because both legacy and modern wire forms decode to the same internal value, the reverse mapping uses the modern form (`OrdType=1` for MOO/MOC, `OrdType=2` for LOO/LOC) plus the appropriate auction TIF — this is the FIX 4.4-recommended representation.

---

### `com.soliscode.market.session.PreTradeValidator` (modified)

Two new private check methods are added; both are invoked from the existing `validate(...)` entry point.

#### `validateAuctionTifOrdTypeCoherence`

Runs **before** the existing TIF-supported gate (currently at line ~196 — `isTifSupported`). Implements Rule WIRE-2: rejects incoherent (OrdType, TIF) pairings with the appropriate error text.

```java
/// Enforces Rule WIRE-2 (TIF/OrdType coherence). Returns null when the
/// pairing is coherent; returns the rejection text (and sets the
/// suggested OrdRejReason on `out`) otherwise.
private @Nullable String validateAuctionTifOrdTypeCoherence(OrderContext ctx, RejectionInfo out) {
    int orderType = ctx.orderType();
    int tif       = ctx.timeInForce();

    boolean orderTypeIsAuctionOpen  = orderType == OrderType.MOO.wireValue() || orderType == OrderType.LOO.wireValue();
    boolean orderTypeIsAuctionClose = orderType == OrderType.MOC.wireValue() || orderType == OrderType.LOC.wireValue();
    boolean tifIsOpen  = tif == TimeInForce.OPG.wireValue();
    boolean tifIsClose = tif == TimeInForce.CLO.wireValue();

    // Coherence violations: OrdRejReason=11 (UnsupportedOrderCharacteristic).
    if (orderTypeIsAuctionOpen  && !tifIsOpen)  { out.reason = quickfix.field.OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC;
                                                  return mooLooRequiresOpgText(orderType); }
    if (orderTypeIsAuctionClose && !tifIsClose) { out.reason = quickfix.field.OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC;
                                                  return mocLocRequiresCloText(orderType); }
    if (tifIsOpen  && !orderTypeIsAuctionOpen)  { out.reason = quickfix.field.OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC;
                                                  return "TIF=OPG only valid for MOO/LOO order types"; }
    if (tifIsClose && !orderTypeIsAuctionClose) { out.reason = quickfix.field.OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC;
                                                  return "TIF=CLO only valid for MOC/LOC order types"; }

    // Price-presence violations: OrdRejReason=11 per T1-1 (FIX-spec-correct).
    // out.reason is set on EVERY branch — no silent default.
    boolean priceSet = ctx.price() != 0L;
    if (orderType == OrderType.LOO.wireValue() && !priceSet) {
        out.reason = quickfix.field.OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC; return "LOO requires Price";
    }
    if (orderType == OrderType.MOO.wireValue() &&  priceSet) {
        out.reason = quickfix.field.OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC; return "MOO requires no Price";
    }
    if (orderType == OrderType.LOC.wireValue() && !priceSet) {
        out.reason = quickfix.field.OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC; return "LOC requires Price";
    }
    if (orderType == OrderType.MOC.wireValue() &&  priceSet) {
        out.reason = quickfix.field.OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC; return "MOC requires no Price";
    }

    return null;
}
```

Per T1-1, the QuickFIX/J constant for value `11` is `quickfix.field.OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC`. Value `4` (TooLateToEnter), used by the STRICT phase-acceptance branch and the new-order freeze gate, is referenced as the literal int `4` with comment `// FIX 4.4 OrdRejReason=4 (TooLateToEnter)` because QFJ's `OrdRejReason.STALE_ORDER` does NOT match the FIX 4.4 spec semantics.

The `RejectionInfo` is a small mutable holder allocated once per `PreTradeValidator` (or as a method-local on the JIT escape-analysed path) so the rejection-reason value can flow back without an allocation; alternatively this can be implemented by promoting `validate(...)` to return a small `ValidationResult` record — implementer's choice. Either is acceptable.

#### `validateAuctionPhaseAcceptance` (STRICT only)

Runs **after** coherence (per AC-012, coherence runs first) and only when `entryPolicy == STRICT`. Implements Rule POL-1.

```java
/// Enforces Rule POL-1 under STRICT entry policy. Returns null when
/// acceptance is permitted in the current phase; sets out.reason and
/// returns the rejection text otherwise.
private @Nullable String validateAuctionPhaseAcceptance(OrderContext ctx, int instrumentId, RejectionInfo out) {
    if (entryPolicy != EntryPolicy.STRICT) return null;     // STAGED routing happens in InstrumentProcessor
    int orderType = ctx.orderType();
    boolean opening = orderType == OrderType.MOO.wireValue() || orderType == OrderType.LOO.wireValue();
    boolean closing = orderType == OrderType.MOC.wireValue() || orderType == OrderType.LOC.wireValue();
    if (!opening && !closing) return null;

    PhaseSnapshot snap = sessionTradingStateCache.snapshot(instrumentId);
    TradingState    state    = snap.state();
    AuctionSubPhase subPhase = snap.subPhase();

    boolean openingWindowOpen = state == TradingState.PRE_OPEN
            || (state == TradingState.OPENING_AUCTION && subPhase == AuctionSubPhase.COLLECTION);
    boolean closingWindowOpen = state == TradingState.PRE_CLOSE
            || (state == TradingState.CLOSING_AUCTION && subPhase == AuctionSubPhase.COLLECTION);

    if (opening && !openingWindowOpen) {
        out.reason = 4;   // FIX 4.4 OrdRejReason=4 (TooLateToEnter)
        return "Auction TIF not valid in current trading phase";
    }
    if (closing && !closingWindowOpen) {
        out.reason = 4;   // FIX 4.4 OrdRejReason=4 (TooLateToEnter)
        return "Auction TIF not valid in current trading phase";
    }
    return null;
}
```

`SessionTradingStateCache` is extended (TD-21) to back its map with `PhaseSnapshot` records so `state`, `subPhase`, and `auctionUncrossDeadlineNanos` are read in a single atomic lookup. The cache is updated by `SessionHandler` on receipt of the matching-emitted `PHASE_CHANGE` event (TD-20).

#### `isTifSupported` extension

```java
private boolean isTifSupported(int tif) {
    return tif == 0 || tif == 1 || tif == 2 || tif == 3 || tif == 4 || tif == 5 || tif == 6;
}
```

OPG (`2`) and CLO (`5`) are now permitted at the validator's TIF-supported gate. The catalog gate (`featureSet.supports(TifFeature.OPG)` etc., already in `FIXTranslator`) remains the authoritative enable/disable knob for venue policy.

---

### `com.soliscode.market.matching.InstrumentStateStore` (modified)

Two new public predicates exposed to `InstrumentProcessor`. Both consult the existing `auctionUncrossDeadlineNanos` field that `TradingScheduler` writes when scheduling each auction.

```java
/// True when the auction freeze is in effect for new-order entry:
/// either we are inside the configured `newOrderFreezeMillis` window
/// before the next uncross, or we are already in UNCROSSING.
public boolean isNewOrderFrozen(long nowNanos) {
    if (subPhase == AuctionSubPhase.UNCROSSING) return true;
    if (subPhase != AuctionSubPhase.COLLECTION) return false;
    if (newOrderFreezeNanos == 0L)              return false;
    return (auctionUncrossDeadlineNanos - nowNanos) <= newOrderFreezeNanos;
}

/// True when the auction freeze is in effect for cancellations.
public boolean isCancelFrozen(long nowNanos) {
    if (subPhase == AuctionSubPhase.UNCROSSING) return true;
    if (subPhase != AuctionSubPhase.COLLECTION) return false;
    if (cancelFreezeNanos == 0L)                return false;
    return (auctionUncrossDeadlineNanos - nowNanos) <= cancelFreezeNanos;
}
```

The constructor is extended to accept `long newOrderFreezeNanos, long cancelFreezeNanos`. Both are derived from `MarketProperties.Matching.Auction.{newOrderFreezeMillis, cancelFreezeMillis}` in `MatchingConfiguration` (multiply by `1_000_000L`).

---

### `com.soliscode.market.matching.InstrumentProcessor` (modified)

#### Field additions

```java
private final AuctionPendingQueue auctionPendingQueue;   // owned by this InstrumentProcessor
private final EntryPolicy         entryPolicy;           // venue-wide; injected via constructor
```

#### `processCommand` — freeze gates

At the head of the `commandType == NEW_ORDER` branch (currently around line ~480), insert the freeze-gate check:

```java
if (stateStore.isNewOrderFrozen(System.nanoTime())) {
    emitRejectedEvent(command, /* FIX 4.4 OrdRejReason=4 (TooLateToEnter) */ 4, "Auction freeze in effect");
    return;
}
```

At the head of the `commandType == CANCEL` branch:

```java
if (stateStore.isCancelFrozen(System.nanoTime())) {
    // CxlRejReason.OTHER (99). Distinct text per phase: COLLECTION-window vs UNCROSSING.
    String text = stateStore.subPhase() == AuctionSubPhase.UNCROSSING
            ? "Book frozen during uncrossing"
            : "Auction freeze in effect";
    emitCancelRejectEvent(command, quickfix.field.CxlRejReason.OTHER, text);
    return;
}
```

These are single primitive comparisons and emit events through existing helpers; no allocation. Per T1-1, the cancel-during-UNCROSSING text is intentionally **distinct** from the cancel-during-freeze-window text so operators can tell the two rejection causes apart in observability dashboards.

#### `processCommand` — auction-only routing

For `orderType ∈ {MOO, LOO, MOC, LOC}`, the new-order branch consults `route(...)` before invoking the existing book-insertion path:

Pre-allocated `Consumer<OrderEntry>` sink fields (TD-10) — captured once at `InstrumentProcessor` construction so drains never allocate a fresh method-reference instance:

```java
private final Consumer<OrderEntry> insertOpeningIntoBookSink = this::insertOpeningIntoBook;
private final Consumer<OrderEntry> insertClosingIntoBookSink = this::insertClosingIntoBook;
private final Consumer<OrderEntry> expireOpeningStagedSink   = this::expireOpeningStaged;
private final Consumer<OrderEntry> expireClosingStagedSink   = this::expireClosingStaged;
```

```java
private RoutingDecision route(int orderType, TradingState state, AuctionSubPhase subPhase, EntryPolicy policy) {
    boolean isOpening = orderType == OrderType.MOO.wireValue() || orderType == OrderType.LOO.wireValue();
    boolean isClosing = orderType == OrderType.MOC.wireValue() || orderType == OrderType.LOC.wireValue();
    if (!isOpening && !isClosing) return RoutingDecision.BOOK;

    boolean openingWindowOpen = state == TradingState.PRE_OPEN
            || (state == TradingState.OPENING_AUCTION && subPhase == AuctionSubPhase.COLLECTION);
    boolean closingWindowOpen = state == TradingState.PRE_CLOSE
            || (state == TradingState.CLOSING_AUCTION && subPhase == AuctionSubPhase.COLLECTION);

    if (isOpening &&  openingWindowOpen) return RoutingDecision.BOOK;
    if (isClosing &&  closingWindowOpen) return RoutingDecision.BOOK;
    if (policy == EntryPolicy.STAGED) {
        // STAGED: queue if state allows general entry (i.e. not CLOSED/HALTED/SUSPENDED/UNCROSSING).
        if (state == TradingState.CLOSED || state == TradingState.HALTED || state == TradingState.SUSPENDED
                || subPhase == AuctionSubPhase.UNCROSSING) return RoutingDecision.REJECT;
        return RoutingDecision.QUEUE;
    }
    return RoutingDecision.REJECT;
}
```

The new-order branch then dispatches:

```java
RoutingDecision decision = route(orderType, stateStore.getState(), stateStore.getSubPhase(), entryPolicy);
switch (decision) {
    case BOOK   -> { /* existing path: orderManager.acceptOrder(...) + matching engine sweep */ }
    case QUEUE  -> {
        OrderEntry entry = orderEntryPool.acquire();   // existing pool path
        populateEntryFromCommand(entry, command);
        boolean opening = orderType == OrderType.MOO.wireValue() || orderType == OrderType.LOO.wireValue();
        if (opening) auctionPendingQueue.addOpening(entry.orderId(), entry);
        else         auctionPendingQueue.addClosing(entry.orderId(), entry);
        emitAcceptedEvent(command);                    // ExecType=New per Rule POL-2
    }
    case REJECT -> {
        // TD-21: identical wire output to the session-layer rejection.
        emitRejectedEvent(command, /* FIX 4.4 OrdRejReason=4 (TooLateToEnter) */ 4,
                          "Auction TIF not valid in current trading phase");
        // Defence-in-depth observability: stale session cache caused this.
        staleCacheRejections.tag("instrumentId", String.valueOf(command.instrumentId()))
                            .tag("orderType",    OrderType.fromWire(orderType).name())
                            .tag("entryPolicy",  entryPolicy.name())
                            .increment();
        log.warn("matching-layer phase rejection (session cache lag): orderId={}, instrumentId={}, sessionState={}, matchingState={}, lagNanos={}",
                 command.orderId(), command.instrumentId(),
                 command.sessionObservedState(), stateStore.getState(),
                 System.nanoTime() - command.sessionObservedAtNanos());
    }
}
```

Note: under STRICT, the same rejection is issued by `PreTradeValidator` before the command reaches `InstrumentProcessor`; the gate here is a defence-in-depth check that fires only when the session-side `SessionTradingStateCache` is briefly stale relative to the matching-side authoritative state. The wire output is identical to the session-layer rejection (`OrdRejReason=4` + same Text); the observability hooks (`market.matching.auction.stale_cache_rejections` Micrometer counter + WARN log) make the cache-lag occurrence visible to operations.

#### `processCancel` — queue-aware routing (TD-9)

```java
private void processCancel(MatchingCommand command) {
    if (stateStore.isCancelFrozen(System.nanoTime())) {
        // CxlRejReason.OTHER (99) with phase-distinct text per T1-1.
        String text = stateStore.subPhase() == AuctionSubPhase.UNCROSSING
                ? "Book frozen during uncrossing"
                : "Auction freeze in effect";
        emitCancelRejectEvent(command, quickfix.field.CxlRejReason.OTHER, text);
        return;
    }
    long orderId = command.orderId();

    // T1-2: queue-first removal — single O(1) probe across both partitions.
    OrderEntry removed = auctionPendingQueue.remove(orderId);
    if (removed != null) {
        emitCanceledEvent(removed);
        orderEntryPool.release(removed);
        return;
    }

    // existing book-cancel path through OrderManager
    orderManager.cancel(command);
}
```

#### `handleStateTransition` — drain trigger (TD-10)

The existing handler (around line 745) is extended with two new conditional branches:

```java
private void handleStateTransition(TradingState target, AuctionSubPhase subPhase, long deadlineNanos) {
    TradingState current = stateStore.getState();

    // TD-10: drain AuctionPendingQueue BEFORE flipping matchingEnabled off.
    // Use pre-allocated sink fields — never `this::method` at the call site.
    if (current == TradingState.CLOSED && target == TradingState.PRE_OPEN) {
        auctionPendingQueue.drainOpening(insertOpeningIntoBookSink);
    }
    if (current == TradingState.CONTINUOUS && target == TradingState.PRE_CLOSE) {
        auctionPendingQueue.drainClosing(insertClosingIntoBookSink);
    }

    // existing transition handling (matchingEnabled flip, AuctionManager.runAuction, etc.)
    // ...

    // TD-11: residual expiry after auction completion.
    if (current == TradingState.OPENING_AUCTION && target == TradingState.CONTINUOUS) {
        expireResidualAuctionOrders(EnumSet.of(OrderType.MOO, OrderType.LOO));
    }
    if (current == TradingState.CLOSING_AUCTION && target == TradingState.POST_CLOSE) {
        expireResidualAuctionOrders(EnumSet.of(OrderType.MOC, OrderType.LOC));
    }

    // EOD CLOSED transition: any leftover staged orders in either partition are expired.
    if (target == TradingState.CLOSED) {
        auctionPendingQueue.drainOpening(expireOpeningStagedSink);
        auctionPendingQueue.drainClosing(expireClosingStagedSink);
    }

    // TD-20: emit PHASE_CHANGE event so SessionTradingStateCache stays current.
    if (target != current || subPhase != stateStore.subPhase()) {
        emitPhaseChangeEvent(stateStore.instrumentId(), target, subPhase, deadlineNanos, System.nanoTime());
    }
}
```

Each partition is drained only at its destination transition: `drainOpening` at `CLOSED→PRE_OPEN` (MOO/LOO), `drainClosing` at `CONTINUOUS→PRE_CLOSE` (MOC/LOC). Because the queue is partitioned by destination, no per-entry `OrderType` inspection is needed in the sink — the sink can assume every entry it sees belongs to the partition currently being drained. This removes the temporary-list workaround that the v1 single-partition design required.

`expireResidualAuctionOrders(EnumSet<OrderType>)` walks the book once at end of auction looking for entries whose `OrderType` matches one of the four auction-only types. The walk is bounded by the number of MOO/LOO/MOC/LOC orders in the book at uncross time (typically small) and runs off the continuous hot path (it executes synchronously between uncross completion and the start of the next phase).

---

### `com.soliscode.market.app.MarketProperties` (modified)

A new nested `Auction` record is added inside `Matching`:

```java
public record Matching(
        // ...existing fields...
        @org.jspecify.annotations.Nullable Peg peg,
        @org.jspecify.annotations.Nullable Auction auction          // NEW
) {

    /// Auction-related venue knobs (Feature 035).
    ///
    /// @ConstructorBinding is required because this record exposes a
    /// convenience constructor — see MarketProperties top-of-file note.
    public record Auction(
            EntryPolicy entryPolicy,
            long        newOrderFreezeMillis,
            long        cancelFreezeMillis,
            int         pendingQueueCapacity
    ) {
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Auction {
            // Spring binder reads YAML; we provide this canonical ctor.
        }

        /// Convenience defaults for tests and bootstrap.
        public Auction() { this(EntryPolicy.STRICT, 0L, 0L, 4096); }
    }
}
```

Per the user's auto-memory note ("Spring Boot nested-record binding fragile" / "Record + convenience ctor needs `@ConstructorBinding`"), the `@ConstructorBinding` annotation is **required** on the canonical constructor of every record under `MarketProperties` that exposes more than one constructor. The convenience no-arg constructor exists for tests; without `@ConstructorBinding`, Spring's record binding silently produces null fields on mixed CLI+YAML sources.

A `@Value`-fallback Spring resolution path is provided in `MatchingConfiguration` for each of the three keys, mirroring the pattern used for other fragile-binding cases:

```java
@Value("${market.matching.auction.entry-policy:STRICT}")          EntryPolicy entryPolicyFallback;
@Value("${market.matching.auction.new-order-freeze-millis:0}")    long        newOrderFreezeFallback;
@Value("${market.matching.auction.cancel-freeze-millis:0}")       long        cancelFreezeFallback;
@Value("${market.matching.auction.pending-queue-capacity:4096}")  int         pendingQueueCapacityFallback;
```

`MatchingConfiguration` then resolves each value as `Optional.ofNullable(matching.auction()).map(Auction::entryPolicy).orElse(entryPolicyFallback)` etc. and feeds the resolved values into `InstrumentStateStore` (freeze nanos) and `InstrumentProcessor` (entry policy) via constructor injection.

---

## Data Flow

### Scenario 1 — STAGED MOC submitted during CONTINUOUS

```mermaid
sequenceDiagram
    participant P  as Participant
    participant FX as FIXTranslator
    participant PV as PreTradeValidator
    participant SQ as Sequencer
    participant IP as InstrumentProcessor
    participant APQ as AuctionPendingQueue
    participant OB as OrderBook
    participant AS as AuctionStrategy

    Note over P,AS: State=CONTINUOUS, entry-policy=STAGED
    P->>FX: NewOrderSingle (OrdType=1, TIF=CLO)
    FX->>FX: mapOrdTypeAndTifToInternal -> MOC(8)
    FX->>PV: validate(orderType=MOC, tif=CLO)
    PV->>PV: coherence OK; STAGED skips phase gate
    FX->>SQ: MatchingCommand(NEW_ORDER, orderType=MOC)
    SQ->>IP: sequenced NEW_ORDER
    IP->>IP: isNewOrderFrozen(now) = false (no freeze cfg / not in window)
    IP->>IP: route(MOC, CONTINUOUS, NONE, STAGED) = QUEUE
    IP->>APQ: add(orderId, entry)
    IP-->>P: ExecutionReport ExecType=New (acknowledged)

    Note over P,AS: TradingScheduler fires CONTINUOUS->PRE_CLOSE
    IP->>APQ: drain(insertAuctionOrderIntoBook) -- closing subset
    APQ->>OB: insert MOC entry (fresh book-entry timestamp)
    Note over OB: matchingEnabled=false set after drain

    Note over P,AS: PRE_CLOSE -> CLOSING_AUCTION (UNCROSSING)
    IP->>AS: uncross(book, refPrice, result)
    AS-->>IP: AuctionResult (price, fills)
    IP->>OB: applyAuctionFills

    Note over P,AS: CLOSING_AUCTION -> POST_CLOSE
    IP->>OB: expireResidualAuctionOrders({MOC, LOC})
    IP-->>P: ExecutionReport ExecType=Expired (if not fully filled)
```

### Scenario 2 — STRICT MOO submitted during CONTINUOUS (rejection)

```mermaid
sequenceDiagram
    participant P  as Participant
    participant FX as FIXTranslator
    participant PV as PreTradeValidator

    Note over P,PV: State=CONTINUOUS, entry-policy=STRICT
    P->>FX: NewOrderSingle (OrdType=1, TIF=OPG)
    FX->>FX: mapOrdTypeAndTifToInternal -> MOO(6)
    FX->>PV: validate(orderType=MOO, tif=OPG)
    PV->>PV: coherence OK
    PV->>PV: validateAuctionPhaseAcceptance(MOO, CONTINUOUS) -> reject
    PV-->>P: ExecutionReport ExecType=Rejected, OrdRejReason=4, "Auction TIF not valid in current trading phase"
```

The rejection is issued at the FIX boundary before the command reaches the sequencer — it never enters the matching path, never enters the queue, never touches the book.

### Scenario 3 — Cancel of MOC during cancel-freeze window (rejection)

```mermaid
sequenceDiagram
    participant P  as Participant
    participant FX as FIXTranslator
    participant SQ as Sequencer
    participant IP as InstrumentProcessor
    participant SS as InstrumentStateStore

    Note over P,SS: State=CLOSING_AUCTION, subPhase=COLLECTION, cancel-freeze=10000ms, 9s before deadline
    P->>FX: OrderCancelRequest (clOrdID for resting MOC)
    FX->>SQ: MatchingCommand(CANCEL, orderId=...)
    SQ->>IP: sequenced CANCEL
    IP->>SS: isCancelFrozen(now) ?
    SS-->>IP: true (deadlineNanos - now = 9s, freezeNanos = 10s)
    IP-->>P: OrderCancelReject CxlRejReason=99, "Auction freeze in effect"
```

The freeze gate fires before the queue-vs-book lookup, so it rejects uniformly whether the order is in `AuctionPendingQueue` or already in `OrderBook`.

---

## Configuration

All keys live under `market.matching.auction.*`. Spring binding follows the fragile-binding pattern noted in the user's auto-memory: `@ConstructorBinding` on the canonical record constructor + `@Value`-fallback in `MatchingConfiguration`.

| Key | Type | Default | Allowed | Validation |
|-----|------|---------|---------|------------|
| `market.matching.auction.entry-policy` | `EntryPolicy` (enum) | `STRICT` | `STRICT`, `STAGED` | Spring's `EnumConverter` rejects unknown values; `MarketConfigValidator` confirms non-null |
| `market.matching.auction.new-order-freeze-millis` | `long` (ms) | `0` | `0` ≤ value ≤ `3_600_000` (1 h cap, sanity bound) | `MarketConfigValidator` rejects negative; warns above 5 min |
| `market.matching.auction.cancel-freeze-millis` | `long` (ms) | `0` | `0` ≤ value ≤ `3_600_000` | `MarketConfigValidator` rejects negative; warns above 5 min |
| `market.matching.auction.pending-queue-capacity` | `int` | `4096` | `64` ≤ value ≤ `1_048_576` | `MarketConfigValidator` rejects out-of-range; pre-sizes both partitions of `AuctionPendingQueue` (TD-3) |

YAML example:

```yaml
market:
  matching:
    auction:
      entry-policy: STAGED
      new-order-freeze-millis: 5000
      cancel-freeze-millis: 10000
      pending-queue-capacity: 4096
```

When the entire `market.matching.auction` block is omitted, all four values fall back to their defaults (STRICT, 0, 0, 4096) — preserving existing Feature 016 behaviour exactly.

### Per-instrument schedule (TD-24)

`TradingScheduler` reads its per-instrument timeline from `market.instruments.<id>.schedule.*`. All times are local times in the venue's configured `time-zone`.

| Key | Type | Default (US/Eastern equity) | Meaning |
|-----|------|-----------------------------|---------|
| `open-time` | `LocalTime` | `09:30` | CLOSED → PRE_OPEN boundary |
| `opening-uncross-time` | `LocalTime` | `09:30:30` | PRE_OPEN → OPENING_AUCTION (UNCROSSING) deadline |
| `pre-close-time` | `LocalTime` | `15:55` | CONTINUOUS → PRE_CLOSE boundary |
| `closing-uncross-time` | `LocalTime` | `16:00` | PRE_CLOSE → CLOSING_AUCTION (UNCROSSING) deadline |
| `post-close-end-time` | `LocalTime` | `16:30` | POST_CLOSE → CLOSED boundary |
| `intraday-auction-times` | `List<LocalTime>` | empty | Optional intraday auction boundaries |

YAML example:

```yaml
market:
  instruments:
    - id: 1
      symbol: AAPL
      schedule:
        open-time: "09:30"
        opening-uncross-time: "09:30:30"
        pre-close-time: "15:55"
        closing-uncross-time: "16:00"
        post-close-end-time: "16:30"
```

---

## Error Handling

| Condition | Component | Reject code & text | Acceptance |
|-----------|-----------|--------------------|------------|
| `OrdType=M` + `TIF≠OPG` | `PreTradeValidator.validateAuctionTifOrdTypeCoherence` | `OrdRejReason=11`, "OrdType=M with TIF=DAY is ambiguous; specify TIF=OPG for opening auction" (or analogous) | AC-011-style |
| `OrdType=C` + `TIF≠CLO` | same | `OrdRejReason=11`, "OrdType=C requires TIF=CLO" | AC-011 |
| `MOO` + non-`OPG` TIF | same | `OrdRejReason=11`, "MOO requires TIF=OPG" | AC-001 |
| `LOO` + non-`OPG` TIF | same | `OrdRejReason=11`, "LOO requires TIF=OPG" | AC-001 |
| `MOC` + non-`CLO` TIF | same | `OrdRejReason=11`, "MOC requires TIF=CLO" | AC-002 |
| `LOC` + non-`CLO` TIF | same | `OrdRejReason=11`, "LOC requires TIF=CLO" | AC-002 |
| `TIF=OPG` + non-MOO/LOO OrdType | same | `OrdRejReason=11`, "TIF=OPG only valid for MOO/LOO order types" | AC-001 |
| `TIF=CLO` + non-MOC/LOC OrdType | same | `OrdRejReason=11`, "TIF=CLO only valid for MOC/LOC order types" | AC-002 |
| MOO submitted with Price | same | `OrdRejReason=11`, "MOO requires no Price" | AC-003 |
| LOO submitted without Price | same | `OrdRejReason=11`, "LOO requires Price" | AC-004 |
| MOC submitted with Price | same | `OrdRejReason=11`, "MOC requires no Price" | AC-005 |
| LOC submitted without Price | same | `OrdRejReason=11`, "LOC requires Price" | AC-006 |
| STRICT: MOO/LOO outside opening window | `PreTradeValidator.validateAuctionPhaseAcceptance` (primary) + `InstrumentProcessor.route` (defence-in-depth) | `OrdRejReason=4` (TooLateToEnter), "Auction TIF not valid in current trading phase" | AC-015, AC-017, AC-018 |
| STRICT: MOC/LOC outside closing window | same | `OrdRejReason=4`, "Auction TIF not valid in current trading phase" | AC-017, AC-018 |
| STAGED: auction order during CLOSED/HALTED/SUSPENDED/UNCROSSING | `InstrumentProcessor.route` returns REJECT | `OrdRejReason=4`, "Auction TIF not valid in current trading phase" | AC-021 |
| New order during freeze window | `InstrumentProcessor.processCommand` freeze-gate | `OrdRejReason=4`, "Auction freeze in effect" | AC-032, AC-037 |
| Cancel during freeze window (COLLECTION) | `InstrumentProcessor.processCancel` freeze-gate | `CxlRejReason=99` (`CxlRejReason.OTHER`), "Auction freeze in effect" | AC-035, AC-038 |
| Cancel during UNCROSSING | same (existing F-016 PH-3 branch + this freeze gate) | `CxlRejReason=99` (`CxlRejReason.OTHER`), "Book frozen during uncrossing" | AC-036 |
| Residual MOO/LOO at end of OPENING_AUCTION | `InstrumentProcessor.expireResidualAuctionOrders` | `ExecType=Expired`, "Auction order expired — no fill at uncross" | AC-022, AC-023 |
| Residual MOC/LOC at end of CLOSING_AUCTION | same | `ExecType=Expired`, "Auction order expired — no fill at uncross" | AC-024 |

Per T1-1, the OrdRejReason mapping is FIX-spec-correct:
- Value `11` corresponds to QuickFIX/J `quickfix.field.OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC` and is used for both incoherent OrdType/TIF pairings and for price-presence violations (LOO no Price, MOO with Price, LOC no Price, MOC with Price).
- Value `4` (TooLateToEnter) is referenced as the literal int `4` with comment `// FIX 4.4 OrdRejReason=4 (TooLateToEnter)` because the QFJ constant `OrdRejReason.STALE_ORDER` does NOT match the FIX 4.4 spec semantics. Used for STRICT phase-acceptance violations and for new-order freeze-window rejections.
- Value `99` (`quickfix.field.CxlRejReason.OTHER`) covers both cancel-during-COLLECTION-freeze (text "Auction freeze in effect") and cancel-during-UNCROSSING (text "Book frozen during uncrossing"). The two rejection causes share the rejection code but use distinct text so operators can tell them apart in observability.

---

## Acceptance Criteria Mapping

| AC | Implementing class(es) / method(s) |
|----|-----------------------------------|
| AC-001 | `PreTradeValidator.validateAuctionTifOrdTypeCoherence` |
| AC-002 | same |
| AC-003 | same (Price-presence branch) |
| AC-004 | same |
| AC-005 | same |
| AC-006 | same |
| AC-007 | `FIXTranslator.mapOrdTypeAndTifToInternal` (legacy `M`+OPG path) |
| AC-008 | same (legacy `C`+CLO path) |
| AC-009 | same (modern `2`+OPG path with Price set) |
| AC-010 | same (modern `2`+CLO path with Price set) |
| AC-011 | `PreTradeValidator.validateAuctionTifOrdTypeCoherence` |
| AC-012 | `PreTradeValidator.validate` invocation order: coherence runs before phase gate |
| AC-013 | `PreTradeValidator.validateAuctionPhaseAcceptance` (PRE_OPEN branch) + `InstrumentProcessor` BOOK route |
| AC-014 | same (OPENING_AUCTION+COLLECTION branch) + BOOK route |
| AC-015 | `PreTradeValidator.validateAuctionPhaseAcceptance` (CONTINUOUS rejection) |
| AC-016 | same (PRE_CLOSE acceptance) + BOOK route |
| AC-017 | `PreTradeValidator.validateAuctionPhaseAcceptance` (CONTINUOUS rejection for closing-side) |
| AC-018 | `InstrumentProcessor.route` (UNCROSSING reject) + Feature 016 PH-3 |
| AC-019 | `InstrumentProcessor.route` STAGED+QUEUE branch + `AuctionPendingQueue.add` + `emitAcceptedEvent` |
| AC-020 | same |
| AC-021 | `InstrumentProcessor.route` STAGED+REJECT branch (CLOSED/HALTED/SUSPENDED/UNCROSSING) |
| AC-022 | `InstrumentProcessor.expireResidualAuctionOrders` (post-OPENING_AUCTION) |
| AC-023 | same (handles partial-fill residual identically) |
| AC-024 | `handleStateTransition` CLOSED branch + `expireStagedOrder` |
| AC-025 | `AuctionPendingQueue` is invisible to `BookChangeConsumer`; depth broadcast reads `OrderBook` only — no code change needed in market-data layer |
| AC-026 | `InstrumentProcessor.handleStateTransition` CONTINUOUS→PRE_CLOSE drain branch |
| AC-027 | same, CLOSED→PRE_OPEN drain branch |
| AC-028 | `insertAuctionOrderIntoBook` writes a fresh book-entry timestamp via the existing `OrderManager.acceptOrder` path |
| AC-029 | `InstrumentProcessor.processCancel` queue-first lookup |
| AC-030 | `InstrumentProcessor.processCancel` falls through to existing `OrderManager.cancel` path |
| AC-031 | `InstrumentStateStore.isNewOrderFrozen` returns false when `newOrderFreezeNanos == 0` |
| AC-032 | `InstrumentStateStore.isNewOrderFrozen` window comparison + `InstrumentProcessor.processCommand` freeze gate |
| AC-033 | `InstrumentStateStore.isNewOrderFrozen` UNCROSSING branch (returns true regardless of `newOrderFreezeNanos`) |
| AC-034 | `InstrumentStateStore.isCancelFrozen` returns false when `cancelFreezeNanos == 0` |
| AC-035 | `InstrumentStateStore.isCancelFrozen` window comparison + `InstrumentProcessor.processCancel` freeze gate |
| AC-036 | `InstrumentStateStore.isCancelFrozen` UNCROSSING branch |
| AC-037 | freeze gate is order-type-agnostic (applies to all NEW_ORDER commands uniformly) |
| AC-038 | independent `newOrderFreezeNanos` and `cancelFreezeNanos` fields; either may be zero while the other is non-zero |
| AC-039 | `OrderContextStore` and `OrderManager` (existing) — verified by integration test; no new code |
| AC-040 | matching engine continues to operate on resting GTC during disconnect — existing behaviour; verified by test |
| AC-041 | `MatchingRecoveryCoordinator` (existing) replays GTC from command log; verified by test |
| AC-042 | `OrderManager.cancel` (existing) operates on recovered GTC; verified by test |
| AC-043 | `OrderManager.cancelAllByTimeInForce(DAY)` (existing — already filters by TIF); verified by test |
| AC-044 | `OrderContextStore.findByCompIdAndClOrdId` (T1-5 / TD-17) — query resolves across regenerated sessionId via senderCompID-keyed lookup |
| AC-045 | `FIXTranslator.translateCancelOrder` resolves senderCompID from current session, routes via `findByCompIdAndClOrdId` |
| AC-046 | `OrderContextStore.findByCompIdAndClOrdId` after process restart with new sessionId; `MutableOrderContext.senderCompID` populated by `EventLogCatchUpReader.catchUp()` from durable event log |
| AC-047 | `OrderTypeFeature.{MOO,LOO,MOC,LOC}` flip to `IMPLEMENTED` |
| AC-048 | `TifFeature.{OPG,CLO}` flip to `IMPLEMENTED` |
| AC-049 | `TifFeature.GTX` remains `Unimplemented("T-0025")` (TD-15, TD-16) |

---

## Concurrency Notes

- **`AuctionPendingQueue` is single-threaded by construction.** It is owned exclusively by one `InstrumentProcessor`, which itself runs on a single matching thread. No reads or writes occur from any other thread; no synchronization, no `volatile`, no atomics. Tombstone compaction (TD-3a) runs on the same matching thread, off the per-order continuous hot path because cancels of staged orders are rare.
- **Freeze gate is a single primitive comparison.** `InstrumentStateStore.isNewOrderFrozen` and `isCancelFrozen` read the `auctionUncrossDeadlineNanos` field (a `long` written by the same matching thread when processing a `StateTransition` command — see Feature 016 SBE notes) and compare against `nowNanos`. No memory barriers needed — same-thread access.
- **No new shared state.** The `EntryPolicy` is venue-wide and constant after configuration load; `InstrumentProcessor` reads it as a `final` field.
- **No new threads.** All routing, drain, and expiry logic runs on the existing matching thread for the instrument.
- **Order of operations under transition is critical** (TD-10): the queue drain MUST run before `matchingEngine.setMatchingEnabled(false)`, otherwise the auction strategy would not see the staged orders. The `handleStateTransition` method enforces this ordering directly in source.

---

## Recovery Notes

- **No new persistence path.** The `AuctionPendingQueue` is purely in-memory. Its contents are reconstructable by command-log replay because every order that enters the queue did so via a sequenced `NEW_ORDER` command — the same command log replayed by `MatchingRecoveryCoordinator`.
- **Drain triggers replay automatically.** When `MatchingRecoveryCoordinator` replays a `StateTransition(CLOSED→PRE_OPEN)` or `StateTransition(CONTINUOUS→PRE_CLOSE)` command, `InstrumentProcessor.handleStateTransition` runs its drain branch exactly as it would in live operation. The post-recovery state of the queue is therefore identical to the live state at the moment of the snapshot.
- **GTC survives via existing rails** (Rules GTC-1, GTC-2, GTC-3): the matching command log carries every `NEW_ORDER` (including GTC) and every transient state change; `EventLogCatchUpReader.catchUp()` replays the session-side `OrderContext`. No new GTC store, no new replay path.
- **Cross-session GTC ownership** (Rule GTC-4): per T1-5 (TD-17), `OrderContextStore` is re-keyed by `senderCompID`. The canonical lookup `OrderContext findByCompIdAndClOrdId(String senderCompID, String clOrdID)` resolves across process restarts, regenerated session-ids, and new TCP connections — `MutableOrderContext.senderCompID` is a first-class field populated by both live FIX traffic and `EventLogCatchUpReader.catchUp()` (via the audit-enrichment fields in `MatchingCommand`). `SessionRegistry.compIdForSession(sessionId)` and `SessionRegistry.sessionIdForCompId(senderCompID)` provide the routing mapping; the mapping is refreshed at every logon (no separate `reassociateBySenderCompID(...)` method).
- **End-of-day clearing.** On the `→CLOSED` transition, any residual entries in `AuctionPendingQueue` are expired (via the `expireStagedOrder` path) before `CANCEL_ALL_DAY` runs — the queue is therefore always empty across the EOD boundary, and no overnight survival of MOO/LOO/MOC/LOC is possible (Rule POL-3).

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| F-016 (Market Phases and Auctions) | Provides `TradingState`, `AuctionSubPhase`, `AuctionStrategy`, `AuctionManager`, the `matchingEnabled` gate, `auctionUncrossDeadlineNanos`, and `handleStateTransition`. This feature plugs into F-016 by adding routing branches inside `handleStateTransition` and by extending `InstrumentStateStore` with two new freeze predicates. No F-016 source code change beyond these targeted insertions. |
| F-029 (End of Day Processing) | `OrderManager.cancelAllByTimeInForce(DAY)` already filters by TIF (Rule GTC-3 / AC-043) — no F-029 change. The new `→CLOSED` drain in `handleStateTransition` runs before `CANCEL_ALL_DAY` reaches the matching layer, so any residual staged orders are expired first. |
| F-034 (Feature Catalog) | `OrderTypeFeature.{MOO,LOO,MOC,LOC}` and `TifFeature.{OPG,CLO}` flip from `Unimplemented("T-0025")` to `IMPLEMENTED` (Rule CAT-1 / AC-047, AC-048). `TifFeature.GTX` stays `Unimplemented` (AC-049, TD-15, TD-16). |
| F-005 (FIX Session) | `FIXTranslator` and `PreTradeValidator` extensions live in this module. Cross-session GTC ownership re-association (TD-17) lands here if implementation-time inspection reveals a session-id stability gap. |
| F-009 (Persistence) | GTC recovery rides entirely on the existing `MatchingRecoveryCoordinator` (command-log replay) and `EventLogCatchUpReader.catchUp()` (event-log replay) rails. No new durable store; no F-009 change. |

---

## Cross-process restart finishing (T-0056 / ADR 020)

System tests authored under T-0025 chunk 6 (`TopologyCGtcPersistenceSystemTest`, `TopologyCStagedAuctionRecoverySystemTest`) pinned two production gaps in cross-process recovery for orders submitted before a restart. [ADR 020](../../system-design/system/decisions/020-ownership-identity-across-restart.md) resolves both as one decision; the implementation lives entirely in `market-session` and `market-app`. This section records the Java-level design.

### TD-25 — Wire `OrderContextLogWriter` in `SessionConfiguration`

The durable rail is already implemented (`OrderContextLogWriter` writes PUT/REMOVE/UPDATE_CLORDID records with `senderCompID` per chunk 3, and `OrderContextStore.put` already calls `appendPut` if a writer is attached). The bug is purely a missing Spring bean — `SessionConfiguration` never creates the writer, so writes don't persist and `replay()` is never triggered.

**Bean.** Added to `SessionConfiguration`:

```java
@Bean(destroyMethod = "close")
@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
public OrderContextLogWriter orderContextLogWriter(MarketProperties props) {
    String path = props.persistence().eventLogPath() + "-context";
    return new OrderContextLogWriter(path);
}
```

The `-context` suffix parallels the existing `-session-watermark` suffix on the same `eventLogPath` root, so the on-disk layout is `${eventLogPath}` (matching command log) + `${eventLogPath}-session-watermark` + `${eventLogPath}-context`. No new top-level config knob.

**Attach + replay.** A small `@Bean` runs the attach + replay sequence eagerly during context refresh (no lifecycle controller needed; eager `@Bean` initialisation runs before the FIX acceptor's `initMethod="start"`):

```java
@Bean
@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
public SessionContextRecoveryHook sessionContextRecoveryHook(
        OrderContextStore store,
        OrderContextLogWriter writer,
        EventLogCatchUpReader catchUp) {
    store.setLogWriter(writer);
    store.replay();                  // step 1 — context log → in-memory store
    catchUp.catchUp();               // step 2 — event log → fill state
    return new SessionContextRecoveryHook();   // marker bean for @DependsOn
}
```

`SessionContextRecoveryHook` is a zero-state marker class. The `OrderEntryFIXAcceptor` `@Bean` declaration adds `@DependsOn("sessionContextRecoveryHook")` so Spring constructs the hook (and runs its replay sequence) before instantiating the acceptor, whose `initMethod="start"` opens the FIX listener.

The hook is conditional on `market.persistence.enabled=true`; when persistence is off, neither the writer bean nor the hook bean exists, the `@DependsOn` resolves to absent, and `OrderEntryFIXAcceptor` starts immediately as it does today.

**Ordering rationale.** `replay()` first (rebuilds full session-side context state from the durable PUT/REMOVE/UPDATE_CLORDID log); `catchUp()` second (scans the matching event log from the watermark forward, applying any fills against the now-populated contexts; primes the duplicate filter). The reverse ordering would attempt to apply fills against missing contexts.

**Existing `OrderContextLogWriterTest` (5 tests) covers the writer/replay round-trip.** No additional unit tests are required for the writer itself; one new wiring smoke test (`SessionContextRecoveryWiringTest`) verifies the bean graph and the `@DependsOn` ordering are correct.

### TD-26 — `SessionResponsePoller` consumer-side fallback

`SessionResponsePoller.routeToSession(MatchingEvent)` currently reads `sessionId` from `event.orderId() >>> 48` (line 161) and dispatches via `activeSessions.get(sessionId)`. After a process restart and reconnect under a fresh `sessionId`, the encoded value is stale and the lookup returns `null` — fills are silently dropped (the only existing branch under `null` handles `ExecType=CANCELLED` for pending CancelAll bookkeeping).

**Producer-side resolution rejected on layer-isolation grounds.** The handoff originally proposed encoding the live `sessionId` at emission time on the matching thread. `OrderContextStore` and `SessionRegistry` both live in `market-session`; the matching thread runs in `market-matching`, which by the constitution depends only on `market-api`. Producer-side resolution would force a `market-matching → market-session` dependency. ADR 020 resolves this by moving the resolution to the consumer side.

**Constructor extension.** `SessionResponsePoller` gains two `@Nullable` constructor parameters at the tail (preserving the existing two-constructor delegation pattern from F-035 chunk 1):

```java
public SessionResponsePoller(
        Map<Integer, SessionHandler> activeSessions,
        Transport<MatchingCommand, MatchingEvent> sharedTransport,
        PendingCancelAllRegistry pendingCancelAllRegistry,
        TradePairingCoordinator tradePairingCoordinator,
        ExposureReleaseHandler exposureReleaseHandler,
        PositionFillHandler positionFillHandler,
        @Nullable SessionTradingStateCache sessionTradingStateCache,
        @Nullable OrderContextStore orderContextStore,           // new
        @Nullable SessionRegistry sessionRegistry) { ... }       // new
```

*T-0606 (ADR 064): `TradePairingCoordinator` is gone; the poller feeds drop copy's `DropCopyPairer` with the fill records.*

The pre-existing 7-arg constructor delegates with both new params `null`. When either is null at runtime, the fallback is skipped (existing behaviour preserved for older callers and unit tests). `SessionConfiguration.sessionResponsePoller(...)` factory is updated to inject the two new beans (both already exist).

**Fallback method.** Inserted into `routeToSession(MatchingEvent)` between the existing PHASE_CHANGE short-circuit (line 157–160) and the existing `if (handler != null)` branch:

```java
int sessionId = (int) (event.orderId() >>> 48);
SessionHandler handler = activeSessions.get(sessionId);
if (handler == null && orderContextStore != null && sessionRegistry != null) {
    handler = resolveLiveHandler(event.orderId());
}
// ... existing fan-out unchanged
```

```java
private @Nullable SessionHandler resolveLiveHandler(long orderId) {
    MutableOrderContext ctx = orderContextStore.findByOrderId(orderId);
    if (ctx == null) {
        return null;                       // not a restart-survivor we know
    }
    String compId = ctx.senderCompID();
    if (compId == null) {
        return null;                       // pre-F-035 context, no senderCompID
    }
    int liveSessionId = sessionRegistry.sessionIdForCompId(compId);
    if (liveSessionId < 0) {
        return null;                       // participant has not yet reconnected
    }
    return activeSessions.get(liveSessionId);
}
```

`SessionRegistry.sessionIdForCompId(...)` returns `-1` when no live mapping exists; the comparison `liveSessionId < 0` is the sentinel check (no `UNKNOWN_SESSION_ID` constant introduced — kept consistent with the existing accessor convention).

**Allocation profile.** The fallback uses two existing `HashMap.get` and one existing `Int2ObjectHashMap.get`, all `O(1)` and non-allocating. The `@Nullable` String compare avoids any auto-boxing. The `MutableOrderContext` reference is already alive in the store. No per-event allocation is introduced; the constitution's N-03 rule is preserved both on the fast path (where the fallback is not entered) and on the restart-survivor path.

**Threading.** `SessionResponsePoller` runs on a single dedicated thread (`session-response-poller`). `OrderContextStore` is mutated by session threads (the pool that runs FIX message processing) and read by the poller thread. The store's `byOrderId` map is a plain `HashMap` per current implementation; the existing class javadoc declares "session thread (T1) reads and writes". This invariant is preserved because:
- The poller runs on the same thread pool model as the rest of the session layer.
- `findByOrderId` is a single `HashMap.get` — under the existing single-writer-per-shard convention, concurrent readers on different threads are safe under the JLS (no rehash race because no concurrent write happens during the read window between command processing and event dispatch).
- For Topology B/C `forkCount > 1` deployments, the existing `OrderContextStore` is per-bean-instance scoped by Spring (one `OrderContextStore` per session-layer process), which is a per-machine singleton — the poller and the FIX dispatcher run in the same JVM and use the same store reference. No cross-machine consistency is required because the producer (session that submitted the order) and the consumer (session that receives the event) live in the same process.

**Drop-copy and downstream fan-out.** The existing `tradePairingCoordinator`, `exposureReleaseHandler`, and `positionFillHandler` calls follow the dispatch and run regardless of whether a handler was found — that behaviour is preserved. The fallback only changes which `SessionHandler` receives the `processExecReport(event)` call; downstream side-effects fire identically.

**`pendingCancelAllRegistry.decrementBySessionId(...)` branch.** The existing `else if (event.execType() == ExecType.CANCELLED.wireValue())` branch (line 165–168) clears the pending-cancel-all gate when the session has disconnected. After the fallback, this branch is reached only if both the encoded sessionId AND the live-resolved sessionId fail to resolve a handler — a state with no handler at all (e.g. participant disconnected without reconnecting). The existing semantics are preserved: it decrements against the encoded sessionId (the pending-cancel-all registry was keyed at submission time on that sessionId; no resolution against the live sessionId is needed for cleanup).

### TD-27 — Edge cases and test surface

Three new system tests in `market-system-tests`, each modelled on the existing `TopologyCGtcPersistenceSystemTest` programmatic-dual-context harness:

| Test | Scenario |
|------|----------|
| `TopologyCRecoveryNoReconnectSystemTest.replayIsHarmlessWhenParticipantNeverReconnects` | Submit GTC → restart → never reconnect. Asserts the store replays cleanly (count > 0), no errors, no spurious outbound traffic. The replayed contexts are dormant until reconnection. |
| `TopologyCRecoveryCompIdDisambiguationSystemTest.overlappingClOrdId_disambiguatedBySenderCompId` | Two participants under different `SenderCompID` values both submit `ClOrdID=ORD-001` → restart → both reconnect → both cancel by ClOrdID. Asserts each cancellation routes to the correct order (the `senderCompID`-keyed lookup discriminates). |
| `TopologyCRecoveryMixedQueueAndBookSystemTest.recoversBookAndApqOrdersAcrossRestart` | One GTC LIMIT in OrderBook + one STAGED MOC in `AuctionPendingQueue` → restart → both recoverable; cancellation of either succeeds; the MOC drains at PRE_CLOSE. |

The two pinning tests authored under T-0025 chunk 6 flip their assertions from `OrderCancelReject Text="Unknown OrigClOrdID"` to `ExecType=Canceled`. The third pinning test (`shouldDrainStagedMocAtPreCloseTransitionAfterRecovery`) gains a new assertion: the MOC owner's own fill `ExecutionReport` reaches the reconnected client (currently only the contra-side print is asserted; that contra assertion is preserved).

**Topology-B port.** Each of the five tests above (two pinning + three new) gets a Topology-B variant under `market-system-tests` exercising the in-JVM restart-equivalent harness. The persistence configuration already extends to Topology B per `restart-test` profile; the only change is removing the persistent-context gap as the cause of test failure.

**JMH micro-benchmark.** A new `SessionResponsePollerRouteBenchmark` (under `market-perf-tests`) measures `routeToSession(MatchingEvent)` throughput in three modes: (a) all-fast-path (encoded sessionId resolves; fallback not entered), (b) all-fallback (encoded sessionId stale on every event; fallback resolves), (c) all-unresolvable (encoded sessionId stale + fallback returns `null`). The expected results are (a) baseline within noise, (b) one extra hash lookup per event, (c) two extra hash lookups per event. The acceptance criterion is that mode (a) shows no regression vs. the pre-T-0056 baseline.

### Class-level changes

| Class | Module | Change |
|-------|--------|--------|
| `OrderContextLogWriter` | `market-session` | No code change. Existing class wired in. |
| `OrderContextStore` | `market-session` | No code change. Existing `setLogWriter` / `replay` invoked from new wiring bean. |
| `SessionResponsePoller` | `market-session` | New `@Nullable OrderContextStore` and `@Nullable SessionRegistry` constructor params (delegated; existing 7-arg ctor passes nulls). New private `resolveLiveHandler(long)`. New fallback branch in `routeToSession`. |
| `SessionConfiguration` | `market-app` | New `OrderContextLogWriter` `@Bean`. New `SessionContextRecoveryHook` `@Bean` running `setLogWriter` + `replay()` + `catchUp()` in order. `OrderEntryFIXAcceptor` `@Bean` gains `@DependsOn("sessionContextRecoveryHook")`. `sessionResponsePoller(...)` factory updated to inject `OrderContextStore` and `SessionRegistry`. |
| `SessionContextRecoveryHook` | `market-app` | New marker class. Zero state. Exists only as a `@DependsOn` target. |

No changes to `EventLogCatchUpReader`, `OrderContextLogWriter`, `OrderContextStore`, `SessionRegistry`, or any matching-layer class. No new `market-api` types.

### Recovery sequence (full)

The cross-process restart sequence at startup, in order:

1. Spring constructs `OrderContextLogWriter` (Chronicle Queue at `${eventLogPath}-context`).
2. Spring constructs `SessionContextRecoveryHook`, which:
   - Calls `OrderContextStore.setLogWriter(writer)`.
   - Calls `OrderContextStore.replay()` → reads every PUT/REMOVE/UPDATE_CLORDID record from the context log; rebuilds `byOrderId` and `clOrdIdIndex`; populates `senderCompID` on every replayed `MutableOrderContext`.
   - Calls `EventLogCatchUpReader.catchUp()` → scans the matching event log from the watermark forward; for each event, looks up the now-populated `MutableOrderContext` and updates fill tracking via `ExecutionReportBuilder.build`; advances the watermark; primes the duplicate-event filter.
3. Spring constructs `OrderEntryFIXAcceptor` (depends on the hook).
4. Spring runs `OrderEntryFIXAcceptor.start()` → opens the FIX listener.
5. Participants reconnect; `MarketAcceptor` calls `SessionRegistry.bindSessionId(newSessionId, info)`, which updates the `participantCompId → sessionId` mapping to the new sessionId for each reconnecting participant.
6. Subsequent inbound `OrderCancelRequest` resolves via `OrderContextStore.findByCompIdAndClOrdId(senderCompID, clOrdID)` → succeeds (chunk 3 path; verified by existing tests).
7. Subsequent outbound `ExecutionReport` for pre-restart orders goes through `SessionResponsePoller.routeToSession`; the encoded sessionId resolves to `null` (stale); the fallback resolves to the live `SessionHandler` via `senderCompID`; the participant receives their fill.

### Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| F-014 (Session HA) | This work finishes the session-side recovery rail F-014 established. No new F-014 surface. |
| F-009 (Persistence) | Consumes `market.persistence.enabled` and `market.persistence.event-log-path`; no new F-009 config. |

### Test plan summary

- 1 wiring smoke test (`SessionContextRecoveryWiringTest`) — verifies the bean graph + `@DependsOn` ordering.
- 1 unit test extension (`SessionResponsePollerTest.fallbackResolvesByCompIdWhenEncodedSessionIdStale`) — covers `resolveLiveHandler` return paths (handler-found, ctx-null, compId-null, no-live-mapping).
- 5 system tests in Topology C (2 flipped pinning + 3 new edge-cases) and 5 corresponding Topology B variants.
- 1 JMH benchmark (`SessionResponsePollerRouteBenchmark`) confirming no fast-path regression.

---

## Change Log

| Date | Sweep | Summary |
|------|-------|---------|
| 2026-05-05 | T-0056 / ADR 020 — cross-process restart finishing | New section "Cross-process restart finishing (T-0056 / ADR 020)" documents TD-25 (`OrderContextLogWriter` Spring wiring), TD-26 (`SessionResponsePoller` consumer-side fallback), TD-27 (edge-case tests + Topology-B port + JMH micro-benchmark). No matching-layer changes; layer isolation preserved. Delivered in 3 implementation chunks. |
| 2026-05-04 | T1-1 .. T1-7 design-review fixes | T1-1: OrdRejReason mapping made FIX-spec-correct (`11` for coherence + price-presence; literal `4` for STRICT-phase + new-order freeze; `99` for both cancel-freeze paths with distinct text). All `out.reason` branches in `validateAuctionTifOrdTypeCoherence` now set explicitly. Removed every `OrdRejReason=2` and `OrdRejReason=8` reference. T1-2: `AuctionPendingQueue` redesigned as two partitions (opening/closing) backed by `Long2ObjectHashMap` + `LongArrayList` with FIFO drain and tombstone compaction; new TD-3a documents semantics; `addOpening`/`addClosing`/`drainOpening`/`drainClosing` API; pre-allocated `Consumer<OrderEntry>` sink fields on `InstrumentProcessor`; new `pending-queue-capacity` config (default 4096); `processCancel` now calls `auctionPendingQueue.remove(orderId)` first. T1-3a: new `AuctionPriceUtil.effectivePriceFor` helper (TD-18) used by `MaxVolumeAuctionStrategy` / `MaxVolumeMidpointAuctionStrategy` for MOO/MOC uncross; `OrderBook` unchanged. T1-3b: new `OrderType.requiresParticipantPrice()` flag (TD-19); F-004 P-1/P-2/P-3 will switch to it (separate agent). T1-4: GTC carry-over default flips to `true` (per F-029 ADR-019); F-035 system tests no longer set explicit YAML profile. T1-5: `OrderContextStore` re-keyed by senderCompID (TD-17 rewrite); new `findByCompIdAndClOrdId` lookup; `MutableOrderContext.senderCompID` first-class field; `SessionRegistry` formalises `compIdForSession` / `sessionIdForCompId`; old `reassociateBySenderCompID(...)` removed. T1-6: new `PHASE_CHANGE` event (TD-20); `SessionTradingStateCache` extended to `PhaseSnapshot` (TD-21) with new updater API; matching-layer phase rejections emit identical wire output to session-layer rejections plus `market.matching.auction.stale_cache_rejections` Micrometer counter and WARN log. T1-7: F-016 Phase 6.1 production driver absorbed into T-0025 — new `TradingScheduler` Spring component (TD-22), `AuctionUncrossDeadlineCalculator` helper (TD-23), and per-instrument schedule YAML schema (TD-24); `AuctionStateAdminCommand` retained for unit-level testing only. |
