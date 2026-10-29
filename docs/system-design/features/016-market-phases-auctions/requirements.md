# Feature 016 — Market Phases and Auctions: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §6 for related system-level success criteria.

---

## Rules

### Rule PH-1 — Trading State Machine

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
| `POST_CLOSE` | Post-close period; behaviour depends on configured mode (see Rule PH-7) |
| `HALTED` | Trading halted; all new orders and cancel/replace rejected |
| `SUSPENDED` | Instrument suspended; all new orders and cancel/replace rejected |

`OrderCancelRequest` is accepted in **all** states, including `HALTED`, `SUSPENDED`, and `CLOSED`.

#### State Transitions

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
    PRE_CLOSE --> HALTED : HALT_INSTRUMENT
    INTRADAY_AUCTION --> HALTED : operator
    HALTED --> CONTINUOUS : operator (resume to continuous)
    HALTED --> INTRADAY_AUCTION : operator (resume via auction)

    CONTINUOUS --> SUSPENDED : operator
    OPENING_AUCTION --> SUSPENDED : operator
    INTRADAY_AUCTION --> SUSPENDED : operator
    CLOSING_AUCTION --> SUSPENDED : operator
    SUSPENDED --> HALTED : operator
```

> **Note:** The diagram shows the most operationally common SUSPENDED entry points. SUSPENDED may be entered from any non-CLOSED state via operator command — see Rule PH-10 for the full specification.

`SUSPENDED` may be entered from any non-`CLOSED` state via operator command. An operator lifts a suspension as a halt is lifted (Rule PH-10).

**Only an operator moves a halted or suspended instrument on (T-0250).** The schedule's moves (the open, the auctions, the pre-close, the close, the end-of-day run's move to `PRE_OPEN`) leave it as it is, and a resume takes it to the state the schedule gives for the moment: Rule PH-9.

#### The Transition Table, and a Transition It Does Not Allow (T-0244)

The matching layer holds the table of allowed transitions (`InstrumentStateStore`). It is the diagram above, plus the moves the venue makes that the diagram leaves out:

| From | To |
|------|----|
| `CLOSED` | `PRE_OPEN`, `POST_CLOSE` |
| `PRE_OPEN` | `OPENING_AUCTION`, `CONTINUOUS`, `HALTED`, `SUSPENDED` |
| `OPENING_AUCTION` | `CONTINUOUS`, `HALTED`, `SUSPENDED` |
| `CONTINUOUS` | `INTRADAY_AUCTION`, `PRE_CLOSE`, `CLOSING_AUCTION`, `CLOSED`, `HALTED`, `SUSPENDED` |
| `INTRADAY_AUCTION` | `CONTINUOUS`, `HALTED`, `SUSPENDED` |
| `PRE_CLOSE` | `CLOSING_AUCTION`, `HALTED`, `SUSPENDED` |
| `CLOSING_AUCTION` | `POST_CLOSE`, `CLOSED`, `HALTED`, `SUSPENDED` |
| `POST_CLOSE` | `CLOSED` |
| `HALTED` | `CONTINUOUS`, `OPENING_AUCTION`, `INTRADAY_AUCTION`, `SUSPENDED` |
| `SUSPENDED` | `CONTINUOUS`, `HALTED` |

A transition to the state the instrument is in is always allowed (an auction moving from collecting to uncrossing is one).

**A transition the table does not allow is refused whole.** Nothing about the instrument changes: not its state, not whether orders match, not an auction deadline. The matching layer logs it and announces the state the instrument is in (a `PHASE_CHANGE` with the current state, carrying the admin token if an operator asked), so that whoever assumed the move is corrected: the session layer's copy of the state, and the operator, who is answered `INVALID_STATE` (HTTP 409) with the state the instrument stays in. The same answer is given when a transition into a matching state is refused because the book could not be uncrossed (Rule PH-13).

Before T-0244 such a transition was half-applied: the state store ignored it, but the matching gate was switched and the target state was announced. The daily open was one: `CLOSED → CONTINUOUS`. After a venue's first close the market traded again at the open while the matching layer's state stayed `CLOSED`, and everything that reads that state (the freeze gates, snapshots, the auction checks) was wrong from then on.

**The scheduled day uses allowed transitions only:**

| Moment | Transition | Sent by |
|--------|------------|---------|
| End of day | `CLOSED → PRE_OPEN` | the end-of-day run (Feature 029 Rule EOD-1a) |
| Open, no opening auction | `PRE_OPEN → CONTINUOUS` (the book is uncrossed first if orders entered in pre-open cross, Rule PH-13) | the scheduler |
| Open, with an opening auction (the opening uncross is scheduled at or before the open) | `PRE_OPEN → OPENING_AUCTION` (uncrossing) `→ CONTINUOUS` | the scheduler; the last step by the matching layer |
| Pre-close | `CONTINUOUS → PRE_CLOSE → CLOSING_AUCTION` (collecting) | the scheduler |
| Closing uncross | `CLOSING_AUCTION` (uncrossing) `→ CLOSED` or `POST_CLOSE` | the scheduler; the last step by the matching layer |
| Post-close end | `→ CLOSED` | the scheduler |

*If the instrument is still `CLOSED` at its open* (the end-of-day run did not run: its trigger is `MANUAL` and nobody ran it, or it failed), the scheduler's open takes it through `PRE_OPEN` first: its two opening transitions are marked as a scheduled open (`minQuantity = 2` on the `STATE_TRANSITION`), and the matching layer, seeing the instrument `CLOSED`, applies `CLOSED → PRE_OPEN` before the transition itself. A missed end of day cannot keep the market shut.

*An instrument that did not open* (it is still in `PRE_OPEN` when its post-close ends) is not closed by the schedule: `PRE_OPEN → CLOSED` is not in the table, and nothing needs closing, since nothing matched. It stays in `PRE_OPEN` for the next trading day; that day has no close for it, so its good-till-date orders are not expired at a close (they expire at their own time) and the schedule does not start an end of day on its account.

*An opening uncross scheduled after the open* (the default schedule: open 09:30:00, opening uncross 09:30:30) finds the instrument trading. `CONTINUOUS → OPENING_AUCTION` is not allowed and is refused: there is no opening auction to run. A schedule that wants one puts the opening uncross at or before the open.

*An instrument that is halted or suspended* is not moved by any of these (T-0250, Rule PH-9). Each of the schedule's transitions is marked as the schedule's (`minQuantity` 2 for the two opening ones, 3 for the others and for the end-of-day run's `PRE_OPEN`); the matching layer holds a marked transition for a halted or suspended instrument and announces the state it stays in.

#### TradingState to FIX SecurityTradingStatus (tag 326) Mapping

| TradingState | SecurityTradingStatus (tag 326) | Description |
|--------------|---------------------------------|-------------|
| CLOSED | 18 (Not Available for Trading) | Market closed |
| PRE_OPEN | 21 (Pre-Open) | Accepting orders, no matching |
| OPENING_AUCTION | 6 (Cross) | Opening auction uncrossing in progress |
| CONTINUOUS | 17 (Ready to Trade) | Continuous matching active |
| INTRADAY_AUCTION_COLLECTION | 7 (Pre-Cross) | Intraday auction accumulation |
| INTRADAY_AUCTION_UNCROSSING | 6 (Cross) | Intraday auction matching |
| PRE_CLOSE | 4 (Pre-Close) | Accepting orders, no matching |
| CLOSING_AUCTION | 6 (Cross) | Closing auction uncrossing in progress |
| POST_CLOSE | 10 (Post-Close) | TRADE_AT_LAST only |
| HALTED | 2 (Halt) | No activity |
| SUSPENDED | 2 (Halt) | Instrument suspended |

### Rule PH-2 — PRE_OPEN

PRE_OPEN is entered at the configured `market.schedule.pre-open-time`. During PRE_OPEN:

- **Limit orders** are accepted and rest in the book. No matching occurs — orders accumulate for the opening auction or the start of continuous trading.
- **Market orders, IOC, FOK, and stop orders** are rejected with `OrdRejReason=2`, `Text="Order type not permitted in current market phase"`.
- **Cancel/replace** of resting limit orders is permitted.
- **Cancels** are always permitted.

### Rule PH-3 — OPENING_AUCTION (Optional)

If `market.schedule.auction-open` is `true` (default: `false`), PRE_OPEN transitions to OPENING_AUCTION at the configured `market.schedule.open-time`. If `auction-open` is `false`, PRE_OPEN transitions directly to CONTINUOUS.

During OPENING_AUCTION:

1. **Collection is complete** — the book was populated during PRE_OPEN. The OPENING_AUCTION state is split into two sub-phases (`COLLECTING` and `UNCROSSING`) per Rule PH-11 and the F-035 admission tables. Continuous-trading order types are still rejected during COLLECTING; auction-only order types (MOO, LOO) follow the F-035 admission policy.
2. **The book is frozen during UNCROSSING** — no new orders, cancels, or cancel/replace requests are accepted in the UNCROSSING sub-phase. All are rejected with `OrdRejReason=2` (NEW_ORDER) or `CxlRejReason=99` (CANCEL), `Text="Book frozen during uncrossing"`. See PH-11a for precedence relative to the F-035 cancel-freeze gate.
3. The `AuctionStrategy` is invoked to compute the uncrossing price and fill set.
4. Fill events are produced for all matched orders.
5. Unmatched orders remain in the book.
6. The auction price is published as a trade print to the market data feed and updates `LastTradePriceCache` (CLOB venue slot).
7. The instrument transitions to `CONTINUOUS`. **The state transition occurs before stop trigger evaluation** — steps 6 and 7 are the final uncrossing-phase actions; step 8 is the first CONTINUOUS-phase action.
8. `checkTriggers()` is invoked with the auction price. Stop orders whose trigger price is crossed by the auction price are triggered and submitted to the book. Because the state is now `CONTINUOUS`, triggered stops enter an active order book and are immediately eligible for matching against resting orders. Triggered stops are processed as the first `submit()` calls in the new `CONTINUOUS` phase.

### Rule PH-4 — CONTINUOUS

Standard continuous trading as defined by [Feature 001](../001-clob-matching-engine/requirements.md). All order types accepted. Price-time priority matching occurs on each `submit()` call.

### Rule PH-5 — INTRADAY_AUCTION

An intraday auction may be triggered by any of three sources:

| Trigger | Source | Configurable? |
|---------|--------|---------------|
| **Volatility circuit breaker** | `CircuitBreakerMonitor` detects price movement beyond configured band | Yes: `market.circuit-breaker.enabled`, `market.circuit-breaker.threshold-bps` |
| **Scheduled time** | `TradingScheduler` fires at a configured time | Yes: `market.schedule.intraday-auction-times[]` |
| **Operator command** | Administrative action via operator API | Always available; `CONTINUOUS` state only |

Intraday auctions may only be triggered from the `CONTINUOUS` state. Operator commands (and scheduled/circuit-breaker triggers) to trigger an auction from `PRE_OPEN`, `PRE_CLOSE`, or any other non-CONTINUOUS state are rejected with `INVALID_STATE`. The rationale is that `PRE_OPEN` and `PRE_CLOSE` already accumulate orders for their own scheduled auction uncrossing — a competing intraday auction would create ambiguous uncrossing semantics.

**Per-instrument daily cap:** Configurable via `market.instruments[*].max-intraday-auctions` (default: unlimited; `0` = unlimited). Once the cap is reached, further circuit breaker triggers cause a `HALTED` state instead. Scheduled and operator triggers are also blocked once the cap is reached.

An intraday auction proceeds in two sub-phases:

**Collection phase:**
- Limit orders are accepted and rest in the book. No matching occurs.
- Market orders, IOC, FOK, and stop orders are rejected.
- Cancel and cancel/replace of resting limit orders are permitted.
- Duration is configurable: `market.auction.intraday-collection-seconds` (default: 300).

**Uncrossing phase:**
1. The book is frozen — no new orders, cancels, or modifications accepted.
2. The `AuctionStrategy` is invoked.
3. Fill events are produced; unmatched orders remain.
4. The auction price is published to the market data feed and updates `LastTradePriceCache` (CLOB venue slot).
5. The instrument transitions directly to `CONTINUOUS`. **The state transition precedes stop trigger evaluation.**
6. `checkTriggers()` is invoked with the auction price. Stop orders whose trigger price is crossed are triggered and submitted to the book. Because the state is now `CONTINUOUS`, triggered stops enter an active order book and are immediately eligible for matching. Triggered stops are processed as the first `submit()` calls in the resumed `CONTINUOUS` phase.

**Timer/command collision priority:** if a timer event and a manual phase-transition command (e.g., FORCE_UNCROSS) are both pending at the same instant, the manual command takes precedence. The timer event is discarded if the manual command has already advanced the phase.

### Rule PH-6 — PRE_CLOSE

PRE_CLOSE is entered at the configured `market.schedule.pre-close-time`. Behaviour is identical to PRE_OPEN:

- Limit orders accepted and rest in book; no matching.
- Market orders, IOC, FOK, and stop orders rejected.
- Cancel and cancel/replace of resting limits permitted.
- Cancels always permitted.

### Rule PH-7 — CLOSING_AUCTION

At the configured `market.schedule.close-time`, PRE_CLOSE transitions to CLOSING_AUCTION. The uncrossing follows the same procedure as OPENING_AUCTION (Rule PH-3, steps 2–8), with one difference:

- The auction price is recorded as the **official closing price** for the instrument. This price is used as the reference for POST_CLOSE `TRADE_AT_LAST` mode and is published to market data as `MDEntryType=5` (ClosingPrice).

### Rule PH-8 — POST_CLOSE (Configurable)

Configured by `market.schedule.post-close-mode`.

| Mode | Behaviour |
|------|-----------|
| `TRADE_AT_LAST` (default) | Limit orders are accepted but only at exactly the closing auction price. Orders at any other price are rejected with `OrdRejReason=2`, `Text="POST_CLOSE: only closing price accepted"`. Matching occurs immediately — incoming orders match against resting orders at the closing price. Unfilled orders at the end of the POST_CLOSE window are cancelled. Market orders, IOC, FOK, and stop orders are rejected. |
| `NO_ENTRY` | No new orders accepted. Functionally identical to CLOSED except the state name signals a brief wind-down period. |

If `ClosingPriceStore` has no entry for the instrument at the time of the POST_CLOSE transition (see Rule AU-5), the instrument behaves as `NO_ENTRY` for that session regardless of the configured `post-close-mode`. No TRADE_AT_LAST matching is possible without a closing price.

POST_CLOSE window duration: `market.schedule.post-close-seconds` (default: 600 — 10 minutes).

At the end of the POST_CLOSE window:
1. All resting orders in the book are cancelled (if `TRADE_AT_LAST` mode).
2. The instrument transitions to CLOSED.
3. `TradingScheduler` sends `CancelAll` for all sessions (existing market-close behaviour from Feature 004).

### Rule PH-9 — HALTED

All new orders and cancel/replace rejected. Cancels accepted. Resting orders (in both the order book and the stop list) are **retained** during a halt — they are not cancelled. When trading resumes, retained orders participate normally in the resumed state (CONTINUOUS or INTRADAY_AUCTION collection). Participants who wish to withdraw their orders during a halt must cancel them explicitly.

**Resume paths:**
- `HALTED → CONTINUOUS` — operator resumes directly to continuous trading.
- `HALTED → INTRADAY_AUCTION` — operator resumes via an intraday auction (used after news halts to re-establish a fair price via auction).

**A halt lasts until an operator lifts it (T-0250).** No move of the schedule changes a halted instrument, whoever halted it: an operator, the circuit breaker's daily cap (Rule PH-5), or an uncross that could not clear the book (Rule PH-13). At each boundary of its day:

| Boundary | A halted instrument |
|----------|---------------------|
| Open, opening uncross | stays halted: it does not open |
| Scheduled intraday auction | stays halted: it holds no auction |
| Pre-close, closing auction call, closing uncross | stays halted: it holds no closing auction and records no closing price |
| Post-close end (the end of its trading day) | stays halted, and its **day is closed out** as at a close: its Day orders are cancelled, its good-till-date orders due before its next open expire (Feature 004 Rule TIF-2), and it counts as closed for the venue's end of day (Feature 029 Rule EOD-1a), which runs as usual |
| End-of-day run's move to `PRE_OPEN` | stays halted |
| Start-up reconciliation (Rule PH-14) | stays halted |

Each time, the matching layer announces the state the instrument stays in (`PHASE_CHANGE`), so the session layer's copy is corrected. At the post-close end the announcement says that the day has ended (`cumulativeQuantity` = 1, `MatchingEvent.PHASE_CHANGE_TRADING_DAY_ENDED`), which is what closes out the day in the session layer. Orders other than Day and good-till-date orders due before the next open stay in the book, and trade once the instrument is resumed.

**A resume goes to the state the schedule gives for the moment (T-0250).** The operator's resume (`RESUME_INSTRUMENT`, `POST /admin/instruments/{symbol}/resume`) of a halted or suspended instrument puts it into the state its schedule and the trading calendar give at that moment, the state the start-up reconciliation would give (Rule PH-14):

| When | The instrument goes to |
|------|------------------------|
| In its session (from its open to its pre-close) | `CONTINUOUS`, as before; a resume via an auction (`RESUME_INSTRUMENT_AUCTION`) goes to the auction, as before |
| In its closing window (from its pre-close to its closing uncross) | the closing auction call (`CLOSING_AUCTION`, collecting), with that day's uncross deadline |
| Outside its trading hours (before its open, after its closing uncross, on a day that does not trade) | `CLOSED`; its next open takes it through `PRE_OPEN` (Rule PH-1) |
| An instrument that trades continuously (Rule PH-15) | `CONTINUOUS` |

A resume via an auction outside the session goes where a resume goes. Matching is not switched on over a crossed book (Rule PH-13): the book is uncrossed first, or the resume is refused (`INVALID_STATE`) and the instrument stays halted. A resume of an instrument that is not halted or suspended is the ordinary transition it was. The resume is worked out where the schedule is known (the admin handler, `SequencerAdminCommandHandler`) and sent marked (`minQuantity` 4), so that the matching layer applies it whether or not the transition table leads there from `HALTED`; a venue process with no schedule resumes to `CONTINUOUS`.

### Rule PH-10 — SUSPENDED

All new orders and cancel/replace rejected. Cancels accepted. The schedule does not move a suspended instrument, as it does not move a halted one (Rule PH-9).

**Unsuspend (`UNSUSPEND_INSTRUMENT`) lifts a suspension as a resume lifts a halt**, to the state the schedule gives for the moment (Rule PH-9). This is what the venue does (T-0250 checked it): the rule used to say that an unsuspend went to `HALTED`, to be resumed from there, but the venue has always sent an unsuspended instrument to `CONTINUOUS`. An operator who wants it halted halts it again.

### Rule AU-1 — Pluggable Auction Strategy

The uncrossing algorithm is provided by a pluggable `AuctionStrategy` interface. The same strategy is used for OPENING_AUCTION, INTRADAY_AUCTION, and CLOSING_AUCTION.

Configured by `market.auction.strategy` (global) with optional per-instrument override via `market.instruments[*].auction-strategy`.

### Rule AU-2 — MAX_VOLUME Strategy (Default)

The default `AuctionStrategy` implementation selects the price that **maximizes executable volume**. Tie-breaking rules when multiple prices yield the same maximum volume:

1. **Minimum surplus:** the price that minimizes the unmatched quantity (absolute difference between total buy and sell volume at that price).
2. **Reference price proximity:** the price closest to the reference price (last trade price, or previous close if no trade today).
3. **If still tied:** the higher price is selected (buy-side bias; convention varies by venue).

**Reference price fallback order:** (1) last close price from JDBC seed data, (2) last trade price from the current session, (3) if neither is available, the midpoint of the best bid and best ask prices at uncrossing time. If no orders exist on one side, uncrossing does not occur and the phase transitions to POST_CLOSE without a trade.

### Rule AU-3 — MAX_VOLUME_MIDPOINT Strategy

An alternative strategy that selects the price maximizing executable volume, with ties broken by the **midpoint** of the range of prices that yield maximum volume. No reference price needed for tie-breaking. The midpoint is rounded to the instrument's tick: to the nearest tick, and on a tie to the lower price (ADR 046), so every price the venue derives is on the tick.

### Rule AU-4 — Auction Fill Rules

- Fill price is the **single auction price** for all fills in the uncross. Every fill in the auction occurs at the same price.
- Fill events follow the same per-resting-order granularity as continuous matching (Feature 001, Rule 7): one fill event per resting order consumed.
- Orders on the same side at the same price are filled in FIFO order (price-time priority; time = book entry timestamp).
- Limit orders whose price does not cross the auction price remain in the book after uncrossing.
- **An auction fill is a trade like any other on the order (T-0229).** It adds to the order's cumulative quantity and reduces its open quantity. The fill event carries both: `PARTIAL_FILL` with the open quantity while any remains, `FILL` with zero when none does. An order matched against several counterparties gets one event per match, with running quantities.
- An order filled in part **keeps its place in the queue** at its price and stays open for its remainder, which trades or is cancelled as usual. An order filled in full is finished: it is no longer open in the matching engine, and a later cancel or cancel/replace of it is refused as "order not open". An iceberg whose book entry is filled in full is refilled from its hidden quantity at the back of its level, as in continuous matching.
- **Every fill pair of an uncross is a trade like any other (T-0234).** It has a venue-unique fill id, carried on both orders' fill events (`TradeReportID`), and is recorded for bust and correction (Feature 022). It is published to market data as a trade, one print per fill pair, to subscribers that asked for trades. The auction price becomes the instrument's last trade price, which price collars, last-price pegs and the circuit breaker then use.
- **An uncross is applied in full, however many fill pairs it needs.** (A fixed limit of 512 pairs used to drop the rest silently while the result still reported the whole matched quantity.)
- **Stops after an uncross.** When the uncross ends in `CONTINUOUS` (opening and intraday auctions, PH-3 and PH-5, and an uncross made on the way into continuous trading, PH-13), stop orders whose trigger price the auction price crossed are triggered once the instrument is in `CONTINUOUS`, as its first orders. After a closing uncross, which ends in `CLOSED`, no stop is triggered.
- Allocation and reporting choices that differ between markets (pro-rata or class-priority allocation, one aggregated report per order, a single auction trade print) are not offered yet; see #233.

### Rule AU-7 — Market-on-Open and Market-on-Close Participation

When a `MaxVolumeAuctionStrategy` (Rule AU-2) or `MaxVolumeMidpointAuctionStrategy` (Rule AU-3) computes cumulative buy and sell volume at each clearing-price candidate, MOO (Market-on-Open) and MOC (Market-on-Close) orders are treated as carrying **unlimited price aggressiveness**:

- An MOO/MOC **buy** order contributes its full quantity to the cumulative buy volume at every candidate clearing price (effective price = `Long.MAX_VALUE`).
- An MOO/MOC **sell** order contributes its full quantity to the cumulative sell volume at every candidate clearing price (effective price = `Long.MIN_VALUE`).

Rationale: MOO/MOC orders carry `price = 0` on the wire and in the matching-layer `OrderEntry` representation. A naïve price-priority scan over the book would never include them at any non-zero clearing price, defeating their purpose. The auction strategy must opt them in by substituting an effective price of `Long.MAX_VALUE` (buy) or `Long.MIN_VALUE` (sell) when computing volume aggregates.

The substitution applies only to the volume-aggregation step. Once the clearing price is selected, fills are executed at the single auction price per Rule AU-4 — MOO/MOC orders fill at the auction price like any other crossed order.

The substitution is implemented by a single shared helper consulted by both strategies, so the rule is uniform across `MaxVolumeAuctionStrategy` and `MaxVolumeMidpointAuctionStrategy`. Future strategies that compute clearing prices via cumulative volume scans must apply the same substitution.

See [Feature 035 — Auction TIFs and Order Types](../035-auction-tifs-and-order-types/) for the MOO/MOC order-type definitions and admission rules.

### Rule AU-5 — No Auction Price

If the auction finds no crossing orders (no executable volume), no fills are produced and no auction price is published. The instrument transitions to the next state with the book unchanged. For CLOSING_AUCTION, the previous last trade price (or prior close) is used as the closing price. If no fallback closing price is available (no last trade today and no prior close in seed data), the `ClosingPriceStore` entry for the instrument is left absent for this session and no `MDEntryType=5` is published.

### Rule CB-1 — Volatility Circuit Breaker (Configurable)

If `market.circuit-breaker.enabled` is `true`:

- `CircuitBreakerMonitor` checks each fill price against a reference band.
- **Reference:** configurable per `market.circuit-breaker.reference`: `LAST_AUCTION` (most recent auction price or opening price) or `LAST_TRADE` (most recent fill price, updated with a configurable cooldown).
- **Band:** `market.circuit-breaker.threshold-bps` (integer basis points; e.g. `500` = ±5%).
- If a fill price falls outside the band, the instrument transitions to `INTRADAY_AUCTION` immediately after the current `submit()` call completes. Any remaining incoming order quantity is cancelled before the transition.
- The circuit breaker is subject to the per-instrument daily auction cap (Rule PH-5).

### Rule CB-2 — Circuit Breaker Cooldown

After an intraday auction uncross completes and the instrument returns to CONTINUOUS, a configurable cooldown period applies: `market.circuit-breaker.cooldown-seconds` (default: 60). During the cooldown, the circuit breaker does not trigger. This prevents rapid re-triggering on volatile instruments.

### Rule PH-13 — Matching Is Never Switched On Over a Crossed Book

Limit orders rest without matching in every state but `CONTINUOUS` and `POST_CLOSE`, so the book may be crossed in any of them: during an auction call, in `PRE_OPEN`, and in a halt or suspension taken while such a book is resting. The auction's own `UNCROSSING` step is one way out of that. It is not the only route into a matching state:

| From | To | How it happens |
|------|----|----------------|
| `PRE_OPEN` | `CONTINUOUS` | A schedule with no opening auction |
| `OPENING_AUCTION` / `INTRADAY_AUCTION` (COLLECTING) | `CONTINUOUS` | A direct transition that skips `UNCROSSING` |
| `HALTED` / `SUSPENDED` | `CONTINUOUS` | An operator resume, after a halt taken during a call |
| `CLOSING_AUCTION` (COLLECTING) / `CLOSED` | `POST_CLOSE` | A direct transition that skips `UNCROSSING` |

On every such transition, if the book is crossed, the matching layer **uncrosses it first**: the crossing orders trade at one price chosen by the instrument's auction strategy (Rule AU-1), exactly as in an auction uncross, with the same fill events and an auction price-reference event. The transition then completes. No closing price is recorded by this uncross.

If the book is still crossed afterwards (the strategy could not clear it), **the transition is refused**: the instrument stays in its current state with matching off, and an ERROR is logged. Cancels remain available in that state, so an operator can clear the book and retry.

An auction `UNCROSSING` that leaves the book crossed does not auto-transition to `CONTINUOUS`; the instrument goes to `HALTED`.

The rule is applied by the matching layer as part of the sequenced state-transition command, so a replay of the command log reproduces it. See Feature 001 Rule 10 and ADR-039.

### Rule PH-14 — Trading Calendar (ADR-040, T-0240)

The daily lifecycle of Rule PH-1 runs on **trading days** only, and a trading day may open or close at another time than usual. Both come from the venue's trading calendar.

**The calendar** is venue-wide and is made of:

- a **weekly pattern**: the days of the week the market trades on (default Monday to Friday),
- **closed dates**: dates the market does not trade on although their day of the week is a trading day,
- **special sessions**: dates on which the market opens at another time, closes at another time, or both, each earlier or later than usual.

Dates are dates in the venue's time zone (`market.trading-schedule.timezone`).

**A day that does not trade.** The scheduler fires no boundary for any instrument: no open, no auction, no close. An instrument that is `CLOSED` stays `CLOSED`. Each boundary is armed for its next occurrence on a trading day. A venue that *starts* on such a day, or outside an instrument's trading hours, puts the instrument into `CLOSED`: see "Start-up" below.

**A special close** names one time, the close: the moment of the closing uncross. For each instrument, the pre-close starts as long before the special close as it usually starts before the instrument's own close, and the post-close ends as long after. One entry moves every instrument, and instruments with different closing-auction lengths keep them.

**A special open** names one time, the open: the start of continuous trading. For each instrument, the opening uncross moves by the same amount as its open.

**On a day with either:**

- An intraday auction is held only if its time is at or after the day's open and before the day's pre-close.
- Every instrument's open must be earlier than its pre-close, and no boundary may be moved past midnight. A calendar with a special session that breaks this for any instrument is refused at start-up, naming the date and the instrument.
- What is tied to the open or the close follows: the auction uncross deadlines, "the next open" of Feature 004 Rule TIF-2, the good-till-date expiry at the close.

A special session must fall on a trading day, must give an open, a close or both, and an open it gives must be earlier than a close it gives.

**Start-up (T-0242, ADR-040 "Reconcile").** When the trading scheduler starts it brings each instrument to the state its schedule and the calendar give for that moment: `CLOSED` on a day that does not trade, before the day's open and from the closing uncross on; `CONTINUOUS` from the open to the pre-close; the closing auction call (with a fresh uncross deadline) from the pre-close to the closing uncross. Boundaries that passed while the venue was down are not replayed, and an opening or intraday auction whose time has passed is not run late. The matching layer applies it only where it should: an instrument an operator halted or suspended stays so, an instrument already in that state is left alone (as is one in `PRE_OPEN` when the schedule gives `CLOSED`: the end-of-day run of Feature 029 left it there for its next trading day), and matching is not switched on over a crossed book (Rule PH-13). `market.trading-scheduler.reconcile-on-start=false` turns it off; a venue then starts every instrument in `CONTINUOUS`, or in the state its command log left, as before. Moving the venue clock does not reconcile: boundaries moved past are skipped.

**Where the calendar comes from.** `market.trading-calendar.*` in the config files (see Configuration). It is fixed for the life of the process. Loading it from the database and changing it without a restart is T-0241.

**As implemented.** `TradingCalendar` (`market-api`), `InMemoryTradingCalendar` (`market-refdata`), wired by `TradingCalendarConfiguration`. `TradingScheduler` arms each boundary for its next occurrence on a trading day, at the time that day's schedule gives (`DailySchedule`), and after firing arms the occurrence after it.

### Rule PH-15 — Continuous Trading Mode (T-0256)

A venue, or one of its instruments, may trade continuously instead of following a daily schedule. `market.trading-schedule.mode` is the venue's mode, `DAILY` (the default) or `CONTINUOUS`; `market.instruments[*].schedule-mode` overrides it for one instrument. An instrument in `CONTINUOUS` mode:

- is put in `CONTINUOUS` when the trading scheduler starts, whatever the time, the trading calendar and `market.trading-scheduler.reconcile-on-start`. The transition is sent marked as a reconciliation (Rule PH-14, "Start-up"), so an instrument an operator halted or suspended stays so, and matching is not switched on over a crossed book (Rule PH-13);
- has no boundary armed: no pre-open, opening or intraday auction, pre-close, closing auction or close. Its `schedule` and the calendar are not read. Moving the venue clock, across midnight, a weekend or a closed date, changes nothing;
- has no trading day that ends, so it takes no part in an end of day started by the schedule or at start-up (Feature 029 Rule EOD-1a);
- has no close for its good-till-date orders: each expires at its own expiry time (Feature 004 Rule TIF-2), including when an operator closes the instrument.

A venue with any instrument in `CONTINUOUS` mode opens the market (`MARKET_STATE_OPEN`) when the trading scheduler starts, as `market.trading-scheduler.publish-market-open-on-start` does. An operator can still halt, suspend, resume or close an instrument; a closed one stays closed until an operator moves it. A mode that is neither `DAILY` nor `CONTINUOUS` stops the venue at start-up, naming the key.

**As implemented.** `ScheduleMode` resolves each instrument's mode; `TradingSessions` gives `CONTINUOUS` at every moment, no next open and no ended day for a continuous instrument; `TradingScheduler.setContinuousInstruments` arms nothing for them and puts them in `CONTINUOUS` at start; `EndOfDayRun` waits only on the daily instruments.

### Rule PH-16 — Sessions That Open the Evening Before, Without Auctions (T-0291)

A trading day's session may open on the calendar day before it, as U.S. Treasuries do: Monday's session opens at 18:30 New York time on Sunday and runs to 17:30 on Monday; Tuesday's opens at 18:30 on Monday. Three settings, on `market.trading-schedule` for the venue and on `market.instruments[*].schedule` for one instrument (the instrument's value wins), describe such a session:

- `opens-previous-day` (default `false`): the open time is on the calendar day before the trading date. Every other time of the schedule (the calls, the pre-close, the post-close end) is on the trading date. The session must be shorter than 24 hours: the open must be after the post-close end, on the clock.
- `auctions` (`ALL`, the default, or `NONE`): with `NONE` the instrument has no opening, intraday or closing call and no pre-close. It goes from `CLOSED` straight to `CONTINUOUS` at the open, and from `CONTINUOUS` to `CLOSED` at `post-close-end-time`, its close. The other times may be left out. A special session's close (Rule PH-14) is then the session's end.
- `break-state` (`PRE_OPEN`, the default, or `CLOSED`): the state the instrument waits in between its close and its next open, after the end of day (Feature 029 Rule EOD-16). With `PRE_OPEN` orders are taken in the break (Rule PH-2), as for an equity; with `CLOSED` they are refused until the next open.

**Which day.** The *trading date* of an instant is the date of the session in progress, or of the next session to open. For a Treasury, Sunday 19:00 and Monday 17:29 are Monday; Monday 17:30 (the break) and Monday 22:00 are Tuesday; Friday after the close, and the weekend, are the next Monday. The trading calendar (Rule PH-14) is read for trading dates: a closed Monday has no session opening on Sunday evening, and nothing opens on Friday evening because Saturday is no trading day. The trading date is:

- the `TradeDate (75)` of trade capture reports and drop copy;
- the date a good-till-date order's `ExpireDate (432)` names: the order expires at the end of that date's session (17:30 on the date for a Treasury), not at midnight (Feature 004 Rule TIF-2);
- the business date of the end-of-day run that follows the session's close (Feature 029 Rule EOD-1a), and the trade date of its settlement rows.

**Start-up check.** A schedule whose times are out of session order (a call before the open, a closing call before the pre-close, the open after the close without `opens-previous-day`, a previous-day session of 24 hours or more) stops the venue at start-up, naming `market.instruments[<symbol>].schedule.<key>` and what is wrong.

**As implemented.** `InstrumentsProperties.InstrumentConfig.Schedule` places each time on its date (`dateOf`, `at`); `TradingSessions` reads the session windows of the trading date and the next, gives the trading date and each session's end, and implements `TradingDates` for the session layer; `TradingScheduler` arms only the open and the close for an instrument without auctions; `EndOfDayRun` moves to `PRE_OPEN` only instruments whose break state is `PRE_OPEN`.

**Testing without waiting.** No test waits for a real evening. The unit tests compute states, next opens and trading dates at chosen instants; the scheduler tests start the venue clock a moment before a boundary; the system test (`TreasuryWeekSystemTest`) moves the venue clock (`venue-clock.md`) to half a second before each boundary of a week (Sunday's open, Monday's close and break, Monday evening's open, Friday's close, the weekend, the next Sunday) and runs the week in about 30 seconds.

### Rule PH-12 — Indicative Equilibrium Price (IEP) — Not In Scope for v1

IEP publication is not in scope for v1. During the order accumulation phases (`PRE_OPEN`, `INTRADAY_AUCTION` collection, `PRE_CLOSE`), no Indicative Equilibrium Price is published to the market data feed. Subscribers see only the standard depth snapshot (bid/ask price levels per Rule D-03 in Feature 006) reflecting current book state. The expected auction clearing price is not broadcast until uncrossing completes and the final auction price is published per Rule PH-3 step 7, Rule PH-5, or Rule PH-7.

An IEP would require: per-book-change invocation of `AuctionStrategy` during the accumulation phase (rather than only at uncross time), a new `MDEntryType` and indicative volume field in the `api-contracts.md` wire format, a new matching-layer event type, and TradingState-gated emission logic in the market data broadcaster. None of these components are present in v1. IEP publication is a v2 consideration.

> **Client integration note:** Market data subscribers connecting during an auction accumulation phase should not expect an indicative price on the feed. Buy-side systems that need to estimate the expected clearing price must derive it from the current bid/ask book depth published via standard `MarketDataSnapshotFullRefresh` messages.

### Rule PH-11 — Order Type Compatibility by Market Phase

When `market.pre-trade.market-phase-enforcement` is enabled (see [Feature 004](../004-pre-trade-checks/requirements.md), Rule I-2):

| State | Market Orders | IOC / FOK | Limit Orders | Stop Orders | Peg Orders | Cancel | Cancel/Replace |
|-------|--------------|-----------|--------------|-------------|------------|--------|----------------|
| `CLOSED` | Rejected | Rejected | Rejected | Rejected | Rejected | Accepted | Rejected |
| `PRE_OPEN` | Rejected | Rejected | Accepted | Rejected | Rejected | Accepted | Accepted |
| `OPENING_AUCTION` (COLLECTING) | Rejected | Rejected | Accepted | Rejected | Rejected | Accepted | Accepted |
| `OPENING_AUCTION` (UNCROSSING) | Rejected | Rejected | Rejected | Rejected | Rejected | Rejected | Rejected |
| `CONTINUOUS` | Accepted | Accepted | Accepted | Accepted | Accepted | Accepted | Accepted |
| `INTRADAY_AUCTION_COLLECTION` | Rejected | Rejected | Accepted | Rejected | Rejected | Accepted | Accepted |
| `INTRADAY_AUCTION_UNCROSSING` | Rejected | Rejected | Rejected | Rejected | Rejected | Rejected | Rejected |
| `PRE_CLOSE` | Rejected | Rejected | Accepted | Rejected | Rejected | Accepted | Accepted |
| `CLOSING_AUCTION` (COLLECTING) | Rejected | Rejected | Accepted | Rejected | Rejected | Accepted | Accepted |
| `CLOSING_AUCTION` (UNCROSSING) | Rejected | Rejected | Rejected | Rejected | Rejected | Rejected | Rejected |
| `POST_CLOSE` (TRADE_AT_LAST) | Rejected | Rejected | Accepted (closing price only) | Rejected | Rejected | Accepted | Rejected |
| `POST_CLOSE` (NO_ENTRY) | Rejected | Rejected | Rejected | Rejected | Rejected | Accepted | Rejected |
| `HALTED` | Rejected | Rejected | Rejected | Rejected | Rejected | Accepted | Rejected |
| `SUSPENDED` | Rejected | Rejected | Rejected | Rejected | Rejected | Accepted | Rejected |

#### Auction-only order types: MOO, LOO, MOC, LOC

The auction-only order types defined in [Feature 035](../035-auction-tifs-and-order-types/) — MOO (Market-on-Open), LOO (Limit-on-Open), MOC (Market-on-Close), LOC (Limit-on-Close) — are admitted under one of two configurable policies governed by `market.auction-tifs.admission-policy` (see F-035): `STRICT` (the default) or `STAGED`. The two policies produce different per-state acceptance for `NEW_ORDER` and `CANCEL`.

NEW_ORDER rejections in the tables below use `OrdRejReason=4` (TooLateToEnter) with `Text="Order type not permitted in current market phase"`. CANCEL rejections use `CxlRejReason=99` with `Text` per the precedence rule PH-11a.

**MOO / LOO admission table:**

| State | NEW_ORDER (STRICT) | CANCEL (STRICT) | NEW_ORDER (STAGED) | CANCEL (STAGED) |
|-------|--------------------|-----------------|--------------------|-----------------|
| `CLOSED` | Rejected | n/a (no order exists) | Rejected | n/a |
| `PRE_OPEN` | Accepted | Accepted (subject to FRZ-2) | Accepted | Accepted |
| `OPENING_AUCTION` (COLLECTING) | Accepted | Accepted (subject to FRZ-2) | Accepted (subject to FRZ-2) | Accepted (subject to FRZ-2) |
| `OPENING_AUCTION` (UNCROSSING) | Rejected | Rejected (book frozen) | Rejected | Rejected (book frozen) |
| `CONTINUOUS` | Rejected | Rejected | Accepted (queued to AuctionPendingQueue) | Accepted |
| `INTRADAY_AUCTION` | Rejected | Rejected | Accepted (queued) | Accepted |
| `PRE_CLOSE` | Rejected | Rejected | Accepted (queued) | Accepted |
| `CLOSING_AUCTION` (COLLECTING) | Rejected | Rejected | Accepted (queued) | Accepted |
| `CLOSING_AUCTION` (UNCROSSING) | Rejected | Rejected | Rejected | Rejected (book frozen) |
| `POST_CLOSE` | Rejected | Rejected | Accepted (queued) | Accepted |
| `HALTED` | Rejected | Rejected | Rejected | Accepted |
| `SUSPENDED` | Rejected | Rejected | Rejected | Accepted |

**MOC / LOC admission table:**

| State | NEW_ORDER (STRICT) | CANCEL (STRICT) | NEW_ORDER (STAGED) | CANCEL (STAGED) |
|-------|--------------------|-----------------|--------------------|-----------------|
| `CLOSED` | Rejected | n/a | Rejected | n/a |
| `PRE_OPEN` | Rejected | Rejected | Accepted (queued to AuctionPendingQueue) | Accepted |
| `OPENING_AUCTION` (COLLECTING) | Rejected | Rejected | Accepted (queued) | Accepted |
| `OPENING_AUCTION` (UNCROSSING) | Rejected | Rejected | Rejected | Rejected (book frozen) |
| `CONTINUOUS` | Rejected | Rejected | Accepted (queued) | Accepted |
| `INTRADAY_AUCTION` | Rejected | Rejected | Accepted (queued) | Accepted |
| `PRE_CLOSE` | Accepted | Accepted (subject to FRZ-2) | Accepted | Accepted |
| `CLOSING_AUCTION` (COLLECTING) | Accepted | Accepted (subject to FRZ-2) | Accepted (subject to FRZ-2) | Accepted (subject to FRZ-2) |
| `CLOSING_AUCTION` (UNCROSSING) | Rejected | Rejected (book frozen) | Rejected | Rejected (book frozen) |
| `POST_CLOSE` | Rejected | Rejected | Accepted (queued) | Accepted |
| `HALTED` | Rejected | Rejected | Rejected | Accepted |
| `SUSPENDED` | Rejected | Rejected | Rejected | Accepted |

Notes for both tables:
- "Accepted (queued)" means the order is queued to the per-instrument `AuctionPendingQueue` (F-035) and admitted to the auction book at the start of the relevant collection phase.
- "Subject to FRZ-2" means the cancel-freeze gate (F-035 Rule FRZ-2) may still reject the cancel when it falls inside the configured `cancel-freeze-millis` window before uncrossing.
- "Book frozen" rejections during UNCROSSING are emitted by Rule PH-3 (opening), Rule PH-7 (closing), or Rule PH-5 (intraday) — the four states where no book mutation is permitted.
- Rejections in the four states `CLOSED`, `OPENING_AUCTION (UNCROSSING)`, `CLOSING_AUCTION (UNCROSSING)`, `HALTED`, and `SUSPENDED` apply uniformly under both STRICT and STAGED — STAGED widens admission only across the non-frozen, non-CLOSED, non-HALTED, non-SUSPENDED states.

#### Rule PH-11a — Cancel-Rejection Precedence (Auction Cancel-Freeze vs Frozen-Book)

When two distinct cancel-rejection rules would both fire on the same `OrderCancelRequest`, precedence is fixed and a single rejection is emitted:

1. **Cancel-freeze gate (F-035 Rule FRZ-2)** — applies during the collection phase of an auction within the configured `cancel-freeze-millis` window before the scheduled uncrossing transition. **Highest precedence.**
2. **Frozen-book rule (PH-3, PH-5, PH-7)** — applies during the UNCROSSING sub-phase of any auction.

The `OrderCancelReject` always carries `CxlRejReason=99 (Other)`; only the `Text` field varies:

| Rejecting rule | `Text` |
|----------------|--------|
| F-035 FRZ-2 (cancel-freeze gate, COLLECTING within freeze window) | `"Auction freeze in effect"` |
| F-016 PH-3 / PH-5 / PH-7 (UNCROSSING-state book frozen) | `"Book frozen during uncrossing"` |

Rationale: a cancel arriving in the cancel-freeze window logically precedes the UNCROSSING transition; the operator and participant should see the freeze-window rejection in that case rather than be told the book is already frozen for uncross. Once UNCROSSING begins the freeze window is no longer the active rule, and the frozen-book Text is correct.

This precedence rule reconciles the apparent contradiction between Rule PH-3 (which states OPENING_AUCTION rejects cancels entirely) and Rule PH-11 (which the auction-only tables above show accepts cancels during COLLECTING). Resolution: Rule PH-3 / PH-7 apply to the UNCROSSING sub-phase only; the COLLECTING sub-phase accepts cancels under both STRICT and STAGED, gated by FRZ-2.

## Phase 6.1 deferral — closed by F-035 (T-0025)

The Phase 6.1 deferral previously documented here — that no production driver
emitted `STATE_TRANSITION` commands carrying an `AuctionSubPhase.UNCROSSING`
sub-phase — is closed by [Feature 035](../035-auction-tifs-and-order-types/)
(implemented under T-0025). F-035 ships the production `TradingScheduler` that
issues COLLECTING → UNCROSSING state-transition commands on the matching
thread via `InstrumentProcessor.handleStateTransition`, enabling the
previously deferred system tests for opening-auction uncrossing, the
closing-auction imbalance indicator, the post-close wind-down, and the
auction-only TIF acceptance test. See F-016 design.md for the integration
description.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-MP-01 | PRE_OPEN: limit order accepted and rests in book; no matching occurs | Unit |
| AC-MP-02 | PRE_OPEN: market order rejected with OrdRejReason=2 | Unit |
| AC-MP-03 | PRE_OPEN: IOC, FOK, and stop orders rejected | Unit |
| AC-MP-04 | PRE_OPEN: cancel and cancel/replace of resting limit orders accepted | Unit |
| AC-MP-05 | OPENING_AUCTION enabled: PRE_OPEN transitions to OPENING_AUCTION at open-time; auction uncrosses and transitions to CONTINUOUS | Integration |
| AC-MP-06 | OPENING_AUCTION disabled: PRE_OPEN transitions directly to CONTINUOUS at open-time | Integration |
| AC-MP-07 | OPENING_AUCTION: book frozen — new orders, cancels, and cancel/replace all rejected | Unit |
| AC-MP-08 | OPENING_AUCTION: MAX_VOLUME strategy selects price maximizing executable volume | Unit[^mp08] |
| AC-MP-09 | OPENING_AUCTION: tie-breaking by minimum surplus, then reference price proximity | Unit[^mp09] |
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
| AC-MP-25 | CLOSING_AUCTION: uncross produces fills at single price; records official closing price | Unit[^mp25] |
| AC-MP-26 | CLOSING_AUCTION: closing price published as MDEntryType=5 | Integration |
| AC-MP-27 | POST_CLOSE TRADE_AT_LAST: limit order at closing price accepted and matches | Unit |
| AC-MP-28 | POST_CLOSE TRADE_AT_LAST: limit order at non-closing price rejected | Unit |
| AC-MP-29 | POST_CLOSE TRADE_AT_LAST: market/IOC/FOK/stop orders rejected | Unit |
| AC-MP-30 | POST_CLOSE TRADE_AT_LAST: window expiry cancels all resting orders and transitions to CLOSED | Integration |
| AC-MP-31 | POST_CLOSE NO_ENTRY: no new orders accepted | Unit |
| AC-MP-32 | POST_CLOSE NO_ENTRY: cancel of resting orders accepted | Unit |
| AC-MP-33 | HALTED → CONTINUOUS resume: orders accepted again | Integration + System[^mp33] |
| AC-MP-34 | HALTED → INTRADAY_AUCTION resume: collection phase begins; orders from before halt participate | Integration |
| AC-MP-35 | SUSPENDED → HALTED → CONTINUOUS resume path | Integration + System[^mp35] |
| AC-MP-36 | Circuit breaker during multi-level sweep: submit() completes; remainder cancelled; transition to INTRADAY_AUCTION | Integration |
| AC-MP-37 | Circuit breaker cooldown: no re-trigger during cooldown period | Unit |
| AC-MP-38 | MAX_VOLUME_MIDPOINT strategy: ties broken by midpoint of price range | Unit |
| AC-MP-39 | Full daily lifecycle: CLOSED → PRE_OPEN → OPENING_AUCTION → CONTINUOUS → PRE_CLOSE → CLOSING_AUCTION → POST_CLOSE → CLOSED | Integration |
| AC-MP-40 | Per-instrument auction strategy override: instrument uses MAX_VOLUME_MIDPOINT while global is MAX_VOLUME | Unit |
| AC-MP-41 | Cancel/replace rejected during OPENING_AUCTION and CLOSING_AUCTION uncrossing | Unit |
| AC-MP-42 | Cancel/replace rejected during POST_CLOSE TRADE_AT_LAST mode | Unit |
| AC-MP-43 | Per-instrument trading state isolation: halting one instrument does not affect another (verified end-to-end via session-layer state cache) | System[^mp43] |
| AC-MP-44 | CLOSED state rejects all order entry at the session layer | System[^mp44] |
| AC-MP-45 | Matching-layer pre-order state guard: HALTED rejects NEW orders, accepts cancels (PH-9); STATE_TRANSITION command applies via `InstrumentProcessor.handleStateTransition` | Unit[^mp45] |
| AC-MP-46 | Matching-layer state-transition deferment applies only when in an auction UNCROSSING sub-phase, not when in HALTED/SUSPENDED — resume from HALTED to CONTINUOUS takes effect immediately | Unit[^mp46] |
| AC-MP-47 | No scheduled boundary moves a HALTED or SUSPENDED instrument; the post-close end closes out its day and it stays halted across the next open (PH-9) | Unit + System[^mp47] |
| AC-MP-48 | A resume or unsuspend goes to the state the schedule gives for the moment: CONTINUOUS in the session, the closing auction call in the closing window, CLOSED outside trading hours (PH-9, PH-10) | Unit + System[^mp48] |

[^mp08]: Unit: `AuctionManagerOpeningAuctionTest.should_uncrossAtMaxVolumePrice_when_singleCrossingPriceLevel`,
    `should_pickPriceMaximisingExecutableVolume_when_multipleCrossingLevels`,
    `should_returnNoCrossing_when_bestBidBelowBestAsk` (these exercise
    `AuctionManager.runAuction` against the production
    `MaxVolumeAuctionStrategy` with real `OrderBook` instances).
[^mp09]: Unit: `AuctionManagerOpeningAuctionTest.should_useReferencePriceTieBreak_when_volumeIsEqual`
    (validates the reference-price tie-break in `MaxVolumeAuctionStrategy.bestVolumePrice`).
[^mp25]: Unit: `AuctionManagerClosingAuctionTest.should_writeExecutionPriceToClosingPriceStore_when_crossing`,
    `should_uncrossAtMatchableQuantity_when_buyImbalance`,
    `should_uncrossAtMatchableQuantity_when_sellImbalance`,
    `should_leaveClosingPriceStoreUnchanged_when_noCrossing` (closing-auction
    side-effect on `ClosingPriceStore.set`, including the imbalance cases that
    document AC-MP-25's "closing-auction with surplus on one side" scenario).
[^mp33]: System: `TradingStateSystemTest.haltedToContinuous_resumesOrderEntry`,
    `TradingStateSystemTest.continuousToHalted_rejectsNewOrders_allowsCancels`.
[^mp35]: System: `TradingStateSystemTest.suspendedState_rejectsNewOrders` (covers
    the SUSPENDED → CONTINUOUS leg of the resume path; full SUSPENDED → HALTED →
    CONTINUOUS chain still verified at integration level).
[^mp43]: System: `TradingStateSystemTest.singleInstrumentHalted_doesNotAffectOther`.
[^mp44]: System: `TradingStateSystemTest.closedState_rejectsAllOrderEntry`.
[^mp45]: Unit: `InstrumentProcessorStateTransitionTest.should_transitionState_when_stateTransitionCommandReceived`,
    `should_rejectNewOrder_when_stateIsHalted`,
    `should_acceptCancel_when_stateIsHalted`.
[^mp46]: Unit: `InstrumentProcessorStateTransitionTest.should_resumeOrderEntry_when_haltedThenContinuous`,
    `should_deferStateTransition_when_inAuctionUncrossing`,
    `should_applyHaltImmediately_when_inAuctionUncrossing`.

[^mp47]: Unit: `ScheduleHoldsAHaltTest.aBoundary_doesNotMoveAStoppedInstrument` (every boundary, from `HALTED`
    and from `SUSPENDED`), `TradingSchedulerCalendarTest.everyBoundaryOfTheDay_isMarkedAsTheSchedules_…`,
    `TradingSchedulerCalendarTest.theEndOfDayReset_leavesAHaltedOrSuspendedInstrumentAsItIs`,
    `ArtioOutboundEventPollerGtdExpiryTest.anInstrumentHeldHaltedAtTheEndOfItsDay_…`. System:
    `HaltAcrossTheScheduleSystemTest.aHaltedInstrument_staysHaltedAcrossTheCloseAndTheNextOpen_andItsDayIsClosedOut`.
[^mp48]: Unit: `ScheduleHoldsAHaltTest.aResume…`, `SequencerAdminCommandHandlerTest.aResume…`. System:
    `HaltAcrossTheScheduleSystemTest.aResumeInsideTradingHours_tradesAgain`,
    `aResumeOutsideTradingHours_closesTheInstrument_andTheNextOpenOpensIt`,
    `anUnsuspendInTheClosingWindow_goesIntoTheClosingAuctionCall`.

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.schedule.pre-open-time` | HH:mm (local) | `09:00` | Time PRE_OPEN begins |
| `market.schedule.open-time` | HH:mm (local) | `09:30` | Time OPENING_AUCTION or CONTINUOUS begins |
| `market.schedule.auction-open` | `true`, `false` | `false` | Whether to run an opening auction |
| `market.schedule.intraday-auction-times[]` | list of HH:mm (local) | empty | Scheduled intraday auction times |
| `market.schedule.pre-close-time` | HH:mm (local) | `15:50` | Time PRE_CLOSE begins |
| `market.schedule.close-time` | HH:mm (local) | `16:00` | Time CLOSING_AUCTION begins |
| `market.schedule.post-close-mode` | `TRADE_AT_LAST`, `NO_ENTRY` | `TRADE_AT_LAST` | Post-close behaviour mode |
| `market.schedule.post-close-seconds` | integer >= 0 | `600` | Duration of POST_CLOSE window in seconds |
| `market.auction.strategy` | `MAX_VOLUME`, `MAX_VOLUME_MIDPOINT` | `MAX_VOLUME` | Global auction uncrossing strategy |
| `market.auction.intraday-collection-seconds` | integer >= 1 | `300` | Duration of intraday auction collection phase |
| `market.circuit-breaker.enabled` | `true`, `false` | `false` | Whether volatility circuit breaker is active |
| `market.circuit-breaker.reference` | `LAST_AUCTION`, `LAST_TRADE` | `LAST_AUCTION` | Reference price for circuit breaker band |
| `market.circuit-breaker.threshold-bps` | integer >= 1 | required if enabled | Band width in basis points |
| `market.circuit-breaker.cooldown-seconds` | integer >= 0 | `60` | Cooldown after intraday auction before re-trigger |
| `market.instruments[*].auction-strategy` | `MAX_VOLUME`, `MAX_VOLUME_MIDPOINT` | global default | Per-instrument auction strategy override |
| `market.instruments[*].max-intraday-auctions` | integer >= 0 (0 = unlimited) | `0` | Per-instrument daily intraday auction cap |

