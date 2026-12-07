# Feature 017 — Drop Copy: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §2 for the in-scope statement.

---

## Rules

### Rule DC-1 — Drop Copy Overview

Drop copy provides read-only FIX sessions that receive `TradeCaptureReport` (MsgType=AE) messages for every fill involving a firm. These sessions are used by compliance, risk, and back-office systems that need real-time post-trade visibility without participating in order flow. Unlike ExecutionReport-based drop copy, TradeCaptureReport is purpose-built for post-trade reporting: each message describes a single trade with both counterparty sides, omitting order-lifecycle noise (New, Cancel, Replace, Rejected).

### Rule DC-2 — Read-Only Sessions

Drop copy sessions are **read-only**: they cannot submit orders, cancels, or cancel/replaces. Any order-entry message (D, F, G) received on a drop copy session is rejected with `BusinessMessageReject` (MsgType=j, BusinessRejectReason=3) (DC-01).

*As built (T-0606, ADR 064):* a TradeCaptureReportRequest (35=AD) is accepted: it is the one application message a drop-copy session may send (DC-7). Every other application message is rejected as above.

### Rule DC-3 — Dedicated Port

Drop copy sessions are served on a **dedicated FIX acceptor port** (port C), separate from order entry (port A) and market data (port B) (DC-02).

*As built (T-0182):* a drop-copy session's Logon on the order-entry port is refused, in every FIX version, after its password is checked. There is a WARN and no Logout. Before, it was accepted there and served as drop copy. In the same way, only a session configured for drop copy can log on at the drop-copy port. Before, an order-entry participant could log on and enter orders there.

