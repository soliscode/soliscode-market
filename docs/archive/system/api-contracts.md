# Electronic Market — API Contracts

> Wire message definitions expressed in language-agnostic terms. FIX protocol field names and semantics are included here as they define the external API contract. For binary encoding specifics (SBE templateId values, DirectBuffer usage, generated codec location), see [../../tech-design/reference/framework-patterns.md](../../tech-design/reference/framework-patterns.md).

---

## 1. MatchingCommand (Session Layer → Matching Layer)

Sent from the session layer to the matching layer via the inbound MPSC transport channel. Contains only matching-critical fields; all session context is retained in the session layer.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Command type | Unsigned 8-bit integer | 1 byte | 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll |
| Session identity | Unsigned 16-bit integer | 2 bytes | Upper 16 bits of order identity; set for CancelAll to identify session |
| Instrument identity | Signed 32-bit integer | 4 bytes | Integer symbol mapping from config |
| Order identity | Signed 64-bit integer | 8 bytes | Upper 16 bits = session identity; lower 48 bits = per-session counter |
| Side | Unsigned 8-bit integer | 1 byte | 0=Buy, 1=Sell |
| Order type | Unsigned 8-bit integer | 1 byte | 0=Limit, 1=Market, 2=IOC, 3=FOK, 4=Stop, 5=StopLimit |
| Account identity | Signed 32-bit integer | 4 bytes | Integer account ID mapped by session layer from FIX tag 1 (Account); 0 if no account supplied or SMP=NONE |
| Firm identity | Signed 32-bit integer | 4 bytes | Integer firm ID mapped by session layer from `ParticipantRegistry.firmId`; 0 if firm-level SMP is not configured |
| Price | Signed 64-bit integer | 8 bytes | Fixed-point × 10,000; 0 for market orders |
| Stop price | Signed 64-bit integer | 8 bytes | Fixed-point × 10,000; 0 if not applicable |
| Quantity | Signed 64-bit integer | 8 bytes | Order quantity in shares/contracts |
| Display quantity | Signed 64-bit integer | 8 bytes | Iceberg display clip size; 0 = non-iceberg (regular order); see [Feature 023](../features/023-iceberg-orders/requirements.md) |
| Minimum quantity | Signed 64-bit integer | 8 bytes | Minimum fill quantity per execution (FIX tag 110); 0 if not specified |
| *(padding)* | — | 7 bytes | Alignment to 8-byte boundary |
| **Total** | | **72 bytes** | |

---

## 2. MatchingEvent (Matching Layer → Session Layer)

Sent from the matching layer to the session layer via the per-session SPSC transport channel.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Event type | Unsigned 8-bit integer | 1 byte | 1=ExecReport, 2=BookChanged (off-path), 3=PriceReference (session SPSC) |
| Order identity | Signed 64-bit integer | 8 bytes | Key into session-layer order-context store |
| Execution type | Unsigned 8-bit integer | 1 byte | 0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired |
| Fill price | Signed 64-bit integer | 8 bytes | Fixed-point × 10,000; 0 if no fill this event |
| Fill quantity | Signed 64-bit integer | 8 bytes | Quantity of this fill; 0 if no fill |
| Leaves quantity | Signed 64-bit integer | 8 bytes | Remaining open quantity |
| Cumulative quantity | Signed 64-bit integer | 8 bytes | Total filled quantity to date |
| *(padding)* | — | 2 bytes | Alignment |
| **Total** | | **44 bytes** | |

---

## 3. PriceReference Event (Matching Layer → Session Layer, per-session SPSC)

Emitted by the instrument processor whenever the best bid or best ask price changes for an instrument — the same trigger as the BookChanged event. Received by the session layer's best-price cache to support the `BEST_OPPOSITE` price band check in pre-trade validation. In single-process topology this is a direct object reference; in multi-process topology it is encoded on the same SPSC transport channel as execution reports.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Event type | Unsigned 8-bit integer | 1 byte | 3=PriceReference |
| *(padding)* | — | 3 bytes | Alignment |
| Instrument identity | Signed 32-bit integer | 4 bytes | |
| Best bid price | Signed 64-bit integer | 8 bytes | Fixed-point × 10,000; 0 if no bid |
| Best ask price | Signed 64-bit integer | 8 bytes | Fixed-point × 10,000; 0 if no ask |
| **Total** | | **24 bytes** | |

