# Feature 004 — Pre-Trade Checks: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §6 for related system-level success criteria.

---

## Rules

### Rule 1 — Validation Order

`PreTradeValidator` applies checks in the following order. The first failure produces an `ExecutionReport` rejection (`ExecType=Rejected, OrdStatus=Rejected`) or `OrderCancelReject` for cancel/replace, and processing stops.

> **Megamorphism risk:** if the validator chain uses a polymorphic dispatch pattern with more than 2 implementations, the JVM may de-optimize the call site. Mitigation: seal the `PreTradeValidator` interface and use a fixed-length unrolled validator chain (not a `List`) to guarantee monomorphic dispatch on the hot path.

`OrderCancelRequest` is exempt from all checks. Even instrument state (step 3, I-1) and participant suspension (step 4, A-1) do not block cancels — participants must be able to cancel resting orders during halts and while suspended. See individual rule definitions for the exemption rationale.

| Step | Rule | Applies to |
|------|------|-----------|
| 1 | TimeInForce value supported | NOS, C/R |
| 1a | Peg TimeInForce restriction (P-PEG-4) | NOS, C/R (peg orders only) |
| 2 | Instrument trading mode (TM-1) | NOS, C/R |
| 3 | Instrument trading state | NOS, C/R |
| 4 | Participant suspended or restricted | NOS, C/R |
| 5 | Participant authorized for symbol | NOS, C/R |
| 6 | TransactTime staleness and future skew | NOS, C/R |
| 7 | Trading hours | NOS, C/R |
| 8 | GTD expiry | NOS, C/R |
| 9 | Market phase / order type compatibility | NOS, C/R |
| 9a | Peg order instrument support (P-PEG-1) | NOS, C/R (peg orders only) |
| 9b | Peg type validity (P-PEG-2) | NOS, C/R (peg orders only) |
| 10 | Duplicate ClOrdID | NOS, C/R |
| 11 | Message rate limit (R-1) | NOS, C/R |
| 11a | Firm-level message rate limit (R-1F, optional) | NOS, C/R |
| 12 | Max concurrent resting orders | NOS |
| 13 | Positive price guard (P-4) | NOS, C/R (if price changes) |
| 14 | Tick-size conformance | NOS, C/R (if price changes) |
| 14a | Peg offset tick conformance (P-PEG-3) | NOS, C/R (peg orders only, if non-zero offset) |
| 15 | Absolute price bounds | NOS, C/R (if price changes) |
| 16 | Price band check | NOS, C/R (if price changes) |
| 16a | Aggressiveness check (P-AGG-1, optional) | NOS, C/R (if price changes) |
| 17 | Stop price sanity | NOS, C/R (if stop price changes) |
| 18 | Minimum quantity (Q-1) | NOS, C/R |
| 19 | Maximum quantity (Q-2) | NOS, C/R |
| 20 | Lot-size conformance (Q-3) | NOS, C/R |
| 21 | MinQty validation (Q-4) | NOS, C/R |
| 22 | Iceberg DisplayQty validation (Q-5) | NOS, C/R |
| 23 | Notional value cap | NOS, C/R |
| 24 | Open order exposure (N-2, per-session) | NOS, C/R (delta only) |
| 24a | Firm-level aggregate open exposure (N-2F, optional) | NOS, C/R (delta only) |
| 25 | Position limit | NOS, C/R |
| 26 | Daily traded volume / notional | NOS |
| 27 | Short sell marking | NOS, C/R |
| 28 | Short sale price test (SSR) | NOS, C/R |
| 29 | Firm-level wash trade check | NOS, C/R |

NOS = `NewOrderSingle`; C/R = `OrderCancelReplaceRequest`; Cancel = `OrderCancelRequest`

> **Audit log entries:** Every pre-trade rejection is written as a structured audit log entry. Each entry includes a `ruleId` field (e.g., `"P-1"`, `"N-3"`, `"P-AGG-1"`) identifying the specific rule that fired. This prevents ambiguous citations (e.g., citing `P-3` when `P-AGG-1` was actually triggered) and satisfies MiFID II Article 25 record-keeping requirements. The `ruleId` is included in both the `market-audit` log and any corresponding `ExecutionReport` `Text` field annotation. See Feature 028 for the full audit log schema.

> **OTR (Order-to-Trade Ratio) enforcement scope:** Order-to-trade ratio monitoring and enforcement (MiFID II RTS 6 Article 17) is handled by Feature 027 — Rate Limiting. Feature 004 does not implement OTR checks; it applies only message-rate limits (Rule R-1, R-1F) and resting order count limits (Rule R-2). Operators requiring OTR enforcement must configure Feature 027.

> **Out of scope — Margin / Buying Power:** Exchange-side margin checking and buying power enforcement are not implemented in v1. The pre-trade risk framework (Rules N-1 through N-4) covers per-order notional caps, open exposure, position limits, and daily volume/notional limits, which are the primary risk controls for an exchange operator. Margin and buying power calculations — which require knowledge of a participant's collateral, portfolio, and credit lines held at a clearing house or prime broker — are the responsibility of the participant's own risk systems and their clearing relationship. If a participant's clearing firm requires pre-trade margin enforcement at the exchange layer, this must be addressed via a future feature.

**RFQ messages** (`QuoteRequest`, `Quote`, `QuoteResponse`) run a separate validation sequence: RF-1 first, then RF-2 or RF-3 (depending on message type), then RF-4, RF-5, RF-N-1D (`Quote` only), RF-6, RF-N-1, RF-N-3, RF-N-4, RF-WT-1 (where applicable). All other rules (P-1..WT-1) do not apply to RFQ messages unless explicitly noted in the rule. P-0 and RF-P apply to them.

**Rule RF-P — RFQ prices (T-0288).** `BidPx (132)` and `OfferPx (133)` on a `Quote` or `QuoteResponse` are checked like an order's price against the RFQ's instrument: not negative (`"BidPx must not be negative"`), a multiple of the tick (`"BidPx not a multiple of tick size"`), and within the minimum and maximum price (`"BidPx below minimum"`, `"BidPx above maximum"`, `OrdRejReason=3`). The same texts apply with `OfferPx`. A price of 0 is the side not quoted. A refused `Quote` gets a `QuoteStatusReport` with `QuoteStatus=5`; a refused `QuoteResponse` gets an `ExecutionReport` reject.

### Rule P-0 — Values Held Exactly (T-0288)

Applies to: every price and quantity on an inbound order-entry or RFQ message, before any other rule.

- **Prices:** `Price (44)`, `StopPx (99)` and `PegPriceLimit (1096)` on orders, and `BidPx (132)` and `OfferPx (133)` on `Quote` and `QuoteResponse`.
- **Quantities:** `OrderQty (38)`, `MinQty (110)` and `MaxFloor (111)`, and on RFQ messages `OrderQty`, `BidSize (134)` and `OfferSize (135)`.

The venue holds prices to 9 decimals (ADR 046) and quantities as whole numbers. A value it cannot hold exactly is rejected. It is never truncated or rounded:
- a price with more decimals than the venue holds: `Text="<Field> <value> has more decimals than the venue's 9"`, `OrdRejReason=0`. Trailing zeros are not extra decimals: `99.50000` is accepted as `99.5`;
- a quantity that is not a whole number: `Text="<Field> <value> is not a whole number"`, `OrdRejReason=0`;
- a value too large to hold: `Text="<Field> <value> is too large for the venue to hold"`, `OrdRejReason=3`.

`<value>` is the value as sent. A `PegOffsetValue (211)` that is not a whole number of ticks is rejected as Feature 025 specifies. An `OrderCancelReplaceRequest` with such a value gets an `OrderCancelReject` with the same Text. A refused `Quote` gets a `QuoteStatusReport` with `QuoteStatus=5 (Rejected)` and the Text.

Rationale: real markets refuse what they cannot hold, and never change what the client sent. Before T-0288 the venue truncated extra decimals silently (`99.515625` became `99.5156`, `100.010001` landed on the 0.01 tick and was accepted) and truncated fractional quantities (`100.5` became 100).

### Rule P-1 — Tick-Size Conformance

Applies to: any order whose `OrderType.requiresParticipantPrice()` is true (LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC). Does not apply to MARKET, STOP, MOO, MOC — these have no participant-supplied limit price. The `requiresParticipantPrice()` flag is defined in [Feature 035 — Auction TIFs and Order Types](../035-auction-tifs-and-order-types/). Stop price on STOP and STOP_LIMIT orders is also validated under this rule.

Prices and the instrument's `tick` are compared in the venue's internal unit: the wire price × 10⁹ (nine implied decimals, ADR 046). Price-valued instrument settings (`tick`, `lowest-price`, `highest-price`) are written as decimals and converted to that unit at start-up. See [instrument-configuration.md](../../../tech-design/reference/instrument-configuration.md) (T-0258).

A price is tick-size conformant if `price mod tick == 0`. If the remainder is non-zero, reject with `OrdRejReason=0`, `Text="Price not a multiple of tick size"`.

Market-priced orders (MARKET, STOP, MOO, MOC) carry no participant limit price; tick-size conformance does not apply.

All price values are in internal fixed-point representation (price × 10⁹).

### Rule P-2 — Absolute Price Bounds (Optional)

Applies to: any order whose `OrderType.requiresParticipantPrice()` is true (LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC). Does not apply to MARKET, STOP, MOO, MOC — these have no participant-supplied limit price. Stop price on STOP and STOP_LIMIT orders is also validated under this rule. The `requiresParticipantPrice()` flag is defined in [Feature 035](../035-auction-tifs-and-order-types/).

If `lowest-price` is configured and `price < lowest-price`, reject with `OrdRejReason=3`, `Text="Price below minimum"`.

If `highest-price` is configured and `price > highest-price`, reject with `OrdRejReason=3`, `Text="Price above maximum"`.

Either bound may be configured independently.

### Rule P-3 — Price Band Check (Optional)

Applies to: any order whose `OrderType.requiresParticipantPrice()` is true (LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC). Does not apply to MARKET, STOP, MOO, MOC — these have no participant-supplied limit price. Stop price on STOP and STOP_LIMIT orders is also validated under this rule. The `requiresParticipantPrice()` flag is defined in [Feature 035](../035-auction-tifs-and-order-types/).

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

A price outside the band is rejected with `OrdRejReason=3`, `Text="Price outside allowed price band"`.

Market-priced orders (MARKET, STOP, MOO, MOC) are not subject to the price band check; price risk for market orders is managed at execution time by the matching-layer price-protection collar (for continuous trading) or by the auction uncross mechanism (for MOO/MOC).

### Rule P-4 — Positive Price Guard

Applies to: limit price on Limit, IOC, FOK, StopLimit orders; stop price on Stop and StopLimit orders.

All priced order types must carry a strictly positive price. A negative price is rejected with `OrdRejReason=0`, `Text="Price must not be negative"`; a price of zero (or none) on an order type that needs one with `OrdRejReason=11`, `Text="Price required for this order type"`.

This check is applied before P-1 (tick-size conformance), P-2 (absolute price bounds), and P-3 (price band). It is unconditional and does not require any configuration.

> **Rationale:** The bid-side key inversion in `SortedLongKeyMap` uses `Long.MAX_VALUE - price`. A non-positive price produces a key ≥ `Long.MAX_VALUE`, causing silent corruption of bid-side ordering. This guard prevents that class of error at the session-layer boundary before any command reaches the matching layer.

Market orders carry no limit price; P-4 does not apply to market orders.

### Rule P-AGG-1 — Aggressiveness Check (Optional)

Applies to: limit price on Limit, IOC, FOK, StopLimit orders.

If `market.instruments[*].aggressiveness.enabled` is `true`, a limit order priced beyond `N` ticks (or `bps`) past the current best opposing price is rejected.

| Order side | Condition for rejection |
|-----------|------------------------|
| Buy limit | `price > bestAskPx + threshold` |
| Sell limit | `price < bestBidPx - threshold` |

The threshold may be specified as a fixed number of ticks (`aggressiveness.max-ticks`) or as a basis-points offset from the best opposing price (`aggressiveness.max-bps`). If both are configured, the tighter of the two applies.

If the opposing book is empty, the check is skipped and the order is accepted.

**Auction-phase skip:** When `market.pre-trade.aggressiveness.skip-during-auctions=true` (default), P-AGG-1 is skipped entirely whenever `TradingState` is not `CONTINUOUS`. During auction phases (`PRE_OPEN`, `OPENING_AUCTION`, `INTRADAY_AUCTION`, `PRE_CLOSE`, `CLOSING_AUCTION`, `POST_CLOSE`), `BestPriceCache` reflects the last CONTINUOUS-phase top-of-book rather than the indicative auction price. Applying the aggressiveness threshold against a stale reference would produce incorrect accept/reject decisions — e.g. an order correctly priced for an opening auction could be rejected as "too aggressive" relative to yesterday's close. When `skip-during-auctions=false`, the operator accepts responsibility for `BestPriceCache` reflecting a meaningful price during auction phases.

Rejection: `OrdRejReason=3`, `Text="Order price too aggressive"`.

| Config parameter | Type | Default | Description |
|-----------------|------|---------|-------------|
| `market.instruments[*].aggressiveness.enabled` | boolean | `false` | Enable aggressiveness check for this instrument |
| `market.instruments[*].aggressiveness.max-ticks` | integer | (not configured) | Maximum ticks past best opposing price |
| `market.instruments[*].aggressiveness.max-bps` | integer | (not configured) | Maximum basis points past best opposing price |
| `market.pre-trade.aggressiveness.skip-during-auctions` | boolean | `true` | Skip P-AGG-1 during non-CONTINUOUS trading states (PRE_OPEN, auction phases, POST_CLOSE). Prevents incorrect rejections caused by stale BestPriceCache during auction phases. |

> **Regulatory note:** MiFID II RTS 13 Art 18(1)(b) requires venues to prevent limit orders from crossing an excessive number of price levels. P-AGG-1 satisfies this requirement when enabled.

> **Overlapping rejection scenario:** If both `price-band` (Rule P-3) and `aggressiveness-check` (Rule P-AGG-1) are configured, it is possible for the same order to be rejected by P-3 at one price threshold and by P-AGG-1 at a different price threshold. Only the first failing check produces a rejection (validation stops at the first failure per Rule 1 ordering). The operator should be aware that tightening P-3 makes P-AGG-1 effectively redundant for overlapping price ranges.

### Rule P-PEG-1 — Peg Order Instrument Support (Optional)

Applies to: peg orders (`NewOrderSingle` or `OrderCancelReplaceRequest` carrying a peg-order indicator — see [Feature 025](../025-peg-orders/) for FIX encoding details). Checked at step 9a.

If `market.instruments[*].peg-orders.enabled` is not `true`, reject with `OrdRejReason=2`, `Text="Peg orders not supported for this instrument"`.

This is the first peg-specific check. If peg orders are not enabled for the instrument, subsequent P-PEG checks (P-PEG-2, P-PEG-3) are not reached.

| Config parameter | Type | Default | Description |
|-----------------|------|---------|-------------|
| `market.instruments[*].peg-orders.enabled` | boolean | `false` | Accept peg orders for this instrument |

### Rule P-PEG-2 — Peg Type Validity

Applies to: peg orders (NOS and C/R). Checked at step 9b.

