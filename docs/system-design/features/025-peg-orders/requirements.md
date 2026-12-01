# Feature 025 — Peg Orders: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/domain-model.md](../../system/domain-model.md) for entity definitions.
> See [../001-clob-matching-engine/requirements.md](../001-clob-matching-engine/requirements.md) for the base matching engine rules that peg orders extend.

---

## Derivation Notes

The following decisions were pre-confirmed for this feature and are recorded here for traceability.

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Repricing logic location | B: Matching layer reprices in-place; `InstrumentProcessor` stores peg metadata and repositions orders after each book-changing event | Keeps repricing synchronous and single-threaded per instrument; no cross-layer coordination needed; consistent with the InstrumentProcessor ownership model |
| Peg types in scope | B: Primary peg, Midpoint peg, and Market peg; which types are enabled is configurable per deployment | Covers the three standard peg families used across equities and FX markets; deployment-level toggle allows venues to limit exposure |
| Offset support | B: Signed tick offset; offset mode configurable as `NO_OFFSET`, `POSITIVE_ONLY`, or `ANY_OFFSET`; default `NO_OFFSET` | Allows venues to restrict aggressive offsets that could defeat the passive intent of pegging; default conservative |
| TimeInForce restrictions | B: Day, GTC, and GTD supported; IOC and FOK rejected at session layer | IOC and FOK are incompatible with a resting, repricing order; Day/GTC/GTD all match the resting lifecycle |
| Time priority on reprice | A: Reprice assigns a new timestamp at the new price level; peg orders compete as new arrivals after each reprice | Prevents stale peg orders from holding unearned queue priority across price levels they did not occupy at the time others arrived |
| Behavior when reference price unavailable | Configurable: `REJECT` or `ACCEPT_AND_HOLD`; default `ACCEPT_AND_HOLD` | Venues differ in preference; `ACCEPT_AND_HOLD` is the more common default for primary pegs; `REJECT` suits venues that require immediate resting |
| Midpoint rounding | A: Round toward the passive side — buy midpoint peg rounds down; sell midpoint peg rounds up | Prevents a midpoint peg from inadvertently crossing the spread when the spread is an odd number of ticks |
| Price-band validation | A: Validate price band only at submission; order reprices freely thereafter | Post-submission repricing occurs on the matching thread with no access to the session layer; band rechecks would couple layers and violate the layer isolation law |
| Behavior during non-continuous phases | C: Configurable — `REJECT` or `HOLD_DORMANT`; default `HOLD_DORMANT` | Auction and halt phases may suspend repricing without requiring order cancellation; `HOLD_DORMANT` preserves participant intent; `REJECT` suits stricter venue rules |

---

## Rules

### Rule PEG-1 — Peg Order Definition and Supported Types

A peg order is a limit-type resting order whose effective price is automatically maintained by the matching layer to track a reference price derived from the current state of the order book. The matching layer is solely responsible for computing reference prices, maintaining peg metadata, and repositioning peg orders in the book after each book-changing operation.

Three peg types are defined. Which types are enabled is controlled by deployment-level configuration (`market.matching.peg.enabled-types`).

| Peg Type | Identifier | Reference Price |
|----------|------------|-----------------|
| Primary peg — buy side | `BID_PEG` | Best bid price |
| Primary peg — sell side | `ASK_PEG` | Best ask price |
| Midpoint peg | `MID_PEG` | Midpoint of best bid and best ask |
| Market peg — buy side | `MARKET_PEG` (buy) | Best ask price (contra-side) |
| Market peg — sell side | `MARKET_PEG` (sell) | Best bid price (contra-side) |

The session layer rejects a `NewOrderSingle` or `OrderCancelReplaceRequest` specifying a peg type that is not in the configured enabled set, with `OrdRejReason=11`, `Text="Peg type not supported on this instrument"`.

A peg order specifies its peg type in FIX via the `PegPriceType` tag (see Rule PEG-16). The `PegPriceType` field is absent or set to `NONE` for non-peg orders; all matching-layer rules in this feature apply only to orders with a peg type other than `NONE`.

### Rule PEG-2 — Offset

A peg order may carry an optional signed offset expressed in integer ticks. The offset is added to the reference price to compute the order's effective price.

- A positive offset moves the effective price toward the aggressive direction (a buy peg priced above its reference; a sell peg priced below its reference).
- A negative offset moves the effective price toward the passive direction.
- An offset of zero means the peg tracks the reference price exactly.

The permissible offset range is controlled by `market.matching.peg.offset-mode`:

| Mode | Permitted offset values |
|------|------------------------|
| `NO_OFFSET` (default) | Offset must be 0; non-zero offset is rejected at the session layer |
| `POSITIVE_ONLY` | Offset must be >= 0; negative offset rejected at the session layer |
| `ANY_OFFSET` | Any signed integer offset is permitted |

