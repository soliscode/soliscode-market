# Feature 002 — Order Lifecycle: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §6 for related system-level success criteria: #1, #2, #4, #7.

---

## Rules

### Rule 1 — Order States

| OrdStatus (FIX tag 39) | Value | Meaning | Terminal? |
|------------------------|-------|---------|-----------|
| New | 0 | Order acknowledged; resting in book (limit) or stop list (stop/stop-limit) or pending match (market) | No |
| Partially Filled | 1 | One or more fills received; `leavesQty` > 0 | No |
| Filled | 2 | All quantity filled; `leavesQty` = 0 | Yes |
| Cancelled | 4 | Order cancelled by request or system action; may have non-zero `cumQty` | Yes |
| Expired | C | GTD order expired at its `ExpireDate`/`ExpireTime`; `leavesQty=0`; may have non-zero `cumQty` from prior partial fills | Yes |
| Rejected | 8 | Order rejected before entering any resting state | Yes |

`PendingCancel` and `PendingReplace` intermediate states are **not used**. The matching layer is single-threaded per instrument; cancel and cancel/replace commands are processed synchronously in FIFO order.

### Rule 2 — State Machine

```mermaid
stateDiagram-v2
    [*] --> Validation : NewOrderSingle received
    Validation --> REJECTED : validation failure (pre-entry)
    REJECTED --> [*]
    Validation --> NEW : valid
    NEW --> NEW : cancel/replace (ExecType=Replace)
    NEW --> PARTIALLY_FILLED : partial fill (ExecType=Trade)
    NEW --> FILLED : full fill (ExecType=Trade)
    NEW --> CANCELLED : cancel or system cancel
    NEW --> EXPIRED : GTD expiry (ExecType=Expired)
    PARTIALLY_FILLED --> FILLED : full fill (ExecType=Trade)
    PARTIALLY_FILLED --> CANCELLED : cancel (ExecType=Cancelled)
    PARTIALLY_FILLED --> EXPIRED : GTD expiry (ExecType=Expired)
    FILLED --> [*]
    CANCELLED --> [*]
    EXPIRED --> [*]

    REJECTED : REJECTED (terminal)
    FILLED : FILLED (terminal)
    CANCELLED : CANCELLED (terminal)
    EXPIRED : EXPIRED (terminal)
```

Notes:
- A `New` order that receives a cancel/replace stays in `New` (or `Partially Filled` if it already had fills) and the new `clOrdId` takes effect; the state does not change
- A `Filled` order cannot be cancelled or replaced; cancel/replace attempts produce an `OrderCancelReject`
- Stop orders start in `New` (resting in the stop list); when triggered, they are re-submitted internally as market or limit orders and continue from `New` through the normal matching path
- **Stop trigger produces a second `ExecType=New`:** Because FIX 4.4 has no `ExecType=Triggered (W)`, a stop order produces two `ExecType=New` reports: one at acceptance (`OrdType=Stop` or `StopLimit`) and one at trigger (`OrdType=Market` or `Limit`). The `OrdType` change signals the trigger. This is a `New → New` self-transition in the diagram above (see [api-contracts.md §ExecType](../../system/api-contracts.md) for full detail)

### Rule 3 — FIX ExecType and OrdStatus Per Event

Every state change produces exactly one `ExecutionReport` (MsgType=8):

| Event | ExecType (150) | OrdStatus (39) | Notes |
|-------|---------------|----------------|-------|
| Order accepted (no immediate fill) | `0` (New) | `0` (New) | Sent before matching attempt |
| Partial fill on aggressive order | `F` (Trade) | `1` (Partially Filled) | One report per fill event |
| Full fill on aggressive order | `F` (Trade) | `2` (Filled) | leavesQty=0 |
| Fill against resting order (partial) | `F` (Trade) | `1` (Partially Filled) | |
| Fill against resting order (final) | `F` (Trade) | `2` (Filled) | |
| Cancel by request | `4` (Cancelled) | `4` (Cancelled) | cumQty and leavesQty reflect state at cancellation |
| Cancel by system (IOC/FOK remainder, market no-liquidity, market close) | `4` (Cancelled) | `4` (Cancelled) | |
| GTD order expired | `C` (Expired) | `C` (Expired) | cumQty reflects any prior partial fills |
| Cancel/replace accepted | `5` (Replace) | current OrdStatus | OrdStatus reflects current fill state |
| Order rejected | `8` (Rejected) | `8` (Rejected) | |
| Stop order triggered (re-entry into book) | `0` (New) | `0` (New) | `OrdType` changes from `Stop`/`StopLimit` to `Market`/`Limit`; this change is the client's signal that the trigger occurred. Emitted before the converted order's matching sweep begins — always sent even if the triggered order immediately fills completely. Both reports share the same `OrderID` and `ClOrdID` |

