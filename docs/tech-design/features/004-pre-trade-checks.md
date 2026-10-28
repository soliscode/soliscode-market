# Feature Implementation Design: 004 — Pre-Trade Checks

> Source: docs/system-design/features/004-pre-trade-checks/
> Status: Design complete

---

## Summary

Pre-trade checks are enforced entirely within `market-session`. Every inbound `NewOrderSingle`, `OrderCancelReplaceRequest`, and applicable RFQ message is passed through `PreTradeValidator` before a `MatchingCommand` is encoded and forwarded to the sequencer. A validation failure produces an `ExecutionReport` (`ExecType=Rejected`) or `OrderCancelReject`, resolved entirely within the session layer — nothing invalid ever reaches the matching layer.

This feature also governs the lifecycle of time-limited orders: Day/GTC cancellation at market close via `TradingScheduler`, and GTD expiry via `GtdExpiryMonitor`.

The 29-step validation pipeline is expressed as a concrete sequential method chain in `PreTradeValidator` (not polymorphic rule objects) to keep the pipeline inlineable by the JIT and avoid virtual dispatch overhead. The session layer is not on the allocation-free hot path, so `String` rejection reasons and standard Java collections are acceptable.

---

## Affected Modules

| Module | Role |
|--------|------|
| `market-session` | Primary: `PreTradeValidator`, all supporting caches and stores, `GtdExpiryMonitor` |
| `market-api` | Add `TradingMode` enum; add `TradingState` enum if not already present; extend `InstrumentConfig` accessor interface with new pre-trade fields |
| `market-app` | Wire new constructor dependencies into `PreTradeValidator`; create `TradingScheduler`, `GtdExpiryMonitor`, `OpenOrderTracker`, `PositionStore`, `DailyVolumeStore`, `FirmOpenOrderTracker`, `FirmRateLimiter`, `ShortSaleStateCache`, `ActiveRfqSet`; add `MarketConfigValidator` checks for width-bps and wash-trade-prevention constraints |

No changes to `market-matching`, `market-transport`, `market-sequencer`, `market-rfq`, or `market-marketdata`.

---

## SBE Wire Format Changes

No changes to the `MatchingCommand` (templateId=1) or `MatchingEvent` (templateId=2) SBE schemas. All pre-trade validation is resolved at the session layer before any command is encoded. The existing `MatchingCommand` fields (`commandType`, `sessionId`, `instrumentId`, `orderId`, `side`, `orderType`, `accountId`, `firmId`, `price`, `stopPrice`, `quantity`, `displayQuantity`, `minQuantity`) are sufficient.

`firmId` (field id=12, offset=21, int32) is already present in the schema to support SMP and wash-trade detection in the matching layer. `PreTradeValidator`'s WT-1 check uses `FirmRegistry` in the session layer before the command is encoded; the `firmId` field passed in the command supports matching-layer SMP (Feature 001 Rule 6) which operates after the command is forwarded.

---

## New Classes

All new classes reside in `com.soliscode.market.session` unless noted. All are annotation-free (no Spring, no QFJ, no SBE imports).

### `SessionTradingStateCache`

```java
// ConcurrentHashMap<Integer, TradingState> keyed on instrumentId
// Loaded from InstrumentRegistry config at startup
// Updated by TradingScheduler (market-app) and operator halt/suspend commands (Feature 021)
// Read by PreTradeValidator on every NOS and C/R
SessionTradingStateCache(Map<Integer, TradingState> initialStates)
TradingState get(int instrumentId)
void set(int instrumentId, TradingState state)
```

Thread affinity: `set()` called from scheduler or admin thread; `get()` called from session threads. Uses a `ConcurrentHashMap<Integer, TradingState>` — the map is small (one entry per instrument) and reads dominate. `ConcurrentHashMap` is used for safe cross-thread visibility without locking.

Note: the name `SessionTradingStateCache` is chosen deliberately to avoid collision with `InstrumentStateStore` in `market-matching` (a single-threaded, `LongHashMap`-based class owned by `InstrumentProcessor`). These are distinct classes serving the same domain concept at different layers.

### `RateLimiter` (per-session)

```java
// Token bucket for Rule R-1
// tokensPerSecond and burst capacity injected at construction
// Token state: remaining tokens and last-refill wall-clock second
// Checked inline on the session thread — no allocation
RateLimiter(int tokensPerSecond, int burst)
boolean tryConsume()  // returns true if token available; false on exhaustion
```

Token state: two `int` fields (`remainingTokens`, `lastRefillSecond`). `tryConsume()` calls `(int)(System.currentTimeMillis() / 1000)`, refills if the second has advanced, then decrements. All operations are on the session thread; no synchronization needed.

### `FirmRateLimiter`

```java
// Rule R-1F: per-firm token bucket keyed on firmId
// LongObjectHashMap<TokenBucket> — Agrona, no boxing, no per-message allocation
// Shared across sessions belonging to the same firm
FirmRateLimiter(LongObjectHashMap<FirmRateLimitConfig> firmConfigs)
boolean tryConsume(int firmId)
```

`TokenBucket` is a plain object (`remainingTokens`, `lastRefillSecond`). Cross-session access on the same `TokenBucket` requires synchronization: `synchronized (bucket)` on the `TokenBucket` instance. The firm bucket is not on the allocation-free hot path; brief lock contention is acceptable. Each `TokenBucket` is only shared across sessions in the same firm.

### `OpenOrderTracker`

```java
// Rule R-2 (resting-order count), Rule N-2 (open exposure running sum)
// Per-session: LongHashMap<Long> mapping orderId -> restingNotional
// Count is derived from map size; no separate counter needed
OpenOrderTracker(int maxRestingOrders, long maxOpenExposure)
boolean tryAddOrder(long orderId, long notional)  // returns false if count or exposure exceeded
void removeOrder(long orderId)                     // called on fill/cancel/expire event
long getExposure()
int getRestingCount()
// For cancel/replace: delta check
boolean tryReplaceOrder(long orderId, long oldNotional, long newNotional)
```

Per-session object; single-threaded access (session thread only). No synchronization needed.

### `FirmOpenOrderTracker`

