# Feature Implementation Design: 027 — Capacity Management / Rate Limiting

> Source: docs/system-design/features/027-rate-limiting/
> Status: Requirements and design complete.

---

## Summary

Feature 027 introduces weight-based token-bucket rate limiting to the session layer, replacing the simple per-second counter from Feature 004 Rule R-1. It adds: a per-session `WeightedTokenBucket` with configurable capacity and continuous refill; an optional per-firm `FirmTokenBucket` shared across sessions belonging to the same firm; a configurable warning threshold delivered via FIX `TradingSessionStatus`; and an `OrderToTradeMonitor` implementing a rolling-window order-to-trade ratio check. All enforcement runs at step 11 of `PreTradeValidator` and is confined entirely to `market-session`. No changes to `market-matching`, `market-api`, or the SBE wire format are needed.

---

## Affected Modules

| Module | Change type | Reason |
|--------|-------------|--------|
| `market-session` | New classes; modify `PreTradeValidator`, `SessionHandler` | Rate limit logic, OTR monitoring, warning notifications |
| `market-app` | Modify config binding (`MarketProperties`) | Bind `market.rate-limit.*` config; wire `RateLimitChecker` and `FirmTokenBucketRegistry` into `PreTradeValidator` |

No changes to `market-api`, `market-matching`, `market-transport`, or any other module.

---

## SBE Wire Format Changes

None. Rate limiting is enforced before any command reaches the sequencer or the matching layer. The existing MatchingCommand (templateId=1, 72 bytes) and MatchingEvent (templateId=2, 52 bytes) schemas are unchanged.

---

## New Classes

All classes live in `com.soliscode.market.session` and are annotation-free. All DI wiring happens in `market-app`.

### `WeightedTokenBucket`

A single-threaded (session-scoped) token bucket with continuous fractional refill.

```java
// Lives in: com.soliscode.market.session
// Thread: session QFJ thread (T1) -- no synchronization needed
public class WeightedTokenBucket {
    private final double capacity;
    private final double refillPerSecond;
    private double tokens;
    private long lastRefillNanos;

    public WeightedTokenBucket(double capacity, double refillPerSecond) { ... }

    /** Returns true and deducts weight if tokens >= weight; otherwise returns false (no deduction). */
    public boolean tryConsume(double weight) { ... }

    /** Adds weight tokens back (called when firm bucket rejects after session bucket passed). */
    public void refund(double weight) { ... }

    /** Returns current token count as a percentage of capacity (0–100). */
    public double utilizationPct() { ... }

    private void refill() {
        long now = System.nanoTime();
        long elapsed = now - lastRefillNanos;
        double toAdd = elapsed * refillPerSecond / 1_000_000_000.0;
        tokens = Math.min(capacity, tokens + toAdd);
        lastRefillNanos = now;
    }
}
```

**Allocation:** Constructor allocates once at session Logon. `tryConsume` and `refund` are allocation-free. The session layer is not on the allocation-free hot path (N-03 does not apply here), but there is no reason to allocate on each call.

**Note on `warningFiredThisCycle` flag:** This flag is maintained inside `WeightedTokenBucket`. It is set to `true` when a warning is sent and reset to `false` when `utilizationPct()` returns >= `warningThresholdPct`. The flag is read and written only from the session QFJ thread — no synchronization needed.

```java
// Additional state in WeightedTokenBucket:
private boolean warningFiredThisCycle = false;

public boolean shouldFireWarning(double thresholdPct) {
    if (utilizationPct() < thresholdPct && !warningFiredThisCycle) {
        warningFiredThisCycle = true;
        return true;
    }
    if (utilizationPct() >= thresholdPct) {
        warningFiredThisCycle = false;
    }
    return false;
}
```

---

### `FirmTokenBucket`

A thread-safe token bucket for firm-level aggregate rate limiting. Multiple session threads (one per FIX session) belonging to the same firm may call `tryConsume` concurrently.

```java
// Lives in: com.soliscode.market.session
// Thread: any session QFJ thread (T1); synchronized for thread safety
public class FirmTokenBucket {
    private final double capacity;
    private final double refillPerSecond;
    private double tokens;
    private long lastRefillNanos;

    public FirmTokenBucket(double capacity, double refillPerSecond) { ... }

    /** Thread-safe: synchronized on this. Returns true and deducts if tokens >= weight. */
    public synchronized boolean tryConsume(double weight) { ... }

    /** Thread-safe: synchronized on this. Refunds weight tokens. */
    public synchronized void refund(double weight) { ... }
}
```

**Synchronization rationale:** The critical section contains two arithmetic operations plus a `System.nanoTime()` call — sub-microsecond duration. Contention is bounded by the number of sessions per firm sending messages simultaneously. A `synchronized` block avoids the complexity of CAS retry loops and matches the pattern used for `PositionStore` and `DailyVolumeStore` in Feature 004 (see market-session.md §5 pattern).

