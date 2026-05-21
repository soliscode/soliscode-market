# Feature 016 — Market Phases and Auctions: Requirements

> See [design.md](design.md) for summary, scope, and derivation notes.
> See [../../system/constitution.md](../../system/constitution.md) §6 for related system-level success criteria.

---

## Trading State Machine

Every instrument follows a configurable daily lifecycle governed by `TradingScheduler` and `InstrumentStateStore`. The full state set is:

| State | Meaning |
|-------|---------|
| `CLOSED` | Market closed; all new orders rejected |
| `PRE_OPEN` | Pre-open period; limit orders accepted and rest in book; no matching occurs |
| `OPENING_AUCTION` | Opening auction uncrossing in progress; book is frozen; no new orders accepted |
| `CONTINUOUS` | Normal continuous trading; all order types accepted |
| `INTRADAY_AUCTION` | Intraday auction in progress (collection phase accepts limit orders; uncrossing phase freezes book) |
| `PRE_CLOSE` | Pre-close period; limit orders accepted and rest in book; no matching occurs |
| `CLOSING_AUCTION` | Closing auction uncrossing in progress; book is frozen; no new orders accepted |
| `POST_CLOSE` | Post-close period; behaviour depends on configured mode (see Rule PC-1) |
| `HALTED` | Trading halted; all new orders and cancel/replace rejected |
| `SUSPENDED` | Instrument suspended; all new orders and cancel/replace rejected |

`OrderCancelRequest` is accepted in **all** states, including `HALTED`, `SUSPENDED`, and `CLOSED`.

### State Transitions

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> PRE_OPEN : scheduled open
    PRE_OPEN --> OPENING_AUCTION : scheduled (if auction-open enabled)
    PRE_OPEN --> CONTINUOUS : scheduled (if auction-open disabled)
    OPENING_AUCTION --> CONTINUOUS : uncross complete
    CONTINUOUS --> INTRADAY_AUCTION : circuit breaker / scheduled / operator
    INTRADAY_AUCTION --> CONTINUOUS : uncross complete
    CONTINUOUS --> PRE_CLOSE : scheduled pre-close
    PRE_CLOSE --> CLOSING_AUCTION : scheduled
    CLOSING_AUCTION --> POST_CLOSE : uncross complete
    POST_CLOSE --> CLOSED : scheduled / operator

    CONTINUOUS --> HALTED : operator / circuit breaker
    PRE_OPEN --> HALTED : operator
    PRE_CLOSE --> HALTED : operator
    INTRADAY_AUCTION --> HALTED : operator
    HALTED --> CONTINUOUS : operator (resume to continuous)
    HALTED --> INTRADAY_AUCTION : operator (resume via auction)
