# Feature 027 — Capacity Management / Rate Limiting: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §2 for scope.
> Supersedes Rule R-1 in [Feature 004](../004-pre-trade-checks/requirements.md) with a weight-based token bucket, firm-level aggregation, warning thresholds, and order-to-trade ratio monitoring.

---

## Rules

### Rule RL-1 — Weight-Based Token Bucket (Per-Session)

Each FIX session is allocated a token bucket with:

- **Capacity** (`market.rate-limit.session.capacity`): maximum tokens the bucket can hold (also the initial fill). Determines burst allowance.
- **Refill rate** (`market.rate-limit.session.refill-per-second`): tokens added per second. Tokens are added continuously (not in a single burst at the start of each second). The bucket never exceeds capacity.

Each inbound order-entry message consumes tokens equal to its **message weight**. If the bucket contains fewer tokens than the message weight, the message is rejected.

Rate limiting protects the matching engine from message floods and ensures fair access across participants. Enforcement occurs in the session layer before commands reach the sequencer. Only order-entry messages are counted; session-level messages (Logon, Logout, Heartbeat, ResendRequest, SequenceReset) are never rate-limited.

### Rule RL-2 — Configurable Message Weights

Each message type has a configurable weight. Cancel message types (`OrderCancelRequest`, `QuoteCancel`) default to `0` (exempt); all other order-entry message types default to `1.0`.

| Message Type | Config Key | Default Weight |
|-------------|------------|----------------|
| `NewOrderSingle` (35=D) | `market.rate-limit.weight.new-order` | `1.0` |
| `OrderCancelRequest` (35=F) | `market.rate-limit.weight.cancel` | `0` |
| `OrderCancelReplaceRequest` (35=G) | `market.rate-limit.weight.cancel-replace` | `1.0` |
| `QuoteRequest` (35=R) | `market.rate-limit.weight.quote-request` | `1.0` |
| `Quote` (35=S) | `market.rate-limit.weight.quote` | `1.0` |
| `QuoteResponse` (35=AJ) | `market.rate-limit.weight.quote-response` | `1.0` |
| `QuoteCancel` (35=Z) | `market.rate-limit.weight.quote-cancel` | `0` |

Weights are decimal values >= 0. A weight of `0` means the message type is not counted (effectively exempt from rate limiting). Cancel message types (`OrderCancelRequest`, `QuoteCancel`) are exempt by default because cancels are risk-reducing: blocking a cancel can increase firm exposure and is operationally dangerous. This default is consistent with Feature 004 Rule R-1, which explicitly states that `OrderCancelRequest` does not consume a rate-limit token. Operators may set cancel weight > 0 to apply limits to cancels, but doing so should be documented in the operator runbook as a non-standard configuration with associated operational risk.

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

### Rule RL-4 — Firm Aggregate Bucket (Optional)

If `market.rate-limit.firm.enabled` is `true`, a second token bucket is maintained per firm (as defined by `FirmRegistry` from Feature 004, Rule WT-1). Every order-entry message from any session belonging to the firm deducts from the firm bucket in addition to the session bucket.

Both buckets must have sufficient tokens for the message to be accepted. If either bucket is exhausted, the message is rejected.

- **Capacity** (`market.rate-limit.firm.capacity`): maximum tokens.
- **Refill rate** (`market.rate-limit.firm.refill-per-second`): tokens added per second.

The firm bucket uses the same message weights as the session bucket (Rule RL-2).

### Rule RL-5 — Per-Firm Override

Individual firms may override the global firm bucket parameters via `FirmRegistry` configuration. If no per-firm override exists, the global `market.rate-limit.firm.*` values apply.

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

> **Note on `OrderCancelRequest` and `QuoteCancel`:** These message types default to weight `0` (Rule RL-2) and are therefore never rate-limited under the default configuration. The rejection rows above for `OrderCancelRequest` and `QuoteCancel` only apply if the operator has explicitly set `market.rate-limit.weight.cancel` or `market.rate-limit.weight.quote-cancel` to a value > 0. Operators who do so accept the operational risk of blocking risk-reducing cancel messages.