*As built (T-0606, ADR 064):* on a matching cluster the drop-copy port is the `drop-copy` role's, not a gateway's (a gateway with `market.drop-copy.enabled` on a cluster is refused at start). Each role instance serves one partition, a set of firms (`market.drop-copy.partition`, `market.drop-copy.firms`, from the manifest's `dropCopy: { partition, firms, port }`); a firm is in at most one partition, and firm 0 in none. A drop-copy session whose firm is not its partition's is refused at Logon, and so is a session of firm 0. Each partition runs two instances, and either serves; the client is given both addresses. Off a matching cluster the port stays in the session process.

### Rule DC-4 — Firm Association

Each drop copy session is associated with one or more **firms**. A firm is identified by a `firmId` string configured per session (DC-03).

Each order-entry session is associated with exactly one firm via its `firmId` configuration. If no `firmId` is configured for an order-entry session, its fills are not eligible for drop copy (DC-04).

### Rule DC-5 — Fill-Triggered TradeCaptureReport

When a fill occurs (ExecType=PartialFill or Fill) and either the aggressive or passive side belongs to firm X, a `TradeCaptureReport` (MsgType=AE) is sent to **all active drop copy sessions** subscribed to firm X (DC-05).

Each `TradeCaptureReport` carries **both sides** of the trade in a `NoSides` (tag 552) repeating group, regardless of which firm's drop copy session receives it. This gives the drop copy consumer full trade context (DC-06).

*As built (T-0606, ADR 064):* reports are made from the matching output: a trade is the two fill records of one command with the same fill id, paired whatever their firms, and each side's `ClOrdID`, `ExecInst`, firm and the execution time come from the records. On a cluster the role reads every shard's output; off one the session process reads its outbound stream. Each session gets only trades where one of the two firms is its own, on every path (live, the default subscription and a request's snapshot), so a firm that shares a partition gets none of another firm's trades (AC-DC-22). Account is sent by name for a registered account; an unregistered account's text is not sent.

### Rule DC-6 — Off-Critical-Path Delivery

Drop copy fan-out must be **off the critical path**: the primary order-entry session's `ExecutionReport` delivery must not be delayed by drop copy processing. Drop copy delivery is asynchronous (DC-07).

*As built (T-0606, ADR 064):* on a matching cluster drop copy runs in a process of its own and reads the recorded output from followers, so it has no part in the order path. Off a cluster it reads the gateway's outbound stream after the ExecutionReports, and one sender thread sends each session's reports.

### Rule DC-7 — Gap-Fill on Reconnect

If a drop copy session is not connected when a fill occurs, the `TradeCaptureReport` is stored in the drop copy session's QFJ FileStore. On reconnect, the client receives missed reports via standard FIX `ResendRequest` gap-fill (DC-08).

*As built (T-0307, ADR 049 §6):* every configured drop-copy session has a subscription from start-up, so the reports made before its first logon of the run queue for it (bounded by `market.drop-copy.queue-size`, a full queue dropping and counting) and are sent at that logon. A clean logout keeps the queue for the next logon; before, a subscription existed only from a session's logon to its logout. Both mechanisms, order book and RFQ.

*As built (T-0606, ADR 064):* there is no FileStore, no queue and no ResendRequest gap-fill (`market.drop-copy.recovery` is `subscription`; sequence-number recovery is T-0611). A session starts at 1 at each Logon and gets a News message (35=B) saying what its default subscription covers and the earliest date and time kept, then the default subscription (`market.drop-copy.default-subscription`: `current-date`, every report of its instrument's current trading date or later, or `none`), then every report as it is read. A TradeCaptureReportRequest (35=AD, `TradeRequestType` 0) recovers the reports from a start it names, moved back by `market.drop-copy.recovery-margin`, within the window of `market.drop-copy.replay-days` trading dates; it is answered by a TradeCaptureReportRequestAck (35=AQ). A report made before the Logon or the request, within `market.drop-copy.resend-margin`, is marked `PossResend=Y`; a report's ids are always the same, so a client drops a repeat by 571. The window is in memory, rebuilt at start from the output on a cluster; off a cluster a restart loses it.

### Rule DC-8 — Fill Events Only

Only **fill events** trigger drop copy. Order lifecycle events (New, Cancelled, Rejected, Replace) and `OrderCancelReject` messages are **not** sent to drop copy sessions (DC-09).

### Rule DC-9 — Session-Level Messages

Drop copy sessions support standard FIX session-level messages: Logon (A), Logout (5), Heartbeat (0), TestRequest (1), ResendRequest (2), SequenceReset (4) — handled by QuickFIX/J (DC-10).

*As built (T-0606, ADR 064):* Artio handles them. A ResendRequest is answered with a gap fill, not the messages, until T-0611.

### Rule DC-10 — Logon Gating

Drop copy sessions are subject to the same logon gating as order-entry sessions: recovery must be complete before logon is accepted (DC-11).

*As built (T-0606, ADR 064):* on a matching cluster the role accepts Logons, and reports ready to the orchestrator, only once its reader has reached the end of every shard's recording after its start.

### Rule DC-11 — Multiple Sessions Per Firm

A firm may have **zero or more** drop copy sessions. Zero means no drop copy for that firm. Multiple means all receive the same reports (DC-12).

### Rule DC-12 — Session Configuration

Drop copy sessions are configured via YAML (or JDBC) alongside order-entry sessions, distinguished by a `session-type` field (`ORDER_ENTRY`, `DROP_COPY`, `MARKET_DATA`) (DC-13).

The `SenderCompID`/`TargetCompID` pair for a drop copy session must be globally unique across all session types (order entry, market data, drop copy) (DC-14).

### Rule DC-13 — TradeReportID

Each `TradeCaptureReport` includes a unique `TradeReportID` (tag 571), server-assigned and monotonically increasing (DC-15).

*As built (T-0307):* one counter for the reports of both mechanisms. The id both sides of a trade share is in TrdMatchID (880): the order-book fill id, or the RFQ trade id. Every report also carries TrdType (828) 0 and TrdSubType (829) for its mechanism (`market.drop-copy.trd-sub-type.order-book`, default 1; `.rfq`, default 2; -1 omits it), and an RFQ report SecondaryExecID (527), the trade id.

*As built (T-0606, ADR 064):* 571 is unique but no longer rises one by one. On a cluster 571 and ExecID (17) are both the first leg's `ExecID` (made from its record's identity: log incarnation, shard, record number), the same as the aggressor fill's ExecutionReport `ExecID`, for every recipient and every time it is sent. Off a cluster both are the fill id, and an RFQ trade's are `R` and the trade id.

### Rule DC-14 — TradeReportTransType

`TradeReportTransType` (tag 487) is `0` (New) for normal fills; `1` (Cancel) for trade busts (see Feature 022); `2` (Replace) for trade corrections (DC-16).

### Rule DC-15 — Per-Session SPSC Queue

Drop copy delivery uses a dedicated SPSC queue per drop copy session to isolate slow consumers. If the queue is full, the report is retained in the QFJ FileStore but not delivered until the consumer drains. A counter tracks dropped deliveries (DC-17).

*As built (T-0606, ADR 064):* there is no queue. Reports are kept in a window of `market.drop-copy.replay-days` trading dates (default 2, at least 2), and each logged-on session has a place in it; one sender thread sends each session's next reports in turn, and a send refused for back-pressure is tried again, so nothing is dropped. A slow session that falls behind loses nothing until its place's report leaves the window; it is then sent a Logout whose text says how many reports it was behind and the earliest date kept.

### Rule DC-16 — No Market Data on Drop Copy

Drop copy sessions do **not** receive market data. A `MarketDataRequest` (V) on a drop copy session produces a `BusinessMessageReject` (DC-18).

### Rule DC-17 — Configuration Keys

Configuration: `market.drop-copy.port` (integer, required if any drop copy sessions are configured); `market.drop-copy.queue-size` (integer, default 4096, per-session SPSC queue capacity) (DC-19).

*As built (T-0606, ADR 064):* `market.drop-copy.queue-size` and `market.drop-copy.store-path` are retired. New: `replay-days` (2), `resend-margin` (1s), `recovery-margin` (1m), `default-subscription` (`current-date`), `recovery` (`subscription`), and for the role `partition`, `firms`, `replay-endpoint`, `archive-response-endpoint`, `egress-endpoint` and `aeron-dir` (all under `market.drop-copy.`; `settings.md` has them).

### Rule DC-18 — Metrics

Metrics: `drop_copy_reports_delivered_total` (counter, per firm), `drop_copy_reports_queued` (gauge, per session), `drop_copy_queue_full_total` (counter, per session) (DC-20).

*As built (T-0606, ADR 064):* there are no queues, so there is no queue gauge and no queue-full counter.

### Rule DC-19 — Cross-Firm Trades

When a trade involves two firms that both have drop copy sessions, each firm's drop copy session(s) receive an independent `TradeCaptureReport` for the same trade (same `TradeReportID`) (DC-21).

### Rule DC-19a — Feature Enable Flag

Drop copy is an optional feature controlled by the `market.drop-copy.enabled` configuration flag (default `false`). When `false`, no drop copy infrastructure is instantiated: `DropCopyDispatcher`, `TradeCaptureReportBuilder`, and `TradeReportIdGenerator` are not created; `MarketAcceptor` does not register drop copy sessions; no `DROP_COPY` session type is accepted on port C.

Setting `market.drop-copy.enabled=false` while `DROP_COPY` sessions are configured in the sessions list is a configuration error detected by `MarketConfigValidator` at startup.

*As built (T-0606, ADR 064):* `DropCopyDispatcher` and `TradeReportIdGenerator` are gone. Off a matching cluster the flag turns drop copy on in the session process (`DropCopyConfiguration`); on a cluster drop copy runs only in the `drop-copy` role (`DropCopyRoleConfiguration`), and the flag on a gateway is refused at start.

### Rule DC-20 — TradeCaptureReport Message Format

#### Header and Trade-Level Fields

| Tag | Name | Value / Source |
|-----|------|----------------|
| 35 | MsgType | `AE` (TradeCaptureReport) |
| 571 | TradeReportID | Server-assigned unique trade identifier; the first leg's `ExecID` on a cluster, the fill id off one (T-0606; not monotonic) |
| 487 | TradeReportTransType | `0`=New (normal fill), `1`=Cancel (trade bust), `2`=Replace (trade correction) |
| 828 | TrdType | `0` (Regular Trade) |
| 55 | Symbol | Instrument symbol |
| 32 | LastQty | Fill quantity |
| 31 | LastPx | Fill price (fixed-point, converted to decimal for FIX) |
| 75 | TradeDate | Date of the trade (YYYYMMDD) |
| 60 | TransactTime | Timestamp of the fill: the record's execution time in venue time (T-0606) |
| 17 | ExecID | Execution identity from the matching layer: the first leg's `ExecID`, as on its ExecutionReport (T-0606) |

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

*As built:* `CumQty`, `LeavesQty` and `OrdStatus` have never been sent (noted on T-0412). `PossResend` (97) is `Y` on a report that may be a repeat (DC-7).

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-DC-01 | A fill on an order-entry session produces a `TradeCaptureReport` (MsgType=AE) on the firm's drop copy session | Integration + System [^p81-deferred] |
| AC-DC-02 | `TradeCaptureReport` contains `NoSides` group with both buy-side and sell-side entries, each with correct `OrderID`, `ClOrdID`, `Side`, `Account`, `CumQty`, `LeavesQty` | Unit ([`TradeCaptureReportBuilderTest`](../../../../market-session/src/test/java/com/soliscode/market/session/TradeCaptureReportBuilderTest.java)) + System [^p81-deferred] |
| AC-DC-03 | NewOrderSingle (D) on a drop copy session returns BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-DC-04 | OrderCancelRequest (F) on a drop copy session returns BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-DC-05 | MarketDataRequest (V) on a drop copy session returns BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-DC-06 | Drop copy session disconnects, fills continue for the firm, drop copy reconnects and receives the missed TradeCaptureReports (T-0606: by its default subscription or a TradeCaptureReportRequest, repeats marked `PossResend=Y` with the same 571; ResendRequest recovery is T-0611) | System ([`DropCopyRoleSystemTest`](../../../../market-system-tests/src/test/java/com/soliscode/market/systemtest/DropCopyRoleSystemTest.java)) + Unit ([`DropCopyServiceTest`](../../../../market-session/src/test/java/com/soliscode/market/session/DropCopyServiceTest.java)) |
| AC-DC-07 | Order-entry session with no firmId produces no drop copy fan-out on fill | Unit |
| AC-DC-08 | Multiple drop copy sessions for the same firm all receive the same TradeCaptureReport | Unit, before T-0606 (`DropCopyDispatcherFanoutTest`, removed with the dispatcher); since T-0606 every logged-on session of the firm takes the same reports from the window ([`DropCopyService`](../../../../market-session/src/main/java/com/soliscode/market/session/DropCopyService.java)) + System [^p81-deferred] |
| AC-DC-09 | Non-fill events (New, Cancelled, Rejected, Replace) do **not** produce a TradeCaptureReport | Unit |
| AC-DC-10 | Drop copy fan-out does not delay the primary ExecutionReport delivery to the order-entry session | Performance |
| AC-DC-11 | Drop copy session logon rejected when recovery is incomplete (T-0606: on a cluster, until the role's reader has caught up with every shard) | Integration + System ([`DropCopyRoleSystemTest`](../../../../market-system-tests/src/test/java/com/soliscode/market/systemtest/DropCopyRoleSystemTest.java)) |
| AC-DC-12 | Metrics counter increments on each delivered TradeCaptureReport | Unit |
| AC-DC-13 | ~~Drop copy queue-full counter increments when queue capacity is exceeded~~ *T-0606: no queue.* A slow session whose place leaves the window is logged out with a text saying how far behind it was and the earliest date kept | Unit ([`DropCopyServiceTest.aSlowSessionIsLoggedOutAndTold`](../../../../market-session/src/test/java/com/soliscode/market/session/DropCopyServiceTest.java)) |
| AC-DC-14 | Trade between two firms with drop copy: both firms' drop copy sessions receive the TradeCaptureReport | Unit ([`DropCopyServiceTest.aTradeIsItsTwoFillsWhateverTheirFirms`](../../../../market-session/src/test/java/com/soliscode/market/session/DropCopyServiceTest.java)) + System [^p81-deferred] |
| AC-DC-15 | Trade within the same firm (self-trade): firm's drop copy receives exactly one TradeCaptureReport | Unit, before T-0606 (`DropCopyDispatcherFanoutTest`, removed); since T-0606 a trade is one report however many of its sides are the session's firm ([`DropCopyService`](../../../../market-session/src/main/java/com/soliscode/market/session/DropCopyService.java)) |
| AC-DC-16 | `TradeReportID` is unique across all TradeCaptureReports, and the same for every recipient and every send of one trade (T-0606: no longer monotonically increasing) | Unit ([`DropCopyServiceTest`](../../../../market-session/src/test/java/com/soliscode/market/session/DropCopyServiceTest.java)) + System ([`DropCopyRoleSystemTest`](../../../../market-system-tests/src/test/java/com/soliscode/market/systemtest/DropCopyRoleSystemTest.java)) |
| **AC-DC-22** | **(Regulatory)** A `TradeCaptureReport` for a fill between firms A and B is **never** delivered to the drop copy session of any unrelated firm C | Unit ([`DropCopyServiceTest.aSessionGetsOnlyItsOwnFirmsTrades`](../../../../market-session/src/test/java/com/soliscode/market/session/DropCopyServiceTest.java)) + System [^p81-deferred] |

[^p81-deferred]: **Phase 8.1 deferral.** All four planned `DropCopySystemTest` scenarios — `dropCopy_receivesMirrorOfExecutionReports`, `dropCopyPairedTcrForAggressorAndPassive`, `dropCopyReconnectResendsRecentReports`, `dropCopyIsolationNeverReceivesUnrelatedFirms` — are deferred until the four wiring gaps documented in the Phase 8.1 progress entry are closed. The dispatcher's firm-isolation logic (AC-DC-22) is fully covered by the new unit tests; the unit-level invariant gives the regulatory guarantee at the dispatcher boundary, but no end-to-end FIX-wire system test is in place yet because no `DROP_COPY` session can currently be wired in topology-A. **Phase A.2 of `docs/implementation-gap-plan.md` fixed the cross-session pairing bug** that previously caused the per-`SessionHandler` pairing to silently drop every cross-session fill: pairing now lives in [`TradePairingCoordinator`](../../../../market-session/src/main/java/com/soliscode/market/session/TradePairingCoordinator.java), invoked from `SessionResponsePoller` (single-threaded, sees both legs of every fill), and is unit-tested by [`TradePairingCoordinatorTest`](../../../../market-session/src/test/java/com/soliscode/market/session/TradePairingCoordinatorTest.java) including the cross-session regression case and a flyweight-safety test. The four wiring gaps that remain (drop-copy disabled in topology A, no `SessionType.DROP_COPY` YAML mapping, `DropCopyConsumerThread` never started, no `DropCopyFIXAcceptor` port C) are scheduled for **Phase E** of the implementation gap plan. *As built (T-0606, ADR 064):* `TradePairingCoordinator` is gone: [`DropCopyPairer`](../../../../market-session/src/main/java/com/soliscode/market/session/DropCopyPairer.java) pairs a trade's two fill records by fill id from the output; `DropCopySystemTest` and `TopologyCDropCopySystemTest` run off a cluster and `DropCopyRoleSystemTest` on one.

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.drop-copy.port` | integer | required (if DC sessions configured) | Dedicated FIX acceptor port for drop copy sessions |
| `market.drop-copy.max-sessions` | integer | `10` | Maximum simultaneous active drop copy sessions. Each session has its own SPSC queue (size `market.drop-copy.queue-size`) iterated by the drop copy consumer thread; high session counts increase per-cycle consumer overhead. Recommended maximum for production: 20. Logon is rejected with `Logout` (`Text="Drop copy session limit reached"`) when the limit is exceeded. |
| ~~`market.drop-copy.queue-size`~~ | integer | `4096` | Retired by T-0606 (ADR 064): no queue |
| ~~`market.drop-copy.store-path`~~ | string | `./data/drop-copy-sessions` | Retired by T-0606 (ADR 064): no FileStore |
| `market.drop-copy.replay-days`, `.resend-margin`, `.recovery-margin`, `.default-subscription`, `.recovery`, `.partition`, `.firms`, `.replay-endpoint`, `.archive-response-endpoint`, `.egress-endpoint`, `.aeron-dir` | | | T-0606 (ADR 064): the window, the marking, recovery, and the `drop-copy` role's partition and reader. `settings.md` has each |
| `market.sessions[*].session-type` | `ORDER_ENTRY`, `DROP_COPY`, `MARKET_DATA` | `ORDER_ENTRY` | Session type discriminator |
| `market.sessions[*].firm-id` | string | null | Firm identifier for drop copy fan-out |

### Session Configuration (YAML — firm-nested model)

```yaml
market:
  drop-copy:
    port: 9880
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

- Drop copy session disconnects mid-day: *as built (T-0606)* at its next Logon it gets the current date's reports again by its default subscription, repeats marked `PossResend=Y`, and can ask for older ones within the window by a TradeCaptureReportRequest (DC-7).
- No drop copy session configured for a firm: No fan-out occurs; zero overhead (DC-12).
- Drop copy session slow: *as built (T-0606)* it falls behind in the window and loses nothing; once its place leaves the window it is logged out and told (DC-15).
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
| [002 — Order Lifecycle](../002-order-lifecycle/requirements.md) | ExecutionReportBuilder gains TradeCaptureReportBuilder + DropCopyDispatcher dependencies (*T-0606:* drop copy reads the fill records, not the ExecutionReports) |
| [008 — Cancel on Disconnect](../008-cancel-on-disconnect/requirements.md) | CoD-generated Cancelled events do not trigger drop copy |
| [009 — Persistence/Recovery](../009-persistence/requirements.md) | Drop copy sessions rely on QFJ FileStore for gap-fill. *T-0606:* no store; recovery from the window (DC-7) |
| [022 — Trade Bust](../022-trade-bust-correction/README.md) | Trade busts produce TradeCaptureReport with TradeReportTransType=1 |
