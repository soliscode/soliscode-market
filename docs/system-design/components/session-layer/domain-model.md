# Session Layer — Domain Model

> Component-specific domain concepts, entities, and state.

---

## 1. Entities

### Order Identity

| Field | Type | Description |
|-------|------|-------------|
| `orderId` | long | Internal monotonic identifier assigned by session layer, used by matching layer; never exposed to FIX clients; upper 16 bits = `sessionId`, lower 48 bits = per-session counter |
| `clOrdId` | String | Client's identifier for this order (FIX tag 11); must be unique within a session among active (non-terminal) orders; changes with each cancel/replace |
| `origClOrdId` | String | The `clOrdId` being cancelled or replaced (FIX tag 41); used to look up the existing order |
| `sessionId` | int | Upper 16 bits of `orderId`; allows the matching layer to recover the session from any order identity without extra metadata. Allocated from a wrapping 16-bit counter; on wrap, values still active in the live session map or `PendingCancelAll` registry are skipped |
| `instrumentId` | int | Integer identifier for an instrument symbol; `FIXTranslator` maps FIX `Symbol` (tag 55) to `instrumentId` |

**Invariants:**
- `orderId` upper 16 bits always equal the owning `sessionId`
- `clOrdId` must be unique within a session among active (non-terminal) orders
- `sessionId` allocation skips values still active in the live session map or `PendingCancelAll` registry on wrap

### OrderContext

The `OrderContext` holds all session-level fields that the session layer needs to construct FIX execution reports. The matching layer never sees these fields.

| Field | Type | Description |
|-------|------|-------------|
| `clOrdId` | String (FIX tag 11) | Current client order identity |
| `sessionId` | int | Internal; identifies the FIX session |
| `instrumentId` | int | Internal; numeric symbol identifier |
| `side` | Side (FIX tag 54) | Buy or sell |
| `orderQty` | long (FIX tag 38) | Original order quantity |
| `price` | long (FIX tag 44) | Limit price (0 for market orders) |
| `cumQty` | long (FIX tag 14) | Total filled quantity to date |
| `cumNotional` | long | Internal; used to compute `avgPx` |
| `leavesQty` | long (FIX tag 151) | Remaining open quantity |
| `status` | OrdStatus (FIX tag 39) | Current `OrdStatus` |
| `account` | String (FIX tag 1) | Client account (for SMP and audit) |
| `text` | String (FIX tag 58) | Free text from the original order |

**Invariants:**
- `OrderContext` is the authoritative source for all session-level fields
- The matching layer never sees `clOrdId`, account, text, or any FIX-specific fields

### Fill Tracking

Fill tracking fields are maintained in `OrderContext` in the session layer and updated from each incoming `MatchingEvent`.

| Field | Type | Description |
|-------|------|-------------|
| `cumQty` | long | Updated by each fill event: `cumQty += lastQty` |
| `cumNotional` | long | Updated by each fill event: `cumNotional += lastPx * lastQty` |
| `leavesQty` | long | Updated by each fill event: `leavesQty -= lastQty` |
| `avgPx` | long | Computed at report time: `cumNotional / cumQty` (fixed-point, rounded half up to 9 decimals; ADR 046) |

**Invariants:**
- `avgPx` is computed by `ExecutionReportBuilder` in the session layer from `cumNotional / cumQty`; it is never carried over the matching wire format

## 2. State Machines

Not yet documented.

## 3. Commands and Events

### Commands (Inbound)

Not yet documented.

### Events (Outbound)

Not yet documented.

## 4. Relationships

### OrderContextStore Indexing

The `OrderContextStore` maintains two maps (both session-thread-local):
- Primary: `orderId (long)` to `OrderContext`
- Secondary: `clOrdId (String)` to `orderId (long)`

On cancel/replace, both maps are updated atomically within the session thread.

The `clOrdId` to `orderId` index for **terminal** orders is retained for the session lifetime to correctly detect duplicate `clOrdId` reuse for active orders. The index can be pruned on session teardown.

| Local Entity | Relationship | External Entity | Notes |
|-------------|-------------|----------------|-------|
| `orderId` | references | Matching layer order identity | Session layer assigns; matching layer uses; upper 16 bits encode `sessionId` |
| `instrumentId` | references | System instrument registry | Mapped at startup from FIX `Symbol` (tag 55) |
| `OrderContext` | produces | FIX `ExecutionReport` | `ExecutionReportBuilder` translates `MatchingEvent` + `OrderContext` to FIX messages |
