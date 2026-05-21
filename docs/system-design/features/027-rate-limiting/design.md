# Feature 027 — Capacity Management / Rate Limiting: Design

## Summary

Rate limiting protects the matching engine from message floods and ensures fair access across participants. It is enforced in the session layer before commands reach the sequencer, at step 11 in the `PreTradeValidator` pipeline (Feature 004). The design introduces a weight-based token bucket per session, an optional firm-level aggregate bucket, a configurable warning threshold, and order-to-trade ratio monitoring.

This feature supersedes Rule R-1 (simple per-second counter) in Feature 004.

## Scope

**In scope:**
- Weight-based token bucket per session with configurable capacity, refill rate, and per-message-type weights
- Per-session override of bucket parameters
- Optional firm-level aggregate bucket (shared across sessions belonging to the same firm)
- Rejection responses for rate-limited messages
- Warning threshold notification via FIX `TradingSessionStatus`
- Order-to-trade ratio monitoring with configurable enforcement (monitor or reject)
- OTR exemptions for cancels and market maker sessions
- Metrics for all rate-limiting activity

**Out of scope:**
- Dynamic reconfiguration at runtime (requires Feature 021 — Operator Admin API)
- Per-instrument rate limits (all limits are per-session or per-firm)

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Algorithm | Token bucket with continuous refill | Allows bursts (market-standard), simple to implement, well-understood by participants. CME, LSE, and most equity venues use token bucket. |
| Counted message types | Order-entry messages only (NOS, Cancel, CancelReplace, QuoteRequest, Quote, QuoteResponse, QuoteCancel) | Session-level messages (Logon, Logout, Heartbeat, ResendRequest, SequenceReset) are protocol overhead, not participant-driven load. Consistent with CME/NYSE approach. |
| Configurable weights | Per-message-type decimal weight; cancel message types (`OrderCancelRequest`, `QuoteCancel`) default to 0 (exempt); all others default to 1.0 | Cancel exemption is consistent with Feature 004 Rule R-1 (cancels do not consume rate-limit tokens by default); operators may override. Inspired by Binance weight-based system. |
| Reject vs. throttle | Reject immediately | Throttling (server-side queuing with added latency) creates unpredictable latency for the participant and complicates the session layer. Rejection is the exchange standard (CME, NYSE, LSE). Nasdaq is the outlier with throttling. |
| Firm-level bucket | Optional second bucket; both must pass | Prevents a firm from circumventing session limits by opening more connections. NYSE enforces per-firm aggregates. |
| Firm bucket concurrency | Atomic CAS on token count | Firm bucket is accessed from multiple session threads; CAS avoids blocking. Session bucket is single-threaded (one QFJ thread per session) and needs no synchronization. |
| Warning threshold | TradingSessionStatus (35=h) at configurable % | NYSE sends warnings at 80%; gives participants time to back off before hard rejection. At most once per refill cycle to avoid flooding. |
| OTR enforcement | Configurable: MONITOR (log only) or REJECT | MiFID II requires monitoring; some venues also enforce. Making it configurable supports both. |
| OTR cancel exemption | Cancels excluded from OTR rejection | Blocking cancels creates risk; cancels are risk-reducing. Counts toward the order count for ratio calculation but are never rejected by OTR. |
| OTR market maker exemption | Market makers exempt from OTR enforcement | Market makers have structurally high OTR due to continuous quoting obligations; penalizing them would reduce liquidity. |
| Rejection does not consume tokens | Correct — rejected messages do not deduct | Prevents a burst of rejections from draining the bucket further, which would extend the rejection window unnecessarily. |
| Session reconnect resets session bucket | Yes — full capacity on new Logon | Fresh session gets a fresh bucket. Firm bucket is not reset (other sessions may be active). |
| Refill model | Continuous (fractional tokens per nanosecond) | Avoids the burst-at-second-boundary artifact of discrete per-second refill. Implementation uses `System.nanoTime()` delta to compute tokens accrued since last check. |

## Implementation Approach

### Token Bucket Implementation