```

`SUSPENDED` may be entered from any non-`CLOSED` state via operator command. Resuming from `SUSPENDED` returns to `HALTED` (operator must then explicitly resume to `CONTINUOUS` or `INTRADAY_AUCTION`).

---

## Phase Rules

### Rule PH-1 — PRE_OPEN

PRE_OPEN is entered at the configured `market.schedule.pre-open-time`. During PRE_OPEN:

- **Limit orders** are accepted and rest in the book. No matching occurs — orders accumulate for the opening auction or the start of continuous trading.
- **Market orders, IOC, FOK, and stop orders** are rejected with `OrdRejReason=2`, `Text="Order type not permitted in current market phase"`.
- **Cancel/replace** of resting limit orders is permitted.
- **Cancels** are always permitted.

### Rule PH-2 — OPENING_AUCTION (Optional)

If `market.schedule.auction-open` is `true` (default: `false`), PRE_OPEN transitions to OPENING_AUCTION at the configured `market.schedule.open-time`. If `auction-open` is `false`, PRE_OPEN transitions directly to CONTINUOUS.

During OPENING_AUCTION:

1. **Collection is complete** — the book was populated during PRE_OPEN.
2. **The book is frozen** — no new orders, cancels, or cancel/replace requests are accepted. All are rejected with `OrdRejReason=2`, `Text="Instrument in auction uncrossing"`.
3. The `AuctionStrategy` is invoked to compute the uncrossing price and fill set.
4. Fill events are produced for all matched orders.
5. Unmatched orders remain in the book.
6. The instrument transitions to CONTINUOUS.
7. The auction price is published as a trade print to the market data feed and updates `LastTradePriceCache` (CLOB venue slot).
8. Stop orders whose trigger price is crossed by the auction price are triggered and enter the book in CONTINUOUS mode.

### Rule PH-3 — CONTINUOUS

Standard continuous trading as defined by [Feature 001](../001-clob-matching-engine/requirements.md). All order types accepted. Price-time priority matching occurs on each `submit()` call.

### Rule PH-4 — INTRADAY_AUCTION

An intraday auction may be triggered by any of three sources:

| Trigger | Source | Configurable? |
|---------|--------|---------------|
| **Volatility circuit breaker** | `CircuitBreakerMonitor` detects price movement beyond configured band | Yes: `market.circuit-breaker.enabled`, `market.circuit-breaker.threshold-bps` |
| **Scheduled time** | `TradingScheduler` fires at a configured time | Yes: `market.schedule.intraday-auction-times[]` |
| **Operator command** | Administrative action via operator API | Always available |

**Per-instrument daily cap:** Configurable via `market.instruments[*].max-intraday-auctions` (default: unlimited; `0` = unlimited). Once the cap is reached, further circuit breaker triggers cause a `HALTED` state instead. Scheduled and operator triggers are also blocked once the cap is reached.

An intraday auction proceeds in two sub-phases:

**Collection phase:**
- Limit orders are accepted and rest in the book. No matching occurs.
- Market orders, IOC, FOK, and stop orders are rejected.
- Cancel and cancel/replace of resting limit orders are permitted.
- Duration is configurable: `market.auction.intraday-collection-seconds` (default: 300).

**Uncrossing phase:**
- The book is frozen — no new orders, cancels, or modifications accepted.
- The `AuctionStrategy` is invoked.
- Fill events are produced; unmatched orders remain.
- The instrument transitions directly to CONTINUOUS.
- The auction price updates `LastTradePriceCache` and triggers eligible stop orders.

### Rule PH-5 — PRE_CLOSE

PRE_CLOSE is entered at the configured `market.schedule.pre-close-time`. Behaviour is identical to PRE_OPEN:

- Limit orders accepted and rest in book; no matching.
- Market orders, IOC, FOK, and stop orders rejected.
- Cancel and cancel/replace of resting limits permitted.
- Cancels always permitted.

### Rule PH-6 — CLOSING_AUCTION

At the configured `market.schedule.close-time`, PRE_CLOSE transitions to CLOSING_AUCTION. The uncrossing follows the same procedure as OPENING_AUCTION (Rule PH-2, steps 2–8), with one difference:

- The auction price is recorded as the **official closing price** for the instrument. This price is used as the reference for POST_CLOSE `TRADE_AT_LAST` mode and is published to market data as `MDEntryType=5` (ClosingPrice).

### Rule PH-7 — POST_CLOSE (Configurable)

Configured by `market.schedule.post-close-mode`.

| Mode | Behaviour |
|------|-----------|
| `TRADE_AT_LAST` (default) | Limit orders are accepted but only at exactly the closing auction price. Orders at any other price are rejected with `OrdRejReason=2`, `Text="POST_CLOSE: only closing price accepted"`. Matching occurs immediately — incoming orders match against resting orders at the closing price. Unfilled orders at the end of the POST_CLOSE window are cancelled. Market orders, IOC, FOK, and stop orders are rejected. |
| `NO_ENTRY` | No new orders accepted. Functionally identical to CLOSED except the state name signals a brief wind-down period. |

POST_CLOSE window duration: `market.schedule.post-close-seconds` (default: 600 — 10 minutes).

At the end of the POST_CLOSE window:
1. All resting orders in the book are cancelled (if `TRADE_AT_LAST` mode).
2. The instrument transitions to CLOSED.
3. `TradingScheduler` sends `CancelAll` for all sessions (existing market-close behaviour from Feature 004).

### Rule PH-8 — HALTED

All new orders and cancel/replace rejected. Cancels accepted. Resting orders (in both the order book and the stop list) are **retained** during a halt — they are not cancelled. When trading resumes, retained orders participate normally in the resumed state (CONTINUOUS or INTRADAY_AUCTION collection). Participants who wish to withdraw their orders during a halt must cancel them explicitly.

**Resume paths:**
- `HALTED → CONTINUOUS` — operator resumes directly to continuous trading.
- `HALTED → INTRADAY_AUCTION` — operator resumes via an intraday auction (used after news halts to re-establish a fair price via auction).

### Rule PH-9 — SUSPENDED

No change from existing behaviour. All new orders and cancel/replace rejected. Cancels accepted.

Resume from SUSPENDED always transitions to HALTED. The operator must then explicitly resume to CONTINUOUS or INTRADAY_AUCTION.

---

## Auction Strategy

### Rule AU-1 — Pluggable Auction Strategy

The uncrossing algorithm is provided by a pluggable `AuctionStrategy` interface. The same strategy is used for OPENING_AUCTION, INTRADAY_AUCTION, and CLOSING_AUCTION.

Configured by `market.auction.strategy` (global) with optional per-instrument override via `market.instruments[*].auction-strategy`.

### Rule AU-2 — MAX_VOLUME Strategy (Default)

The default `AuctionStrategy` implementation selects the price that **maximizes executable volume**. Tie-breaking rules when multiple prices yield the same maximum volume:

1. **Minimum surplus:** the price that minimizes the unmatched quantity (absolute difference between total buy and sell volume at that price).
2. **Reference price proximity:** the price closest to the reference price (last trade price, or previous close if no trade today).
3. **If still tied:** the higher price is selected (buy-side bias; convention varies by venue).

### Rule AU-3 — MAX_VOLUME_MIDPOINT Strategy

An alternative strategy that selects the price maximizing executable volume, with ties broken by the **midpoint** of the range of prices that yield maximum volume. No reference price needed for tie-breaking.

### Rule AU-4 — Auction Fill Rules

- Fill price is the **single auction price** for all fills in the uncross. Every fill in the auction occurs at the same price.
- Fill events follow the same per-resting-order granularity as continuous matching (Feature 001, Rule 7): one fill event per resting order consumed.
- Orders on the same side at the same price are filled in FIFO order (price-time priority; time = book entry timestamp).
- Limit orders whose price does not cross the auction price remain in the book after uncrossing.

### Rule AU-5 — No Auction Price

If the auction finds no crossing orders (no executable volume), no fills are produced and no auction price is published. The instrument transitions to the next state with the book unchanged. For CLOSING_AUCTION, the previous last trade price (or prior close) is used as the closing price.

---

## Circuit Breaker

### Rule CB-1 — Volatility Circuit Breaker (Configurable)

If `market.circuit-breaker.enabled` is `true`:

- `CircuitBreakerMonitor` checks each fill price against a reference band.
- **Reference:** configurable per `market.circuit-breaker.reference`: `LAST_AUCTION` (most recent auction price or opening price) or `LAST_TRADE` (most recent fill price, updated with a configurable cooldown).
- **Band:** `market.circuit-breaker.threshold-bps` (integer basis points; e.g. `500` = ±5%).
- If a fill price falls outside the band, the instrument transitions to `INTRADAY_AUCTION` immediately after the current `submit()` call completes. Any remaining incoming order quantity is cancelled before the transition.
- The circuit breaker is subject to the per-instrument daily auction cap (Rule PH-4).

### Rule CB-2 — Circuit Breaker Cooldown

After an intraday auction uncross completes and the instrument returns to CONTINUOUS, a configurable cooldown period applies: `market.circuit-breaker.cooldown-seconds` (default: 60). During the cooldown, the circuit breaker does not trigger. This prevents rapid re-triggering on volatile instruments.

---

## Configuration

| Config key | Values | Default |
|------------|--------|---------|
| `market.schedule.pre-open-time` | HH:mm (local) | `09:00` |
| `market.schedule.open-time` | HH:mm (local) | `09:30` |
| `market.schedule.auction-open` | `true`, `false` | `false` |
| `market.schedule.intraday-auction-times[]` | list of HH:mm (local) | empty |
| `market.schedule.pre-close-time` | HH:mm (local) | `15:50` |
| `market.schedule.close-time` | HH:mm (local) | `16:00` |
| `market.schedule.post-close-mode` | `TRADE_AT_LAST`, `NO_ENTRY` | `TRADE_AT_LAST` |
| `market.schedule.post-close-seconds` | integer ≥ 0 | `600` |
| `market.auction.strategy` | `MAX_VOLUME`, `MAX_VOLUME_MIDPOINT` | `MAX_VOLUME` |
| `market.auction.intraday-collection-seconds` | integer ≥ 1 | `300` |
| `market.circuit-breaker.enabled` | `true`, `false` | `false` |
| `market.circuit-breaker.reference` | `LAST_AUCTION`, `LAST_TRADE` | `LAST_AUCTION` |
| `market.circuit-breaker.threshold-bps` | integer ≥ 1 | required if enabled |
| `market.circuit-breaker.cooldown-seconds` | integer ≥ 0 | `60` |
| `market.instruments[*].auction-strategy` | `MAX_VOLUME`, `MAX_VOLUME_MIDPOINT` | global default |
| `market.instruments[*].max-intraday-auctions` | integer ≥ 0 (0 = unlimited) | `0` |

---

## Order Type Compatibility by Market Phase

When `market.pre-trade.market-phase-enforcement` is enabled (see [Feature 004](../004-pre-trade-checks/requirements.md), Rule I-2):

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

---

## Edge Cases

| Case | Applicable Rule | Resolution |
|------|----------------|------------|
| Circuit breaker triggers during a multi-level sweep | CB-1 | Current `submit()` completes; remaining incoming quantity is cancelled; instrument transitions to INTRADAY_AUCTION after the call returns |
| Circuit breaker triggers but daily cap reached | PH-4, CB-1 | Instrument transitions to HALTED instead of INTRADAY_AUCTION |
| Intraday auction collection timer expires with no orders | AU-5 | No fills; no auction price; instrument returns to CONTINUOUS with book unchanged |
| POST_CLOSE TRADE_AT_LAST: order at closing price arrives but no resting orders exist | PH-7 | Order rests in book at closing price; may fill against subsequent arrivals |
| POST_CLOSE TRADE_AT_LAST: order at non-closing price | PH-7 | Rejected immediately |
| HALTED → INTRADAY_AUCTION: orders already in book from before halt | PH-8, PH-4 | Orders remain in book and participate in the intraday auction collection/uncross normally |
| Opening auction with no crossing orders | AU-5 | No fills; instrument proceeds to CONTINUOUS; no opening price published; previous close serves as reference |
| Cancel during OPENING_AUCTION or CLOSING_AUCTION uncrossing | PH-2, PH-6 | Rejected; book is frozen during uncrossing |
| Stop order trigger price crossed by auction price | PH-2, PH-4 | Stop orders are triggered after the uncross; triggered orders enter the book in CONTINUOUS mode and participate in normal matching |
| GTC order submitted during PRE_OPEN survives to CONTINUOUS | PH-1 | Order rests during PRE_OPEN; participates in opening auction (if enabled) or becomes immediately matchable at CONTINUOUS start |
| POST_CLOSE window expires with resting orders | PH-7 | All resting orders cancelled; instrument transitions to CLOSED |
| Operator resumes from HALTED to INTRADAY_AUCTION when daily cap already reached | PH-4, PH-8 | Allowed — operator-triggered auctions bypass the daily cap. The cap only constrains circuit-breaker-triggered auctions |

---

## Acceptance Criteria

| ID | Test Description | Type |
|----|-----------------|------|
| AC-MP-01 | PRE_OPEN: limit order accepted and rests in book; no matching occurs | Unit |
| AC-MP-02 | PRE_OPEN: market order rejected with OrdRejReason=2 | Unit |
| AC-MP-03 | PRE_OPEN: IOC, FOK, and stop orders rejected | Unit |
| AC-MP-04 | PRE_OPEN: cancel and cancel/replace of resting limit orders accepted | Unit |
| AC-MP-05 | OPENING_AUCTION enabled: PRE_OPEN transitions to OPENING_AUCTION at open-time; auction uncrosses and transitions to CONTINUOUS | Integration |
| AC-MP-06 | OPENING_AUCTION disabled: PRE_OPEN transitions directly to CONTINUOUS at open-time | Integration |
| AC-MP-07 | OPENING_AUCTION: book frozen — new orders, cancels, and cancel/replace all rejected | Unit |
| AC-MP-08 | OPENING_AUCTION: MAX_VOLUME strategy selects price maximizing executable volume | Unit |
| AC-MP-09 | OPENING_AUCTION: tie-breaking by minimum surplus, then reference price proximity | Unit |
| AC-MP-10 | OPENING_AUCTION: all fills at single auction price; one fill event per resting order | Unit |
| AC-MP-11 | OPENING_AUCTION: unmatched orders remain in book after uncross | Unit |
| AC-MP-12 | OPENING_AUCTION: auction price published to market data and updates LastTradePriceCache | Integration |
| AC-MP-13 | OPENING_AUCTION: stop orders triggered by auction price fire after uncross in CONTINUOUS | Integration |
| AC-MP-14 | OPENING_AUCTION: no crossing orders → no fills; instrument proceeds to CONTINUOUS | Unit |
| AC-MP-15 | INTRADAY_AUCTION triggered by circuit breaker: instrument transitions from CONTINUOUS | Integration |
| AC-MP-16 | INTRADAY_AUCTION triggered by scheduled time | Integration |
| AC-MP-17 | INTRADAY_AUCTION triggered by operator command | Integration |
| AC-MP-18 | INTRADAY_AUCTION collection phase: limit orders accepted; market/IOC/FOK/stop rejected | Unit |
| AC-MP-19 | INTRADAY_AUCTION collection phase: cancel and cancel/replace accepted | Unit |
| AC-MP-20 | INTRADAY_AUCTION: collection timer expires → uncross → CONTINUOUS | Integration |
| AC-MP-21 | INTRADAY_AUCTION: daily cap reached → circuit breaker triggers HALTED instead | Integration |
| AC-MP-22 | INTRADAY_AUCTION: operator-triggered auction bypasses daily cap | Unit |
| AC-MP-23 | PRE_CLOSE: limit orders accepted; market/IOC/FOK/stop rejected | Unit |
| AC-MP-24 | PRE_CLOSE → CLOSING_AUCTION at close-time | Integration |
| AC-MP-25 | CLOSING_AUCTION: uncross produces fills at single price; records official closing price | Unit |
| AC-MP-26 | CLOSING_AUCTION: closing price published as MDEntryType=5 | Integration |
| AC-MP-27 | POST_CLOSE TRADE_AT_LAST: limit order at closing price accepted and matches | Unit |
| AC-MP-28 | POST_CLOSE TRADE_AT_LAST: limit order at non-closing price rejected | Unit |
| AC-MP-29 | POST_CLOSE TRADE_AT_LAST: market/IOC/FOK/stop orders rejected | Unit |
| AC-MP-30 | POST_CLOSE TRADE_AT_LAST: window expiry cancels all resting orders and transitions to CLOSED | Integration |
| AC-MP-31 | POST_CLOSE NO_ENTRY: no new orders accepted | Unit |
| AC-MP-32 | POST_CLOSE NO_ENTRY: cancel of resting orders accepted | Unit |
| AC-MP-33 | HALTED → CONTINUOUS resume: orders accepted again | Integration |
| AC-MP-34 | HALTED → INTRADAY_AUCTION resume: collection phase begins; orders from before halt participate | Integration |
| AC-MP-35 | SUSPENDED → HALTED → CONTINUOUS resume path | Integration |
| AC-MP-36 | Circuit breaker during multi-level sweep: submit() completes; remainder cancelled; transition to INTRADAY_AUCTION | Integration |
| AC-MP-37 | Circuit breaker cooldown: no re-trigger during cooldown period | Unit |
| AC-MP-38 | MAX_VOLUME_MIDPOINT strategy: ties broken by midpoint of price range | Unit |
| AC-MP-39 | Full daily lifecycle: CLOSED → PRE_OPEN → OPENING_AUCTION → CONTINUOUS → PRE_CLOSE → CLOSING_AUCTION → POST_CLOSE → CLOSED | Integration |
| AC-MP-40 | Per-instrument auction strategy override: instrument uses MAX_VOLUME_MIDPOINT while global is MAX_VOLUME | Unit |
| AC-MP-41 | Cancel/replace rejected during OPENING_AUCTION and CLOSING_AUCTION uncrossing | Unit |
| AC-MP-42 | Cancel/replace rejected during POST_CLOSE TRADE_AT_LAST mode | Unit |
