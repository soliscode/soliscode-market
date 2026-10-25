# Skill: FIX Protocol

> Project-specific FIX protocol standards and conventions. Read and apply these rules when implementing or reviewing any code that handles FIX messages, translates between FIX and internal domain types, or produces FIX-formatted output.

For authoritative FIX spec details, see the [references/](references/) directory within this skill.

---

## 1. Version and Scope

- **Target version:** FIX 4.4 exclusively. Do not use FIX 5.0 or FIXT 1.1 features.
- **BeginString:** `FIX.4.4` for all sessions (order entry, market data, admin, drop copy).
- **Session layer:** QuickFIX/J manages session-level messages (Logon, Logout, Heartbeat, TestRequest, SequenceReset, ResendRequest, Reject).

## 2. Implemented Message Types

### Order Entry (Port A)

| MsgType | Name | Direction | Usage |
|---------|------|-----------|-------|
| D | NewOrderSingle | Inbound | New order submission |
| F | OrderCancelRequest | Inbound | Cancel by ClOrdID/OrigClOrdID |
| G | OrderCancelReplaceRequest | Inbound | Cancel-replace (price/qty modification) |
| 8 | ExecutionReport | Outbound | Acks, fills, cancels, rejects, replaces, expirations |
| 9 | OrderCancelReject | Outbound | Cancel/replace rejection |
| H | OrderStatusRequest | Inbound | Order status query |

### RFQ/Quotes (Port A)

| MsgType | Name | Direction | Usage |
|---------|------|-----------|-------|
| R | QuoteRequest | Inbound | RFQ initiation |
| S | Quote | Inbound | Dealer quote response |
| AJ | QuoteResponse | Inbound | Requester accept/reject/counter |
| AI | QuoteStatusReport | Outbound | Quote lifecycle updates |
| AG | QuoteRequestReject | Outbound | RFQ rejection |
| Z | QuoteCancel | Inbound | Dealer quote withdrawal |
| b | MassQuoteAcknowledgement | Outbound | Mass quote ack/reject |

### Market Data (Port B)

| MsgType | Name | Direction | Usage |
|---------|------|-----------|-------|
| V | MarketDataRequest | Inbound | Subscribe/unsubscribe |
| W | MarketDataSnapshotFullRefresh | Outbound | Full depth snapshot |
| X | MarketDataIncrementalRefresh | Outbound | Incremental updates |
| Y | MarketDataRequestReject | Outbound | Subscription rejection |

### Admin (Port C)

| MsgType | Name | Direction | Usage |
|---------|------|-----------|-------|
| h | TradingSessionStatus | Outbound | Phase changes, kill switch notifications |
| AE | TradeCaptureReport | Outbound | Drop copy trade reports |

### Post-Trade

| MsgType | Name | Direction | Usage |
|---------|------|-----------|-------|
| AE | TradeCaptureReport | Outbound | Fill reports to drop copy sessions |

## 3. FIX-to-Domain Translation Rules

All FIX-to-domain translation happens in `FIXTranslator` (market-session). Domain modules never see FIX message objects.

### Field Mapping

| FIX Field (Tag) | Domain Field | Translation |
|-----------------|-------------|-------------|
| Symbol (55) | `instrumentId` | Lookup via `InstrumentRegistry`; reject if unknown |
| Side (54) | `Side` enum | `1` → `BUY`, `2` → `SELL` |
| OrdType (40) | `OrderType` enum | `1` → `MARKET`, `2` → `LIMIT`, `3` → `STOP`, `4` → `STOP_LIMIT` |
| TimeInForce (59) | `TimeInForce` enum | `0` → `DAY`, `1` → `GTC`, `3` → `IOC`, `4` → `FOK`, `6` → `GTD` |
| Price (44) | `price` (long) | Decimal → fixed-point × 10,000 |
| StopPx (99) | `stopPrice` (long) | Decimal → fixed-point × 10,000 |
| OrderQty (38) | `quantity` (long) | Direct integer mapping |
| MaxFloor (111) | `displayQty` (long) | Iceberg display clip; 0 if absent |
| MinQty (110) | `minQty` (long) | Minimum fill qty; 0 if absent |
| Account (1) | `accountId` (int) | Lookup via `AccountRegistry` |
| ClOrdID (11) | `clOrdId` (String) | Stored in `OrderContext`; copied to MatchingCommand for audit |
| SenderCompID (49) | `firmId` (int) | Lookup via `ParticipantRegistry` |

