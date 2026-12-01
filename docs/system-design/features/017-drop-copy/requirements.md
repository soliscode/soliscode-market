# Feature 017 — Drop Copy: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §2 for the in-scope statement.

---

## Rules

### Rule DC-1 — Drop Copy Overview

Drop copy provides read-only FIX sessions that receive `TradeCaptureReport` (MsgType=AE) messages for every fill involving a firm. These sessions are used by compliance, risk, and back-office systems that need real-time post-trade visibility without participating in order flow. Unlike ExecutionReport-based drop copy, TradeCaptureReport is purpose-built for post-trade reporting: each message describes a single trade with both counterparty sides, omitting order-lifecycle noise (New, Cancel, Replace, Rejected).

### Rule DC-2 — Read-Only Sessions

Drop copy sessions are **read-only**: they cannot submit orders, cancels, or cancel/replaces. Any order-entry message (D, F, G) received on a drop copy session is rejected with `BusinessMessageReject` (MsgType=j, BusinessRejectReason=3) (DC-01).

### Rule DC-3 — Dedicated Port

Drop copy sessions are served on a **dedicated FIX acceptor port** (port C), separate from order entry (port A) and market data (port B) (DC-02).

*As built (T-0182):* a drop-copy session's Logon on the order-entry port is refused, in every FIX version, after its password is checked. There is a WARN and no Logout. Before, it was accepted there and served as drop copy. In the same way, only a session configured for drop copy can log on at the drop-copy port. Before, an order-entry participant could log on and enter orders there.

### Rule DC-4 — Firm Association

Each drop copy session is associated with one or more **firms**. A firm is identified by a `firmId` string configured per session (DC-03).

Each order-entry session is associated with exactly one firm via its `firmId` configuration. If no `firmId` is configured for an order-entry session, its fills are not eligible for drop copy (DC-04).

### Rule DC-5 — Fill-Triggered TradeCaptureReport

When a fill occurs (ExecType=PartialFill or Fill) and either the aggressive or passive side belongs to firm X, a `TradeCaptureReport` (MsgType=AE) is sent to **all active drop copy sessions** subscribed to firm X (DC-05).

Each `TradeCaptureReport` carries **both sides** of the trade in a `NoSides` (tag 552) repeating group, regardless of which firm's drop copy session receives it. This gives the drop copy consumer full trade context (DC-06).

### Rule DC-6 — Off-Critical-Path Delivery

Drop copy fan-out must be **off the critical path**: the primary order-entry session's `ExecutionReport` delivery must not be delayed by drop copy processing. Drop copy delivery is asynchronous (DC-07).

### Rule DC-7 — Gap-Fill on Reconnect

If a drop copy session is not connected when a fill occurs, the `TradeCaptureReport` is stored in the drop copy session's QFJ FileStore. On reconnect, the client receives missed reports via standard FIX `ResendRequest` gap-fill (DC-08).

*As built (T-0307, ADR 049 §6):* every configured drop-copy session has a subscription from start-up, so the reports made before its first logon of the run queue for it (bounded by `market.drop-copy.queue-size`, a full queue dropping and counting) and are sent at that logon. A clean logout keeps the queue for the next logon; before, a subscription existed only from a session's logon to its logout. Both mechanisms, order book and RFQ.

### Rule DC-8 — Fill Events Only

Only **fill events** trigger drop copy. Order lifecycle events (New, Cancelled, Rejected, Replace) and `OrderCancelReject` messages are **not** sent to drop copy sessions (DC-09).

### Rule DC-9 — Session-Level Messages

Drop copy sessions support standard FIX session-level messages: Logon (A), Logout (5), Heartbeat (0), TestRequest (1), ResendRequest (2), SequenceReset (4) — handled by QuickFIX/J (DC-10).

### Rule DC-10 — Logon Gating

Drop copy sessions are subject to the same logon gating as order-entry sessions: recovery must be complete before logon is accepted (DC-11).

### Rule DC-11 — Multiple Sessions Per Firm

A firm may have **zero or more** drop copy sessions. Zero means no drop copy for that firm. Multiple means all receive the same reports (DC-12).

### Rule DC-12 — Session Configuration

