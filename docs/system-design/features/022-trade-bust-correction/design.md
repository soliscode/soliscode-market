# Feature 022 — Trade Bust / Correction: Design

## Summary

Trade bust and correction are operator-only administrative operations that retroactively cancel or modify a previously executed fill. They enter the system through the admin layer (Feature 021), are sequenced by the sequencer for deterministic ordering relative to normal order flow, processed by the matching layer to apply order-state changes and order re-entry, and then handled by the session layer to produce execution reports, adjust risk accumulators, fan out drop copy, and emit audit records. The operation is off the critical order path in every respect: eligibility validation, execution report construction, risk adjustment, and drop copy fan-out all execute outside the matching hot path.

---

## Scope

**In scope:**
- Eligibility validation in the admin layer (Rules TB-3, TB-13, TB-18)
- `AdminCommand` extension with `BUST_TRADE` and `CORRECT_TRADE` command types (Rule TB-14)
- REST and FIX admin endpoints for bust and correction (Rule TB-15)
- Sequencer routing (Rules TB-16, AD-3, AD-11)
- Matching layer responsibilities: order-state mutation, `cumQty`/`leavesQty`/`OrdStatus` recomputation, order re-entry or book hold (Rules TB-4, TB-5)
- Session layer responsibilities: execution report construction with `ExecType=H`/`G` and `ExecRefID` (Rules TB-7, TB-8, TB-9), gap-fill for disconnected sessions (Rule TB-17)
- Risk accumulator adjustment in the session layer: `PositionStore` and `DailyVolumeStore` (Rule TB-12)
- Drop copy fan-out: `TradeCaptureReport` with `TradeReportTransType=1` (Cancel) or `2` (Replace) (Rule TB-10)
- Audit trail record in the audit layer (Rule TB-11)
- GTD expiry re-evaluation after a bust restores a working order (Rule TB-4 item 1)
- HALTED instrument handling: hold re-entered order until trading resumes (Rule TB-4, Edge Cases)
- Pending replace interaction (Edge Cases)
- `market.admin.bust-correction.enabled` feature flag (Configuration)
- Standby consistency: standby applies bust/correction at the same sequence position as primary (Rule TB-16)

**Out of scope:**
- Market data trade prints for busts or corrections — no negative trade or corrected-trade is published to market data subscribers (Rule TB-19). Book-changed events produced by order re-entry follow the normal path (Feature 001).
- Authentication of admin operators beyond CompID/bind-address (Feature 021 Rule AD-8)
- Retroactive acceptance of orders rejected due to a previously-breached risk limit (Rule TB-12 — only future headroom is restored)
- RFQ engine internals — RFQ fills are eligible under the same rules as CLOB fills (Rule TB-3), but no changes to the RFQ engine are required
- End-of-day clearing and settlement adjustments (Feature 029)
- GUI or CLI (REST and FIX admin are the only interfaces, Feature 021)