---

### `FirmTokenBucketRegistry`

Manages the map of firm buckets. Created once at startup; one entry per firm. Firm buckets persist across session reconnects (Rule AC-RL-26).

```java
// Lives in: com.soliscode.market.session
// Thread: read from session threads (T1); populated at startup only
public class FirmTokenBucketRegistry {
    // ConcurrentHashMap for safe concurrent reads from multiple session threads.
    // Entries are added only at startup (or on first Logon for a new firm); never removed.
    private final ConcurrentHashMap<Integer, FirmTokenBucket> buckets = new ConcurrentHashMap<>();

    /** Returns the bucket for firmId, or null if firm-level limiting is not configured. */
    public FirmTokenBucket bucketFor(int firmId) { ... }

    /** Called at startup / first Logon for a firm. */
    public void register(int firmId, FirmTokenBucket bucket) { ... }
}
```

**Lifecycle:** `FirmTokenBucketRegistry` is instantiated by `market-app` at startup. It is populated with one `FirmTokenBucket` per configured firm before any session threads start. The session thread looks up the bucket by `firmId` (obtained from `ParticipantRegistry`) on each message.

---

### `MessageWeightTable`

Immutable lookup table mapping FIX `MsgType` string to consumption weight (`double`). Loaded at startup from `market.rate-limit.weight.*` config. Session-level messages (Logon, Logout, Heartbeat, ResendRequest, SequenceReset) are never added.

```java
// Lives in: com.soliscode.market.session
// Thread: read from session threads (T1); immutable after construction
public class MessageWeightTable {
    // Loaded from config; msgTypes not present default to 0.0 (exempt)
    private final Map<String, Double> weights;

    public double weightFor(String msgType) {
        return weights.getOrDefault(msgType, 0.0);
    }
}
```

**MsgType keys registered:**

| FIX MsgType | Config key suffix |
|-------------|------------------|
| `D` (NewOrderSingle) | `new-order` |
| `F` (OrderCancelRequest) | `cancel` |
| `G` (OrderCancelReplaceRequest) | `cancel-replace` |
| `R` (QuoteRequest) | `quote-request` |
| `S` (Quote) | `quote` |
| `AJ` (QuoteResponse) | `quote-response` |
| `Z` (QuoteCancel) | `quote-cancel` |

---

### `OrderToTradeMonitor`

Per-session rolling-window order-to-trade ratio tracker. Uses a circular buffer of second-granularity slots. Pre-allocated at session Logon; no per-message allocation.

```java
// Lives in: com.soliscode.market.session
// Thread: session QFJ thread (T1) -- no synchronization needed
public class OrderToTradeMonitor {
    private final int windowSeconds;
    private final long[] orderSlots;   // pre-allocated; size = windowSeconds
    private final long[] tradeSlots;   // pre-allocated; size = windowSeconds
    private int currentSlotIndex;
    private long lastSlotEpochSecond;

    public OrderToTradeMonitor(int windowSeconds) { ... }

    /** Called when a NOS/Cancel/CancelReplace passes all pre-trade checks and is forwarded. */
    public void recordOrder() { ... }

    /** Called when ExecType=Fill or ExecType=PartialFill arrives for this session. */
    public void recordTrade() { ... }

    /** Returns current ratio. Returns Double.POSITIVE_INFINITY if tradeCount == 0. */
    public double currentRatio() { ... }

    private void advanceSlots() {
        long nowSecond = System.currentTimeMillis() / 1000;
        long elapsed = nowSecond - lastSlotEpochSecond;
        if (elapsed <= 0) return;
        for (int i = 1; i <= Math.min(elapsed, windowSeconds); i++) {
            int idx = (currentSlotIndex + i) % windowSeconds;
            orderSlots[idx] = 0;
            tradeSlots[idx] = 0;
        }
        currentSlotIndex = (int)((currentSlotIndex + elapsed) % windowSeconds);
        lastSlotEpochSecond = nowSecond;
    }
}
```

**`recordTrade()` call site:** `ExecutionReportBuilder.build()` already processes fill events on the session thread. When `event.execType()` is `PartialFill` or `Fill`, `ExecutionReportBuilder` calls `session.otrMonitor().recordTrade()` after updating fill tracking fields. This keeps OTR counter updates co-located with fill processing and on the correct thread.

---

### `RateLimitChecker`

Orchestrates all rate-limit logic: session bucket check, firm bucket check, session bucket refund on firm rejection, warning threshold notification, and OTR check. Called from `PreTradeValidator` at step 11.