Drop copy sessions are configured via YAML (or JDBC) alongside order-entry sessions, distinguished by a `session-type` field (`ORDER_ENTRY`, `DROP_COPY`, `MARKET_DATA`) (DC-13).

The `SenderCompID`/`TargetCompID` pair for a drop copy session must be globally unique across all session types (order entry, market data, drop copy) (DC-14).

### Rule DC-13 — TradeReportID

Each `TradeCaptureReport` includes a unique `TradeReportID` (tag 571), server-assigned and monotonically increasing (DC-15).

*As built (T-0307):* one counter for the reports of both mechanisms. The id both sides of a trade share is in TrdMatchID (880): the order-book fill id, or the RFQ trade id. Every report also carries TrdType (828) 0 and TrdSubType (829) for its mechanism (`market.drop-copy.trd-sub-type.order-book`, default 1; `.rfq`, default 2; -1 omits it), and an RFQ report SecondaryExecID (527), the trade id.

### Rule DC-14 — TradeReportTransType

`TradeReportTransType` (tag 487) is `0` (New) for normal fills; `1` (Cancel) for trade busts (see Feature 022); `2` (Replace) for trade corrections (DC-16).

### Rule DC-15 — Per-Session SPSC Queue

Drop copy delivery uses a dedicated SPSC queue per drop copy session to isolate slow consumers. If the queue is full, the report is retained in the QFJ FileStore but not delivered until the consumer drains. A counter tracks dropped deliveries (DC-17).

### Rule DC-16 — No Market Data on Drop Copy

Drop copy sessions do **not** receive market data. A `MarketDataRequest` (V) on a drop copy session produces a `BusinessMessageReject` (DC-18).

### Rule DC-17 — Configuration Keys

Configuration: `market.drop-copy.port` (integer, required if any drop copy sessions are configured); `market.drop-copy.queue-size` (integer, default 4096, per-session SPSC queue capacity) (DC-19).

### Rule DC-18 — Metrics

Metrics: `drop_copy_reports_delivered_total` (counter, per firm), `drop_copy_reports_queued` (gauge, per session), `drop_copy_queue_full_total` (counter, per session) (DC-20).

### Rule DC-19 — Cross-Firm Trades

When a trade involves two firms that both have drop copy sessions, each firm's drop copy session(s) receive an independent `TradeCaptureReport` for the same trade (same `TradeReportID`) (DC-21).

### Rule DC-19a — Feature Enable Flag

Drop copy is an optional feature controlled by the `market.drop-copy.enabled` configuration flag (default `false`). When `false`, no drop copy infrastructure is instantiated: `DropCopyDispatcher`, `TradeCaptureReportBuilder`, and `TradeReportIdGenerator` are not created; `MarketAcceptor` does not register drop copy sessions; no `DROP_COPY` session type is accepted on port C.

Setting `market.drop-copy.enabled=false` while `DROP_COPY` sessions are configured in the sessions list is a configuration error detected by `MarketConfigValidator` at startup.

### Rule DC-20 — TradeCaptureReport Message Format

#### Header and Trade-Level Fields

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