The peg type field must be one of the supported values: `MIDPOINT`, `BEST_BID`, `BEST_ASK`. (The FIX encoding of peg type is specified in [Feature 025](../025-peg-orders/).)

If the peg type is absent or not one of the supported values, reject with `OrdRejReason=0`, `Text="Unsupported or missing peg type"`.

### Rule P-PEG-3 — Peg Offset Tick Conformance

Applies to: peg orders carrying a non-zero peg offset (NOS and C/R). Checked at step 14a.

If a peg offset is present and non-zero, it must be a whole number of ticks: `|offset| mod tick == 0`. A zero offset is always valid (unbiased peg). (The FIX encoding of peg offset is specified in [Feature 025](../025-peg-orders/).)

If the offset is non-conformant, reject with `OrdRejReason=0`, `Text="Peg offset not a multiple of tick size"`.

Market orders do not use peg offsets; this rule does not apply to them.

### Rule P-PEG-4 — Peg TimeInForce Restriction

Applies to: peg orders (NOS and C/R). Checked at step 1a, immediately after the general TIF validity check.

Peg orders rest in the book and reprice continuously; they are incompatible with `IOC` and `FOK`.

If `TimeInForce` is `IOC` (tag 59=3) or `FOK` (tag 59=4), reject with `OrdRejReason=0`, `Text="TimeInForce not compatible with peg orders"`.

Permitted TIF values for peg orders: `Day`, `GTC`, `GTD`.

### Rule Q-1 — Minimum Quantity

If `min-qty` is configured and `orderQty < min-qty`, reject with `OrdRejReason=3`, `Text="Quantity below minimum"`.

### Rule Q-2 — Maximum Quantity

If `max-qty` is configured and `orderQty > max-qty`, reject with `OrdRejReason=3`, `Text="Quantity above maximum"`.

### Rule Q-3 — Lot-Size Conformance

If `lot-size` is configured and > 1, and `orderQty mod lot-size ≠ 0`, reject with `OrdRejReason=0`, `Text="Quantity not a multiple of lot size"`.

### Rule Q-4 — MinQty Validation

If `MinQty` (FIX tag 110) is present on a `NewOrderSingle`:

1. `MinQty` must be greater than zero. If `MinQty ≤ 0`, reject with `OrdRejReason=0`, `Text="MinQty must be positive"`.
2. `MinQty` must not exceed `OrderQty`. If `MinQty > OrderQty`, reject with `OrdRejReason=0`, `Text="MinQty exceeds order quantity"`.
3. If `lot-size` is configured and > 1, `MinQty mod lot-size` must equal 0. If not, reject with `OrdRejReason=0`, `Text="MinQty not a multiple of lot size"`.

If `MinQty` is absent or zero, Rule Q-4 is skipped.

### Rule Q-5 — Iceberg DisplayQty Validation

If `DisplayQty` (FIX tag 1138) is present on a `NewOrderSingle` (indicating an iceberg order):

1. `DisplayQty` must be greater than zero. If `DisplayQty ≤ 0`, reject with `OrdRejReason=0`, `Text="DisplayQty must be positive"`.
2. `DisplayQty` must not exceed `OrderQty`. If `DisplayQty > OrderQty`, reject with `OrdRejReason=0`, `Text="DisplayQty exceeds OrderQty"`.
3. `DisplayQty` must meet the per-instrument minimum display quantity: `DisplayQty >= instrument.minDisplayQty`. If not, reject with `OrdRejReason=0`, `Text="DisplayQty below instrument minimum"`.

If `DisplayQty` is absent or zero, Rule Q-5 is skipped (the order is a regular non-iceberg order).

**Iceberg refill:** Iceberg refill (the automatic re-display of the hidden portion of an iceberg order after the visible quantity is fully filled) is an internal matching-layer event and bypasses all pre-trade checks. Pre-trade validation (credit, position, exposure) was applied to the original order submission; the refill does not re-trigger these checks. This is consistent with the refill being an internal state transition rather than a new client order.

**Cancel/replace:** the new `OrderQty` is validated against Rules Q-1, Q-2, and Q-3. `MinQty` is validated against Q-4 if present. `DisplayQty` is validated against Q-5 if present. Price fields are validated against Rules P-1, P-2, and P-3 only if they differ from the current order's price.

### Rule T-1 — TransactTime Staleness (Optional)

If `market.pre-trade.transact-time-max-age-seconds` is configured, validate that `serverClock - transactTime ≤ maxAgeSeconds`. If older, reject with `OrdRejReason=4`, `Text="TransactTime too old"`.

### Rule T-2 — TransactTime Future Skew (Optional)

If `market.pre-trade.transact-time-max-age-seconds` is configured, also validate that `transactTime - serverClock ≤ maxAgeSeconds`. This catches clock-skew replay attacks and misconfigured client clocks. If the condition fails, reject with `OrdRejReason=4`, `Text="TransactTime too far in the future"`.

### Rule T-3 — Trading Hours Enforcement (Optional)

If `market.pre-trade.trading-hours` is configured, orders arriving outside the `[open, close)` window are rejected with `OrdRejReason=2`, `Text="Market not open"`.

Times are UTC. `open` is inclusive; `close` is exclusive.

This check applies to `NewOrderSingle` and `OrderCancelReplaceRequest`. `OrderCancelRequest` for resting orders is exempt.

### Rule T-4 — GTD Expiry Validation