```java
// Lives in: com.soliscode.market.session
// Thread: session QFJ thread (T1)
public class RateLimitChecker {
    private final MessageWeightTable weightTable;
    private final FirmTokenBucketRegistry firmBucketRegistry;
    private final boolean firmBucketEnabled;
    private final Double warningThresholdPct;   // null = disabled
    private final Double otrMaxRatio;           // null = disabled
    private final OtrAction otrAction;          // MONITOR or REJECT

    public RateLimitChecker(
        MessageWeightTable weightTable,
        FirmTokenBucketRegistry firmBucketRegistry,
        boolean firmBucketEnabled,
        Double warningThresholdPct,
        Double otrMaxRatio,
        OtrAction otrAction
    ) { ... }

    /**
     * Applies rate limit checks at PreTradeValidator step 11.
     *
     * @param msgType     FIX MsgType string (e.g. "D", "F", "G")
     * @param sessionCtx  per-session rate-limit state (bucket, OTR monitor, warning flag)
     * @param firmId      integer firmId from ParticipantRegistry; 0 = no firm
     * @return null if check passes; rejection reason string if rejected
     */
    public String check(String msgType, SessionRateLimitContext sessionCtx, int firmId) { ... }
}
```

**`OtrAction` enum:** Defined in `market-session` (annotation-free):

```java
public enum OtrAction { MONITOR, REJECT }
```

---

### `SessionRateLimitContext`

Holds per-session rate-limit state: the session token bucket and the OTR monitor. Created at Logon; discarded at Logout/disconnect. Owned exclusively by the session's QFJ thread.

```java
// Lives in: com.soliscode.market.session
// Thread: session QFJ thread (T1) -- no synchronization needed
public class SessionRateLimitContext {
    private final WeightedTokenBucket tokenBucket;   // null if no rate limit configured
    private final OrderToTradeMonitor otrMonitor;    // null if OTR not configured

    public SessionRateLimitContext(
        WeightedTokenBucket tokenBucket,
        OrderToTradeMonitor otrMonitor
    ) { ... }

    public WeightedTokenBucket tokenBucket() { return tokenBucket; }
    public OrderToTradeMonitor otrMonitor() { return otrMonitor; }
}
```

This object is stored as a field on `SessionHandler` (one per FIX session) and passed into `RateLimitChecker.check()` on each validated message.

---

## Modified Classes

### `PreTradeValidator` (market-session)

**Current state:** Step 11 uses a placeholder `RateLimiter` implementing simple per-second counting (Feature 004 Rule R-1). The constructor signature (see market-session.md §5.4) currently takes `InstrumentRegistry`, `LastTradePriceCache`, `BestPriceCache`, and `MarketStateManager`.

**Changes:**
1. Add `RateLimitChecker rateLimitChecker` as a constructor parameter.
2. At step 11, replace the old `RateLimiter` call with `rateLimitChecker.check(msgType, sessionCtx, firmId)`.
3. The validation order table is extended per Feature 004 requirements.md: step 11 handles session bucket, step 11a handles firm bucket (both are now inside `RateLimitChecker.check()`; the two sub-steps are internal to the checker — they do not split into separate validator steps).
4. Add `OTR check` as the second phase inside step 11 (after the bucket checks pass), still within `RateLimitChecker.check()`.

**Updated constructor:**
```java
public PreTradeValidator(
    InstrumentRegistry instrumentRegistry,
    LastTradePriceCache lastTradePriceCache,
    BestPriceCache bestPriceCache,
    MarketStateManager marketStateManager,
    RateLimitChecker rateLimitChecker          // new
)
```

**Updated `validate()` signature:** The session context parameter must expose the `SessionRateLimitContext` and the FIX `MsgType`. The simplest approach is to pass the raw FIX `Message` into the step-11 check (already available in the validator) and extract `msgType` there. The `SessionRateLimitContext` is retrieved from the `SessionHandler` and passed in as an additional argument:

```java
/**
 * @param ctx           order context (session-level fields)
 * @param instrumentId  target instrument
 * @param rateLimitCtx  per-session rate-limit state (bucket + OTR monitor); null = no rate limiting
 * @param msgType       FIX MsgType string; used at step 11
 * @param firmId        integer firmId from ParticipantRegistry; 0 = none
 * @return null if valid; rejection reason string if invalid
 */
String validate(OrderContext ctx, int instrumentId,
                SessionRateLimitContext rateLimitCtx, String msgType, int firmId);
```

**`recordOrder()` call site:** After `validate()` returns null (order passes all checks) and just before encoding the `MatchingCommand`, `FIXTranslator` (or `SessionHandler`, per the existing pattern) calls `rateLimitCtx.otrMonitor().recordOrder()`. This matches the design requirement that only accepted messages are counted.