**ExecType convention note:** This table uses FIX 4.4 symbolic values (`F=Trade`). The SBE encoding uses internal SBE numeric values (`1=PartialFill`, `2=Fill`) — never emitted on the FIX 4.4 wire — to distinguish partial from full fills. See the ExecType mapping table in [`api-contracts.md` §7](../../system/api-contracts.md) for the full FIX 4.4 ↔ SBE mapping.

**Stop order trigger note:** When triggered, an ExecType=New report is sent before matching, even if the triggered order immediately fills completely.

### Rule 4 — Order Identity

| Field | Owner | Meaning |
|-------|-------|---------|
| `orderId` | Session layer assigns; matching layer uses | Internal monotonic identifier; transmitted on the FIX wire only as its decimal string representation (tag 37 `OrderID`) — never sent as a raw binary integer; upper 16 bits = sessionId, lower 48 bits = per-session counter |
| `clOrdId` | Client assigns (FIX tag 11) | Client's identifier; must be unique within a session among active orders; changes with each cancel/replace |
| `origClOrdId` | Client assigns (FIX tag 41) | The clOrdId being cancelled or replaced; used to look up the existing order |

Identity rules:
1. `clOrdId` must be unique across all active (non-terminal) orders within a session. Reuse for an active order is a validation error.
2. On cancel/replace: `origClOrdId` is used to look up the existing order; if found and non-terminal, the order's `clOrdId` in `OrderContext` is updated to the new `clOrdId`.
3. On cancel: `origClOrdId` (tag 41) in the `OrderCancelRequest` is used to look up the order.
4. The raw binary `orderId` integer is never transmitted as binary; it is exposed to the client only as its decimal string representation in tag 37 (`OrderID`).

### Rule 5 — Fill Tracking

| Field | FIX Tag | Updated by | Formula |
|-------|---------|-----------|---------|
| `cumQty` | 14 | Each fill event | `cumQty += lastQty` |
| `cumNotional` | (internal) | Each fill event | `cumNotional += lastPx × lastQty` |
| `leavesQty` | 151 | Each fill event | `leavesQty -= lastQty` |
| `avgPx` | 6 | Computed at report time | `cumNotional / cumQty` (fixed-point, rounded half up to 9 decimals; ADR 046) |
| `lastPx` | 31 | Each fill event | From fill event |
| `lastQty` | 32 | Each fill event | From fill event |
| `transactTime` | 60 | Every execution report | Server-side UTC timestamp of the state change, set by `OrderManager` at report generation time; required (Y) per FIX 4.4 ExecutionReport spec |

`avgPx` is 0 on non-fill reports (New, Cancelled, Rejected).

### Rule 6 — Cancel Request Handling

A client submits `OrderCancelRequest` (MsgType=F) with `origClOrdId` of the order to cancel.

**Validation (session layer):**
1. `origClOrdId` (tag 41) must be present → `OrderCancelReject` if absent
2. `origClOrdId` must resolve to a known order → `OrderCancelReject` (CxlRejReason=1 "Unknown Order") if not found
3. The resolved order must not be in a terminal state → `OrderCancelReject` (CxlRejReason=0 "Too Late to Cancel") if terminal
4. `Symbol` (tag 55) must match the symbol on record → `OrderCancelReject` if mismatch

If validation passes, a `Cancel` command is sent to the matching layer.

**`OrderCancelReject` (MsgType=9)** is sent instead of `ExecutionReport` for any cancel rejection; carries `CxlRejResponseTo=1` (OrderCancelRequest).

### Rule 7 — Cancel/Replace Request Handling

A client submits `OrderCancelReplaceRequest` (MsgType=G) with `origClOrdId`, new `clOrdId`, and modified fields.