---

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Where does eligibility validation happen — admin layer or matching layer? | Admin layer, before the command is forwarded to the sequencer. | The admin layer already holds the fill record store and can reject early, saving a sequencer log entry for clearly invalid requests. The matching layer need not understand fill eligibility; it receives only pre-validated commands. Rule TB-13 codifies this split. |
| Where is the fill record store maintained? | In the admin layer (or a shared read-accessible store visible to admin). The session layer assigns and records `fillId`/`TradeReportID` at fill time; the admin layer queries this store for validation. | The fill record is created during normal fill processing in the session layer. The admin process needs read access to the fill record to validate existence, busted-status, and correction constraints. In Topology A this is an in-process map; in Topology B/C it is a persisted JDBC table written by the session layer async persistence path and read by the admin process. |
| How does the bust/correction command flow end-to-end? | Admin process validates → sends `AdminCommand(BUST_TRADE or CORRECT_TRADE)` to sequencer → sequencer appends to log → matching layer reads and applies order-state changes → matching layer emits a `BustCorrectionEvent` back to the session layer → session layer sends execution reports, adjusts risk accumulators, dispatches drop copy, and enqueues audit record. | This mirrors exactly the flow for other sequenced admin commands (Rule AD-3), ensuring deterministic ordering and standby consistency. |
| Does the matching layer need to be involved at all, or can the session layer handle everything? | Yes, the matching layer must be involved. | The matching layer is the sole owner of order state (`cumQty`, `leavesQty`, `OrdStatus`) and the order book. Re-inserting a previously-filled order into the book must happen on the matching thread that owns the instrument, to avoid concurrent writes. The session layer cannot safely mutate order-book state. |
| How is order state reconstructed after a bust? | The matching layer applies the bust command to the `OrderManager`'s order state record: it decrements `cumQty`, increments `leavesQty`, recomputes `OrdStatus`, and — if the order returns to a working state — re-inserts it into the order book at original price with a new time-priority position. | Single-threaded ownership of each instrument's book by `InstrumentProcessor` makes this safe without locking. The sequencer ensures bust commands cannot race with in-flight fills of the same order (Rule TB-16, TB-24). |
| How is `avgPx` recomputed? | `avgPx` is computed by the session layer from `cumNotional / cumQty` after applying the bust or correction's quantity/price delta. The matching layer sends back adjusted `cumQty` and `cumNotional` in the `BustCorrectionEvent`. | Consistent with the existing design (Feature 002 derivation note: avgPx computation is a session-layer concern to avoid floating-point on the matching thread). |
| How are drop copy reports generated for busts/corrections? | The session layer's existing `TradeCaptureReportBuilder` is extended to handle bust/correction events: it builds a `TradeCaptureReport` with `TradeReportTransType=1` or `2`, `OrigTradeReportID`, and corrected `LastPx`/`LastQty`, then hands it to `DropCopyDispatcher` for async fan-out. | Matches the existing drop copy architecture (Feature 017): same off-path delivery mechanism, same SPSC queues. |
| How is the audit trail record written? | The session layer enqueues an audit record (operator identity, fill identity, operation type, corrected values) to the same bounded async write buffer used by the audit layer (Feature 028). | Off-critical-path; no blocking on the session or matching thread. |
| How do position/daily-volume accumulators get reversed? | The session layer applies deltas to `PositionStore` and `DailyVolumeStore` after receiving the `BustCorrectionEvent`, using the same per-record lock already used for fill updates. For a bust the fill's contribution is subtracted; for a correction the original contribution is reversed and the corrected contribution is added. Clamping at zero handles values that predate accumulator history. | Consistent with Feature 018 design: accumulators are a session-layer concern, updated synchronously on the session thread upon receipt of a fill-related notification. |
| What happens when the order's session is disconnected? | The `ExecutionReport` (`ExecType=H` or `G`) is stored in the QFJ FileStore via the normal send path; the session layer delivers it via `ResendRequest` gap-fill on reconnect. `OrderContextStore` is updated regardless of session connectivity. | Rule TB-17; same mechanism used for all stored execution reports. |
| How is GTD expiry re-evaluated after a bust returns an order to working state? | The session layer checks the order's `ExpiryDate`/`ExpiryTime` from `OrderContext`. If expiry has passed, it emits an `ExecType=Cancelled` report instead of allowing re-entry. The cancellation command is forwarded to the matching layer so the order is removed from the book. | Rule TB-4 item 1; mirrors existing GTD expiry handling. |
| How does the admin layer validate that correction quantity does not exceed original order quantity on either side? | The fill record stored at fill time includes both the buy order identity and sell order identity along with their original `orderQty`. The admin layer reads these from the fill record store and applies the constraint before forwarding. | Rule TB-6; requires the fill record store to include original order quantities for both sides. |
| Feature flag (`market.admin.bust-correction.enabled=false`)? | Checked in the admin layer at request processing time, before any validation or sequencing. Returns `AdminResponse(INVALID_STATE, "Trade bust/correction disabled")` immediately. | Configuration; no sequencer log entry is produced. |

---

## Implementation Approach

### Fill Record Store

A fill record is created by the session layer at the time every fill execution report is dispatched. Each record holds:

- `fillId` (= `TradeReportID`) — unique identifier for the fill
- `execId` — the `ExecID` sent to participants (needed for `ExecRefID` in bust/correction reports)
- Fill price and quantity
- Buy order identity and original `orderQty` of the buy order
- Sell order identity and original `orderQty` of the sell order
- Busted flag and a reference to any replacement fill identity (for correction chains)
- Timestamp

In Topology A, the fill record store is an in-process map accessible to the admin component. In Topology B/C, the session layer's async persistence path writes fill records to a JDBC table (`market_fills`); the admin process queries this table for validation. This is a read of a non-hot-path table with no latency sensitivity.

### Command Routing

`BUST_TRADE` and `CORRECT_TRADE` follow the same routing path as other sequenced state-changing admin commands (Feature 021 Rule AD-3):

```
Admin process → Sequencer → Sequencer log → Matching layer (MdSbeInstrumentRouter → AdminCommandProcessor)
                                                                ↓
                                                         BustCorrectionEvent → Session layer
```

The admin process does not wait for the matching layer to apply the command; it receives the sequencer acknowledgement and returns to the operator.

### Validation Split

**Admin layer (before sequencer):**
- Feature flag check (`market.admin.bust-correction.enabled`)
- `fillId` existence check
- Busted-already check (Rule TB-18)
- Correction quantity > 0 (Rule TB-6)
- Correction price > 0 and conforms to tick size (Rule TB-6)
- Correction quantity does not exceed original `orderQty` on either side (Rule TB-6)
- No outstanding later bust/correction that is itself unresolved (Rule TB-3 item 3)