---

### `SessionHandler` (market-session)

**Changes:**
1. On `onLogon`: create a `SessionRateLimitContext` with a fresh `WeightedTokenBucket` (filled to capacity) and a fresh `OrderToTradeMonitor`. Use per-session override config if present; fall back to global config. If neither is configured, set the token bucket to `null` (disabling rate limiting for this session).
2. On `onLogout` / `onDisconnect`: set `sessionRateLimitCtx = null` to discard the bucket.
3. Store `sessionRateLimitCtx` as an instance field on `SessionHandler`.
4. Pass `sessionRateLimitCtx` and `firmId` to `PreTradeValidator.validate()` on each message.

---

### `ExecutionReportBuilder` (market-session)

**Changes:**
1. After updating fill tracking (when `event.execType()` is `PartialFill` or `Fill`), call `sessionRateLimitCtx.otrMonitor().recordTrade()` if `otrMonitor != null`. The `SessionRateLimitContext` reference is already available to `ExecutionReportBuilder` via the `SessionHandler` that owns it.

The call is gated on `otrMonitor != null` to avoid a null check overhead when OTR monitoring is disabled.

---

### `MarketProperties` (market-app)

**Changes:** Add a new `RateLimit` nested record to bind `market.rate-limit.*` config. The record is added to `MarketProperties` alongside the existing `PreTrade`, `Matching`, `Sessions`, etc. nested records.

```java
// Nested inside MarketProperties
public record RateLimit(
    Session session,
    Firm firm,
    Weights weights,
    Double warningThresholdPct,    // null = disabled
    Otr otr
) {
    public record Session(
        Integer capacity,           // null = rate limiting disabled globally
        Integer refillPerSecond     // null = rate limiting disabled globally
    ) {}

    public record Firm(
        boolean enabled,
        Integer capacity,           // required if enabled
        Integer refillPerSecond     // required if enabled
    ) {}

    public record Weights(
        double newOrder,
        double cancel,
        double cancelReplace,
        double quoteRequest,
        double quote,
        double quoteResponse,
        double quoteCancel
    ) {}

    public record Otr(
        int windowSeconds,          // default 300
        Double maxRatio,            // null = disabled
        OtrAction action            // default MONITOR
    ) {}
}
```

The existing `SessionConfig` (per-session override list) gains a new optional nested record:

```java
// Added to existing SessionConfig
public record RateLimitOverride(
    Integer capacity,           // null = use global
    Integer refillPerSecond     // null = use global
) {}
```

---

### `MarketConfigValidator` (market-app)

**Changes:** Add validation rules for rate-limit config:

| Constraint | Condition | Error |
|-----------|-----------|-------|
| Firm capacity required | `rate-limit.firm.enabled=true` and `firm.capacity` absent | `"rate-limit.firm.capacity is required when firm.enabled=true"` |
| Firm refill required | `rate-limit.firm.enabled=true` and `firm.refill-per-second` absent | `"rate-limit.firm.refill-per-second is required when firm.enabled=true"` |
| Session capacity and refill paired | One of `session.capacity` / `session.refill-per-second` is set without the other | `"rate-limit.session.capacity and refill-per-second must both be configured or both absent"` |
| Warning threshold range | `warningThresholdPct` is set and not in range [1, 99] | `"rate-limit.warning-threshold-pct must be between 1 and 99"` |
| OTR max-ratio non-negative | `otr.maxRatio` is set and < 0 | `"rate-limit.otr.max-ratio must be >= 0"` |
| OTR window-seconds positive | `otr.windowSeconds < 1` | `"rate-limit.otr.window-seconds must be >= 1"` |
| Weight non-negative | Any weight < 0 | `"rate-limit.weight.{key} must be >= 0"` |

---

### `TopologyAConfiguration` / wiring in `market-app`

**Changes:**

1. Construct `MessageWeightTable` from `MarketProperties.rateLimit().weights()`.
2. Construct `FirmTokenBucketRegistry`; for each firm in `FirmRegistry`, create a `FirmTokenBucket` if `firmBucketEnabled=true`.
3. Construct `RateLimitChecker` with the above dependencies.
4. Inject `RateLimitChecker` into `PreTradeValidator`.

This follows the existing pattern for all other validator dependencies (e.g., `InstrumentRegistry`, `MarketStateManager`) — all wired in `market-app`, injected into `PreTradeValidator` constructor.

---

## Data Flow

The rate limit check runs within the existing session-layer request path, at step 11 of `PreTradeValidator`:

```
FIX Client → QFJ (session thread T1)
    │
    ▼
FIXTranslator.onMessage(message, sessionId)
    │  (extracts MsgType, firmId from ParticipantRegistry)
    │
    ▼
PreTradeValidator.validate(ctx, instrumentId, rateLimitCtx, msgType, firmId)
    │
    ├── Steps 1–10: existing checks (unchanged)
    │
    ├── Step 11: RateLimitChecker.check(msgType, rateLimitCtx, firmId)
    │       │
    │       ├── MessageWeightTable.weightFor(msgType)  → weight (0 = exempt)
    │       │
    │       ├── [if weight > 0]
    │       │     WeightedTokenBucket.tryConsume(weight)
    │       │       └── on false → reject "Session message rate limit exceeded"
    │       │           increment rate-limit.session.rejected counter
    │       │           check/send warning TradingSessionStatus
    │       │
    │       ├── [if firm bucket enabled]
    │       │     FirmTokenBucketRegistry.bucketFor(firmId)
    │       │       └── FirmTokenBucket.tryConsume(weight)
    │       │             └── on false → WeightedTokenBucket.refund(weight)
    │       │                           reject "Firm message rate limit exceeded"
    │       │                           increment rate-limit.firm.rejected counter
    │       │
    │       ├── check/send warning TradingSessionStatus (after successful bucket pass)
    │       │
    │       └── OTR check (if otrMaxRatio configured):
    │               skip if OrderCancelRequest or MARKET_MAKER session
    │               OrderToTradeMonitor.currentRatio()
    │               if ratio > maxRatio and action=REJECT → reject NOS/CancelReplace
    │               if ratio > maxRatio and action=MONITOR → log + increment counter
    │
    ├── Steps 12–29: existing checks (unchanged)
    │
    └── on validate() returning null:
          rateLimitCtx.otrMonitor().recordOrder()   ← OTR order count
          encode MatchingCommand → MPSC queue → Sequencer
```

**OTR trade counter update path:**

```
Matching Thread (T5) → SPSC → Session Thread (T1)
    │
    ▼
ExecutionReportBuilder.build(event, ctx)
    │
    ├── [if event.execType() == PartialFill or Fill]
    │     update cumQty, cumNotional, leavesQty
    │     LastTradePriceCache.update(...)   ← existing
    │     rateLimitCtx.otrMonitor().recordTrade()   ← new
    │
    └── build FIX ExecutionReport → send to FIX client
```

---

## Configuration

All keys under `market.rate-limit.*`:

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.rate-limit.session.capacity` | int | none (disabled) | Max session bucket tokens; also initial fill |
| `market.rate-limit.session.refill-per-second` | int | none (disabled) | Session bucket refill rate |
| `market.rate-limit.weight.new-order` | double | `1.0` | Weight for NewOrderSingle (35=D) |
| `market.rate-limit.weight.cancel` | double | `0` | Weight for OrderCancelRequest (35=F). **Default 0 (exempt):** cancels are risk-reducing; blocking a cancel can increase firm exposure (Rule RL-2) |
| `market.rate-limit.weight.cancel-replace` | double | `1.0` | Weight for OrderCancelReplaceRequest (35=G) |
| `market.rate-limit.weight.quote-request` | double | `1.0` | Weight for QuoteRequest (35=R) |
| `market.rate-limit.weight.quote` | double | `1.0` | Weight for Quote (35=S) |
| `market.rate-limit.weight.quote-response` | double | `1.0` | Weight for QuoteResponse (35=AJ) |
| `market.rate-limit.weight.quote-cancel` | double | `0` | Weight for QuoteCancel (35=Z). **Default 0 (exempt):** same rationale as cancel — risk-reducing action (Rule RL-2) |
| `market.rate-limit.firm.enabled` | boolean | `false` | Enable firm-level aggregate bucket |
| `market.rate-limit.firm.capacity` | int | required if firm.enabled | Max firm bucket tokens |
| `market.rate-limit.firm.refill-per-second` | int | required if firm.enabled | Firm bucket refill rate |
| `market.rate-limit.warning-threshold-pct` | int 1–99 | none (disabled) | Send warning below this % of session capacity |
| `market.rate-limit.otr.window-seconds` | int >= 1 | `300` | OTR rolling window duration |
| `market.rate-limit.otr.max-ratio` | double >= 0 | none (disabled) | Maximum OTR before action |
| `market.rate-limit.otr.action` | enum | `MONITOR` | `MONITOR` or `REJECT` |

Per-session override (under `market.sessions[*]`):

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.sessions[*].rate-limit.capacity` | int | none (use global) | Session-specific bucket capacity |
| `market.sessions[*].rate-limit.refill-per-second` | int | none (use global) | Session-specific refill rate |

YAML example:

```yaml
market:
  rate-limit:
    session:
      capacity: 100
      refill-per-second: 50
    weight:
      new-order: 1.0
      cancel: 0.5
      cancel-replace: 1.0
    firm:
      enabled: true
      capacity: 500
      refill-per-second: 200
    warning-threshold-pct: 20
    otr:
      window-seconds: 300
      max-ratio: 20.0
      action: MONITOR
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: HFT_CLIENT
      rate-limit:
        capacity: 500
        refill-per-second: 200
```

**Disabled state:** If `market.rate-limit.session.capacity` is absent, `RateLimitChecker.check()` is a no-op for all sessions that have no per-session override (rule RL-3). `WeightedTokenBucket` is null; `RateLimitChecker` returns null immediately. `MarketConfigValidator` does not require this key to be present.

**`valid-enum-values` additions to `framework-patterns.md` §8:**

| Config key | Valid values |
|------------|-------------|
| `market.rate-limit.otr.action` | `MONITOR`, `REJECT` |

---

## Error Handling

| Condition | Behavior |
|-----------|----------|
| Session bucket exhausted — NOS | `ExecutionReport(ExecType=Rejected, OrdRejReason=0, Text="Session message rate limit exceeded")` |
| Session bucket exhausted — Cancel/CancelReplace | `OrderCancelReject(CxlRejReason=99, Text="Session message rate limit exceeded")` |
| Session bucket exhausted — QuoteRequest/Quote/QuoteResponse/QuoteCancel | `BusinessMessageReject(35=j, BusinessRejectReason=4, Text="Session message rate limit exceeded")` |
| Firm bucket exhausted (session passed) | Same rejection message family with `Text="Firm message rate limit exceeded"`; session bucket tokens refunded |
| Rejected message (any check) | Tokens NOT consumed (Rule RL-7); `rateLimitCtx.otrMonitor().recordOrder()` is NOT called |
| OTR exceeded, action=REJECT — NOS | `ExecutionReport(ExecType=Rejected, OrdRejReason=0, Text="Order-to-trade ratio exceeded")` |
| OTR exceeded, action=REJECT — CancelReplace | `OrderCancelReject(CxlRejReason=99, Text="Order-to-trade ratio exceeded")` |
| OTR exceeded, action=REJECT — Cancel | Accepted (Rule OTR-3 exemption: cancels are never blocked) |
| OTR exceeded, action=MONITOR — any | Accepted; warning logged; `rate-limit.otr.breach` counter incremented |
| MARKET_MAKER session, OTR exceeded | Accepted regardless of action (Rule OTR-3 exemption) |
| Rate limiting fully disabled (no config) | `RateLimitChecker.check()` returns null immediately; all messages accepted |
| Warning threshold fired | `TradingSessionStatus(35=h, TradSesStatus=101, Text="Rate limit warning: {remaining}/{capacity} tokens remaining ({pct}%)")` sent at most once per depletion cycle |

**FIX session-level messages (35=A, 35=5, 35=0, 35=2, 35=4) are never passed to `RateLimitChecker`** — they are handled directly by QFJ before reaching `FIXTranslator`/`PreTradeValidator`. This matches Rule RL-1 and the existing message dispatch pattern.

---

## Acceptance Criteria Mapping

