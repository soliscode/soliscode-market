# Feature 016 — Market Phases and Auctions: Design

## Summary

This feature extends the instrument trading state machine from 6 states (CONTINUOUS, PRE_OPEN, CLOSING_AUCTION, HALTED, SUSPENDED, CLOSED) to 10 states, adding OPENING_AUCTION, INTRADAY_AUCTION, PRE_CLOSE, and POST_CLOSE. It introduces a pluggable `AuctionStrategy` interface shared by all auction types (opening, intraday, closing), a volatility circuit breaker, and configurable post-close behaviour (Trade at Last or No Entry).

## Scope

**In scope:**
- Full trading day state machine with 10 states and all valid transitions
- PRE_OPEN, PRE_CLOSE order acceptance rules (limit orders only, no matching)
- Optional OPENING_AUCTION before CONTINUOUS
- INTRADAY_AUCTION with three trigger sources (circuit breaker, scheduled, operator)
- Per-instrument configurable daily auction cap
- CLOSING_AUCTION producing an official closing price
- POST_CLOSE with configurable mode (TRADE_AT_LAST or NO_ENTRY) and window duration
- Pluggable `AuctionStrategy` interface with MAX_VOLUME and MAX_VOLUME_MIDPOINT implementations
- Volatility circuit breaker with configurable reference, threshold, and cooldown
- Stop order trigger on auction prices
- Market data publication of auction prices and official closing price
- HALTED resume paths (to CONTINUOUS or INTRADAY_AUCTION)

**Out of scope:**
- Random auction end times (Euronext-style anti-gaming; could be added as an `AuctionStrategy` option later)
- Auction-only instruments (instruments that trade exclusively via periodic auctions)
- Conditional auctions (auctions that only uncross if a minimum volume threshold is met)
- Multi-instrument coordinated auctions (all instruments opening/closing simultaneously is handled by `TradingScheduler`; coordinated circuit breakers across instruments are not)

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| PRE_CLOSE vs reuse PRE_OPEN state | Separate PRE_CLOSE state | Semantically distinct phases; separate states make the state machine explicit and allow per-phase config (e.g. different durations). Order restrictions are identical |
| OPENING_AUCTION optionality | Configurable; default off | Many simpler venues go straight from PRE_OPEN to CONTINUOUS. Forced opening auctions add latency with no benefit for low-volume instruments |
| POST_CLOSE model | Configurable: TRADE_AT_LAST or NO_ENTRY | Both are common in production markets; making it configurable avoids opinionated defaults |
| POST_CLOSE unfilled orders | Cancelled at end of window | Carrying orders to the next day introduces overnight risk and session management complexity; not appropriate for v1 |
| POST_CLOSE cancel/replace | Rejected in TRADE_AT_LAST mode | Allowing modification at a fixed price is unnecessary and complicates validation |
| Auction strategy pluggability | Interface in `market-api`; implementations in `market-matching` | Same pattern as `QuoteWindowStrategy` / `QuoteSelectionStrategy` in the RFQ engine; allows venue-specific uncrossing rules without matching engine changes |
| Shared strategy across auction types | Yes — same interface for opening, intraday, closing | The uncrossing algorithm is identical; the only differences are contextual (trigger, next state, closing price recording) |
| Circuit breaker reference | Configurable: LAST_AUCTION or LAST_TRADE | LAST_AUCTION is more stable (fewer false triggers on volatile stocks); LAST_TRADE catches gradual drift. Operator chooses |
| Circuit breaker during sweep | Complete sweep, cancel remainder, then transition | Interrupting a sweep mid-fill would leave the order book in an inconsistent state |
| Circuit breaker cooldown | Configurable; default 60s | Prevents rapid re-triggering that would lock instruments in perpetual auctions |
| Daily auction cap | Per-instrument; default unlimited | Operator control to prevent excessive halts on volatile instruments; unlimited is appropriate for most venues |
| Operator audit bypass cap | Yes — operator-triggered auctions bypass the daily cap | The cap is a safety valve for automated triggers; an operator making a deliberate decision should not be blocked |
| HALTED → INTRADAY_AUCTION | Allowed | Standard practice for re-opening after news halts; an auction re-establishes fair price before continuous trading resumes |
| SUSPENDED resume | Always to HALTED first | SUSPENDED is a more severe state (regulatory, not just volatility); operator must explicitly choose the resume path |
| Auction book freeze | No orders, cancels, or modifications during uncrossing | The uncrossing is a deterministic computation over the current book snapshot; concurrent modifications would invalidate the result |
| Stop triggers on auction price | Yes — triggered after uncross, enter book in CONTINUOUS | Auction prices are legitimate trade prices; suppressing stop triggers would be inconsistent with continuous matching behaviour |
| MOO/MOC inclusion in auction volume aggregation (Rule AU-7) | Substitute `Long.MAX_VALUE` (buy) or `Long.MIN_VALUE` (sell) for MOO/MOC orders' effective price during cumulative volume computation; centralised in `AuctionPriceUtil.effectivePriceFor` and consumed by both `MaxVolumeAuctionStrategy` and `MaxVolumeMidpointAuctionStrategy` | MOO/MOC carry `price = 0` on the wire and in `OrderEntry`; a naïve price-priority scan would never include them at any non-zero clearing price. The substitution opts them in to the aggregate at every candidate price while leaving the actual fill price (Rule AU-4) unchanged. A single helper keeps both strategies (and any future strategy) consistent. |
| Auction-only admission policy table location | Per-state STRICT/STAGED tables in F-016 Rule PH-11, not duplicated in F-035 | F-016 owns the trading-state machine and the per-state acceptance contract; F-035 defines the policies (STRICT/STAGED) and the order types (MOO/LOO/MOC/LOC). Putting the per-state acceptance grid in F-016 keeps the state-machine source of truth single-rooted; F-035 cross-references it. |
| Cancel-rejection precedence (Rule PH-11a) | Cancel-freeze gate (F-035 FRZ-2) wins over UNCROSSING frozen-book rule when both fire; identical `CxlRejReason=99`, `Text` distinguishes the cause | A cancel arriving in the cancel-freeze window logically precedes the UNCROSSING transition; surfacing the freeze-window cause is more actionable for the participant. The UNCROSSING-state rejection is the correct cause once the transition has actually occurred. |
| Phase 6.1 deferral closure | Closed by F-035 (T-0025), which delivers the production `TradingScheduler` driver that emits `STATE_TRANSITION` commands carrying `AuctionSubPhase.UNCROSSING` | F-016 owns the auction state machine and the `AuctionStrategy` uncrossing engine but did not previously have a production component issuing the COLLECTING → UNCROSSING transitions on the matching thread. F-035 supplies that driver and integrates with `InstrumentProcessor.handleStateTransition`, enabling the previously deferred system tests for opening/closing auction uncrossing, the closing-auction imbalance indicator, post-close wind-down, and auction-only TIF acceptance. |

