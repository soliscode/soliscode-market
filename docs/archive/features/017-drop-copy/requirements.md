# Feature 017 — Drop Copy: Requirements

> See [design.md](design.md) for summary, scope, and derivation notes.
> See [../../system/constitution.md](../../system/constitution.md) §2 for the in-scope statement.

---

## Overview

Drop copy provides read-only FIX sessions that receive `TradeCaptureReport` (MsgType=AE) messages for every fill involving a firm. These sessions are used by compliance, risk, and back-office systems that need real-time post-trade visibility without participating in order flow. Unlike ExecutionReport-based drop copy, TradeCaptureReport is purpose-built for post-trade reporting: each message describes a single trade with both counterparty sides, omitting order-lifecycle noise (New, Cancel, Replace, Rejected).

---

## Requirements

| ID | Requirement |
|----|-------------|
| DC-01 | Drop copy sessions are **read-only**: they cannot submit orders, cancels, or cancel/replaces; any order-entry message (D, F, G) received on a drop copy session is rejected with `BusinessMessageReject` (MsgType=j, BusinessRejectReason=3) |
| DC-02 | Drop copy sessions are served on a **dedicated FIX acceptor port** (port C), separate from order entry (port A) and market data (port B) |
| DC-03 | Each drop copy session is associated with one or more **firms**; a firm is identified by a `firmId` string configured per session |
| DC-04 | Each order-entry session is associated with exactly one firm via its `firmId` configuration; if no `firmId` is configured for an order-entry session, its fills are not eligible for drop copy |
| DC-05 | When a fill occurs (ExecType=PartialFill or Fill) and either the aggressive or passive side belongs to firm X, a `TradeCaptureReport` (MsgType=AE) is sent to **all active drop copy sessions** subscribed to firm X |
| DC-06 | Each `TradeCaptureReport` carries **both sides** of the trade in a `NoSides` (tag 552) repeating group, regardless of which firm's drop copy session receives it; this gives the drop copy consumer full trade context |
| DC-07 | Drop copy fan-out must be **off the critical path**: the primary order-entry session's `ExecutionReport` delivery must not be delayed by drop copy processing; drop copy delivery is asynchronous |
| DC-08 | If a drop copy session is not connected when a fill occurs, the `TradeCaptureReport` is stored in the drop copy session's QFJ FileStore; on reconnect, the client receives missed reports via standard FIX `ResendRequest` gap-fill |
| DC-09 | Only **fill events** trigger drop copy; order lifecycle events (New, Cancelled, Rejected, Replace) and `OrderCancelReject` messages are **not** sent to drop copy sessions |
| DC-10 | Drop copy sessions support standard FIX session-level messages: Logon (A), Logout (5), Heartbeat (0), TestRequest (1), ResendRequest (2), SequenceReset (4) — handled by QuickFIX/J |
| DC-11 | Drop copy sessions are subject to the same logon gating as order-entry sessions: recovery must be complete before logon is accepted |
| DC-12 | A firm may have **zero or more** drop copy sessions; zero means no drop copy for that firm; multiple means all receive the same reports |
| DC-13 | Drop copy sessions are configured via YAML (or JDBC) alongside order-entry sessions, distinguished by a `session-type` field (`ORDER_ENTRY`, `DROP_COPY`, `MARKET_DATA`) |
| DC-14 | The `SenderCompID`/`TargetCompID` pair for a drop copy session must be globally unique across all session types (order entry, market data, drop copy) |
| DC-15 | Each `TradeCaptureReport` includes a unique `TradeReportID` (tag 571), server-assigned and monotonically increasing |
| DC-16 | `TradeReportTransType` (tag 487) is `0` (New) for normal fills; `1` (Cancel) for trade busts (see Feature 022); `2` (Replace) for trade corrections |
| DC-17 | Drop copy delivery uses a dedicated SPSC queue per drop copy session to isolate slow consumers; if the queue is full, the report is retained in the QFJ FileStore but not delivered until the consumer drains; a counter tracks dropped deliveries |
| DC-18 | Drop copy sessions do **not** receive market data; a `MarketDataRequest` (V) on a drop copy session produces a `BusinessMessageReject` |
| DC-19 | Configuration: `market.drop-copy.port` (integer, required if any drop copy sessions are configured); `market.drop-copy.queue-size` (integer, default 4096, per-session SPSC queue capacity) |
| DC-20 | Metrics: `drop_copy_reports_delivered_total` (counter, per firm), `drop_copy_reports_queued` (gauge, per session), `drop_copy_queue_full_total` (counter, per session) |
| DC-21 | When a trade involves two firms that both have drop copy sessions, each firm's drop copy session(s) receive an independent `TradeCaptureReport` for the same trade (same `TradeReportID`) |

---

## TradeCaptureReport Message Format

### Header and Trade-Level Fields

| Tag | Name | Value / Source |
|-----|------|----------------|
| 35 | MsgType | `AE` (TradeCaptureReport) |
| 571 | TradeReportID | Server-assigned unique trade identifier; monotonically increasing |
| 487 | TradeReportTransType | `0`=New (normal fill), `1`=Cancel (trade bust), `2`=Replace (trade correction) |
| 828 | TrdType | `0` (Regular Trade) |
| 55 | Symbol | Instrument symbol |
| 32 | LastQty | Fill quantity |
| 31 | LastPx | Fill price (fixed-point, converted to decimal for FIX) |
| 75 | TradeDate | Date of the trade (YYYYMMDD) |
| 60 | TransactTime | Timestamp of the fill |
| 17 | ExecID | Execution identity from the matching layer |