#### WeightedTokenBucket

A single-threaded (session bucket) or thread-safe (firm bucket) token bucket.

```
class WeightedTokenBucket:
    capacity: double          // maximum tokens
    refillPerSecond: double   // tokens added per second
    tokens: double            // current token count
    lastRefillNanos: long     // System.nanoTime() of last refill

    tryConsume(weight: double) -> boolean:
        refill()
        if tokens >= weight:
            tokens -= weight
            return true
        return false

    refill():
        now = System.nanoTime()
        elapsed = now - lastRefillNanos
        tokensToAdd = elapsed * refillPerSecond / 1_000_000_000
        tokens = min(capacity, tokens + tokensToAdd)
        lastRefillNanos = now
```

For the session bucket, `tryConsume` is called from the single QFJ session thread — no synchronization needed.

For the firm bucket, `tryConsume` uses a `synchronized` block on the bucket instance. Contention is bounded by the number of sessions per firm and the sub-microsecond critical section (two arithmetic operations). This matches the concurrency model used by `PositionStore` and `DailyVolumeStore` in Feature 004.

> **Contention threshold and upgrade path:** The `synchronized` approach is correct and low-cost for typical firm sizes (2–10 concurrent sessions). Above approximately 20 concurrent sessions per firm, monitor contention can increase session-thread tail latency and risk JVM monitor inflation, indirectly affecting GC pause sensitivity. At that scale, `FirmTokenBucket` should be reimplemented using a CAS loop on an `AtomicLong` token field (consistent with the approach used by CME, ICE, and NYSE for firm-level rate counters). This upgrade is deferred to v1.1. Operators deploying firms with more than 20 concurrent sessions should configure `market.rate-limit.firm.enabled=false` until the CAS implementation is available, relying on session-level buckets for rate enforcement.

#### FirmTokenBucket

Same algorithm as `WeightedTokenBucket` but with `synchronized` on `tryConsume` and `refill`.

### Rate Limit Check Flow

The rate limit check runs at step 11 in the `PreTradeValidator` pipeline:

```
rateLimitCheck(message, session):
    messageType = message.msgType()
    weight = messageWeights.get(messageType)

    if weight == 0:
        return PASS  // exempt message type

    // Session bucket check
    if not session.rateLimitBucket.tryConsume(weight):
        checkWarningThreshold(session)
        increment metric: rate-limit.session.rejected
        return REJECT("Session message rate limit exceeded")

    // Firm bucket check (if enabled)
    if firmBucketEnabled:
        firmBucket = firmBuckets.get(session.firmId)
        if firmBucket != null and not firmBucket.tryConsume(weight):
            // Refund session bucket (firm rejection should not penalize session)
            session.rateLimitBucket.refund(weight)
            increment metric: rate-limit.firm.rejected
            return REJECT("Firm message rate limit exceeded")

    checkWarningThreshold(session)
    return PASS
```

#### Session Bucket Refund on Firm Rejection

If the session bucket passes but the firm bucket rejects, the session bucket tokens are refunded. This prevents a firm-level rejection from unfairly draining the session bucket.

### Warning Threshold

```
checkWarningThreshold(session):
    if warningThresholdPct is not configured:
        return

    bucket = session.rateLimitBucket
    utilizationPct = (bucket.tokens / bucket.capacity) * 100

    if utilizationPct < warningThresholdPct and not session.warningFiredThisCycle:
        send TradingSessionStatus(35=h):
            TradSesStatus = 101  // vendor-defined
            Text = "Rate limit warning: {remaining}/{capacity} tokens remaining ({pct}%)"
        session.warningFiredThisCycle = true
        increment metric: rate-limit.warning.sent

    if utilizationPct >= warningThresholdPct:
        session.warningFiredThisCycle = false  // eligible to fire again
```

The `warningFiredThisCycle` flag is reset when the bucket recovers above the threshold, ensuring at most one warning per depletion cycle.

### Order-to-Trade Ratio Monitor

#### OrderToTradeMonitor