For `TimeInForce=GTD`, `ExpireDate` (tag 432) or `ExpireTime` (tag 126) must be present (FIX 4.4: `ExpireTime` is required when `ExpireDate` is not given), and the expiry they give (Rule TIF-2: `ExpireTime` if present, otherwise the end of `ExpireDate` in the venue's time zone) must be in the future at submission. If either condition fails, reject with `OrdRejReason=4`, `Text="GTD expiry is in the past"`.

Optional `market.pre-trade.max-gtd-days` configuration (T-0236): if set to a positive integer `N`, a `NewOrderSingle` or `OrderCancelReplaceRequest` with `TimeInForce=GTD` whose expiry is later than the end of the day `N` calendar days after today is rejected with `Text="GTD expiry exceeds max-gtd-days limit"` and `OrdRejReason=11` (unsupported order characteristic) under the FIX-spec reject-code preset. "Today" and "the end of the day" are taken on the venue clock in the venue's time zone (`market.trading-schedule.timezone`), and the limit applies to the expiry however it was given (`ExpireDate` or `ExpireTime`): with `N=2` on 5 January, an order good till 7 January is accepted and one good till 8 January is rejected. If absent or not positive (default), no maximum is enforced. **Topology A caveat:** In Topology A (no persistence), a GTD order with a far-future ExpireDate will be lost on process restart; the `GtdExpiryMonitor` is in-memory only.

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

> **HALTED vs SUSPENDED — operational distinction:** `HALTED` is a temporary, exchange-initiated state triggered by circuit breakers, news events, or technical conditions; resting orders are preserved and resume participation when the instrument returns to `CONTINUOUS` or `INTRADAY_AUCTION`. `SUSPENDED` is an indefinite, operator-driven state applied at the instrument level via the admin API (Feature 021); resting orders are preserved but the suspension has no automatic expiry and must be explicitly lifted by an operator. The kill switch (Feature 020, Rule A-1) operates at session or firm level — it blocks a specific participant from submitting new orders but does not change the instrument's `TradingState`. `SUSPENDED` blocks all participants from the instrument regardless of their individual suspension status.

> **I-1 and RFQ messages — HALTED:** I-1 applies to new `Quote` (35=S) and `QuoteResponse` (35=AJ) submissions after an instrument halt. In-progress RFQ sessions that were already in `OPEN` or `QUOTES_PRESENTED` state at the time of the halt are allowed to run to completion — the halt does not force-cancel active RFQ sessions. New `QuoteRequest` (35=R) submissions targeting a halted instrument are rejected by I-1.
>
> **I-1 and RFQ messages — SUSPENDED:** When an instrument transitions to `SUSPENDED`, all active RFQ sessions for that instrument are immediately cancelled: the RFQ engine emits `RfqEvent(RFQ_CANCELLED)` for each in-progress session (`OPEN`, `QUOTES_PRESENTED`, or `NEGOTIATING`). All dealers with active quotes receive `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`. The requester receives `QuoteStatusReport` with `Text="RFQ cancelled — instrument suspended"`. This differs from `HALTED` behaviour (run to completion) because `SUSPENDED` is an indefinite, operator-driven state with no automatic expiry; allowing RFQ sessions to run in a suspended instrument would produce quotes that cannot result in execution.

> **Full details:** See [Feature 016 — Market Phases and Auctions](../016-market-phases-auctions/requirements.md) for the complete state machine, auction rules, circuit breaker, and POST_CLOSE modes.

### Rule I-2 — Market Phase / Order Type Compatibility (Optional)

If `market.pre-trade.market-phase-enforcement` is enabled, certain order types are restricted by market phase.

The authoritative compatibility table is **[Feature 016, Rule PH-11](../016-market-phases-auctions/requirements.md#rule-ph-11--order-type-compatibility-by-market-phase)**. That table covers all states and all order types (including peg orders) and supersedes any prior table in this document.

Rejection: `OrdRejReason=2`, `Text="Order type not permitted in current market phase"`.

### Rule A-1 — Participant Suspended or Restricted

`ParticipantRegistry` maps each `SenderCompID` to a `ParticipantRecord` containing a `suspended` flag. If `suspended=true`, reject `NewOrderSingle` and `OrderCancelReplaceRequest` with `OrdRejReason=0`, `Text="Participant suspended"`.

`OrderCancelRequest` is accepted even when the participant is suspended, so that participants can clean up resting orders.

**Kill switch:** `ParticipantRecord` also carries a `killSwitchActive` flag, set by operator action (admin API or control command). When `killSwitchActive=true`, the participant is treated identically to `suspended=true` for Rule A-1 purposes: `NewOrderSingle` and `OrderCancelReplaceRequest` are rejected with `OrdRejReason=0`, `Text="Kill switch active"`. `OrderCancelRequest` remains accepted. The kill switch is operationally distinct from suspension — it is temporary, operator-initiated, and may be scoped to a specific account or session. When the kill switch is deactivated, order entry resumes without requiring a session reconnect.

**Account-scoped kill switch interaction with A-1 (v1):** Feature 020 supports three scopes: SESSION, FIRM, and ACCOUNT. In v1, Rule A-1 checks `killSwitchActive` at the session level — the flag is set on the `ParticipantRecord` keyed by `SenderCompID`. An account-scoped kill switch (Feature 020 Rule A-3) cancels all resting orders for a given `Account` (tag 1) value but does **not** set the session-level `killSwitchActive` flag. This means an account-scoped kill switch does **not** prevent the session from submitting **new** orders referencing that account after the kill switch fires. In v1, post-kill-switch order suppression at account scope is operational: operators must additionally apply a session-scoped kill switch or use the admin API to suspend the session if new-order submission must be blocked. A future version may add per-account admission control to `PreTradeValidator`. This limitation is noted in Feature 020 requirements.md.

> **Known control gap (account-level kill switch):** The account-level kill switch (KS-A) blocks inbound order submission but does not automatically cancel resting orders. Operators must issue a CancelAll command via the admin API to clear resting orders after activating an account kill switch. This gap must be documented in the operator compliance runbook for MiFID II Article 17 compliance.

> **Stop trigger exemption:** When a stop order was accepted before suspension and triggers after the participant is suspended, the trigger re-entry is treated as a system-generated event (not a new submission) and is exempt from A-1. This is correct even when the same firm has resting orders on the same instrument — the trigger is not a new order from the participant.

> **Stop-trigger bypass rationale (same-instrument case):** When a stop order was accepted before a participant is suspended, and the stop triggers after suspension, the synthetic `MatchingCommand` is treated as a system-generated event (not a new participant submission) and is therefore exempt from A-1. This is correct even when the suspended participant has other resting orders on the same instrument — the trigger is a system action on a previously-accepted order, not a new instruction from the participant. Applying A-1 to trigger-time re-entry would silently orphan the stop in the stop list indefinitely.

### Rule A-2 — Participant Symbol Authorization (Optional)

If `ParticipantRegistry` holds a non-empty `authorizedSymbols` set for the session's `SenderCompID`, the requested symbol must appear in that set. If not, reject with `OrdRejReason=1`, `Text="Participant not authorized to trade this symbol"`.

> **FIX identity field:** The participant identity field used for all A-2 checks is SenderCompID (tag 49) from the FIX message header.

If no authorization list is configured for a participant, all symbols are permitted.

> **Authorization revocation:** If a symbol is removed from a participant's `authorizedSymbols` set at runtime, existing resting orders for that symbol are **not** automatically cancelled. They remain in the book until filled, cancelled by the participant, or cancelled at market close. If immediate removal is required, the operator must use the kill switch (Feature 020) with the appropriate scope (session, firm, or account) via the admin API (Feature 021).

> **Authorization revocation does not cancel resting orders:** When a participant's authorization is revoked (via admin API or config reload), the session is disconnected but any orders resting in the order book remain active. The operator must issue a CancelAll command via the admin API (Feature 021) to cancel resting orders. This is an operational requirement; the system does not automatically sweep resting orders on revocation.

> **Operator workflow for purging resting orders:** When a participant is suspended or restricted, resting orders from that participant remain in the book until explicitly cancelled. Operators should use the kill switch (Feature 020) to issue a `CancelAll` for the participant's session(s), which will remove all resting orders including stop-list entries.

> **Runtime revocation asymmetry:** If a participant's authorization for a symbol is revoked at runtime (e.g., via admin API), an `OrderCancelReplaceRequest` for a resting order on that symbol will be rejected with `OrdRejReason=3` (A-2 re-runs on cancel/replace per Rule 1 step 5). An `OrderCancelRequest` for the same order will succeed — cancels are exempt from A-2, ensuring participants can always exit resting orders even after authorization is revoked. Operators revoking authorization should expect resting orders to remain until cancelled by the participant.

### Rule D-1 — Duplicate ClOrdID

Within a FIX session, `ClOrdID` (tag 11) must be unique across all `NewOrderSingle` messages. A `ClOrdID` that was used — whether the order is currently open, fully filled, or cancelled — must not be reused within the same session. Duplicate detection persists across TCP reconnects and session-process restarts. The registry is rebuilt from `OrderContextStore` on startup (see Feature 009 §Session Layer OrderContext Log); Logon requests are gated until rebuild completes. Detection coverage extends back `market.session.clordid-dedup-window-hours` (default: 24 h) from the current time — `ClOrdID` values from orders that terminated before that window are not detected as duplicates. The registry resets only on session-level `Logon` with `ResetSeqNumFlag=Y`.

> *In Topology A (single-process), `OrderContextStore` is in-memory only; D-1 detection is session-process-lifetime scoped. A crash and restart without `ResetSeqNumFlag=Y` clears the registry. This is a declared v1 limitation for Topology A.*

For `OrderCancelReplaceRequest`, the new `ClOrdID` (tag 11) must also not have been previously used as a `NewOrderSingle` or `OrderCancelReplaceRequest` `ClOrdID` in the same session.

`ClOrdID` uniqueness is session-scoped: the same `ClOrdID` value appearing in different FIX sessions is not a violation.

Rejection: `OrdRejReason=6`, `Text="Duplicate ClOrdID"`.

### Rule R-1 — Message Rate Limit (Optional)

If `market.pre-trade.rate-limit.orders-per-second` is configured, each session is allocated a per-second token bucket of that capacity. Each `NewOrderSingle` and `OrderCancelReplaceRequest` consumes one token. If no tokens remain, reject with `ExecutionReport`, `ExecType=Rejected`, `OrdRejReason=0`, `Text="Rate limit exceeded: session message rate"`. The rejection is a standard `ExecutionReport` (not a `BusinessMessageReject`), because the message is structurally valid and the MsgType is supported — it is rejected for a business-level policy reason.

`OrderCancelRequest` does not consume a rate-limit token.

Tokens refill at the start of each second. Burst configuration (`market.pre-trade.rate-limit.burst`) allows a one-time burst up to `burst` tokens above the per-second limit.

> **FIX rejection code:** Rate-limit rejections always use `ExecType=Rejected, OrdRejReason=0 (BrokerCredit)` — never `BusinessMessageReject (35=j)`. `BusinessMessageReject` is for structurally valid messages on wrong ports or with unsupported `MsgType`; a rate-limited order is semantically valid and warrants a proper `ExecutionReport` rejection so the client's OMS can record the rejection.

### Rule R-1F — Per-Firm Message Rate Limit (Optional)

If `market.pre-trade.rate-limit.firm-orders-per-second` is configured (global default) or a per-firm override is set (`market.participants[<firmId>].max-orders-per-second`), `FirmRateLimiter` maintains a per-firm token bucket keyed on `firmId`. Each `NewOrderSingle` and `OrderCancelReplaceRequest` from any session belonging to that firm consumes one token from the firm's bucket. If no tokens remain, reject with `ExecutionReport`, `ExecType=Rejected`, `OrdRejReason=0`, `Text="Rate limit exceeded: firm message rate"`.

**Effective limit resolution:**
- If `market.participants[<firmId>].max-orders-per-second` is set to a positive value, that per-firm limit is used.
- If the per-firm entry is absent, `market.pre-trade.rate-limit.firm-orders-per-second` (global default) applies.
- A per-firm value of `0` means no firm-level rate limit for that firm, regardless of the global default.
- If neither a global default nor a per-firm override is configured, R-1F is skipped entirely.

> **Disabling firm-level rate limit:** Setting `firm-orders-per-second=0` disables the firm-level rate limit entirely for that firm. This is distinct from not configuring the key (which uses the global default). See Feature 027 for the full rate-limiting configuration reference.

Sessions with no `firm-id` configured are not subject to R-1F (only to R-1).

> **Startup validation:** At startup, `MarketConfigValidator` emits a WARN for any FIX session configured without a `firm-id` binding. Sessions without `firm-id` are exempt from firm-level OTR and notional checks; this must be an intentional configuration, not an oversight.

`FirmRateLimiter` uses a `LongObjectHashMap<TokenBucket>` keyed on `firmId` (Agrona, no per-message allocation). Tokens refill at the start of each second. The same `TokenBucket` implementation used by R-1 is reused; no burst configuration is provided at the firm level (the per-session burst parameter is not propagated to the firm bucket).

Rule R-1F is applied after Rule R-1 (per-session). An order that fails R-1 is rejected before R-1F is evaluated.

`OrderCancelRequest` does not consume a firm rate-limit token.

`FirmRateLimiter` uses the same `FirmRegistry` instance as N-2F, RF-N-1D, RF-N-3 (dealer check), WT-1, and OTR-1.

> **Same-process constraint:** All firm-level checks (R-1F, N-2F, WT-1, OTR-1) use in-memory shared state that is not visible across process boundaries. In Topology C, all sessions sharing a `firm-id` must be assigned to the same session-layer process instance. `MarketConfigValidator` enforces this at startup. See architecture.md §5.6 for configuration details and the v2 risk gateway roadmap item.

### Rule R-2 — Maximum Concurrent Resting Orders (Optional)

`OpenOrderTracker` maintains a per-session count of resting (open and partially filled) orders. If `market.pre-trade.max-resting-orders` is configured and the session's resting count equals the limit, reject new orders with `OrdRejReason=3`, `Text="Maximum resting orders reached"`.

A per-symbol limit can additionally be configured under `market.instruments[*].max-resting-orders`.

The resting count decreases when an order is fully filled, cancelled, or expired. `OrderCancelReplaceRequest` does not increment the count (the order is already resting).

**Decrement timing:** The resting count is decremented on receipt of the `MatchingEvent` notification (fill, cancel, or expire), before the corresponding `ExecutionReport` is dispatched to the client. This ordering ensures that a new `NewOrderSingle` arriving concurrently on the session thread does not incorrectly observe a stale count that still includes the just-completed order.

> **Pool sizing note:** `max-resting-orders` is a **per-session** gate enforced in the session layer. The matching layer's `OrderState` pool (`market.matching.order-state-pool-size`) is shared across **all sessions** and must be sized to the aggregate: `N × max-resting-orders + stop-order-margin`, where N is the number of configured sessions. A pool sized to only `max-resting-orders` (one session's cap) will exhaust as soon as multiple sessions together exceed that total, producing `OrdRejReason=0` rejections with no pre-trade warning. See Feature 001 Rule 11 for the full sizing formula and `MarketConfigValidator` WARN specification.

**As implemented (T-0260).** The count is kept in three layers, each with an optional limit, by `RestingOrderCounts`:

| Layer | Setting | Default | Refusal (`OrdRejReason=3`) |
|-------|---------|---------|----------------------------|
| Session | `market.pre-trade.max-resting-orders` | 1,000 | `Maximum resting order count exceeded: session` |
| Firm (all of its sessions) | `market.pre-trade.max-firm-resting-orders` | none | `Maximum resting order count exceeded: firm` |
| Venue (every session) | `market.pre-trade.max-venue-resting-orders` | `market.matching.order-state-pool-size` | `Maximum resting order count exceeded: venue` |

An order is counted when it passes every other check (it is the last step of validation, so a refused order is never counted) and stops being counted when it is filled in full, cancelled, expired or rejected by matching, or could not be forwarded. A cancel/replace is the same order. The venue-wide limit is what keeps the matching layer's pool of order states from running out; `order-state-pool-size` must be at least `max-venue-resting-orders`, and nothing ties the pool to the per-session limit any more (a per-session limit larger than the pool is valid). The per-symbol limit (`market.instruments[*].max-resting-orders`) is not implemented.

Before T-0260 the count was kept in one `OpenOrderTracker` for the whole venue, only when an open-exposure limit was configured, and its refusal read "Open exposure limit exceeded". The pool sizing note below no longer applies as written: the venue-wide limit replaces it.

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

> **Cold-start note:** If no collar price is configured for an instrument and no trades have occurred (last-trade-price is undefined), the notional cap N-1 cannot be computed for market orders. `MarketConfigValidator` emits a WARN at startup if any instrument has `notional-cap` configured without a `collar-lower` or `last-close-price` reference. Operators must ensure a reference price is seeded before opening.

See [ADR 012](../../system/decisions/012-reference-price-persistence.md).

Rejection: `OrdRejReason=3`, `Text="Order notional exceeds maximum"`.

### Rule N-2 — Open Order Exposure (Optional)

`OpenOrderTracker` maintains a per-session running sum of `(price × qty)` for all resting orders. If `market.pre-trade.max-open-exposure` is configured and `currentExposure + newOrderNotional > maxOpenExposure`, reject with `OrdRejReason=3`, `Text="Open order exposure limit exceeded"`.

**As implemented (T-0260).** The open exposure is counted per session (`OpenOrderTrackers`: one tracker per session); before, one tracker served the whole venue, so every session's orders counted toward the "per-session" limit. The setting is `market.risk.max-open-exposure`, and the per-firm one `market.risk.max-firm-open-exposure` (Rule N-2F, unchanged). A refusal reads `Open exposure limit exceeded` (`Firm open exposure limit exceeded` for N-2F), with `OrdRejReason=3`.

For `OrderCancelReplaceRequest`: only the delta `(newNotional - oldNotional)` is added to the running sum. If the delta is negative (qty reduced or price lowered), the check always passes.

> **Cancel/replace decreasing quantity:** When a cancel/replace decreases quantity, the N-2 delta is negative, so the notional check trivially passes; the running exposure decreases by the notional of the cancelled quantity.

The running sum decreases as orders are filled, cancelled, or expired.

**What is tracked, and when it is given back (T-0221).** Each tracker holds, per order, the notional it counted for that order. This is what makes the rules above exact:

- A cancel/replace re-counts the order at its new notional, so the sum moves by the difference. Until T-0221 the implementation counted the replacement as a second order (the sum gained the full new notional on every amend, and the order's end removed only part of it), so a participant who amended often drifted into the limit with little real exposure.
- When the order ends (fully filled, cancelled, rejected or expired) exactly what is counted for it is removed, however often it was amended.
- A cancel/replace that is accepted by this check but then rejected by a later check, refused by matching, or not forwarded, puts the order back to what was counted before it. The same holds for a new order rejected by a later check or not forwarded: nothing stays counted for it.
- A cancel/replace does not count against the resting-order limit (Rule R-2): it is the same order.
- Partial fills do not reduce what is counted: an order keeps its full notional until it ends. This is conservative (the sum can overstate open exposure by the filled part of working orders).

### Rule N-2F — Firm-Level Aggregate Open Exposure (Optional)

`FirmOpenOrderTracker` maintains a per-firm running sum of `(price × qty)` across all sessions sharing the same `firmId` in `FirmRegistry`.

**Effective limit resolution:**
- If `market.participants[<firmId>].max-firm-open-exposure` is set to a positive value, that per-firm limit is used.
- If the per-firm entry is absent, `market.pre-trade.max-firm-open-exposure` (global default) applies.
- A per-firm value of `0` means no limit for that firm, regardless of the global default.
- If the effective limit is `0`, the check is skipped for that firm.

If the effective limit is positive and `currentFirmExposure + newOrderNotional > effectiveLimit`, reject with `OrdRejReason=3`, `Text="Firm open order exposure limit exceeded"`.

For `OrderCancelReplaceRequest`: only the delta `(newNotional - oldNotional)` is added to the firm running sum. If the delta is negative, the check always passes.

The running sum decreases as orders are filled, cancelled, or expired — driven by the same `MatchingEvent` fill notifications that drive N-2's per-session tracker.

The firm tracker counts per order in the same way as Rule N-2's tracker, with the same consequences (T-0221): amends move the firm's sum by the difference, and an order's end removes exactly what is counted for it. Before T-0221 the firm's release was computed from the order's original price and quantity, which was wrong after any amend.

All fill-notification update paths described in Rule N-2F (position, daily volume, exposure) are only wired when the corresponding feature is configured and active. In Topology A or when the relevant service is not deployed, the update call is a no-op; no null checks or optional wiring are needed on the hot path — the wiring is established once at startup.

`FirmOpenOrderTracker` shares the `FirmRegistry` instance used by WT-1. `FirmRegistry` is instantiated whenever either `market.pre-trade.firm-level-smp=true` or `market.pre-trade.max-firm-open-exposure > 0` is configured; it is not instantiated if neither feature is enabled.

If the session submitting the order has no `firm-id` configured, N-2F is skipped for that session.

### Rule N-3 — Position Limit (Optional)

`PositionStore` tracks, per `(participantId, instrumentId)`, cumulative fills:
- `longQty` — total quantity bought and filled
- `shortQty` — total quantity sold and filled
- `netQty = longQty - shortQty`

If `market.pre-trade.max-net-long-position` is configured and a buy order would cause `netQty + orderQty > maxNetLong`, reject with `OrdRejReason=3`, `Text="Position limit exceeded"`.

If `market.pre-trade.max-net-short-position` is configured and a sell order would cause `netQty - orderQty < -maxNetShort`, reject with `OrdRejReason=3`, `Text="Position limit exceeded"`.

If `market.pre-trade.max-gross-position` is configured and `longQty + shortQty + orderQty > maxGross`, reject with `OrdRejReason=3`, `Text="Gross position limit exceeded"`.

`PositionStore` is updated from `MatchingEvent` fill notifications in the session layer. Only executed (filled) quantity is tracked; resting order quantity is not counted toward position until a fill occurs.

> **Position limit scope:** By default (`market.pre-trade.position-limit-scope=SESSION`), position limits are tracked and enforced per FIX session (i.e., per `SenderCompID`). When `market.pre-trade.position-limit-scope=FIRM`, `PositionStore` is keyed by `(firmId, instrumentId)` instead of `(sessionId, instrumentId)`, and the limit applies to the aggregate position across all sessions belonging to the same firm. Requires `market.participants[<firmId>].firm-id` to be configured for all sessions.

> **Known design boundary — best-effort enforcement:** Rule N-3 checks the position at submission time against the current `PositionStore` value. No quantity reservation is made against resting orders. If a participant submits two orders whose individual quantities each pass the limit, and both fill concurrently before either fill notification updates `PositionStore`, the post-fill position may exceed the configured limit. This is a deliberate trade-off: reservation-based enforcement would require tracking open order quantity as part of the position, adding latency and complexity on the fill path. Position limits are therefore best-effort controls that bound typical trading behaviour; they do not provide a hard guarantee that the post-fill position is always within the limit under concurrent fill scenarios. Operators who require a hard post-fill guarantee must implement the limit at the clearing layer.

> **Future migration:** `PositionStore` and `DailyVolumeStore` currently use `synchronized` blocks for cross-thread consistency (session thread writes, monitoring thread reads). A future optimization path is to replace `synchronized` with `LongAdder`-based sharding, which eliminates contention under the multiple-session-writers pattern common in Topology C. This migration is deferred until profiling confirms contention is measurable.

### Rule N-4 — Daily Traded Volume / Notional (Optional)

`DailyVolumeStore` tracks, per `(participantId, instrumentId)`, cumulative filled volume since market open:
- `dailyCumQty` — total filled quantity
- `dailyCumNotional` — total filled notional

If `market.pre-trade.max-daily-qty` is configured and `dailyCumQty + orderQty > maxDailyQty`, reject with `OrdRejReason=3`, `Text="Daily volume limit exceeded"`.

If `market.pre-trade.max-daily-notional` is configured and `dailyCumNotional + orderNotional > maxDailyNotional`, reject with `OrdRejReason=3`, `Text="Daily notional limit exceeded"`.

Both counters reset at market open (`TradingScheduler` broadcasts a `ResetDailyCounters` signal on `MarketStateManager` OPEN event). `OrderCancelReplaceRequest` is not re-checked for daily volume since no additional quantity is introduced.

> **Market order notional derivation (N-4):** For market orders, the notional used for daily volume computation is estimated using the following fallback chain: (1) best opposite-side quote, (2) last trade price, (3) collar midpoint, (4) instrument reference price from JDBC seed. If none of these is available, **Rule N-4 is skipped entirely for this order** (consistent with Rule N-1 skip behaviour) and the order is accepted. However, the skip must be logged at ERROR level (not WARN) and the participant's daily notional limit is flagged as "unreliable" in the audit trail for compliance review. Operators configuring `market.pre-trade.max-daily-notional` must seed a reference price for each instrument to ensure the check is effective.
>
> **v2 planned improvement:** In v2, the fallback chain will be extended with a fifth step: (5) previous session's closing price (persisted by `EODProcessor` at market close and loaded into `ReferencePriceStore` at startup). This eliminates the skip scenario for instruments that traded in a prior session. New instruments with no prior close (and no other reference available) will continue to skip Rule N-4 at step 5 exhaustion.

### Rule C-1 — Stop Price Sanity (Optional)

If `market.pre-trade.stop-price-sanity` is enabled and a reference price is available (`LastTradePriceCache`), validate that the stop price is on the correct side of the market:

| Order side | Valid stop price |
|-----------|-----------------|
| Buy (stop-buy) | stop price > reference price (triggers above current market) |
| Sell (stop-sell) | stop price < reference price (triggers below current market) |

A stop price equal to the reference price is rejected on both sides. The trigger conditions are:

- **Stop-buy:** triggers when `lastTradePx >= stopPx`. At equal price, the condition is immediately satisfied → rejected.
- **Stop-sell:** triggers when `lastTradePx <= stopPx`. At equal price, the condition is immediately satisfied → rejected.

Equal-price rejection is therefore symmetric and correct for both sides: in each case the current reference price already satisfies the stop trigger condition, so the order would become a market order on arrival.

If no live reference price is available but a persisted reference price was loaded from `ReferencePriceStore` at startup, the persisted value is used. If neither live nor persisted reference is available, the check is skipped.

**Rejection messages (differentiated by side):**

| Side | `OrdRejReason` | `Text` |
|------|----------------|--------|
| Stop-buy | `0` | `"Stop price at or below current market — stop-buy would trigger immediately"` |
| Stop-sell | `0` | `"Stop price at or above current market — stop-sell would trigger immediately"` |

**Stop-limit price relationship:** For stop-limit orders (OrdType=4), the limit price must be on the correct side of the stop price to ensure the converted limit order is marketable when triggered:

| Order side | Valid relationship |
|-----------|-------------------|
| Buy stop-limit | limit price ≥ stop price |
| Sell stop-limit | limit price ≤ stop price |

A buy stop-limit with `limitPrice < stopPrice` would trigger above the stop price but place a limit order below it — the order could never fill. Similarly, a sell stop-limit with `limitPrice > stopPrice` would be unreachable. Both are rejected with `OrdRejReason=0`, `Text="Stop-limit price relationship invalid"`.

This check is always applied when the order is a stop-limit, regardless of whether `stop-price-sanity` is enabled (it does not depend on a reference price).

**Cancel/replace partial price change:** On a cancel/replace where only one of `StopPx` or `LimitPx` changes (the other is carried forward unchanged), C-1 is evaluated against the final pair of values (the changed field plus the retained field). The C-1 invariant `StopPx ≥ LimitPx` (for buy stop-limits) must hold for the post-replace values.

> **Out of scope — Unmarked short sells (Side=2):** The short sell rules (SS-1, SS-2) apply only to orders explicitly marked as `Side=5` (SellShort) or `Side=6` (SellShortExempt). A participant submitting `Side=2` (Sell) for a position they do not own — an unmarked naked short — is a Reg SHO violation under SEC Rule 200, but the exchange system has no mechanism in v1 to distinguish a covered sell from an unmarked short sell. Position tracking (Rule N-3) records the net position change but does not infer short-sale marking from position sign. Enforcing correct side marking is the responsibility of the participant's order management system. A future feature may cross-reference the participant's position in `PositionStore` against `Side=2` submissions to detect potential unmarked shorts, but this is out of scope for v1.

### Rule SS-1 — Short Sell Marking (Optional)

If `market.pre-trade.short-sell-enforcement` is enabled, orders with `Side=5` (SellShort) or `Side=6` (SellShortExempt) must include FIX tag 114 (`LocateReqd=N`, indicating a locate has been obtained) or have a pre-approved locate on record in `ParticipantRegistry`.

`SellShortExempt` (Side=6) bypasses the locate requirement but is logged for regulatory audit purposes.

If a short sell locate is required but not present: `OrdRejReason=0`, `Text="Short sell locate required"`.

If short sell enforcement is not configured, Rule SS-1 is skipped for all orders.

When an order is classified as `SELL_SHORT_EXEMPT` (Rule SS-1), the matching layer logs an audit record to the structured audit log containing: `ruleId="SS-1"`, `orderId`, `clOrdId`, `sessionId`, `instrument`, `side=SELL_SHORT_EXEMPT`, `timestamp (nanoseconds)`, and `source` (the field or tag that qualified the exemption). The record is written asynchronously to the `market-audit` log via the standard audit event path; retention follows `market.persistence.audit-log-retention-days`. The `ruleId` field is required in all pre-trade audit log entries to allow unambiguous rule attribution during regulatory review.

### Rule SS-2 — Short Sale Price Test / SSR (Optional)

If `market.pre-trade.ssr-enforcement` is enabled and `ShortSaleStateCache` marks the instrument as SSR-triggered (e.g. price has declined ≥10% from prior close), short sell orders (`Side=5`) must be priced strictly above the current best bid on this venue (`BestPriceCache.bestBidPx`).

> **Scope note:** This system is a single-venue matching engine and does not aggregate a national best bid (NBBO). `BestPriceCache.bestBidPx` reflects this venue's top-of-book bid only. In a multi-venue deployment, an external NBBO feed would replace this reference; that integration is out of scope for v1.

If `orderPrice ≤ bestBidPx`, reject with `OrdRejReason=3`, `Text="Short sale price test: price must be above best bid"`.

**Empty book (no best bid available):** When `BestPriceCache.bestBidPx ≤ 0` (no bids on the book), there is no reference price against which to test the short sell. Behaviour is governed by `market.pre-trade.ssr-no-bid-action`:

| `ssr-no-bid-action` | Behaviour |
|---------------------|-----------|
| `REJECT` (default) | Reject the order with `OrdRejReason=3`, `Text="Short sale price test: no best bid available"`. Conservative; prevents any short sell when a reference price cannot be established. Appropriate for venues where regulatory safety is paramount. |
| `SKIP` | Accept the order and emit a WARN log entry: `"SSR check skipped — no best bid for instrument {instrumentId}"`. Permissive; allows short sells when the book is temporarily empty. Appropriate when continuous market access is prioritised and the operator accepts the compliance risk of an unverified price test. |

`SellShortExempt` (Side=6) orders bypass Rule SS-2 regardless of `ssr-no-bid-action`.

If SSR is not triggered for the instrument, Rule SS-2 is skipped.

**SellShortExempt (Side=6) policy:** When `market.pre-trade.sell-short-exempt-requires-market-maker=false` (default), Side=6 is accepted from any participant without a market-maker eligibility check. When set to `true`, the session layer checks the submitting participant's `is-market-maker` flag in `ParticipantRegistry`; if the flag is absent or false, the order is rejected with `OrdRejReason=0`, `Text="SellShortExempt requires market-maker designation"`. Short-sale reporting obligations remain the responsibility of the participant in both modes.

**Startup WARN — unrestricted SellShortExempt:** When `market.pre-trade.short-sell-enforcement=true` and `market.pre-trade.sell-short-exempt-requires-market-maker=false`, `MarketConfigValidator` emits a startup WARN: `'short-sell-enforcement=true but sell-short-exempt-requires-market-maker=false — Side=6 (SellShortExempt) is accepted from any participant; Reg SHO Rule 201(b)(1)(iii) restricts the price-test exemption to designated participants. Set sell-short-exempt-requires-market-maker=true to enforce eligibility.'` Startup is not blocked.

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

Quote quantities are subject to size validation using per-instrument RFQ overrides when configured, falling back to the CLOB quantity rules (Q-1, Q-2, Q-3) otherwise. For two-sided quotes, bid quantity and ask quantity are each validated independently.

**Effective limit resolution for each check:**

| Check | RFQ override | Fallback |
|-------|-------------|---------|
| Minimum quantity | `market.instruments[*].rfq.min-qty` (if set) | `market.instruments[*].min-qty` (Q-1) |
| Maximum quantity | `market.instruments[*].rfq.max-qty` (if set) | `market.instruments[*].max-qty` (Q-2) |
| Lot-size conformance | `market.instruments[*].rfq.lot-size` (if set) | `market.instruments[*].lot-size` (Q-3) |

If neither the RFQ override nor the CLOB fallback is configured for a check, that check is skipped for RFQ quotes. This allows venues to require larger minimum quote sizes than the CLOB minimum (common in fixed income and OTC markets) without changing CLOB order validation.

Rejection for minimum quantity: `OrdRejReason=3`, `Text="Quote quantity below minimum"`.
Rejection for maximum quantity: `OrdRejReason=3`, `Text="Quote quantity exceeds maximum"`.
Rejection for lot-size: `OrdRejReason=0`, `Text="Quote quantity not a multiple of lot size"`.

> **Note:** RFQ quotes are exempt from price rules P-1 (tick-size conformance), P-2 (absolute price bounds), and P-3 (price band) by default. Quote prices are negotiated between requester and dealer; applying order-book price bands would unduly constrain RFQ pricing. All other rules (Q-1..Q-3 via RF-5, RF-1..RF-4, RF-6) still apply.
>
> **Tick-size enforcement for RFQ:** Rule P-1 (tick-size conformance) is applied to RFQ quote prices submitted by dealers by default. When `market.instruments[*].rfq.tick-size-enforcement=DISABLED` (default `ENABLED`), tick-size enforcement is suppressed for RFQ quotes on that instrument. MiFID II RTS 11 requires quote prices to comply with the tick-size regime; the `ENABLED` default reflects this regulatory expectation. Operators serving purely negotiated OTC flows where tick discipline is inapplicable may set `DISABLED` per instrument.

### Rule RF-N-1D — Dealer Quote Notional Cap (Optional)

> **T-0308:** Superseded by Feature 011 Rule RK (Risk for Both Sides), never built as written here. Every limit is checked once, on the RFQ trade at execution, for both sides, with the order's texts (the dealer's as "Refused by the dealer's risk limits"); a quote is not checked on its own notional, and a QuoteRequest not on a notional.

Applies to: `Quote (35=S)` at quote-submission time.

If `market.pre-trade.max-order-notional` is configured (globally), or a per-dealer override is set (`market.participants[<firmId>].max-order-notional`), validate:

```
quotePrice × quoteQty ≤ effectiveNotionalCap
```

**Effective cap resolution:** If `market.participants[<firmId>].max-order-notional` is set to a positive value for the dealer's firm, that value is used. If absent, the global `market.pre-trade.max-order-notional` applies. A per-firm value of `0` means no cap for that dealer regardless of the global default.

For two-sided quotes, bid and ask are each validated independently.

This is a per-quote fatfinger guard using the same config keys as Rule N-1 and Rule RF-N-1. It does not require position tracking — it checks quote size and price at submission time only.

Rejection: `OrdRejReason=3`, `Text="Dealer quote notional exceeds maximum"`.

### Rule RF-6 — RFQ Open for Quoting

A `Quote` must reference an `RfqId` that corresponds to a currently active RFQ session. An RFQ is considered open for quoting when its session state is `OPEN` or `NEGOTIATING`. The session layer maintains a local `ActiveRfqSet` of `rfqId` values for RFQs that have been forwarded to the RFQ engine and not yet closed; `ActiveRfqSet` tracks both `OPEN` and `NEGOTIATING` states. If the `RfqId` is absent from `ActiveRfqSet`, reject with `OrdRejReason=0`, `Text="RFQ not open for quoting"`.

> **Why `NEGOTIATING` must be included:** Rule Q-S-1 (Feature 011) explicitly accepts dealer `Quote` submissions while the RFQ is in `NEGOTIATING` state (the dealer is responding to a counter). If `ActiveRfqSet` tracked only `OPEN`, legitimate counter-response quotes would be rejected here at the pre-trade layer before reaching the RFQ engine.

### Rule RF-N-1 — RFQ Notional Value Cap (Optional)

> **T-0308:** Superseded by Feature 011 Rule RK (Risk for Both Sides), never built as written here. Every limit is checked once, on the RFQ trade at execution, for both sides, with the order's texts (the dealer's as "Refused by the dealer's risk limits"); a quote is not checked on its own notional, and a QuoteRequest not on a notional.