### Price Encoding

All internal prices are **signed 64-bit fixed-point** (price x 10,000):
- `$1.23` → `12300`
- `$0.0001` → `1`
- Unused price fields → `0`

Convert from FIX decimal on inbound; convert back to FIX decimal on outbound.

### Order Identity

- **orderId:** Upper 16 bits = `sessionId`, lower 48 bits = per-session monotonic counter
- **sessionId:** Allocated at Logon from `AtomicInteger` counter (low 16 bits); value 0 reserved
- **ExecID (tag 17):** Monotonically increasing via `ExecIdGenerator`; persisted across restarts
- **TradeReportID (tag 571):** Monotonically increasing via `TradeReportIdGenerator`

## 4. ExecutionReport Construction Rules

`ExecutionReportBuilder` translates `MatchingEvent` to FIX `ExecutionReport`:

| ExecType (150) | OrdStatus (39) | When |
|----------------|---------------|------|
| `0` (New) | `0` (New) | Order accepted |
| `1` (PartialFill) | `1` (PartiallyFilled) | Partial execution |
| `2` (Fill) | `2` (Filled) | Fully filled |
| `4` (Canceled) | `4` (Canceled) | Cancel confirmed |
| `5` (Replace) | depends on leavesQty | Cancel-replace confirmed |
| `8` (Rejected) | `8` (Rejected) | Order rejected |
| `C` (Expired) | `C` (Expired) | GTD/IOC/FOK expiry |

Required ExecutionReport fields: `OrderID` (37), `ExecID` (17), `ExecType` (150), `OrdStatus` (39), `Symbol` (55), `Side` (54), `LeavesQty` (151), `CumQty` (14), `AvgPx` (6).

On fills, also include: `LastPx` (31), `LastQty` (32).

## 5. Session Authentication

- **Password (tag 554):** Verified against bcrypt hashes from `market_sessions` JDBC table
- **mTLS:** When enabled, client certificate CN must match SenderCompID (`CertificateCompIdValidator`)
- **Auth failure throttling:** Consecutive failures per SenderCompID tracked; lockout after threshold (`AuthFailureThrottler`)

## 6. Rejection Conventions

| Rejection Source | FIX Response | Key Fields |
|-----------------|-------------|------------|
| Pre-trade validation | ExecutionReport with `ExecType=8` | `OrdRejReason` (103), `Text` (58) |
| Cancel/replace failure | OrderCancelReject (9) | `CxlRejReason` (102), `CxlRejResponseTo` (434) |
| Session-level error | Reject (3) | `SessionRejectReason` (373), `RefTagID` (371) |
| Business-level error | BusinessMessageReject (j) | `BusinessRejectReason` (380), `RefMsgType` (372) |
| RFQ rejection | QuoteRequestReject (AG) | `QuoteRequestRejectReason` (658) |
| Market data rejection | MarketDataRequestReject (Y) | `MDReqRejReason` (281) |

Rejection `Text` (tag 58) must be human-readable and describe the specific failure reason (e.g., "Order pool exhausted", "Sequencer queue full", "Kill switch active for session").

## 7. FIX Reference Documents

Authoritative FIX 4.4 / 5.0 / FIXT 1.1 specifications are available in [references/](references/) for detailed field tables, enumeration values, and message structures:

| File | Contents |
|------|----------|
| [version-overview.md](references/version-overview.md) | Version timeline, key changes per version |
| [session-layer.md](references/session-layer.md) | Logon, Logout, Heartbeat, TestRequest, Reject, SequenceReset, ResendRequest |
| [order-management.md](references/order-management.md) | NewOrderSingle, Cancel, CancelReplace, ExecutionReport, CancelReject |
| [market-data.md](references/market-data.md) | MarketDataRequest, Snapshot, IncrementalRefresh, Reject |
| [rfq-quotes.md](references/rfq-quotes.md) | QuoteRequest, Quote, QuoteResponse, QuoteStatusReport, QuoteCancel |
| [trade-reporting.md](references/trade-reporting.md) | TradeCaptureReport, Allocation, Confirmation |
| [fields.md](references/fields.md) | Tag number index with type, version availability, usage notes |
| [enumerations.md](references/enumerations.md) | All field value enumerations: OrdStatus, ExecType, OrdType, Side, TimeInForce, etc. |