**Validation (session layer):**
1. `origClOrdId` must resolve to a known, non-terminal order → `OrderCancelReject` (CxlRejResponseTo=2)
2. New `clOrdId` must not already be in use for an active order → `OrderCancelReject`
3. `Symbol` must match → `OrderCancelReject`
4. At least one modifiable pricing field or quantity must differ from current values → `OrderCancelReject`. For limit and stop-limit orders: at least one of `Price`, `StopPx` (if applicable), or `OrderQty` must differ. For plain stop orders: at least one of `StopPx` or `OrderQty` must differ (`Price` is not a modifiable field for plain stop orders and is not considered for this check)
5. New `OrderQty` must be ≥ `cumQty` → `OrderCancelReject`
6. `OrderContext.pendingReplace` must be `false` → `OrderCancelReject` (`CxlRejReason=3, OrderAlreadyInPendingStatus`, `CxlRejResponseTo=2`) if a replace is already in flight; command is **not** forwarded to the matching queue
7. If `OrdType` (tag 40) is present in the request, it must match the original order's `OrdType` → `OrderCancelReject (CxlRejReason=99, Text="OrdType cannot be changed via cancel/replace")`
8. A cancel/replace against an `OrdType=Stop` order that includes `Price` (tag 44) is rejected — plain stop orders have no limit price; the `Price` field in such a request is either a spurious OMS field or an implicit type-change attempt → `OrderCancelReject (CxlRejReason=99, Text="Price field is not valid for OrdType=Stop orders")`

**As built (T-0219, ADR-038).** Items 1, 2, 3, 5, 6 and 7 are enforced by the session layer and answered with `OrderCancelReject`; the order is left exactly as it was. "Non-terminal" in item 1 includes an order that was cancelled, expired or rejected (`CxlRejReason=0`). Item 5 is stricter than written: the new `OrderQty` must be **above** `cumQty` (equal would leave nothing to rest). Items 5 and 7 are repeated in the matching engine for a request that races a fill, and the matching engine also refuses a request for an order it no longer holds; the session turns each such refusal into an `OrderCancelReject` and undoes the rename. A cancel pending for the order also yields `CxlRejReason=3`. Items 4 and 8 are **not implemented**.

Rule 6 also applies to `OrderCancelRequest` targeting an order with `pendingReplace=true`: return `OrderCancelReject` (`CxlRejReason=3`, `CxlRejResponseTo=1`).

**Response on success:** `ExecutionReport` with `ExecType=5` (Replace) and `OrdStatus` reflecting current fill state. The matching layer confirms the replace by returning `ExecType=Replace` (5) in the `MatchingEvent`; the session layer then clears `pendingReplace` and updates `clOrdId` in `OrderContext` before emitting the `ExecutionReport`.

### Rule 8 — Stop Order Lifecycle