Applies to: `QuoteResponse` (HIT/LIFT execution), `QuoteRequest`.

If `market.pre-trade.max-order-notional` is configured, validate:

```
quotePrice × quoteQty ≤ maxOrderNotional
```

For `QuoteResponse`, `quotePrice` is the accepted quote price and `quoteQty` is the execution quantity. For `QuoteRequest`, if a limit price is specified, `quotePrice × requestedQty` is validated; if no price is specified, this check is skipped.

Rejection: `OrdRejReason=3`, `Text="RFQ notional exceeds maximum"`.

### Rule RF-N-3 — RFQ Position Limit (Optional)

> **T-0308:** Superseded by Feature 011 Rule RK (Risk for Both Sides), never built as written here. Every limit is checked once, on the RFQ trade at execution, for both sides, with the order's texts (the dealer's as "Refused by the dealer's risk limits"); a quote is not checked on its own notional, and a QuoteRequest not on a notional.

Applies to: `QuoteResponse` (HIT/LIFT execution).

If `market.pre-trade.max-net-long-position` or `market.pre-trade.max-net-short-position` or `market.pre-trade.max-gross-position` is configured, the same position limit checks as Rule N-3 are applied to **both the requester and the winning dealer** at HIT/LIFT execution time, using the accepted quote price and execution quantity.

**Requester check:** The requester's `PositionStore` is checked for the side the requester is taking (as specified in the `QuoteResponse`). If the requester's position would breach their configured limit, the execution is rejected. Rejection: `OrdRejReason=3`, `Text="Position limit exceeded"`.

**Dealer check:** The winning dealer acquires the opposite position to the requester. The dealer's `PositionStore` is checked against the position limits for the dealer's side of the trade. If the dealer's position would breach their configured limit, the execution is rejected. Rejection: `OrdRejReason=3`, `Text="Dealer position limit exceeded"`.

Both checks use the same `PositionStore` read path and the same position-limit config keys (`max-net-long-position`, `max-net-short-position`, `max-gross-position`). Both the requester's and the dealer's `PositionStore` are updated via the fill-notification path on execution.

**Implementation constraint — read-only pre-flight:** Both the requester check and the dealer check must be performed as **read-only evaluations** before any `PositionStore` write occurs. The implementation must evaluate both limits using current `PositionStore` values, and only if both pass should the execution proceed to the fill-notification path that updates `PositionStore`. If the requester check passes but the dealer check fails, no `PositionStore` update may have occurred for the requester — the requester check must not write as a side effect of evaluation. Implementations that write to `PositionStore` before completing all checks violate this rule and may leave the requester's position incremented without a corresponding trade.

### Rule RF-N-4 — RFQ Daily Volume / Notional (Optional)

> **T-0308:** Superseded by Feature 011 Rule RK (Risk for Both Sides), never built as written here. Every limit is checked once, on the RFQ trade at execution, for both sides, with the order's texts (the dealer's as "Refused by the dealer's risk limits"); a quote is not checked on its own notional, and a QuoteRequest not on a notional.

Applies to: `QuoteResponse` (HIT/LIFT execution).