```java
// Rule N-2F: per-firm aggregate open exposure
// HashMap<Integer, FirmExposureRecord> keyed on firmId
// FirmExposureRecord holds a running sum of notional across all sessions in the firm
FirmOpenOrderTracker(Map<Integer, Long> firmExposureLimits)
boolean tryAddOrder(int firmId, long notional)
void removeOrder(int firmId, long notional)
boolean tryReplaceOrder(int firmId, long oldNotional, long newNotional)
```

`FirmExposureRecord` has a single `long runningSum` field. Cross-session writes require synchronization: `synchronized (record)`. Same rationale as `FirmRateLimiter` — not on the hot path.

### `PositionStore`

```java
// Rule N-3: per-(participantId, instrumentId) position tracking
// HashMap<PositionKey, PositionRecord>
// PositionRecord: longQty, shortQty (both long)
// netQty = longQty - shortQty
PositionStore()
boolean checkAndReserveBuy(int participantId, int instrumentId, long orderQty, long maxNetLong, long maxGross)
boolean checkAndReserveSell(int participantId, int instrumentId, long orderQty, long maxNetShort, long maxGross)
void onFill(int participantId, int instrumentId, int side, long fillQty)
void resetAll()  // called at market open
```

`PositionRecord` holds `longQty` and `shortQty`. Both `checkAndReserve*` (reads) and `onFill` (writes) are `synchronized (record)`. `PositionKey` is a value object: `long positionKey = ((long) participantId << 32) | (instrumentId & 0xFFFFFFFFL)` encoded as a `long` key; use `LongObjectHashMap<PositionRecord>` for the map (Agrona, avoids boxing).

### `DailyVolumeStore`

```java
// Rule N-4: per-(participantId, instrumentId) daily volume since market open
// LongObjectHashMap<DailyVolumeRecord> keyed on composite long key
// DailyVolumeRecord: dailyCumQty, dailyCumNotional
DailyVolumeStore()
boolean checkBuy(int participantId, int instrumentId, long orderQty, long orderNotional, long maxDailyQty, long maxDailyNotional)
boolean checkSell(int participantId, int instrumentId, long orderQty, long orderNotional, long maxDailyQty, long maxDailyNotional)
void onFill(int participantId, int instrumentId, long fillQty, long fillNotional)
void resetAll()  // called at market open
```

Same `synchronized (record)` concurrency model as `PositionStore`.

### `ShortSaleStateCache`

```java
// Rule SS-2: per-instrument SSR-active flag
// LongHashMap<Boolean> keyed on instrumentId (or int[] for zero-allocation)
// Updated by MarketStateManager or external price feed integration (Feature point)
ShortSaleStateCache()
boolean isSSRActive(int instrumentId)
void setSSRActive(int instrumentId, boolean active)
```

Per-session object (loaded from config or broadcast from a feed). Single-threaded in the session layer; no synchronization needed if updates are serialized via the same `MarketStateManager` mechanism.

### `ActiveRfqSet`

```java
// Rule RF-6: per-session set of open RfqId values
// LongHashSet keyed on rfqId (Agrona, no boxing)
ActiveRfqSet()
void add(long rfqId)
boolean contains(long rfqId)
void remove(long rfqId)
```

Per-session object; single-threaded (session thread only). Updated on accepted `QuoteRequest` forward and on `RfqEvent` terminal states.

### `TokenBucket` (shared implementation for R-1 and R-1F)

```java
// Reusable token bucket; used by RateLimiter and FirmRateLimiter
// int remainingTokens, int lastRefillSecond, int capacity, int burst
TokenBucket(int tokensPerSecond, int burst)
boolean tryConsume()
```

---

## Modified Classes

### `PreTradeValidator`

Significant expansion from the current 19-step design to the full 29-step pipeline required by Feature 004.

**New constructor dependencies (delta):**

```java
public PreTradeValidator(
    InstrumentRegistry instrumentRegistry,
    LastTradePriceCache lastTradePriceCache,
    BestPriceCache bestPriceCache,
    MarketStateManager marketStateManager,
    SessionTradingStateCache sessionTradingStateCache,  // NEW — I-1, I-2
    ParticipantRegistry participantRegistry,             // NEW — A-1, A-2
    FirmRegistry firmRegistry,                           // NEW — WT-1, R-1F, N-2F
    OpenOrderTracker openOrderTracker,                   // NEW — R-2, N-2
    FirmOpenOrderTracker firmOpenOrderTracker,           // NEW — N-2F (nullable if not configured)
    PositionStore positionStore,                         // NEW — N-3 (nullable if not configured)
    DailyVolumeStore dailyVolumeStore,                   // NEW — N-4 (nullable if not configured)
    FirmRateLimiter firmRateLimiter,                     // NEW — R-1F (nullable if not configured)
    ShortSaleStateCache shortSaleStateCache,             // NEW — SS-2 (nullable if not configured)
    ActiveRfqSet activeRfqSet,                           // NEW — RF-6
    MarketProperties.PreTrade config                    // already present implicitly, now explicit
)
```

**Updated `validate()` method signature:**

```java
// For NewOrderSingle and OrderCancelReplaceRequest
ValidationResult validate(OrderContext ctx, int instrumentId, boolean isCancelReplace);

// For RFQ messages — separate entry point
ValidationResult validateRfq(RfqMessageContext rfqCtx, int instrumentId);
```

`ValidationResult` is a simple value: either `null` (valid) or a `RejectionReason(int ordRejReason, String text)` record. The method returns on the first failure (fail-fast).

**Full 29-step implementation structure (pseudocode):**

