# Feature 007 — Stop Order Trigger: Requirements

> Design, tasks, and progress are [MISSING - NEEDS AUTHORING].
> Source: requirements F-08, F-09 from `docs/archive/design/01-overview.md`; TBD references in `docs/archive/design/feature-specs/02-order-lifecycle.md` §2.2.

---

## Stop Order Trigger Requirements

| ID | Requirement |
|----|-------------|
| F-08 | Stop orders rest in a stop list until the last trade price crosses the trigger price, then enter the book as a market order |
| F-09 | Stop-limit orders behave like stops but enter the book as a limit order at the specified limit price |

## Additional Context (from Order Lifecycle spec)

The stop order lifecycle (from [../../../archive/design/feature-specs/02-order-lifecycle.md](../../../archive/design/feature-specs/02-order-lifecycle.md) §2.10):

1. **Acceptance:** Validated and acknowledged with `ExecType=New, OrdStatus=New`. Placed in the stop list, not the CLOB book.
2. **Resting:** No further reports while resting. Remains `OrdStatus=New`. Cancel requests are valid.
3. **Trigger:** When the last trade price crosses the stop price, the stop list converts the order and re-submits it internally on the matching thread.
4. **Re-entry report:** Before matching the triggered order, `ExecType=New, OrdStatus=New` is emitted.
5. **Matching:** The triggered order proceeds through the normal matching path.
6. **Cancellability after trigger:** If a triggered stop-limit order rests in the book after partial fill, it can still be cancelled.

## Topology B/C Requirements (stop trigger behaviour in primary/standby roles)

| ID | Requirement |
|----|-------------|
| F-10 | Each stop order in the stop list has one of three states: `RESTING` (awaiting trigger), `TRIGGERED_PENDING` (trigger condition met, synthetic command not yet confirmed in sequencer log), or `REMOVED` (synthetic command applied or order cancelled) |
| F-11 | In the primary matching role, when a stop is triggered the stop is advanced to `TRIGGERED_PENDING`, a synthetic `MatchingCommand` is submitted to the sequencer, and the stop is advanced to `REMOVED` once that synthetic command's sequence number is applied from the log |
| F-12 | In the standby matching role, when a fill meets a stop's trigger condition the stop is advanced to `TRIGGERED_PENDING` and no synthetic command is submitted; the primary's synthetic command arrives in the sequencer log and advancing the stop to `REMOVED` when applied |
| F-13 | On lease acquisition (standby promoted to primary), any stops still in `TRIGGERED_PENDING` state have their synthetic commands submitted to the sequencer immediately before processing further log entries |
| F-14 | If the previous primary had already submitted a synthetic command for a `TRIGGERED_PENDING` stop before crashing, the `OrderManager` rejects the duplicate on arrival (the order is already in `Working` or a later state); the stop is advanced to `REMOVED` on the first successful application |
| F-15 | Planned handoff (primary releases lease at sequence N) guarantees no `TRIGGERED_PENDING` stops at promotion time: the primary fully processes all cascading stop triggers from commands up to N before releasing the lease |

## Key Design Questions (to resolve in design.md)

- Activation condition: "last trade price **crosses** the trigger price" — define crossing precisely for buy and sell stops (buy stop: `lastTradePx ≥ stopPx`; sell stop: `lastTradePx ≤ stopPx`)
- Trigger check timing: once after the full sweep completes, using `highPx`/`lowPx` (highest and lowest fill prices in the sweep) to capture stops triggered at intermediate price levels. Buy stops use `highPx`, sell stops use `lowPx`. **Resolved in design.md.**
- Cascading stops: multiple stops may trigger from the same sweep; all triggered stops are re-submitted in stop-list iteration order. **Cascade depth limit:** configurable via `market.matching.stop-cascade-depth-limit` (default `8`). When the limit is reached, remaining triggered stops are deferred — they stay in `RESTING` state and trigger naturally on the next qualifying fill. **Resolved in design.md.**
- Priority among triggered stops: **price-then-time** per side (buy stops: ascending stop price, FIFO within level; sell stops: descending stop price, FIFO within level). **Resolved in design.md.**
