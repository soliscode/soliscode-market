# Feature 017 — Drop Copy: Tasks

## Phase 1 — Configuration and Session Type Infrastructure

### Task 1.1 — Extend SessionConfig with session-type and firm-id
**Module:** `market-session`
- Add `SessionType` enum: `ORDER_ENTRY`, `DROP_COPY`, `MARKET_DATA`
- Add `sessionType` field to `SessionConfig` (default `ORDER_ENTRY`)
- Add `firmId` field to `SessionConfig` (nullable String)
- Update YAML binding in `MarketProperties` to parse `session-type` and `firm-id`
- Unit test: config parsing with all session types

### Task 1.2 — Startup validation for session configuration
**Module:** `market-session`
- Validate every `DROP_COPY` session has a non-empty `firm-id` — fail to start otherwise
- Validate global uniqueness of `(SenderCompID, TargetCompID)` across all session types
- Validate `market.drop-copy.port` is set when any `DROP_COPY` sessions are configured
- Log warning when a `DROP_COPY` session's `firm-id` does not match any `ORDER_ENTRY` session's `firm-id`
- Unit tests for each validation rule (valid config, each failure mode)

### Task 1.3 — Add drop copy configuration properties
**Module:** `market-session`
- `market.drop-copy.port` (integer)
- `market.drop-copy.queue-size` (integer, default 4096)
- `market.drop-copy.store-path` (String, default `./data/drop-copy-sessions`)
- Bind into `MarketProperties`

## Phase 2 — DropCopyAcceptor

### Task 2.1 — Implement DropCopyAcceptor
**Module:** `market-session`
- Implement QFJ `Application` interface
- Configure `SocketAcceptor` on `market.drop-copy.port`
- Build `SessionSettings` from `DROP_COPY`-typed session configs
- `FileStoreFactory` with `market.drop-copy.store-path`
- `onLogon()`: recovery-complete gate (reuse `RecoveryHealthIndicator`)
- `onLogout()` / session disconnect handling

### Task 2.2 — Reject all application messages on drop copy sessions
**Module:** `market-session`
- `fromApp()` sends `BusinessMessageReject` (MsgType=j, BusinessRejectReason=3) for all inbound application messages
- Specific `Text` values for D, F, G (order entry), V (market data), and other message types
- Unit tests: NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest, MarketDataRequest each produce correct BusinessMessageReject

### Task 2.3 — Register/unregister drop copy sessions with DropCopyDispatcher
**Module:** `market-session`
- On logon: call `DropCopyDispatcher.register(sessionID, firmId)`
- On logout/disconnect: call `DropCopyDispatcher.unregister(sessionID, firmId)`
- Unit test: registration lifecycle

## Phase 3 — TradeCaptureReportBuilder

### Task 3.1 — Implement TradeCaptureReportBuilder
**Module:** `market-session`
- Construct FIX 4.4 `TradeCaptureReport` (MsgType=AE) from fill data
- Populate header fields: TradeReportID (571), TradeReportTransType (487), TrdType (828), Symbol (55), LastQty (32), LastPx (31), TradeDate (75), TransactTime (60), ExecID (17)
- Populate NoSides (552) repeating group with two entries (buy side and sell side)
- Each side entry: Side (54), OrderID (37), ClOrdID (11), Account (1), CumQty (14), LeavesQty (151), OrdStatus (39)
- Unit tests: correct message structure, field values, both sides populated

### Task 3.2 — Implement TradeIdGenerator
**Module:** `market-session`
- `AtomicLong` counter starting at 1
- `next()` returns monotonically increasing value, formatted as decimal string
- Unit test: uniqueness, monotonicity

### Task 3.3 — Implement aggressive/passive fill pairing in ExecutionReportBuilder
**Module:** `market-session`
- When a fill event arrives for the aggressive side, store fill data temporarily
- When the corresponding passive-side fill arrives (immediately after), invoke `TradeCaptureReportBuilder` with both sides
- Handle multi-level sweeps: aggressive side fills against multiple passive orders; each produces its own TradeCaptureReport
- Unit tests: single fill, multi-level sweep, partial fill

## Phase 4 — DropCopyDispatcher

### Task 4.1 — Implement DropCopyDispatcher firm-to-session index
**Module:** `market-session`
- `ConcurrentHashMap<String, List<DropCopySession>>` keyed on `firmId`
- `DropCopySession` record: `SessionID`, `SpscArrayQueue<Message>`, `firmId`
- `register()` and `unregister()` methods (thread-safe)
- Unit test: register, unregister, lookup by firmId

