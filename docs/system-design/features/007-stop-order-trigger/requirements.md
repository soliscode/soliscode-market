# Feature 007 — Stop Order Trigger: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Rules

### Rule F-08 — Stop Order Trigger

Stop orders rest in a stop list until the last trade price crosses the trigger price, then enter the book as a market order.

### Rule F-09 — Stop-Limit Trigger

Stop-limit orders behave like stops but enter the book as a limit order at the specified limit price.

### Rule F-10 — Stop Order States (Topology B/C)

Each stop order in the stop list has one of three states: `RESTING` (awaiting trigger), `TRIGGERED_PENDING` (trigger condition met, synthetic command not yet confirmed in sequencer log), or `REMOVED` (synthetic command applied or order cancelled).

### Rule F-11 — Primary Trigger Protocol

In the primary matching role, when a stop is triggered the stop is advanced to `TRIGGERED_PENDING`, a synthetic `MatchingCommand` is submitted to the sequencer, and the stop is advanced to `REMOVED` once that synthetic command's sequence number is applied from the log.

### Rule F-12 — Standby Trigger Protocol

In the standby matching role, when a fill meets a stop's trigger condition the stop is advanced to `TRIGGERED_PENDING` and no synthetic command is submitted; the primary's synthetic command arrives in the sequencer log and advancing the stop to `REMOVED` when applied.

### Rule F-13 — Failover Promotion

On lease acquisition (standby promoted to primary), any stops still in `TRIGGERED_PENDING` state have their synthetic commands submitted to the sequencer immediately before processing further log entries.

### Rule F-14 — Duplicate Command Idempotency

If the previous primary had already submitted a synthetic command for a `TRIGGERED_PENDING` stop before crashing, the `OrderManager` rejects the duplicate on arrival (the order is already in `Working` or a later state); the stop is advanced to `REMOVED` on the first successful application.

### Rule F-15 — Planned Handoff Guarantee

Planned handoff (primary releases lease at sequence N) guarantees no `TRIGGERED_PENDING` stops at promotion time: the primary fully processes all cascading stop triggers from commands up to N before releasing the lease.

## Additional Context (from Order Lifecycle spec)

The stop order lifecycle (from [../../../archive/design/feature-specs/02-order-lifecycle.md](../../../archive/design/feature-specs/02-order-lifecycle.md) S2.10):

1. **Acceptance:** Validated and acknowledged with `ExecType=New, OrdStatus=New`. Placed in the stop list, not the CLOB book.
2. **Resting:** No further reports while resting. Remains `OrdStatus=New`. Cancel requests are valid.
3. **Trigger:** When the last trade price crosses the stop price, the stop list converts the order and re-submits it internally on the matching thread.
4. **Re-entry report:** Before matching the triggered order, `ExecType=New, OrdStatus=New` is emitted. The `ExecType=New` re-entry event is written to the session outbound queue **before** the triggered order's `submit()` call is invoked; this guarantees that any fill reports produced by the triggered order's sweep are sequenced after the re-entry acknowledgement in the session layer's outbound queue. In `DEFERRED` mode this guarantee is upheld in the drain phase of each main-loop cycle: each stop's re-entry New is enqueued immediately before its `submit()` call. In `INLINE` mode the guarantee applies recursively: after each triggered stop's sweep completes, `checkTriggers()` is called once using the cumulative `highPx`/`lowPx` from that sweep; a depth-D+1 stop's re-entry `ExecType=New` is enqueued only after the depth-D stop's sweep is fully complete and before the depth-D+1 stop's `submit()` is invoked. In both modes, a FIX client always receives the complete fill sequence for depth-D before seeing the re-entry acknowledgement for any depth-D+1 stop. Example two-stop cascade: `New(A-re-entry) → Fill(A,…) → New(B-re-entry) → Fill(B,…)`.
5. **Matching:** The triggered order proceeds through the normal matching path.
6. **Cancellability after trigger:** If a triggered stop-limit order rests in the book after partial fill, it can still be cancelled.

## Key Design Questions (resolved in design.md)