Offset is expressed in whole ticks of the instrument's configured `tick`; there is no separate peg tick and no default (ADR 046 retired `market.matching.peg.default-tick-size`, which start-up now refuses). A non-integer-tick offset (i.e., an offset value that is not a multiple of the instrument's tick when converted to fixed-point price units) is rejected at the session layer with `OrdRejReason=0`, `Text="Peg offset must be a whole number of ticks"`.

When `NO_OFFSET` is active and an order specifies a non-zero offset, the session layer rejects with `OrdRejReason=11`, `Text="Peg offset not permitted in NO_OFFSET mode"`.

When `POSITIVE_ONLY` is active and a negative offset is specified, the session layer rejects with `OrdRejReason=11`, `Text="Negative peg offset not permitted in POSITIVE_ONLY mode"`.

### Rule PEG-3 — Price Cap (Optional)

A peg order may carry an optional limit price cap:

- For a buy peg, the cap is a **maximum effective price**: the order never reprices above the cap. If the computed pegged price would exceed the cap, the order rests at the cap price.
- For a sell peg, the cap is a **minimum effective price**: the order never reprices below the cap. If the computed pegged price would fall below the cap, the order rests at the cap price.

When the effective price is constrained by the cap, the order behaves as a standard limit order at the cap price until the reference price moves such that the uncapped computed price no longer breaches the cap.

The price cap is validated at submission using the same tick-size and absolute price bound rules as a regular limit price (Rules P-1 and P-2 in Feature 004). The price cap is not validated against the current reference price at submission; it is a ceiling/floor on future repriced values only.

A price cap of zero (absent) means no cap applies.

### Rule PEG-4 — Supported TimeInForce Values

Peg orders support the following TimeInForce values:

| TimeInForce | Meaning on a peg order |
|-------------|------------------------|
| `Day` | Active for the current trading session; cancelled at market close |
| `GTC` | Treated identically to `Day` in this single-session market; cancelled at market close |
| `GTD` | Expires (`ExecType=C`) at its `ExpireDate`/`ExpireTime`, or at the market close of its last trading day if that comes first; stays in the book overnight while its expiry is at or after the next open (F-004 Rule TIF-2) |

The session layer rejects a peg order carrying `TimeInForce=IOC` or `TimeInForce=FOK` with `OrdRejReason=0`, `Text="Peg orders do not support IOC or FOK"`.

### Rule PEG-5 — Incompatible Order Types

The following order types are incompatible with peg orders:

| Order Type | Compatibility | Rejection reason |
|------------|---------------|-----------------|
| Market order | Incompatible | Market orders have no limit price and no resting intent |
| IOC | Incompatible | Covered by Rule PEG-4; IOC has no resting intent |
| FOK | Incompatible | Covered by Rule PEG-4; FOK has no resting intent |
| Stop | Incompatible | Stop orders rest in the stop list, not the order book; the peg repricing model requires a book position |
| Limit | Compatible | Peg orders are limit orders with dynamic price maintenance |
| Stop-Limit | Incompatible | Stop-limit orders rest in the stop list before triggering; peg semantics cannot apply while the order is in the stop list |

The session layer rejects any `NewOrderSingle` that combines a peg type with an incompatible order type, using `OrdRejReason=11`, `Text="Peg not supported for this order type"`.

**Compatibility with iceberg orders:** A peg order may simultaneously be an iceberg order. The two modifiers are independent. The displayed clip rests in the book at the current pegged price; the hidden reserve follows the same repricing logic. When a peg-iceberg order reprices, the displayed clip is repositioned and the hidden reserve is carried along unchanged in quantity terms. The new clip receives a new timestamp at the new price level per Rule PEG-9.

### Rule PEG-6 — Reference Price Definition per Peg Type

| Peg Type | Side | Reference price | Dormancy condition |
|----------|------|-----------------|--------------------|
| Primary (`BID_PEG`) | Buy | Best bid price | No best bid exists (buy side empty) |
| Primary (`ASK_PEG`) | Sell | Best ask price | No best ask exists (sell side empty) |
| Midpoint (`MID_PEG`) | Buy | `floor((best bid + best ask) / 2)` in ticks — rounded down | No best bid or no best ask |
| Midpoint (`MID_PEG`) | Sell | `ceil((best bid + best ask) / 2)` in ticks — rounded up | No best bid or no best ask |
| Market (`MARKET_PEG`) | Buy | Best ask price (contra-side) | No best ask; or computed effective price would cross or equal best ask (Rule PEG-11) |
| Market (`MARKET_PEG`) | Sell | Best bid price (contra-side) | No best bid; or computed effective price would cross or equal best bid (Rule PEG-11) |

The reference price is read from the instrument's current order book state at the moment of each repricing trigger. The reference price does not include the peg order itself — a primary buy peg's reference is the best bid among all other resting buy orders.

For a `BID_PEG` buy order that is currently the only resting bid, the book's best bid (excluding the peg order itself) is used. If no other bids exist, the reference is absent and the order becomes dormant (subject to the configured unavailability behavior per Rule PEG-10).

### Rule PEG-7 — Midpoint Rounding Rule