Maintains per-session rolling counters using a circular buffer of second-granularity slots spanning the configured window.

```
// One instance per participantId, shared across all sessions belonging to the same firm.
// Stored in ParticipantOtrRegistry (a ConcurrentHashMap<participantId, OrderToTradeMonitor>)
// looked up by the session thread on each message. All mutations are synchronized on the
// monitor instance — multiple sessions from the same firm may call recordOrder/recordTrade
// concurrently from different QFJ threads.
class OrderToTradeMonitor:
    windowSeconds: int
    orderSlots: long[windowSeconds]   // orders accepted per second
    tradeSlots: long[windowSeconds]   // fills received per second
    currentSlotIndex: int
    lastSlotEpochSecond: long

    synchronized recordOrder():
        advanceSlots()
        orderSlots[currentSlotIndex]++

    synchronized recordTrade():
        advanceSlots()
        tradeSlots[currentSlotIndex]++

    synchronized currentRatio() -> double:
        advanceSlots()
        totalOrders = sum(orderSlots)
        totalTrades = sum(tradeSlots)
        if totalTrades == 0: return Double.POSITIVE_INFINITY
        return totalOrders / totalTrades

    // caller must hold monitor lock
    advanceSlots():
        nowSecond = System.currentTimeMillis() / 1000
        elapsed = nowSecond - lastSlotEpochSecond
        if elapsed <= 0: return
        // Zero out slots for elapsed seconds (up to windowSeconds)
        for i in 1..min(elapsed, windowSeconds):
            idx = (currentSlotIndex + i) % windowSeconds
            orderSlots[idx] = 0
            tradeSlots[idx] = 0
        currentSlotIndex = (currentSlotIndex + elapsed) % windowSeconds
        lastSlotEpochSecond = nowSecond
```

#### OTR Check

The OTR check runs **after** the token bucket check passes (still within step 11):

```
otrCheck(message, session):
    if otrMaxRatio is not configured:
        return PASS

    if message is OrderCancelRequest:
        return PASS  // cancels never rejected by OTR

    if session.participantRole == MARKET_MAKER:
        return PASS  // market makers exempt

    ratio = participantOtrRegistry.get(session.participantId).currentRatio()
    update metric: rate-limit.otr.current = ratio

    if ratio > otrMaxRatio:
        increment metric: rate-limit.otr.breach
        if otrAction == REJECT:
            return REJECT("Order-to-trade ratio exceeded")
        else:
            log warning: "OTR breach for session {}: ratio={}"
            return PASS

    return PASS
```

#### OTR Counter Updates

- `recordOrder()` is called when a message **passes** the rate limit check and is forwarded to the sequencer. Rejected messages (by any pre-trade check, not just rate limiting) are not counted.
- `recordTrade()` is called when the session layer processes a `MatchingEvent` with `ExecType=Fill` or `ExecType=PartialFill` for this session.

Both calls are dispatched from the session's QFJ thread and are `synchronized` on the shared `OrderToTradeMonitor` instance. Because all sessions for a firm must reside in the same session-layer process (see same-process constraint in architecture.md §5.6), contention is bounded by the number of sessions per firm and is acceptable. The `synchronized` block is narrowly scoped to `advanceSlots()` + a single slot increment — contention duration is sub-microsecond.

### Message Weight Resolution

Message weights are resolved at startup from config and stored in a lookup table keyed by FIX `MsgType`:

```
class MessageWeightTable:
    weights: Map<String, Double>  // MsgType -> weight

    // Loaded from market.rate-limit.weight.* config
    // MsgTypes not in the table are not rate-limited (weight 0)
    // Session-level messages (35=A, 35=5, 35=0, 35=2, 35=4) are never added

    getWeight(msgType: String) -> double:
        return weights.getOrDefault(msgType, 0.0)
```

### Session Bucket Lifecycle

| Event | Action |
|-------|--------|
| Logon | Create `WeightedTokenBucket` with per-session override or global config; fill to capacity |
| Message received | `tryConsume(weight)` at step 11 |
| Logout / disconnect | Discard bucket |
| Reconnect (new Logon) | New bucket created at full capacity |

