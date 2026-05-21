# Feature 022 — Trade Bust / Correction: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Rules

### Rule TB-1 — Operator-Only Initiation

Trade busts and trade corrections may only be initiated by operators. Participants may not request a bust or correction of their own trades. Bust and correction requests arrive via the Operator Admin API (Feature 021) — either via the REST management port or via the FIX admin port.

No FIX message from an order-entry session (port A) initiates a bust or correction. Any attempt by a participant to do so is rejected.

### Rule TB-2 — Definitions

| Term | Definition |
|------|-----------|
| Trade bust | An operator action that retroactively cancels a previously-executed trade in its entirety. Produces `ExecType=Trade Cancel` (`H`) execution reports on the order-entry port. |
| Trade correction | An operator action that modifies the price, quantity, or both of a previously-executed trade. Produces `ExecType=Trade Correct` (`G`) execution reports on the order-entry port. |
| Fill | A single match between a buy order and a sell order at an agreed price and quantity; the atomic unit subject to bust or correction. |

These FIX 4.4 `ExecType` values (`H` and `G`) are extensions to the mapping table in `api-contracts.md` and are used exclusively for bust and correction reports. They are never used for any other order lifecycle event.

**FIX 4.4 note:** FIX 4.4 defines ExecTransType (tag 20) with value 1 (Cancel) for bust/cancel notifications. This field was deprecated in FIX 5.0. This implementation uses ExecType=H (TradeCancel) per FIX 4.4 convention, which is the modern equivalent. ExecTransType (tag 20) is not populated. FIX-certified counterparties should use ExecType rather than ExecTransType for bust detection.

### Rule TB-3 — Eligible Fills

A fill is eligible for a bust or correction if and only if:
1. A fill record with the given `fillId` (or `TradeReportID`) exists in the system.
2. The fill has not already been busted.
3. No prior correction of this fill has produced a further bust or correction that is still outstanding.

A fill that was itself produced by a correction (i.e., the replacement fill in a prior correction) is eligible for subsequent bust or correction subject to the same conditions.

There is no per-instrument trading-hours restriction on bust or correction; operators may act at any time.

Fills from RFQ trades are eligible for bust and correction under the same rules as CLOB fills.

### Rule TB-4 — Order State After a Bust

When a bust cancels a fill:

1. **If the busted fill is the only fill on the order (order was `Filled` with one fill):** the order transitions from `Filled` to a working state (`OrdStatus=0 New` with `leavesQty` equal to the fill quantity that was busted, `cumQty=0`). The order is re-entered into the order book at its original limit price with a new time priority equal to the re-entry timestamp. The order goes to the tail of the queue at its price level, behind all orders that arrived while it was in `Filled` state. Original time priority is not preserved — the order was absent from the book during the fill period, and orders that arrived in that interval have a legitimate claim to queue position ahead of the re-entering order. If the instrument is in a non-accepting trading state (e.g., `HALTED`, `CLOSED`), the order is held as working but does not rest in the book until trading resumes. The order's `ExpiryDate`/`ExpiryTime` must be re-evaluated: if a GTD order's expiry has already passed, the order is immediately cancelled (with `ExecType=Cancelled`) rather than re-entered.

2. **If the busted fill is one of multiple fills on the order (partial fill is being busted):** the order's `cumQty` is decremented by the busted fill quantity, and `leavesQty` is incremented by the same amount. `OrdStatus` is updated accordingly (from `Filled` to `Partially Filled` if the last fill is busted, or remains `Partially Filled` if an earlier fill is busted). The order is re-entered into the book with the restored `leavesQty` if it is not yet terminal.

3. **If the order was `Cancelled` after being partially filled, and the bust targets a fill that occurred before the cancel:** the order remains in `Cancelled` state. `cumQty` is decremented by the busted fill quantity. `leavesQty` is not changed (the order remains cancelled). An `ExecType=Trade Cancel` execution report is sent; no order is re-entered into the book.

4. **If both sides of a trade are on the same order** (impossible in a CLOB matching engine; self-match prevention prevents this): this case is excluded.

The matching layer enforces order state changes produced by busts. Bust commands are routed through the sequencer log so that they are applied in deterministic order relative to normal order flow.

### Rule TB-5 — Order State After a Correction

When a correction modifies a fill:

1. The original fill is logically cancelled and replaced by a corrected fill with the new price and/or quantity.
2. `cumQty` on both affected orders is adjusted: the original fill quantity is subtracted, and the corrected fill quantity is added.
3. `leavesQty` on both affected orders is adjusted symmetrically.
4. `OrdStatus` is recomputed from the adjusted `cumQty` and `leavesQty` values.
5. If a correction results in an order returning to a working state (because `leavesQty > 0` after the adjustment), the same re-entry rules as Rule TB-4 apply.
6. `avgPx` is recomputed from the updated `cumNotional` and `cumQty` after the correction is applied.
7. A corrected fill quantity must be greater than zero.

### Rule TB-6 — Price Correction Constraints

When a correction changes the fill price:

1. The corrected price must be a valid price: positive, conforming to the instrument's tick size, and within any configured instrument-level price limits.
2. There is no further market-relative constraint on the corrected price (the operator assumes responsibility for the corrected value).
3. The corrected price must not be zero.

When a correction changes the fill quantity:

1. The corrected quantity must be greater than zero and must not exceed the original quantity of the buy or sell order involved in the fill (i.e., the corrected fill quantity cannot exceed `min(buy order original qty, sell order original qty)`).
2. A correction that would increase `cumQty` on either order beyond that order's original `orderQty` is rejected.

### Rule TB-7 — Execution Reports to Participants

When a bust is processed, the session layer sends execution reports to the order-entry sessions that own the affected orders:

| Scenario | ExecType | OrdStatus | Notes |
|----------|----------|-----------|-------|
| Bust of a fill; order returns to working | `H` (Trade Cancel) | `0` (New) | `leavesQty` = restored quantity, `cumQty` = adjusted cumulative |
| Bust of a fill; order remains partially filled | `H` (Trade Cancel) | `1` (Partially Filled) | `leavesQty` and `cumQty` adjusted |
| Bust of a fill on a cancelled order | `H` (Trade Cancel) | `4` (Cancelled) | Order remains cancelled; `cumQty` adjusted |

When a correction is processed, the session layer sends execution reports to both affected sessions:

| Scenario | ExecType | OrdStatus | Notes |
|----------|----------|-----------|-------|
| Correction; order remains filled | `G` (Trade Correct) | `2` (Filled) | All quantity still filled after correction |
| Correction; order returns to working | `G` (Trade Correct) | `0` (New) | `leavesQty > 0` after quantity correction |
| Correction; order remains partially filled | `G` (Trade Correct) | `1` (Partially Filled) | |