- Activation condition: "last trade price **crosses** the trigger price" -- define crossing precisely for buy and sell stops (buy stop: `lastTradePx >= stopPx`; sell stop: `lastTradePx <= stopPx`)
- Trigger check timing: once after the full sweep completes, using `highPx`/`lowPx` (highest and lowest fill prices in the sweep) to capture stops triggered at intermediate price levels. Buy stops use `highPx`, sell stops use `lowPx`. **Resolved in design.md.** This post-sweep batching is the mechanism that enforces the recursive re-entry `ExecType=New` ordering guarantee (Additional Context §4). Incremental trigger checking (calling `checkTriggers()` per fill within a sweep) would violate the ordering guarantee by emitting re-entry New events for cascade stops mid-sweep.
- Cascading stops: multiple stops may trigger from the same sweep; all triggered stops are re-submitted in stop-list iteration order. The trigger mode is governed by `market.matching.stop-trigger-mode` (default `DEFERRED`). **Resolved in design.md.**

  **Trigger modes:**

  *`DEFERRED` (default):* `checkTriggers()` enqueues triggered stops into a pre-allocated `deferredStopsQueue` ring buffer (capacity = `order-state-pool-size`, backed by a `long[]` array of orderIds in priority order). The `InstrumentProcessor` main loop drains this queue before dequeuing each subsequent inbound command, processing up to `stop-trigger-batch-size` (default 10) stops per cycle. Each drained stop emits its `ExecType=New` re-entry report and calls `submit()`, which may add further stops to the queue. There is no recursion and no cascade depth limit — the queue drains iteratively across cycles. This approach is consistent with CME Globex, ICE, NYSE Arca, LSE Turquoise, and Euronext, all of which defer triggered stops to the next matching cycle rather than processing them inline.

  *`INLINE` (legacy):* `checkTriggers()` submits triggered stops immediately and recursively on the matching thread. Bounded by `stop-cascade-depth-limit` (default 8) and `stop-trigger-fan-out-limit` (default 50). Stops exceeding either limit are deferred to `RESTING` and trigger naturally on the next qualifying fill. `stop-cascade-depth-limit` is only evaluated in `INLINE` mode.

  **Fan-out limit (both modes):** `stop-trigger-fan-out-limit` (default 50) caps the number of stops added to the deferred queue (or submitted inline) per `checkTriggers()` call at a single trigger price level. Stops beyond the cap remain in `RESTING` state and trigger naturally on the next qualifying fill.

  **Ordering guarantee (both modes):** The `ExecType=New` re-entry report is always enqueued to the session SPSC queue immediately before the triggered stop's `submit()` call, regardless of mode. In `DEFERRED` mode this happens in the drain phase of the main loop, not during the original fill's `checkTriggers()` call. The client-visible report sequence is identical to `INLINE` mode: `New(A-re-entry) → Fill(A,…) → New(B-re-entry) → Fill(B,…)`.

  **DEFERRED mode latency bound:** The matching-thread latency contribution of a stop cascade is bounded to `stop-trigger-batch-size × per-stop-cost` per inbound-command cycle. At the default `stop-trigger-batch-size=10` and ~5 µs/stop (thin book), this is **50 µs** per cycle — well within the N-01 1 ms p99 budget. If more than `stop-trigger-batch-size` stops are in the queue when a cycle begins, the remainder drain in the subsequent cycle (after one inbound command is processed). Unlike `INLINE` mode, excess cascade stops are not relegated to `RESTING`; they drain across subsequent cycles without requiring the market to re-cross the trigger price.

  **INLINE mode latency note:** With defaults (`stop-trigger-fan-out-limit=50`, `stop-cascade-depth-limit=8`), the worst-case inline burst is `fan-out-limit × cascade-depth-limit = 400 submit()` calls. At ~5 µs/call this adds **~2 ms** to matching-thread latency for the triggering fill event — exceeding the N-01 1 ms p99 budget. Operators using `INLINE` mode should satisfy: `fan-out-limit × cascade-depth-limit ≤ target_latency_µs ÷ estimated_submit_cost_µs`. Example: 200 µs budget at 5 µs/call → burst ≤ 40 → use `fan-out-limit=10, cascade-depth-limit=4`.

  **`getDeferredStopCount()` alert threshold:** Alert if `getDeferredStopCount() > 0` is sustained for more than 30 consecutive seconds. In `DEFERRED` mode, a brief non-zero reading is normal during active cascades; sustained non-zero indicates stops are accumulating faster than they drain (reduce `stop-trigger-fan-out-limit` or investigate order concentration). In `INLINE` mode, sustained non-zero indicates stops are being deferred because the trigger price level has not been re-crossed. `getDeferredStopCount()` decrements when a deferred stop is triggered or cancelled.

  | Config key | Default | Applies to |
  |------------|---------|-----------|
  | `market.matching.stop-trigger-mode` | `DEFERRED` | Both |
  | `market.matching.stop-trigger-fan-out-limit` | 50 | Both — caps additions per `checkTriggers()` call |
  | `market.matching.stop-trigger-batch-size` | 10 | `DEFERRED` only — stops drained per inbound-command cycle |
  | `market.matching.stop-cascade-depth-limit` | 8 | `INLINE` only — recursive depth limit |