When the spread between the best bid and best ask is an odd number of ticks, the midpoint falls between two tick increments. The midpoint is rounded toward the passive side:

- A **buy** midpoint peg rounds **down** to the nearest tick (below the true midpoint, passive direction toward the bid side).
- A **sell** midpoint peg rounds **up** to the nearest tick (above the true midpoint, passive direction toward the ask side).

After applying the offset (Rule PEG-2) to the rounded midpoint reference price, the effective price is used as-is; no additional rounding is applied to the offset component because offsets are already validated as whole-tick values.

Example: best bid = 100.00, best ask = 100.03, tick size = 0.01. True midpoint = 100.015. Buy midpoint peg rounds down to 100.01; sell midpoint peg rounds up to 100.02.

### Rule PEG-8 — Repricing Trigger

The matching layer reprices all affected peg orders for an instrument whenever the best bid price or best ask price for that instrument changes. This is the same trigger condition that generates a `BookChanged` event and a `PriceReference` event.

Repricing occurs **synchronously** within the `InstrumentProcessor` after each book-changing operation, before the next command is processed. The sequence within a single book-changing operation is:

1. Apply the triggering operation (new order, fill, cancel, cancel/replace).
2. Identify all peg orders affected by the resulting best bid/ask change.
3. For each affected peg order, compute the new effective price (reference + offset, capped by price cap if present).
4. If the new effective price differs from the order's current price, reposition the order in the book at the new price level with a new timestamp (Rule PEG-9).
5. Emit a `BookChanged` event reflecting the final book state after all repricing is complete.

Repricing that itself causes a best bid/ask change (because the repositioned peg order becomes the new best) triggers a second pass of repricing for any peg orders whose reference was the original best. This cascade continues until no further best bid/ask changes occur. To prevent infinite loops, the maximum repricing cascade depth is bounded by `market.matching.peg.reprice-cascade-depth-limit` (default: 8).

### Rule PEG-9 — Time Priority on Reprice

When a peg order is repositioned to a new price level due to repricing, it is treated as a new arrival at that price level: it receives a new entry timestamp and is placed at the **tail** of the queue at its new price level.

This applies regardless of whether the price level existed before the reprice or is newly created. A peg order that reprices to a price level occupied by earlier-arriving resting limit orders will fill after those orders.

If a peg order reprices to the same price level it already occupies (because the reference price moved and then moved back, netting to no change), the order remains at its current position without re-queuing.

### Rule PEG-10 — Dormant State and Unavailability Behavior

A peg order is **dormant** when its reference price is unavailable (see dormancy conditions in Rule PEG-6). Dormant peg orders:

- Do not rest in the order book.
- Do not participate in matching.
- Do not appear in `BookChanged` market data.
- Retain all their peg metadata (peg type, offset, price cap) and are reactivated automatically when the reference price becomes available.

Dormancy behavior at submission is configurable via `market.matching.peg.unavailable-reference-action`:

| Mode | Behavior when reference price is unavailable at submission |
|------|------------------------------------------------------------|
| `REJECT` (optional) | The session layer checks the current reference price before forwarding the command. If the reference is absent (best bid absent for a bid peg, etc.), the order is rejected with `OrdRejReason=2`, `Text="Reference price unavailable for peg order"` |
| `ACCEPT_AND_HOLD` (default) | The order is accepted and acknowledged with `ExecType=New, OrdStatus=New`. It enters the dormant state immediately. It activates and is placed in the book when the reference price first becomes available |

When the reference price becomes available (e.g., the first opposing order creates a best bid), the dormant peg order is activated: the effective price is computed, the order is placed in the book at the tail of its price level with a new timestamp, and a repricing pass runs to ensure all peg orders are consistent.

In `REJECT` mode, the reference price check is performed in the session layer using the current `PriceReference` cache (the same cache used for the `BEST_OPPOSITE` price band check). This is a best-effort check: the reference may change between the session-layer check and matching-layer processing. If the reference is absent at matching time despite `REJECT` mode, the matching layer places the order in the dormant state as a safe fallback.

### Rule PEG-11 — Market Peg Crossing Prevention

A market peg order must never rest in the order book at a price that would cause it to immediately match against the opposite side.

For a **buy market peg**: if the computed effective price (best ask + offset, capped by price cap) is greater than or equal to the current best ask, the order is held **dormant** rather than placed in the book. It is not cancelled; it activates when the spread widens such that the computed effective price is strictly less than the best ask.

For a **sell market peg**: if the computed effective price (best bid + offset, capped by price cap) is less than or equal to the current best bid, the order is held dormant. It activates when the spread widens such that the computed effective price is strictly greater than the best bid.

This crossing prevention is re-evaluated on every repricing trigger. If a repriced market peg order would cross the opposite best, it is immediately moved to the dormant state (removed from the book without generating a fill).

A market peg order with no offset (the default when `NO_OFFSET` mode is active) is always dormant by this rule when the spread is zero ticks or when there is no spread. This is the expected behavior.