1. **Acceptance:** Validated and acknowledged with `ExecType=New, OrdStatus=New`. Order placed in the stop list (not the CLOB book).
2. **Resting:** No further reports while resting in the stop list. Remains in `OrdStatus=New`. Cancel requests are valid.
3. **Trigger:** When the last trade price crosses the stop price, the stop list converts the order to a market (stop) or limit (stop-limit) order and re-submits it internally on the matching thread.
4. **Re-entry report:** Before matching the triggered order, an `ExecType=New, OrdStatus=New` report is emitted.
5. **Matching:** The triggered order proceeds through the normal matching path.
6. **Cancellability after trigger:** If a triggered stop-limit order rests in the book, it can still be cancelled.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-OL-01 | New limit order receives ExecType=New, OrdStatus=New before any match | Unit |
| AC-OL-02 | Partial fill produces ExecType=Trade, OrdStatus=Partially Filled with correct cumQty, leavesQty, lastPx, lastQty, avgPx | Unit |
| AC-OL-03 | Final fill produces ExecType=Trade, OrdStatus=Filled with leavesQty=0 | Unit |
| AC-OL-04 | Cancel of resting order produces ExecType=Cancelled, OrdStatus=Cancelled | Unit |
| AC-OL-05 | Cancel of partially filled order produces ExecType=Cancelled with correct cumQty retained | Unit |
| AC-OL-06 | Cancel of fully filled order produces OrderCancelReject (CxlRejReason=0) | Unit |
| AC-OL-07 | Cancel of unknown clOrdId produces OrderCancelReject (CxlRejReason=1) | Unit |
| AC-OL-08 | Cancel/replace changing price produces ExecType=Replace, OrdStatus matches current fill state | Unit |
| AC-OL-09 | Cancel/replace with duplicate new clOrdId produces OrderCancelReject | Unit |
| AC-OL-10 | Cancel/replace with new OrderQty < cumQty produces OrderCancelReject | Unit |
| AC-OL-11 | Stop order accepted with ExecType=New; trigger produces second ExecType=New then fill reports | Unit |
| AC-OL-12 | Stop order cancel before trigger succeeds with ExecType=Cancelled | Unit |
| AC-OL-13 | AvgPx is computed correctly across multiple fills at different prices | Unit |
| AC-OL-14 | No state transition emits more than one ExecutionReport per event | Unit |
| AC-OL-15 | Rejected order (unknown symbol) produces ExecType=Rejected; no further reports | Unit |
| AC-OL-16 | Second cancel/replace while first is in-flight produces OrderCancelReject (CxlRejReason=3); original replace completes normally and ExecType=Replace is emitted on confirmation | Unit |
| AC-OL-17 | Cancel request while replace is in-flight produces OrderCancelReject (CxlRejReason=3) | Unit |
| AC-OL-18 | Partial fill arriving while replace is in-flight produces ExecType=PartialFill report; subsequent ExecType=Replace confirmation produces ExecType=Replace report on new clOrdId | Unit |
| AC-OL-19 | Full fill arriving before replace is processed produces ExecType=Fill report; no ExecType=Replace report is subsequently emitted | Unit |
| AC-OL-20 | Cancel/replace against an `OrdType=Stop` order that includes `Price` (tag 44): `OrderCancelReject (CxlRejReason=99)` returned; order unchanged | Unit |
| AC-OL-21 | Cancel/replace that includes an `OrdType` tag mismatching the original order's type: `OrderCancelReject (CxlRejReason=99)` returned; order unchanged | Unit |
| AC-OL-22 | A registered GTD order whose `ExpireAt` is reached while the matching layer is online produces an `ExecType=Expired` (FIX `150=C`) report at expiry time | Unit |
| AC-OL-23 | GTD expiry dispatches a per-order `Cancel` (commandType=2) addressed to the specific `(sessionId, instrumentId, orderId)` — **not** a CancelAll for the session — so unrelated orders on the same session are unaffected | Unit |
| AC-OL-24 | Multiple GTD orders registered out of expiry-time order are dispatched in monotonic expiry-time order | Unit |
| AC-OL-25 | A GTD order cancelled before its expiry is removed from the expiry monitor (`unregister`) so no redundant cancel is dispatched at expiry time | Unit |
| AC-OL-26 | A GTD order registered with `ExpireAt` already in the past is dispatched immediately at the next monitor wakeup | Unit |
| AC-OL-27 | A GTD order with `ExpireAt` in the past at submission time is rejected at the session layer with `ExecType=Rejected` and a "GTD expiry is in the past" reason in tag 58 (validator step 8) | Unit |
| AC-OL-28 | Cancel/replace whose new price crosses the opposite book sweeps the resting liquidity, emits `ExecType=Trade` for each matched fill, and emits `ExecType=Replace` carrying the post-sweep `cumQty`/`leavesQty`. The replacement's residual (if any) rests at the new price | Unit + System[^ol-28] |
| AC-OL-29 | Cancel/replace that flips `Side` (e.g. BUY→SELL) is rejected at the session layer with `OrderCancelReject` and reason "Side cannot be changed on cancel/replace" | Unit + System[^ol-29] |
| AC-OL-30 | Cancel of a stop order that is still resting on the `StopList` (pre-trigger) is acknowledged with `ExecType=Cancelled` and removed from the stop list | Unit[^ol-30] |

[^ol-28]: Verified by `OrderManagerCancelReplacePriceCrossTest` (matching unit) and `OrderCancelReplaceSystemTest.cancelReplacePriceUp_crossesBookAndFills` (system). The Phase 3 fix to `ClobMatchingEngine.processCancelReplace` (post-sweep cumQty in `emitReplaceEvent`) was driven by the unit test.
[^ol-29]: Verified by `FIXTranslatorCancelReplaceTest.should_reject_when_sideChanged` (session unit) and `OrderCancelReplaceSystemTest.cancelReplaceSideChange_rejected` (system).
[^ol-30]: Verified by `OrderManagerCancelReplaceStopOrderTest.cancelOfRestingStopOrder_emitsCancelled_andRemovesFromStopList`.