## Implementation Approach

### Components

- **`TradingScheduler`** (enhanced) — extended to manage the full daily lifecycle: PRE_OPEN, OPENING_AUCTION, CONTINUOUS, scheduled INTRADAY_AUCTIONs, PRE_CLOSE, CLOSING_AUCTION, POST_CLOSE, CLOSED. Fires state transitions at configured times. Owns the POST_CLOSE window timer.

- **`InstrumentStateStore`** (enhanced) — extended with new states: `OPENING_AUCTION`, `INTRADAY_AUCTION`, `PRE_CLOSE`, `POST_CLOSE`. Stores per-instrument auction sub-phase (`COLLECTION` vs `UNCROSSING` for INTRADAY_AUCTION). Tracks daily intraday auction count per instrument.

- **`AuctionManager`** — new component in `market-matching`. Invoked by `InstrumentProcessor` when an auction state is entered. Manages collection timer (for INTRADAY_AUCTION), invokes `AuctionStrategy`, produces fill events, records auction/closing price, and triggers stop order checks.

- **`AuctionStrategy`** — pluggable interface in `market-api`:
  ```
  interface AuctionStrategy {
      AuctionResult uncross(OrderBook book);
  }
  ```
  `AuctionResult` contains: auction price (or empty if no crossing), list of fills, unmatched order set.

- **`MaxVolumeAuctionStrategy`** — default implementation in `market-matching`. Iterates all price levels from best bid to best ask, computing cumulative buy and sell volume at each price. Selects the price with maximum executable volume. Tie-breaking: minimum surplus → reference price proximity → higher price.

- **`MaxVolumeMidpointAuctionStrategy`** — alternative implementation. Same volume maximization; ties broken by midpoint of the equal-volume price range.

