# Feature 004 — Pre-Trade Checks: Requirements

> See [design.md](design.md) for summary, scope, and derivation notes.
> See [../../system/constitution.md](../../system/constitution.md) §6 for related system-level success criteria.

---

## Validation Order

`PreTradeValidator` applies checks in the following order. The first failure produces an `ExecutionReport` rejection (`ExecType=Rejected, OrdStatus=Rejected`) or `OrderCancelReject` for cancel/replace, and processing stops.

`OrderCancelRequest` is exempt from all checks except steps 3, 4, and 10 (instrument state, participant suspension, and duplicate ClOrdID of the cancel request itself are not enforced — see individual rules).

| Step | Rule | Applies to |
|------|------|-----------|
| 1 | TimeInForce value supported | NOS, C/R |
| 2 | Instrument trading mode (TM-1) | NOS, C/R |
| 3 | Instrument trading state | NOS, C/R, Cancel |
| 4 | Participant suspended or restricted | NOS, C/R, Cancel |
| 5 | Participant authorized for symbol | NOS, C/R |
| 6 | TransactTime staleness and future skew | NOS, C/R |
| 7 | Trading hours | NOS, C/R |
| 8 | GTD expiry | NOS, C/R |
| 9 | Market phase / order type compatibility | NOS, C/R |
| 10 | Duplicate ClOrdID | NOS, C/R |
| 11 | Message rate limit | NOS, C/R |
| 12 | Max concurrent resting orders | NOS |
| 13 | Tick-size conformance | NOS, C/R (if price changes) |
| 14 | Absolute price bounds | NOS, C/R (if price changes) |
| 15 | Price band check | NOS, C/R (if price changes) |
| 16 | Stop price sanity | NOS, C/R (if stop price changes) |
| 17 | Minimum quantity (Q-1) | NOS, C/R |
| 18 | Maximum quantity (Q-2) | NOS, C/R |
| 19 | Lot-size conformance (Q-3) | NOS, C/R |
| 20 | MinQty validation (Q-4) | NOS, C/R |
| 21 | Iceberg DisplayQty validation (Q-5) | NOS, C/R |
| 22 | Notional value cap | NOS, C/R |
| 23 | Open order exposure | NOS, C/R (delta only) |
| 24 | Position limit | NOS, C/R |
| 25 | Daily traded volume / notional | NOS |
| 26 | Short sell marking | NOS, C/R |
| 27 | Short sale price test (SSR) | NOS, C/R |
| 28 | Firm-level wash trade check | NOS, C/R |

NOS = `NewOrderSingle`; C/R = `OrderCancelReplaceRequest`; Cancel = `OrderCancelRequest`

**RFQ messages** (`QuoteRequest`, `Quote`, `QuoteResponse`) run a separate validation sequence: RF-1 first, then RF-2 or RF-3 (depending on message type), then RF-4, RF-5, RF-6 (where applicable). All other rules (P-1..WT-1) do not apply to RFQ messages unless explicitly noted in the rule.

---

## Price Validation Rules

All price values are in internal fixed-point representation (price × 10,000).

### Rule P-1 — Tick-Size Conformance

Applies to: limit price on Limit, IOC, FOK, StopLimit orders; stop price on Stop and StopLimit orders.

A price is tick-size conformant if `price mod tick-size == 0`. If the remainder is non-zero, reject with `OrdRejReason=0`, `Text="Price not a multiple of tick size"`.

Market orders carry no limit price; tick-size conformance does not apply.

### Rule P-2 — Absolute Price Bounds (Optional)

Applies to: the same fields as Rule P-1.

If `min-price` is configured and `price < min-price`, reject with `OrdRejReason=3`, `Text="Price below minimum"`.

If `max-price` is configured and `price > max-price`, reject with `OrdRejReason=3`, `Text="Price above maximum"`.

Either bound may be configured independently.

### Rule P-3 — Price Band Check (Optional)

Applies to: limit price on Limit, IOC, FOK, StopLimit orders; stop price on Stop and StopLimit orders.

If `price-band` is configured (globally or per-instrument override), a price is valid if:

```
|price - reference| ≤ reference × (width-bps / 10000)
```

where `reference` is:

| Config value | Reference price |
|-------------|----------------|
| `LAST_TRADE` | Most recent fill price for this instrument known to the session layer |
| `BEST_OPPOSITE` | Best ask price (for buy orders) or best bid price (for sell orders) |

If the live reference price is unavailable but a persisted reference price was loaded from `ReferencePriceStore` at startup, the persisted value is used (it resides in the same `LastTradePriceCache`). If neither live nor persisted reference is available, the check is skipped and the order is accepted. See [ADR 012](../../system/decisions/012-reference-price-persistence.md).

`width-bps` must be ≥ 1 when the price band is enabled. A value of `0` would accept only prices exactly equal to the reference, which is operationally equivalent to disabling the instrument for limit orders. The process fails to start if `price-band.enabled=true` and `width-bps < 1`.

A price outside the band is rejected with `OrdRejReason=3`, `Text="Price outside permitted band"`.

Market orders are not subject to the price band check; price risk for market orders is managed at execution time by the matching-layer price-protection collar.

---

## Quantity Validation Rules

### Rule Q-1 — Minimum Quantity

If `min-qty` is configured and `orderQty < min-qty`, reject with `OrdRejReason=3`, `Text="Quantity below minimum"`.

### Rule Q-2 — Maximum Quantity

If `max-qty` is configured and `orderQty > max-qty`, reject with `OrdRejReason=3`, `Text="Quantity above maximum"`.

### Rule Q-3 — Lot-Size Conformance

If `lot-size` is configured and > 1, and `orderQty mod lot-size ≠ 0`, reject with `OrdRejReason=0`, `Text="Quantity not a multiple of lot size"`.

### Rule Q-4 — MinQty Validation

If `MinQty` (FIX tag 110) is present on a `NewOrderSingle`:

1. `MinQty` must be greater than zero. If `MinQty ≤ 0`, reject with `OrdRejReason=0`, `Text="MinQty must be positive"`.
2. `MinQty` must not exceed `OrderQty`. If `MinQty > OrderQty`, reject with `OrdRejReason=0`, `Text="MinQty exceeds OrderQty"`.
3. If `lot-size` is configured and > 1, `MinQty mod lot-size` must equal 0. If not, reject with `OrdRejReason=0`, `Text="MinQty not a multiple of lot size"`.

If `MinQty` is absent or zero, Rule Q-4 is skipped.

### Rule Q-5 — Iceberg DisplayQty Validation

If `DisplayQty` (FIX tag 1138) is present on a `NewOrderSingle` (indicating an iceberg order):

1. `DisplayQty` must be greater than zero. If `DisplayQty ≤ 0`, reject with `OrdRejReason=0`, `Text="DisplayQty must be positive"`.
2. `DisplayQty` must not exceed `OrderQty`. If `DisplayQty > OrderQty`, reject with `OrdRejReason=0`, `Text="DisplayQty exceeds OrderQty"`.
3. `DisplayQty` must meet the per-instrument minimum display quantity: `DisplayQty >= instrument.minDisplayQty`. If not, reject with `OrdRejReason=0`, `Text="DisplayQty below instrument minimum"`.

If `DisplayQty` is absent or zero, Rule Q-5 is skipped (the order is a regular non-iceberg order).

**Cancel/replace:** the new `OrderQty` is validated against Rules Q-1, Q-2, and Q-3. `MinQty` is validated against Q-4 if present. `DisplayQty` is validated against Q-5 if present. Price fields are validated against Rules P-1, P-2, and P-3 only if they differ from the current order's price.

---

## Date/Time Validation Rules

### Rule T-1 — TransactTime Staleness (Optional)

If `market.pre-trade.transact-time-max-age-seconds` is configured, validate that `serverClock - transactTime ≤ maxAgeSeconds`. If older, reject with `OrdRejReason=4`, `Text="TransactTime too old"`.

### Rule T-2 — TransactTime Future Skew (Optional)

If `market.pre-trade.transact-time-max-age-seconds` is configured, also validate that `transactTime - serverClock ≤ maxAgeSeconds`. This catches clock-skew replay attacks and misconfigured client clocks. If the condition fails, reject with `OrdRejReason=4`, `Text="TransactTime too far in the future"`.

### Rule T-3 — Trading Hours Enforcement (Optional)

If `market.pre-trade.trading-hours` is configured, orders arriving outside the `[open, close)` window are rejected with `OrdRejReason=2`, `Text="Market not open"`.

Times are UTC. `open` is inclusive; `close` is exclusive.

This check applies to `NewOrderSingle` and `OrderCancelReplaceRequest`. `OrderCancelRequest` for resting orders is exempt.

### Rule T-4 — GTD Expiry Validation

For `TimeInForce=GTD`, `ExpireDate` (tag 432) must be present and, if `ExpireTime` (tag 126) is also present, the combined `ExpireDate + ExpireTime` must be in the future at submission. If either condition fails, reject with `OrdRejReason=4`, `Text="GTD expiry is in the past"`.

---

## Instrument State Rules

### Rule TM-1 — Instrument Trading Mode

If a `NewOrderSingle` or `OrderCancelReplaceRequest` references an instrument whose `tradingMode` is `RFQ`, reject with `OrdRejReason=2`, `Text="Instrument is RFQ-only"`.