```java
ValidationResult validate(OrderContext ctx, int instrumentId, boolean isCancelReplace) {
    // Step 1: TimeInForce supported
    if (!isSupportedTif(ctx.timeInForce())) return reject(0, "Unsupported TimeInForce");
    // Step 1a: Peg TIF restriction (P-PEG-4) — if peg order
    if (ctx.isPegOrder() && isIocOrFok(ctx.timeInForce())) return reject(0, "TimeInForce not compatible with peg orders");
    // Step 2: Instrument trading mode (TM-1)
    TradingMode mode = instrumentRegistry.tradingMode(instrumentId);
    if (mode == TradingMode.RFQ) return reject(2, "Instrument is RFQ-only");
    // Step 3: Instrument trading state (I-1)
    TradingState state = sessionTradingStateCache.get(instrumentId);
    if (state == HALTED || state == SUSPENDED || state == CLOSED) return reject(2, "Instrument not available for trading");
    if (isUncrossingPhase(state)) return reject(2, "Instrument in auction uncrossing");
    // Step 4: Participant suspended (A-1)
    ParticipantRecord p = participantRegistry.get(ctx.senderCompId());
    if (p.suspended() || p.killSwitchActive()) return reject(0, "Participant suspended" / "Kill switch active");
    // Step 5: Participant authorized for symbol (A-2)
    if (!p.authorizedSymbols().isEmpty() && !p.authorizedSymbols().contains(ctx.symbol())) return reject(1, "Participant not authorized to trade this symbol");
    // Step 6: TransactTime staleness / future skew (T-1, T-2)
    if (config.transactTimeMaxAgeSeconds() > 0) { /* check */ }
    // Step 7: Trading hours (T-3)
    if (config.tradingHours() != null) { /* check MarketStateManager */ }
    // Step 8: GTD expiry (T-4)
    if (ctx.timeInForce() == GTD) { /* validate ExpireDate/ExpireTime */ }
    // Step 9: Market phase / order type (I-2)
    if (config.marketPhaseEnforcement()) { /* phase compatibility matrix */ }
    // Step 9a, 9b: Peg-specific checks (P-PEG-1, P-PEG-2)
    if (ctx.isPegOrder()) { /* peg instrument support, peg type validity */ }
    // Step 10: Duplicate ClOrdID (D-1)
    if (!isCancelReplace) { /* check orderContextStore.clOrdIdExists() */ }
    else { /* check new ClOrdID not previously used */ }
    // Step 11, 11a: Rate limits (R-1, R-1F)
    if (config.ordersPerSecond() > 0 && !rateLimiter.tryConsume()) return reject(0, "Order rate limit exceeded");
    if (firmRateLimiter != null && p.firmId() != 0 && !firmRateLimiter.tryConsume(p.firmId())) return reject(0, "Firm order rate limit exceeded");
    // Step 12: Max resting orders (R-2) — NOS only
    if (!isCancelReplace && config.maxRestingOrders() > 0 && openOrderTracker.getRestingCount() >= config.maxRestingOrders()) return reject(3, "Maximum resting orders reached");
    // Step 13: Positive price guard (P-4)
    if (isPricedOrderType(ctx.orderType()) && ctx.price() <= 0) return reject(0, "Price must be positive");
    // Step 14: Tick-size conformance (P-1)
    long tickSize = instrumentRegistry.tickSize(instrumentId);
    if (tickSize > 0) {
        if (isPricedOrderType(ctx.orderType()) && ctx.price() % tickSize != 0) return reject(0, "Price not a multiple of tick size");
        if (isStopType(ctx.orderType()) && ctx.stopPrice() % tickSize != 0) return reject(0, "Price not a multiple of tick size");
    }
    // Step 14a: Peg offset tick conformance (P-PEG-3) — if peg with non-zero offset
    // Step 15: Absolute price bounds (P-2)
    // Step 16: Price band (P-3)
    // Step 16a: Aggressiveness check (P-AGG-1) — if configured
    // Step 17: Stop price sanity (C-1)
    // Step 18-20: Quantity checks (Q-1, Q-2, Q-3)
    // Step 21: MinQty validation (Q-4)
    // Step 22: Iceberg DisplayQty (Q-5)
    // Step 23: Notional value cap (N-1)
    // Step 24, 24a: Open exposure (N-2, N-2F)
    // Step 25: Position limit (N-3)
    // Step 26: Daily volume (N-4) — NOS only
    // Step 27: Short sell marking (SS-1)
    // Step 28: Short sale price test (SS-2)
    // Step 29: Wash trade (WT-1)
    return null; // all checks passed
}
```

**Cancel/replace routing:** `FIXTranslator.translateCancelReplace()` calls `validate(..., true)`. Rules that apply only to changed fields (P-1, P-2, P-3, C-1, Q-1..Q-3, N-1) check whether the relevant field has changed before running. Rules that always apply regardless (TM-1, I-1, I-2, A-1, A-2, D-1, R-1, R-1F, T-1..T-3, T-4, N-2 delta, N-3, SS-1, SS-2, WT-1) run unconditionally. Rules that never apply to C/R (R-2, N-4) are skipped.

**Cancel exemption:** `OrderCancelRequest` does not enter `PreTradeValidator` at all. `FIXTranslator.translateCancel()` bypasses the validator entirely — only the `OrderContextStore` lookup and `pendingReplace` flag check occur.

### `ExecutionReportBuilder`

Extended to notify `OpenOrderTracker`, `FirmOpenOrderTracker`, `PositionStore`, and `DailyVolumeStore` when a fill, cancel, or expire event arrives from the matching layer.

```java
// On receiving MatchingEvent with execType=FILL or PARTIAL_FILL
openOrderTracker.removeOrder(orderId);                // or partial update
firmOpenOrderTracker.removeOrder(firmId, notional);
positionStore.onFill(participantId, instrumentId, side, fillQty);
dailyVolumeStore.onFill(participantId, instrumentId, fillQty, fillQty * fillPrice);

// On receiving MatchingEvent with execType=CANCELLED or EXPIRED
openOrderTracker.removeOrder(orderId);
firmOpenOrderTracker.removeOrder(firmId, notional);
// Position and daily volume not updated on cancel/expire — only fills count
```

The R-2 resting count decrement and N-2 exposure decrement happen before the `ExecutionReport` is dispatched to the client (per requirements), so these calls precede `FIX Session.send()`.

### `FIXTranslator`

Modified to pass `displayQuantity` (FIX tag 1138) and `minQuantity` (FIX tag 110) to `PreTradeValidator` for Q-4/Q-5 checks, and to register accepted orders into `OpenOrderTracker`:

```java
// After PreTradeValidator returns null (valid):
long notional = price * qty;
openOrderTracker.tryAddOrder(orderId, notional);  // registers for R-2 / N-2 tracking
firmOpenOrderTracker.tryAddOrder(firmId, notional);  // registers for N-2F tracking
orderContextStore.put(orderId, ctx);
// then build and forward MatchingCommand
```

Also: reads `firmId` from `ParticipantRegistry` and sets it on `OrderContext` so `ExecutionReportBuilder` can update `PositionStore`/`DailyVolumeStore` using the correct participant key.

### `GtdExpiryMonitor`

Receives a reference to `OpenOrderTracker` and `FirmOpenOrderTracker` so that when it synthesizes a `Cancel` command for an expired GTD order, it also removes the order from the exposure trackers immediately (before the `MatchingEvent` arrives). This prevents a race where the tracker still holds a stale entry between the monitor's cancel submission and the matching layer's response.

```java
// On each expiry fire:
gtdOrderIds.forEach(orderId -> {
    OrderContext ctx = orderContextStore.get(orderId);
    if (ctx != null) {
        openOrderTracker.removeOrder(orderId);
        firmOpenOrderTracker.removeOrder(ctx.firmId(), ctx.notional());
        MatchingCommand cancel = buildCancel(orderId, ctx.instrumentId());
        sessionDispatcher.send(cancel);
    }
});
```

### `OrderContextStore`

No structural change. `PreTradeValidator`'s D-1 check calls `orderContextStore.clOrdIdExists(clOrdId)` (existing secondary index `clOrdId → orderId` already supports this — presence in the map means the `ClOrdID` was used, regardless of whether the order is still open).

### `InstrumentRegistry`

Add accessor methods for the new per-instrument pre-trade fields:

```java
long tickSize(int instrumentId)
long minPrice(int instrumentId)
long maxPrice(int instrumentId)
boolean priceBandEnabled(int instrumentId)
int priceBandWidthBps(int instrumentId)
PriceBandReference priceBandReference(int instrumentId)
long minQty(int instrumentId)
long maxQty(int instrumentId)
long lotSize(int instrumentId)
TradingMode tradingMode(int instrumentId)
long minDisplayQty(int instrumentId)    // for Q-5
boolean aggressivenessEnabled(int instrumentId)  // for P-AGG-1
int aggressivenessMaxTicks(int instrumentId)
int aggressivenessMaxBps(int instrumentId)
boolean pegOrdersEnabled(int instrumentId)  // for P-PEG-1
```

### `ParticipantRegistry`

Add fields to `ParticipantRecord`:

```java
record ParticipantRecord(
    boolean suspended,
    boolean killSwitchActive,    // NEW — Rule A-1 kill switch
    Set<String> authorizedSymbols,
    int firmId,
    ParticipantRole role          // NEW — REQUESTER, DEALER, BOTH for RF-2/RF-3
)
```

### `MarketStateManager`

Extend from `AtomicBoolean` to an `AtomicReference<TradingPhase>` holding values `OPEN`, `CLOSED`, `PRE_OPEN`, `CLOSING_AUCTION`:

```java
enum TradingPhase { OPEN, CLOSED, PRE_OPEN, CLOSING_AUCTION }
// AtomicReference<TradingPhase> phase
TradingPhase getPhase()
void setPhase(TradingPhase phase)
boolean isOpen()   // convenience: phase == OPEN
```

Existing callers that read the `AtomicBoolean` (`isOpen()`) continue to work via the convenience method. `TradingScheduler` (in `market-app`) sets the phase using `setPhase()`.

### `SessionHandler`

After receiving a terminal `MatchingEvent` for an order (execType = FILL on `leavesQty=0`, CANCELLED, REJECTED, EXPIRED), call `openOrderTracker.removeOrder(orderId)` and notify `firmOpenOrderTracker` and `activeRfqSet` (for RFQ terminal events) before dispatching the execution report. This is coordinated with `ExecutionReportBuilder`.

---

## Data Flow

### NewOrderSingle Happy Path

```
FIX Client → SessionHandler.onMessage()
  → FIXTranslator.translateNewOrder()
    → InstrumentRegistry.lookup(symbol) → instrumentId
    → PreTradeValidator.validate(ctx, instrumentId, false)
        [29-step check pipeline]
        reads: SessionTradingStateCache, ParticipantRegistry, MarketStateManager,
               LastTradePriceCache, BestPriceCache, InstrumentRegistry,
               OpenOrderTracker, FirmOpenOrderTracker, PositionStore,
               DailyVolumeStore, RateLimiter, FirmRateLimiter,
               ShortSaleStateCache, FirmRegistry, OrderContextStore (D-1)
        → returns null (valid)
    → OpenOrderTracker.tryAddOrder(orderId, notional)
    → FirmOpenOrderTracker.tryAddOrder(firmId, notional)
    → OrderContextStore.put(orderId, ctx)
    → encode MatchingCommand onto pre-allocated UnsafeBuffer
    → SessionDispatcher.send(buffer)
  → [matching layer processes command]
  → SpscArrayQueue delivers MatchingEvent to SessionHandler
  → ExecutionReportBuilder.build(event, ctx)
    → updates OpenOrderTracker, FirmOpenOrderTracker, PositionStore, DailyVolumeStore
    → sends FIX ExecutionReport to client
```

### NewOrderSingle Rejection Path

```
FIX Client → SessionHandler.onMessage()
  → FIXTranslator.translateNewOrder()
    → PreTradeValidator.validate(ctx, instrumentId, false)
        → returns RejectionReason(ordRejReason, text)
    → FIXTranslator builds ExecutionReport(ExecType=Rejected, OrdStatus=Rejected)
    → SessionHandler sends ExecutionReport to client
    [nothing forwarded to matching layer; OrderContextStore not updated]
```

### GTD Expiry Flow

