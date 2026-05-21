# Session Layer — Domain Model

## Order Identity

| Field | Owner | Meaning |
|-------|-------|---------|
| `orderId` | Session layer assigns; matching layer uses | Internal monotonic identifier; never exposed to FIX clients; upper 16 bits = `sessionId`, lower 48 bits = per-session counter |
| `clOrdId` | Client assigns (FIX tag 11) | Client's identifier for this order; must be unique within a session among active (non-terminal) orders; changes with each cancel/replace |
| `origClOrdId` | Client assigns (FIX tag 41) | The `clOrdId` being cancelled or replaced; used to look up the existing order |
| `sessionId` | Session layer assigns at Logon | Upper 16 bits of `orderId`; allows the matching layer to recover the session from any order identity without extra metadata. Allocated from a wrapping 16-bit counter; on wrap, values still active in the live session map or `PendingCancelAll` registry are skipped |
| `instrumentId` | Mapped at startup | Integer identifier for an instrument symbol; `FIXTranslator` maps FIX `Symbol` (tag 55) to `instrumentId` |

## OrderContext Record

The `OrderContext` holds all session-level fields that the session layer needs to construct FIX execution reports. The matching layer never sees these fields.

| Field | FIX tag | Description |
|-------|---------|-------------|
| `clOrdId` | 11 | Current client order identity |
| `sessionId` | — | Internal; identifies the FIX session |
| `instrumentId` | — | Internal; numeric symbol identifier |
| `side` | 54 | Buy or sell |
| `orderQty` | 38 | Original order quantity |
| `price` | 44 | Limit price (0 for market orders) |
| `cumQty` | 14 | Total filled quantity to date |
| `cumNotional` | — | Internal; used to compute `avgPx` |
| `leavesQty` | 151 | Remaining open quantity |
| `status` | 39 | Current `OrdStatus` |
| `account` | 1 | Client account (for SMP and audit) |
| `text` | 58 | Free text from the original order |

## Fill Tracking

Fill tracking fields are maintained in `OrderContext` in the session layer and updated from each incoming `MatchingEvent`.

| Field | Updated by | Formula |
|-------|-----------|---------|
| `cumQty` | Each fill event | `cumQty += lastQty` |
| `cumNotional` | Each fill event | `cumNotional += lastPx × lastQty` |
| `leavesQty` | Each fill event | `leavesQty -= lastQty` |
| `avgPx` | Computed at report time | `cumNotional / cumQty` (fixed-point, rounded to 4 decimal places) |

`avgPx` is computed by `ExecutionReportBuilder` in the session layer from `cumNotional / cumQty`; it is never carried over the matching wire format.

## OrderContextStore Indexing

The `OrderContextStore` maintains two maps (both session-thread-local):
- Primary: `orderId (long) → OrderContext`
- Secondary: `clOrdId (String) → orderId (long)`

On cancel/replace, both maps are updated atomically within the session thread.

The `clOrdId → orderId` index for **terminal** orders is retained for the session lifetime to correctly detect duplicate `clOrdId` reuse for active orders. The index can be pruned on session teardown.