### Rule PEG-12 — Price Band Validation

Price band validation (Feature 004, Rule P-3) is applied to peg orders **only at submission**. The submitted price cap (Rule PEG-3), if present, is validated against the price band. If no price cap is specified, no price field is available for price band validation at submission (the effective pegged price is dynamic); the band check is therefore skipped for uncapped peg orders.

Once accepted, a peg order reprices freely as the reference price moves, without subsequent price band checks. The matching layer does not have access to the session layer's price band reference or band width.

### Rule PEG-13 — Behavior During Non-Continuous Phases

During non-continuous trading phases (PRE_OPEN, PRE_CLOSE, OPENING_AUCTION, INTRADAY_AUCTION collection and uncrossing, CLOSING_AUCTION, HALTED, SUSPENDED, POST_CLOSE), peg order behavior is controlled by `market.matching.peg.non-continuous-phase-action`:

| Mode | Behavior |
|------|----------|
| `HOLD_DORMANT` (default) | Peg orders are held dormant upon entry into a non-continuous phase (or at submission if submitted during such a phase). No repricing occurs. Best bid/ask changes during the phase do not trigger reprice passes for peg orders. When the instrument transitions back to `CONTINUOUS`, all dormant peg orders are reactivated: each computes its current effective price and is placed in the book per Rule PEG-10 activation semantics |
| `REJECT` | A `NewOrderSingle` for a peg order received while the instrument is in a non-continuous phase is rejected with `OrdRejReason=2`, `Text="Peg orders not permitted in current market phase"`. Peg orders already resting in the book (submitted during CONTINUOUS) when the instrument transitions to a non-continuous phase are moved to the dormant state for the duration and reactivated upon return to CONTINUOUS |

In `REJECT` mode, the phase check for peg orders is applied as step 9a in the pre-trade validation order (after the general market phase/order type compatibility check at step 9).

In `HOLD_DORMANT` mode, peg orders may be submitted during PRE_OPEN and PRE_CLOSE (where standard limit orders are accepted), but they rest dormant and do not match. This is consistent with standard limit orders resting without matching during those phases.

**Auction uncrossing interaction:** During auction uncrossing, the book is frozen. Peg orders that were activated and resting at their current effective price participate in the auction's uncrossing on equal terms with other resting limit orders. Repricing does not occur during the frozen book phase.

### Rule PEG-14 — Cancel/Replace on Peg Orders

An `OrderCancelReplaceRequest` on a peg order may modify any combination of: peg type, offset, price cap, total quantity (`OrderQty`), and display quantity (`DisplayQty` for peg-iceberg orders).

Validation rules at step 14a of the pre-trade validation order (after tick-size conformance):
- The new offset is validated against the configured `offset-mode` (Rule PEG-2).
- The new price cap, if present, is validated for tick-size conformance and absolute price bounds.
- The new peg type must be in the enabled types set.

Time-priority behavior on cancel/replace follows Feature 001, Rule 5 (the configured `cancel-replace-priority` mode). In both `RESET_ON_ANY_CHANGE` and `PRESERVE_ON_DECREASE_ONLY` modes:

- Any change to peg type, offset, or price cap constitutes a modification and results in the order being removed and re-inserted at the tail of its (possibly new) effective price level with a new timestamp. The preserve-on-decrease-only exemption applies only to pure quantity decreases with no peg parameter changes.
- A quantity-only decrease with no change to peg type, offset, or price cap follows the standard `PRESERVE_ON_DECREASE_ONLY` rule: queue position is preserved.

After a cancel/replace is processed, a repricing pass is run to compute the new effective price under the updated parameters.

### Rule PEG-15 — Market Data Representation

Peg orders appear in `BookChanged` events at their current effective pegged price. The pegged nature of an order is not exposed in market data. From the market data perspective, a peg order is indistinguishable from a regular limit order resting at the same price.

When a peg order reprices, the book changes in the same way as if a limit order at the old price were cancelled and a new limit order were placed at the new price. The `BookChanged` event emitted after repricing reflects the final book state after all peg order repositioning is complete. No separate "reprice" event type is defined.

For peg-iceberg orders, only the displayed clip quantity is included in the `BookChanged` aggregate per price level, consistent with Feature 023 Rule ICE-6.

### Rule PEG-16 — FIX Protocol Encoding

Peg orders are submitted via `NewOrderSingle` (MsgType=D) with the following additional fields:

| FIX Tag | Name | Type | Presence | Values / Notes |
|---------|------|------|----------|----------------|
| 1094 | `PegPriceType` | Integer (enum) | Required for peg orders | 2=`MidPricePeg` (MID_PEG), 4=`MarketPeg` (MARKET_PEG), 5=`PrimaryPeg` (BID_PEG for buy / ASK_PEG for sell). Absent or omitted means non-peg order |
| 211 | `PegOffsetValue` | Decimal / integer ticks | Optional | Signed integer number of ticks; absent or 0 means no offset. When `NO_OFFSET` mode is active, this field must be absent or 0 |
| 1096 | `PegLimitPrice` | Price | Optional | The price cap (Rule PEG-3). For buy peg: maximum effective price. For sell peg: minimum effective price. Absent means no cap |