```
GtdExpiryMonitor thread (T11) wakes at next expiry time
  → iterate expired orders
  → for each: OpenOrderTracker.removeOrder(), FirmOpenOrderTracker.removeOrder()
  → encode Cancel MatchingCommand
  → SessionDispatcher.send(buffer)
[matching layer cancels order]
[MatchingEvent(CANCELLED) arrives on SPSC]
  → ExecutionReportBuilder: sends ExecType=Expired to client (ExecType=C)
  → Note: OpenOrderTracker already decremented; double-decrement is prevented
    by GtdExpiryMonitor's pre-removal (the SPSC handler checks orderId exists before decrementing)
```

### Market Close (Day/GTC Cancellation)

```
TradingScheduler (market-app, @Scheduled)
  → MarketStateManager.setPhase(CLOSED)
  → for each active session:
      → SessionDispatcher.send(CancelAll(sessionId))
  → SessionTradingStateCache.set(all instruments, CLOSED)
[Matching layer processes CancelAll]
[MatchingEvents(CANCELLED) arrive per resting order on SPSC queues]
  → ExecutionReportBuilder dispatches ExecType=Cancelled to each client
```

---

## Configuration

All new configuration keys live under `market.pre-trade.*` and `market.instruments[*].*`.

### Global Pre-Trade Configuration (`market.pre-trade.*`)

| Key | Type | Default | Purpose |
|-----|------|---------|---------|
| `transact-time-max-age-seconds` | int | (absent) | T-1/T-2: enable and set max staleness/future skew |
| `trading-hours.open` | UTC time | (absent) | T-3: market open time (inclusive) |
| `trading-hours.close` | UTC time | (absent) | T-3: market close time (exclusive) |
| `trading-hours.timezone` | ZoneId string | `UTC` | T-3: timezone for open/close cron |
| `max-gtd-days` | int | (absent) | T-4: how many calendar days ahead (venue zone) a GTD expiry may fall; beyond it the order is rejected, `OrdRejReason=11`. `PreTradeProperties.maxGtdDays` → `PreTradeValidator.setMaxGtdDays` (T-0236) |
| `rate-limit.orders-per-second` | int | (absent) | R-1: per-session token bucket capacity |
| `rate-limit.burst` | int | (absent) | R-1: one-time burst tokens |
| `rate-limit.firm-orders-per-second` | int | (absent) | R-1F: global per-firm rate limit default |
| `max-resting-orders` | int | (absent) | R-2: per-session concurrent resting order cap |
| `max-order-notional` | long | (absent) | N-1: per-order notional cap |
| `max-open-exposure` | long | (absent) | N-2: per-session running notional cap |
| `max-firm-open-exposure` | long | 0 (disabled) | N-2F: per-firm aggregate notional cap default |
| `max-net-long-position` | long | (absent) | N-3: net long position cap |
| `max-net-short-position` | long | (absent) | N-3: net short position cap |
| `max-gross-position` | long | (absent) | N-3: gross position cap |
| `max-daily-qty` | long | (absent) | N-4: daily volume cap |
| `max-daily-notional` | long | (absent) | N-4: daily notional cap |
| `stop-price-sanity` | boolean | false | C-1: enable stop price direction check |
| `short-sell-enforcement` | boolean | false | SS-1: enable short sell locate check |
| `sell-short-exempt-requires-market-maker` | boolean | false | SS-1: when true, Side=6 (SellShortExempt) orders require `is-market-maker=true` on the session. Startup WARN emitted when `short-sell-enforcement=true` and this is `false` |
| `ssr-enforcement` | boolean | false | SS-2: enable short sale price test |
| `ssr-no-bid-action` | enum | `REJECT` | `REJECT` or `SKIP`. Controls behavior when SSR is enabled but no best bid is available in `BestPriceCache`. `REJECT`: reject the order. `SKIP`: skip the SSR check with WARN log |
| `firm-level-smp` | boolean | false | WT-1: enable firm-level wash trade check |
| `market-phase-enforcement` | boolean | false | I-2: enable phase/order-type matrix |
| `aggressiveness.skip-during-auctions` | boolean | true | P-AGG-1: skip aggressiveness check during non-CONTINUOUS trading states (prevents stale best-price rejections during auctions) |
| `position-limit-scope` | enum | `SESSION` | `SESSION` or `FIRM`. Controls whether N-3 position limits are keyed by `(sessionId, instrumentId)` or `(firmId, instrumentId)`. When `FIRM`, `PositionStore` aggregates across all sessions sharing a firm |
| `session.clordid-dedup-window-hours` | int | 24 | D-1: ClOrdID deduplication lookback window |

### Per-Firm Configuration (YAML `market.participants[*].*` or JDBC `market_firm_config`)

| Key | Type | Default | Purpose |
|-----|------|---------|---------|
| `max-firm-open-exposure` | long | inherits global | N-2F per-firm override; 0 = no limit |
| `max-orders-per-second` | int | inherits global | R-1F per-firm override; 0 = no limit |
| `max-order-notional` | long | inherits global | N-1/RF-N-1D per-firm override; 0 = no cap |

### Per-Instrument Configuration (`market.instruments[*].*`)

| Key | Type | Default | Purpose |
|-----|------|---------|---------|
| `tick` | decimal string | required | P-1: tick size, e.g. `"0.01"`, at most 9 decimals (ADR 046) |
| `lowest-price` | decimal string | (absent) | P-2: optional minimum price bound |
| `highest-price` | decimal string | (absent) | P-2: optional maximum price bound |
| `price-band.enabled` | boolean | false | P-3: enable price band |
| `price-band.reference` | `LAST_TRADE` / `BEST_OPPOSITE` | `LAST_TRADE` | P-3: reference price source |
| `price-band.width-bps` | int ≥ 1 | required when enabled | P-3: band width in basis points |
| `min-qty` | long | (absent) | Q-1: optional minimum order quantity |
| `max-qty` | long | (absent) | Q-2: optional maximum order quantity |
| `lot-size` | long | (absent) | Q-3: optional lot size |
| `min-display-qty` | long | (absent) | Q-5: minimum iceberg display quantity |
| `aggressiveness.enabled` | boolean | false | P-AGG-1: enable aggressiveness check |
| `aggressiveness.max-ticks` | int | (absent) | P-AGG-1: ticks past best opposing price |
| `aggressiveness.max-bps` | int | (absent) | P-AGG-1: bps past best opposing price |
| `peg-orders.enabled` | boolean | false | P-PEG-1: enable peg orders |
| `trading-mode` | `ORDER` / `RFQ` / `BOTH` | `ORDER` | TM-1: instrument execution mode |
| `rfq.dealers` | list of SenderCompID | (absent) | RF-4: per-instrument dealer allowlist |
| `rfq.tick-size-enforcement` | enum | `ENABLED` | `ENABLED` or `DISABLED`. Controls whether P-1 tick-size check applies to RFQ quote prices. Allows venues to accept off-tick quotes in RFQ while enforcing ticks on CLOB |
| `rfq.min-qty` | long | (absent) | RF-5: RFQ-specific minimum quantity override (if absent, inherits CLOB `min-qty`) |
| `rfq.max-qty` | long | (absent) | RF-5: RFQ-specific maximum quantity override (if absent, inherits CLOB `max-qty`) |
| `rfq.lot-size` | long | (absent) | RF-5: RFQ-specific lot size override (if absent, inherits CLOB `lot-size`) |
| `max-resting-orders` | int | (absent) | R-2: per-symbol resting order cap |