The `Text` field includes whether the session or firm limit was breached: `"Session message rate limit exceeded"` or `"Firm message rate limit exceeded"`.

### Rule RL-7 — Rejection Does Not Consume Tokens

A rejected message does not deduct tokens from either bucket. This prevents a single burst from draining the bucket on rejections alone.

### Rule RL-8 — Warning Notification (Optional)

If `market.rate-limit.warning-threshold-pct` is configured (integer 1–99), the session layer sends a warning when the session bucket falls below the threshold percentage of capacity.

The warning is delivered as a FIX `TradingSessionStatus` (35=h) with:
- `TradSesStatus=101` (vendor-defined: rate limit warning)
- `Text="Rate limit warning: <remaining>/<capacity> tokens remaining (<pct>%)"`.

The warning is sent **at most once** per refill cycle. After the bucket refills above the threshold, the warning becomes eligible to fire again.

No warning is sent for the firm-level bucket (the session-level warning is sufficient to alert the participant).

### Rule OTR-1 — Order-to-Trade Ratio Monitoring

`OrderToTradeMonitor` tracks, per `participantId`, a rolling window of:
- **Order count**: number of `NewOrderSingle`, `OrderCancelRequest`, and `OrderCancelReplaceRequest` messages accepted (not rejected) within the window.
- **Trade count**: number of fill events (`ExecType=Fill` or `ExecType=PartialFill`) received for the participant within the window.

The ratio is computed as `orderCount / tradeCount`. If `tradeCount` is zero, the ratio is treated as infinite.

The rolling window duration is configurable: `market.rate-limit.otr.window-seconds` (default: 300 — 5 minutes).

> **Cancel/replace event count:** An `OrderCancelReplaceRequest` counts as **1 order event** in the OTR numerator — not 2. Although a cancel/replace atomically cancels the prior order version and creates a new one, it is a single message and a single "order modification" in the sense of MiFID II RTS 6 Article 17 ("orders submitted, including order modifications and cancellations"). Counting it as 2 would double-penalize modifications and is inconsistent with every major EU-regulated venue.

> **Zero-fill IOC:** An IOC order that reaches the matching layer and is expired with no fill (`ExecType=Expired`) is an accepted order — it passed all pre-trade checks. It increments the OTR order count by 1. It produces no fill event, so the trade count is not incremented. The OTR ratio increases. This is intentional and correct under MiFID II RTS 6: the participant submitted an order that consumed exchange resources without producing a trade. The inflated ratio correctly reflects aggressive marketable-IOC activity.

> **OTR monitor scope — per `participantId`, not per `SenderCompID`:** `OrderToTradeMonitor` is keyed on `participantId` (the stable participant identity from `ParticipantRegistry`), not on `SenderCompID` (FIX session identity). A participant with multiple concurrent sessions has all messages counted against the same rolling window. A session reconnect (new `Logon`, with or without `ResetSeqNumFlag=Y`) **does not reset the OTR window**. The window advances purely by elapsed time. Resetting on reconnect would allow a participant to game OTR enforcement by disconnecting when approaching the threshold — this is not compliant with MiFID II RTS 6 Article 17, which measures OTR per investment firm.

> **RFQ messages excluded from OTR:** `QuoteRequest`, `Quote`, and `QuoteResponse` are not counted in the OTR order count or trade count. OTR monitoring targets order stuffing in the continuous order book — submitting and cancelling large volumes of orders with no intent to trade. RFQ messages are part of a bilateral negotiated workflow with a fundamentally different character; a `QuoteRequest` is an inquiry, not a firm order placement, and `Quote`/`QuoteResponse` are negotiation steps rather than speculative commitments. Excluding RFQ messages is consistent with the approach taken by major EU-regulated hybrid CLOB+RFQ venues (Euronext, Deutsche Börse Xetra, LSE) and reflects ESMA's focus of MiFID II RTS 6 OTR monitoring on continuous order book activity. Fills resulting from RFQ executions are also excluded from the OTR trade count for symmetry.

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

