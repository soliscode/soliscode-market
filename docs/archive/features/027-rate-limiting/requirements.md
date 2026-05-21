# Feature 027 — Capacity Management / Rate Limiting: Requirements

> See [../../system/constitution.md](../../system/constitution.md) §2 for scope.
> Supersedes Rule R-1 in [Feature 004](../004-pre-trade-checks/requirements.md) with a weight-based token bucket, firm-level aggregation, warning thresholds, and order-to-trade ratio monitoring.

---

## Overview

Rate limiting protects the matching engine from message floods and ensures fair access across participants. Enforcement occurs in the session layer before commands reach the sequencer. Only order-entry messages are counted; session-level messages (Logon, Logout, Heartbeat, ResendRequest, SequenceReset) are never rate-limited.

---

## Token Bucket Algorithm

### Rule RL-1 — Weight-Based Token Bucket (Per-Session)

Each FIX session is allocated a token bucket with:

- **Capacity** (`market.rate-limit.session.capacity`): maximum tokens the bucket can hold (also the initial fill). Determines burst allowance.
- **Refill rate** (`market.rate-limit.session.refill-per-second`): tokens added per second. Tokens are added continuously (not in a single burst at the start of each second). The bucket never exceeds capacity.

Each inbound order-entry message consumes tokens equal to its **message weight**. If the bucket contains fewer tokens than the message weight, the message is rejected.

### Rule RL-2 — Configurable Message Weights

Each message type has a configurable weight. All weights default to `1.0`.

| Message Type | Config Key | Default Weight |
|-------------|------------|----------------|
| `NewOrderSingle` (35=D) | `market.rate-limit.weight.new-order` | `1.0` |
| `OrderCancelRequest` (35=F) | `market.rate-limit.weight.cancel` | `1.0` |
| `OrderCancelReplaceRequest` (35=G) | `market.rate-limit.weight.cancel-replace` | `1.0` |
| `QuoteRequest` (35=R) | `market.rate-limit.weight.quote-request` | `1.0` |
| `Quote` (35=S) | `market.rate-limit.weight.quote` | `1.0` |
| `QuoteResponse` (35=AJ) | `market.rate-limit.weight.quote-response` | `1.0` |
| `QuoteCancel` (35=Z) | `market.rate-limit.weight.quote-cancel` | `1.0` |

Weights are decimal values ≥ 0. A weight of `0` means the message type is not counted (effectively exempt from rate limiting). Operators can set cancel weight below 1.0 to avoid penalizing risk-reducing actions.

### Rule RL-3 — Per-Session Override

Individual sessions may override the global bucket parameters:

```yaml
market:
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: HFT_CLIENT
      rate-limit:
        capacity: 500
        refill-per-second: 200
```

If no per-session override is configured, the global `market.rate-limit.session.*` values apply. If neither global nor per-session values are configured, rate limiting is disabled for that session.

---

## Firm-Level Aggregate Limiting

### Rule RL-4 — Firm Aggregate Bucket (Optional)

If `market.rate-limit.firm.enabled` is `true`, a second token bucket is maintained per firm (as defined by `FirmRegistry` from Feature 004, Rule WT-1). Every order-entry message from any session belonging to the firm deducts from the firm bucket in addition to the session bucket.

Both buckets must have sufficient tokens for the message to be accepted. If either bucket is exhausted, the message is rejected.

- **Capacity** (`market.rate-limit.firm.capacity`): maximum tokens.
- **Refill rate** (`market.rate-limit.firm.refill-per-second`): tokens added per second.

The firm bucket uses the same message weights as the session bucket (Rule RL-2).

### Rule RL-5 — Per-Firm Override

Individual firms may override the global firm bucket parameters via `FirmRegistry` configuration. If no per-firm override exists, the global `market.rate-limit.firm.*` values apply.

---

## Rejection Behaviour

### Rule RL-6 — Rejection Response

When a message is rejected due to rate limiting:

| Message Type | Rejection |
|-------------|-----------|
| `NewOrderSingle` | `ExecutionReport` with `ExecType=Rejected`, `OrdRejReason=0`, `Text="Message rate limit exceeded"` |
| `OrderCancelReplaceRequest` | `OrderCancelReject` with `CxlRejReason=99`, `Text="Message rate limit exceeded"` |
| `OrderCancelRequest` | `OrderCancelReject` with `CxlRejReason=99`, `Text="Message rate limit exceeded"` |
| `QuoteRequest` | `BusinessMessageReject` (35=j) with `BusinessRejectReason=4`, `Text="Message rate limit exceeded"` |
| `Quote` | `BusinessMessageReject` (35=j) with `BusinessRejectReason=4`, `Text="Message rate limit exceeded"` |
| `QuoteResponse` | `BusinessMessageReject` (35=j) with `BusinessRejectReason=4`, `Text="Message rate limit exceeded"` |
| `QuoteCancel` | `BusinessMessageReject` (35=j) with `BusinessRejectReason=4`, `Text="Message rate limit exceeded"` |

The `Text` field includes whether the session or firm limit was breached: `"Session message rate limit exceeded"` or `"Firm message rate limit exceeded"`.

### Rule RL-7 — Rejection Does Not Consume Tokens

A rejected message does not deduct tokens from either bucket. This prevents a single burst from draining the bucket on rejections alone.

---

## Warning Threshold

### Rule RL-8 — Warning Notification (Optional)

If `market.rate-limit.warning-threshold-pct` is configured (integer 1–99), the session layer sends a warning when the session bucket falls below the threshold percentage of capacity.

The warning is delivered as a FIX `TradingSessionStatus` (35=h) with:
- `TradSesStatus=101` (vendor-defined: rate limit warning)
- `Text="Rate limit warning: <remaining>/<capacity> tokens remaining (<pct>%)"`.

The warning is sent **at most once** per refill cycle. After the bucket refills above the threshold, the warning becomes eligible to fire again.

No warning is sent for the firm-level bucket (the session-level warning is sufficient to alert the participant).

---

## Order-to-Trade Ratio

### Rule OTR-1 — Order-to-Trade Ratio Monitoring

`OrderToTradeMonitor` tracks, per session, a rolling window of:
- **Order count**: number of `NewOrderSingle`, `OrderCancelRequest`, and `OrderCancelReplaceRequest` messages accepted (not rejected) within the window.
- **Trade count**: number of fill events (`ExecType=Fill` or `ExecType=PartialFill`) received for the session within the window.

The ratio is computed as `orderCount / tradeCount`. If `tradeCount` is zero, the ratio is treated as infinite.

The rolling window duration is configurable: `market.rate-limit.otr.window-seconds` (default: 300 — 5 minutes).

### Rule OTR-2 — OTR Enforcement (Configurable)

If `market.rate-limit.otr.max-ratio` is configured:

| Enforcement mode | Config value | Behaviour |
|-----------------|-------------|-----------|
| `MONITOR` | `market.rate-limit.otr.action=MONITOR` | Log a warning and increment `rate-limit.otr.breach` metric; no rejection |
| `REJECT` | `market.rate-limit.otr.action=REJECT` | Reject `NewOrderSingle` and `OrderCancelReplaceRequest` with `OrdRejReason=0`, `Text="Order-to-trade ratio exceeded"`. `OrderCancelRequest` is never rejected by OTR (risk-reducing). |

Default enforcement mode: `MONITOR`.

### Rule OTR-3 — OTR Exemptions

The following are exempt from OTR enforcement:
- `OrderCancelRequest` — risk-reducing; should never be blocked
- Sessions marked as market makers in `ParticipantRegistry` (`role=MARKET_MAKER`) — market makers have structurally high OTR due to continuous quoting obligations

---

## Metrics

### Rule RL-9 — Rate Limit Metrics

The following metrics are exposed via the standard observability pipeline (Feature 010):