### `MarketConfigValidator` additions (`market-app`)

Two new startup validation checks:

1. **Price band width-bps range:** If any `market.instruments[*].price-band.enabled=true` and the corresponding `width-bps < 1`, fail with: `"Price band width-bps must be ≥ 1; zero-width band is not permitted (disable price-band instead)"`.

2. **Wash-trade-prevention requires SMP:** If `market.pre-trade.firm-level-smp=true` and `market.matching.self-match-prevention=NONE`, fail with: `"ConfigurationException: wash-trade-prevention requires self-match-prevention != NONE"`.

---

## Error Handling

| Condition | Behavior |
|-----------|----------|
| First validation failure (NOS) | `ExecType=Rejected, OrdStatus=Rejected`, `OrdRejReason` per rule, `Text` per rule. Processing stops at first failure. Nothing forwarded to matching layer. |
| Cancel/replace validation failure | `OrderCancelReject`, `CxlRejReason` per rule, `CxlRejResponseTo=2`. |
| `OrderCancelRequest` | Bypasses `PreTradeValidator` entirely. Only `OrderContextStore` lookup and `pendingReplace` flag check. |
| Price band `width-bps=0` at startup | `MarketConfigValidator` fails process startup before any session opens. |
| `wash-trade-prevention=ENABLED` with `self-match-prevention=NONE` | `MarketConfigValidator` fails process startup with `ConfigurationException`. |
| No reference price for price band (cold start) | Check skipped; order accepted. If `ReferencePriceStore` loaded a persisted reference at startup, that is used instead. |
| No reference price for N-1 market order (no collar configured) | N-1 skipped for that order. |
| No reference price for N-1 market order (collar configured but no reference) | N-1 skipped; matching layer rejects via Feature 001 Rule 9 collar fallback. |
| No reference price for C-1 stop price sanity | Check skipped; order accepted. |
| `OpenOrderTracker` or `FirmOpenOrderTracker` entry missing on fill/cancel event | Log WARN and continue. The matching layer is the authority for order state; the tracker is a session-layer approximation. Missing entries do not affect matching correctness. |
| `RateLimiter` exhaustion | `ExecType=Rejected, OrdRejReason=0, Text="Order rate limit exceeded"`. Not `BusinessMessageReject`. |
| `FirmRateLimiter` exhaustion | `ExecType=Rejected, OrdRejReason=0, Text="Firm order rate limit exceeded"`. |
| Instrument state = `OPENING_AUCTION` or `CLOSING_AUCTION` uncrossing | All messages including `OrderCancelRequest` rejected with `OrdRejReason=2, Text="Instrument in auction uncrossing"`. This is the one exception to the cancel-exempt rule. |

---

## Acceptance Criteria Mapping

The 139 ACs from requirements.md map to `PreTradeValidator` unit tests and a small set of integration tests. Key mappings:

| AC Group | Java Test Class | Scope |
|----------|----------------|-------|
| AC-PT-01..09 (P-1, P-2, P-3, P-4) | `PreTradeValidatorPriceRuleTest` | Unit |
| AC-PT-10 (P-3 BEST_OPPOSITE) | `PreTradeValidatorPriceRuleTest` | Unit |
| AC-PT-11..14 (Q-1..Q-3) | `PreTradeValidatorQuantityRuleTest` | Unit |
| AC-PT-15..20 (T-1..T-4) | `PreTradeValidatorTimingRuleTest` | Unit |
| AC-PT-21..24 (TIF lifecycle) | `TradingSchedulerTest`, `GtdExpiryMonitorTest` | Integration |
| AC-PT-25 (TIF unsupported) | `PreTradeValidatorTifTest` | Unit |
| AC-PT-26..27 (cancel/replace) | `PreTradeValidatorCancelReplaceTest` | Unit |
| AC-PT-28 (no config = no rejection) | `PreTradeValidatorNoConfigTest` | Unit |
| AC-PT-29..35 (I-1, I-2) | `PreTradeValidatorInstrumentStateTest` | Unit |
| AC-PT-36..38 (A-1 suspension) | `PreTradeValidatorParticipantTest` | Unit |
| AC-PT-39..41 (A-2 authorization) | `PreTradeValidatorParticipantTest` | Unit |
| AC-PT-42..47 (D-1 duplicate ClOrdID) | `PreTradeValidatorDuplicateClOrdIdTest` | Unit |
| AC-PT-48..50 (R-1 rate limit) | `RateLimiterTest`, `PreTradeValidatorRateLimitTest` | Unit |
| AC-PT-51..53 (R-2 resting count) | `OpenOrderTrackerTest`, integration | Unit + Integration |
| AC-PT-54..57a (N-1 notional) | `PreTradeValidatorNotionalTest` | Unit |
| AC-PT-58..60, NR-1 (N-2 exposure) | `OpenOrderTrackerTest` | Unit + Integration |
| AC-PT-61..64 (N-3 position) | `PositionStoreTest` | Unit + Integration |
| AC-PT-65..67 (N-4 daily volume) | `DailyVolumeStoreTest` | Unit + Integration |
| AC-PT-68..71d (C-1 stop sanity) | `PreTradeValidatorStopPriceTest` | Unit |
| AC-PT-72..74 (SS-1 short sell) | `PreTradeValidatorShortSellTest` | Unit |
| AC-PT-75..77 (SS-2 SSR) | `PreTradeValidatorShortSellTest` | Unit |
| AC-PT-78..80 (WT-1 wash trade) | `PreTradeValidatorWashTradeTest` | Unit |
| AC-PT-81..103 (RF-1..RF-6, TM-1) | `PreTradeValidatorRfqTest` | Unit |
| AC-PT-104..109 (persisted reference prices) | `PreTradeValidatorReferencePriceTest` | Unit |
| AC-PT-110 (config validation) | `MarketConfigValidatorTest` | Unit |
| AC-PT-111..116 (N-2F firm exposure) | `FirmOpenOrderTrackerTest` | Unit + Integration |
| AC-PT-117..123 (P-PEG-1..P-PEG-4) | `PreTradeValidatorPegTest` | Unit |
| AC-PT-124..127 (R-1F firm rate) | `FirmRateLimiterTest` | Unit |
| AC-PT-128..131 (RF-N-1D dealer notional) | `PreTradeValidatorRfqTest` | Unit |
| AC-PT-132..134 (RF-N-3 dealer position) | `PreTradeValidatorRfqTest` | Integration |
| AC-PT-138 (unknown symbol) | `FIXTranslatorNewOrderTest`, `PreTradeCheckSystemTest#unknownSymbolRejected` | Unit + System |
| AC-PT-139 (HandlInst != 1) | `FIXTranslatorNewOrderTest`, `PreTradeCheckSystemTest#handlInstNonAutomatedRejected` | Unit + System |
| AC-PT-140 (unsupported TIF) | `PreTradeValidatorTifTest`, `PreTradeCheckSystemTest#unsupportedTimeInForceRejected` | Unit + System |
| AC-PT-141 (Text in tag 58) | `PreTradeCheckSystemTest#rejectionTextPresentInTag58` | System (cross-cutting) |
| AC-PT-142 (Price required for limit/IOC/FOK/StopLimit) | `PreTradeValidatorPriceRuleTest` (new branch), already covered by `NewOrderSystemTest#limitOrderMissingPriceRejected` | Unit + System |
| AC-PT-143 (Market + MinQty rejected) | `PreTradeValidatorTifTest` step-21 branch, `MinQtyOrderSystemTest#marketOrderWithMinQtyRejected` | Unit + System |
| AC-PT-144 (FOK + MinQty rejected) | `PreTradeValidatorTifTest` step-21 branch, `MinQtyOrderSystemTest#fokWithMinQtyRejected` | Unit + System |

The AC-PT-29..35 tests for I-1/I-2 use `SessionTradingStateCache` as the test subject: a `SessionTradingStateCache` instance is created with a known initial state, passed into `PreTradeValidator`, and the validator's response to each instrument state is asserted.

---

## Concurrency Notes

All pre-trade state is owned by the session thread (T1) for the session that initiated the request, with these exceptions:

### Cross-session shared state (requires synchronization)

| Shared State | Synchronization Mechanism | Rationale |
|-------------|--------------------------|-----------|
| `FirmRateLimiter.TokenBucket` (per firm) | `synchronized (bucket)` | Multiple session threads in the same firm share a bucket; brief contention is acceptable (not hot path) |
| `FirmOpenOrderTracker.FirmExposureRecord` (per firm) | `synchronized (record)` | Same rationale |
| `PositionStore.PositionRecord` (per participantId+instrumentId) | `synchronized (record)` | Both pre-trade check (read) and fill-notification update (write) must be atomic together |
| `DailyVolumeStore.DailyVolumeRecord` (per participantId+instrumentId) | `synchronized (record)` | Same as PositionStore |
| `SessionTradingStateCache` (all sessions read; scheduler writes) | `ConcurrentHashMap<Integer, TradingState>` | Small map; reads dominate; `ConcurrentHashMap` provides sufficient visibility |
| `MarketStateManager` (all sessions read; scheduler writes) | `AtomicReference<TradingPhase>` | Atomic reference for safe cross-thread visibility |
| `ParticipantRegistry` (read-only after startup; kill switch flag exception) | Kill switch flag: `volatile boolean` on `ParticipantRecord` | Kill switch can be set by admin thread at runtime; volatile ensures visibility without locking |

### Per-session state (no synchronization needed)

`LastTradePriceCache`, `BestPriceCache`, `OrderContextStore`, `OpenOrderTracker`, `RateLimiter`, `ShortSaleStateCache`, `ActiveRfqSet` — all are owned by a single session thread.

### `GtdExpiryMonitor` thread (T11)

The monitor thread synthesizes `Cancel` commands on T11 and pre-decrements `OpenOrderTracker` (per-session). `OpenOrderTracker` is owned by the session thread, so calls from T11 create a data race. Resolution: `GtdExpiryMonitor` does **not** call `OpenOrderTracker.removeOrder()` directly. Instead, the pre-decrement happens when the `MatchingEvent(CANCELLED)` arrives on the session's SPSC queue and is processed by `ExecutionReportBuilder` on T1. `GtdExpiryMonitor` only enqueues the Cancel command. The SPSC queue provides the happens-before relationship needed for correct visibility.

### `TradingScheduler` thread (`market-app`)

`TradingScheduler` calls `MarketStateManager.setPhase()` (atomic), `SessionTradingStateCache.set()` (ConcurrentHashMap), and `DailyVolumeStore.resetAll()` (synchronized per record) from the scheduler thread. All of these are safe with the mechanisms above.

### `PositionStore` and `DailyVolumeStore` — fill-notification update path

Fill notifications arrive on the session thread (T1) via the SPSC outbound queue from the matching thread. When two sessions belonging to the same firm receive fills simultaneously on different T1 threads, they may both call `PositionStore.onFill()` concurrently on a shared `PositionRecord`. The `synchronized (record)` guard on `PositionRecord` and `DailyVolumeRecord` provides compound atomicity. Contention is rare (cross-session same-firm simultaneous fills on the same instrument) and the session layer is not the hot path.