### Trading calendar (Rule PH-14)

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.trading-calendar.trading-days` | list of `MONDAY` … `SUNDAY` | Monday to Friday | The days of the week the market trades on. Must not be empty. |
| `market.trading-calendar.closed-dates` | list of `YYYY-MM-DD` | none | Dates the market does not trade on. |
| `market.trading-calendar.special-sessions[].date` | `YYYY-MM-DD` | — | A trading day that opens or closes at another time than usual. Each date once. |
| `market.trading-calendar.special-sessions[].open` | `HH:MM[:SS]` | usual open | The time continuous trading starts that day. |
| `market.trading-calendar.special-sessions[].close` | `HH:MM[:SS]` | usual close | The time of the closing uncross that day. |

| `market.trading-scheduler.reconcile-on-start` | boolean | `true` | Whether the scheduler brings each instrument to its scheduled state when it starts (Rule PH-14, "Start-up"). |
| `market.trading-schedule.mode` | `DAILY`, `CONTINUOUS` | `DAILY` | The venue's schedule mode: the daily schedule, or continuous trading from start to stop (Rule PH-15). |
| `market.instruments[*].schedule-mode` | `DAILY`, `CONTINUOUS` | the venue's | One instrument's schedule mode, overriding the venue's (Rule PH-15). |
| `market.trading-schedule.opens-previous-day` | boolean | `false` | The open is on the calendar day before the trading date (Rule PH-16). `market.instruments[*].schedule.opens-previous-day` overrides it. |
| `market.trading-schedule.auctions` | `ALL`, `NONE` | `ALL` | `NONE`: no calls and no pre-close; the open and the close only (Rule PH-16). Overridden by `market.instruments[*].schedule.auctions`. |
| `market.trading-schedule.break-state` | `PRE_OPEN`, `CLOSED` | `PRE_OPEN` | The state between the close and the next open, after the end of day (Rule PH-16). Overridden by `market.instruments[*].schedule.break-state`. |

A value that cannot be read, or a calendar that is not valid, stops the venue at start-up with the key and the value in the message.

```yaml
market:
  trading-calendar:
    closed-dates:
      - 2026-12-25
    special-sessions:
      - date: 2026-12-24
        close: "13:00"
      - date: 2027-01-04
        open: "11:00"