If `market.pre-trade.max-daily-qty` or `market.pre-trade.max-daily-notional` is configured, the same daily volume checks as Rule N-4 are applied to **both the requester and the winning dealer** before execution, using the execution quantity and accepted quote price as inputs. This mirrors the bilateral pattern of Rule RF-N-3 (position limits).

**Requester check:** The requester's `DailyVolumeStore` is checked for `dailyCumQty + executionQty > maxDailyQty` and `dailyCumNotional + executionNotional > maxDailyNotional`. Rejection: `OrdRejReason=3`, `Text="Daily volume limit exceeded"` or `Text="Daily notional limit exceeded"`.

**Dealer check:** The winning dealer's `DailyVolumeStore` is checked using the same thresholds for the dealer's side of the trade. Rejection: `OrdRejReason=3`, `Text="Dealer daily volume limit exceeded"` or `Text="Dealer daily notional limit exceeded"`.

**Implementation constraint — read-only pre-flight:** Both the requester check and the dealer check must be performed as **read-only evaluations** of `DailyVolumeStore` before any write occurs. Both limits are evaluated using current store values; only if both pass does execution proceed to the fill-notification path that updates `DailyVolumeStore`. This mirrors the RF-N-3 atomicity constraint. If either check fails, the execution is rejected and no `DailyVolumeStore` update occurs for either party. Both the requester's and the dealer's `DailyVolumeStore` are updated via the fill-notification path on execution.

### Rule RF-WT-1 — RFQ Wash Trade Prevention (Optional)

Applies to: `QuoteResponse` (HIT/LIFT execution).

If `market.pre-trade.firm-level-smp` is enabled, the requester and the selected dealer are checked for firm-level identity before execution. If the requester and dealer share the same `firmId` in `FirmRegistry`, the execution is rejected as a wash trade.

Rejection: `OrdRejReason=0`, `Text="Wash trade: requester and dealer belong to the same firm"`.

> **Note:** Rules RF-N-1D, RF-N-1, RF-N-3, RF-N-4, and RF-WT-1 apply the same risk limits to the RFQ path that N-1, N-3, N-4, and WT-1 apply to the CLOB order entry path. RF-N-1D adds a dealer-side fatfinger guard at quote submission; RF-N-3 extends position checks to both requester and winning dealer at execution; RF-N-4 extends daily volume checks to both requester and winning dealer at execution. Without these rules, a participant could bypass CLOB-enforced limits by routing flow through the RFQ engine.

**Ownership note:** RF-D-2 (concurrent RFQ limit per requester+instrument) is a pre-trade validation rule owned by the pre-trade checks layer (Feature 004), not the RFQ engine. It is enforced at the point of `NewOrderSingle` or `QuoteRequest` submission. The pre-trade layer maintains a per-session RFQ counter that increments on accepted RFQ requests and decrements on terminal RFQ states (DONE, EXPIRED, CANCELLED). RF-D-2 is listed in the RF- rule namespace to make the RFQ message validation pipeline explicit, and the enforcement point is the pre-trade validator's inbound `QuoteRequest` handler.

### Rule WT-1 — Firm-Level Wash Trade Prevention (Optional)

If `market.pre-trade.firm-level-smp` is enabled, `FirmRegistry` maps each `SenderCompID` to a `firmId`. When an aggressor order arrives, `OpenOrderTracker` is queried for resting orders on the opposite side at a crossing price from any session belonging to the same firm.

If a potential wash trade is detected, the aggressor is rejected with `OrdRejReason=0`, `Text="Wash trade: would match resting order from same firm"`.

This is an extension of matching-layer SMP (Feature 001 Rule 6), which uses `account` as its detection key. WT-1 intentionally uses `firmId` (firm-level) rather than `account` (account-level): SMP prevents self-matching within a single account, while WT-1 prevents cross-account wash trades within the same firm. Both checks are independent and may fire on the same order.

If firm-level SMP is not configured, Rule WT-1 is skipped.

When SMP cancellation occurs (`ExecType=Cancelled` on the aggressive or resting order), the execution report's `Text` field contains the cancellation reason (e.g., `'Cancelled by SMP — CANCEL_AGGRESSIVE'`), making the SMP reason visible to the client in the execution report. This satisfies the MiFID II Article 48 requirement that firms have mechanisms to identify and prevent wash trades; the SMP reason in `Text` provides the audit evidence.

> **SMP configuration dependency:** Rule WT-1 checks firm-level wash trades using `firmId`. If `market.matching.self-match-prevention-key=ACCOUNT` (the default), the matching layer's SMP check operates on account rather than firm level. To fully prevent intra-firm wash trades at both layers, `self-match-prevention-key` should be set to `FIRM` and `self-match-prevention` to a cancellation mode. If only WT-1 is enabled without firm-level SMP in the matching layer, the wash trade check fires at pre-trade but a fill may still occur if the order enters the book and meets a same-firm resting order. Startup emits an **ERROR** log entry (not WARN) if `market.pre-trade.firm-level-smp=true` and `self-match-prevention-key ≠ FIRM`; startup proceeds but operators must treat this as a required configuration fix before going live.
>
> **Known race window (best-effort pre-trade prevention):** WT-1 queries `OpenOrderTracker` for resting orders at pre-trade validation time. `OpenOrderTracker` is updated only after a `MatchingEvent` confirming acceptance — not at command-dispatch time. If two sessions belonging to the same firm dispatch crossing orders within the same sub-millisecond window, both orders may pass WT-1 (neither is yet visible in `OpenOrderTracker`) and both reach the matching layer. In this case the matching-layer SMP mechanism handles the wash trade: with `self-match-prevention-key=FIRM` and a cancellation mode, the aggressive order is cancelled at matching time and an `ExecType=Cancelled` report is generated with `Text="Cancelled by SMP"`. WT-1 therefore provides **best-effort pre-trade prevention** only; complete protection against concurrent same-firm submissions requires `self-match-prevention-key=FIRM` with a non-NONE SMP cancellation mode configured in the matching layer. Operators must not rely on WT-1 alone to satisfy wash-trade prevention obligations under MiFID II Article 48.

**Configuration error — startup blocked:** The combination of `wash-trade-prevention=ENABLED` and `self-match-prevention=NONE` is a configuration error. The system will fail to start with: `ConfigurationException: wash-trade-prevention requires self-match-prevention != NONE`. Rationale: WT-1 without SMP creates an unenforceable rule — the wash trade is detected but the incoming order is not cancelled.

### Rule TIF-1 — TimeInForce Lifecycle: Day and GTC Orders at Market Close

Day orders end with the trading day: the end-of-day run (Feature 029 Rule EOD-1a, T-0238) sends `CANCEL_ALL_DAY`, for an instrument when its trading day ends and for the whole venue when the run starts, which cancels every resting Day order; the resulting `ExecType=Cancelled` events are delivered as `ExecutionReport` messages if the session is still connected.

GTC orders are **not** cancelled at the close: they stay in the book overnight (`market.sessions.gtc-carry-over`, default true). Good-till-date orders follow Rule TIF-2.

> Until T-0238 nothing triggered this in a running venue: a Day order stayed in the book across the close. It is now triggered by the schedule, by an operator, or at start-up for a missed day (Feature 029 Rule EOD-1a).
>
> Corrected 2026-10-11 (T-0236). This rule used to say that the scheduler cancels every resting order of every session at the close, GTC included. That was never what the venue did: since Feature 029 only Day orders are cancelled, by the end-of-day reset.

### Rule TIF-2 — GTD Orders

A GTD order ends at the earlier of two moments:

1. **Its expiry time** (`ExpireTime`, or the end of `ExpireDate` in the venue's time zone). The `GtdExpiryMonitor` in the session layer wakes at the next expiry and sends an individual `Cancel` for the order.
2. **The market close of its last trading day** (T-0236). When an instrument closes, each of its GTD orders whose expiry falls **before the instrument's next open** is expired at once: such an order could never trade again, so it ends with the trading day rather than resting in a closed book until its expiry time. In practice an order given by `ExpireDate` expires at the close of that date, not at midnight; midnight is only reached when no close runs for the instrument that day.

A GTD order whose expiry is at or after the next open is **not** touched by the close: it stays in the book overnight, as a GTC order does, and ends at the close of its own last day (or at its `ExpireTime`, if that comes first during a later session).

Either way the order ends as `ExecType=C (Expired)`, never as `Cancelled`.

**The close, as implemented (T-0236, moved into the session layer by T-0242):**

- **When.** When the instrument becomes `CLOSED`: the session layer acts on the instrument's `PHASE_CHANGE` to `CLOSED` from the matching layer (`ArtioOutboundEventPoller` → `GtdExpiryMonitor.onInstrumentClosed`). That is after the closing uncross, at the post-close end if the instrument was still open then, and when a venue started outside trading hours is reconciled to `CLOSED`. An instrument halted or suspended at its post-close end does not close, but its `PHASE_CHANGE` says that its trading day has ended, and its orders due before its next open expire then all the same (T-0250, Feature 016 Rule PH-9). It does not depend on which process runs the trading scheduler: before T-0242 the scheduler called the monitor directly, and where the two were separate processes nothing was expired. A venue that was down across the close expires these orders at recovery, before logons (Feature 009 Rule P-20).
- **Next open.** The instrument's open on the next trading day of the venue's trading calendar (Feature 016 Rule PH-14, T-0240), on the venue clock in the venue's time zone, at that day's open (a special open if the day has one). So an order good till a Saturday, a Sunday or a closed date expires at the close of the last trading day before it, and an order whose `ExpireTime` falls before a late open expires at the close before that day.
- **How.** `GtdExpiryMonitor.expireDueBefore(instrument, nextOpen)`, with the next open from the session layer's own view of the schedules and the calendar (`TradingSessions`), sends the same per-order `Cancel` as an expiry at the order's own time, so reporting, refusal and retry are those described below.

**As implemented (T-0230):**

- **Expiry time.** From `ExpireTime (126)` when present (a UTC timestamp, that instant); otherwise from `ExpireDate (432)` (the end of that day in the venue's time zone). FIX 4.4 requires one of the two for `TimeInForce=GTD`; an order with neither, or with one that cannot be read, is rejected as Rule T-4 rejects a past expiry.
- **Registration.** The order is registered with the monitor when the matching engine acknowledges it (`New`), registered afresh on a confirmed cancel/replace (which may change the expiry, or the time in force), and dropped when it is filled in full, cancelled, rejected or expired.
- **Expiry.** When the venue clock (`VenueClock`) reaches the expiry the monitor sends one `Cancel` for the order. Its confirmation is reported to the participant as `ExecType=C (Expired)`, `OrdStatus=C`, `LeavesQty=0`, with the order's `CumQty`. If the participant's own cancel or cancel/replace is pending at that moment, that request is answered as what it is, and the expiry cancel then finds no order.
- **A refused expiry cancel** (an auction's cancel freeze, a halt) leaves the order open past its expiry; the monitor tries again after one second of venue time until the cancel is taken.
- **Restart.** After a session-layer restart the monitor registers every good-till-date order still open in the recovered `OrderContextStore`; one whose expiry passed while the venue was down is expired before the venue takes a logon (Feature 009 Rule P-20, T-0236).

### Rule TIF-3 — Market Re-open

At market open, `TradingScheduler` sets `MarketStateManager` to OPEN, resets `DailyVolumeStore`, and updates `InstrumentStateStore` to `CONTINUOUS` for all instruments not otherwise configured. No other automatic action.

### Rule CR-1 — Cancel/Replace Re-validation

When an `OrderCancelReplaceRequest` is received:

- Rules that apply to **modified fields only**: P-1, P-2, P-3, C-1 (only if limit/stop price changes); Q-1, Q-2, Q-3, Q-4, Q-5, N-1 (only if qty or price changes). P-1 (tick-size) re-runs independently for both `LimitPx` (if changed) and `StopPx` (if changed); each price field is validated independently against the tick-size rule. If only the stop price changes, P-1 runs only for the stop price; if only the limit price changes, P-1 runs only for the limit price; if both change, both are validated independently. **Stop price on stop/stop-limit cancel/replace:** P-1 (tick-size conformance) re-runs for the stop price if the stop price changes on a cancel/replace of a stop or stop-limit order; the limit price P-1 check and stop price P-1 check re-run independently.
- Rules that always apply regardless of what changed: TM-1, I-1, I-2, A-1, A-2, D-1 (for the new `ClOrdID`), R-1, R-1F, T-1, T-2, T-3, T-4, N-2 (delta check), N-3, SS-1, SS-2, WT-1.
- Rules that do **not** apply to cancel/replace: R-2 (order is already counted), N-4 (no new qty introduced until fills occur).

**N-2 vs. N-3 re-evaluation asymmetry on cancel/replace:** N-2 (notional exposure) uses a delta-only check on cancel/replace — only the change in quantity × price is evaluated against the remaining headroom. N-3 (position limits) performs a full re-evaluation of the new order state against the current position, as position limits may have changed between the original submission and the cancel/replace. This asymmetry is intentional: N-2 is a session-scoped running counter that naturally supports delta updates; N-3 reads a shared position store that may have been updated by fills on other orders.

> **N-1 / N-2 asymmetry note:** N-1 (fat-finger absolute notional cap) performs full re-evaluation on cancel/replace using the new order's full quantity and new price. N-2 (running exposure) uses delta-only evaluation. This asymmetry means that a cancel/replace that does not increase exposure (delta ≤ 0) still triggers an N-1 re-evaluation against the full post-replace notional.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-PT-01 | Limit order with price not a multiple of tick size → ExecType=Rejected, OrdRejReason=0 | Unit |
| AC-PT-02 | Limit order with price exactly a multiple of tick size → accepted | Unit |
| AC-PT-03 | Stop-limit order: both limit price and stop price validated for tick size; either violation rejects | Unit |
| AC-PT-04 | Price below configured lowest-price → ExecType=Rejected, OrdRejReason=3 | Unit |
| AC-PT-05 | Price above configured highest-price → ExecType=Rejected, OrdRejReason=3 | Unit |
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
| AC-PT-24 | GTD order whose expiry falls after the market close and before the next open → expired (`ExecType=C`) at the close, not at its expiry time; a GTD order due after the next open stays | System (`GtdExpirySystemTest`) |
| AC-PT-25 | Unsupported TimeInForce value → Rejected, OrdRejReason=0 | Unit |
| AC-PT-26 | Cancel/replace modifying price to a non-tick-size value → OrderCancelReject | Unit |
| AC-PT-27 | Cancel/replace modifying qty below min-qty → OrderCancelReject | Unit |
| AC-PT-28 | When no pre-trade limits are configured, all orders pass validation (no false rejections) | Unit |
| AC-PT-29 | NewOrderSingle for HALTED instrument → ExecType=Rejected, OrdRejReason=2 | Unit |
| AC-PT-30 | NewOrderSingle for SUSPENDED instrument → ExecType=Rejected, OrdRejReason=2 | Unit |
| AC-PT-30a | Instrument transitions to SUSPENDED while RFQ is OPEN → RFQ immediately cancelled; active-quote dealers receive QuoteStatusReport QuoteStatus=7; requester receives QuoteStatusReport Text contains "suspended" | Integration |
| AC-PT-30b | Instrument transitions to SUSPENDED while RFQ is QUOTES_PRESENTED → RFQ immediately cancelled; same notifications as OPEN case | Integration |
| AC-PT-30c | Instrument transitions to HALTED while RFQ is OPEN → RFQ allowed to run to completion; new QuoteRequest targeting halted instrument rejected | Integration |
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
| AC-PT-NR-1 | Cancel/replace decreasing order quantity: N-2 delta is negative (net reduction in exposure); N-2 check trivially passes; running notional exposure decreases by the quantity reduction × price | Unit |
| AC-PT-61 | Buy order that would push net long position above max-net-long → Rejected, OrdRejReason=3 | Unit |
| AC-PT-62 | Sell order that would push net short beyond max-net-short → Rejected, OrdRejReason=3 | Unit |
| AC-PT-63 | Gross position limit: order that would exceed max-gross → Rejected, OrdRejReason=3 | Unit |
| AC-PT-64 | Sell fill reduces net long; subsequent buy that was blocked by N-3 is now accepted | Integration |
| AC-PT-65 | New order where dailyCumQty + orderQty > max-daily-qty → Rejected, OrdRejReason=3 | Unit |
| AC-PT-66 | New order within daily volume limit → not rejected by Rule N-4 | Unit |
| AC-PT-67 | Daily volume counters reset at market open | Integration |
| AC-PT-68 | Stop-buy with stop price at or below last trade price → Rejected, OrdRejReason=0, Text="Stop price at or below current market — stop-buy would trigger immediately" | Unit |
| AC-PT-68a | Stop-sell with stop price at or above last trade price → Rejected, OrdRejReason=0, Text="Stop price at or above current market — stop-sell would trigger immediately" | Unit |
| AC-PT-69 | Stop-sell with stop price strictly below last trade price → not rejected by Rule C-1 | Unit |
| AC-PT-70 | Stop-buy with stop price strictly above last trade price → not rejected by Rule C-1 | Unit |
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
| AC-PT-76a | `sell-short-exempt-requires-market-maker=true`: Side=6 from non-market-maker participant → Rejected, OrdRejReason=0, Text contains "market-maker" | Unit |
| AC-PT-76b | `sell-short-exempt-requires-market-maker=true`: Side=6 from participant with `is-market-maker=true` → accepted | Unit |
| AC-PT-76c | `short-sell-enforcement=true` and `sell-short-exempt-requires-market-maker=false`: `MarketConfigValidator` emits startup WARN containing "sell-short-exempt-requires-market-maker"; startup succeeds | Unit |
| AC-PT-77 | SSR not triggered for instrument → Rule SS-2 skipped | Unit |
| AC-PT-77a | SSR active; `ssr-no-bid-action=REJECT`; `BestPriceCache.bestBidPx ≤ 0` (empty book) → Rejected, OrdRejReason=3, Text contains "no best bid available" | Unit |
| AC-PT-77b | SSR active; `ssr-no-bid-action=SKIP`; `BestPriceCache.bestBidPx ≤ 0` (empty book) → order accepted; WARN log entry emitted containing instrument ID | Unit |
| AC-PT-77c | SSR active; `ssr-no-bid-action` not configured (default=REJECT); empty book → Rejected (same as AC-PT-77a) | Unit |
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
| AC-PT-93 | Quote quantity below CLOB `min-qty` (no RFQ override) → Rejected, OrdRejReason=3 | Unit |
| AC-PT-94 | Two-sided quote: bid quantity valid, ask quantity below minimum → Rejected | Unit |
| AC-PT-93a | `rfq.min-qty` set higher than `min-qty`; quote qty between the two → Rejected using RFQ minimum | Unit |
| AC-PT-93b | `rfq.min-qty` set; quote qty at or above RFQ minimum → not rejected by RF-5 min check | Unit |
| AC-PT-93c | `rfq.max-qty` set lower than `max-qty`; quote qty between the two → Rejected using RFQ maximum | Unit |
| AC-PT-93d | `rfq.lot-size` set; quote qty not a multiple of RFQ lot-size → Rejected, OrdRejReason=0 | Unit |
| AC-PT-93e | `rfq.lot-size` set; quote qty a multiple of RFQ lot-size → not rejected by RF-5 lot-size check | Unit |
| AC-PT-93f | No RFQ override and no CLOB fallback configured for a check → that check skipped; order accepted | Unit |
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
| AC-PT-106 | N-1 market order with collar configured but no reference price (live or persisted): Rule N-1 skipped at pre-trade; order forwarded to matching layer; matching layer rejects with `ExecType=Rejected`, `OrdRejReason=3`, `Text="No reference price for collar"` per Feature 001 Rule 9 | Integration |
| AC-PT-107 | N-1 market order with collar configured and persisted reference (no live): notional computed using persisted reference as collar base | Unit |
| AC-PT-108 | C-1 stop price sanity with persisted reference (no live): validates stop price against persisted reference | Unit |
| AC-PT-109 | C-1 stop price sanity with no reference (live or persisted): check skipped, order accepted | Unit |
| AC-PT-109a | P-AGG-1 enabled, `skip-during-auctions=true` (default), instrument in OPENING_AUCTION → P-AGG-1 skipped; aggressive order accepted | Unit |
| AC-PT-109b | P-AGG-1 enabled, `skip-during-auctions=false`, instrument in OPENING_AUCTION → P-AGG-1 applied against BestPriceCache; aggressive order rejected | Unit |
| AC-PT-109c | P-AGG-1 enabled, instrument returns to CONTINUOUS → P-AGG-1 active again; order priced excessively past opposing best → Rejected | Unit |
| AC-PT-110 | Config validation: `price-band.enabled=true` with `width-bps=0` → process fails to start with descriptive error | Unit |
| AC-PT-111 | Two sessions from same firm; combined open exposure exceeds `max-firm-open-exposure`; second session's order → Rejected, OrdRejReason=3, Text contains "Firm open order exposure" | Unit |
| AC-PT-112 | Same firm, combined exposure within `max-firm-open-exposure` → not rejected by Rule N-2F | Unit |
| AC-PT-113 | Per-firm override set to positive value below global default; firm exposure exceeds per-firm value → Rejected; global default not applied | Unit |
| AC-PT-114 | Per-firm override set to `0`; global default is positive → N-2F skipped for that firm; order accepted | Unit |
| AC-PT-115 | Session with no `firm-id` configured; global `max-firm-open-exposure` set → N-2F skipped for that session | Unit |
| AC-PT-116 | Fill on one session in a firm reduces firm-level running sum; subsequent order previously blocked by N-2F is now accepted | Integration |
| AC-PT-117 | Peg order submitted for instrument with `peg-orders.enabled=false`: rejected with `OrdRejReason=2`, Text contains "Peg orders not supported" | Unit |
| AC-PT-118 | Peg order with invalid or absent peg type: rejected with `OrdRejReason=0`, Text contains "Unsupported or missing peg type" | Unit |
| AC-PT-119 | Peg order with non-zero offset not a multiple of tick size: rejected with `OrdRejReason=0`, Text contains "Peg offset not a multiple of tick size" | Unit |
| AC-PT-120 | Peg order with TIF=IOC: rejected at step 1a with `OrdRejReason=0`, Text contains "TimeInForce not compatible with peg orders" | Unit |
| AC-PT-121 | Peg order with TIF=FOK: rejected at step 1a with `OrdRejReason=0`, Text contains "TimeInForce not compatible with peg orders" | Unit |
| AC-PT-122 | Peg order submitted during `PRE_OPEN` phase: rejected with `OrdRejReason=2`, Text contains "Order type not permitted in current market phase" | Unit |
| AC-PT-123 | Peg order with valid type (`MIDPOINT`), zero offset, TIF=Day, instrument enabled, `CONTINUOUS` phase: accepted through all P-PEG checks | Unit |
| AC-PT-124 | Two sessions from same firm; combined rate exceeds `rate-limit.firm-orders-per-second`; order from second session → Rejected, OrdRejReason=0, Text contains "Firm order rate limit" | Unit |
| AC-PT-125 | Firm-level rate limit: per-firm override above global; firm within per-firm limit but above global → not rejected (per-firm override applies) | Unit |
| AC-PT-126 | Firm-level rate limit: per-firm override set to 0; global configured → R-1F skipped for that firm; order accepted | Unit |
| AC-PT-127 | Session with no firm-id; firm rate limit configured → R-1F skipped for that session | Unit |
| AC-PT-128 | ~~Dealer quote where `price × qty > max-order-notional` → Rejected, OrdRejReason=3, Text contains "Dealer quote notional"~~ Superseded (T-0308): a quote is not checked on its notional; the trade is (Feature 011 AC-RFQ-121, AC-RFQ-122) | Unit |
| AC-PT-129 | ~~Dealer quote where `price × qty ≤ max-order-notional` → not rejected by RF-N-1D~~ Superseded (T-0308), as AC-PT-128 | Unit |
| AC-PT-130 | ~~Two-sided dealer quote: bid side valid, ask side exceeds notional cap → Rejected~~ Superseded (T-0308), as AC-PT-128 | Unit |
| AC-PT-131 | ~~Dealer with per-firm notional override; quote within per-firm limit but above global → not rejected by RF-N-1D (per-firm override applies)~~ Superseded (T-0308), as AC-PT-128 | Unit |
| AC-PT-132 | ~~HIT/LIFT where winning dealer's position would breach their `max-net-short-position` → Rejected, OrdRejReason=3, Text contains "Dealer position limit"~~ Superseded (T-0308): Feature 011 AC-RFQ-122 (Text "Refused by the dealer's risk limits") | Integration |
| AC-PT-133 | ~~HIT/LIFT where winning dealer's position is within limits → not rejected by RF-N-3 dealer check~~ Superseded (T-0308): Feature 011 AC-RFQ-122 | Integration |
| AC-PT-134 | ~~HIT/LIFT where requester position is within limits but dealer position would breach limit → Rejected; no fill occurs~~ Superseded (T-0308): Feature 011 AC-RFQ-122 | Integration |
| AC-PT-135 | ~~HIT/LIFT where requester daily qty is within limit but winning dealer's daily qty would be exceeded → Rejected, OrdRejReason=3, Text contains "Dealer daily volume"~~ Superseded (T-0308): Feature 011 AC-RFQ-122 | Integration |
| AC-PT-136 | ~~HIT/LIFT where requester daily notional is within limit but winning dealer's daily notional would be exceeded → Rejected, OrdRejReason=3, Text contains "Dealer daily notional"~~ Superseded (T-0308): Feature 011 AC-RFQ-122 | Integration |
| AC-PT-137 | ~~HIT/LIFT where both requester and dealer daily volume are within limits → not rejected by RF-N-4~~ Superseded (T-0308): Feature 011 AC-RFQ-121, AC-RFQ-122 | Integration |
| AC-PT-138 | A NewOrderSingle for an unknown symbol is rejected by `FIXTranslator.translateNewOrderSingle` (before reaching the validator) with `ExecType=Rejected` | Unit + System |
| AC-PT-139 | A NewOrderSingle with `HandlInst != 1` (manual or semi-automated) is rejected by `FIXTranslator.translateNewOrderSingle` with `ExecType=Rejected, Text="HandlInst must be 1 (automated private)"` | Unit + System |
| AC-PT-140 | A NewOrderSingle with an unsupported `TimeInForce` value (FIX 4.4 enum values 2 At-the-Opening or 5 Good-Till-Crossing) is rejected at validator step 1 with `ExecType=Rejected, Text="Unsupported TimeInForce"` | Unit + System |
| AC-PT-141 | Every rejection produced by the pre-trade validator is delivered to the client as an `ExecutionReport(150=8)` with FIX tag 58 (`Text`) populated with a non-empty, human-readable reason string | Unit + System |
| AC-PT-142 | An order whose limit/IOC/FOK/StopLimit `Price` is absent (or 0) is rejected at validator step 13 with `Text="Price required for this order type"`; Market and Stop orders carrying no `Price` field are NOT rejected by this rule | Unit + System |
| AC-PT-143 | An order with `MinQty > 0` and `OrdType=Market (1)` is rejected at validator step 21 with `Text="MinQty not permitted for market orders"` | Unit + System |
| AC-PT-144 | An order with `MinQty > 0` and `TimeInForce=FOK (4)` is rejected at validator step 21 with `Text="MinQty not permitted for FOK orders"` (because FOK is full-or-nothing, MinQty is redundant) | Unit + System |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.pre-trade.transact-time-max-age-seconds` | integer | (not configured) | Maximum staleness/future skew for TransactTime |
| `market.pre-trade.trading-hours.open` | UTC time | (not configured) | Market open time (inclusive) |
| `market.pre-trade.trading-hours.close` | UTC time | (not configured) | Market close time (exclusive) |
| `market.pre-trade.rate-limit.orders-per-second` | integer | (not configured) | Per-session message rate limit |
| `market.pre-trade.rate-limit.burst` | integer | (not configured) | One-time burst tokens above per-second limit |
| `market.pre-trade.rate-limit.firm-orders-per-second` | integer | (not configured) | Global default per-firm aggregate message rate limit across all sessions sharing the same `firm-id`; absent = no firm-level rate limit |
| `market.pre-trade.max-resting-orders` | integer | 1,000 | Maximum concurrent resting orders per session (Rule R-2) |
| `market.pre-trade.max-firm-resting-orders` | integer | (none) | Maximum concurrent resting orders per firm, across its sessions (Rule R-2, T-0260) |
| `market.pre-trade.max-venue-resting-orders` | integer | `market.matching.order-state-pool-size` | Maximum concurrent resting orders for the venue (Rule R-2, T-0260); must not exceed the order-state pool |
| `market.pre-trade.max-order-notional` | long | (not configured) | Per-order notional value cap |
| `market.pre-trade.max-open-exposure` | long | (not configured) | Per-session cumulative resting notional cap |
| `market.pre-trade.max-firm-open-exposure` | long | 0 (disabled) | Global default firm-level cumulative resting notional cap summed across all sessions sharing a `firm-id`; `0` = disabled |
| `market.participants[<firmId>].max-firm-open-exposure` | long | (inherits global) | Per-firm override of `max-firm-open-exposure`; positive value replaces the global default for this firm; `0` = no limit for this firm regardless of global default; absent = inherit global |
| `market.participants[<firmId>].max-orders-per-second` | integer | (inherits global) | Per-firm override of the firm-level rate limit (R-1F); positive value replaces `rate-limit.firm-orders-per-second` for this firm; `0` = no firm rate limit for this firm; absent = inherit global |
| `market.participants[<firmId>].max-order-notional` | long | (inherits global) | Per-firm override of the per-order notional cap (N-1, RF-N-1D); positive value replaces `max-order-notional` for this firm; `0` = no notional cap for this firm; absent = inherit global |
| `market.pre-trade.max-net-long-position` | long | (not configured) | Maximum net long position per participant per instrument |
| `market.pre-trade.max-net-short-position` | long | (not configured) | Maximum net short position per participant per instrument |
| `market.pre-trade.max-gross-position` | long | (not configured) | Maximum gross position per participant per instrument |
| `market.pre-trade.max-daily-qty` | long | (not configured) | Maximum daily traded quantity per participant per instrument |
| `market.pre-trade.max-daily-notional` | long | (not configured) | Maximum daily traded notional per participant per instrument |
| `market.pre-trade.aggressiveness.skip-during-auctions` | boolean | true | Skip P-AGG-1 during non-CONTINUOUS trading states; prevents stale BestPriceCache from producing incorrect rejections during auction phases |
| `market.pre-trade.stop-price-sanity` | boolean | false | Enable stop price sanity check |
| `market.pre-trade.short-sell-enforcement` | boolean | false | Enable short sell locate requirement |
| `market.pre-trade.sell-short-exempt-requires-market-maker` | boolean | false | When true, Side=6 (SellShortExempt) orders are only accepted from participants with `is-market-maker=true` in `ParticipantRegistry`. When false (default), any participant may submit Side=6. A startup WARN is emitted when `short-sell-enforcement=true` and this flag is false. |
| `market.pre-trade.ssr-enforcement` | boolean | false | Enable short sale price test (SSR) |
| `market.pre-trade.ssr-no-bid-action` | `REJECT`, `SKIP` | `REJECT` | Behaviour when SSR is enabled and no best bid is available (`BestPriceCache.bestBidPx ≤ 0`): `REJECT` rejects the short sell order; `SKIP` accepts it with a WARN log. Only evaluated when `ssr-enforcement=true`. |
| `market.pre-trade.firm-level-smp` | boolean | false | Enable firm-level wash trade prevention |
| `market.pre-trade.market-phase-enforcement` | boolean | false | Enable market phase / order type restrictions |
| `market.instruments[*].tick` | decimal string | required | Tick size for the instrument, e.g. `"0.01"`; at most 9 decimals |
| `market.instruments[*].lowest-price` | decimal string | (not configured) | Minimum price bound |
| `market.instruments[*].highest-price` | decimal string | (not configured) | Maximum price bound |
| `market.instruments[*].price-band.enabled` | boolean | false | Enable price band check |
| `market.instruments[*].price-band.reference` | `LAST_TRADE`, `BEST_OPPOSITE` | `LAST_TRADE` | Reference price for price band |
| `market.instruments[*].price-band.width-bps` | integer ≥ 1 | required (when enabled) | Price band width in basis points |
| `market.instruments[*].min-qty` | long | (not configured) | Minimum order quantity |
| `market.instruments[*].max-qty` | long | (not configured) | Maximum order quantity |
| `market.instruments[*].lot-size` | long | (not configured) | Lot size for quantity conformance |
| `market.instruments[*].peg-orders.enabled` | boolean | `false` | Accept peg orders for this instrument (P-PEG-1) |
| `market.instruments[*].rfq.tick-size-enforcement` | `ENABLED`, `DISABLED` | `ENABLED` | When `DISABLED`, suppresses Rule P-1 (tick-size conformance) for RFQ quote prices on this instrument. Default `ENABLED` reflects MiFID II RTS 11 tick-size requirements (see Rule RF-5 note) |
| `market.instruments[*].rfq.min-qty` | long | (falls back to `min-qty`) | Minimum quote quantity for RFQ quotes on this instrument (RF-5). Overrides `market.instruments[*].min-qty` for RFQ. Allows venues to require larger minimums in RFQ than in the CLOB. |
| `market.instruments[*].rfq.max-qty` | long | (falls back to `max-qty`) | Maximum quote quantity for RFQ quotes on this instrument (RF-5). Overrides `market.instruments[*].max-qty` for RFQ. |
| `market.instruments[*].rfq.lot-size` | long | (falls back to `lot-size`) | Lot-size for RFQ quote quantity conformance on this instrument (RF-5). Overrides `market.instruments[*].lot-size` for RFQ. |
| `market.pre-trade.position-limit-scope` | `SESSION`, `FIRM` | `SESSION` | Scope for position limit tracking in Rule N-3: `SESSION` keys `PositionStore` by `(sessionId, instrumentId)`; `FIRM` keys by `(firmId, instrumentId)` aggregating across all sessions sharing a `firm-id` |

## The Limits a Participant Meets, and What It Sees (T-0260)

A summary for operators and for callers that generate a venue's configuration (the simulator project asked, F-010 M-6). Every refusal below is an `ExecutionReport (35=8)` with `ExecType=8` (Rejected) and the text in `Text (58)`; none disconnects the session.

| Limit | Scope | Setting | Default | Refusal text | `OrdRejReason` |
|-------|-------|---------|---------|--------------|----------------|
| Resting orders (R-2) | session | `market.pre-trade.max-resting-orders` | 1,000 | `Maximum resting order count exceeded: session` | 3 |
| Resting orders (R-2) | firm | `market.pre-trade.max-firm-resting-orders` | none | `…: firm` | 3 |
| Resting orders (R-2) | venue | `market.pre-trade.max-venue-resting-orders` | `order-state-pool-size` (10,000 in `application.yml`) | `…: venue` | 3 |
| Open exposure (N-2) | session | `market.risk.max-open-exposure` | none | `Open exposure limit exceeded` | 3 |
| Open exposure (N-2F) | firm | `market.risk.max-firm-open-exposure` | none | `Firm open exposure limit exceeded` | 3 |
| Order notional (N-1) | order | `market.risk.max-order-notional` | required: the venue does not start without a positive value | `Order notional exceeds maximum` | 3 |
| Position (N-3) | account and instrument | `market.risk.max-net-long-position`, `-net-short-`, `-gross-` | `max-net-long-position` required (positive), the others none | `Position limit exceeded` | 3 |
| Daily volume (N-4) | account and instrument | `market.risk.max-daily-qty`, `max-daily-notional` | `max-daily-qty` required (positive), `max-daily-notional` none | `Daily volume limit exceeded` | 3 |
| Message rate (R-1, R-1F, OTR) | session, firm | `market.rate-limit.*` | off (`enabled: false`) | `Rate limit exceeded: session message rate` / `…: firm message rate` / `…: order-to-trade ratio …` | 0 |
| Price bounds (P-2) | instrument | `market.instruments[*].lowest-price`, `highest-price` | none | `Price below minimum` / `Price above maximum` | 3 |
| Price band (P-3) | instrument or venue | `market.pre-trade.price-band.*` | off | `Price outside allowed price band` | 3 |
| Matching queue full | venue | `market.transport.inbound-queue-capacity` | 4,096 | `Venue busy - request not processed (queue full)` | 0 |

The risk limits (N-1 to N-4) can be overridden per account, firm and instrument at run time (Feature 039, `LimitResolver`). Three of them have no default (T-0257 found this starting a venue from scratch): the venue refuses to start unless `max-net-long-position`, `max-daily-qty` and `max-order-notional` are positive. A scenario that does not test them sets them high.

**A price band on an instrument that has not traded.** The band's reference is the last trade (`LAST_TRADE`) or the best opposite price (`BEST_OPPOSITE`). With neither, and no reference price persisted from an earlier run, the check is skipped and the order is accepted.

**The `OrdRejReason` column** is what the venue sends: `3` (Exceeds limit) for every limit on an order (T-0260 for the open-order limits, T-0264 for the others), `0` for the rate limits (Rules R-1, R-1F) and for a full matching queue. The [Rule-to-OrdRejReason Mapping](#rule-to-ordrejreason-mapping) has every refusal.

**Sizing for about 100 instruments and 170 sessions** (the simulator's "NASDAQ Mini", measured by its T-0054):

- `max-resting-orders` (per session): above the most one participant rests at once. A maker quoting both sides of 100 instruments rests 200; allow for replaces in flight, e.g. 500.
- `order-state-pool-size` (and with it, by default, the venue limit): at least the most orders resting in the whole venue at once, every session together, plus the stop orders; the measurement used 100,000.
- `transport.inbound-queue-capacity` and `outbound-queue-capacity`: 8,192 kept the matching queue from filling at about 1,500 orders a second; the default 4,096 is enough at lower rates, and 128 (an older test profile's value) was not.
- Three risk limits must be set (above); the rest are off unless set.

## Per-Firm and Per-Dealer Configuration Sources

All `market.participants[<firmId>].*` configuration values can be sourced from either:

**YAML (`market.config.source=YAML`):** The `market.participants` list in the application YAML file. This is suitable for static deployments where firm parameters do not change after startup.

**JDBC (`market.config.source=JDBC`):** The `market_firm_config` database table (see [`framework-patterns.md §6`](../../../tech-design/reference/framework-patterns.md)). This is the recommended source for production deployments: it enables firm onboarding and parameter changes without process restart. On startup, `FirmConfigLoader` reads all rows from `market_firm_config` into an in-memory `LongObjectHashMap<FirmConfig>`; live updates require restart unless the Admin API live-reload mechanism is used (Feature 021).

When `market.config.source=JDBC`, YAML `market.participants` entries are ignored. When `market.config.source=YAML`, the `market_firm_config` table is not read.

| Config key (in `market_firm_config`) | Description |
|--------------------------------------|-------------|
| `max-firm-open-exposure` | Per-firm aggregate open exposure cap (N-2F) |
| `max-orders-per-second` | Per-firm message rate limit (R-1F) |
| `max-order-notional` | Per-firm per-order notional cap (N-1, RF-N-1D) |

## Edge Cases

- Tick-size check on a market order: Skipped; market orders carry no limit price
- Price band check on cold start (LAST_TRADE with no fills yet): Skipped; order is accepted
- Price band check, BEST_OPPOSITE, empty book on the opposite side: Skipped
- Cancel/replace that does not change price or qty: Rejected at the FIX session layer before pre-trade checks (order lifecycle spec, validation rule 4)
- GTD expiry time exactly equal to current server time: Rejected (not strictly in the future)
- Order submitted at exactly `open` time: Accepted; `open` time is inclusive
- Order submitted at exactly `close` time: Rejected; `close` time is exclusive
- Market close fires while a CancelAll is still in-flight for a disconnect: Second CancelAll for the same sessionId is harmless; `OrderManager` no-ops if no orders remain
- GTD order whose expiry is after the market close but before the next open: expired at the close (Rule TIF-2); one due at or after the next open stays in the book overnight
- Resting GTC order at market close: stays in the book (Rule TIF-1); only Day orders are cancelled, by the end-of-day reset
- OrderCancelRequest during a halt: Accepted; participants must be able to cancel during halts
- OrderCancelRequest from a suspended participant: Accepted; suspension blocks new orders, not cancels
- Stop-buy stop price exactly equals last trade price: Rejected by C-1 (`Text="Stop price at or below current market — stop-buy would trigger immediately"`)
- Stop-sell stop price exactly equals last trade price: Rejected by C-1 (`Text="Stop price at or above current market — stop-sell would trigger immediately"`)
- Stop price sanity check when last trade price not yet available: Skipped; order accepted
- Market order with N-1 configured but no price collar: N-1 skipped for that market order
- Market order with collar configured but no reference price at all (no live, no persisted): N-1 skipped; matching-layer collar rejects independently (no reference for collar band)
- P-3 price band: persisted reference available but stale by days: Used as fallback; staleness is operator-accepted; operator should clear the persisted store before startup if unacceptable
- C-1 stop price sanity: persisted reference available but no live reference: Persisted reference used for stop price sanity check
- Cancel/replace that reduces qty: N-2 exposure delta is negative: Check always passes (exposure is being reduced)
- N-4 daily volume resets at market open: participant with fills from prior session: Counters reset to zero at each market open regardless of session continuity
- Firm-level SMP (WT-1) and single-session SMP both triggered: Session-layer SMP in matching engine handles it; WT-1 is a pre-trade check and fires first
- N-2 and N-2F both configured: an order may pass N-2 (per-session cap not exceeded) but fail N-2F (firm aggregate cap exceeded); both checks apply independently
- Session with no firm-id and global max-firm-open-exposure configured: N-2F is skipped for that session; N-2 (per-session) still applies
- Per-firm override of 0 with positive global default: firm is exempt from N-2F; per-session N-2 cap still applies
- FirmRegistry instantiation: FirmRegistry is instantiated if any of `firm-level-smp=true`, `max-firm-open-exposure > 0`, `rate-limit.firm-orders-per-second` is configured, or any per-firm config entry is present; instantiated once and shared between R-1F, N-2F, RF-N-1D, RF-N-3 (dealer check), and WT-1
- Firm rate limit and session rate limit both configured: an order must pass both R-1 (per-session token bucket) and R-1F (per-firm token bucket); failure at R-1 stops processing before R-1F is evaluated
- Per-firm notional cap (RF-N-1D): if `max-order-notional` is not configured globally and no per-firm override is set for the dealer's firm, RF-N-1D is skipped
- RF-N-3 dealer check: if the winning dealer has no `PositionStore` entry (no prior fills on this instrument), effective position is treated as 0; the check proceeds from that baseline
- Short sell on instrument not enrolled in SSR: Rule SS-2 skipped; Rule SS-1 still applies if enforcement is enabled
- Duplicate ClOrdID check across session reconnect: ClOrdID registry resets on `Logon` with `ResetSeqNumFlag=Y`; otherwise persists across reconnects for the session
- Rate limit burst exhausted within one second: Subsequent orders rejected until the next second refill
- Position limit: fill partially fills an order; remaining qty rests: Only filled qty is counted by N-3; resting qty is checked by N-2 (open exposure) not N-3
- QuoteRequest for instrument with no tradingMode configured: Defaults to ORDER; rejected by RF-1 — no existing instruments are affected by enabling the RFQ engine
- NewOrderSingle for RFQ-only instrument: Rejected at step 2 (TM-1) with `OrdRejReason=2, Text="Instrument is RFQ-only"`
- OrderCancelReplaceRequest for RFQ-only instrument: Rejected at step 2 (TM-1)
- OrderCancelRequest for RFQ-only instrument: Accepted (cancel is exempt from TM-1)
- BOTH-role participant sends QuoteRequest and NewOrderSingle for same instrument in BOTH mode: Both accepted; they travel different paths (RFQ engine vs. matching engine) with no shared state
- Quote arrives after RFQ window closes but before session layer receives the close event: Session layer's ActiveRfqSet still contains the rfqId; quote passes RF-6 and is forwarded; RFQ engine rejects it with QUOTE_REJECTED event; session layer removes rfqId on close notification

## Known Limitations (v1)

The following pre-trade checks are applied only at **order submission time**. They are not re-applied when a stop order triggers and converts to a market or limit order, because the triggered order bypasses the session layer entirely — `StopList.checkTriggers()` submits a synthetic `MatchingCommand` directly to `ClobMatchingEngine.submit()` on the matching thread.

| Check | Gap | Operational risk |
|-------|-----|-----------------|
| **N-3 (Position Limit)** | Position may change due to fills between stop submission and trigger. A triggered buy stop may push a session beyond its net long limit; a triggered sell stop may push below its net short limit. | Medium-High. Operators who require real-time position enforcement should integrate an external risk system or enable the matching-layer trigger-time notional guard (see Feature 007, `market.matching.stop-trigger-max-notional`). **Mitigation:** Feature 007's `stop-trigger-max-notional` config key provides a coarse matching-layer guard that can limit notional from runaway stop-markets. See Feature 007 requirements.md Trigger-Time Notional Guard. |
| **N-4 (Daily Volume / Notional)** | Daily fills between submission and trigger may have consumed most of the session's daily budget. The triggered order is not counted against daily totals until after execution. | Medium. Worst case: one stop order exceeds the daily notional budget on a day already near-limit. The post-execution N-4 counter update will reflect the overshoot. |
| **SS-2 (Short Sale Price Test)** | SSR status may have changed between stop-sell-short submission and trigger. A triggered stop-sell-short executes without the uptick check even if SSR is active at trigger time. | Documented as accepted v1 limitation (see Feature 007 design). This matches CME and NYSE Arca behavior for stop orders. |
| **A-1 (Participant Suspension)** | A participant suspended after placing a stop still has their stop trigger. The suspension check is applied only at submission. | Low. Suspended participants cannot generate fills that would trigger stops on other instruments. A stop on the same instrument could still trigger from another participant's fill. Operators requiring immediate suppression should cancel all resting orders at suspension time via admin API. |
| **N-1 (Notional Cap)** | The per-order notional cap is not enforced at trigger time. For stop-market orders, the fill price is unknown at submission, making a meaningful notional check impossible without a reference price. | Low-Medium for configured N-1 + collar deployments (collar bounds the fill price, indirectly bounding notional). High for deployments with N-1 configured but no collar. The optional `market.matching.stop-trigger-max-notional` guard in Feature 007 provides a coarse matching-layer alternative. |
| **SS-1 (Short Sell Locate)** | A stop-sell-short is validated for locate at submission time. If the locate is revoked after the stop is placed but before it triggers, the triggered order executes without a valid locate — a potential Reg SHO delivery failure. The locate status is not re-checked at trigger time. | High for operators subject to Reg SHO. **Mitigation:** Operators must cancel all resting stop-sell-short orders for a participant when their locate is revoked. This can be done via the admin API `CancelAllOrders` command filtered by `Side=SellShort`. |
| **WT-1 (Firm-Level Wash Trade)** | WT-1 checks for resting same-firm orders at the time a new order is submitted. A resting stop order is placed before the wash-trade partner order exists; by the time the stop triggers, the partner order may now be resting on the book. The triggered synthetic `MatchingCommand` bypasses WT-1 entirely. | Medium. A triggered stop could execute against a same-firm order entered after the stop was placed, forming an undetected wash trade. **Mitigation:** Configure `market.matching.self-match-prevention-key=FIRM` in the matching layer to apply SMP at match time using the `account` field populated with the firm identifier. This provides a matching-layer guard that fires even for triggered stop orders. |

These gaps apply only to triggered stop orders. The full pre-trade pipeline runs on all session-originated order submissions (NewOrderSingle, OrderCancelReplaceRequest, QuoteRequest, QuoteResponse).

## Rule-to-OrdRejReason Mapping

The following table maps each pre-trade rule to the specific `OrdRejReason` code and `Text` value used on rejection. This is the normative reference for FIX response generation.

| Rule | Description | OrdRejReason | Text |
|------|-------------|-------------|------|
| P-0 | Price or quantity the venue cannot hold exactly | 0; 3 | "<Field> <value> has more decimals than the venue's 9"; "<Field> <value> is not a whole number"; too large to hold (3): "<Field> <value> is too large for the venue to hold" |
| RF-P | RFQ price fails the tick, sign or limit check | 0; 3 | "BidPx not a multiple of tick size", "BidPx must not be negative"; (3) "BidPx below minimum", "BidPx above maximum" (likewise `OfferPx`) |
| P-1 | Tick-size non-conformance | 0 | "Price not a multiple of tick size" (a peg's limit price: "Peg limit price not a multiple of tick size") |
| P-2 (below min) | Price below minimum | 3 | "Price below minimum" (a peg's limit price: "Peg limit price below minimum") |
| P-2 (above max) | Price above maximum | 3 | "Price above maximum" (a peg's limit price: "Peg limit price above maximum") |
| P-3 | Price outside permitted band | 3 | "Price outside allowed price band" |
| P-4 | Negative price; no price on an order type that needs one | 0; 11 | "Price must not be negative"; a price of zero or none on a priced order type: "Price required for this order type" (`MISSING_REQUIRED_PRICE`) |
| P-AGG-1 | Price too aggressive | — | **Not enforced**: the venue makes no aggressiveness check |
| Q-1 | Quantity below minimum | 3 | "Quantity below minimum" (also `OrderQty=0`) |
| Q-2 | Quantity above maximum | 3 | "Quantity above maximum" |
| Q-3 | Lot-size non-conformance | 0 | "Quantity not a multiple of lot size" |
| Q-4 | MinQty exceeds order quantity | 0 | "MinQty exceeds order quantity" |
| Q-5 | DisplayQty exceeds order quantity | — | **Not enforced**: a `DisplayQty` above `OrderQty` is accepted. The check made is the instrument's minimum, `OrdRejReason=0`, "DisplayQty below minimum" |
| N-1 | Order notional exceeds cap | 3 | "Order notional exceeds maximum" |
| N-2 | Open exposure limit exceeded (per-session) | 3 | "Open exposure limit exceeded" |
| N-2F | Firm open exposure limit exceeded | 3 | "Firm open exposure limit exceeded" |
| N-3 | Position limit exceeded | 3 | "Position limit exceeded" |
| N-4 | Daily volume limit exceeded | 3 | "Daily volume limit exceeded" |
| R-1 / R-1F | Rate limit exceeded (per-session or per-firm) | 0 | "Rate limit exceeded: session message rate" / "Rate limit exceeded: firm message rate" / "Rate limit exceeded: order-to-trade ratio <ratio>" — always `OrdRejReason=0`, never `BusinessMessageReject (35=j)`, because the message is structurally valid and warrants a proper `ExecutionReport` rejection |
| R-2 | Maximum resting orders limit reached (session, firm or venue) | 3 | "Maximum resting order count exceeded: session" / "…: firm" / "…: venue" |
| TM-1 (unknown symbol) | Unknown symbol | 1 | "Unknown symbol: <symbol>" (an instrument the validator does not find: "Unknown instrument") |
| TM-1 (wrong mode) | Instrument does not take orders (RFQ-only) | 4 | "Instrument does not allow order entry in current trading mode" (cause `WRONG_TRADING_PHASE`: `8` under the NYSE- and Nasdaq-style presets) |
| I-1 (HALTED/SUSPENDED/CLOSED) | Instrument halted, suspended, or closed | 4 | "Instrument not available for trading: <state>"; halted or suspended in reference data: "Instrument halted" / "Instrument suspended" (cause `WRONG_TRADING_PHASE`, as TM-1) |
| I-1 (auction uncrossing) | New order while the book uncrosses | none | Refused by the matching engine (F-035 Rule FRZ-1): `ExecType=8` with neither `OrdRejReason` nor `Text` |
| A-1 | Firm suspended, or kill switch active | 2 | "Firm suspended" / "Kill switch active: order entry blocked" (cause `KILL_SWITCH_ACTIVE`) |
| A-2 | Participant not authorized for the instrument | 0 | "Participant not authorized for instrument" |
| D-1 | Duplicate ClOrdID | 6 | "Duplicate ClOrdID: <ClOrdID>" |
| C-1 | Stop price invalid (sanity check) | — | **Not enforced**: no stop-price check is made; a stop order whose stop price is already reached is accepted |
| SS-2 | Short sale price test | — | **Not enforced**: the venue has no short-sale price test |
| Rule 12 (Feature 001, price-level cap) | Price level limit reached — order rejected | 99 | "Price level limit reached for this instrument" — **note:** this fires in the matching layer, not pre-trade; the `OrdRejReason` and `Text` originate from the matching layer's rejection event |

The codes are those of the default (`FIX_SPEC`) reject-code preset; the NYSE-, Nasdaq- and CME-style presets and `market.session.reject-codes.overrides` change some of them by cause (ADR 021). A limit refusal (`EXCEEDS_LIMIT`) is `3` under every preset.

**Checked against the venue (T-0264).** Every row above is what the venue sends. Where the table and the venue differed, the venue's code was kept except for the limits, and the table's text corrected: the limits (P-2, P-3, Q-1, Q-2, N-1, N-3, N-4) now go out with `3`, as the table gave (they went out with `0`). The other corrections are the table's: P-3, P-4, Q-4, R-1, TM-1, D-1 and Rule 12 texts; TM-1 (wrong mode) and I-1 sent with `4` (the phase cause), not `0` and `2`; A-1 sent with `2`, not `0`; A-2 added. P-AGG-1, Q-5, C-1 and SS-2 are described in this feature but not enforced, and a new order refused while the book uncrosses carries no reason.

## OrdRejReason Reference

The [Rule-to-OrdRejReason Mapping](#rule-to-ordrejreason-mapping) above is the one reference for the `OrdRejReason` (tag 103) and `Text` (tag 58) of an order's refusal. All rejections produce `ExecType=Rejected, OrdStatus=Rejected` via `ExecutionReport (35=8)`.

T-0264 removed a second table here that disagreed with it on most rows. Its RFQ rows (RF-N-1D, RF-N-3, RF-N-4: dealer notional, position and daily volume) described checks the venue never made as written; T-0308 checks both sides of an RFQ trade instead (Feature 011 Rule RK: OrdRejReason 3 for a limit, 2 for a kill switch or suspension at acceptance, api-contracts "RFQ over FIX 4.4", Refusals); a `QuoteRequest` refused by the checks it does make (RF-1 and the instrument, firm and kill-switch checks) is answered with code `0`.

**Note:** `OrdRejReason=0` (Broker / Exchange option) is the catch-all code for rejections that do not map to a more specific FIX 4.4 standard value. Rate-limit rejections always use `OrdRejReason=0` (never `BusinessMessageReject`) so the client OMS receives a properly structured `ExecutionReport` with the rejection recorded.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [001 — CLOB Matching Engine](../001-clob-matching-engine/) | Pre-trade checks gate orders before they reach the matching engine |
| [002 — Order Lifecycle](../002-order-lifecycle/) | Pre-trade rejection produces ExecType=Rejected reports |
| [005 — FIX Session](../005-fix-session/) | PreTradeValidator runs in the session layer's FIXTranslator pipeline |
| [007 — Stop Order Trigger](../007-stop-order-trigger/) | Stop price sanity (C-1) validates stop orders before submission |
| [008 — Cancel-on-Disconnect](../008-cancel-on-disconnect/) | Market close reuses the CancelAll mechanism |
| [011 — RFQ Engine](../011-rfq-engine/) | RF-1..RF-6 validate RFQ messages |
| [035 — Auction TIFs and Order Types](../035-auction-tifs-and-order-types/) | Defines `OrderType.requiresParticipantPrice()`, the applicability gate consumed by Rules P-1, P-2, and P-3 to determine whether a participant-supplied limit price exists to validate |

## Change Log

| Date | Change | Driver |
|------|--------|--------|
| 2026-05-04 | Rewrote applicability of P-1, P-2, P-3 to use `OrderType.requiresParticipantPrice()` rather than enumerated order-type lists; added F-035 to Dependencies. | T-0025 (F-035 design review T1-3b) |
| 2026-10-11 | Rules T-4 and TIF-2: GTD expiry as implemented. The expiry comes from `ExpireTime` or `ExpireDate` (it used to be one day after entry whatever the order said, and an order with no date was accepted with no expiry); the monitor runs, orders are registered with it, and the expiry is reported as `ExecType=C`. Before, no GTD order ever expired. Market-close cancellation of a GTD order with a later expiry is marked not implemented. Unit: `GtdExpiryTimeTest`, `GtdExpiryMonitorTest`. System: `GtdExpirySystemTest`, `PersistenceRestartSystemTest.aGoodTillDateOrder_stillExpires_afterARestart` | T-0230 |
| 2026-10-11 | Rule TIF-2: the market close. A GTD order due before the instrument's next open expires when the instrument closes (and in the end-of-day reset); later-dated GTD orders stay overnight. The "not implemented" marker is removed. Rule TIF-1 corrected: only Day orders are cancelled at the end of the day, GTC orders carry over. Rule T-4: `max-gtd-days` implemented (`OrdRejReason=11`, counted in the venue zone, applies to `ExpireTime` too and to replacements). AC-PT-24 reworded. Unit: `GtdExpiryMonitorTest`, `PreTradeValidatorTimeTest`, `ArtioFixTranslatorNewOrderTest`, `ArtioOutboundEventPollerGtdExpiryTest`, `TradingSchedulerTest`. System: `GtdExpirySystemTest.atTheClose_…`, `PersistenceRestartSystemTest.aGoodTillDateOrder_furtherAheadThanMaxGtdDays_isRejected` | T-0236 |
| 2026-10-12 | Rule TIF-2: "the next open" is taken from the trading calendar (next trading day, special open included). It was the next day's open time, weekends included. Unit: `TradingSchedulerCalendarTest`. System: `TradingCalendarSystemTest.anOrderGoodTillADayThatDoesNotTrade_…` | T-0240 |
| 2026-10-12 | Rule TIF-2: the close expiry is done by the session layer on the instrument's `PHASE_CHANGE` to `CLOSED`, and caught up at recovery. It was a call from the trading scheduler, which did nothing where the scheduler runs in another process. Unit: `GtdExpiryMonitorTest`, `ArtioOutboundEventPollerGtdExpiryTest`, `SessionContextRecoveryHookTest`. System: `TopologyBMultiProcessSystemTest.aGoodTillDateOrder_expiresAtTheClose_…`, `PersistenceRestartSystemTest.aVenueRestartedAfterTheClose_…` | T-0242 |
| 2026-10-12 | Rule TIF-1: Day orders are now in fact cancelled at the end of the trading day (the end-of-day run has triggers, Feature 029 Rule EOD-1a). System: `EndOfDayTriggerSystemTest` | T-0238 |
| 2026-10-14 | T-0260: Rule R-2's count is kept per session, per firm and for the venue (`max-resting-orders`, new `max-firm-resting-orders` and `max-venue-resting-orders`), each refusal naming its layer, `OrdRejReason=3`. Before, one count served the whole venue, only when an exposure limit was set, and was reported as an exposure refusal. Rule N-2's open exposure is counted per session (it was venue-wide). Limit refusals (R-2, N-2, N-2F) carry `OrdRejReason=3` (were 0). The mapping table's texts for N-2 and N-2F corrected to what the venue sends. |
| 2026-10-16 | Rule TIF-2: an instrument held halted or suspended at its post-close end has its good-till-date orders due before its next open expired then, as at a close; before, they waited for their own expiry time. Unit: `ArtioOutboundEventPollerGtdExpiryTest.anInstrumentHeldHaltedAtTheEndOfItsDay_…`. System: `HaltAcrossTheScheduleSystemTest` | T-0250 |
| 2026-10-14 | T-0264: the limit refusals P-2 (and a peg's limit price), P-3, Q-1, Q-2, N-1, N-3 and N-4 carry `OrdRejReason=3` (were 0), under every reject-code preset. The Rule-to-OrdRejReason Mapping checked row by row against the venue: texts and codes corrected to what is sent, N-3, N-4 and A-2 added, P-AGG-1, Q-5, C-1 and SS-2 marked not enforced, the uncrossing refusal's missing reason noted. The second, contradictory reference table removed. Unit: `ValidationCauseTest`, `PresetRejectCodeMapperTest`. System: `RestingOrderLimitsSystemTest.aPriceBoundAndAPositionLimit_areRefusedAsExceedingALimit`, `PreTradeCheckSystemTest` | T-0264 |