---

## Dependencies on Other Features

| Feature | Dependency |
|---------|-----------|
| Feature 001 — CLOB Matching Engine | `PreTradeValidator` relies on `LastTradePriceCache` being populated by `ExecutionReportBuilder` from fill events. Feature 001's price collar configuration is used by N-1 market order reference price resolution. Pool sizing validation (`max-resting-orders` vs `order-state-pool-size`) is enforced by `MarketConfigValidator`. |
| Feature 005 — FIX Session | `FIXTranslator` is the caller of `PreTradeValidator`. `OrderContextStore` secondary index (clOrdId→orderId) is defined in Feature 005. D-1 duplicate detection relies on that index. |
| Feature 007 — Stop Order Trigger | C-1 stop price sanity check uses `LastTradePriceCache.clobLastPx`. Stop triggers (synthetic `MatchingCommand`s from the matching layer) are exempt from `PreTradeValidator` — they enter the sequencer queue directly from `StopList.checkTriggers()` without passing through the session layer. |
| Feature 008 — Cancel-on-Disconnect | Market close (`TradingScheduler.marketClose()`) reuses the cancel-on-disconnect `CancelAll(sessionId)` command type; no new command needed. |
| Feature 009 — Persistence | `ReferencePriceStore` loads persisted reference prices into `LastTradePriceCache` at startup before event-log catch-up (ADR 012). Event-log catch-up fills override persisted values. D-1 deduplication registry is rebuilt from `OrderContextStore` on startup (Topology B/C). |
| Feature 011 — RFQ Engine | RF-1..RF-6 and RF-N rules validate RFQ messages before they reach the RFQ engine. `ActiveRfqSet` is updated from `RfqEvent` terminal state notifications. |
| Feature 016 — Market Phases and Auctions | `SessionTradingStateCache` (session layer) mirrors the per-instrument `TradingState` managed by `InstrumentStateStore` (matching layer). Feature 016's `TradingScheduler` extensions and circuit breaker update `SessionTradingStateCache` via the admin/scheduler path. I-1 and I-2 read from `SessionTradingStateCache`. The full 10-state model (CLOSED, PRE_OPEN, OPENING_AUCTION, CONTINUOUS, INTRADAY_AUCTION, PRE_CLOSE, CLOSING_AUCTION, POST_CLOSE, HALTED, SUSPENDED) must be handled; the I-2 phase/order-type matrix in requirements.md is the specification. |
| Feature 018 — Pre-Trade Risk Limits | N-1..N-4 and N-2F are the "pre-trade risk limits" from Feature 018's specification. The `PositionStore`, `DailyVolumeStore`, `FirmOpenOrderTracker`, and `FirmRateLimiter` classes defined here are the implementations that Feature 018 depends on. |
| Feature 019 — Fat-Finger Protection | N-1 (notional value cap) is the per-order fat-finger check. `max-order-notional` config key is shared with Feature 019. |
| Feature 020 — Kill Switch | A-1 reads `ParticipantRecord.killSwitchActive` flag. Feature 020 sets this flag via the admin API. |
| Feature 023 — Iceberg Orders | Q-5 (`DisplayQty` validation) and `minDisplayQty` per instrument are prerequisites for Feature 023. |
| Feature 024 — Minimum Quantity Orders | Q-4 (`MinQty` validation) is a prerequisite for Feature 024. |
| Feature 025 — Peg Orders | P-PEG-1..P-PEG-4 are prerequisites for Feature 025. `peg-orders.enabled` per instrument and peg type/offset validation must be implemented here. |
| Feature 027 — Rate Limiting | Feature 004 Rule R-1 implements the base token bucket. Feature 027 extends with firm-level aggregation and OTR monitoring. The `RateLimiter` and `FirmRateLimiter` classes defined here are shared; Feature 027 adds `OTRMonitor` and firm-level aggregation on top. When Feature 027 is deployed, its rate limits supersede R-1; R-1 remains as a base guard. |

---

## Change Log

| Change | Reason |
|--------|--------|
| Renamed `InstrumentStateStore` to `SessionTradingStateCache` in the New Classes section (class definition, constructor signature, thread-affinity note) | CM-16: avoid name collision with `InstrumentStateStore` in `market-matching`, which is a different class (single-threaded, `LongHashMap`-based, owned by `InstrumentProcessor`). The session-layer class is a cache that mirrors matching-layer state and has different threading characteristics (`ConcurrentHashMap` vs single-threaded). |
| Updated `PreTradeValidator` constructor parameter from `instrumentStateStore` to `sessionTradingStateCache` with updated type annotation comment | CM-16: consistent rename throughout modified classes section. |
| Updated Step 3 pseudocode in `validate()` from `instrumentStateStore.get(instrumentId)` to `sessionTradingStateCache.get(instrumentId)` | CM-16: pseudocode must reflect the renamed field. |
| Updated NewOrderSingle happy path data flow: changed `InstrumentStateStore` to `SessionTradingStateCache` in the reads list | CM-16: data flow diagram must use the correct class name. |
| Updated Market Close data flow: changed `InstrumentStateStore.set(all instruments, CLOSED)` to `SessionTradingStateCache.set(all instruments, CLOSED)` | CM-16: data flow diagram must use the correct class name. |
| Updated Concurrency Notes table: renamed `InstrumentStateStore` row to `SessionTradingStateCache` | CM-16: concurrency table must use the correct class name. |
| Updated TradingScheduler concurrency note: changed `InstrumentStateStore.set()` to `SessionTradingStateCache.set()` | CM-16: narrative text must use the correct class name. |
| Updated Feature 016 dependency note: clarified that `SessionTradingStateCache` (session layer) mirrors `InstrumentStateStore` (matching layer) and is the distinct class being updated by Feature 016 | CM-16: dependency section must accurately describe the two-class architecture. |
| Added clarifying note in AC Mapping section explaining that AC-PT-29..35 tests use `SessionTradingStateCache` as the test subject | CM-16: test class naming guidance updated to reflect the rename. |
