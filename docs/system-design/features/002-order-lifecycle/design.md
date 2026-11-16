# Feature 002 — Order Lifecycle: Design

## Summary

The order lifecycle defines the set of valid order states, the transitions between them, the FIX execution reports emitted at each transition, and the rules governing order identity across cancels and cancel/replaces. The `OrderManager` (in `market-matching`) owns the authoritative matching-layer state for each order; the `OrderContext` (in `market-session`) holds the full session-layer fields needed to build FIX responses.

## Scope

**In scope:**
- Order states and their FIX OrdStatus / ExecType mappings
- Valid state transitions and the events that trigger them
- Order identity — `orderId`, `clOrdId`, `origClOrdId`, and how they evolve through cancel/replace
- Fill tracking — `cumQty`, `cumNotional`, `avgPx`, `leavesQty`
- Cancel request handling and `OrderCancelReject` scenarios
- Cancel/replace request handling
- Stop order lifecycle (accepted → resting in stop list → triggered → converted)
- Reject scenarios (validation failure before entry vs. post-entry)

**Out of scope:**
- CLOB matching algorithm and priority rules (see [../001-clob-matching-engine/](../001-clob-matching-engine/))
- Stop trigger price logic (see [../007-stop-order-trigger/](../007-stop-order-trigger/))
- IOC/FOK residual handling (see [../003-ioc-fok-orders/](../003-ioc-fok-orders/))
- FIX message field validation rules (see [../005-fix-session/](../005-fix-session/))
- Cancel-on-disconnect (see [../008-cancel-on-disconnect/](../008-cancel-on-disconnect/))

## Derivation Notes

<!-- Key decisions made during design, captured as a table. -->

This spec is derived directly from FIX Protocol 4.4 conventions and standard exchange order lifecycle practice. No design Q&A was required; the state machine, ExecType/OrdStatus mappings, and identity rules are all prescribed by the FIX specification. Note: ExecType numeric values changed between FIX 4.2 and FIX 4.4 (e.g. ExecType=5 is Replace in 4.4 vs. a different value in 4.2); the authoritative field values used in this system are documented in [api-contracts.md](../../system/api-contracts.md).

| Question | Answer | Rationale |
|----------|--------|-----------|
| PendingCancel / PendingReplace states | Not used in matching layer | Matching layer is synchronous FIFO; no asynchronous cancel processing; intermediate states add complexity with no benefit |
| `pendingReplace` flag in session layer | Used in `OrderContext` | The session layer does track an in-flight replace flag (distinct from FIX PendingReplace OrdStatus) to prevent a second modify from being forwarded to the matching queue before the first is confirmed |
| Stop trigger report | ExecType=New emitted before fills | Gives clients explicit visibility that the order has been activated; avoids confusion when fills arrive without a prior new acknowledgement |
| avgPx computation | Session layer only | Avoids floating-point on the matching thread; `cumNotional` is carried in `OrderContext`; matching layer sends only integer fields |
| clOrdId index retention | Retain for session lifetime | Prevents accidental reuse of an active order's recently-terminal clOrdId; memory cost is negligible |

## Implementation Approach

- `OrderManager` maintains a `LongHashMap<OrderState>` (keyed on `orderId`) with a pre-populated pool of `OrderState` objects (allocation-free after startup)
- `OrderContextStore` (session layer) maintains a `HashMap<Long, OrderContext>` and a `HashMap<String, Long>` (`clOrdId → orderId`); updated atomically within the session thread on cancel/replace
- `avgPx` is computed by `ExecutionReportBuilder` in the session layer from `cumNotional / cumQty`; never carried over the matching wire format
- `OrderCancelReject` is built and sent entirely in the session layer; no matching-layer involvement for validation-failure rejections
- `clOrdId → orderId` index for terminal orders is retained for the session lifetime; can be pruned on session teardown

## PendingReplace Flag

`OrderContext` carries a boolean `pendingReplace` field. This is a session-layer-only flag; it has no counterpart in the matching layer.

**Set:** When a `CancelReplaceRequest` passes validation and its `CancelReplace` command is written to the matching queue, `pendingReplace` is set to `true` on the `OrderContext`.