**FIX 5.0 SP2 (T-0182):** pegs are not taken on FIX 5.0 SP2 order entry until #479. `OrdType (40) = P`, and every field of SP2's `PegInstructions` component, 1094 and 1096 among them, is refused on `D` and `G`. In SP2, 1096 is `PegSecurityIDSource`, and 1094 has other values than below. A peg entered on FIX 4.4 has reports with none of these fields on an SP2 session. FIX 4.4 and FIXP pegs do not change.

**FIX 4.4 note:** Tags 1094 and 211 are standard FIX 4.4 fields. Tag 1094 (`PegPriceType`) is a FIX 5.0 field backported to this deployment as a custom extension; it must be disclosed in FIX client certification documentation. Tag 1096 (`PegLimitPrice`) is also a FIX 5.0 extension used here as a custom field for the price cap.

The session layer maps `PegPriceType` values to internal peg type identifiers as follows:

| FIX `PegPriceType` | Internal peg type | Side constraint |
|--------------------|-------------------|-----------------|
| 5 (PrimaryPeg) | `BID_PEG` (buy) or `ASK_PEG` (sell) | Buy order → BID_PEG; Sell order → ASK_PEG |
| 2 (MidPricePeg) | `MID_PEG` | Either side |
| 4 (MarketPeg) | `MARKET_PEG` | Either side |

Any other `PegPriceType` value is rejected with `OrdRejReason=11`, `Text="Unsupported PegPriceType value"`.

Execution reports for peg orders echo `PegPriceType` (tag 1094), `PegOffsetValue` (tag 211, if non-zero), and `PegLimitPrice` (tag 1096, if present) to confirm the peg parameters accepted by the system.

### Rule PEG-17 — MatchingCommand Extension

The `MatchingCommand` is extended with three new fields to carry peg order parameters:

| Field | Type | Size | Notes |
|-------|------|------|-------|
| Peg type | Unsigned 8-bit integer | 1 byte | 0=NONE (non-peg), 1=BID_PEG, 2=ASK_PEG, 3=MID_PEG, 4=MARKET_PEG |
| *(padding)* | — | 3 bytes | Alignment |
| Peg offset | Signed 32-bit integer | 4 bytes | Signed integer ticks; 0 = no offset |
| Peg limit price (cap) | Signed 64-bit integer | 8 bytes | Fixed-point × 10⁹; 0 = no cap |

These fields extend the existing `MatchingCommand` layout. Non-peg orders carry `pegType=0`, `pegOffset=0`, `pegLimitPrice=0`.

The `MatchingCommand` total size increases by 16 bytes (1 byte peg type + 3 bytes padding + 4 bytes offset + 8 bytes cap = 16 bytes). The updated total is 88 bytes (72 bytes existing + 16 bytes peg extension).

**Cancel and CancelReplace commands** do not carry peg fields; the peg metadata is stored in `OrderState` and is not re-transmitted on modify or cancel commands. A `CancelReplace` command carries the new peg parameters only if the cancel/replace request changes them; if peg parameters are unchanged, they are omitted (set to 0) in the command and the matching layer retains the stored values.

### Rule PEG-18 — Cancellation at Market Close

Peg orders follow the same market-close cancellation rules as other resting orders. At market close:

- `Day` peg orders are cancelled with `ExecType=Cancelled`.
- `GTC` peg orders are cancelled at market close (same as Day, per domain model).
- `GTD` peg orders whose `ExpireDate`/`ExpireTime` is on or before the market close are cancelled with `ExecType=Expired`.

Dormant peg orders are cancelled at market close on the same basis as active peg orders. Being dormant is not a terminal state; the order is still open and subject to normal expiry.