### Task 4.2 — Implement fanOut() method
**Module:** `market-session`
- Accept aggressiveFirmId, passiveFirmId, and TradeCaptureReport
- Deduplicate firmIds for self-trade (same firm on both sides → one report)
- Enqueue onto each drop copy session's SPSC queue for each participating firm
- Handle queue-full: skip enqueue, increment counter
- Unit tests: fan-out to single firm, both firms, self-trade dedup, no sessions, queue-full

### Task 4.3 — Implement drop copy consumer thread
**Module:** `market-session`
- Single thread that round-robin drains all SPSC queues
- Calls `Session.sendToTarget()` for each dequeued message
- Graceful shutdown: drain remaining messages before stopping
- Idle strategy: `LockSupport.parkNanos()` when no messages polled
- Unit test: messages dequeued and sent; shutdown drains remaining

## Phase 5 — Integration with ExecutionReportBuilder

### Task 5.1 — Wire TradeCaptureReportBuilder and DropCopyDispatcher into ExecutionReportBuilder
**Module:** `market-session`
- Add `TradeCaptureReportBuilder` and `DropCopyDispatcher` as dependencies
- On fill events only (ExecType=PartialFill or Fill): invoke builder, then dispatcher
- Look up `firmId` from `SessionConfig` via the `SessionHandler` for both aggressive and passive sessions
- No-op if neither side has a `firmId` configured
- Non-fill events (New, Cancelled, Rejected, Replace): no drop copy action

### Task 5.2 — Build firmId lookup for order-entry sessions
**Module:** `market-session`
- `SessionHandler` exposes `getFirmId()` derived from `SessionConfig`
- Lookup by sessionId (extracted from orderId upper 16 bits) to find firmId for passive side
- Pre-populate sessionId → firmId mapping at logon time

## Phase 6 — Spring Wiring and Startup

### Task 6.1 — Wire DropCopyAcceptor bean in market-app
**Module:** `market-app`
- Conditional bean: only created when `DROP_COPY` sessions exist in config
- Depends on `RecoveryHealthIndicator`, `DropCopyDispatcher`
- Started after `MarketAcceptor` and `MarketDataAcceptor`

### Task 6.2 — Wire TradeCaptureReportBuilder and DropCopyDispatcher beans
**Module:** `market-app`
- `TradeCaptureReportBuilder`: singleton bean with `TradeIdGenerator`
- `DropCopyDispatcher`: singleton bean; injected into `ExecutionReportBuilder` and `DropCopyAcceptor`
- Consumer thread started on context refresh, stopped on context close

## Phase 7 — Metrics

### Task 7.1 — Register drop copy metrics
**Module:** `market-session`
- `drop_copy_reports_delivered_total` (Counter, label: `firm_id`)
- `drop_copy_reports_queued` (Gauge, label: `session_id`)
- `drop_copy_queue_full_total` (Counter, label: `session_id`)
- `drop_copy_active_sessions` (Gauge, label: `firm_id`)
- Increment/update at appropriate points in `DropCopyDispatcher`

## Phase 8 — Integration Tests

### Task 8.1 — End-to-end TradeCaptureReport delivery test
- Start system with order-entry and drop copy sessions for the same firm
- Submit two crossing orders to produce a fill
- Verify drop copy session receives `TradeCaptureReport` (MsgType=AE) with correct TradeReportID, both sides in NoSides group
- Covers AC-DC-01, AC-DC-02

### Task 8.2 — Drop copy gap-fill test
- Connect drop copy session, then disconnect
- Generate fills for the firm
- Reconnect drop copy session
- Verify missed TradeCaptureReports delivered via ResendRequest
- Covers AC-DC-06

### Task 8.3 — Multiple drop copy sessions test
- Configure two drop copy sessions for the same firm
- Generate a fill
- Verify both sessions receive the TradeCaptureReport
- Covers AC-DC-08

### Task 8.4 — Cross-firm trade test
- Configure two firms (FIRMA, FIRMB) each with a drop copy session
- Trade between FIRMA and FIRMB
- Verify both firms' drop copy sessions receive the same TradeCaptureReport
- Covers AC-DC-14

### Task 8.5 — Self-trade deduplication test
- Configure a firm with a drop copy session
- Produce a self-trade (both sides same firm, SMP=NONE)
- Verify drop copy session receives exactly one TradeCaptureReport
- Covers AC-DC-15

### Task 8.6 — No drop copy for non-fill events test
- Connect drop copy session for a firm
- Submit an order (produces ExecType=New on order-entry session)
- Cancel the order (produces ExecType=Cancelled)
- Verify drop copy session receives zero messages
- Covers AC-DC-09

### Task 8.7 — Drop copy latency isolation test
- Measure primary ExecutionReport delivery time with and without active drop copy sessions
- Verify no measurable increase in primary delivery latency
- Covers AC-DC-10