- **`AuctionPriceUtil.effectivePriceFor(OrderEntry, side)`** — package-private static helper in `market-matching`, consulted by both `MaxVolumeAuctionStrategy` and `MaxVolumeMidpointAuctionStrategy` when computing cumulative buy and sell volume at each candidate clearing price. Implements Rule AU-7: substitutes `Long.MAX_VALUE` for buy-side MOO/MOC orders and `Long.MIN_VALUE` for sell-side MOO/MOC orders so they are admitted to the volume aggregate at every candidate price. For all other order types, returns the order's stored limit price unchanged. Centralising the rule in a single helper avoids divergence between the two strategy implementations and provides a single point of maintenance when additional auction-only order types are added.

- **`CircuitBreakerMonitor`** — new component in `market-matching`. Called by `InstrumentProcessor` after each fill. Checks fill price against the configured reference band. If breached, sets a flag on the `InstrumentProcessor` that causes the current `submit()` to cancel remaining quantity and transition to INTRADAY_AUCTION after the call returns. Respects cooldown and daily cap.

- **`PostCloseManager`** — new component in `market-matching`. When POST_CLOSE mode is `TRADE_AT_LAST`, validates incoming limit orders against the official closing price. Delegates matching to the standard `MatchingEngine.submit()` (the closing-price-only constraint is enforced at validation time, not in the engine).

- **`ClosingPriceStore`** — new component in `market-matching`. Records the official closing price per instrument after each CLOSING_AUCTION. Used by `PostCloseManager` for TRADE_AT_LAST validation and published to market data.

### Threading

All auction logic runs on the existing matching thread (`InstrumentProcessor`). The `AuctionStrategy.uncross()` call is synchronous and blocking — it computes the result and produces fill events in the same thread that normally runs `MatchingEngine.submit()`. No additional threads are needed for the auction itself.

The `TradingScheduler` timer thread fires state transition commands via the existing MPSC queue. These are processed by `InstrumentProcessor` like any other command. The collection timer for INTRADAY_AUCTION uses the same timer mechanism.

### Interaction with Existing Features

- **Feature 001 (CLOB):** The matching engine is not invoked during auction collection phases (PRE_OPEN, PRE_CLOSE, INTRADAY_AUCTION collection). During POST_CLOSE TRADE_AT_LAST, `submit()` is called normally — price-only validation is handled upstream.

- **Feature 004 (Pre-Trade):** Rule I-1 and I-2 are extended with the new states. The compatibility table in Feature 016 requirements supersedes the existing I-2 table.

- **Feature 006 (Market Data):** Auction prices are published as trade prints. The official closing price is published as `MDEntryType=5`. During auction collection, book updates are still published (participants can see the indicative book state).

- **Feature 007 (Stop Triggers):** `checkTriggers()` is called with the auction price after each uncross. Triggered stops enter the book at the start of CONTINUOUS. Stop orders are not accepted during auction phases.

- **Feature 008 (CoD):** Cancel-on-disconnect works during all phases. If CoD fires during PRE_OPEN, resting limit orders are cancelled normally. If CoD fires during an auction uncrossing (book frozen), the CancelAll is queued and processed after the uncross completes. If CoD fires during POST_CLOSE TRADE_AT_LAST, orders are cancelled immediately (the book is not frozen); the POST_CLOSE window timer continues and transitions to CLOSED at its scheduled expiry regardless of whether any resting orders remain.

- **Feature 035 (Auction TIFs and Order Types):** F-016 owns the trading-state machine, the `AuctionStrategy` interface, and the uncrossing engine that runs on the matching thread (`AuctionManager` → `MaxVolumeAuctionStrategy.uncross` → `InstrumentProcessor.applyAuctionFills`). F-035 supplies (a) the auction-only order types (MOO, LOO, MOC, LOC), (b) the STRICT/STAGED admission policy and `AuctionPendingQueue` consumed by Rule PH-11's auction-only admission tables, (c) the `OrderType.requiresParticipantPrice()` flag consumed by F-004 price rules, (d) the cancel-freeze gate (Rule FRZ-2) referenced by Rule PH-11a, and (e) the production `TradingScheduler` driver that emits `STATE_TRANSITION` commands carrying `AuctionSubPhase.COLLECTING` and `AuctionSubPhase.UNCROSSING`. The two layers cooperate on the matching thread for the actual uncross: F-035's scheduler issues the transition commands, F-016's `InstrumentProcessor.handleStateTransition` applies them and dispatches to `AuctionManager.runAuction`, and `MaxVolumeAuctionStrategy` consults `AuctionPriceUtil.effectivePriceFor` (Rule AU-7) to admit MOO/MOC orders to the volume aggregate. F-035's delivery closes the Phase 6.1 deferral previously documented in F-016 requirements.md.