Only `tradingMode=ORDER` or `tradingMode=BOTH` instruments accept order-entry messages. `OrderCancelRequest` is exempt (participants must be able to cancel resting orders even if the instrument's trading mode is later changed to `RFQ`).

### Rule I-1 — Instrument Trading State

Every instrument has a `TradingState` maintained by `InstrumentStateStore`. Valid states:

| State | Meaning |
|-------|---------|
| `CONTINUOUS` | Normal trading; all order types accepted |
| `PRE_OPEN` | Pre-open period; limit orders accepted; see Rule I-2 for restrictions |
| `OPENING_AUCTION` | Opening auction uncrossing; book frozen; see Rule I-2 |
| `INTRADAY_AUCTION` | Intraday auction; collection or uncrossing sub-phase; see Rule I-2 |
| `PRE_CLOSE` | Pre-close period; limit orders accepted; see Rule I-2 |
| `CLOSING_AUCTION` | Closing auction uncrossing; book frozen; see Rule I-2 |
| `POST_CLOSE` | Post-close period; behaviour depends on configured mode; see Rule I-2 |
| `HALTED` | Trading halted; all new orders and cancel/replace rejected; resting orders are retained in the book and resume normal participation when trading resumes to CONTINUOUS or INTRADAY_AUCTION |
| `SUSPENDED` | Instrument suspended; all new orders and cancel/replace rejected |
| `CLOSED` | Market closed; all new orders rejected |

If `TradingState` is `HALTED`, `SUSPENDED`, or `CLOSED`, reject `NewOrderSingle` and `OrderCancelReplaceRequest` with `OrdRejReason=2`, `Text="Instrument not available for trading"`.

If `TradingState` is `OPENING_AUCTION` or `CLOSING_AUCTION` (uncrossing phase) or `INTRADAY_AUCTION` in uncrossing sub-phase, reject all messages (including `OrderCancelRequest`) with `OrdRejReason=2`, `Text="Instrument in auction uncrossing"`.

`OrderCancelRequest` is accepted in all other states (participants must be able to cancel resting orders during halts, post-close, and auction collection phases).

> **Full details:** See [Feature 016 — Market Phases and Auctions](../016-market-phases-auctions/requirements.md) for the complete state machine, auction rules, circuit breaker, and POST_CLOSE modes.

### Rule I-2 — Market Phase / Order Type Compatibility (Optional)

If `market.pre-trade.market-phase-enforcement` is enabled, certain order types are restricted by market phase:

| State | Market Orders | IOC / FOK | Limit Orders | Stop Orders | Cancel | Cancel/Replace |
|-------|--------------|-----------|--------------|-------------|--------|----------------|
| `CLOSED` | Rejected | Rejected | Rejected | Rejected | Accepted | Rejected |
| `PRE_OPEN` | Rejected | Rejected | Accepted | Rejected | Accepted | Accepted |
| `OPENING_AUCTION` | Rejected | Rejected | Rejected | Rejected | Rejected | Rejected |
| `CONTINUOUS` | Accepted | Accepted | Accepted | Accepted | Accepted | Accepted |
| `INTRADAY_AUCTION` (collection) | Rejected | Rejected | Accepted | Rejected | Accepted | Accepted |
| `INTRADAY_AUCTION` (uncrossing) | Rejected | Rejected | Rejected | Rejected | Rejected | Rejected |
| `PRE_CLOSE` | Rejected | Rejected | Accepted | Rejected | Accepted | Accepted |
| `CLOSING_AUCTION` | Rejected | Rejected | Rejected | Rejected | Rejected | Rejected |
| `POST_CLOSE` (TRADE_AT_LAST) | Rejected | Rejected | Accepted (closing price only) | Rejected | Accepted | Rejected |
| `POST_CLOSE` (NO_ENTRY) | Rejected | Rejected | Rejected | Rejected | Accepted | Rejected |
| `HALTED` | Rejected | Rejected | Rejected | Rejected | Accepted | Rejected |
| `SUSPENDED` | Rejected | Rejected | Rejected | Rejected | Accepted | Rejected |

Rejection: `OrdRejReason=2`, `Text="Order type not permitted in current market phase"`.

---

## Account and Participant Rules

### Rule A-1 — Participant Suspended or Restricted

`ParticipantRegistry` maps each `SenderCompID` to a `ParticipantRecord` containing a `suspended` flag. If `suspended=true`, reject `NewOrderSingle` and `OrderCancelReplaceRequest` with `OrdRejReason=0`, `Text="Participant suspended"`.

`OrderCancelRequest` is accepted even when the participant is suspended, so that participants can clean up resting orders.

**Kill switch:** `ParticipantRecord` also carries a `killSwitchActive` flag, set by operator action (admin API or control command). When `killSwitchActive=true`, the participant is treated identically to `suspended=true` for Rule A-1 purposes: `NewOrderSingle` and `OrderCancelReplaceRequest` are rejected with `OrdRejReason=0`, `Text="Kill switch active"`. `OrderCancelRequest` remains accepted. The kill switch is operationally distinct from suspension — it is temporary, operator-initiated, and may be scoped to a specific account or session. When the kill switch is deactivated, order entry resumes without requiring a session reconnect.

### Rule A-2 — Participant Symbol Authorization (Optional)

If `ParticipantRegistry` holds a non-empty `authorizedSymbols` set for the session's `SenderCompID`, the requested symbol must appear in that set. If not, reject with `OrdRejReason=1`, `Text="Participant not authorized to trade this symbol"`.

If no authorization list is configured for a participant, all symbols are permitted.

> **Authorization revocation:** If a symbol is removed from a participant's `authorizedSymbols` set at runtime, existing resting orders for that symbol are **not** automatically cancelled. They remain in the book until filled, cancelled by the participant, or cancelled at market close. If immediate removal is required, the operator must issue a cancel-all for the affected session.

---

## Duplicate and Replay Rules

### Rule D-1 — Duplicate ClOrdID

Within a FIX session, `ClOrdID` (tag 11) must be unique across all `NewOrderSingle` messages. A `ClOrdID` that was used — whether the order is currently open, fully filled, or cancelled — must not be reused within the same session. Duplicate detection persists for the lifetime of the session connection; it resets only on session-level `Logon` with `ResetSeqNumFlag=Y`.

For `OrderCancelReplaceRequest`, the new `ClOrdID` (tag 11) must also not have been previously used as a `NewOrderSingle` or `OrderCancelReplaceRequest` `ClOrdID` in the same session.

`ClOrdID` uniqueness is session-scoped: the same `ClOrdID` value appearing in different FIX sessions is not a violation.

Rejection: `OrdRejReason=6`, `Text="Duplicate ClOrdID"`.

---

## Rate and Capacity Rules

### Rule R-1 — Message Rate Limit (Optional)

If `market.pre-trade.rate-limit.orders-per-second` is configured, each session is allocated a per-second token bucket of that capacity. Each `NewOrderSingle` and `OrderCancelReplaceRequest` consumes one token. If no tokens remain, reject with `ExecutionReport`, `ExecType=Rejected`, `OrdRejReason=0`, `Text="Order rate limit exceeded"`. The rejection is a standard `ExecutionReport` (not a `BusinessMessageReject`), because the message is structurally valid and the MsgType is supported — it is rejected for a business-level policy reason.

`OrderCancelRequest` does not consume a rate-limit token.

Tokens refill at the start of each second. Burst configuration (`market.pre-trade.rate-limit.burst`) allows a one-time burst up to `burst` tokens above the per-second limit.

### Rule R-2 — Maximum Concurrent Resting Orders (Optional)

`OpenOrderTracker` maintains a per-session count of resting (open and partially filled) orders. If `market.pre-trade.max-resting-orders` is configured and the session's resting count equals the limit, reject new orders with `OrdRejReason=3`, `Text="Maximum resting orders reached"`.

A per-symbol limit can additionally be configured under `market.instruments[*].max-resting-orders`.

The resting count decreases when an order is fully filled, cancelled, or expired. `OrderCancelReplaceRequest` does not increment the count (the order is already resting).

---

## Notional and Risk Rules

All notional values use the same fixed-point representation as prices (× 10,000 per unit price, × 1 for quantity).

### Rule N-1 — Notional Value Cap (Optional)

If `market.pre-trade.max-order-notional` is configured (per-instrument or global), validate:

```
limitPrice × orderQty ≤ maxOrderNotional
```

For market orders, the reference price for notional calculation follows this fallback chain:

1. If a price-protection collar is configured, compute the collar limit price (reference + width) as the worst-case price. The reference price is resolved from `LastTradePriceCache` (which includes persisted values loaded from `ReferencePriceStore` at startup).
2. If a collar is configured but no reference price is available (no live `LAST_TRADE`, no live `BEST_OPPOSITE`, no persisted reference), **skip** Rule N-1 for this market order. The matching-layer collar will independently reject the order if no reference price is available (see Feature 001, Rule 9 — collar fallback chain terminates in REJECT). Pre-trade notional checking cannot produce a meaningful bound without a price.
3. If no collar is configured, Rule N-1 is skipped for market orders.

> **Note:** In all cases where N-1 is skipped for market orders (steps 2 and 3), the matching layer's own protections apply: the price collar (if configured) bounds the fill price, and `REJECT_IF_EMPTY` mode (if configured) prevents fills on an empty book. Operators who require a notional check on every order should use limit orders or ensure a reference price is always available (see [ADR 012](../../system/decisions/012-reference-price-persistence.md)).

See [ADR 012](../../system/decisions/012-reference-price-persistence.md).

Rejection: `OrdRejReason=3`, `Text="Order notional exceeds maximum"`.

### Rule N-2 — Open Order Exposure (Optional)

`OpenOrderTracker` maintains a per-session running sum of `(price × qty)` for all resting orders. If `market.pre-trade.max-open-exposure` is configured and `currentExposure + newOrderNotional > maxOpenExposure`, reject with `OrdRejReason=3`, `Text="Open order exposure limit exceeded"`.

For `OrderCancelReplaceRequest`: only the delta `(newNotional - oldNotional)` is added to the running sum. If the delta is negative (qty reduced or price lowered), the check always passes.

The running sum decreases as orders are filled, cancelled, or expired.

### Rule N-3 — Position Limit (Optional)

`PositionStore` tracks, per `(participantId, instrumentId)`, cumulative fills:
- `longQty` — total quantity bought and filled
- `shortQty` — total quantity sold and filled
- `netQty = longQty - shortQty`

If `market.pre-trade.max-net-long-position` is configured and a buy order would cause `netQty + orderQty > maxNetLong`, reject with `OrdRejReason=3`, `Text="Position limit exceeded"`.

If `market.pre-trade.max-net-short-position` is configured and a sell order would cause `netQty - orderQty < -maxNetShort`, reject with `OrdRejReason=3`, `Text="Position limit exceeded"`.

If `market.pre-trade.max-gross-position` is configured and `longQty + shortQty + orderQty > maxGross`, reject with `OrdRejReason=3`, `Text="Gross position limit exceeded"`.

`PositionStore` is updated from `MatchingEvent` fill notifications in the session layer. Only executed (filled) quantity is tracked; resting order quantity is not counted toward position until a fill occurs.

### Rule N-4 — Daily Traded Volume / Notional (Optional)

`DailyVolumeStore` tracks, per `(participantId, instrumentId)`, cumulative filled volume since market open:
- `dailyCumQty` — total filled quantity
- `dailyCumNotional` — total filled notional

If `market.pre-trade.max-daily-qty` is configured and `dailyCumQty + orderQty > maxDailyQty`, reject with `OrdRejReason=3`, `Text="Daily volume limit exceeded"`.

If `market.pre-trade.max-daily-notional` is configured and `dailyCumNotional + orderNotional > maxDailyNotional`, reject with `OrdRejReason=3`, `Text="Daily notional limit exceeded"`.

Both counters reset at market open (`TradingScheduler` broadcasts a `ResetDailyCounters` signal on `MarketStateManager` OPEN event). `OrderCancelReplaceRequest` is not re-checked for daily volume since no additional quantity is introduced.

---

## Order Consistency Rules

### Rule C-1 — Stop Price Sanity (Optional)

If `market.pre-trade.stop-price-sanity` is enabled and a reference price is available (`LastTradePriceCache`), validate that the stop price is on the correct side of the market:

| Order side | Valid stop price |
|-----------|-----------------|
| Buy (stop-buy) | stop price > reference price (triggers above current market) |
| Sell (stop-sell) | stop price < reference price (triggers below current market) |

A stop price equal to the reference price is rejected (it would trigger immediately upon submission).

If no live reference price is available but a persisted reference price was loaded from `ReferencePriceStore` at startup, the persisted value is used. If neither live nor persisted reference is available, the check is skipped.

Rejection: `OrdRejReason=0`, `Text="Stop price would trigger immediately"`.

**Stop-limit price relationship:** For stop-limit orders (OrdType=4), the limit price must be on the correct side of the stop price to ensure the converted limit order is marketable when triggered:

| Order side | Valid relationship |
|-----------|-------------------|
| Buy stop-limit | limit price ≥ stop price |
| Sell stop-limit | limit price ≤ stop price |

A buy stop-limit with `limitPrice < stopPrice` would trigger above the stop price but place a limit order below it — the order could never fill. Similarly, a sell stop-limit with `limitPrice > stopPrice` would be unreachable. Both are rejected with `OrdRejReason=0`, `Text="Stop-limit price relationship invalid"`.

This check is always applied when the order is a stop-limit, regardless of whether `stop-price-sanity` is enabled (it does not depend on a reference price).

---

## Short Sell Rules

### Rule SS-1 — Short Sell Marking (Optional)

If `market.pre-trade.short-sell-enforcement` is enabled, orders with `Side=5` (SellShort) or `Side=6` (SellShortExempt) must include FIX tag 114 (`LocateReqd=N`, indicating a locate has been obtained) or have a pre-approved locate on record in `ParticipantRegistry`.

`SellShortExempt` (Side=6) bypasses the locate requirement but is logged for regulatory audit purposes.

If a short sell locate is required but not present: `OrdRejReason=0`, `Text="Short sell locate required"`.

If short sell enforcement is not configured, Rule SS-1 is skipped for all orders.

### Rule SS-2 — Short Sale Price Test / SSR (Optional)

If `market.pre-trade.ssr-enforcement` is enabled and `ShortSaleStateCache` marks the instrument as SSR-triggered (e.g. price has declined ≥10% from prior close), short sell orders (`Side=5`) must be priced strictly above the current best bid on this venue (`BestPriceCache.bestBidPx`).

> **Scope note:** This system is a single-venue matching engine and does not aggregate a national best bid (NBBO). `BestPriceCache.bestBidPx` reflects this venue's top-of-book bid only. In a multi-venue deployment, an external NBBO feed would replace this reference; that integration is out of scope for v1.

If `orderPrice ≤ bestBidPx`, reject with `OrdRejReason=3`, `Text="Short sale price test: price must be above best bid"`.

`SellShortExempt` (Side=6) orders bypass Rule SS-2.

If SSR is not triggered for the instrument, Rule SS-2 is skipped.

---

## RFQ Validation Rules

These rules apply to `QuoteRequest` (35=R) and `Quote` (35=S) messages. They run in the same `PreTradeValidator` pipeline before the message is forwarded to the RFQ engine. `QuoteResponse` (35=AJ) is validated only by Rules RF-1 and RF-2.

### Rule RF-1 — Instrument Supports RFQ Mode

If a `QuoteRequest`, `Quote`, or `QuoteResponse` references an instrument whose `tradingMode=ORDER`, reject with `OrdRejReason=2`, `Text="Instrument does not support RFQ"`.

`tradingMode=RFQ` or `tradingMode=BOTH` are valid. If `tradingMode` is not configured for the instrument, it defaults to `ORDER` (backwards compatibility — no existing instruments are affected by enabling the RFQ engine).

### Rule RF-2 — Requester Role

A participant sending a `QuoteRequest` must have role `REQUESTER` or `BOTH` in `ParticipantRegistry`. If the role is `DEALER`, reject with `OrdRejReason=0`, `Text="Participant not authorized to send QuoteRequest"`.

### Rule RF-3 — Dealer Role

A participant sending a `Quote` must have role `DEALER` or `BOTH` in `ParticipantRegistry`. If the role is `REQUESTER`, reject with `OrdRejReason=0`, `Text="Participant not authorized to submit quotes"`.

### Rule RF-4 — Dealer Authorized for Instrument

If a per-instrument dealer allowlist is configured (`market.instruments[*].rfq.dealers`) and the quoting participant's `SenderCompID` does not appear in it, reject with `OrdRejReason=1`, `Text="Dealer not authorized for this instrument"`.

If no per-instrument dealer list is configured, all `DEALER` participants are eligible.

### Rule RF-5 — Quote Size Validation

Quote quantities are subject to the same Rules Q-1 (min-qty), Q-2 (max-qty), and Q-3 (lot-size) as order quantities. For two-sided quotes, bid quantity and ask quantity are each validated independently.

> **Note:** RFQ quotes are exempt from price rules P-1 (price-band), P-2 (tick-size), and P-3 (market-order reference price). Quote prices are negotiated between requester and dealer; applying order-book price bands would unduly constrain RFQ pricing. All other rules (Q-1..Q-3 via RF-5, RF-1..RF-4, RF-6) still apply.

### Rule RF-6 — RFQ Open for Quoting

A `Quote` must reference an `RfqId` that corresponds to a currently `OPEN` RFQ session. The session layer maintains a local `ActiveRfqSet` of `rfqId` values for RFQs that have been forwarded to the RFQ engine and not yet closed. If the `RfqId` is absent from `ActiveRfqSet`, reject with `OrdRejReason=0`, `Text="RFQ not open for quoting"`.

---

## Wash Trade Rules

### Rule WT-1 — Firm-Level Wash Trade Prevention (Optional)

If `market.pre-trade.firm-level-smp` is enabled, `FirmRegistry` maps each `SenderCompID` to a `firmId`. When an aggressor order arrives, `OpenOrderTracker` is queried for resting orders on the opposite side at a crossing price from any session belonging to the same firm.

If a potential wash trade is detected, the aggressor is rejected with `OrdRejReason=0`, `Text="Wash trade: would match resting order from same firm"`.

This is an extension of matching-layer SMP (Feature 001 Rule 6), which uses `account` as its detection key. WT-1 intentionally uses `firmId` (firm-level) rather than `account` (account-level): SMP prevents self-matching within a single account, while WT-1 prevents cross-account wash trades within the same firm. Both checks are independent and may fire on the same order.

If firm-level SMP is not configured, Rule WT-1 is skipped.

---

## TimeInForce Lifecycle

### Day and GTC Orders at Market Close

When the configured `close` time is reached, the `TradingScheduler` iterates all active FIX sessions and sends a `CancelAll(sessionId)` command for each session, reusing the cancel-on-disconnect mechanism. All resting orders for all sessions are cancelled. Resulting `ExecType=Cancelled` events are delivered as `ExecutionReport` messages if the session is still connected.

GTC orders are cancelled at market close identically to Day orders.

### GTD Orders

GTD orders that are still resting at their `ExpireDate`/`ExpireTime` are cancelled by the `GtdExpiryMonitor` in the session layer. The monitor wakes at the next expiry time and sends an individual `Cancel` command for each expired order.

If a GTD order's expiry time is later than market close, it is cancelled at market close (by `TradingScheduler`) before the monitor would fire.

### Market Re-open

At market open, `TradingScheduler` sets `MarketStateManager` to OPEN, resets `DailyVolumeStore`, and updates `InstrumentStateStore` to `CONTINUOUS` for all instruments not otherwise configured. No other automatic action.

---

## Cancel/Replace Re-validation

When an `OrderCancelReplaceRequest` is received:

- Rules that apply to **modified fields only**: P-1, P-2, P-3, C-1 (only if limit/stop price changes); Q-1, Q-2, Q-3, Q-4, Q-5, N-1 (only if qty or price changes).
- Rules that always apply regardless of what changed: TM-1, I-1, I-2, A-1, A-2, D-1 (for the new `ClOrdID`), R-1, T-1, T-2, T-3, T-4, N-2 (delta check), N-3, SS-1, SS-2, WT-1.
- Rules that do **not** apply to cancel/replace: R-2 (order is already counted), N-4 (no new qty introduced until fills occur).

---

## Edge Cases

| Case | Resolution |
|------|------------|
| Tick-size check on a market order | Skipped; market orders carry no limit price |
| Price band check on cold start (LAST_TRADE with no fills yet) | Skipped; order is accepted |
| Price band check, BEST_OPPOSITE, empty book on the opposite side | Skipped |
| Cancel/replace that does not change price or qty | Rejected at the FIX session layer before pre-trade checks (order lifecycle spec, validation rule 4) |
| GTD expiry time exactly equal to current server time | Rejected (not strictly in the future) |
| Order submitted at exactly `open` time | Accepted; `open` time is inclusive |
| Order submitted at exactly `close` time | Rejected; `close` time is exclusive |
| Market close fires while a CancelAll is still in-flight for a disconnect | Second CancelAll for the same sessionId is harmless; `OrderManager` no-ops if no orders remain |
| GTD order where `ExpireDate`/`ExpireTime` > market close | Cancelled at market close by `TradingScheduler`; `GtdExpiryMonitor` entry is removed |
| Resting GTC order at market close | Cancelled at close along with all other resting orders |
| OrderCancelRequest during a halt | Accepted; participants must be able to cancel during halts |
| OrderCancelRequest from a suspended participant | Accepted; suspension blocks new orders, not cancels |
| Stop-buy stop price exactly equals last trade price | Rejected by C-1 (would trigger immediately) |
| Stop price sanity check when last trade price not yet available | Skipped; order accepted |
| Market order with N-1 configured but no price collar | N-1 skipped for that market order |
| Market order with collar configured but no reference price at all (no live, no persisted) | N-1 skipped; matching-layer collar rejects independently (no reference for collar band) |
| P-3 price band: persisted reference available but stale by days | Used as fallback; staleness is operator-accepted; operator should clear the persisted store before startup if unacceptable |
| C-1 stop price sanity: persisted reference available but no live reference | Persisted reference used for stop price sanity check |
| Cancel/replace that reduces qty: N-2 exposure delta is negative | Check always passes (exposure is being reduced) |
| N-4 daily volume resets at market open: participant with fills from prior session | Counters reset to zero at each market open regardless of session continuity |
| Firm-level SMP (WT-1) and single-session SMP both triggered | Session-layer SMP in matching engine handles it; WT-1 is a pre-trade check and fires first |
| Short sell on instrument not enrolled in SSR | Rule SS-2 skipped; Rule SS-1 still applies if enforcement is enabled |
| Duplicate ClOrdID check across session reconnect | ClOrdID registry resets on `Logon` with `ResetSeqNumFlag=Y`; otherwise persists across reconnects for the session |
| Rate limit burst exhausted within one second | Subsequent orders rejected until the next second refill |
| Position limit: fill partially fills an order; remaining qty rests | Only filled qty is counted by N-3; resting qty is checked by N-2 (open exposure) not N-3 |
| QuoteRequest for instrument with no tradingMode configured | Defaults to ORDER; rejected by RF-1 — no existing instruments are affected by enabling the RFQ engine |
| NewOrderSingle for RFQ-only instrument | Rejected at step 2 (TM-1) with `OrdRejReason=2, Text="Instrument is RFQ-only"` |
| OrderCancelReplaceRequest for RFQ-only instrument | Rejected at step 2 (TM-1) |
| OrderCancelRequest for RFQ-only instrument | Accepted (cancel is exempt from TM-1) |
| BOTH-role participant sends QuoteRequest and NewOrderSingle for same instrument in BOTH mode | Both accepted; they travel different paths (RFQ engine vs. matching engine) with no shared state |
| Quote arrives after RFQ window closes but before session layer receives the close event | Session layer's ActiveRfqSet still contains the rfqId; quote passes RF-6 and is forwarded; RFQ engine rejects it with QUOTE_REJECTED event; session layer removes rfqId on close notification |

---

## Acceptance Criteria

| ID | Test Description | Type |
|----|-----------------|------|
| AC-PT-01 | Limit order with price not a multiple of tick size → ExecType=Rejected, OrdRejReason=0 | Unit |
| AC-PT-02 | Limit order with price exactly a multiple of tick size → accepted | Unit |
| AC-PT-03 | Stop-limit order: both limit price and stop price validated for tick size; either violation rejects | Unit |
| AC-PT-04 | Price below configured min-price → ExecType=Rejected, OrdRejReason=3 | Unit |
| AC-PT-05 | Price above configured max-price → ExecType=Rejected, OrdRejReason=3 | Unit |
| AC-PT-06 | Price within band (LAST_TRADE reference) → accepted | Unit |
| AC-PT-07 | Price outside band (LAST_TRADE reference) → ExecType=Rejected, OrdRejReason=3 | Unit |
| AC-PT-08 | Price band check skipped when no last trade exists (cold start) → order accepted | Unit |
| AC-PT-09 | Price band check skipped for market orders | Unit |
| AC-PT-10 | Price band uses BEST_OPPOSITE reference correctly for buy (uses ask) and sell (uses bid) | Unit |
| AC-PT-11 | Qty below min-qty → Rejected, OrdRejReason=3 | Unit |
| AC-PT-12 | Qty above max-qty → Rejected, OrdRejReason=3 | Unit |
| AC-PT-13 | Qty not a multiple of lot-size → Rejected, OrdRejReason=0 | Unit |
| AC-PT-14 | Qty exactly equal to min-qty → accepted | Unit |
| AC-PT-15 | TransactTime stale (> max-age-seconds in the past) → Rejected, OrdRejReason=4 | Unit |
| AC-PT-16 | TransactTime within staleness threshold → accepted | Unit |
| AC-PT-17 | Order outside trading hours → Rejected, OrdRejReason=2 | Unit |
| AC-PT-18 | Order cancel outside trading hours → accepted (cancel is exempt) | Unit |
| AC-PT-19 | GTD order with ExpireDate in the past → Rejected, OrdRejReason=4 | Unit |
| AC-PT-20 | GTD order with valid future ExpireDate/ExpireTime → accepted | Unit |
| AC-PT-21 | Day order resting at market close → ExecType=Cancelled received by client | Integration |
| AC-PT-22 | GTC order resting at market close → ExecType=Cancelled received by client (same as Day) | Integration |
| AC-PT-23 | GTD order expired at its ExpireTime (before market close) → ExecType=Expired, OrdStatus=Expired | Integration |
| AC-PT-24 | GTD order whose ExpireTime > market close → cancelled at market close, not at ExpireTime | Integration |
| AC-PT-25 | Unsupported TimeInForce value → Rejected, OrdRejReason=0 | Unit |
| AC-PT-26 | Cancel/replace modifying price to a non-tick-size value → OrderCancelReject | Unit |
| AC-PT-27 | Cancel/replace modifying qty below min-qty → OrderCancelReject | Unit |
| AC-PT-28 | When no pre-trade limits are configured, all orders pass validation (no false rejections) | Unit |
| AC-PT-29 | NewOrderSingle for HALTED instrument → ExecType=Rejected, OrdRejReason=2 | Unit |
| AC-PT-30 | NewOrderSingle for SUSPENDED instrument → ExecType=Rejected, OrdRejReason=2 | Unit |
| AC-PT-31 | NewOrderSingle for CONTINUOUS instrument → not rejected by Rule I-1 | Unit |
| AC-PT-32 | OrderCancelRequest for HALTED instrument → accepted (cancel is exempt from I-1) | Unit |
| AC-PT-33 | Market order submitted when instrument in PRE_OPEN phase (enforcement enabled) → Rejected, OrdRejReason=2 | Unit |
| AC-PT-34 | Limit order submitted when instrument in PRE_OPEN phase → not rejected by Rule I-2 | Unit |
| AC-PT-35 | IOC order submitted during CLOSING_AUCTION phase → Rejected, OrdRejReason=2 | Unit |
| AC-PT-36 | NewOrderSingle from suspended participant → ExecType=Rejected, OrdRejReason=0 | Unit |
| AC-PT-37 | OrderCancelRequest from suspended participant → accepted | Unit |
| AC-PT-38 | NewOrderSingle from non-suspended participant → not rejected by Rule A-1 | Unit |
| AC-PT-39 | Symbol not in participant's authorization list → Rejected, OrdRejReason=1 | Unit |
| AC-PT-40 | Symbol in participant's authorization list → not rejected by Rule A-2 | Unit |
| AC-PT-41 | No authorization list configured for participant → all symbols permitted | Unit |
| AC-PT-42 | Second NewOrderSingle with same ClOrdID in same session → Rejected, OrdRejReason=6 | Unit |
| AC-PT-43 | Same ClOrdID used in two different sessions → not rejected (session-scoped) | Unit |
| AC-PT-44 | ClOrdID of a previously cancelled order reused in same session → Rejected, OrdRejReason=6 | Unit |
| AC-PT-45 | OrderCancelReplaceRequest with new ClOrdID that matches a previously used ClOrdID → OrderCancelReject | Unit |
| AC-PT-46 | TransactTime more than max-age-seconds in the future → Rejected, OrdRejReason=4 | Unit |
| AC-PT-47 | TransactTime slightly in the future but within max-age-seconds tolerance → accepted | Unit |
| AC-PT-48 | Orders within message rate limit → accepted | Unit |
| AC-PT-49 | Orders exceeding message rate limit → Rejected, OrdRejReason=0, Text contains "rate limit" | Unit |
| AC-PT-50 | OrderCancelRequest does not consume a rate-limit token | Unit |
| AC-PT-51 | NewOrderSingle when session is at max-resting-orders limit → Rejected, OrdRejReason=3 | Unit |
| AC-PT-52 | NewOrderSingle when session is below max-resting-orders limit → not rejected by Rule R-2 | Unit |
| AC-PT-53 | A fill reduces the resting-order count, allowing a subsequent order that was previously at the limit | Integration |
| AC-PT-54 | Limit order where price × qty > max-order-notional → Rejected, OrdRejReason=3 | Unit |
| AC-PT-55 | Limit order where price × qty ≤ max-order-notional → not rejected by Rule N-1 | Unit |
| AC-PT-56 | Market order with price collar configured; collar-limit price × qty > max-order-notional → Rejected | Unit |
| AC-PT-57 | Market order with no price collar configured; max-order-notional is configured → Rule N-1 skipped | Unit |
| AC-PT-57a | Market order with price collar configured but no reference price available → Rule N-1 skipped (not rejected at pre-trade) | Unit |
| AC-PT-58 | New order where running open exposure + new order notional > max-open-exposure → Rejected, OrdRejReason=3 | Unit |
| AC-PT-59 | New order within open exposure limit → not rejected by Rule N-2 | Unit |
| AC-PT-60 | A fully filled order reduces open exposure; subsequent order previously blocked by N-2 now accepted | Integration |
| AC-PT-61 | Buy order that would push net long position above max-net-long → Rejected, OrdRejReason=3 | Unit |
| AC-PT-62 | Sell order that would push net short beyond max-net-short → Rejected, OrdRejReason=3 | Unit |
| AC-PT-63 | Gross position limit: order that would exceed max-gross → Rejected, OrdRejReason=3 | Unit |
| AC-PT-64 | Sell fill reduces net long; subsequent buy that was blocked by N-3 is now accepted | Integration |
| AC-PT-65 | New order where dailyCumQty + orderQty > max-daily-qty → Rejected, OrdRejReason=3 | Unit |
| AC-PT-66 | New order within daily volume limit → not rejected by Rule N-4 | Unit |
| AC-PT-67 | Daily volume counters reset at market open | Integration |
| AC-PT-68 | Stop-buy with stop price below last trade price → Rejected, OrdRejReason=0, Text contains "stop price" | Unit |
| AC-PT-69 | Stop-sell with stop price above last trade price → Rejected, OrdRejReason=0 | Unit |
| AC-PT-70 | Stop-buy with stop price above last trade price → not rejected by Rule C-1 | Unit |
| AC-PT-71 | Stop price sanity check skipped when no reference price available (cold start) → order accepted | Unit |
| AC-PT-71a | Buy stop-limit with limitPrice < stopPrice → Rejected, OrdRejReason=0, Text contains "Stop-limit price relationship" | Unit |
| AC-PT-71b | Sell stop-limit with limitPrice > stopPrice → Rejected, OrdRejReason=0, Text contains "Stop-limit price relationship" | Unit |
| AC-PT-71c | Buy stop-limit with limitPrice ≥ stopPrice → not rejected by C-1 price relationship check | Unit |
| AC-PT-71d | Sell stop-limit with limitPrice ≤ stopPrice → not rejected by C-1 price relationship check | Unit |
| AC-PT-72 | Short sell (Side=5) with locate obtained (tag 114=N) → not rejected by Rule SS-1 | Unit |
| AC-PT-73 | Short sell without locate when enforcement enabled → Rejected, OrdRejReason=0, Text contains "locate" | Unit |
| AC-PT-74 | Short sell enforcement not configured → Rule SS-1 skipped | Unit |
| AC-PT-75 | SSR active; short sell priced strictly above national best bid → accepted | Unit |
| AC-PT-76 | SSR active; short sell priced at or below national best bid → Rejected, OrdRejReason=3 | Unit |
| AC-PT-77 | SSR not triggered for instrument → Rule SS-2 skipped | Unit |
| AC-PT-78 | Buy order that would cross a resting sell from same firm (firm-level SMP enabled) → Rejected, OrdRejReason=0 | Unit |
| AC-PT-79 | Buy order that would cross a resting sell from different firm → not rejected by Rule WT-1 | Unit |
| AC-PT-80 | Firm-level SMP not configured → Rule WT-1 skipped | Unit |
| AC-PT-81 | QuoteRequest on instrument with tradingMode=ORDER → Rejected, OrdRejReason=2 | Unit |
| AC-PT-82 | QuoteRequest on instrument with tradingMode=RFQ → not rejected by RF-1 | Unit |
| AC-PT-83 | QuoteRequest on instrument with tradingMode=BOTH → not rejected by RF-1 | Unit |
| AC-PT-84 | Instrument with no tradingMode configured: QuoteRequest → rejected (defaults to ORDER) | Unit |
| AC-PT-85 | QuoteRequest from participant with role=DEALER → Rejected, OrdRejReason=0 | Unit |
| AC-PT-86 | QuoteRequest from participant with role=REQUESTER → not rejected by RF-2 | Unit |
| AC-PT-87 | QuoteRequest from participant with role=BOTH → not rejected by RF-2 | Unit |
| AC-PT-88 | Quote from participant with role=REQUESTER → Rejected, OrdRejReason=0 | Unit |
| AC-PT-89 | Quote from participant with role=DEALER → not rejected by RF-3 | Unit |
| AC-PT-90 | Quote from dealer not in per-instrument dealer allowlist → Rejected, OrdRejReason=1 | Unit |
| AC-PT-91 | Quote from dealer in per-instrument dealer allowlist → not rejected by RF-4 | Unit |
| AC-PT-92 | No per-instrument dealer allowlist configured → all DEALER participants are eligible | Unit |
| AC-PT-93 | Quote quantity below min-qty → Rejected, OrdRejReason=3 (RF-5 reuses Q-1) | Unit |
| AC-PT-94 | Two-sided quote: bid quantity valid, ask quantity below min-qty → Rejected | Unit |
| AC-PT-95 | Quote referencing unknown RfqId → Rejected, OrdRejReason=0 | Unit |
| AC-PT-96 | Quote referencing RfqId that has closed (window expired) → Rejected, OrdRejReason=0 | Unit |
| AC-PT-97 | Quote referencing open RfqId → not rejected by RF-6 | Unit |
| AC-PT-98 | QuoteResponse on ORDER-mode instrument → Rejected by RF-1 | Unit |
| AC-PT-99 | NewOrderSingle for instrument with tradingMode=RFQ → ExecType=Rejected, OrdRejReason=2, Text="Instrument is RFQ-only" | Unit |
| AC-PT-100 | OrderCancelReplaceRequest for instrument with tradingMode=RFQ → OrderCancelReject, OrdRejReason=2 | Unit |
| AC-PT-101 | OrderCancelRequest for instrument with tradingMode=RFQ → accepted (cancel exempt from TM-1) | Unit |
| AC-PT-102 | NewOrderSingle for instrument with tradingMode=ORDER → not rejected by Rule TM-1 | Unit |
| AC-PT-103 | NewOrderSingle for instrument with tradingMode=BOTH → not rejected by Rule TM-1 | Unit |
| AC-PT-104 | P-3 cold start with persisted reference price loaded: limit order price outside band relative to persisted reference → Rejected, OrdRejReason=3 | Unit |
| AC-PT-105 | P-3 cold start with no persisted reference and no live reference: price band check skipped, order accepted | Unit |
| AC-PT-106 | N-1 market order with collar configured but no reference price (live or persisted) → Rejected, OrdRejReason=3, Text contains "No reference price" | Unit |
| AC-PT-107 | N-1 market order with collar configured and persisted reference (no live): notional computed using persisted reference as collar base | Unit |
| AC-PT-108 | C-1 stop price sanity with persisted reference (no live): validates stop price against persisted reference | Unit |
| AC-PT-109 | C-1 stop price sanity with no reference (live or persisted): check skipped, order accepted | Unit |
| AC-PT-110 | Config validation: `price-band.enabled=true` with `width-bps=0` → process fails to start with descriptive error | Unit |