#### NoSides Repeating Group (tag 552)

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

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-DC-01 | A fill on an order-entry session produces a `TradeCaptureReport` (MsgType=AE) on the firm's drop copy session | Integration + System [^p81-deferred] |
| AC-DC-02 | `TradeCaptureReport` contains `NoSides` group with both buy-side and sell-side entries, each with correct `OrderID`, `ClOrdID`, `Side`, `Account`, `CumQty`, `LeavesQty` | Unit ([`TradeCaptureReportBuilderTest`](../../../../market-session/src/test/java/com/soliscode/market/session/TradeCaptureReportBuilderTest.java)) + System [^p81-deferred] |
| AC-DC-03 | NewOrderSingle (D) on a drop copy session returns BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-DC-04 | OrderCancelRequest (F) on a drop copy session returns BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-DC-05 | MarketDataRequest (V) on a drop copy session returns BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-DC-06 | Drop copy session disconnects, fills continue for the firm, drop copy reconnects and receives missed TradeCaptureReports via ResendRequest | System [^p81-deferred] |
| AC-DC-07 | Order-entry session with no firmId produces no drop copy fan-out on fill | Unit |
| AC-DC-08 | Multiple drop copy sessions for the same firm all receive the same TradeCaptureReport | Unit ([`DropCopyDispatcherFanoutTest.should_fanOutToAllSessionsOfSameFirm_whenFirmHasMultipleDcSessions`](../../../../market-session/src/test/java/com/soliscode/market/session/DropCopyDispatcherFanoutTest.java)) + System [^p81-deferred] |
| AC-DC-09 | Non-fill events (New, Cancelled, Rejected, Replace) do **not** produce a TradeCaptureReport | Unit |
| AC-DC-10 | Drop copy fan-out does not delay the primary ExecutionReport delivery to the order-entry session | Performance |
| AC-DC-11 | Drop copy session logon rejected when recovery is incomplete | Integration |
| AC-DC-12 | Metrics counter increments on each delivered TradeCaptureReport | Unit |
| AC-DC-13 | Drop copy queue-full counter increments when queue capacity is exceeded | Unit |
| AC-DC-14 | Trade between two firms with drop copy: both firms' drop copy sessions receive the TradeCaptureReport | Unit ([`DropCopyDispatcherFanoutTest.should_isolatePerFirm_whenMultipleSessionsAcrossMultipleFirms`](../../../../market-session/src/test/java/com/soliscode/market/session/DropCopyDispatcherFanoutTest.java)) + System [^p81-deferred] |
| AC-DC-15 | Trade within the same firm (self-trade): firm's drop copy receives exactly one TradeCaptureReport | Unit ([`DropCopyDispatcherFanoutTest.should_neverDeliverToUnrelatedFirm_whenSelfTradeFansOutToSingleFirm`](../../../../market-session/src/test/java/com/soliscode/market/session/DropCopyDispatcherFanoutTest.java)) |
| AC-DC-16 | `TradeReportID` is unique and monotonically increasing across all TradeCaptureReports | Unit ([`TradeCaptureReportBuilderTest.shouldAssignMonotonicTradeReportIdsAcrossSuccessiveBuilds`](../../../../market-session/src/test/java/com/soliscode/market/session/TradeCaptureReportBuilderTest.java)) |
| **AC-DC-22** | **(Regulatory)** A `TradeCaptureReport` for a fill between firms A and B is **never** delivered to the drop copy session of any unrelated firm C | Unit ([`DropCopyDispatcherFanoutTest.should_neverDeliverToUnrelatedFirm_whenCrossFirmTradeFansOut`](../../../../market-session/src/test/java/com/soliscode/market/session/DropCopyDispatcherFanoutTest.java)) + System [^p81-deferred] |

[^p81-deferred]: **Phase 8.1 deferral.** All four planned `DropCopySystemTest` scenarios — `dropCopy_receivesMirrorOfExecutionReports`, `dropCopyPairedTcrForAggressorAndPassive`, `dropCopyReconnectResendsRecentReports`, `dropCopyIsolationNeverReceivesUnrelatedFirms` — are deferred until the four wiring gaps documented in the Phase 8.1 progress entry are closed. The dispatcher's firm-isolation logic (AC-DC-22) is fully covered by the new unit tests; the unit-level invariant gives the regulatory guarantee at the dispatcher boundary, but no end-to-end FIX-wire system test is in place yet because no `DROP_COPY` session can currently be wired in topology-A. **Phase A.2 of `docs/implementation-gap-plan.md` fixed the cross-session pairing bug** that previously caused the per-`SessionHandler` pairing to silently drop every cross-session fill: pairing now lives in [`TradePairingCoordinator`](../../../../market-session/src/main/java/com/soliscode/market/session/TradePairingCoordinator.java), invoked from `SessionResponsePoller` (single-threaded, sees both legs of every fill), and is unit-tested by [`TradePairingCoordinatorTest`](../../../../market-session/src/test/java/com/soliscode/market/session/TradePairingCoordinatorTest.java) including the cross-session regression case and a flyweight-safety test. The four wiring gaps that remain (drop-copy disabled in topology A, no `SessionType.DROP_COPY` YAML mapping, `DropCopyConsumerThread` never started, no `DropCopyFIXAcceptor` port C) are scheduled for **Phase E** of the implementation gap plan.

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.drop-copy.port` | integer | required (if DC sessions configured) | Dedicated FIX acceptor port for drop copy sessions |
| `market.drop-copy.max-sessions` | integer | `10` | Maximum simultaneous active drop copy sessions. Each session has its own SPSC queue (size `market.drop-copy.queue-size`) iterated by the drop copy consumer thread; high session counts increase per-cycle consumer overhead. Recommended maximum for production: 20. Logon is rejected with `Logout` (`Text="Drop copy session limit reached"`) when the limit is exceeded. |
| `market.drop-copy.queue-size` | integer | `4096` | Per-session SPSC queue capacity |
| `market.drop-copy.store-path` | string | `./data/drop-copy-sessions` | FileStore path for drop copy session persistence |
| `market.sessions[*].session-type` | `ORDER_ENTRY`, `DROP_COPY`, `MARKET_DATA` | `ORDER_ENTRY` | Session type discriminator |
| `market.sessions[*].firm-id` | string | null | Firm identifier for drop copy fan-out |

### Session Configuration (YAML — firm-nested model)

```yaml
market:
  drop-copy:
    port: 9880
    queue-size: 4096
  firms:
    - name: "FIRMA"
      sessions:
        - target-comp-id: FIRMA-OE
          cancel-on-disconnect: true
        - target-comp-id: FIRMA-DC
          session-type: DROP_COPY
    - name: "FIRMB"
      sessions:
        - target-comp-id: FIRMB-OE
          cancel-on-disconnect: true
        - target-comp-id: FIRMB-DC1
          session-type: DROP_COPY
        - target-comp-id: FIRMB-DC2
          session-type: DROP_COPY
  sessions:
    acceptor-comp-id: EXCHANGE
    list:
      - target-comp-id: MDCLIENT1
        session-type: MARKET_DATA