For both bust and correction reports, the `ExecutionReport` carries:
- `ExecType`: `H` (Trade Cancel) or `G` (Trade Correct)
- `OrdStatus`: the order's status after applying the bust or correction
- `OrderID` (tag 37): the server-assigned order identity (unchanged)
- `ClOrdID` (tag 11): the client-assigned order identity as of the time of bust/correction
- `ExecID` (tag 17): a newly assigned unique execution identity (not the original fill's `ExecID`)
- `ExecRefID` (tag 19): the `ExecID` of the original fill being busted or corrected
- `LastPx` (tag 31): for a bust, the original fill price; for a correction, the corrected fill price
- `LastQty` (tag 32): for a bust, the busted fill quantity; for a correction, the corrected fill quantity
- `LeavesQty` (tag 151): quantity remaining after the adjustment
- `CumQty` (tag 14): cumulative filled quantity after the adjustment
- `AvgPx` (tag 6): recomputed average price after the adjustment
- `Symbol` (tag 55): the instrument symbol
- `Side` (tag 54): the side of the affected order
- `TransactTime` (tag 60): the server-side UTC timestamp at which the bust or correction is applied

Exactly one `ExecutionReport` per affected order is sent per bust or correction event. A trade involves two orders (buy and sell); a bust or correction produces exactly two execution reports — one to each side's session.

### Rule TB-8 — ExecRefID Requirement

Every `ExecutionReport` with `ExecType=H` (Trade Cancel) or `ExecType=G` (Trade Correct) must include `ExecRefID` (FIX tag 19) carrying the `ExecID` of the original fill execution report being reversed or corrected. This is the FIX 4.4 standard linkage mechanism. The `ExecRefID` must reference an `ExecID` that was actually sent to the participant on the order-entry session for this order.

**ExecRefID source:** the ExecRefID in a correction ExecutionReport references the ExecID of the original fill ExecutionReport that is being corrected, not the ExecID of any intermediate bust ExecutionReport. Correction chains always reference the original fill.

### Rule TB-9 — Sequence Numbers

Bust and correction `ExecutionReport` messages are sent in normal FIX session sequence — they carry the next available outbound sequence number for the destination session. They are not back-dated and do not use gap-fill. The session layer's `ExecID` counter is incremented for each bust and correction execution report.

### Rule TB-10 — Drop Copy for Busts and Corrections

A bust produces a `TradeCaptureReport` (MsgType=AE) with `TradeReportTransType=1 (Cancel)` sent to all drop copy sessions for the affected firm(s), following Feature 017 Rule DC-14 and Rule DC-16. The report must include `OrigTradeReportID` (tag 572) carrying the `TradeReportID` of the original fill's `TradeCaptureReport`.

A correction produces a `TradeCaptureReport` with `TradeReportTransType=2 (Replace)` sent to all drop copy sessions for the affected firm(s). The report must include `OrigTradeReportID` carrying the `TradeReportID` of the fill being corrected.

The bust/correction `TradeCaptureReport` fields that differ from a normal fill:

| Tag | Name | Value |
|-----|------|-------|
| 487 | TradeReportTransType | `1` (Cancel) for bust; `2` (Replace) for correction |
| 572 | OrigTradeReportID | `TradeReportID` of the original fill being busted or corrected |
| 571 | TradeReportID | New unique `TradeReportID` for this bust/correction report |
| 31 | LastPx | For a bust: original fill price. For a correction: corrected fill price |
| 32 | LastQty | For a bust: the busted quantity. For a correction: the corrected quantity |
| 60 | TransactTime | UTC timestamp of the bust or correction |

Drop copy bust and correction reports are delivered off the critical path, consistent with Feature 017 Rule DC-6.

### Rule TB-11 — Audit Trail

Every bust and correction produces an audit record. The audit layer (Feature 028) records:
1. The original fill details (`fillId`, `tradeReportId`, price, quantity, buy order identity, sell order identity, timestamp)
2. The bust or correction action: operator identity, timestamp (nanosecond precision), type (`BUST` or `CORRECTION`), and the corrected values (for corrections)
3. The `AdminCommand` audit record (Feature 021 Rule AD-14) with correlation identity

The audit trail record for the original fill is not deleted or overwritten; the bust/correction is recorded as a new entry that references the original fill by its identifier.

### Rule TB-12 — Accumulator Adjustment

When a bust or correction is applied, the session layer adjusts all five risk accumulators (Feature 018) for both sides:

**For a bust:**
- `PositionStore`: the buy side's `longQty` is decremented by the busted fill quantity; the sell side's `shortQty` is decremented by the same amount.
- `DailyVolumeStore`: both `dailyCumQty` and `dailyCumNotional` for both sides are decremented by the fill quantity and notional (price × quantity) respectively.
- `FirmPositionStore`: for participants with a non-zero `firmId`, `FirmPositionStore` is adjusted by the same deltas as `PositionStore` for the corresponding `(firmId, instrumentId)` key.
- `FirmDailyVolumeStore`: for participants with a non-zero `firmId`, `FirmDailyVolumeStore` is adjusted by the same deltas as `DailyVolumeStore` for the corresponding `(firmId, instrumentId)` key.
- `OpenOrderTracker`: if the bust causes an order to return to working state and that order is re-entered into the book, `OpenOrderTracker.restingCount` is incremented by 1 and `restingNotional` is incremented by `price × restoredLeavesQty` for the owning session. If the order belongs to a firm, `FirmOpenOrderTracker` is incremented by the same `restingNotional` delta for that `firmId`. If the bust does not cause re-entry (the order was already `Cancelled` — Rule TB-4 item 3), no `OpenOrderTracker` adjustment is made.

**For a correction:**
- `PositionStore`: the original fill's contribution is reversed (as for a bust) and the corrected fill's contribution is added.
- `DailyVolumeStore`: the original fill's contribution is reversed and the corrected fill's contribution is added.
- `FirmPositionStore` and `FirmDailyVolumeStore`: adjusted by the same net deltas as the participant-level stores, for participants with a non-zero `firmId`.
- `OpenOrderTracker`: a correction that changes fill quantity may return an order to working state (if `leavesQty > 0` after the corrected fill is applied). The same re-entry increment logic as for a bust applies. A price-only correction (quantity unchanged) produces no change to `OpenOrderTracker` or `FirmOpenOrderTracker`.

If after the bust or correction adjustment a `PositionStore` or `FirmPositionStore` value would become negative (because the fill occurred before the session started or before position tracking began), the adjustment is clamped at zero; a WARN is logged.

**Risk limit reversal after bust:** If a bust causes a participant's accumulated position to fall below a previously-breached limit, the limit is no longer breached from that point forward. No retroactive action is taken (no orders that were rejected are retroactively accepted); only future order submissions benefit from the restored headroom. The operator is responsible for managing any orders that were rejected due to a breach that has now been reversed.

### Rule TB-13 — Eligibility Validation

The admin layer validates a bust or correction request before forwarding it to the sequencer. The following checks are performed:

| Check | Rejection reason |
|-------|-----------------|
| `fillId` / `TradeReportID` does not exist | `NOT_FOUND` |
| Fill has already been busted | `INVALID_STATE` — "Fill already busted" |
| Correction would produce a fill quantity of zero | `INVALID_PARAMS` — "Corrected quantity must be > 0" |
| Correction would produce a fill price of zero | `INVALID_PARAMS` — "Corrected price must be > 0" |
| Correction quantity exceeds original order quantity on either side | `INVALID_PARAMS` — "Corrected quantity exceeds original order quantity" |
| Corrected price does not conform to instrument tick size | `INVALID_PARAMS` — "Price does not conform to tick size" |

If validation fails, the admin process returns an `AdminResponse` with the appropriate error code and does not forward the command to the sequencer.

### Rule TB-14 — AdminCommand Extensions

Bust and correction operations extend the `AdminCommand` type enum (Feature 021 Rule AD-9) with two new command types:

| Value | Name | Route |
|-------|------|-------|
| 30 | `BUST_TRADE` | Sequencer |
| 31 | `CORRECT_TRADE` | Sequencer |

Additional fields required for these command types:

| Field | Type | Description |
|-------|------|-------------|
| `fillId` | int64 | Identity of the fill to bust or correct (maps to `TradeReportID`) |
| `correctedPrice` | int64 | Corrected fill price (fixed-point × 10,000); zero for a bust or if price is unchanged |
| `correctedQty` | int64 | Corrected fill quantity; zero for a bust or if quantity is unchanged |

These fields are appended to the `AdminCommand` SBE schema as optional tail fields. For command types other than `BUST_TRADE` and `CORRECT_TRADE`, these fields are zero.

### Rule TB-15 — REST and FIX Admin Endpoints

**REST:**

| Method | Path | Body | Description |
|--------|------|------|-------------|
| `POST` | `/admin/trades/{tradeReportId}/bust` | `{}` | Bust a fill by its `TradeReportID` |
| `POST` | `/admin/trades/{tradeReportId}/correct` | `{"price": <fixed-point>, "qty": <integer>}` | Correct a fill's price and/or quantity; omit a field to leave it unchanged |

**FIX admin port:**

Busts and corrections use `TradeCaptureReportRequest` (MsgType=AD) with `TradeRequestType` set to a vendor-defined value indicating the operation. The response is a `TradeCaptureReport` (MsgType=AE) confirming the outcome or a `TradeCaptureReportRequestAck` (MsgType=AQ) with a reject reason.

REST and FIX admin interfaces produce identical behavior; the interface used is an operational choice.

### Rule TB-16 — Ordering and Determinism

Bust and correction commands are sequenced by the sequencer exactly like any other matching command (Feature 021 Rule AD-3, AD-11). The matching layer applies them at the assigned sequence position in FIFO order. This guarantees that a bust or correction is applied at a deterministic point in the order flow — a bust cannot race with an in-progress fill of the same order.

In a standby deployment (Topology B/C), the standby matching process applies bust and correction commands at the same sequence position as the primary (Feature 021 Rule AD-12).

### Rule TB-17 — Notifications to Off-Connected Sessions

If the session that owns a busted or corrected order is not currently connected when the bust or correction is applied:
1. The `ExecutionReport` (ExecType=H or G) is stored in the session's outbound queue (QFJ FileStore).
2. On reconnect, the session receives the bust/correction execution report via standard FIX `ResendRequest` gap-fill.
3. The order state in `OrderContextStore` is updated regardless of session connectivity.

### Rule TB-18 — No Double-Bust

A fill may not be busted more than once. Attempting to bust a fill that has already been busted returns an `AdminResponse` with `status=INVALID_STATE`. The admin layer validates this before forwarding to the sequencer.

A corrected fill (i.e., the new fill produced by a correction) may itself be subsequently busted or corrected, subject to the same rules. The chain of corrections is unbounded in length, but each individual fill in the chain must be in a non-busted state to be eligible for the next action.

### Rule TB-19 — Market Data Feed

Trade busts and corrections do not produce `BookChanged` events. The order book state changes caused by re-entering a previously-filled order (Rule TB-4) do produce a `BookChanged` event through the normal matching path, as any resting order modification would.

A bust or correction does not produce a trade print on the market data feed (there is no "negative trade" or "corrected trade" published to market data subscribers). The market data feed reflects the current book state only.

### Rule TB-20 — Logging

Every bust and correction admin command is logged as a structured log entry by the admin layer (Feature 021 Rule AD-14) with nanosecond-precision timestamp, operator identity, `fillId`/`TradeReportID`, operation type, and outcome. This log entry is independent of the audit trail record (Rule TB-11) and is written via the async log appender.

---

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-TB-01 | REST `POST /admin/trades/{id}/bust` for a valid fill returns OK; both affected order-entry sessions receive `ExecType=H` execution reports | Integration |
| AC-TB-02 | The `ExecType=H` report contains correct `ExecRefID` (original fill's `ExecID`), adjusted `CumQty`, `LeavesQty`, and correct `OrdStatus` | Integration |
| AC-TB-03 | Bust of the only fill on a `Filled` order returns that order to `OrdStatus=New` with `leavesQty` equal to the busted quantity | Integration |
| AC-TB-04 | Bust of a partial fill on a `Partially Filled` order reduces `cumQty` by the fill quantity and increases `leavesQty` by the same amount | Integration |
| AC-TB-05 | Bust of a fill on a `Cancelled` order leaves `OrdStatus=Cancelled`; `cumQty` is decremented; no re-entry into the book | Integration |
| AC-TB-06 | Bust of a non-existent `TradeReportID` returns `AdminResponse.status=NOT_FOUND`; no execution reports sent | Unit |
| AC-TB-07 | Bust of an already-busted fill returns `AdminResponse.status=INVALID_STATE`; no execution reports sent | Unit |
| AC-TB-08 | Bust produces a `TradeCaptureReport` with `TradeReportTransType=1` and `OrigTradeReportID` on all relevant drop copy sessions | Integration |
| AC-TB-09 | Bust updates `PositionStore`: buy side `longQty` decremented, sell side `shortQty` decremented | Unit |
| AC-TB-10 | Bust updates `DailyVolumeStore`: `dailyCumQty` and `dailyCumNotional` decremented for both sides | Unit |
| AC-TB-11 | REST `POST /admin/trades/{id}/correct` with a new price and quantity returns OK; both sessions receive `ExecType=G` reports | Integration |
| AC-TB-12 | The `ExecType=G` report contains `ExecRefID` referencing the original fill's `ExecID`, corrected `LastPx`, corrected `LastQty`, adjusted `CumQty`, `LeavesQty`, and recomputed `AvgPx` | Integration |
| AC-TB-13 | Correction that reduces fill quantity returns order to `Partially Filled` (`leavesQty > 0`) if order was previously `Filled` | Integration |
| AC-TB-14 | Correction with `correctedQty = 0` returns `AdminResponse.status=INVALID_PARAMS`; no execution reports sent | Unit |
| AC-TB-15 | Correction with corrected price not conforming to tick size returns `AdminResponse.status=INVALID_PARAMS` | Unit |
| AC-TB-16 | Correction updates `PositionStore` and `DailyVolumeStore`: original fill's contribution reversed and corrected fill's contribution applied | Unit |
| AC-TB-17 | Participant cannot initiate a bust or correction from an order-entry session; any attempt is rejected | Unit |
| AC-TB-18 | Audit trail record is created for bust and correction, referencing original fill identity and recording operator identity | Integration |
| AC-TB-19 | Bust/correction `ExecType=H`/`G` report carries a new unique `ExecID` (not the original fill's `ExecID`) | Unit |
| AC-TB-20 | Session disconnected at time of bust receives the `ExecType=H` report via gap-fill on reconnect | Integration |
| AC-TB-21 | Bust of a GTD order whose expiry has passed results in immediate cancellation rather than re-entry into the book | Integration |
| AC-TB-22 | Bust of an RFQ trade fill produces the same `ExecType=H` reports and position adjustments as a CLOB fill bust | Integration |
| AC-TB-23 | Bust followed by a second bust of the same fill returns `INVALID_STATE` on the second bust | Unit |
| AC-TB-24 | Bust command is sequenced and applied in FIFO order relative to concurrent order flow; no race condition between bust and in-flight fill | Integration |
| AC-TB-25 | Topology B/C: bust command applied at same sequence position on standby matching process as on primary | Integration |
| AC-TB-26 | Bust admin command logged with operator identity, fill identity, and outcome | Unit |
| AC-TB-27 | Correction produces `TradeCaptureReport` with `TradeReportTransType=2` and `OrigTradeReportID` on drop copy sessions | Integration |
| AC-TB-28 | A bust that restores a previously-breached position limit allows future orders up to the restored headroom | Integration |
| AC-TB-29 | Bust of a filled order on an instrument with other resting orders at the same price: re-entered order is placed at the tail of the queue (new time priority); orders that arrived after the original submission but before the bust have priority over the re-entering order | Unit |

---

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.admin.bust-correction.enabled` | `true`, `false` | `true` | Master switch to enable or disable the bust/correction feature. When `false`, any bust or correction command returns `AdminResponse.status=INVALID_STATE` with reason "Trade bust/correction disabled". |

No additional configuration parameters are introduced. Bust and correction routing, transport, and audit behavior are governed by existing Feature 021 parameters (`market.admin.*`).

**No configurable bust window:** this implementation does not impose a configurable time window after which bust requests are rejected (e.g., "no busts after 30 minutes"). Bust eligibility is determined solely by fill existence and trading session state. This is an intentional v1 policy; time-windowed bust eligibility is a v2 consideration.

**Post-settlement busts:** no system-level guard prevents busting a fill after its settlement date. A bust applied after settlement may produce `DailyVolumeStore` adjustments against a settled cycle that cannot be reconciled by downstream clearing or custody systems. Operators are responsible for understanding and managing the downstream settlement implications before initiating a bust on a fill that has already settled.

**Unilateral bust:** busts are operator-initiated and unilateral — they do not require consent from the counterparty to the busted trade. Both sides of the trade are reversed simultaneously by the operator's BustCommand. Bilateral consent workflows are not in scope for v1.

---

## Edge Cases

- **Bust of the only fill on a `Filled` order with a GTD expiry that has already passed:** the order cannot be re-entered; an `ExecType=Trade Cancel` followed by `ExecType=Cancelled` is sent. The final `OrdStatus` is `Cancelled`.

- **Bust of a fill on an order that also has a resting replacement pending (i.e., `pendingReplace=true` in `OrderContext`):** The bust is applied; the pending replace is resolved against the restored order state. The session layer must handle the pending replace result (`ExecType=Replace` or `ExecType=Rejected`) arriving after the bust in the order it is sequenced.

- **Correction that changes both price and quantity simultaneously:** Both changes are applied atomically. The corrected fill replaces the original fill in a single operation; the order's `cumQty`, `cumNotional`, `leavesQty`, and `avgPx` are all recomputed in one step.

- **Bust of a fill when the order's session has logged off and the session has been permanently decommissioned:** The `ExecutionReport` is generated and stored in the QFJ FileStore. If the session is never reconnected, the report remains undelivered. The audit trail and position/volume adjustments are applied regardless of session connectivity.

- **Correction that increases fill quantity and would cause the order's `cumQty` to exceed its original `orderQty`:** Rejected with `INVALID_PARAMS`; no action taken.

- **PositionStore adjustment would produce a negative value (fill occurred before position tracking began or after a prior administrative reset set position to zero):** The store is clamped to zero and a WARN is logged. This is a declared limitation: the system cannot recover position history that predates the current accumulator state.

- **Bust or correction targeting a fill from the current trading day when `DailyVolumeStore` has already been reset for end-of-day:** The adjustment is applied to the current (reset) store; if the value would become negative, it is clamped to zero with a WARN.

- **Concurrent bust and correction for the same fill submitted by two operators simultaneously:** Both commands are sequenced; only the first to be assigned a sequence number is applied. The second command, arriving after the first has been applied, finds the fill in an already-busted state and returns `INVALID_STATE`.

- **Bust of a fill on an instrument in `HALTED` state:** The fill is busted; if the order returns to a working state, it is held in the session layer's pending queue and re-entered into the book when the instrument transitions back to an accepting trading state.

- **Correction of a fill on an order where the opposing order has since been filled again (additional fills after the original):** The correction applies only to the targeted fill. Other fills on the same order are unaffected. `cumQty` and `cumNotional` are updated only for the targeted fill's contribution.

- **Bust of the only fill on a FOK or fully-filled IOC order:** the order returns to `OrdStatus=New` with `leavesQty` equal to the busted fill quantity. Because FOK and IOC orders cannot rest in the book, re-entry is not permitted. The order is immediately cancelled (`ExecType=Cancelled`) rather than re-entered. The final `OrdStatus` is `Cancelled`. `AvgPx` is reset to zero.

- **Auction-fill bust atomicity:** auction uncrossing may produce multiple fills across multiple orders at a single price. If a bust is applied to one fill from an auction batch, the partial reversal may leave other fills from the same auction batch intact. This creates an asymmetric state: some participants are reverted, others are not. This is intentional — busts are applied per-fill, not per-auction-batch. Operators who need to reverse an entire auction batch must issue individual bust commands for each fill.

- **Bust crossing midnight:** if a bust is applied to a fill that occurred before midnight and the current time is after midnight (i.e., a new business day has started), the `DailyVolumeStore` for the previous business day must be decremented. The bust identifies which business day's volume record to adjust using the fill's original execution timestamp. Behaviour differs by topology:
  - **Topology A (no JDBC):** no prior-day volume data is retained after the in-memory store resets at EOD. The decrement is applied to the current day's store; if the result would be negative, it is clamped to zero. A WARN is logged in both cases.
  - **Topology B/C (JDBC present):** the delta is applied directly to the `market_daily_volume` JDBC row for the fill's `trading_date`, regardless of whether the in-memory store for that day has already been reset. If the prior-day JDBC row has been deleted by the configured data-retention policy, fall back to adjusting the current day's in-memory store with a WARN. The same clamping-at-zero rule applies.

---

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [002 — Order Lifecycle](../002-order-lifecycle/requirements.md) | Bust and correction modify order state (`OrdStatus`, `cumQty`, `leavesQty`); `ExecutionReport` rules extended with `ExecType=H` and `G` |
| [017 — Drop Copy](../017-drop-copy/requirements.md) | Bust and correction produce `TradeCaptureReport` with `TradeReportTransType=1` or `2` on drop copy sessions (Rule DC-14, DC-16) |
| [018 — Pre-Trade Risk Limits](../018-pre-trade-risk-limits/requirements.md) | `PositionStore` and `DailyVolumeStore` are adjusted on bust or correction (Rules RL-ADMIN-2, RL-ADMIN-3) |
| [021 — Operator Admin API](../021-operator-admin-api/requirements.md) | Bust and correction are operator commands routed via the admin API; `AdminCommand` type enum extended with `BUST_TRADE` and `CORRECT_TRADE` |
| [028 — Order Audit Trail](../028-order-audit-trail/requirements.md) | Bust and correction produce audit records referencing the original fill and recording the operator action |
| [001 — CLOB Matching Engine](../001-clob-matching-engine/requirements.md) | Order re-entry after a bust follows standard matching-layer order insertion |
| [009 — Persistence/Recovery](../009-persistence/requirements.md) | Bust/correction commands are written to the sequencer log; matching state changes are durable |
| [005 — FIX Session](../005-fix-session/requirements.md) | Session layer constructs and sends `ExecType=H` and `G` execution reports; `OrderContext` and `OrderContextStore` updated |