| AC ID | Criterion | Implementation |
|-------|-----------|----------------|
| AC-RL-01 | Messages within session rate limit accepted | `WeightedTokenBucket.tryConsume()` returns true |
| AC-RL-02 | Messages exceeding session rate limit rejected with correct Text | `RateLimitChecker` returns rejection string; `FIXTranslator` builds appropriate FIX reject message; **system:** `RateLimitSystemTest#messageRateLimit_rejectsWhenExceeded` |
| AC-RL-03 | Token bucket refills over time | `WeightedTokenBucket.refill()` uses `System.nanoTime()` delta; **system:** `RateLimitSystemTest#rateLimitWindowRolls` |
| AC-RL-04 | Burst up to capacity accepted; capacity+1 rejected | `tokens = min(capacity, tokens + toAdd)` cap enforcement |
| AC-RL-05 | Weight 1.0 consumes 1 token | `tryConsume(1.0)` deducts exactly 1.0 |
| AC-RL-06 | Weight 0.5 consumes 0.5 tokens | `tryConsume(0.5)` deducts exactly 0.5 |
| AC-RL-07 | Weight 0 does not consume tokens | `weightFor()` returns 0.0; `RateLimitChecker` returns PASS before calling `tryConsume` |
| AC-RL-08 | Custom weight configured; correct tokens consumed | `MessageWeightTable` loaded from config |
| AC-RL-09 | Per-session override: uses those values | `SessionHandler.onLogon` reads per-session override from `MarketProperties.sessions[*].rate-limit` |
| AC-RL-10 | Firm bucket enabled: deducts from both | `RateLimitChecker` calls both session and firm `tryConsume` |
| AC-RL-11 | Firm exhausted, session has tokens: rejected "Firm" | Session bucket refunded; firm rejection text returned |
| AC-RL-12 | Session exhausted, firm has tokens: rejected "Session" | Session bucket check fails first |
| AC-RL-13 | Multiple sessions in same firm deduct from shared bucket | `FirmTokenBucketRegistry` keyed by `firmId`; same instance returned for all sessions; **system:** `RateLimitSystemTest#firmRateLimit_independentOfSession` |
| AC-RL-14 | Firm not enabled: only session bucket checked | `firmBucketEnabled=false`; `RateLimitChecker` skips firm check |
| AC-RL-15 | Rejected message does not consume tokens | `tryConsume` is not called when weight==0; on rejection the consumed tokens are not deducted (tryConsume returns false without deducting) |
| AC-RL-16 | Warning threshold fires `TradingSessionStatus` | `WeightedTokenBucket.shouldFireWarning()` gates send |
| AC-RL-17 | Warning at most once per refill cycle | `warningFiredThisCycle` flag in `WeightedTokenBucket` |
| AC-RL-18 | No warning threshold configured: no `TradingSessionStatus` | `warningThresholdPct == null` check in `RateLimitChecker` |
| AC-RL-19 | OTR MONITOR mode: accepted, metric incremented | `otrAction == MONITOR` branch in `RateLimitChecker` |
| AC-RL-20 | OTR REJECT mode: NOS rejected | `otrAction == REJECT` and `msgType.equals("D")` |
| AC-RL-21 | OTR REJECT mode: Cancel accepted | `message is OrderCancelRequest` → PASS early return |
| AC-RL-22 | OTR REJECT mode: market maker exempt | `session.participantRole == MARKET_MAKER` → PASS early return (read from `ParticipantRegistry`) |
| AC-RL-23 | Zero trades: ratio = infinity; breaches max | `currentRatio()` returns `Double.POSITIVE_INFINITY` when `totalTrades == 0` |
| AC-RL-24 | OTR rolling window: outside-window messages excluded | `advanceSlots()` zeroes expired slots |
| AC-RL-25 | Session reconnect resets session bucket | `SessionHandler.onLogon` creates new `WeightedTokenBucket` at full capacity |
| AC-RL-26 | Session reconnect does not reset firm bucket | `FirmTokenBucketRegistry` retains bucket across logon/logout cycles |
| AC-RL-27 | `rate-limit.session.rejected` incremented | Agrona counter incremented in `RateLimitChecker` |
| AC-RL-28 | `rate-limit.otr.current` reflects correct ratio | Micrometer gauge reading `otrMonitor.currentRatio()`, updated by `MetricsReporter` |
| AC-RL-29 | Rate limiting disabled: all messages pass | `tokenBucket == null` early return in `RateLimitChecker` |
| AC-RL-30 | Firm bucket concurrency: correct token count | `FirmTokenBucket.tryConsume()` is `synchronized` |
| AC-RL-31 | `OrderCancelReplaceRequest` increments OTR order count by 1, not 2 | `OrderToTradeMonitor.recordOrder()` counts CancelReplace as 1 order (not separate cancel+new) |
| AC-RL-32 | IOC order accepted then expired with no fill: OTR order count +1, trade count unchanged | `OrderToTradeMonitor`: `recordOrder()` called at entry; no `recordTrade()` on expiry |
| AC-RL-33 | Session reconnect preserves OTR rolling window | `OrderToTradeMonitor` instance keyed by `participantId`, not `sessionId`; survives reconnect. Instance stored in `SessionRateLimitContext` which persists across session lifecycle |
| AC-RL-34 | Concurrent sessions with same `participantId` share OTR window | `OrderToTradeMonitor` looked up by `participantId` in `FirmTokenBucketRegistry`; same instance returned for all sessions sharing a participant |
| AC-RL-35 | `OrderCancelRequest` with default config (weight=0) does not consume tokens | `WeightedTokenBucket.tryConsume(0.0)` returns true immediately without decrementing bucket |
| AC-RL-36 | `QuoteCancel` with default config (weight=0) does not consume tokens | Same path as AC-RL-35 |
| AC-RL-37 | `OrderCancelRequest` with weight > 0 consumes correct tokens | `MessageWeightTable.weightFor(CANCEL)` returns configured weight; `WeightedTokenBucket.tryConsume(weight)` decrements |

---

## Concurrency Notes

### Session token bucket (T1 — session QFJ thread)

`WeightedTokenBucket` is accessed exclusively from the session's QFJ thread (T1). One instance per session, created at Logon, discarded at Logout. No synchronization required. This follows the same thread-ownership model as `OrderContextStore`, `LastTradePriceCache`, and `BestPriceCache` (see concurrency.md §3 Thread Ownership Map).