---

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-PEG-01 | Buy primary peg submitted when best bid = 100.00: order rests at 100.00 in the book | Unit |
| AC-PEG-02 | Sell primary peg submitted when best ask = 101.00: order rests at 101.00 | Unit |
| AC-PEG-03 | After the best bid changes from 100.00 to 100.50, a resting buy primary peg is repriced to 100.50; it receives a new timestamp and is placed at the tail of the 100.50 level | Unit |
| AC-PEG-04 | Best bid changes twice (100.00 → 100.50 → 100.25); buy primary peg is at 100.25 after both repricings | Unit |
| AC-PEG-05 | Buy midpoint peg with best bid=100.00 and best ask=100.04 (tick=0.01): effective price = 100.02 (midpoint, no rounding needed) | Unit |
| AC-PEG-06 | Buy midpoint peg with best bid=100.00 and best ask=100.03 (odd spread): effective price = 100.01 (rounds down) | Unit |
| AC-PEG-07 | Sell midpoint peg with best bid=100.00 and best ask=100.03: effective price = 100.02 (rounds up) | Unit |
| AC-PEG-08 | Buy market peg with best ask=101.00 and offset=0: dormant (would cross at 101.00 >= best ask 101.00) | Unit |
| AC-PEG-09 | Buy market peg with best ask=101.00 and offset = -1 tick: effective price = 100.99 < best ask 101.00; order rests in book at 100.99 | Unit |
| AC-PEG-10 | Sell market peg with best bid=100.00 and offset=0: dormant (would cross at 100.00 <= best bid 100.00) | Unit |
| AC-PEG-11 | Buy primary peg with offset=+2 ticks (ANY_OFFSET mode, tick=0.01): reference=100.00, effective price=100.02 | Unit |
| AC-PEG-12 | Buy primary peg with NO_OFFSET mode and offset=+1 tick in the order: rejected at session layer with OrdRejReason=11 | Unit |
| AC-PEG-13 | Buy primary peg with POSITIVE_ONLY mode and offset=-1 tick: rejected with OrdRejReason=11 | Unit |
| AC-PEG-14 | Buy primary peg with offset that is not a whole-tick multiple: rejected with OrdRejReason=0 | Unit |
| AC-PEG-15 | Buy primary peg with price cap=100.50; reference moves to 100.75: order rests at cap 100.50, not 100.75 | Unit |
| AC-PEG-16 | Buy primary peg with price cap=100.50; reference moves to 100.25: order rests at 100.25 (below cap, cap not binding) | Unit |
| AC-PEG-17 | Peg order with TimeInForce=IOC: rejected at session layer with OrdRejReason=0 | Unit |
| AC-PEG-18 | Peg order with TimeInForce=FOK: rejected at session layer with OrdRejReason=0 | Unit |
| AC-PEG-19 | Peg order of type Market (OrdType=1): rejected with OrdRejReason=11 | Unit |
| AC-PEG-20 | Peg order of type Stop (OrdType=3): rejected with OrdRejReason=11 | Unit |
| AC-PEG-21 | Peg order of type StopLimit (OrdType=4): rejected with OrdRejReason=11 | Unit |
| AC-PEG-22 | Peg order with peg type not in enabled set: rejected with OrdRejReason=11 | Unit |
| AC-PEG-23 | ACCEPT_AND_HOLD mode: buy primary peg submitted when buy side is empty; acknowledged ExecType=New; order is dormant; when a bid appears, order activates and rests in book | Unit |
| AC-PEG-24 | REJECT mode: buy primary peg submitted when buy side is empty: rejected with OrdRejReason=2 | Unit |
| AC-PEG-25 | ACCEPT_AND_HOLD mode: midpoint peg submitted with no best ask; dormant; when both best bid and best ask exist, order activates at computed midpoint | Unit |
| AC-PEG-26 | Buy market peg that is resting; best ask moves down until computed effective price = best ask: order moves to dormant state without generating a fill | Unit |
| AC-PEG-27 | Dormant buy market peg; spread widens such that computed effective price < best ask: order activates and rests in book | Unit |
| AC-PEG-28 | Price band validation with capped peg: cap price submitted outside price band; rejected with OrdRejReason=3 at session layer | Unit |
| AC-PEG-29 | Uncapped peg: price band check skipped at submission; order accepted even if current reference price would be outside band | Unit |
| AC-PEG-30 | Repriced peg order appears at tail of new price level; an earlier-arrived regular limit order at that same price fills first | Unit |
| AC-PEG-31 | Repriced peg order to same price level: no re-queuing; position unchanged | Unit |
| AC-PEG-32 | HOLD_DORMANT mode: instrument transitions to PRE_OPEN; peg orders already in book are moved to dormant; instrument transitions to CONTINUOUS; peg orders reactivate at their current effective prices | Integration |
| AC-PEG-33 | REJECT mode: peg order submitted during PRE_OPEN: rejected with OrdRejReason=2 | Unit |
| AC-PEG-34 | Cancel/replace on peg order changes peg type: new peg type applied, order repriced using new reference, placed at tail of new level with new timestamp | Unit |
| AC-PEG-35 | Cancel/replace changes offset only (PRESERVE_ON_DECREASE_ONLY, no qty change): order re-inserted at tail (offset change is not a pure quantity decrease) | Unit |
| AC-PEG-36 | Cancel/replace decreases total qty only, no peg parameter changes (PRESERVE_ON_DECREASE_ONLY): queue position preserved | Unit |
| AC-PEG-37 | BookChanged event for instrument with peg order shows peg order at its current effective price; peg nature not disclosed | Unit |
| AC-PEG-38 | After reprice, BookChanged event reflects removal from old price level and addition at new price level | Unit |
| AC-PEG-39 | Peg-iceberg order: only displayed clip visible in BookChanged; hidden reserve follows same reprice | Unit |
| AC-PEG-40 | FIX NewOrderSingle with PegPriceType=5 (Buy side): accepted as BID_PEG | Unit |
| AC-PEG-41 | FIX NewOrderSingle with PegPriceType=5 (Sell side): accepted as ASK_PEG | Unit |
| AC-PEG-42 | FIX NewOrderSingle with unsupported PegPriceType value: rejected with OrdRejReason=11 | Unit |
| AC-PEG-43 | ExecutionReport for peg order echoes PegPriceType (tag 1094) and PegOffsetValue (tag 211) if non-zero | Unit |
| AC-PEG-44 | MatchingCommand for peg order carries pegType, pegOffset, pegLimitPrice in new fields; non-peg order carries all zeros | Unit |
| AC-PEG-45 | Day peg order cancelled at market close with ExecType=Cancelled | Integration |
| AC-PEG-46 | GTD peg order with past ExpireDate: cancelled at session layer before reaching matching with ExecType=Expired | Unit |
| AC-PEG-47 | Dormant peg order (no reference) cancelled at market close with ExecType=Cancelled | Integration |
| AC-PEG-48 | Reprice cascade: peg order A reprices to become new best bid; peg order B (BID_PEG) whose reference was the old best bid reprices to follow; cascade stops after stable state | Unit |
| AC-PEG-49 | Reprice cascade depth limit reached: remaining peg orders deferred; logged at WARN level; activates on next book-changing event | Unit |
| AC-PEG-50 | No crossed book after any sequence of peg repricings, cancels, and regular order operations | Property-based / fuzz |
| AC-PEG-51 | Buy primary peg fills normally when an aggressive sell order crosses its effective price | Unit |
| AC-PEG-52 | SMP applies to peg orders: peg order from same account as aggressor is subject to configured SMP mode | Unit |