## Configuration

Feature 002 introduces no configuration keys of its own. The order state machine transitions
and FIX message mappings are FIX 4.4 protocol-prescribed and not configurable.

The following keys from other features govern aspects of order lifecycle behaviour:

| Key | Defined in | Effect |
|-----|-----------|--------|
| `market.session.clordid-dedup-window-hours` | Feature 009, P-16d | Retention period for TERMINAL OrderContext entries used by D-1 clOrdId duplicate detection; default 24 h |
| `market.session.order-context.snapshot-interval-seconds` | Feature 009, P-16b | Compaction trigger for 24/7 markets; controls OrderContextStore replay time on restart |
| `market.pre-trade.max-resting-orders` | Feature 004, Rule R-2 | Per-session cap on concurrent resting orders (default 1,000). T-0260: the per-firm and venue-wide caps are `max-firm-resting-orders` and `max-venue-resting-orders`; the venue-wide one (default `order-state-pool-size`) is what is checked against the OrderState pool |

## Edge Cases

- **GTD expiry during recovery:** If a GTD order's `ExpireDate`/`ExpireTime` passes while the matching layer is offline, it is expired on recovery per Feature 009 Rule P-20. The order receives `ExecType=Expired` before the Logon gate opens and is not present as a resting order in the recovered book.
- Cancel arrives simultaneously with last fill (race): Matching layer processes cancel after fill (FIFO queue); if already Filled, matching layer returns rejection event; session layer issues `OrderCancelReject` (CxlRejReason=0)
- Cancel/replace that changes only `OrderQty` to the already-filled quantity: `leavesQty` would become 0; treated as Filled; `ExecType=Trade, OrdStatus=Filled` (not a cancel/replace)
- Stop order cancel/replace to change trigger price: Accepted: updates the stop price and/or limit price in the stop list; sends `ExecType=Replace`
- Cancel/replace that increases quantity on a partially filled order (PRESERVE_ON_DECREASE_ONLY mode): Order loses queue position and is re-inserted at the tail of its price level
- Two cancel requests for the same order in rapid succession: Second arrives after first completes; order already terminal; session layer issues `OrderCancelReject` for the second request
- `clOrdId` reuse for a recently terminal order: Not permitted within the same session. Rule D-1 (Feature 004) prohibits reuse of a used `ClOrdID` for the entire session lifetime, even after the order reaches a terminal state (Filled or Cancelled). The prohibition resets only on `Logon` with `ResetSeqNumFlag=Y`.
- Second cancel/replace while first is in flight (`pendingReplace=true`): Session layer returns `OrderCancelReject` (`CxlRejReason=3`) immediately; command not forwarded to matching queue
- Cancel request while replace is in flight (`pendingReplace=true`): Session layer returns `OrderCancelReject` (`CxlRejReason=3`, `CxlRejResponseTo=1`) immediately; command not forwarded
- Partial fill arrives while replace is in flight: Fill processed normally on current `clOrdId`; `pendingReplace` flag remains set until replace result arrives
- Full fill arrives before replace is processed: Order becomes terminal; `pendingReplace` cleared; matching layer will return `ExecType=Rejected` for the in-flight replace (order not found / already filled); no `ExecType=Replace` report is emitted

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [001 — CLOB Matching Engine](../001-clob-matching-engine/) | Fill events from the matching engine drive state transitions |
| [003 — IOC and FOK Orders](../003-ioc-fok-orders/) | IOC/FOK orders have special residual handling within the lifecycle |
| [004 — Pre-Trade Checks](../004-pre-trade-checks/) | Pre-trade validation produces rejections before entry |
| [005 — FIX Session](../005-fix-session/) | FIX session layer manages OrderContext and translates FIX messages |
| [007 — Stop Order Trigger](../007-stop-order-trigger/) | Stop trigger re-submits orders through the lifecycle |
| [008 — Cancel-on-Disconnect](../008-cancel-on-disconnect/) | CoD triggers system cancellation of open orders |