### NoSides Repeating Group (tag 552)

Each `TradeCaptureReport` contains exactly two entries in the `NoSides` group — one for the buy side and one for the sell side:

| Tag | Name | Description |
|-----|------|-------------|
| 54 | Side | `1`=Buy, `2`=Sell |
| 37 | OrderID | Server-assigned order identity |
| 11 | ClOrdID | Client-assigned order identity |
| 1 | Account | Client account (if present) |
| 14 | CumQty | Cumulative filled quantity for this order |
| 151 | LeavesQty | Remaining open quantity for this order |
| 39 | OrdStatus | Current order status (1=PartiallyFilled, 2=Filled) |

---

## Configuration

### Session Configuration (YAML)

```yaml
market:
  drop-copy:
    port: 9880
    queue-size: 4096
  sessions:
    - server-comp-id: EXCHANGE
      client-comp-id: FIRMA-OE
      session-type: ORDER_ENTRY
      firm-id: FIRMA
    - server-comp-id: EXCHANGE
      client-comp-id: FIRMA-DC
      session-type: DROP_COPY
      firm-id: FIRMA
    - server-comp-id: EXCHANGE
      client-comp-id: FIRMB-OE
      session-type: ORDER_ENTRY
      firm-id: FIRMB
    - server-comp-id: EXCHANGE
      client-comp-id: FIRMB-DC1
      session-type: DROP_COPY
      firm-id: FIRMB
    - server-comp-id: EXCHANGE
      client-comp-id: FIRMB-DC2
      session-type: DROP_COPY
      firm-id: FIRMB
```

---

## Edge Cases

| Case | Resolution |
|------|------------|
| Drop copy session disconnects mid-day | Reports stored in QFJ FileStore; replayed via ResendRequest on reconnect (DC-08) |
| No drop copy session configured for a firm | No fan-out occurs; zero overhead (DC-12) |
| Drop copy queue full | Report is not lost — it is in the FileStore; delivery resumes when queue drains; counter incremented (DC-17) |
| Order-entry session has no firmId | No drop copy fan-out for that session's fills (DC-04) |
| Drop copy session receives NewOrderSingle | BusinessMessageReject returned (DC-01) |
| Drop copy session receives MarketDataRequest | BusinessMessageReject returned (DC-18) |
| Multiple drop copy sessions for same firm | All receive identical TradeCaptureReports (DC-12) |
| Both sides of a trade belong to the same firm | One TradeCaptureReport sent to the firm's drop copy session(s); not duplicated |
| Both sides of a trade belong to different firms with drop copy | Each firm's drop copy session(s) receive the same TradeCaptureReport independently (DC-21) |
| Order lifecycle event (New, Cancel, Replace) | Not sent to drop copy; only fills trigger TradeCaptureReport (DC-09) |
| Trade bust (Feature 022) | TradeCaptureReport with TradeReportTransType=1 (Cancel) sent to drop copy (DC-16) |
| Batch file export of trades | Out of scope for v1; drop copy is real-time FIX only; batch export is a future version feature |

---

## Acceptance Criteria

| ID | Description | Type |
|----|-------------|------|
| AC-DC-01 | A fill on an order-entry session produces a `TradeCaptureReport` (MsgType=AE) on the firm's drop copy session | Integration |
| AC-DC-02 | `TradeCaptureReport` contains `NoSides` group with both buy-side and sell-side entries, each with correct `OrderID`, `ClOrdID`, `Side`, `Account`, `CumQty`, `LeavesQty` | Integration |
| AC-DC-03 | NewOrderSingle (D) on a drop copy session returns BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-DC-04 | OrderCancelRequest (F) on a drop copy session returns BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-DC-05 | MarketDataRequest (V) on a drop copy session returns BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-DC-06 | Drop copy session disconnects, fills continue for the firm, drop copy reconnects and receives missed TradeCaptureReports via ResendRequest | Integration |
| AC-DC-07 | Order-entry session with no firmId produces no drop copy fan-out on fill | Unit |
| AC-DC-08 | Multiple drop copy sessions for the same firm all receive the same TradeCaptureReport | Integration |
| AC-DC-09 | Non-fill events (New, Cancelled, Rejected, Replace) do **not** produce a TradeCaptureReport | Unit |
| AC-DC-10 | Drop copy fan-out does not delay the primary ExecutionReport delivery to the order-entry session | Performance |
| AC-DC-11 | Drop copy session logon rejected when recovery is incomplete | Integration |
| AC-DC-12 | Metrics counter increments on each delivered TradeCaptureReport | Unit |
| AC-DC-13 | Drop copy queue-full counter increments when queue capacity is exceeded | Unit |
| AC-DC-14 | Trade between two firms with drop copy: both firms' drop copy sessions receive the TradeCaptureReport | Integration |
| AC-DC-15 | Trade within the same firm (self-trade): firm's drop copy receives exactly one TradeCaptureReport | Integration |
| AC-DC-16 | `TradeReportID` is unique and monotonically increasing across all TradeCaptureReports | Unit |