### Firm Bucket Lifecycle

| Event | Action |
|-------|--------|
| First session of firm logs on | Create `FirmTokenBucket` for firmId; fill to capacity |
| Message from any firm session | `tryConsume(weight)` |
| Last session of firm logs out | Bucket retained (not discarded) in case of rapid reconnect |
| Application shutdown | All buckets discarded |

Firm buckets are stored in a `ConcurrentHashMap<Integer, FirmTokenBucket>` keyed by `firmId`. The map is shared across session threads; the bucket's internal `synchronized` provides per-bucket thread safety.

### Integration with Feature 004

The rate limit check replaces the existing `RateLimiter` (Rule R-1) in `PreTradeValidator`. The validation order is unchanged — rate limiting remains at step 11.

```
PreTradeValidator step 11:
    // Old: simple per-second token counter (Rule R-1)
    // New: weight-based token bucket + OTR (Feature 027)
    result = rateLimitCheck(message, session)
    if result == REJECT: return result
    result = otrCheck(message, session)
    if result == REJECT: return result
    // proceed to step 12
```

## Data Flow

```mermaid
sequenceDiagram
    participant FC as FIX Client
    participant QFJ as QFJ Session Thread
    participant PTV as PreTradeValidator (step 11)
    participant STB as Session Token Bucket
    participant FTB as Firm Token Bucket
    participant OTR as OrderToTradeMonitor
    participant SEQ as Sequencer

    FC->>QFJ: NewOrderSingle
    QFJ->>PTV: validate (step 11)
    PTV->>STB: tryConsume(weight)
    STB-->>PTV: true (tokens available)
    PTV->>FTB: tryConsume(weight)
    FTB-->>PTV: true (tokens available)
    PTV->>OTR: currentRatio()
    OTR-->>PTV: ratio < maxRatio
    PTV-->>QFJ: PASS
    QFJ->>OTR: recordOrder()
    QFJ->>SEQ: forward command
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Session bucket exhausted | Message rejected with "Session message rate limit exceeded" | Standard rejection; tokens refill over time |
| Firm bucket exhausted (session bucket passed) | Message rejected with "Firm message rate limit exceeded"; session bucket tokens refunded | Firm rejection should not penalize session bucket |
| OTR exceeded in MONITOR mode | Warning logged, metric incremented, message accepted | Monitoring only; no blocking |
| OTR exceeded in REJECT mode | NewOrderSingle/CancelReplace rejected; OrderCancelRequest accepted | Cancels are risk-reducing and never blocked |
| No rate limit configured | All messages pass; no tokens consumed | Graceful no-op |

## Open Questions

None

## Class Summary

| Class | Module | Description |
|-------|--------|-------------|
| `WeightedTokenBucket` | `market-session` | Single-threaded token bucket with configurable capacity, refill rate, and weight-based consumption |
| `FirmTokenBucket` | `market-session` | Thread-safe token bucket for firm-level aggregate limiting |
| `MessageWeightTable` | `market-session` | Lookup table mapping FIX MsgType to consumption weight |
| `OrderToTradeMonitor` | `market-session` | Per-session rolling-window order-to-trade ratio tracker |
| `RateLimitChecker` | `market-session` | Orchestrates session bucket, firm bucket, warning threshold, and OTR checks; called from `PreTradeValidator` at step 11 |

All classes live in `market-session` and are annotation-free. Wiring and config binding happen in `market-app`.

## Allocation Considerations

Rate limiting runs in the session layer, which is **not** on the allocation-free hot path (the hot path is inbound queue -> matching -> outbound queue). Standard Java objects, `synchronized` blocks, and `System.nanoTime()` calls are acceptable here.

The `OrderToTradeMonitor` circular buffer is pre-allocated at session creation and reused for the session's lifetime — no per-message allocation.

## Acceptance Criteria

All acceptance criteria are defined in [requirements.md](requirements.md) (AC-RL-01 through AC-RL-30).