## Data Flow

```mermaid
sequenceDiagram
    participant TS as TradingScheduler
    participant IP as InstrumentProcessor
    participant ISS as InstrumentStateStore
    participant AM as AuctionManager
    participant AS as AuctionStrategy
    participant ME as MatchingEngine
    participant MD as MarketData

    TS->>IP: StateTransitionCommand (PRE_OPEN → OPENING_AUCTION)
    IP->>ISS: transition(instrumentId, OPENING_AUCTION)
    IP->>AM: runAuction(instrumentId, OPENING)
    AM->>AS: uncross(orderBook)
    AS-->>AM: AuctionResult (price, fills)
    AM->>IP: produce fill events
    AM->>MD: publish auction price (trade print)
    IP->>ISS: transition(instrumentId, CONTINUOUS)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Invalid state transition (e.g. halt during uncrossing) | Transition rejected; instrument remains in current state | Uncrossing is a deterministic computation that must complete atomically |
| Auction finds no crossing orders | No fills produced; no auction price published; instrument transitions to next state | Book is unchanged; no error condition |
| Circuit breaker triggers but daily cap reached | Instrument transitions to HALTED instead of INTRADAY_AUCTION | Safety valve; operator retains manual control |
| POST_CLOSE order at non-closing price | Rejected with OrdRejReason=2 | Only closing-price orders permitted in TRADE_AT_LAST mode |

## Open Questions

None

## Configuration

See [requirements.md](requirements.md) for the full configuration table.

### YAML example

```yaml
market:
  schedule:
    pre-open-time: "09:00"
    open-time: "09:30"
    auction-open: true
    intraday-auction-times: []
    pre-close-time: "15:50"
    close-time: "16:00"
    post-close-mode: TRADE_AT_LAST
    post-close-seconds: 600
  auction:
    strategy: MAX_VOLUME
    intraday-collection-seconds: 300
  circuit-breaker:
    enabled: true
    reference: LAST_AUCTION
    threshold-bps: 500
    cooldown-seconds: 60
  instruments:
    - id: 1
      symbol: AAPL
      auction-strategy: MAX_VOLUME
      max-intraday-auctions: 3
```

### JDBC seed data

```sql
INSERT INTO market_config_properties VALUES ('market.schedule.pre-open-time', '09:00');
INSERT INTO market_config_properties VALUES ('market.schedule.open-time', '09:30');
INSERT INTO market_config_properties VALUES ('market.schedule.auction-open', 'true');
INSERT INTO market_config_properties VALUES ('market.schedule.pre-close-time', '15:50');
INSERT INTO market_config_properties VALUES ('market.schedule.close-time', '16:00');
INSERT INTO market_config_properties VALUES ('market.schedule.post-close-mode', 'TRADE_AT_LAST');
INSERT INTO market_config_properties VALUES ('market.schedule.post-close-seconds', '600');
INSERT INTO market_config_properties VALUES ('market.auction.strategy', 'MAX_VOLUME');
INSERT INTO market_config_properties VALUES ('market.auction.intraday-collection-seconds', '300');
INSERT INTO market_config_properties VALUES ('market.circuit-breaker.enabled', 'true');
INSERT INTO market_config_properties VALUES ('market.circuit-breaker.reference', 'LAST_AUCTION');
INSERT INTO market_config_properties VALUES ('market.circuit-breaker.threshold-bps', '500');
INSERT INTO market_config_properties VALUES ('market.circuit-breaker.cooldown-seconds', '60');
```

## Change Log

| Date | Change | Driver |
|------|--------|--------|
| 2026-05-04 | Added `AuctionPriceUtil.effectivePriceFor` helper component description and Rule AU-7 derivation note. Added Feature 035 interaction paragraph describing the F-016 / F-035 split (state machine + uncrossing engine in F-016, order types + admission policy + scheduler driver in F-035) and noting that F-035 closes the Phase 6.1 deferral. Added derivation notes for the auction-only admission table location, cancel-rejection precedence, and Phase 6.1 closure. | T-0025 (F-035 design review T1-3a, T1-7) |