```

> Drop-copy sessions are nested under the same firm as their associated
> order-entry sessions. This structural association replaces the
> `firm-id` cross-reference from the original flat session model.
> `FIRMA-DC` receives TradeCaptureReports for fills involving `FIRMA-OE`
> because both share the `FIRMA` firm identity.

## Edge Cases

- Drop copy session disconnects mid-day: Reports stored in QFJ FileStore; replayed via ResendRequest on reconnect (DC-08).
- No drop copy session configured for a firm: No fan-out occurs; zero overhead (DC-12).
- Drop copy queue full: Report is not lost — it is in the FileStore; delivery resumes when queue drains; counter incremented (DC-17).
- Order-entry session has no firmId: No drop copy fan-out for that session's fills (DC-04).
- Drop copy session receives NewOrderSingle: BusinessMessageReject returned (DC-01).
- Drop copy session receives MarketDataRequest: BusinessMessageReject returned (DC-18).
- Multiple drop copy sessions for same firm: All receive identical TradeCaptureReports (DC-12).
- Both sides of a trade belong to the same firm: One TradeCaptureReport sent to the firm's drop copy session(s); not duplicated.
- Both sides of a trade belong to different firms with drop copy: Each firm's drop copy session(s) receive the same TradeCaptureReport independently (DC-21).
- Order lifecycle event (New, Cancel, Replace): Not sent to drop copy; only fills trigger TradeCaptureReport (DC-09).
- Trade bust (Feature 022): TradeCaptureReport with TradeReportTransType=1 (Cancel) sent to drop copy (DC-16).
- Batch file export of trades: Out of scope for v1; drop copy is real-time FIX only; batch export is a future version feature.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [001 — CLOB Matching](../001-clob-matching-engine/requirements.md) | Fill events are the trigger for TradeCaptureReport generation |
| [005 — FIX Session](../005-fix-session/requirements.md) | SessionConfig extended with session-type and firm-id |
| [002 — Order Lifecycle](../002-order-lifecycle/requirements.md) | ExecutionReportBuilder gains TradeCaptureReportBuilder + DropCopyDispatcher dependencies |
| [008 — Cancel on Disconnect](../008-cancel-on-disconnect/requirements.md) | CoD-generated Cancelled events do not trigger drop copy |
| [009 — Persistence/Recovery](../009-persistence/requirements.md) | Drop copy sessions rely on QFJ FileStore for gap-fill |
| [022 — Trade Bust](../022-trade-bust-correction/README.md) | Trade busts produce TradeCaptureReport with TradeReportTransType=1 |