**Matching layer (after sequencing):**
- No additional eligibility re-validation needed (matching layer trusts the admin layer's pre-validation)
- The matching layer applies the state change and re-enters the order if appropriate
- If concurrent concurrent sequenced commands have invalidated the state since validation (e.g., two simultaneous busts of the same fill; the second arrives after the first was applied), the matching layer detects the inconsistency and emits a `BustCorrectionEvent` with a failure result rather than an `OK` result. The session layer propagates this failure back to the operator via a deferred admin notification channel or the async log (the operator's synchronous response from the admin process already received the sequencer ack; the failure is surfaced via metrics and logs).

### Matching Layer: Order State Mutations

The matching layer's `AdminCommandProcessor` handles `BUST_TRADE` and `CORRECT_TRADE`:

**Bust:**
1. Locate the fill record (by `fillId`) in the matching layer's fill index.
2. Locate both affected `OrderState` entries in `OrderManager`.
3. Decrement `cumQty` by the fill quantity on each order; increment `leavesQty` by the same amount.
4. Recompute `OrdStatus` for each order.
5. If an order's `OrdStatus` returns to working and the instrument is in an accepting trading state: re-insert the order into the order book at its original price. Time priority is reset to the current time (the order was absent from the book; there is no preserved priority).
6. If the instrument is in a non-accepting state (`HALTED`, `CLOSED`, etc.): hold the order in the session layer's pending queue via a `BustCorrectionEvent` with a `HELD_PENDING_RESUME` flag; the session layer re-submits the order as a `MatchingCommand (NewOrder)` when it receives the instrument-resumed notification.
7. If the order was `Cancelled` before the bust: do not re-enter; `leavesQty` remains zero; only `cumQty` is decremented.
8. Mark the fill as busted in the matching layer's fill index.
9. Emit a `BustCorrectionEvent` carrying the adjusted order state for both sides, the fill identity, and the operation type.

**Correction:**
1. Apply the bust of the original fill (steps 1–8 above).
2. Apply the corrected fill: increment `cumQty` by the corrected quantity and decrement `leavesQty` by the corrected quantity on each order. Record the corrected fill as a new fill entry in the fill index, linking it to the original fill identity.
3. Recompute `OrdStatus` for each order after the corrected fill.
4. Emit a `BustCorrectionEvent` carrying both the reversal of the original fill and the application of the corrected fill, including the new fill identity.

The matching layer does not produce a `BookChanged` event for the bust or correction itself. If order re-entry causes a book change (step 5 above), the matching layer emits a `BookChanged` event through the normal path (Rule TB-19).

### Session Layer: Execution Report Construction

Upon receiving a `BustCorrectionEvent`, the session layer:

1. Looks up `OrderContext` for each affected order identity.
2. For each affected order, assigns a new unique `ExecID` (different from the original fill's `ExecID`).
3. Constructs a FIX `ExecutionReport` with `ExecType=H` (bust) or `ExecType=G` (correction), populating all required fields per Rule TB-7 and TB-8, including `ExecRefID` (the original fill's `ExecID` from the fill record store).
4. Sends the execution report to the order-entry FIX session via the existing QFJ send path. If the session is disconnected, the QFJ FileStore retains the message for gap-fill.
5. Updates `OrderContext` fields: `cumQty`, `leavesQty`, `OrdStatus`, `cumNotional`.
6. Checks GTD expiry if the order returns to a working state; if expired, emits a subsequent `ExecType=Cancelled` report and forwards a cancel command to the matching layer.
7. Adjusts all five risk accumulators with the fill delta (reversal for bust; reversal + corrected contribution for correction) per Rule TB-12: `PositionStore` and `DailyVolumeStore` for both sides; `FirmPositionStore` and `FirmDailyVolumeStore` for participants with a non-zero `firmId`; `OpenOrderTracker` (and `FirmOpenOrderTracker` if applicable) incremented if the bust or correction causes an order to re-enter the book with a non-zero `leavesQty`. Values are clamped to zero if any delta would produce a negative result.
8. Constructs a `TradeCaptureReport` with `TradeReportTransType=1` or `2` and `OrigTradeReportID`, then offers it to `DropCopyDispatcher` for async fan-out.
9. Enqueues an audit record to the async write path.
10. Marks the fill as busted in the fill record store (sets the busted flag).

### ExecRefID Source

The `ExecRefID` field must reference the `ExecID` that was actually sent to the participant. The fill record store retains the `ExecID` of the original fill execution report. The session layer reads this from the fill record store when constructing the bust/correction execution report.

---

## Data Flow

```mermaid
sequenceDiagram
    participant OP as Operator
    participant ADM as Admin Process
    participant FRS as Fill Record Store
    participant SEQ as Sequencer
    participant ML as Matching Layer
    participant SL as Session Layer
    participant DC as Drop Copy Client
    participant AU as Audit Layer

    OP->>ADM: POST /admin/trades/{id}/bust
    ADM->>ADM: check feature flag
    ADM->>FRS: validate fillId exists, not already busted
    alt validation fails
        ADM-->>OP: AdminResponse (NOT_FOUND or INVALID_STATE or INVALID_PARAMS)
    else validation passes
        ADM->>SEQ: AdminCommand(BUST_TRADE, fillId)
        Note over SEQ: assign seq# N, append to log
        SEQ-->>ADM: AdminResponse(OK, sequenceNumber=N)
        ADM-->>OP: {"status":"ok", "sequenceNumber":N}
        Note over ML: process seq# N (AdminCommandProcessor)
        ML->>ML: adjust cumQty, leavesQty, OrdStatus on both orders
        ML->>ML: re-enter order into book if returning to working state
        ML-->>SL: BustCorrectionEvent (both order states, fillId, execType=H)
        SL->>SL: assign new ExecID for each affected order
        SL->>SL: construct ExecutionReport (ExecType=H) with ExecRefID
        SL->>SL: send ExecReport to buy-side session
        SL->>SL: send ExecReport to sell-side session
        SL->>SL: adjust PositionStore, DailyVolumeStore
        SL->>SL: construct TradeCaptureReport (TradeReportTransType=1, OrigTradeReportID)
        SL-->>DC: TradeCaptureReport via DropCopyDispatcher (async, off-path)
        SL->>FRS: mark fill as busted
        SL-->>AU: enqueue audit record (operator identity, fillId, BUST, timestamp)
    end
```

**Correction data flow** follows the same path; differences are:
- `AdminCommand` type is `CORRECT_TRADE` with additional `correctedPrice` and `correctedQty` fields
- `ML` applies reversal of original fill then application of corrected fill in one atomic step
- `BustCorrectionEvent` carries both original and corrected fill data
- `SL` constructs `ExecutionReport` with `ExecType=G`
- `SL` constructs `TradeCaptureReport` with `TradeReportTransType=2`
- Risk accumulators are adjusted: reversal of original then addition of corrected contribution

---

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| `market.admin.bust-correction.enabled=false` | Admin layer returns `AdminResponse(INVALID_STATE, "Trade bust/correction disabled")` immediately; no sequencer interaction | Feature flag check is a gate; no side effects needed |
| `fillId` / `TradeReportID` not found | Admin layer returns `AdminResponse(NOT_FOUND)`; no command forwarded to sequencer | Rule TB-13; early rejection saves a log entry |
| Fill already busted | Admin layer returns `AdminResponse(INVALID_STATE, "Fill already busted")`; no command forwarded | Rule TB-13, TB-18 |
| Correction with `correctedQty = 0` | Admin layer returns `AdminResponse(INVALID_PARAMS, "Corrected quantity must be > 0")`; no command forwarded | Rule TB-13, TB-6 |
| Correction with `correctedPrice = 0` | Admin layer returns `AdminResponse(INVALID_PARAMS, "Corrected price must be > 0")`; no command forwarded | Rule TB-13, TB-6 |
| Correction quantity exceeds original `orderQty` on either side | Admin layer returns `AdminResponse(INVALID_PARAMS, "Corrected quantity exceeds original order quantity")`; no command forwarded | Rule TB-13, TB-6 |
| Corrected price violates tick size | Admin layer returns `AdminResponse(INVALID_PARAMS, "Price does not conform to tick size")`; no command forwarded | Rule TB-13, TB-6 |
| Bust of fill on cancelled order | Matching layer decrements `cumQty`; `leavesQty` unchanged; no re-entry; `OrdStatus` remains `Cancelled`. Session layer sends `ExecType=H` with `OrdStatus=4 (Cancelled)` | Rule TB-4 item 3 |
| Bust restores GTD order whose expiry has passed | Session layer emits `ExecType=H` report then immediately a subsequent `ExecType=Cancelled` report; sends cancel command to matching layer; final `OrdStatus=Cancelled` | Rule TB-4 item 1, Edge Cases |
| Bust of order in HALTED instrument | Matching layer applies state change; if order returns to working, it is held pending instrument resume rather than re-entered immediately | Rule TB-4, Edge Cases |
| Bust of order with pending replace | Bust is applied to current order state; session layer holds the `pendingReplace` flag in place; pending replace result resolves against restored order state when it arrives from matching in sequenced order | Edge Cases |
| Two concurrent busts of the same fill sequenced simultaneously | First arrives: applied normally. Second arrives at matching layer: fill already marked busted; matching layer emits a failure `BustCorrectionEvent`; session layer logs the failure; the operator's synchronous response was already the sequencer ack — failure is surfaced via logs and metrics | Edge Cases, Rule TB-23 |
| `PositionStore` adjustment would produce negative value | Value is clamped to zero; WARN is logged | Rule TB-12 |
| `DailyVolumeStore` already reset; bust targets a fill from current trading day | Adjustment applied to current (reset) store; clamped at zero with WARN if negative | Edge Cases |
| Session disconnected at time of bust/correction | Execution report stored in QFJ FileStore; delivered via gap-fill on reconnect; `OrderContextStore` updated regardless | Rule TB-17 |
| Order-entry session (port A) attempts to initiate a bust or correction | Session layer rejects with `BusinessMessageReject` (`BusinessRejectReason=3`); no admin processing | Rule TB-1 |
| Drop copy session queue full during bust/correction fan-out | Report not enqueued to that session's SPSC queue; counter incremented; report stored in QFJ FileStore for ResendRequest | Consistent with Feature 017 queue-full handling |
| Bust of an RFQ trade fill | Identical to CLOB fill bust path; RFQ fills produce the same fill record structure; no changes required to RFQ engine | Rule TB-3, TB-22 |

---

## Open Questions

- None.