---

## 4. BookChanged Event (Matching Layer → Market Data Layer, off-critical-path)

Carries up to `market.market-data.depth` price levels per side. Since `depth` is fixed at startup, each instrument maintains a pool of pre-allocated `DirectBuffer`s (sized to `8 + depth × 32` bytes each) — no per-event heap allocation on the matching thread. After each book-changing operation, the instrument processor claims a buffer from the pool, writes the depth snapshot (O(depth) traversal of the order book's bid and ask sides), and enqueues the buffer reference to the market-data consumer. The consumer releases the buffer back to the pool after reading. See [../../features/006-market-data/design.md](../../features/006-market-data/design.md) for the full ownership protocol.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Instrument identity | Signed 32-bit integer | 4 bytes | |
| Bid level count | Unsigned 8-bit integer | 1 byte | Number of bid levels in this message (≤ `depth`); fewer when book has less liquidity |
| Ask level count | Unsigned 8-bit integer | 1 byte | Number of ask levels in this message (≤ `depth`) |
| *(padding)* | — | 2 bytes | Alignment |
| Bid prices | Signed 64-bit integer array | bidCount × 8 bytes | Fixed-point × 10,000; best bid first (descending price) |
| Bid quantities | Signed 64-bit integer array | bidCount × 8 bytes | Aggregate quantity at each bid price level |
| Ask prices | Signed 64-bit integer array | askCount × 8 bytes | Fixed-point × 10,000; best ask first (ascending price) |
| Ask quantities | Signed 64-bit integer array | askCount × 8 bytes | Aggregate quantity at each ask price level |
| **Total** | | **8 + (bidCount + askCount) × 16 bytes** | Max = 8 + depth × 32 bytes |

---

## 5. RfqCommand (Session Layer → RFQ Engine)

Sent from the session layer to the RFQ engine via the inbound MPSC transport channel. In Topology A (in-process transport), passed as an object reference — no encoding applied. In Topology B/C, encoded as a fixed-size binary frame. Unused fields for a given command type are set to zero.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Command type | Unsigned 8-bit integer | 1 byte | 1=QuoteRequest, 2=Quote, 3=QuoteCancel, 4=QuoteResponse, 5=TimerExpiry |
| Session identity | Unsigned 16-bit integer | 2 bytes | Sender's sessionId; used to route RfqEvents back to the correct session SPSC |
| Side | Unsigned 8-bit integer | 1 byte | 0=Buy, 1=Sell, 2=TwoWay; 0 if not applicable |
| Timer type | Unsigned 8-bit integer | 1 byte | 1=WindowExpired, 2=QuoteExpired; 0 for non-timer commands |
| *(padding)* | — | 3 bytes | Alignment |
| RFQ identity | Signed 64-bit integer | 8 bytes | Unique RFQ id; mapped from FIX tag 131 (QuoteReqID) at the session layer |
| Quote identity | Signed 64-bit integer | 8 bytes | Mapped from FIX tag 117 (QuoteID); 0 if not applicable |
| Instrument identity | Signed 32-bit integer | 4 bytes | Integer symbol mapping from config; 0 for timer commands |
| *(padding)* | — | 4 bytes | Alignment |
| Bid price | Signed 64-bit integer | 8 bytes | Fixed-point × 10,000; 0 if not applicable |
| Ask price | Signed 64-bit integer | 8 bytes | Fixed-point × 10,000; 0 if not applicable |
| Bid quantity | Signed 64-bit integer | 8 bytes | 0 if not applicable |
| Ask quantity | Signed 64-bit integer | 8 bytes | 0 if not applicable |
| Quantity | Signed 64-bit integer | 8 bytes | QuoteRequest: requested qty; QuoteResponse: execution qty; 0 otherwise |
| **Total** | | **72 bytes** | |

---

## 6. RfqEvent (RFQ Engine → Session Layer)

Sent from the RFQ engine to the session layer via the per-session SPSC transport channel (same routing mechanism as `MatchingEvent`). In Topology A, passed as an object reference. Unused fields for a given event type are set to zero.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Event type | Unsigned 8-bit integer | 1 byte | 1=QuoteRequestBroadcast, 2=QuoteStatusUpdate, 3=QuotePresented, 4=TradeExecuted, 5=RfqCancelled, 6=QuoteExpired |
| Target session identity | Unsigned 16-bit integer | 2 bytes | Recipient sessionId; matches the per-session SPSC routing key |
| Status | Unsigned 8-bit integer | 1 byte | QuoteStatus value for QuoteStatusUpdate; cancel/reject reason code for other events; 0 otherwise |
| *(padding)* | — | 4 bytes | Alignment |
| RFQ identity | Signed 64-bit integer | 8 bytes | |
| Quote identity | Signed 64-bit integer | 8 bytes | 0 if not applicable |
| Instrument identity | Signed 32-bit integer | 4 bytes | |
| Side | Unsigned 8-bit integer | 1 byte | 0=Buy, 1=Sell; 0 if not applicable |
| *(padding)* | — | 3 bytes | Alignment |
| Price | Signed 64-bit integer | 8 bytes | Fixed-point × 10,000; set for QuotePresented and TradeExecuted |
| Quantity | Signed 64-bit integer | 8 bytes | Set for QuoteRequestBroadcast, QuotePresented, and TradeExecuted |
| **Total** | | **48 bytes** | |

Event type notes:
- **QuoteRequestBroadcast (1):** sent to each eligible dealer; carries instrumentId, side, quantity
- **QuoteStatusUpdate (2):** sent to the quoting dealer as `QuoteStatusReport` (35=AI); status=0 accepted, status=5 rejected
- **QuotePresented (3):** sent to the requester for each quote in the selection window; one event per quote; carries quoteId, price, quantity
- **TradeExecuted (4):** sent to both the requester and the winning dealer; carries price, quantity
- **RfqCancelled (5):** sent to all active participants; status field carries cancellation reason
- **QuoteExpired (6):** sent to the relevant dealer when a quote's individual validity period expires

---

## 7. FIX Protocol Messages (External API)

The external API between participants and the system uses FIX 4.4. Key message types:

### Inbound (from participants)

| MsgType | Name | Purpose |
|---------|------|---------|
| D | NewOrderSingle | Submit a new order |
| F | OrderCancelRequest | Cancel a resting order |
| G | OrderCancelReplaceRequest | Modify price or quantity of a resting order |
| V | MarketDataRequest | Subscribe to market data for an instrument |

### Outbound (to participants)

| MsgType | Name | Purpose |
|---------|------|---------|
| 8 | ExecutionReport | Order state change notification |
| 9 | OrderCancelReject | Rejection of a cancel or cancel/replace request |
| W | MarketDataSnapshotFullRefresh | Market depth snapshot after each book change |
| AE | TradeCaptureReport | Post-trade fill report sent to drop copy sessions (port C); see §7.1 |
| j | BusinessMessageReject | Rejection of a valid message not supported on this session type |
| 3 | Reject | Malformed or unrecognised message |

### Key FIX Fields

| Tag | Name | Notes |
|-----|------|-------|
| 11 | ClOrdID | Client-assigned order identity; must be unique within a session |
| 21 | HandlInst | Required on every `NewOrderSingle`; fixed value `1=AutomatedExecutionNoIntervention`; the system always handles orders automatically without manual intervention |
| 41 | OrigClOrdID | The ClOrdID being cancelled or replaced |
| 39 | OrdStatus | 0=New, 1=Partially Filled, 2=Filled, 4=Cancelled, 6=Expired (FIX 4.4 value `C`), 8=Rejected. Note: FIX 4.4 defines 5=Replaced but this system does not use it — replacements are reported via `ExecType=Replace` with the order's current `OrdStatus` |
| 20 | ExecTransType | FIX 4.2 field documented for reference only; fixed value `0=New`. Not present in FIX 4.4 — this system does not include ExecTransType in outbound ExecutionReports |
| 150 | ExecType | FIX 4.4 wire values: `0`=New, `F`=Trade (partial or full fill), `4`=Cancelled, `5`=Replace, `8`=Rejected, `C`=Expired. Internally the SBE codec uses numeric values 0–6; see mapping table below |

#### ExecType: FIX 4.4 Symbolic ↔ SBE Numeric Mapping

FIX 4.4 replaced the separate `ExecType=1 (Partial Fill)` and `ExecType=2 (Fill)` values from FIX 4.2 with a single `ExecType=F (Trade)`. The SBE encoding retains the FIX 4.2 numeric values to distinguish partial from full fills without an additional field. Feature 002 uses FIX 4.4 symbolic names; the table below maps between the two conventions.

| FIX 4.4 Symbolic | FIX 4.4 Value | SBE Numeric Value | Description |
|-------------------|---------------|-------------------|-------------|
| New | `0` | `0` | Order accepted |
| Trade | `F` | `1` | Partial fill (`OrdStatus=1`, `leavesQty > 0`) |
| Trade | `F` | `2` | Full fill (`OrdStatus=2`, `leavesQty = 0`) |
| Cancelled | `4` | `4` | Order cancelled |
| Replace | `5` | `5` | Cancel/replace accepted |
| Rejected | `8` | `8` | Order rejected |
| Expired | `C` | `6` | GTD order expired (`OrdStatus=C`, `leavesQty=0`) |

The SBE codec distinguishes partial from full fill by checking `leavesQty`; the FIX session layer always emits `ExecType=F` on the wire. The SBE codec emits `execType=6` for Expired; the FIX session layer translates to `ExecType=C` on the wire.

#### Stop Order Trigger Reporting (FIX 4.4 Convention)

FIX 5.0+ defines `ExecType=W` (Triggered) for stop order triggers, but this value is not available in FIX 4.4. This system reports stop triggers using two `ExecType=New` reports:

1. **At acceptance:** `ExecType=0 (New)`, `OrdType=3 (Stop)` or `OrdType=4 (StopLimit)`, `OrdStatus=0 (New)` — the stop order is accepted and resting in the stop list.
2. **At trigger:** `ExecType=0 (New)`, `OrdType=1 (Market)` or `OrdType=2 (Limit)`, `OrdStatus=0 (New)` — the stop has triggered and converted to a market or limit order. The `OrdType` change from Stop/StopLimit to Market/Limit is the client's signal that a trigger has occurred.

The trigger `ExecType=New` is emitted before the converted order's matching sweep begins. FIX clients receive the trigger report before any fill reports from the converted order. Both reports share the same `OrderID`.

#### OrderID (Tag 37) Generation

The internal `orderId` (a signed 64-bit integer with session and counter bits) is never exposed directly on the FIX wire. The FIX wire `OrderID` (tag 37) is the decimal string representation of the internal `orderId`. `ExecutionReportBuilder` converts the internal `orderId` to its decimal string form when constructing each `ExecutionReport` and `OrderCancelReject`. This value is stable across the lifetime of an order — cancel/replace operations retain the same `OrderID`.

`ExecID` (tag 17) is generated as a monotonically increasing decimal string by the session layer, unique across all sessions and restarts. The counter is persisted to ensure uniqueness across restarts.

#### ExecutionReportBuilder: SBE-to-FIX Translation

`ExecutionReportBuilder` performs the following translations when converting a `MatchingEvent` into a FIX `ExecutionReport`:

1. **ExecType mapping:** SBE numeric values are translated to FIX 4.4 wire values — `1` (PartialFill) and `2` (Fill) both become `F` (Trade); `6` (Expired) becomes `C`. Values `0`, `4`, `5`, `8` are identical in both conventions.
2. **OrdStatus derivation:** `OrdStatus` is derived from `leavesQty` and `execType` — not copied from the SBE event. If `leavesQty > 0` and the event is a fill, `OrdStatus=1` (Partially Filled); if `leavesQty = 0` and the event is a fill, `OrdStatus=2` (Filled).
3. **OrderID/ExecID assignment:** Internal `orderId` is converted to decimal string for tag 37; `ExecID` is generated from the session layer's monotonic counter.
4. **AvgPx computation:** Computed from `OrderContext.cumNotional / OrderContext.cumQty`; never carried on the matching wire format.
5. **OrderContext enrichment:** `ClOrdID`, `Symbol`, `Side`, `Account`, and other session-level fields are read from `OrderContext` — not from the `MatchingEvent`.

| 40 | OrdType | 1=Market, 2=Limit, 3=Stop, 4=StopLimit |
| 59 | TimeInForce | 0=Day, 1=GTC, 3=IOC, 4=FOK, 6=GTD |
| 54 | Side | 1=Buy, 2=Sell |
| 55 | Symbol | Instrument symbol |
| 60 | TransactTime | Client timestamp; validated for staleness |
| 432 | ExpireDate | Required for GTD orders |
| 126 | ExpireTime | Optional for GTD; combined with ExpireDate |
| 1 | Account | Used for self-match prevention detection |
| 14 | CumQty | Total filled quantity |
| 151 | LeavesQty | Remaining open quantity |
| 6 | AvgPx | Average fill price (computed from cumulative notional) |
| 31 | LastPx | Fill price for this event |
| 32 | LastQty | Fill quantity for this event |
| 58 | Text | Human-readable rejection reason |
| 103 | OrdRejReason | 0=Broker option, 1=Unknown symbol, 2=Exchange closed, 3=Order exceeds limit, 4=Too late to enter, 5=Unknown order, 99=Other |
| 102 | CxlRejReason | 0=Too late to cancel, 1=Unknown order, 3=Order already in pending status |
| 37 | OrderID | Server-assigned order identity; required on every `ExecutionReport` and `OrderCancelReject`; see OrderID generation above |
| 17 | ExecID | Server-assigned execution identity; required on every `ExecutionReport`; unique across the lifetime of the system |
| 434 | CxlRejResponseTo | 1=OrderCancelRequest, 2=OrderCancelReplaceRequest |

### 7.1 TradeCaptureReport (MsgType=AE) — Drop Copy

Sent to drop copy sessions (port C) for every fill. Each report describes a single trade with both counterparty sides. See [../features/017-drop-copy/design.md](../features/017-drop-copy/design.md) for the full design.

| Tag | Name | Notes |
|-----|------|-------|
| 571 | TradeReportID | Server-assigned unique trade identifier; monotonically increasing |
| 487 | TradeReportTransType | 0=New (normal fill), 1=Cancel (trade bust), 2=Replace (trade correction) |
| 828 | TrdType | 0=Regular Trade |
| 55 | Symbol | Instrument symbol |
| 32 | LastQty | Fill quantity |
| 31 | LastPx | Fill price |
| 75 | TradeDate | Date of the trade (YYYYMMDD) |
| 60 | TransactTime | Timestamp of the fill |
| 17 | ExecID | Execution identity from the matching layer |
| 552 | NoSides | Always 2 (buy side and sell side) |

**NoSides repeating group** (two entries per report):

| Tag | Name | Notes |
|-----|------|-------|
| 54 | Side | 1=Buy, 2=Sell |
| 37 | OrderID | Server-assigned order identity |
| 11 | ClOrdID | Client-assigned order identity |
| 1 | Account | Client account (omitted if not set) |
| 14 | CumQty | Cumulative filled quantity for this order |
| 151 | LeavesQty | Remaining open quantity |
| 39 | OrdStatus | 1=Partially Filled, 2=Filled |

---

## 8. Human-Readable Codec Format (TextCodec)

When the text codec is active, commands and events are encoded as pipe-delimited `key=value` pairs, one message per line. Numbers are decimal integers; prices are fixed-point × 10,000 (e.g. 123.00 → `1230000`); symbolic enums (side, orderType, execType) are human-readable text names.

### 8.1 MatchingCommand Field Mapping

| `type=` value | Fields | Notes |
|---------------|--------|-------|
| `NewOrder` | `type`, `instId`, `orderId`, `side`, `orderType`, `acct`, `firmId`, `px`, `stopPx`, `qty`, `displayQty`, `minQty` | `stopPx=0` for non-stop orders; `acct=0` if SMP is disabled; `firmId=0` if firm-level SMP is not configured; `displayQty=0` for non-iceberg; `minQty=0` if not specified |
| `Cancel` | `type`, `instId`, `orderId` | Instrument required to route to the correct `InstrumentProcessor` |
| `CancelReplace` | `type`, `instId`, `orderId`, `side`, `px`, `qty` | `stopPx` included when modifying a stop or stop-limit order; omitted otherwise |
| `CancelAll` | `type`, `sessId` | `sessId` identifies the session whose resting orders are to be cancelled |

**Enum values:**

| Field | Values |
|-------|--------|
| `side` | `B`=Buy, `S`=Sell |
| `orderType` | `Limit`, `Market`, `IOC`, `FOK`, `Stop`, `StopLimit` |

### 8.2 MatchingEvent Field Mapping

| `type=` value | Fields | Notes |
|---------------|--------|-------|
| `ExecReport` | `type`, `orderId`, `execType`, `lastPx`, `lastQty`, `leavesQty`, `cumQty` | `lastPx=0`, `lastQty=0` for non-fill events (New, Cancelled, Rejected, Replace) |
| `BookChanged` | `type`, `instId`, `bidPx{N}`, `bidQty{N}`, `askPx{N}`, `askQty{N}` | One pair per configured depth level; N=1 is the best level; omitted if no liquidity on that side |
| `PriceReference` | `type`, `instId`, `bestBidPx`, `bestAskPx` | `bestBidPx=0` if no bid; `bestAskPx=0` if no ask |

**Enum values:**

| Field | Values |
|-------|--------|
| `execType` | `New`, `PartialFill`, `Fill`, `Cancelled`, `Rejected`, `Replace`, `Expired` |

### 8.3 Examples

```
# NewOrder — limit buy
type=NewOrder|instId=1|orderId=281474976710656|side=B|orderType=Limit|acct=42|px=1230000|stopPx=0|qty=100

# NewOrder — market sell (no price)
type=NewOrder|instId=1|orderId=281474976710657|side=S|orderType=Market|acct=42|px=0|stopPx=0|qty=50

# Cancel
type=Cancel|instId=1|orderId=281474976710656

# CancelReplace — price change only
type=CancelReplace|instId=1|orderId=281474976710656|side=B|px=1240000|qty=100

# CancelAll — session disconnect
type=CancelAll|sessId=1

# ExecReport — acknowledged (New)
type=ExecReport|orderId=281474976710656|execType=New|lastPx=0|lastQty=0|leavesQty=100|cumQty=0

# ExecReport — partial fill
type=ExecReport|orderId=281474976710656|execType=PartialFill|lastPx=1230000|lastQty=40|leavesQty=60|cumQty=40

# ExecReport — cancelled
type=ExecReport|orderId=281474976710656|execType=Cancelled|lastPx=0|lastQty=0|leavesQty=0|cumQty=40

# BookChanged — depth=2
type=BookChanged|instId=1|bidPx1=1230000|bidQty1=500|bidPx2=1229000|bidQty2=200|askPx1=1231000|askQty1=300|askPx2=1232000|askQty2=150

# PriceReference
type=PriceReference|instId=1|bestBidPx=1230000|bestAskPx=1231000
```

> **Note:** `TextCodec` covers `MatchingCommand`, `MatchingEvent`, `BookChanged`, and `PriceReference` only. `RfqCommand` and `RfqEvent` are not supported by `TextCodec` — the RFQ engine uses `SbeCodec` in Topology B/C and direct object references in Topology A.