- Priority among triggered stops: **price-then-time** per side (buy stops: ascending stop price, FIFO within level; sell stops: descending stop price, FIFO within level). **Resolved in design.md.**

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-ST-01 | Stop buy order triggers when `highPx >= stopPx` after a sweep | Unit |
| AC-ST-02 | Stop sell order triggers when `lowPx <= stopPx` after a sweep | Unit |
| AC-ST-03 | Triggered stop order converts to market order and enters the book | Unit |
| AC-ST-04 | Triggered stop-limit order converts to limit order at the specified limit price | Unit |
| AC-ST-05 | Two `ExecType=New` reports emitted: one at acceptance, one at trigger (with OrdType changing from Stop/StopLimit to Market/Limit) | Unit |
| AC-ST-06 | Triggered stop orders exempt from price-protection collar | Unit |
| AC-ST-07 | SMP applies to triggered stop orders identically to any other aggressive order | Unit |
| AC-ST-08 | Buy stops re-submitted in ascending stop price order, FIFO within level | Unit |
| AC-ST-09 | Sell stops re-submitted in descending stop price order, FIFO within level | Unit |
| AC-ST-10 | (`INLINE`) Cascade depth limit reached: remaining stops deferred to `RESTING`; warning logged | Unit |
| AC-ST-11 | Cancel/replace of resting stop order with StopPx change resets `entryNanos` | Unit |
| AC-ST-12 | Cancel/replace of resting stop order with quantity decrease only preserves `entryNanos` (PRESERVE_ON_DECREASE_ONLY mode) | Unit |
| AC-ST-13 | Topology B/C: standby does not submit synthetic command on trigger | Integration |
| AC-ST-14 | Topology B/C: failover promotion submits `TRIGGERED_PENDING` stops immediately | Integration |
| AC-ST-15 | Topology B/C: duplicate synthetic command rejected idempotently by OrderManager | Unit |
| AC-ST-16 | Topology A: `TRIGGERED_PENDING` state is transient and immediately advances to `REMOVED` | Unit |
| AC-ST-17 | `stop-trigger-max-notional` set: triggered stop where qty × triggerPrice > cap -> ExecType=Cancelled, OrdRejReason=3; counter incremented | Unit |
| AC-ST-18 | `stop-trigger-max-notional` set: triggered stop where qty × triggerPrice <= cap -> submitted normally | Unit |
| AC-ST-19 | `stop-trigger-max-notional=0` (default): all triggered stops submitted regardless of notional | Unit |
| AC-ST-20 | Cancel/replace of resting stop-limit order changing only LimitPx (no StopPx change, no quantity change) resets `entryNanos` in both priority modes (`PRESERVE_ON_DECREASE_ONLY` and `RESET_ON_ANY_CHANGE`) | Unit |
| AC-ST-21 | Fan-out limit reached at a single trigger price level: first N stops (per `stop-trigger-fan-out-limit`) submitted; remaining deferred to `RESTING`; warning logged | Unit |
| AC-ST-22 | (`INLINE`) Fan-out and cascade depth limits are independent: reducing fan-out below cascade depth limit does not suppress cascade deferral logging | Unit |
| AC-ST-23 | Cancel/replace of a triggered, partially-filled stop-limit order that is now resting as a limit order succeeds: `ExecType=Replace` emitted, order updated at its new position per the active cancel/replace priority mode | Unit |
| AC-ST-24 | In a depth-2 cascade (stop A triggers → A's fill triggers stop B): client receives reports in order `New(A-accept), New(A-re-entry), Fill(A,…), New(B-re-entry), Fill(B,…)`; no fill report for A appears after `New(B-re-entry)` | Integration |
| AC-ST-25 | (`INLINE`) With `stop-trigger-fan-out-limit=2` and `stop-cascade-depth-limit=3`, a cascade triggering the full 6-stop burst completes and the matching thread returns to the inbound queue; `getDeferredStopCount()` = 0 after cascade completes and no resting stops remain at the trigger level | Unit |
| AC-ST-26 | (`DEFERRED`) Triggered stop is added to `deferredStopsQueue` and not submitted inline; `ExecType=New` re-entry is emitted only during the drain phase of the next main-loop cycle | Unit |
| AC-ST-27 | (`DEFERRED`) With `stop-trigger-batch-size=2` and 5 stops triggered simultaneously, first 2 are drained and submitted in cycle 1; 1 inbound command is processed; remaining 3 drained across subsequent cycles | Unit |
| AC-ST-28 | (`DEFERRED`) Cascade depth 3 (stop A triggers B triggers C): all three stops are eventually submitted; no stops remain in `deferredStopsQueue` after cascade completes; no `stop-cascade-depth-limit` check is performed | Unit |
| AC-ST-29 | (`DEFERRED`) Client-visible report sequence for depth-2 cascade is `New(A-accept), New(A-re-entry), Fill(A,…), New(B-re-entry), Fill(B,…)` — same ordering as `INLINE` mode | Integration |
| AC-ST-30 | (`DEFERRED`) Fan-out limit reached: first `stop-trigger-fan-out-limit` stops added to `deferredStopsQueue`; remaining stay in `RESTING`; `getDeferredStopCount()` reflects only the RESTING-deferred stops, not the queue entries | Unit |
| AC-ST-31 | `stop-trigger-mode=INLINE` produces same fill sequence as `DEFERRED` for a single triggered stop with no cascade | Unit |
| AC-ST-32 | A buy stop-limit order entered via FIX `OrdType=4 (StopLimit)` rests in the stop list until the last trade price crosses StopPx, then emits a second `ExecType=New` execution report on the same `ClOrdID` with the original total quantity unchanged | Unit + System |
| AC-ST-33 | Cancelling a stop-limit order while it is resting in the stop list (before its trigger condition is met) succeeds: matching layer removes it from `StopList`, session layer emits `ExecType=Cancelled` on the cancel `ClOrdID` | Unit + System |
| AC-ST-34 | Stop list entries surviving an `OrderManager.reset(engine)` test reset are returned to the `StopEntryPool` so subsequent tests start with an empty stop list and a full pool | Unit |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.matching.stop-trigger-mode` | `DEFERRED`, `INLINE` | `DEFERRED` | Stop cascade execution mode. `DEFERRED`: triggered stops are enqueued to a pre-allocated ring buffer and drained iteratively between inbound commands (CME/ICE/LSE approach; bounds per-cycle latency to `stop-trigger-batch-size × per-stop-cost`). `INLINE`: triggered stops are submitted recursively on the matching thread (bounded by `stop-cascade-depth-limit` and `stop-trigger-fan-out-limit`; legacy mode). |
| `market.matching.stop-trigger-batch-size` | positive integer | 10 | (`DEFERRED` mode only) Maximum number of triggered stops drained from `deferredStopsQueue` per inbound-command cycle. Remaining stops drain in subsequent cycles. Has no effect in `INLINE` mode. |
| `market.matching.stop-cascade-depth-limit` | positive integer | 8 | (`INLINE` mode only) Maximum recursive `checkTriggers` depth per fill event before deferring remaining stops to `RESTING`. Has no effect in `DEFERRED` mode. |
| `market.matching.stop-trigger-fan-out-limit` | positive integer | 50 | (Both modes) Maximum number of stops added to the deferred queue (or submitted inline) per `checkTriggers` call at a single trigger price level. Stops beyond the cap remain in `RESTING` and trigger on the next qualifying fill. **(`INLINE` mode startup check)** At startup, if `stop-trigger-mode=INLINE` and `stop-trigger-fan-out-limit × stop-cascade-depth-limit > 200`, `MarketConfigValidator` emits a `WARN` log: `"INLINE stop cascade burst ceiling {N} exceeds recommended limit of 200 — consider DEFERRED mode or reducing fan-out/depth limits"`. The system starts normally; the WARN is advisory only. |
| `market.matching.order-pool-size` | positive integer | (deprecated alias) | **Deprecated alias** for `market.matching.order-state-pool-size`. Use `market.matching.order-state-pool-size` instead. Both keys are accepted for backward compatibility; `order-state-pool-size` takes precedence if both are present. For the canonical sizing formula (`N × R + S + margin`) see Feature 001 Rule 11. |
| `market.matching.cancel-replace-priority` | `PRESERVE_ON_DECREASE_ONLY`, `RESET_ON_ANY_CHANGE` | `RESET_ON_ANY_CHANGE` | Controls whether non-price modifications reset stop entry priority. Default matches Feature 001 (primary owner of this parameter). |
| `market.matching.stop-trigger-max-notional` | long (0 = disabled) | 0 | Optional matching-layer notional guard applied at trigger time. If set to a positive value, `checkTriggers()` computes `qty × triggerPrice` for each triggered stop before submission (using `highPx` for buy stops, `lowPx` for sell stops). If this estimate exceeds the cap, the stop is cancelled with `ExecType=Cancelled`, `OrdRejReason=3`, `Text="Triggered stop cancelled — notional cap exceeded at trigger time"`. This is an instrument-level guard; it does not replace session-layer N-1 but provides a coarse protection against runaway notional from stop-markets in thin books. |

## Edge Cases

- Multi-level buy sweep fills at ascending prices (e.g. 100, 102, 105): using `lowPx=100` for sell stops and `highPx=105` for buy stops ensures all stops that should have triggered during the sweep are captured
- (`INLINE`) Cascade depth limit reached: remaining triggered stops deferred to `RESTING` state; they trigger naturally on the next fill at or past the same price. In `DEFERRED` mode, no depth limit applies — excess stops drain across subsequent cycles without requiring a market re-cross.
- Stale deferred stops: if the market moves away from deferred stops' trigger levels before the next fill, those stops remain in `RESTING` indefinitely until the market trades at or past their trigger level again; `getDeferredStopCount()` gauge metric provides operator visibility
- **Triggered stop-market into empty book:** A triggered stop-market order submitted to an empty book (no resting orders on the opposite side) emits `ExecType=Cancelled` (not `ExecType=Rejected`) because the trigger-time `ExecType=New` report has already been emitted at trigger time. The order has already entered the active state; cancellation is the correct terminal report.
- **Deferred stop indefinite RESTING:** A deferred stop (one that was not submitted due to cascade depth limit or fan-out limit) remains in `RESTING` state indefinitely if the market never re-crosses its trigger level. This is by design — no timeout or expiry applies to deferred stops. Operators should monitor the `getDeferredStopCount()` gauge metric to detect abnormal accumulations.
- Pool exhaustion at runtime: matching thread logs ERROR and rejects the incoming stop submission; treated as a configuration bug (pre-trade Rule R-2 should prevent this). The triggered stop re-entry `submit()` call uses exactly the same pool-claim path as a new-order `submit()` and is subject to the same exhaustion policy — no separate pool or bypass is provided for triggered stops.
- Triggered stop-sell-short bypasses SS-2 (uptick rule) at trigger time: accepted limitation for v1; SS-2 was applied at original submission time
- SMP mode `CANCEL_AGGRESSIVE`: triggered order may be cancelled immediately upon re-entry if same-account resting orders exist on the opposite side
- Planned handoff: primary fully processes all cascading stop triggers before releasing the lease; no `TRIGGERED_PENDING` stops at promotion time
- Duplicate synthetic command from crashed primary: OrderManager rejects idempotently; stop advanced to `REMOVED`
- **Pre-trade bypass at trigger time:** Stop order re-entry at trigger time bypasses all pre-trade validation — including A-1 (authorization), WT-1 (wash trade prevention), N-3 (position limits), N-1 (notional cap), and all other pre-trade rules in Feature 004. The order was fully validated at original submission; re-running pre-trade at trigger time would create unpredictable rejections for orders that were valid when placed. If position limits, authorization, or wash-trade rules change between submission and trigger time, the triggered order proceeds regardless. The only matching-layer guard applied at trigger time is `stop-trigger-max-notional` (see Configuration table). This is an accepted design decision for v1.
- **Triggered stop-market into HOLD-mode book:** A triggered stop-market order that enters a book whose opposite side contains only held market orders (`market-order-no-liquidity=HOLD`) follows the same no-liquidity path as Feature 001 Rule R8: the held market orders are skipped (a market cannot fill against another market), and the configured no-liquidity action applies — the triggered stop-market is cancelled (`ExecType=Cancelled`). Note that the trigger-time `ExecType=New` has already been emitted, so cancellation (not rejection) is the terminal report. See [Feature 001 Rule R8](../001-clob-matching-engine/requirements.md) for the full held-market-order priority and collision semantics.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [001 -- CLOB Matching Engine](../001-clob-matching-engine/) | StopList uses same `SortedLongKeyMap` data structure and is owned by `InstrumentProcessor` |
| [002 -- Order Lifecycle](../002-order-lifecycle/) | Stop order lifecycle states (New, Working, terminal) governed by order state machine |
| [004 -- Pre-Trade Checks](../004-pre-trade-checks/) | Stop price sanity check (C-1) and SS-2 at submission time |
| [005 -- FIX Session](../005-fix-session/) | Stop-IOC and Stop-FOK rejection in session layer |
| [008 -- Cancel-on-Disconnect](../008-cancel-on-disconnect/) | CoD cancels resting stop orders |
| [012 -- Matching HA](../012-matching-ha/) | Topology B/C stop state machine (RESTING, TRIGGERED_PENDING, REMOVED) |
| [016 -- Market Phases and Auctions](../016-market-phases-auctions/) | Phase transitions determine when stop orders are accepted, retained, and triggered; auction uncross prices drive `checkTriggers`; see Market Phase Interactions section in design.md |