### Rule RL-10 — Interaction with Feature 004

Feature 027 supersedes Rule R-1 (message rate limit) in Feature 004. The validation order in Feature 004 remains the same — rate limiting is evaluated at step 11 — but the implementation changes from a simple per-second counter to the weight-based token bucket defined here.

Rule R-2 (maximum concurrent resting orders) in Feature 004 is unchanged and independent of rate limiting.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-RL-01 | Messages within session rate limit accepted | Unit |
| AC-RL-02 | Messages exceeding session rate limit rejected with correct Text | Unit + System |
| AC-RL-03 | Token bucket refills over time; previously rejected session can send again | Unit + System |
| AC-RL-04 | Burst up to capacity accepted; capacity+1 rejected | Unit |
| AC-RL-05 | NewOrderSingle with weight 1.0 consumes 1 token | Unit |
| AC-RL-06 | OrderCancelRequest with weight 0.5 consumes 0.5 tokens | Unit |
| AC-RL-07 | Message type with weight 0 does not consume tokens | Unit |
| AC-RL-08 | Custom weight configured per message type; correct number of tokens consumed | Unit |
| AC-RL-09 | Per-session override: session with custom capacity/refill uses those values, not global | Unit |
| AC-RL-10 | Firm-level bucket enabled: message deducts from both session and firm buckets | Unit |
| AC-RL-11 | Firm bucket exhausted, session bucket has tokens: message rejected with "Firm" in Text | Unit |
| AC-RL-12 | Session bucket exhausted, firm bucket has tokens: message rejected with "Session" in Text | Unit |
| AC-RL-13 | Multiple sessions in same firm: messages from all sessions deduct from shared firm bucket | Unit + System |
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
| AC-RL-31 | `OrderCancelReplaceRequest` accepted by session layer: OTR order count incremented by 1, not 2; the prior order version does not contribute an additional cancel event | Unit |
| AC-RL-32 | IOC order accepted by session layer, expired by matching engine with no fill (`ExecType=Expired`): OTR order count incremented by 1; OTR trade count unchanged; OTR ratio increases correctly | Integration |
| AC-RL-33 | Session reconnect (`Logon` with same `participantId`): OTR rolling window preserved; order count and trade count from before reconnect remain in the window; ratio unchanged by the reconnect event | Integration |
| AC-RL-34 | Two concurrent sessions with the same `participantId` (`SenderCompID` A and B): orders from both sessions count against the same OTR rolling window; combined order count reflects messages from both sessions | Integration |
| AC-RL-35 | `OrderCancelRequest` with default config (cancel weight=0): does not consume session bucket tokens; accepted even when bucket is exhausted | Unit |
| AC-RL-36 | `QuoteCancel` with default config (cancel weight=0): does not consume session bucket tokens; accepted even when bucket is exhausted | Unit |
| AC-RL-37 | `OrderCancelRequest` with `market.rate-limit.weight.cancel=0.5`: consumes 0.5 tokens; rejected when bucket has fewer than 0.5 tokens | Unit |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.rate-limit.session.capacity` | integer >= 1 | required if rate limiting enabled | Maximum tokens per session bucket |
| `market.rate-limit.session.refill-per-second` | integer >= 1 | required if rate limiting enabled | Token refill rate per second |
| `market.rate-limit.weight.new-order` | decimal >= 0 | `1.0` | Weight for NewOrderSingle |
| `market.rate-limit.weight.cancel` | decimal >= 0 | `0` | Weight for OrderCancelRequest (default 0 = exempt; cancels are risk-reducing) |
| `market.rate-limit.weight.cancel-replace` | decimal >= 0 | `1.0` | Weight for OrderCancelReplaceRequest |
| `market.rate-limit.weight.quote-request` | decimal >= 0 | `1.0` | Weight for QuoteRequest |
| `market.rate-limit.weight.quote` | decimal >= 0 | `1.0` | Weight for Quote |
| `market.rate-limit.weight.quote-response` | decimal >= 0 | `1.0` | Weight for QuoteResponse |
| `market.rate-limit.weight.quote-cancel` | decimal >= 0 | `0` | Weight for QuoteCancel (default 0 = exempt; cancels are risk-reducing) |
| `market.rate-limit.firm.enabled` | boolean | `false` | Enable firm-level aggregate bucket |
| `market.rate-limit.firm.capacity` | integer >= 1 | required if firm enabled | Maximum tokens per firm bucket |
| `market.rate-limit.firm.refill-per-second` | integer >= 1 | required if firm enabled | Firm bucket refill rate |
| `market.rate-limit.warning-threshold-pct` | integer 1–99 | none (disabled) | Warning when bucket falls below this % |
| `market.rate-limit.otr.window-seconds` | integer >= 1 | `300` | Rolling window for OTR calculation |
| `market.rate-limit.otr.max-ratio` | decimal >= 0 | none (disabled) | Maximum permitted order-to-trade ratio |
| `market.rate-limit.otr.action` | `MONITOR`, `REJECT` | `MONITOR` | Action when OTR is exceeded |

## Edge Cases

- Session has no rate limit configured (neither global nor per-session): Rate limiting disabled for that session; all messages pass.
- Message weight is 0 for a message type: That message type is exempt from rate limiting; does not consume tokens.
- Firm bucket exhausted but session bucket has tokens: Message rejected (both must have sufficient tokens).
- Session bucket exhausted but firm bucket has tokens: Message rejected.
- Token bucket underflows (fractional tokens after weight deduction): Bucket tracks tokens as a `double`; message accepted if `remaining >= weight` before deduction.
- Burst: rapid messages within one second: Allowed up to bucket capacity; subsequent messages rejected until refill.
- Session reconnect (new Logon): Session bucket resets to full capacity; firm bucket is not reset (other sessions in the firm may be active). OTR rolling window is **not** reset — it is keyed on `participantId` and persists across reconnects (see Rule OTR-1).
- OTR ratio with zero trades in window: Ratio treated as infinite; breaches `max-ratio` if configured.
- OTR window straddles market close/open: Window slides naturally; counters reflect only messages within the window regardless of market state transitions.
- Cancel/replace accepted: OTR order count incremented by 1 (not 2); the replacement is a single modification event (Rule OTR-1).
- IOC expires with no fill: OTR order count +1, trade count unchanged; ratio inflates correctly (Rule OTR-1).
- OTR REJECT mode and OrderCancelRequest: Cancel never rejected by OTR (Rule OTR-3).
- Market maker session and OTR: Exempt from OTR enforcement (Rule OTR-3).
- Rate-limited message that would also fail other pre-trade checks: Rate limit is evaluated at step 11 (Feature 004 validation order); earlier checks (instrument state, participant suspension, etc.) fire first.
- Multiple sessions for same firm; one session exhausts firm bucket: Other sessions in the firm are also rejected until firm bucket refills.
- Concurrent access to firm bucket from multiple session threads: Firm bucket requires thread-safe token deduction (atomic CAS or synchronized); session bucket does not (single-threaded per session).

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [004 — Pre-Trade Checks](../004-pre-trade-checks/requirements.md) | Supersedes Rule R-1; rate limiting remains at validation step 11 |
| [010 — Observability](../010-observability/requirements.md) | Metrics exposed via standard observability pipeline |
| [020 — Kill Switch](../020-kill-switch/requirements.md) | Kill switch blocking supersedes rate limiting (checked at step 0 before step 11) |