### Firm token bucket (multiple T1 threads)

`FirmTokenBucket.tryConsume()` and `refund()` are `synchronized`. Contention is bounded: the critical section is three arithmetic operations plus one `System.nanoTime()` call — well under 1 microsecond. Contention only occurs when multiple sessions from the same firm send messages simultaneously. This is consistent with the `PositionStore` / `DailyVolumeStore` concurrency pattern described in the market-session design.

**Contention threshold and upgrade path:** Above ~20 concurrent sessions per firm, JVM monitor inflation risk increases. For v1.1, the `synchronized` block can be replaced with a CAS loop on `AtomicLong` (stores tokens as fixed-point integer). Operators deploying high-concurrency firms before the CAS upgrade should set `market.rate-limit.firm.enabled=false` as a temporary workaround.

### `FirmTokenBucketRegistry` (read from T1 threads, write at startup)

`ConcurrentHashMap` used for the registry. All entries are added before session threads start (or lazily on first Logon for a firm). Reads from session threads are non-blocking.

### `OrderToTradeMonitor` (T1 session thread + T5 matching thread)

`recordOrder()` is called from T1. `recordTrade()` is called from T1 (in `ExecutionReportBuilder.build()`), which runs on the session thread when it drains the SPSC outbound queue. Both calls are on the same T1 thread — no synchronization needed. This is consistent with the ownership model of all other per-session state.

**OTR window persistence across reconnects (Rule OTR-1):** The `OrderToTradeMonitor` instance is keyed by `participantId` (not `sessionId`) and stored in `FirmTokenBucketRegistry`, which outlives individual session lifecycles. A session reconnect (new Logon, with or without `ResetSeqNumFlag=Y`) does not reset the OTR window — the same `OrderToTradeMonitor` instance is returned for the new session. This prevents a participant from gaming OTR enforcement by disconnecting when approaching the threshold. Concurrent sessions sharing the same `participantId` also share the same OTR window.

### Metrics counters (T1 write, T9 read)

Rate-limit Agrona counter slots follow the existing single-writer-per-slot protocol documented in concurrency.md §7.1. Each counter slot is written by one session thread (T1) and read by the `MetricsReporter` thread (T9) via Agrona's volatile-safe protocol.

**Formal metrics catalogue (Rule RL-9):**

| Metric | Type | Tags | Description |
|--------|------|------|-------------|
| `rate-limit.session.rejected` | Counter | `session` | Messages rejected by session token bucket |
| `rate-limit.firm.rejected` | Counter | `firm` | Messages rejected by firm token bucket |
| `rate-limit.session.utilization` | Gauge | `session` | Current session bucket utilization (0.0–1.0) |
| `rate-limit.warning.sent` | Counter | `session` | Warning `TradingSessionStatus` messages sent |
| `rate-limit.otr.current` | Gauge | `session` | Current OTR ratio for the session |
| `rate-limit.otr.breach` | Counter | `session` | OTR threshold breaches (action=MONITOR: accepted with log; action=REJECT: rejected) |

**Feature 004 interaction (Rule RL-10):** Feature 027 rate limiting supersedes Feature 004 Rule R-1 (simple per-session token bucket). When `market.rate-limit.enabled=true`, the weighted token bucket in Feature 027 replaces the basic R-1 check. Feature 004 Rule R-2 (maximum concurrent resting orders) is unchanged and remains independently enforced.

### Rate limiting is NOT on the allocation-free hot path

The allocation-free hot path (N-03) is: inbound MPSC queue → matching thread → outbound SPSC queue. Rate limiting runs on the session thread (T1), which is explicitly outside this zone. Standard Java objects and `System.nanoTime()` calls are acceptable here (see concurrency.md §5.3).

### Thread inventory — no new threads

Feature 027 adds no new threads. All components run on existing session threads (T1) or the background `MetricsReporter` thread (T9).

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| Feature 004 — Pre-Trade Checks | Feature 027 supersedes Rule R-1 at step 11; validation order is unchanged; `PreTradeValidator` is the integration point |
| Feature 010 — Observability | Rate-limit metrics exposed via existing Agrona counter + Micrometer bridge infrastructure; no new infrastructure needed |
| Feature 020 — Kill Switch | Kill switch blocking is evaluated before step 11; kill switch takes precedence over rate limiting |
| Feature 018 — Pre-Trade Risk Limits | `FirmTokenBucketRegistry` uses the same `firmId` integers from `FirmRegistry` / `ParticipantRegistry` already populated by Feature 018 |
| Feature 021 — Operator Admin API | Dynamic reconfiguration of rate-limit thresholds is explicitly out of scope for Feature 027; requires Feature 021 |