---

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.matching.peg.enabled` | `true`, `false` | `false` | Master toggle for peg order support. When `false`, any order with a non-NONE peg type is rejected at the session layer with `OrdRejReason=11, Text="Peg orders not enabled"` |
| `market.matching.peg.enabled-types` | comma-separated list of `BID_PEG`, `ASK_PEG`, `MID_PEG`, `MARKET_PEG` | `BID_PEG,ASK_PEG,MID_PEG,MARKET_PEG` | Which peg types are accepted. Applies globally; per-instrument override via `market.instruments[*].peg.enabled-types`. When the master toggle is `false`, this setting is ignored |
| `market.matching.peg.offset-mode` | `NO_OFFSET`, `POSITIVE_ONLY`, `ANY_OFFSET` | `NO_OFFSET` | Controls the permissible signed offset range on peg orders |
| `market.matching.peg.unavailable-reference-action` | `ACCEPT_AND_HOLD`, `REJECT` | `ACCEPT_AND_HOLD` | Behavior when the reference price is unavailable at order submission |
| `market.matching.peg.non-continuous-phase-action` | `HOLD_DORMANT`, `REJECT` | `HOLD_DORMANT` | Behavior for peg orders during non-continuous trading phases |
| `market.matching.peg.reprice-cascade-depth-limit` | positive integer | `8` | Maximum depth of the repricing cascade triggered by a single book-changing operation. Prevents infinite loops when peg orders reference each other's prices |
| `market.instruments[*].peg.enabled-types` | same as global | (global fallback) | Per-instrument override for enabled peg types |

---

## Edge Cases

- **Primary peg order is the only bid**: When a buy BID_PEG order is the only resting bid, removing another order cannot change the best bid (there is no other bid to lose). However, if the peg order itself reprices and in doing so causes the best bid to change (e.g., moving from 100.00 to 100.50), other peg orders referencing the best bid must be repriced in the subsequent cascade pass.

- **Peg order vs. peg order reference**: Two BID_PEG orders cannot create a stable self-referential loop because each BID_PEG references the best bid among *all* resting buy orders including itself. The cascade depth limit (Rule PEG-8) provides a hard bound. After each cascade step the book either reaches a stable state or the depth limit fires.

- **Reprice moves peg to a price that immediately crosses the opposite best**: This can occur if the reference moves dramatically (e.g., a large sweep causes a new best ask that is below the current bid peg effective price). The peg order reprices to its new effective price; the resulting crossed state is resolved by the standard matching sweep within the same `InstrumentProcessor` operation. The peg order may fill immediately after repositioning.

- **Market peg with negative offset in POSITIVE_ONLY mode**: Rejected at submission. Market peg is the most aggressive peg type; negative offsets would increase the aggressiveness further; `POSITIVE_ONLY` mode prevents this.

- **Cancel/replace changes a peg order to a non-peg limit order**: Permitted. The order's peg metadata is cleared; from the matching layer's perspective it becomes a regular limit order at the price specified in the replace request.

- **Cancel/replace changes a regular limit order to a peg order**: Permitted. The replace request must include `PegPriceType` and optionally `PegOffsetValue` and `PegLimitPrice`. All peg validations (Rules PEG-1 through PEG-4) apply to the replace request.

- **Auction uncrossing with resting peg orders**: Peg orders that were active (resting in the book) when the instrument entered an auction phase participate in the uncrossing at their most recently computed effective price. Repricing does not occur during the frozen book phase. After the uncross, any surviving peg orders are repriced relative to the new book state.

- **HOLD_DORMANT during PRE_OPEN with peg orders**: A peg order submitted during PRE_OPEN in HOLD_DORMANT mode is accepted and placed in the dormant state. When the instrument transitions to CONTINUOUS (or through OPENING_AUCTION to CONTINUOUS), the peg order activates at its then-current effective price. The peg order does not participate in the opening auction even though it may have an effective price that crosses the uncrossing price at the time of the auction; this is because the activation occurs after the auction completes.

- **Midpoint peg with zero spread** (best bid = best ask): The midpoint equals the best bid (and best ask). The buy midpoint peg rounds down to the same price, the sell midpoint peg rounds up to the same price, meaning both bid and ask midpoint pegs would be placed at a price that equals the opposite best. A midpoint peg order must not be placed at a price that causes an immediate fill; the order is held dormant until the spread widens.

- **GTD peg order that has been dormant past its expire time**: The GTD expiry check runs at the configured expiry scan interval. A dormant GTD peg order is cancelled with `ExecType=Expired` at its expiry time regardless of whether a reference price exists.

- **Pool exhaustion with peg metadata**: Peg orders occupy an `OrderState` slot in the same pre-allocated pool as all other orders (Feature 001, Rule 11). The additional peg metadata (type, offset, price cap) is stored inline in `OrderState`. No separate pool is needed. The pool sizing formula from Feature 001 applies without modification.

- **Peg order partially filled, then repriced**: The peg order retains its `cumQty` and the repriced effective price applies only to the remaining `leavesQty`. Repricing does not affect already-executed fills.

- **Dormant peg order cancelled by cancel-on-disconnect**: A `CancelAll` command (Feature 008) cancels all resting orders including dormant peg orders. Dormant peg orders are cancelled with `ExecType=Cancelled, LeavesQty=0`.

- **Midpoint peg submitted when only one side of the book exists**: Reference is unavailable (Rule PEG-6); dormancy behavior applies per `unavailable-reference-action` config. The order is not priced using only the existing side; midpoint requires both sides.

---

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [001 — CLOB Matching Engine](../001-clob-matching-engine/requirements.md) | Peg orders rest in the CLOB order book and participate in price-time priority matching. Repricing reuses the book insertion/removal operations. Rule 5 (cancel/replace priority) governs time priority after repricing. Crossed-book invariant (Rule 10) must hold after every reprice pass |
| [002 — Order Lifecycle](../002-order-lifecycle/requirements.md) | Peg orders follow the standard order lifecycle state machine. The dormant state is an operational sub-state of `New`; it does not introduce new FIX `OrdStatus` values. Cancel/replace and fill tracking apply normally |
| [004 — Pre-Trade Checks](../004-pre-trade-checks/requirements.md) | Session layer validates peg type, offset mode, price cap, and TimeInForce before forwarding MatchingCommand. Peg-specific checks are inserted at steps 1a, 9a, 9b, and 14a in the validation order. Price band check (Rule P-3) applies to the price cap field at submission |
| [007 — Stop Order Trigger](../007-stop-order-trigger/requirements.md) | Stop orders are incompatible with peg orders (Rule PEG-5). No interaction. Triggered stop orders do not activate peg repricing beyond the standard BookChanged trigger path |
| [016 — Market Phases and Auctions](../016-market-phases-auctions/requirements.md) | Non-continuous phases (HALT, PRE_OPEN, auctions) affect peg order activity per Rule PEG-13. Auction uncrossing interacts with resting peg orders per the HOLD_DORMANT reactivation semantics |
| [023 — Iceberg Orders](../023-iceberg-orders/requirements.md) | A peg order may simultaneously be an iceberg order (Rule PEG-5). The two modifiers are independent. Repricing applies to the entire order (displayed clip + hidden reserve); only the displayed clip is visible in market data (Rule PEG-15) |
| [024 — Minimum Quantity Orders](../024-minimum-quantity-orders/requirements.md) | A peg order may carry a MinQty constraint. The two modifiers are independent. MinQty is stored in `OrderState` and evaluated at match time per Feature 024 rules, unchanged by repricing |
| [006 — Market Data](../006-market-data/requirements.md) | Peg orders appear in BookChanged events at their current effective price. Repricing generates BookChanged events. The market data layer has no knowledge of peg metadata; it processes BookChanged events identically to those produced by regular order operations |
| [008 — Cancel-on-Disconnect](../008-cancel-on-disconnect/requirements.md) | CancelAll cancels all resting orders, including dormant peg orders, per standard cancel semantics |
| [009 — Persistence/Recovery](../009-persistence/requirements.md) | OrderState snapshot must include peg metadata (type, offset, price cap, dormant flag). Recovery must restore all peg orders, both active and dormant, and run a full repricing pass after the book is reconstructed to ensure effective prices are consistent with the recovered book state |