**Guard:** Before forwarding any subsequent `CancelReplaceRequest` or `CancelRequest` for the same order, the session layer checks `pendingReplace`. If `true`, it immediately returns `OrderCancelReject` (`CxlRejReason=3, OrderAlreadyInPendingStatus`) without writing anything to the matching queue.

**Cleared** when any of the following events arrives from the matching layer for that order:
- `ExecType=Replace` (5) — replace was applied; `clOrdId` in `OrderContext` is updated to the new value
- `ExecType=Fill` (2) — order fully filled before replace was processed; the replace was implicitly dropped by the matching layer
- `ExecType=Cancelled` (3) — order was cancelled
- `ExecType=Rejected` (4) — replace was rejected

Partial fills (`ExecType=PartialFill`) arriving while `pendingReplace=true` are processed normally (fill fields updated, ExecType=PartialFill report sent); the flag remains set.

## Fill-Arrives-Before-Replace-Confirmed Race

Because the matching queue is FIFO but the session thread and matching thread are decoupled, a fill can arrive at the session layer between the moment the `CancelReplaceRequest` is forwarded and the moment `ExecType=Replace` is received. The correct handling is:

1. Fill event arrives (`ExecType=PartialFill` or `ExecType=Fill`) while `pendingReplace=true` → process fill normally; emit ExecType=Trade report on the order's **last accepted** `clOrdId`, the one before the request, with no `origClOrdId` (T-0387, FIX 4.4 Volume 4, Appendix D). The session layer has already renamed the order to the request's `clOrdId` when it accepted the request (T-0219), so the report takes the id from the pending request, not the order's current one. The same holds for an `OrderCancelRequest` pending, and for every other report about the order until the request is confirmed (an unsolicited cancel or expiry, an order-status answer, the order's side of a drop-copy trade capture report).
2. If `ExecType=Fill` arrives: order is terminal; clear `pendingReplace`; the matching layer will subsequently either return `ExecType=Rejected` for the replace (order already filled) or the replace was the last command processed before the fill, in which case the fill is the terminal event. In either case the sequence is consistent.
3. `ExecType=Replace` arrives after a partial fill: clear `pendingReplace`; update `clOrdId` in `OrderContext`; emit `ExecType=Replace` report on the **new** `clOrdId`, with the old one as `origClOrdId`, and current fill state.

The client sees: fill report(s) on `oldClOrdId` → replace confirmation on `newClOrdId` (or `OrderCancelReject` on `newClOrdId` if the order was fully filled before the replace was processed).

A replace whose new terms cross the book fills as it is applied. The matching layer emits those fills before the `Replace` event and marks them as the replace's (the replaced order's side only, T-0387), so the session layer reports them on `newClOrdId`: fill report(s) on `newClOrdId` → replace confirmation on `newClOrdId`, with the fill state the sweep left.

## Data Flow

```mermaid
sequenceDiagram
    participant C as FIX Client
    participant SL as Session Layer
    participant ML as Matching Layer

    C->>SL: NewOrderSingle
    SL->>ML: MatchingCommand (submit)
    ML-->>SL: MatchingEvent (ExecType=New)
    SL-->>C: ExecutionReport (New)
    ML-->>SL: MatchingEvent (ExecType=Trade)
    SL-->>C: ExecutionReport (Fill)
    C->>SL: OrderCancelRequest
    SL->>ML: MatchingCommand (cancel)
    ML-->>SL: MatchingEvent (ExecType=Cancelled)
    SL-->>C: ExecutionReport (Cancelled)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Cancel of fully filled order | OrderCancelReject (CxlRejReason=0 "Too Late to Cancel") | Order is terminal; no further state changes allowed |
| Cancel of unknown clOrdId | OrderCancelReject (CxlRejReason=1 "Unknown Order") | Order not found in OrderContextStore |
| Cancel/replace with duplicate new clOrdId | OrderCancelReject | Prevents identity collision |
| Cancel/replace with new OrderQty < cumQty | OrderCancelReject | Would require "un-filling" which is not possible |
| Second cancel/replace while first in flight | OrderCancelReject (CxlRejReason=3) | Prevents ambiguous state if both succeed |

## Open Questions

None