| Metric | Type | Description |
|--------|------|-------------|
| `rate-limit.session.rejected` | Counter (per session) | Messages rejected by session bucket |
| `rate-limit.firm.rejected` | Counter (per firm) | Messages rejected by firm bucket |
| `rate-limit.session.utilization` | Gauge (per session) | Current bucket fill as percentage of capacity |
| `rate-limit.warning.sent` | Counter (per session) | Warning notifications sent |
| `rate-limit.otr.current` | Gauge (per session) | Current order-to-trade ratio |
| `rate-limit.otr.breach` | Counter (per session) | OTR threshold breaches |

---

## Interaction with Feature 004

Feature 027 supersedes Rule R-1 (message rate limit) in Feature 004. The validation order in Feature 004 remains the same — rate limiting is evaluated at step 11 — but the implementation changes from a simple per-second counter to the weight-based token bucket defined here.

Rule R-2 (maximum concurrent resting orders) in Feature 004 is unchanged and independent of rate limiting.

---

## Configuration

| Config Key | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.rate-limit.session.capacity` | integer ≥ 1 | required if rate limiting enabled | Maximum tokens per session bucket |
| `market.rate-limit.session.refill-per-second` | integer ≥ 1 | required if rate limiting enabled | Token refill rate per second |
| `market.rate-limit.weight.new-order` | decimal ≥ 0 | `1.0` | Weight for NewOrderSingle |
| `market.rate-limit.weight.cancel` | decimal ≥ 0 | `1.0` | Weight for OrderCancelRequest |
| `market.rate-limit.weight.cancel-replace` | decimal ≥ 0 | `1.0` | Weight for OrderCancelReplaceRequest |
| `market.rate-limit.weight.quote-request` | decimal ≥ 0 | `1.0` | Weight for QuoteRequest |
| `market.rate-limit.weight.quote` | decimal ≥ 0 | `1.0` | Weight for Quote |
| `market.rate-limit.weight.quote-response` | decimal ≥ 0 | `1.0` | Weight for QuoteResponse |
| `market.rate-limit.weight.quote-cancel` | decimal ≥ 0 | `1.0` | Weight for QuoteCancel |
| `market.rate-limit.firm.enabled` | boolean | `false` | Enable firm-level aggregate bucket |
| `market.rate-limit.firm.capacity` | integer ≥ 1 | required if firm enabled | Maximum tokens per firm bucket |
| `market.rate-limit.firm.refill-per-second` | integer ≥ 1 | required if firm enabled | Firm bucket refill rate |
| `market.rate-limit.warning-threshold-pct` | integer 1–99 | none (disabled) | Warning when bucket falls below this % |
| `market.rate-limit.otr.window-seconds` | integer ≥ 1 | `300` | Rolling window for OTR calculation |
| `market.rate-limit.otr.max-ratio` | decimal ≥ 0 | none (disabled) | Maximum permitted order-to-trade ratio |
| `market.rate-limit.otr.action` | `MONITOR`, `REJECT` | `MONITOR` | Action when OTR is exceeded |

---

## Edge Cases

| Case | Resolution |
|------|------------|
| Session has no rate limit configured (neither global nor per-session) | Rate limiting disabled for that session; all messages pass |
| Message weight is 0 for a message type | That message type is exempt from rate limiting; does not consume tokens |
| Firm bucket exhausted but session bucket has tokens | Message rejected (both must have sufficient tokens) |
| Session bucket exhausted but firm bucket has tokens | Message rejected |
| Token bucket underflows (fractional tokens after weight deduction) | Bucket tracks tokens as a `double`; message accepted if `remaining >= weight` before deduction |
| Burst: rapid messages within one second | Allowed up to bucket capacity; subsequent messages rejected until refill |
| Session reconnect (new Logon) | Session bucket resets to full capacity; firm bucket is not reset (other sessions in the firm may be active) |
| OTR ratio with zero trades in window | Ratio treated as infinite; breaches `max-ratio` if configured |
| OTR window straddles market close/open | Window slides naturally; counters reflect only messages within the window regardless of market state transitions |
| OTR REJECT mode and OrderCancelRequest | Cancel never rejected by OTR (Rule OTR-3) |
| Market maker session and OTR | Exempt from OTR enforcement (Rule OTR-3) |
| Rate-limited message that would also fail other pre-trade checks | Rate limit is evaluated at step 11 (Feature 004 validation order); earlier checks (instrument state, participant suspension, etc.) fire first |
| Multiple sessions for same firm; one session exhausts firm bucket | Other sessions in the firm are also rejected until firm bucket refills |
| Concurrent access to firm bucket from multiple session threads | Firm bucket requires thread-safe token deduction (atomic CAS or synchronized); session bucket does not (single-threaded per session) |

---

## Acceptance Criteria

| ID | Test Description | Type |
|----|-----------------|------|
| AC-RL-01 | Messages within session rate limit accepted | Unit |
| AC-RL-02 | Messages exceeding session rate limit rejected with correct Text | Unit |
| AC-RL-03 | Token bucket refills over time; previously rejected session can send again | Unit |
| AC-RL-04 | Burst up to capacity accepted; capacity+1 rejected | Unit |
| AC-RL-05 | NewOrderSingle with weight 1.0 consumes 1 token | Unit |
| AC-RL-06 | OrderCancelRequest with weight 0.5 consumes 0.5 tokens | Unit |
| AC-RL-07 | Message type with weight 0 does not consume tokens | Unit |
| AC-RL-08 | Custom weight configured per message type; correct number of tokens consumed | Unit |
| AC-RL-09 | Per-session override: session with custom capacity/refill uses those values, not global | Unit |
| AC-RL-10 | Firm-level bucket enabled: message deducts from both session and firm buckets | Unit |
| AC-RL-11 | Firm bucket exhausted, session bucket has tokens: message rejected with "Firm" in Text | Unit |
| AC-RL-12 | Session bucket exhausted, firm bucket has tokens: message rejected with "Session" in Text | Unit |
| AC-RL-13 | Multiple sessions in same firm: messages from all sessions deduct from shared firm bucket | Unit |
| AC-RL-14 | Firm bucket not enabled: only session bucket checked | Unit |
| AC-RL-15 | Rejected message does not consume tokens (Rule RL-7) | Unit |
| AC-RL-16 | Warning threshold configured: TradingSessionStatus sent when bucket drops below threshold | Unit |
| AC-RL-17 | Warning sent at most once per refill cycle; not repeated until bucket recovers | Unit |
| AC-RL-18 | No warning threshold configured: no TradingSessionStatus sent | Unit |
| AC-RL-19 | OTR monitor mode: ratio exceeds max, warning logged, metric incremented, message accepted | Unit |
| AC-RL-20 | OTR reject mode: NewOrderSingle rejected when ratio exceeds max | Unit |
| AC-RL-21 | OTR reject mode: OrderCancelRequest accepted even when ratio exceeds max (OTR-3) | Unit |
| AC-RL-22 | OTR reject mode: market maker session exempt from OTR enforcement (OTR-3) | Unit |
| AC-RL-23 | OTR with zero trades in window: ratio treated as infinite; breaches max-ratio | Unit |
| AC-RL-24 | OTR rolling window: messages outside window are excluded from count | Unit |
| AC-RL-25 | Session reconnect resets session bucket to full capacity | Integration |
| AC-RL-26 | Session reconnect does not reset firm bucket | Integration |
| AC-RL-27 | Metrics: rate-limit.session.rejected incremented on rejection | Unit |
| AC-RL-28 | Metrics: rate-limit.otr.current reflects correct ratio | Unit |
| AC-RL-29 | Rate limiting disabled when no config present: all messages accepted | Unit |
| AC-RL-30 | Firm bucket thread safety: concurrent deductions from multiple session threads produce correct token count | Concurrency |