```

## Edge Cases

- Circuit breaker triggers during a multi-level sweep (CB-1): Current `submit()` completes; remaining incoming quantity is cancelled; instrument transitions to INTRADAY_AUCTION after the call returns.
- Circuit breaker triggers but daily cap reached (PH-5, CB-1): Instrument transitions to HALTED instead of INTRADAY_AUCTION.
- Intraday auction collection timer expires with no orders (AU-5): No fills; no auction price; instrument returns to CONTINUOUS with book unchanged.
- POST_CLOSE TRADE_AT_LAST: order at closing price arrives but no resting orders exist (PH-8): Order rests in book at closing price; may fill against subsequent arrivals.
- POST_CLOSE TRADE_AT_LAST: order at non-closing price (PH-8): Rejected immediately.
- Iceberg refill during POST_CLOSE TRADE_AT_LAST: if a resting iceberg order fills during TRADE_AT_LAST processing and triggers a clip refill, the refill is permitted — the new clip enters the book at the tail of the price level queue with a new timestamp. The refill does not affect the TRADE_AT_LAST price; it may participate in subsequent TRADE_AT_LAST executions if further matches exist.
- HALTED → INTRADAY_AUCTION: orders already in book from before halt (PH-9, PH-5): Orders remain in book and participate in the intraday auction collection/uncross normally.
- Opening auction with no crossing orders (AU-5): No fills; instrument proceeds to CONTINUOUS; no opening price published; previous close serves as reference.
- Cancel during OPENING_AUCTION or CLOSING_AUCTION uncrossing (PH-3, PH-7): Rejected; book is frozen during uncrossing.
- Stop order trigger price crossed by auction price (PH-3, PH-5): Stop orders are triggered after the uncross; triggered orders enter the book in CONTINUOUS mode and participate in normal matching.
- GTC order submitted during PRE_OPEN survives to CONTINUOUS (PH-2): Order rests during PRE_OPEN; participates in opening auction (if enabled) or becomes immediately matchable at CONTINUOUS start.
- POST_CLOSE window expires with resting orders (PH-8): All resting orders cancelled; instrument transitions to CLOSED.
- Operator resumes from HALTED to INTRADAY_AUCTION when daily cap already reached (PH-5, PH-9): Allowed — operator-triggered auctions bypass the daily cap. The cap only constrains circuit-breaker-triggered auctions.
- Instrument halted before its open (PH-9): stays halted at the open and at the opening uncross; it does not trade until an operator resumes it.
- Instrument halted through its close (PH-9): no closing auction and no closing price; at its post-close end its Day orders are cancelled and its good-till-date orders due before the next open expire; the venue's end of day runs; it is still halted the next morning.
- Operator resumes a halted instrument at 18:00 (PH-9): it goes to `CLOSED`, not `CONTINUOUS`; the next open opens it.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [001 — CLOB Matching Engine](../001-clob-matching-engine/requirements.md) | Continuous trading rules; matching engine invoked during CONTINUOUS state |
| [004 — Pre-Trade Checks](../004-pre-trade-checks/requirements.md) | Market phase enforcement (Rule I-2); compatibility table supersedes existing I-2 |
| [006 — Market Data](../006-market-data/requirements.md) | Auction prices published as trade prints; closing price as MDEntryType=5 |
| [007 — Stop Order Trigger](../007-stop-order-trigger/requirements.md) | Stop orders triggered by auction prices after uncross |
| [035 — Auction TIFs and Order Types](../035-auction-tifs-and-order-types/) | Defines MOO, LOO, MOC, LOC order types and the STRICT/STAGED admission policy consumed by Rule PH-11; defines the cancel-freeze gate (FRZ-2) referenced by Rule PH-11a; ships the production `TradingScheduler` driver that emits `STATE_TRANSITION` commands carrying `AuctionSubPhase.UNCROSSING`, closing the Phase 6.1 deferral previously documented in design.md |

## Change Log

| Date | Change | Driver |
|------|--------|--------|
| 2026-05-04 | Added Rule AU-7 (MOO/MOC unlimited price aggressiveness in auction uncrossing). Split OPENING_AUCTION and CLOSING_AUCTION into COLLECTING and UNCROSSING sub-rows in the PH-11 phase-compatibility table. Added MOO/LOO/MOC/LOC admission tables to PH-11 covering both STRICT and STAGED policies. Added Rule PH-11a defining cancel-rejection precedence between the F-035 cancel-freeze gate and the F-016 frozen-book rule. Added F-035 to Dependencies. Reconciled Rule PH-3 wording so the book-frozen statement is scoped to UNCROSSING only. | T-0025 (F-035 design review T1-3a, T1-7) |
| 2026-10-08 | Added Rule PH-13: a transition into a matching state uncrosses a crossed book first and is refused if the book cannot be uncrossed; an auction that cannot uncross ends in `HALTED`. Before this, any order that crossed the book during an auction call threw on the matching thread (the crossed-book check ran in every state), and the command stopped the venue from booting. Unit: `CrossedBookGuardTest` (one case per route). System: `PersistenceRestartSystemTest.restartAfterACrossedAuctionBook_replaysLog_andTrades`, `MarketPhasesAuctionsSystemTest.auctionCollection_acceptsOrdersThatCross_andUncrossesThem` | T-0213 |
| 2026-10-09 | Rule AU-4: an auction fill updates the order's state in the matching engine and is reported with its true open and cumulative quantity; a partly filled order keeps its queue position. Before, an uncross changed only the book: a filled order stayed open and could be cancelled, every auction fill was reported as a complete fill, a partly filled order went to the back of its level, and filled entries were not returned to the pool. Unit: `AuctionFillBookkeepingTest`. System: `MarketPhasesAuctionsSystemTest.auctionFill_reportsOpenAndCumulativeQuantity_andTheRemainderCanBeCancelled` | T-0229 |
| 2026-10-09 | Rule AU-4: auction fill pairs have fill ids, are bustable and are printed to market data; the auction price becomes the last trade price; stops it crosses are triggered after an uncross that ends in continuous trading; an uncross is no longer limited to 512 fill pairs. Unit: `AuctionTradeTest`. System: `TradeBustSystemTest.bustOfAnAuctionTrade_emitsBustCancelOnBothSides`, `MarketDataDeliveryContractSystemTest.auctionTrade_reachesSubscribersThatAskedForTrades` (FIX feed) | T-0234 |
| 2026-10-12 | Rule PH-14 (new): the trading calendar. The schedule fires on trading days only (weekly pattern, closed dates); a special session moves a day's open or close, each instrument keeping its own auction lengths. Before, boundaries fired every day at their local time. Configuration: `market.trading-calendar.*`. Unit: `InMemoryTradingCalendarTest`, `DailyScheduleTest`, `TradingCalendarConfigurationTest`, `TradingSchedulerCalendarTest`. System: `TradingCalendarSystemTest` | T-0240 (ADR-040) |
| 2026-10-12 | Rule PH-14: start-up. The scheduler reconciles each instrument to its scheduled state when it starts; the matching layer does not override a halt or a suspension. Before, every instrument started in `CONTINUOUS` whatever the time. Configuration: `market.trading-scheduler.reconcile-on-start`. Unit: `ScheduleReconcileTest`, `TradingSchedulerCalendarTest`. System: `PersistenceRestartSystemTest.aVenueRestartedAfterTheClose_…` | T-0242 (ADR-040) |
| 2026-10-14 | Rule PH-15 (new): continuous trading mode, for the venue (`market.trading-schedule.mode`) or one instrument (`market.instruments[*].schedule-mode`). A continuous instrument is `CONTINUOUS` from start whatever the clock and the calendar, has no boundary armed, takes no part in the scheduled or start-up end of day, and expires good-till-date orders at their own time only; a venue with one opens the market at start. Before, a venue could only approximate it (no start-up reconciliation, `market.eod.trigger=MANUAL`), and still closed at the default close. Unit: `ContinuousTradingModeTest`, `PropertiesBindingTest`. System: `ContinuousTradingModeSystemTest` | T-0256 |
| 2026-10-16 | Rules PH-9 and PH-10: the schedule never moves a halted or suspended instrument (every scheduled transition is marked as the schedule's, and the matching layer holds it); at its post-close end a halted instrument's day is closed out (Day orders, good-till-date orders, the venue's end of day) and it stays halted; a resume or unsuspend goes to the state the schedule gives for the moment. Before, the scheduled open (and the opening uncross and an intraday auction) resumed a halted instrument, a suspended one was resumed by the open, a halted instrument held up the venue's end of day, the end-of-day reset lifted a halt, and a resume at 18:00 traded after the close. PH-10 corrected: an unsuspend goes where a resume goes, as the venue did. Unit: `ScheduleHoldsAHaltTest`, `SequencerAdminCommandHandlerTest`, `TradingSchedulerCalendarTest`, `EndOfDayRunTest`, `ArtioOutboundEventPollerGtdExpiryTest`. System: `HaltAcrossTheScheduleSystemTest` | T-0250 |
| 2026-10-12 | Rule PH-1: the transition table is written out, and a transition it does not allow is refused whole (it used to be half-applied: gate switched, target announced, state store unchanged). The scheduled day uses allowed transitions only; an instrument still `CLOSED` at its open goes through `PRE_OPEN`. An operator's refused transition is answered `INVALID_STATE`. Unit: `IllegalTransitionTest`, `SequencerAdminCommandHandlerTest`, `TradingSchedulerCalendarTest`. System: `EndOfDayTriggerSystemTest.acrossACloseAndTheNextOpen_…`, `TradingCalendarSystemTest` | T-0244 |
