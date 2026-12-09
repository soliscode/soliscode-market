# Electronic Market — API Contracts

> Wire message definitions expressed in language-agnostic terms. FIX protocol field names and semantics are included here as they define the external API contract. For binary encoding specifics (SBE templateId values, DirectBuffer usage, generated codec location), see [../../tech-design/reference/framework-patterns.md](../../tech-design/reference/framework-patterns.md).
>
> Which FIX 4.4 and FIX 5.0 SP2 messages and fields the venue takes and sends, by port and version, and the task for each gap: [fix-conformance.md](fix-conformance.md) (T-0552).

---

## 1. Wire Format Overview

Both the order-entry port and the market data port use **FIX 4.4** (not FIX 4.2). All message types, field tags, and enumeration values in this document conform to the FIX 4.4 specification unless explicitly noted as extensions.

The system uses three wire format strategies depending on the transport layer and message path:

- **SBE (Simple Binary Encoding):** Fixed-size binary frames used for internal MatchingCommand, MatchingEvent, RfqCommand, and RfqEvent messages in multi-process topologies (Topology B/C). Allocation-free on the hot path; each message type has a fixed byte layout with explicit padding for alignment.
- **In-process object references:** In Topology A (single-process), commands and events are passed as direct object references — no encoding or decoding is applied.
- **FIX 4.4 protocol:** The external API between participants and the system uses FIX 4.4 tag-value encoding for all inbound and outbound messages.
- **TextCodec (human-readable):** Pipe-delimited `key=value` pairs, one message per line. Used for debugging and testing. Covers MatchingCommand, MatchingEvent, BookChanged, PriceReference, RfqCommand, and RfqEvent. When `market.codec.type=TEXT` and `market.rfq.enabled=true`, the RFQ engine uses TextCodec for both RfqCommand and RfqEvent encoding.

All internal prices are represented as signed 64-bit integer fixed-point values (price × 10⁹); e.g. $1.23 = 1,230,000,000. Numbers are decimal integers. Unused fields for a given command/event type are set to zero.

---

## 2. Message Definitions

### MatchingCommand (Session Layer → Matching Layer)

Sent from the session layer to the matching layer via the inbound MPSC transport channel. Contains only matching-critical fields; all session context is retained in the session layer.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Command type | Unsigned 8-bit integer | 1 byte | 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll, 5=StateTransition, 6=KillSwitchSession, 7=KillSwitchFirm, 8=KillSwitchAccount, 9=CloseDay (T-0523; was EodCut), 10=Reset (test-only, gated by config), 11=CancelAllDay, 12=KillSwitchRelease, 13=BreachLevel (T-0587; see below) |
| Session identity | Unsigned 16-bit integer | 2 bytes | Upper 16 bits of order identity; set for CancelAll to identify session. T-0522: written only when the session fits in 16 bits (outside a matching cluster), else 0; a reader takes `fullSession` and falls back to this field when `fullSession` is 0 (a command logged before schema 17) |
| Instrument identity | Signed 32-bit integer | 4 bytes | Integer symbol mapping from config |
| Order identity | Signed 64-bit integer | 8 bytes | Upper 16 bits = session identity; lower 48 bits = per-session counter. On a matching cluster (T-0522, ADR 057) the session is 32 bits, `(producer << 16) | local number`, carried in `fullSession` (below), and an order id is `[producer:16][count:48]`; Topologies A, B and C keep this layout. |
| Side | Unsigned 8-bit integer | 1 byte | 0=Buy, 1=Sell |
| Order type | Unsigned 8-bit integer | 1 byte | 0=Limit, 1=Market, 2=IOC, 3=FOK, 4=Stop, 5=StopLimit |
| Account identity | Signed 32-bit integer | 4 bytes | Integer account ID mapped by session layer from FIX tag 1 (Account); 0 if no account supplied or SMP=NONE |
| Firm identity | Signed 32-bit integer | 4 bytes | Integer firm ID mapped by session layer from `ParticipantRegistry.firmId`; 0 if firm-level SMP is not configured |
| Price | Signed 64-bit integer | 8 bytes | Fixed-point × 10⁹; 0 for market orders |
| Stop price | Signed 64-bit integer | 8 bytes | Fixed-point × 10⁹; 0 if not applicable |
| Quantity | Signed 64-bit integer | 8 bytes | Order quantity in shares/contracts |
| Display quantity | Signed 64-bit integer | 8 bytes | Iceberg display clip size; 0 = non-iceberg (regular order); see [Feature 023](../features/023-iceberg-orders/requirements.md) |
| Minimum quantity | Signed 64-bit integer | 8 bytes | Minimum fill quantity per execution (FIX tag 110); 0 if not specified |
| Receipt timestamp | Signed 64-bit integer | 8 bytes | Nanosecond wall-clock timestamp captured by the session layer when the FIX message was fully parsed; used for audit trail (Feature 028). For synthetic commands generated within the matching layer (GTD expiry, CoD cancel, kill switch, iceberg refill, stop trigger conversion), set to the nanosecond wall-clock time at synthetic command generation. 0 in Topology A when audit is disabled. |
| *(padding)* | — | 7 bytes | Alignment to 8-byte boundary |
| Client order ID | Fixed ASCII string | 64 bytes | Null-padded UTF-8 encoding of FIX tag 11 (ClOrdID); used by `AuditEventConsumer` to produce self-contained CAT/MiFID II audit records without a side-channel lookup. 0-filled for CancelAll commands and for synthetic commands where no client ClOrdID exists. Off the hot path — the sequencer treats this field as opaque payload. |
| **Total** | | **144 bytes** | |

**Semantics:**
- Contains matching-critical fields plus audit enrichment fields (`receiptTimestampNs`, `clOrdId`); all other session context stays in `OrderContextStore`
- Unused fields for a given command type are set to zero
- The sequencer does not read or validate `receiptTimestampNs` or `clOrdId` — they are opaque payload forwarded to the matching layer unchanged
- In Topology A (in-process transport), passed as an object reference — no encoding applied
- When `market.audit.enabled=false` (default in Topology A), `receiptTimestampNs` is 0 and `clOrdId` is 0-filled; the matching layer copies them into `MatchingEvent` unchanged
- **BreachLevel (13; T-0587, ADR 059)** states the whole breach-level state of one firm's limit, as the decider has it, and adds no field: `firmId` the firm; `side` the limit (1 firm open exposure, 2 firm resting orders); `quantity` the bit set of active levels; `orderType` the limit's own action (0 none, 1 alert, 2 throttle, 3 reject-new, 4 cancel-all, 5 halt); `minQuantity` the digest of the list the bits index; `stopPrice` the throttle's gap in nanoseconds (0 if none); `price` the highest limit under which an active `operator` level was set. It reaches every instrument of every shard; at cancel-all or halt each instrument cancels the firm's orders, otherwise no order changes. The matching layer keeps no state of it. Since T-0588 (ADR 060) `orderId` carries the shard-0 record number of the last `BreachRelease` its decider has applied for the firm and limit (0 if none), which its acknowledgement echoes in `executionTimestampNs`
- **BreachRelease (14; T-0588, ADR 060)**, on a matching cluster only: an operator's release of one firm's limit, which a gateway sends to shard 0 for the deciding replica: `firmId` the firm, `side` the limit, `instrumentId` -1. No instrument applies it; the clustered service echoes it as a `BREACH_RELEASE_ACK` event (10) with session 0: `orderId` the firm, `execType` the limit, `leavesQuantity` the command number. Gateways pass the echo by

- **CloseDay (9; T-0523, ADR 061)** replaces `EodCut`: the close of a business date, a venue command for every shard. `price` the date (`yyyymmdd`); `quantity` 1 for a **start** (a shard that has never closed a date takes it as its starting point and cancels nothing), 0 otherwise; `orderId` the venue command id. A shard closes every date up to the one named that it has not closed, cancelling the Day orders of each of its instruments once, keeps the date in its state, and answers one `DayClosed` event (7) whatever it did. The end-of-day run's venue-wide `CancelAllDay` before it is gone; the per-instrument `CancelAllDay` (11) the schedule sends when one instrument closes stays.
- **The venue command id (T-0523, ADR 061 section 1)** is carried in `orderId` by `CloseDay`, the kill switches (6, 7, 8), `KillSwitchRelease` (12) and a venue-wide `StateTransition` (5 with instrument −1), which use the field for nothing else. On a matching cluster a gateway gives it, `[0:1][producer:12][count:51]`, and each shard keeps the highest id it has applied for each producer (its venue marks, in its snapshot): a command at or below its producer's mark is passed over and writes no record. Id 0 means none and is never passed over (the admin process sends 0 until #594). Off a matching cluster the id is a count of the process that starts at the venue clock's time in milliseconds, and no mark is checked.

> **Canonical byte count:** The total in this table is the authoritative source (the SBE block is 164 bytes since the audit enrichment grew; a matching cluster's log entry holds exactly that, `ClusterProtocol.COMMAND_LENGTH`). All other design documents that mention `MatchingCommand` size should reference this document rather than repeating the count. Do not update the byte count anywhere else without first updating this table.

### MatchingEvent (Matching Layer → Session Layer)

Sent from the matching layer to the session layer via the per-session SPSC transport channel.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Event type | Unsigned 8-bit integer | 1 byte | 1=ExecReport, 2=BookChanged (off-path), 3=PriceReference (last trade or auction price, event log only; T-0190), 4=BustCorrection, 5=PhaseChange, 6=KillSwitchAck, 7=DayClosed (T-0523; was EodCut), 8=BestPrices (T-0323), 9=BreachLevelAck (T-0587), 10=BreachReleaseAck (T-0588), 11=StateAck (T-0523). Readers that act on orders take only 1 (`EventType.isExecutionReport`) |
| Order identity | Signed 64-bit integer | 8 bytes | Key into session-layer order-context store |
| Execution type | Unsigned 8-bit integer | 1 byte | 0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired |
| Fill price | Signed 64-bit integer | 8 bytes | Fixed-point × 10⁹; 0 if no fill this event |
| Fill quantity | Signed 64-bit integer | 8 bytes | Quantity of this fill; 0 if no fill |
| Leaves quantity | Signed 64-bit integer | 8 bytes | Remaining open quantity |
| Cumulative quantity | Signed 64-bit integer | 8 bytes | Total filled quantity to date |
| Event sequence number | Signed 64-bit integer | 8 bytes | Chronicle Queue index in the matching event log at which this event was written; monotonically increasing per shard; 0 in Topology A (no event log) |
| Receipt timestamp | Signed 64-bit integer | 8 bytes | Nanosecond wall-clock timestamp copied from `MatchingCommand.receiptTimestampNs`; 0 in Topology A when audit is disabled (Feature 028) |
| Execution timestamp | Signed 64-bit integer | 8 bytes | Nanosecond timestamp captured by the matching layer at the moment this event is produced; 0 in Topology A when audit is disabled (Feature 028). T-0606: on every fill, real epoch nanoseconds (on a matching cluster the log entry's time, the same on every member), whatever audit's setting |
| Refused command type | Unsigned 8-bit integer | 1 byte | T-0219 / ADR-038: 0 = not a refusal; 2 = a cancel request was refused; 3 = a cancel/replace request was refused. Occupies a former padding byte; absent (read as 0) in records older than schema version 4 |
| Refusal reason | Unsigned 8-bit integer | 1 byte | T-0219 / ADR-038: why, when the refused command type is set: 1 order no longer open, 2 auction freeze, 3 uncrossing, 4 order-type change, 5 quantity not above filled, 6 trading state, 7 price-level limit, 8 other, 9 order capacity, 10 book invariant. T-0222: values 7 and 9 also appear with the refused command type **unset**, on a `Rejected` or `Cancelled` event of the order itself: the venue turned the order away, or cancelled its remainder, because the book had no room for it. T-0213: value 10 appears the same way on a `Cancelled` event: the venue cancelled the order because it would have left the book crossed while matching was on (a venue fault; F-001 Rule 10). The participant sees `Text (58)` = "Order cancelled by the venue: order book check" |
| *(padding)* | — | 4 bytes | Alignment to 8-byte boundary |
| Client order ID | Fixed ASCII string | 64 bytes | Null-padded UTF-8 encoding of FIX tag 11 (ClOrdID); copied from `MatchingCommand.clOrdId`. 0-filled for events with no originating client command (synthetic cancels) (Feature 028). T-0606: a fill carries its own order's current ClOrdID, on both legs: a resting order's, a triggered stop's and an all-or-none order's included, and the replace's own after a cancel/replace |
| Fill identity | Signed 64-bit integer | 8 bytes | T-0209: venue-unique fill id (TradeReportID / ExecRefID); 0 for non-fill events; absent (read as 0) in records older than schema version 3. T-0234: a fill made by an auction uncross carries one too (it was 0 before), numbered under the sequence number of the state-transition command that uncrossed; such a trade can be busted and corrected like any other, and is published to market data as a trade. An auction trade has no aggressor: the SBE feed's `aggressorSide`, which has no "none" value, carries Buy for it |
| ExecInst flags | Unsigned 8-bit integer | 1 byte | T-0606 (schema version 18), at offset 150: a fill's order's `ExecInstFlags`; 0 otherwise and in older records |
| Firm | Signed 32-bit integer | 4 bytes | T-0606 (schema version 18), at offset 156: a fill's order's firm; 0 otherwise and in older records |
| **Total** | | **160 bytes** (block length, schema version 18) | |

**Semantics:**
- One event per order state change or fill
- **Refusals (T-0219 / ADR-038):** an event with execution type 4 (Rejected) **and** a non-zero refused command type reports that a cancel or cancel/replace request was refused. Nothing happened to the order: it is still open if it was open, with the same quantity, price and exposure. Execution type 4 with a zero refused command type means the order itself was rejected on entry. Every consumer that treats execution type 4 as the end of an order must check the refused command type first
- Fill price and fill quantity are zero for non-fill events (New, Cancelled, Rejected, Replace)
- `eventSeqNo` is assigned by `EventLogWriter` immediately after the Chronicle Queue append; it is unique and monotonically increasing per shard; the session layer uses it to discard duplicate events after matching-layer unplanned failover (see Feature 009 Rule P-17)
- `receiptTimestampNs` and `executionTimestampNs` are 0 when `market.audit.enabled=false` (default in Topology A), except a fill's `executionTimestampNs`, which T-0606 always sets; the `AuditEventConsumer` reads these fields to produce CAT/MiFID II records
- T-0606 (schema version 18, ADR 064): each fill carries its order's `ClOrdID`, `ExecInst` flags (offset 150) and firm (offset 156, block 160), and its time, for both legs, so that drop copy is made from fills alone. The engine keeps each order's `ClOrdID` and flags with its state (and in the snapshot). The event log writes the `ClOrdID` from the event's bytes, and appends the firm (`int`) and flags (`byte`) after T-0404's command fields; entries written before have neither (read as 0)
- `clOrdId` is 0-filled for synthetic events (kill switch, GTD expiry, cancel-on-disconnect) that have no originating client `ClOrdID`
- **KillSwitchAck (6) and BreachLevelAck (9)** acknowledge a kill switch or its release, and a breach level, once per command and shard. Off a matching cluster they go to the event log only. On a matching cluster (T-0587, ADR 059) the clustered service writes them to the shard's output with session 0, so every gateway and every aggregation replica reads them: they are the record from which every gateway holds a block. KillSwitchAck: `orderId` the target (session, firm or account), `execType` the scope, `fillPrice` 1 for a block and 0 for a release, `leavesQuantity` the command's sequence number. BreachLevelAck: `orderId` the firm, `execType` the limit, `fillPrice` the action, `fillQuantity` the bit set, `cumulativeQuantity` the gap in nanoseconds, `receiptTimestampNs` the operator limit, `fillId` the digest, `leavesQuantity` the command's sequence number, `eventSeqNo` 0. `clOrdId` is empty
- **KillSwitchAck (6), since T-0523**, carries the command's venue command id in `fillId` (0 for none).
- **DayClosed (7; T-0523, ADR 061)** replaces `EodCut`: a shard's answer to a `CloseDay`, one per command and shard whatever the shard did, with or without instruments; on a matching cluster an output record with session 0, off a cluster an event of the event stream (not written again at a replay). `fillPrice` the command's date; `cumulativeQuantity` the shard's closed date before it; `fillQuantity` after it; `execType` the outcome (0 already, 1 closed, 2 started, 3 already at a starting point, which counts as already); `fillId` the venue command id; `receiptTimestampNs` the shard's starting point (0 if none); `orderId` its first close date (0 if none); `leavesQuantity` and `eventSeqNo` the command's sequence number. Only the outcome closed ends a day for a reader (settlement, the daily volumes, the daily sequence reset, the aggregation replica's report tails); a closed record covers every date after its previous date up to its date.
- **StateAck (11; T-0523, ADR 061)**, on a matching cluster only: the echo of a venue-wide `StateTransition` (instrument −1), once per command and shard after every instrument has applied it, as an output record with session 0: `execType` the target state, `fillQuantity` the command's `displayQuantity` (the sub-phase plus one), `fillPrice` its `minQuantity` (the marker), `fillId` the venue command id, `leavesQuantity` the command's sequence number. `eventSeqNo` is 0 and `clOrdId` is empty. Gateways pass over it.
- T-0522 (schema version 17, ADR 057): `sessionId`, an `int32` at offset 152 (block 156), the session of the order the event belongs to: from the order's book entry or state, or from the command for an event a command makes with no order state left (a refused cancel or replace of an order no longer open, a new order refused for want of room), and from the fill index for a bust or correction; 0 for an event of no session (a system, book or end-of-day event). On a matching cluster a gateway keeps only the events of its own producer's sessions (and those of none). `MatchingCommand` gains `fullSession`, an `int32` at offset 67, in its padding (block length unchanged), the 32-bit session.
- T-0387 (schema version 16): `replaceFill`, one byte at offset 149 in what was padding, is 1 on a fill a cancel/replace makes against the book as it is applied, on the replaced order's side only (the resting orders' fills are not marked), and 0 otherwise. Those fills come before the replace's `Replace` event, and the marker is how the session layer tells them from fills made before the replace (see "Reports while a cancel or replace is pending"). The event log carries it as a trailing byte after the side, absent (read as 0) in entries written before
- T-0404: the event log (not the SBE event) ends each record with the sequence number of the command that wrote it (`long`) and the record's index within that command (`int`, from 0), after `replaceFill`. A record no command counts (an instrument's state announcement, best prices, a promotion's output, another thread's bust or correction) carries 0 and -1; the recovery fence carries the last command recovery applied and -1. Recovery uses them to write the events a command logged before a stop did not (Feature 009 Rules P-03, P-04). Readers that do not use them are unaffected; entries written before have neither

#### ExecType SBE-to-FIX Mapping

The `executionType` field uses internal numeric values. The SBE codec translates them to FIX 4.4 wire values in outbound `ExecutionReport (35=8)` messages:

| SBE value | Meaning | FIX 4.4 `ExecType` (tag 150) |
|-----------|---------|------------------------------|
| 0 | New | `0` |
| 1 | PartialFill | `F` (Trade) |
| 2 | Fill | `F` (Trade) |
| 3 | Cancelled | `4` |
| 4 | Rejected | `8` |
| 5 | Replace | `5` |
| 6 | Expired | `C` |
| 7 | TradeCancel (bust) | `H` | Emitted via `BustCorrectionEvent` (operationType=BUST); not a `MatchingEvent` executionType value — see BustCorrectionEvent section |
| 8 | TradeCorrect (correction) | `G` | Emitted via `BustCorrectionEvent` (operationType=CORRECT); not a `MatchingEvent` executionType value — see BustCorrectionEvent section |

**Note:** SBE values `1` (PartialFill) and `2` (Fill) are internal-only identifiers; both translate to FIX 4.4 `ExecType=F (Trade)` on the wire. They must not be confused with FIX 4.2 wire values `1` and `2` (which had the same labels) — those FIX 4.2 values are never emitted by this system.

### BestPrices Event (Matching Layer → Session Layer, through the event journal; T-0323)

An instrument's best bid and best ask, sent after any command that changes either, and once when
matching starts or takes over (so a session layer that restarts gets them without waiting for the
book to move). It travels in the `MatchingEvent` envelope through the event journal (ADR 045), as
every event the session layer reads. Not sent during recovery replay or by a standby.

| Field | Envelope field | Notes |
|-------|----------------|-------|
| Event type | `eventType` | 8 (`BEST_PRICES`) |
| Instrument identity | `orderId` | The instrument id |
| Best bid price | `fillPrice` | Fixed-point × 10⁹; 0 if no bid |
| Best ask price | `fillQuantity` | Fixed-point × 10⁹; 0 if no ask |
| Time | `executionTimestampNs` | Matching's clock |

**Semantics:**
- The session layer's best-price cache keeps the latest for each instrument. Its readers: a market order's notional when nothing has traded (Feature 018, T-0289), the price band against the opposite side, peg reference availability, the PDI check, and the CINB monitor, which cancels a resting CINB order no longer at the best.
- Before T-0323 a per-session PriceReference event (type 3) carried these prices; it stopped being sent when the QFJ session layer was retired, and type 3 now carries the last trade or auction price (T-0190).


### BustCorrectionEvent (Matching Layer → Session Layer)

Sent from the matching layer to the session layer via the per-session SPSC transport channel (same channel as `MatchingEvent`), distinguished by event type byte `4`. Emitted when the matching layer has applied a bust or correction of a previously executed fill (Feature 022). The session layer uses this event to construct `ExecutionReport (ExecType=H or G)` messages, adjust risk accumulators, dispatch drop copy, and enqueue audit records.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Event type | Unsigned 8-bit integer | 1 byte | 4=BustCorrection |
| Operation type | Unsigned 8-bit integer | 1 byte | 0=BUST, 1=CORRECT |
| Result | Unsigned 8-bit integer | 1 byte | 0=OK, 1=FAILED (concurrent mutation detected; session layer logs failure and takes no further action) |
| Held pending resume | Unsigned 8-bit integer | 1 byte | 1=at least one order returned to working state but held pending instrument resume; 0=not held |
| *(padding)* | — | 4 bytes | Alignment to 8-byte boundary |
| Fill identity | Signed 64-bit integer | 8 bytes | The fill being busted or corrected; maps to FIX `TradeReportID` and is used as the source for `ExecRefID` (tag 19) in bust/correction `ExecutionReport` messages |
| Corrected fill identity | Signed 64-bit integer | 8 bytes | New fill identity assigned for the corrected fill (CORRECT only); 0 for BUST |
| Buy order identity | Signed 64-bit integer | 8 bytes | Key into session-layer `OrderContextStore` for the buy-side order |
| Sell order identity | Signed 64-bit integer | 8 bytes | Key into session-layer `OrderContextStore` for the sell-side order |
| Buy cumQty | Signed 64-bit integer | 8 bytes | Adjusted cumulative quantity for the buy order after bust/correction |
| Buy leavesQty | Signed 64-bit integer | 8 bytes | Adjusted remaining open quantity for the buy order |
| Buy cumNotional | Signed 64-bit integer | 8 bytes | Not carried (always 0, ADR 046): no process reads it; each side recomputes `AvgPx` from its own order context |
| Buy OrdStatus | Unsigned 8-bit integer | 1 byte | Post-adjustment order status (SBE numeric: 0=New, 1=PartiallyFilled, 2=Filled, 3=Cancelled) |
| *(padding)* | — | 7 bytes | Alignment to 8-byte boundary |
| Sell cumQty | Signed 64-bit integer | 8 bytes | Adjusted cumulative quantity for the sell order after bust/correction |
| Sell leavesQty | Signed 64-bit integer | 8 bytes | Adjusted remaining open quantity for the sell order |
| Sell cumNotional | Signed 64-bit integer | 8 bytes | Not carried (always 0, ADR 046) |
| Sell OrdStatus | Unsigned 8-bit integer | 1 byte | Post-adjustment order status (same SBE numeric values as Buy OrdStatus) |
| *(padding)* | — | 7 bytes | Alignment to 8-byte boundary |
| Original exec ID | Fixed ASCII string | 64 bytes | `ExecID` of the original fill `ExecutionReport`; copied by the matching layer from the fill record store at event emission time; the session layer echoes this as `ExecRefID` (FIX tag 19) in the bust/correction `ExecutionReport` without a separate store lookup |
| **Total** | | **168 bytes** | |

**Semantics:**
- If `result=FAILED`, the session layer takes no action beyond logging; this path occurs when two concurrent bust/correction commands race and the second arrives after the first has already applied its state change
- If `heldPendingResume=1`, the session layer holds the re-entered order in a pending queue and re-submits it as a `MatchingCommand (NewOrder)` when it receives the instrument-resumed notification
- `originalExecId` is supplied in the event so the session layer can populate `ExecRefID` without a separate fill record store lookup on the response path
- Both buy and sell `OrderContext` entries are updated by the session layer regardless of which side triggered the bust/correction

#### ExecType H and G: FIX Mapping for Bust/Correction

The session layer constructs `ExecutionReport` messages with `ExecType=H (TradeCancel)` or `ExecType=G (TradeCorrect)` when processing a `BustCorrectionEvent`. These ExecType values are derived from the `operationType` field of `BustCorrectionEvent`, not from `MatchingEvent.executionType`:

| BustCorrectionEvent `operationType` | FIX 4.4 `ExecType` (tag 150) | Description |
|-------------------------------------|------------------------------|-------------|
| 0 (BUST) | `H` | TradeCancel — the original fill is cancelled retroactively |
| 1 (CORRECT) | `G` | TradeCorrect — the original fill is replaced with adjusted price and/or quantity |

The `ExecRefID` (FIX tag 19) in these reports references the `ExecID` of the original fill `ExecutionReport`, sourced from the `originalExecId` field of `BustCorrectionEvent`. Both the buy-side and sell-side participants receive separate `ExecutionReport` messages.

### BookChanged Event (Matching Layer → Market Data Layer, off-critical-path)

Carries up to `market.market-data.depth` price levels per side. Since `depth` is fixed at startup, each instrument maintains a pool of pre-allocated `DirectBuffer`s — no per-event heap allocation on the matching thread. Buffer size depends on enabled field groups: `16 + depth × 32` bytes when `ORDER_COUNT` is disabled; `16 + depth × 40` bytes when `ORDER_COUNT` is enabled (the fixed header is 16 bytes: 8-byte sequence number + 4-byte instrument identity + 1-byte bid count + 1-byte ask count + 2-byte padding). After each book-changing operation, the instrument processor claims a buffer from the pool, writes the depth snapshot (O(depth) traversal of the order book's bid and ask sides), and enqueues the buffer reference to the market-data consumer. The consumer releases the buffer back to the pool after reading. See [../../features/006-market-data/design.md](../../features/006-market-data/design.md) for the full ownership protocol.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Sequence number | Signed 64-bit integer | 8 bytes | Per-instrument monotonic counter starting at 1; incremented on every `BookChanged` event published for this instrument. Encoded as FIX tag 83 (`RptSeq`) in outbound `MarketDataSnapshotFullRefresh (35=W)`. Never resets within a session; rolls over from `Long.MAX_VALUE` to 1 (not 0). Subscribers detect gaps by checking `RptSeq` continuity; a reconnect that delivers a full snapshot with a new `RptSeq` value renders any prior gap inconsequential. |
| Instrument identity | Signed 32-bit integer | 4 bytes | |
| Bid level count | Unsigned 8-bit integer | 1 byte | Number of bid levels in this message (≤ `depth`); fewer when book has less liquidity |
| Ask level count | Unsigned 8-bit integer | 1 byte | Number of ask levels in this message (≤ `depth`) |
| *(padding)* | — | 2 bytes | Alignment |
| Bid prices | Signed 64-bit integer array | bidCount × 8 bytes | Fixed-point × 10⁹; best bid first (descending price) |
| Bid quantities | Signed 64-bit integer array | bidCount × 8 bytes | Aggregate quantity at each bid price level |
| Ask prices | Signed 64-bit integer array | askCount × 8 bytes | Fixed-point × 10⁹; best ask first (ascending price) |
| Ask quantities | Signed 64-bit integer array | askCount × 8 bytes | Aggregate quantity at each ask price level |
| Bid order counts | Signed 32-bit integer array | bidCount × 4 bytes | **ORDER_COUNT field group only.** Number of resting orders at each bid price level (FIX tag 346). Absent when ORDER_COUNT is not enabled. |
| Ask order counts | Signed 32-bit integer array | askCount × 4 bytes | **ORDER_COUNT field group only.** Number of resting orders at each ask price level (FIX tag 346). Absent when ORDER_COUNT is not enabled. |
| *(padding)* | — | 0–4 bytes | **ORDER_COUNT field group only.** Alignment to 8-byte boundary; 4 bytes when `(bidCount + askCount)` is odd, absent otherwise. |
| **Total** (ORDER_COUNT disabled) | | **16 + (bidCount + askCount) × 16 bytes** | Max = 16 + depth × 32 bytes |
| **Total** (ORDER_COUNT enabled) | | **16 + (bidCount + askCount) × 20 bytes + 0–4 padding** | Max = 16 + depth × 40 bytes |

**Semantics:**
- Sent on the off-critical-path queue after each book-changing operation
- Buffer pooled per instrument to avoid heap allocation on matching thread; pool buffer size must be computed using the updated formula above
- Level counts may be less than configured depth when book has less liquidity
- Order count fields are absent from the buffer when ORDER_COUNT field group is not configured; the market-data consumer reads these fields only when the field group is enabled at startup
- The `sequenceNumber` field starts at 1 when the matching process starts (or restarts); it is not persisted and resets to 1 on restart — subscribers must not rely on continuity across process restarts; reconnect delivers a full snapshot that implicitly resets the baseline

### BookDelta Event (Matching Layer → Market Data Layer, off-critical-path)

An incremental depth-of-book event carrying only the price levels that changed in a single book-changing operation (Feature 026). `BookDelta` and `BookChanged` events share a single per-instrument off-critical-path queue; a one-byte type prefix at the head of each buffer distinguishes event types (`0x01`=DELTA, `0x02`=SNAPSHOT). The market-data consumer applies `BookDelta` events to `DepthCache` in-place and encodes a `MarketDataIncrementalRefresh (35=X)` body once per event, then fans it out to incremental subscribers (`MDUpdateType=1`). Snapshot subscribers (`MDUpdateType=0`) receive no message for a `BookDelta` event.

Buffers are pre-allocated from a per-instrument pool at startup, sized to `16 + max-delta-entries × 24` bytes. The pool is independent from the `BookChanged` pool.

**Fixed header (16 bytes):**

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Type byte | Unsigned 8-bit integer | 1 byte | `0x01` = DELTA; identifies this buffer on the shared off-critical-path queue |
| Entry count | Unsigned 8-bit integer | 1 byte | Number of level entries in this event; 1–`market.market-data.incremental.max-delta-entries` |
| *(padding)* | — | 2 bytes | Alignment |
| Instrument identity | Signed 32-bit integer | 4 bytes | |
| Sequence number | Signed 64-bit integer | 8 bytes | Per-instrument monotonic counter shared with `BookChanged`; increments on every `BookDelta` or `BookChanged` event emitted for this instrument. Encoded as FIX tag 83 (`RptSeq`) in outbound `MarketDataIncrementalRefresh (35=X)`. Starts at 1 when the matching process starts; not persisted; resets to 1 on restart. Subscribers detect gaps by checking `RptSeq` continuity; a non-contiguous `RptSeq` triggers re-subscription. |
| **Fixed header total** | | **16 bytes** | |

**Per level entry (24 bytes each, repeated `entryCount` times):**

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Side | Unsigned 8-bit integer | 1 byte | 0=Buy, 1=Sell |
| Update action | Unsigned 8-bit integer | 1 byte | 0=ADD (new level inserted), 1=MODIFY (quantity updated at existing level), 2=DELETE (level removed) |
| *(padding / order count)* | — | 6 bytes | **ORDER_COUNT disabled:** 6 bytes padding. **ORDER_COUNT enabled:** 2 bytes padding followed by `Order count` (signed 32-bit integer, 4 bytes) carrying the resting order count at this level (FIX tag 346). Entry size is 24 bytes in both configurations. |
| Price | Signed 64-bit integer | 8 bytes | Fixed-point × 10⁹; the price level that changed |
| Quantity | Signed 64-bit integer | 8 bytes | Aggregate quantity at this level after the operation; 0 on DELETE |
| **Per entry total** | | **24 bytes** | Fixed regardless of ORDER_COUNT configuration |

**Max buffer size:** `16 + max-delta-entries × 24` bytes (ORDER_COUNT disabled or enabled — entry size is invariant).

**Semantics:**
- Emitted instead of `BookChanged` when `market.market-data.incremental.enabled=true` and the number of affected levels does not exceed `market.market-data.incremental.max-delta-entries`. When the limit is exceeded, a `BookChanged` (full snapshot) event is emitted instead, acting as an implicit re-sync for incremental subscribers.
- Level entries are applied to `DepthCache` in order: ADD inserts at the correct sorted position (bids descending, asks ascending); MODIFY updates quantity at the matching price; DELETE removes the level. O(depth) per entry.
- Pool exhaustion: event dropped, `market.data.book_changed.dropped` counter incremented; `DepthCache` not updated for the dropped event.
- Slow incremental subscriber coalescing: the consumer's unified pending slot per subscriber is upgraded from a `35=X` body (DELTA) to a `35=W` body from `DepthCache` (SNAPSHOT) on second arrival; subscriber detects the gap via non-contiguous `RptSeq` and re-subscribes.
- The `RptSeq` value on the initial snapshot delivered to a new incremental subscriber establishes its baseline; subsequent `35=X` messages must have contiguous `RptSeq` values.

### RfqCommand (Session Layer → RFQ Engine)

Sent from the session layer to the RFQ engine via the inbound MPSC transport channel. In Topology A (in-process transport), passed as an object reference — no encoding applied. In Topology B/C, encoded as a fixed-size binary frame. Unused fields for a given command type are set to zero.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Command type | Unsigned 8-bit integer | 1 byte | 1=QuoteRequest, 2=Quote, 3=QuoteCancel, 4=QuoteResponse, 5=TimerExpiry |
| Session identity | Unsigned 16-bit integer | 2 bytes | Sender's sessionId; used to route RfqEvents back to the correct session SPSC |
| Side | Unsigned 8-bit integer | 1 byte | 0=Buy, 1=Sell, 2=TwoWay; 0 if not applicable |
| Timer type | Unsigned 8-bit integer | 1 byte | 1=WindowExpired, 2=QuoteExpired; 0 for non-timer commands |
| Quote type | Unsigned 8-bit integer | 1 byte | 0=INDICATIVE, 1=TRADEABLE, 0xFF=NotSpecified. Set by `FIXTranslator` from FIX tag 537 or per-instrument/global default (Feature 011 Rule QT-1) |
| *(padding)* | — | 2 bytes | Alignment |
| RFQ identity | Signed 64-bit integer | 8 bytes | Unique RFQ id; mapped from FIX tag 131 (QuoteReqID) at the session layer |
| Quote identity | Signed 64-bit integer | 8 bytes | Mapped from FIX tag 117 (QuoteID); 0 if not applicable |
| Instrument identity | Signed 32-bit integer | 4 bytes | Integer symbol mapping from config; 0 for timer commands |
| *(padding)* | — | 4 bytes | Alignment |
| Bid price | Signed 64-bit integer | 8 bytes | Fixed-point × 10⁹; 0 if not applicable |
| Ask price | Signed 64-bit integer | 8 bytes | Fixed-point × 10⁹; 0 if not applicable |
| Bid quantity | Signed 64-bit integer | 8 bytes | 0 if not applicable (Quote: BidSize; -1 when sent as 0, T-0358) |
| Ask quantity | Signed 64-bit integer | 8 bytes | 0 if not applicable (Quote: OfferSize; -1 when sent as 0, T-0358) |
| Quantity | Signed 64-bit integer | 8 bytes | QuoteRequest: requested qty; Quote: its OrderQty, 0 when absent, -1 when sent as 0 (T-0358: it was OrderQty else the larger of BidSize and OfferSize); QuoteResponse: the hit's or counter's OrderQty, the size to trade, 0 when absent; 0 otherwise |
| **Total** | | **72 bytes** | |

**Semantics:**
- Unused fields for a given command type are set to zero
- Timer commands are synthetic (no FIX origin); generated by QuoteWindowManager or PerQuoteExpiryMonitor

### RfqEvent (RFQ Engine → Session Layer)

Sent from the RFQ engine to the session layer via the per-session SPSC transport channel (same routing mechanism as `MatchingEvent`). In Topology A, passed as an object reference. Unused fields for a given event type are set to zero.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Event type | Unsigned 8-bit integer | 1 byte | 1=DEALER_INVITED, 2=QuoteStatusUpdate, 3=QuotePresented, 4=TradeExecuted, 5=RfqCancelled, 6=QuoteExpired |
| Target session identity | Unsigned 16-bit integer | 2 bytes | Recipient sessionId; matches the per-session SPSC routing key |
| Status | Unsigned 8-bit integer | 1 byte | QuoteStatus value for QuoteStatusUpdate; cancel/reject reason code for other events; 0 otherwise |
| *(padding)* | — | 4 bytes | Alignment |
| RFQ identity | Signed 64-bit integer | 8 bytes | |
| Quote identity | Signed 64-bit integer | 8 bytes | 0 if not applicable |
| Instrument identity | Signed 32-bit integer | 4 bytes | |
| Side | Unsigned 8-bit integer | 1 byte | 0=Buy, 1=Sell; 0 if not applicable |
| *(padding)* | — | 3 bytes | Alignment |
| Price | Signed 64-bit integer | 8 bytes | Fixed-point × 10⁹; set for QuotePresented and TradeExecuted |
| Quantity | Signed 64-bit integer | 8 bytes | Set for DEALER_INVITED, QuotePresented, and TradeExecuted |
| **Total** | | **48 bytes** | |

**Semantics:**
- **DEALER_INVITED (1):** sent to each eligible dealer; carries instrumentId, side, quantity
- **QuoteStatusUpdate (2):** sent to the quoting dealer as `QuoteStatusReport` (35=AI); status=0 accepted, status=5 rejected
- **QuotePresented (3):** sent to the requester for each quote in the selection window; one event per quote; carries quoteId, price, quantity
- **TradeExecuted (4):** sent to both the requester and the winning dealer; carries price, quantity
- **RfqCancelled (5):** sent to all active participants; status field carries cancellation reason
- **QuoteExpired (6):** sent to the relevant dealer when a quote's individual validity period expires

**As built (T-0307, ADR 049 §3).** The tables above predate ADR 048; the SBE schema
(`market-messages.xml`, schema version 10) is the layout. T-0307 adds, at the end of each block:
`RfqCommand.accountId` (the sender's account on QuoteRequest and Quote, 0 on the others; block 120
bytes), and `RfqEvent.accountId` (the leg's account) and `RfqEvent.transactTimeMs` (the venue time
logged with the command that executed, epoch milliseconds), set on TradeExecuted (block 112 bytes).
Both are 0 in an entry written before T-0307. Every RFQ event journal entry written since starts
with two bytes, `0xFF` and the schema version, before the block; an entry without them is read as
version 9. Two new types: command `EOD_CUT` (13, the business date `yyyymmdd` in the quantity),
sent by the end-of-day run, and event `EOD_CUT` (14, the date in the price), journal-only, never
sent to a session.

**As built (T-0310, ADR 065).** Schema version 19. Nothing older is read: an RFQ command log or event
journal entry of another version is refused at start, naming the directory to move away.
- **Command-log entries** start, as journal entries do, with `0xFF` and the schema version, then the
  block (136 bytes), every group (written on every entry, empty when none) and the var-data. The block
  gains a risk answer's verdict, blocked scope kind and id, and check id; on `SESSION_UP` whether the
  participant's firm deals; on `QUOTE_REQUEST` whether the requester's dealer relationships are
  restricted. New groups after `lines`: the instrument's terms an RFQ opens under (`terms`, 0 or 1,
  with the dealer list as CompIDs; each line's own `lineTerms` inside `lines`), the facts about each
  dealer firm the request names or a list holds (`dealerFirms`), the dealer firms a restricted
  requester may ask (`allowedDealerFirms`), and the run's venue settings (`runSettings`, 0 or 1, on the
  start command only). Var-data: the client's own id, the dealer's own QuoteID a cancel or status
  request names (each ASCII, at most 64 bytes), the participant's CompID (ASCII, at most 254), and a risk answer's text
  (UTF-8). The session identity is the run's session number; the engine maps it to the participant
  from the session's logon, and gives the RFQ, quote and response ids itself.
- **Command types.** `VENUE_RESTARTED` (12) is the start command, logged at every start (the first
  included) with the run's settings and restart mode. `SESSION_UP` (8) is sent for every session that
  may use RFQ, requesters too, with its CompID, firm and whether it deals. `TIMER_EXPIRY` (5) carries
  its deadline (timer type 5 is a risk check's timeout). New: `RISK_ANSWER` (14), the requester's
  gateway's answer to a risk check: the check id, the verdict (pass, the requester blocked or over a
  limit, the dealer blocked or over a limit), the refusal's text and, for a blocked dealer, the scope
  (participant, firm or account).
- **Event block** (184 bytes) gains a check id, an RFQ command number, a venue id, the requester's
  firm, a client id's kind, and a risk check's dealer leg (side, price, quantity, firm, account). New
  journal-only record types, never sent to a session: `PARTICIPANT` (16: an RFQ participant number
  and, in the text, its CompID, journaled the first time the engine numbers a CompID), `RFQ_CONTEXT`
  (17: a command's number, the venue id it gave, the client's id in the text and its kind, journaled
  before the first event that echoes it; kind 5 is the QuoteID a QuoteStatusRequest named, as sent, under
  the request's reference), `RISK_CHECK` (18: the check id and both legs of the trade the
  engine holds) and `RISK_RESOLVED` (19: the check id and its outcome, traded, refused or ended; after a
  trade it follows both legs, which carry the check id). Every event's participant is the RFQ
  participant number.

**As built (T-0617, ADR 067).** Schema version 21; RFQ's snapshot version 2. Since T-0617 nothing outside Topology A
writes an RFQ command log or event journal: RFQ's log is its cluster's, and its events are its output records.
- **`TRADE_EXECUTED`** carries the trade's notional basis: the price basis (1 per unit, 2 percent of par) and the
  contract multiplier, the instrument's at the gateway that sent the request (in the request's terms; a list's
  lines carry their own). Every other event carries the default (per unit, multiplier 1). An entry with another
  basis code, or a multiplier below 1, is refused.
- **`EOD_CUT`** (command 13) carries a venue command id of the sending gateway (`[0:1][producer:12][count:51]`, ADR
  061) in `rfqId`; the `EOD_CUT` marker (event 14) carries it in `tradeId`. RFQ's service admits a cut once: an id at
  or below its producer's mark writes nothing. Id 0 (Topology A, the admin process) is always taken.
- **New journal-only record `VENUE_COMMAND_TAKEN` (20)**, never sent to a session: written by RFQ's service when it
  admits a venue command with an id other than 0, the id in `tradeId`, under the command's number.

**FIX 4.4 deviation — MDEntryType=B (TradeVolume):** `MDEntryType=B` (TradeVolume) is defined in FIX 4.4 but its use within `MarketDataSnapshotFullRefresh` (35=W) — as SESSION_STATS last-trade volume — is non-standard; this deviation should be disclosed in FIX certification.

### AdminCommand (Admin Process → Target Process)

Sent from the `market-admin` process to a target process (session, sequencer, matching, or market data) via the `AdminTransport` channel. In Topology A (in-process), passed as a direct object reference. In Topology B/C, encoded as a length-prefixed SBE frame. SBE templateId=7.

State-changing commands (types 1–9) are routed through the sequencer for deterministic ordering; read-only queries (types 14–21) go directly to the target process. Unused fields are set to zero.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Command type | Unsigned 8-bit integer | 1 byte | 1=HALT_INSTRUMENT, 2=RESUME_INSTRUMENT, 3=RESUME_INSTRUMENT_AUCTION, 4=SUSPEND_INSTRUMENT, 5=UNSUSPEND_INSTRUMENT, 6=TRIGGER_INTRADAY_AUCTION, 7=KILL_SWITCH_SESSION, 8=KILL_SWITCH_FIRM, 9=KILL_SWITCH_ACCOUNT, 10=SUSPEND_PARTICIPANT, 11=UNSUSPEND_PARTICIPANT, 12=BLOCK_TARGET, 13=UNBLOCK_TARGET, 14=QUERY_BLOCKED, 15=QUERY_INSTRUMENT_STATE, 16=QUERY_INSTRUMENT_BOOK, 17=QUERY_ALL_INSTRUMENTS, 18=QUERY_ALL_SESSIONS, 19=QUERY_SESSION_DETAIL, 20=QUERY_PARTICIPANT, 21=QUERY_SYSTEM_HEALTH, 22=CANCEL_ALL, 23=KILL_SWITCH_PARTICIPANT, 24=RELOAD_CONFIG |
| *(padding)* | — | 1 byte | Alignment |
| Session identity | Unsigned 16-bit integer | 2 bytes | Target sessionId for KILL_SWITCH_SESSION, SUSPEND_PARTICIPANT, QUERY_SESSION_DETAIL; 0 otherwise |
| Instrument identity | Signed 32-bit integer | 4 bytes | Target instrumentId for instrument-scoped commands; 0 otherwise |
| Correlation ID | Signed 64-bit integer | 8 bytes | Unique per-request identifier; echoed in `AdminResponse` for request/response matching |
| Account identity | Signed 32-bit integer | 4 bytes | Target accountId for KILL_SWITCH_ACCOUNT; 0 otherwise |
| Firm identity | Signed 32-bit integer | 4 bytes | Target firmId for KILL_SWITCH_FIRM; 0 otherwise |
| Parameter | Signed 64-bit integer | 8 bytes | General-purpose integer parameter (e.g., participant lookup key); 0 if not applicable |
| **Total** | | **32 bytes** | |

**Semantics:**
- Commands 1–9, 22–23 (state-changing, direct-to-MPSC): `AdminCommandHandler` translates each command to a `MatchingCommand` frame and enqueues it directly on the matching layer's MPSC queue — **bypassing the sequencer**. The wire-level translation is:

  | AdminCommand type | AdminCommandType | MatchingCommand commandType | Notes |
  |-------------------|------------------|-----------------------------|-------|
  | 1 | HALT_INSTRUMENT | 5 (StateTransition) | Instrument state → HALTED |
  | 2 | RESUME_INSTRUMENT | 5 (StateTransition) | Instrument state → CONTINUOUS |
  | 3 | RESUME_INSTRUMENT_AUCTION | 5 (StateTransition) | Instrument state → INTRADAY_AUCTION |
  | 4 | SUSPEND_INSTRUMENT | 5 (StateTransition) | Instrument state → SUSPENDED |
  | 5 | UNSUSPEND_INSTRUMENT | 5 (StateTransition) | Instrument state → CONTINUOUS |
  | 6 | TRIGGER_INTRADAY_AUCTION | 5 (StateTransition) | Instrument state → INTRADAY_AUCTION |
  | 7 | KILL_SWITCH_SESSION | 6 (KillSwitchSession) | Cancel all orders + block entry for session |
  | 8 | KILL_SWITCH_FIRM | 7 (KillSwitchFirm) | Cancel all orders + block entry for firm |
  | 9 | KILL_SWITCH_ACCOUNT | 8 (KillSwitchAccount) | Cancel all orders + block entry for account |
  | 22 | CANCEL_ALL | 4 (CancelAll) | Global cancel; sessId=0 (all sessions) |
  | 23 | KILL_SWITCH_PARTICIPANT | 6 (KillSwitchSession) × N | One KillSwitchSession MatchingCommand per session belonging to the participant | The command is processed on the matching thread in MPSC arrival order. `AdminResponse(OK, sequenceNumber=0)` is returned once the command is enqueued; `sequenceNumber` is always 0 for admin commands because they are not sequencer-logged.
- Commands 10–21 (read-only queries, direct): routed by `AdminCommandRouter` directly to the target process; `AdminResponse` carries the query result in the payload field.
- **`BREACH_RELEASE` (wire value 72; T-0587, ADR 059 §4):** an operator's release of every `operator` breach level of one firm's limit. `Firm identity` carries the firm, `Parameter` the limit (1 firm open exposure, 2 firm resting orders). It goes to the session process. **Off a matching cluster** the one session process decides, and answers `OK` with `{"firmId":…,"limit":"…","detail":"…"}`; a level whose threshold the total is still above is set again at once, and the detail says so. **On a matching cluster** (T-0588, ADR 060) every gateway queues a `BreachRelease` command for shard 0, which the deciding replica applies, and answers `ACCEPTED` (9) with the same body and the detail "queued for shard 0; the deciding replica applies it", or `UNAVAILABLE` (10) with "not queued: the gateway could not take it; try again" when its dispatch refuses it; whether it was applied shows in the next breach records, the replica's log and its counters. A process that neither decides nor queues answers `INVALID_STATE`. Over REST: `POST /admin/breach-levels/firm/{firmId}/{limit}/release`, `{limit}` one of `firm-open-exposure`, `firm-resting-orders` (200, 202 queued, 503 not queued, 409 where it is not served, 400 for an unknown limit or a firm id that is not positive). Over the FIX admin session: `UserRequest` (35=BE) with `UserRequestType=14` and `Username (553)` = `firmId:limit` (the limit by name or as 1 or 2); `UserStatus` 1 when done or queued, 7 otherwise.
- **`END_OF_DAY` (`POST /admin/end-of-day[?businessDate=YYYY-MM-DD]`; T-0523, ADR 061)** answers `COMPLETED`, `ALREADY_COMPLETED` (every shard had closed the date: nothing changed), `STARTED` (the date is the venue's starting point; nothing to settle), `WAITING` (status `ACCEPTED`, HTTP 202: a shard has not reported the close within `market.eod.close-timeout`, and the detail names the shards; the rest of the run follows when it does) or `FAILED` (Feature 029 Rule EOD-1a).
- **Kill switches, their release and a venue-wide state change on a matching cluster (T-0523)** are sent by a gateway as venue commands, with an id (above); the answer stays `OK` (queued for every shard). From the admin process they carry id 0 until #594.
- **`QUERY_BLOCKED` on a matching cluster (T-0587)** lists the targets blocked on the gateway it reaches: its own local blocks and every target a shard's last record holds blocked.
- **Race condition (FIFO-correct):** A state-changing admin command (e.g., `CANCEL_ALL`) and an in-flight client `NewOrder` that has already been sequencer-logged may both be present in the matching layer's MPSC queue concurrently. The MPSC queue is FIFO: whichever command arrives first is processed first. Two orderings are possible — (a) `NewOrder` first: the order rests briefly before being cancelled by the subsequent `CANCEL_ALL`; (b) `CANCEL_ALL` first: the order is processed against an already-halted book and rejected by the pre-match state check. Both outcomes are correct. This is the same FIFO-correct race as CoD `CancelAll` + stop-trigger (Feature 008). Operators should not assume a kill-switch cancels orders submitted in the same millisecond window.

### AdminResponse (Target Process → Admin Process)

Returned synchronously by the target process in response to an `AdminCommand`. In Topology A, returned as a direct object reference. In Topology B/C, encoded as a length-prefixed SBE frame. SBE templateId=8.

| Field | Data type | Size | Notes |
|-------|-----------|------|-------|
| Status | Unsigned 8-bit integer | 1 byte | 1=OK, 2=TIMEOUT, 3=INVALID_STATE, 4=NOT_FOUND, 5=INTERNAL_ERROR |
| *(padding)* | — | 7 bytes | Alignment to 8-byte boundary |
| Correlation ID | Signed 64-bit integer | 8 bytes | Echoes the `correlationId` from the originating `AdminCommand` |
| Sequence number | Signed 64-bit integer | 8 bytes | Reserved; always 0. Admin commands (types 1–9) bypass the sequencer and are not assigned sequence numbers. |
| Payload | Fixed ASCII string | 256 bytes | Null-padded UTF-8 string. Empty for state-changing commands. For query commands, carries a JSON-encoded result (e.g., instrument state, book summary, session detail). Truncated to 255 characters plus null terminator if result exceeds buffer. |
| **Total** | | **280 bytes** | |

**Semantics:**
- `status=OK` for state-changing commands (types 1–9) means the command has been enqueued on the matching layer's MPSC queue — not that the matching layer has applied it; operators should query instrument state to confirm application
- `status=TIMEOUT` when the target process is unavailable; the admin process should retry
- `status=INVALID_STATE` when a state-changing command is invalid for the current state (e.g., halt an already-halted instrument); returned by `AdminCommandHandler` before enqueueing
- Query responses truncated to 255 characters indicate the caller should use a more specific query

### FIX Protocol Messages (External API)

The external API between participants and the system uses FIX 4.4. Key message types:

#### Inbound (from participants)

| MsgType | Name | Port | Purpose |
|---------|------|------|---------|
| D | NewOrderSingle | A (order entry) | Submit a new order |
| F | OrderCancelRequest | A (order entry) | Cancel a resting order |
| G | OrderCancelReplaceRequest | A (order entry) | Modify price or quantity of a resting order |
| V | MarketDataRequest | B (market data) | Subscribe to or unsubscribe from market data for an instrument |
| R | QuoteRequest | A (order entry) | Requester: open an RFQ. See "RFQ over FIX 4.4" (ADR 047) for every RFQ message |
| S | Quote | A (order entry) | Dealer: quote, or revise a quote, on an RFQ it was invited to; re-quote in answer to a counter (QuoteType 1 or 3, T-0357) |
| AJ | QuoteResponse | A (order entry) | Requester: accept (hit/lift), counter, or pass (end the RFQ). Dealer: accept (1) or decline (6) a counter on its own quote (T-0357) |
| Z | QuoteCancel | A (order entry) | Dealer: withdraw its quote, or all its quotes |
| AG | QuoteRequestReject | A (order entry) | Dealer: decline to quote (QuoteRequestRejectReason 10, Pass) |
| a | QuoteStatusRequest | A (order entry) | Requester or dealer: the status of its RFQs or quotes |
| AD | TradeCaptureReportRequest | C (drop copy) | T-0606: ask for the reports kept since a start, and optionally the later ones tagged with the request's id; see "Recovery on a drop-copy session" below |

#### Outbound (to participants)

| MsgType | Name | Port | Purpose |
|---------|------|------|---------|
| 8 | ExecutionReport | A (order entry) | Order state change notification |
| 9 | OrderCancelReject | A (order entry) | Rejection of a cancel or cancel/replace request |
| W | MarketDataSnapshotFullRefresh | B (market data) | Market depth snapshot after each book change; also used as re-sync baseline for incremental subscribers |
| X | MarketDataIncrementalRefresh | B (market data) | Per-level incremental depth update (Feature 026), sent to `MDUpdateType=1` subscribers, and trade prints, sent to incremental subscribers that listed `MDEntryType=2`. Layout in "Market Data Message Layouts" below |
| f | SecurityStatus | B (market data) | Trading status of one instrument: sent when the status changes, and after a subscriber's first snapshot when the instrument is not in continuous trading |
| h | TradingSessionStatus | B (market data) | Venue-wide session event (session start / end, market open / close) |
| Y | MarketDataRequestReject | B (market data) | Rejection of a `MarketDataRequest`; key fields: MDReqID (tag 262), MDReqRejReason (tag 281, optional; see "Market data request reject reasons"), Text (tag 58) |
| R | QuoteRequest | A (order entry) | To each invited dealer: the invitation to quote |
| S | Quote | A (order entry) | To the requester: a dealer's quote |
| AJ | QuoteResponse | A (order entry) | To dealers: the RFQ's outcome (done away, cover, expired, pass) or a counter |
| AI | QuoteStatusReport | A (order entry) | Status only: RFQ open, quote accepted or rejected, removed, expired, cancelled, not found |
| AG | QuoteRequestReject | A (order entry) | To the requester: its QuoteRequest refused |
| AE | TradeCaptureReport | C (drop copy) | Post-trade fill report sent to drop copy sessions; see TradeCaptureReport section below |
| AQ | TradeCaptureReportRequestAck | C (drop copy) | T-0606: the answer to a TradeCaptureReportRequest: accepted with the snapshot's count, or rejected |
| B | News | C (drop copy) | T-0606: right after each Logon, what the session's default subscription covers, the earliest trading date kept, and that a TradeCaptureReportRequest with `TradeDate (75)` of that date recovers every report kept |
| j | BusinessMessageReject | A, B | Rejection of a structurally valid message received on the wrong port or with an unsupported MsgType for this session type |
| 3 | Reject | A, B | Malformed or unrecognised message |

#### Market Data Message Layouts (`fix.4.4.standard` and `fix.5.0sp2.standard`)

The market-data messages are readable by a stock FIX 4.4 decoder (T-0215): every field is where
the FIX 4.4 dictionary puts it, and the venue's own conformance tests decode each message with
decoders generated from the unmodified FIX 4.4 dictionary, with validation on. The two standard
dialects emit the same body; they differ only in framing (`8=FIX.4.4`, or `8=FIXT.1.1` with
`1128=9`).

**One documented extension — `RptSeq (83)` at message level.** `35=W`, book `35=X` and `35=f`
carry the instrument's sequence number as `83` directly after `MsgType` (after `MDReqID` once
framed, where the message has one). FIX 4.4 does not list `RptSeq` on these messages (FIX 5.0 SP2 has it, but inside each
`NoMDEntries` entry). It is `RptSeq` that lets a subscriber detect a gap and ask for a replay, so
it stays. A decoder that ignores fields it does not expect reads the book in full without it, a
strictly validating one must be told to allow tag 83 on these three messages. Nothing else in these
messages is outside FIX 4.4.

| Message | Fields, in wire order (after the standard header) |
|---------|----------------------------------------------------|
| `35=W` snapshot | `MDReqID (262)`, `RptSeq (83)`, `Symbol (55)`, `NoMDEntries (268)`, then per level `MDEntryType (269)` = `0` bid / `1` offer, `MDEntryPx (270)`, `MDEntrySize (271)`. Bids first, best price first on each side. For a subscriber that listed Trade, and once the instrument has traded, a final entry `MDEntryType (269)` = `2`, `MDEntryPx`, `MDEntrySize` holds the last trade (no trade id: FIX 4.4 has no `MDEntryID` in a snapshot entry). When the last trade is an RFQ trade, the entry carries the RFQ mark after `MDEntrySize`, as the print does (T-0307). A snapshot never carries a status entry. An empty book is `268=0` |
| `35=X` book update | `MDReqID (262)`, `RptSeq (83)`, `NoMDEntries (268)`, then per entry `MDUpdateAction (279)` = `0` new / `1` change / `2` delete, `MDEntryType (269)`, `Symbol (55)`, `MDEntryPx (270)`, `MDEntrySize (271)`. `MDUpdateAction` leads every entry and every entry names its instrument. There is no `Symbol` at message level |
| `35=X` trade print | `MDReqID (262)`, `NoMDEntries (268)` = `1`, then `MDUpdateAction (279)` = `0`, `MDEntryType (269)` = `2`, `MDEntryID (278)` = the venue's trade id (T-0511: on a cluster the 22 characters of "ExecID and trade ids", the same text as on the trade's `ExecutionReport`s), `Symbol (55)`, `MDEntryPx (270)`, `MDEntrySize (271)`. No `RptSeq`: a print is not a step in the book's sequence, so it neither fills nor opens a gap |
| `35=X` RFQ trade print (T-0307) | As a trade print, `MDEntryID (278)` the RFQ trade id, with the RFQ mark after `MDEntrySize (271)`: by default `MDMkt (275)` = `RFQ`. The field is `market.market-data.rfq-trade-mark.field` (`MD_MKT` 275, `TRADING_SESSION_SUB_ID` 625, `TRADE_CONDITION` 277, or `NONE` for no mark) and the value `market.market-data.rfq-trade-mark.value` (default `RFQ`). Nothing of the quotes, the dealer or the requester (Feature 011 Rule MD-2). An order-book print carries no mark |
| `35=f` security status | `RptSeq (83)` = the instrument's sequence number at that moment (omitted when there is none), `Symbol (55)`, `SecurityTradingStatus (326)`. No `MDReqID` |
| `35=h` session status | `TradingSessionID (336)` = `1` (the venue runs one trading session), `TradSesStatus (340)`. No `MDReqID` |

**Status for a late joiner.** A subscriber's first `35=W` is followed by a `35=f` for that
instrument when the instrument is in any state other than continuous trading (halted, suspended,
an auction phase, closed). A subscriber joining an instrument in continuous trading receives the
snapshot only: no status message means the instrument is trading normally. Later status changes
arrive as `35=f` as they happen.

**Before T-0215.** The dialect carried `Symbol` at message level on `35=X` and none in the
entries, omitted `MDUpdateAction` on trade prints and put the trade id in `83`, could add a
non-standard `MDEntryType=f` status row to a snapshot (never emitted in production), and sent
`35=h` without `TradingSessionID`. A stock decoder rejected or misread each of these.

#### Market Data Delivery Contract

What a subscriber receives is decided by its own `MarketDataRequest (35=V)`: the update type it
asked for (`MDUpdateType (265)`) and the entry types it listed (`MDEntryType (269)` in
`NoMDEntryTypes`). The venue publishes three entry types: Bid (`0`), Offer (`1`) and Trade (`2`).
The book is published whole: a request that lists Bid or Offer receives both sides.

| Event | Full refresh (`265=0` or absent) | Incremental (`265=1`) |
|-------|----------------------------------|------------------------|
| Subscribe | `35=W`, then `35=f` if the instrument is not in continuous trading | the same |
| Book change | `35=W` of the book after the change. **Never a book `35=X`** | `35=X` with the changed levels |
| Book reset or wide change (halt, end of day, a change touching more levels than a delta may carry) | `35=W` | `35=W`: the new baseline. Its `RptSeq` continues the sequence |
| Trade, subscriber listed Trade | The last trade is the final entry of the subscriber's snapshots, so it arrives with the `35=W` of the book change the trade caused. **Never a `35=X`** | Trade-print `35=X`. Its snapshots also end with the last trade |
| Trade, subscriber did not list Trade | nothing | nothing |
| Trading status change | `35=f` | `35=f` |
| Venue session event | `35=h` | `35=h` |

A subscriber that listed Trade only (no Bid or Offer) receives no book: its snapshots hold the
last trade and no levels. In full-refresh mode it is sent such a `35=W` on each trade, in
incremental mode a trade-print `35=X`.

**An RFQ trade (T-0307, Feature 011 Rule MD-1).** It changes no book, so a full-refresh subscriber
that listed Trade is sent a `35=W` when it arrives, its last entry the RFQ trade with its mark; an
incremental subscriber gets the RFQ trade print. A print lost because the RFQ engine's channel to
market data was full is not sent again; the trade stands.

An incremental subscriber that keeps up receives no `35=W` after its first, other than the
book-reset snapshots in the table. In particular the venue does not replace a `35=X` with a
snapshot merely because earlier messages for that subscriber are still queued.

**Requests the venue refuses** (`MarketDataRequestReject (35=Y)`):

| Condition | `MDReqRejReason (281)` |
|-----------|------------------------|
| The list names an entry type other than `0`, `1`, `2`, or names none | `8` (unsupported `MDEntryType`) |
| `MDUpdateType` is one the venue's delivery model does not offer, or incremental on a conflated session | `6` (unsupported `MDUpdateType`) |
| The request would take the session past `max-subscriptions-per-session` (`Text=Subscription limit exceeded`) or the venue past `max-subscriptions` (`Text=Venue subscription limit exceeded`) | `2` (insufficient bandwidth, the closest FIX 4.4 value) |

**Delivery model.** The venue-wide delivery model limits which update types exist at all:

| Delivery model | Full refresh | Incremental |
|----------------|--------------|-------------|
| `EVENTUALLY_CONSISTENT` (default), `AUTHORITATIVE_ON_SUBSCRIBE` | offered, as in the table above (plus, under `EVENTUALLY_CONSISTENT`, a periodic `35=W` for a subscriber whose last snapshot is behind the book) | offered |
| `SNAPSHOT_ONLY` | offered | not offered |
| `PERIODIC_FULL` | offered: a `35=W` on the timer, not per change | not offered |
| any model, for a conflated session | offered: the latest book as a `35=W` at most once per the session's interval, when it has changed | not offered |
| `INCREMENTAL_ONLY` | not offered | offered. No `35=W` after the first, book resets included, so the subscriber sees a hole in `RptSeq` there and recovers by the venue's recovery mode. The one exception is a resync snapshot after a dropped message |

**Conflation, per session (T-0259).** A session is conflated when its interval is above 0: its own
`conflation-interval-millis` on its entry in `market.firms[].sessions[]` or
`market.sessions.list[]`, or, if it sets none, the venue's
`market.market-data.profile.conflation-interval-millis` (default 0). A session may set 0 to receive
every update on a venue that conflates, or an interval on one that does not. A conflated session
receives each subscribed book as a `35=W` at most once per interval, and only when the book has
changed since the last one it was sent; trade prints and `35=f` are not conflated. It is subscribed
for full refreshes: an incremental request is refused (reason 6) under `REJECT`, or served as full
refresh under `VENUE_MODEL_WINS`. An unconflated session on the same venue receives every update.

**Slow consumers.** A message that cannot be delivered (the subscriber's queue is full, or its
connection is pushing back) is dropped, never held: one slow subscriber does not delay the
others. What follows is the venue's slow-consumer policy:

| Policy | After a dropped message |
|--------|-------------------------|
| `RESYNC_AFTER_DROP` (default) | One `35=W` as soon as it can be queued (and the current `35=f` if a status message was lost), then the normal stream resumes. An incremental subscriber may see the `RptSeq` hole before the snapshot arrives. Trade prints lost in the hole are not re-sent; the snapshot carries the last trade |
| `DISCONNECT` | The session is disconnected. The client logs on again and re-subscribes |
| `CLIENT_RECOVERS` | Nothing. The stream continues with a hole in `RptSeq`, and the client recovers by the venue's recovery mode (re-subscribe or replay) |

**Venue configuration** (`market.market-data.profile.*`), for reproducing other markets:

| Key | Values | Default |
|-----|--------|---------|
| `update-type-mismatch` | `REJECT` (reason 6), or `VENUE_MODEL_WINS` (accept, and serve the subscriber in the mode the delivery model offers) | `REJECT` |
| `entry-types` | `HONOUR_REQUEST`, or `IGNORE_REQUEST` (the list is not read: every subscriber gets the book and every trade as a trade-print `35=X`, snapshots carry no trade entry) | `HONOUR_REQUEST` |
| `slow-consumer` | `RESYNC_AFTER_DROP`, `DISCONNECT`, `CLIENT_RECOVERS` | `RESYNC_AFTER_DROP` |
| `conflation-interval-millis` | milliseconds, 0 = every update; the default for sessions that set none | `0` |

**Venue limits** (`market.market-data.*`, T-0259), 0 = none: `max-sessions`, market-data sessions
logged on at once (a logon past it is refused: Artio sends a Logout and disconnects; a client
logging on again does not count against itself); `max-subscriptions`, instrument subscriptions
across all sessions (refused with a `35=Y` as above). With neither set there is no limit; the
venue has been measured serving 400 sessions with 4,800 subscriptions over 100 instruments.

`VENUE_MODEL_WINS` with `IGNORE_REQUEST` is the venue's behaviour before T-0216, except that a
full-refresh subscriber no longer receives book `35=X`.

#### Key FIX Fields

| Tag | Name | Notes |
|-----|------|-------|
| 11 | ClOrdID | Client-assigned order identity; must be unique within a session |
| 21 | HandlInst | Required on every `NewOrderSingle`; fixed value `1=AutomatedExecutionNoIntervention`; the system always handles orders automatically without manual intervention. A `NewOrderSingle` with `HandlInst` ≠ `1` is rejected with `ExecType=Rejected, OrdRejReason=11 (UnsupportedOrderCharacteristic)`. |
| 41 | OrigClOrdID | The ClOrdID being cancelled or replaced |
| 39 | OrdStatus | FIX 4.4 wire values: `0`=New, `1`=Partially Filled, `2`=Filled, `4`=Cancelled, `C`=Expired, `8`=Rejected. Internally the SBE codec maps `C` to numeric value 6. **Implementation note:** This system does not emit `OrdStatus=5` (Replaced) on cancel/replace confirmations — cancel/replace is signaled by `ExecType=5 (Replace)` with the order's current fill status (`OrdStatus=0`, `1`, or `2`). (`OrdStatus=5` is a valid FIX 4.4 enumeration value; this system simply does not use it.) Counterparty OMS systems must use `ExecType=5` as the replace confirmation signal, not `OrdStatus`. |
| 20 | ExecTransType | FIX 4.2 field documented for reference only; fixed value `0=New`. Not present in FIX 4.4 — this system does not include ExecTransType in outbound ExecutionReports |
| 150 | ExecType | FIX 4.4 wire values: `0`=New, `F`=Trade (partial or full fill), `4`=Cancelled, `5`=Replace, `8`=Rejected, `C`=Expired, `H`=TradeCancel (bust), `G`=TradeCorrect (correction). Internally the SBE codec uses numeric values 0–6 for normal execution events; `H` and `G` are derived from `BustCorrectionEvent.operationType` — see BustCorrectionEvent section and mapping table below |
| 40 | OrdType | 1=Market, 2=Limit, 3=Stop, 4=StopLimit. A `NewOrderSingle` with an `OrdType` value not in this set is rejected at the session layer with `ExecType=Rejected, OrdStatus=Rejected, OrdRejReason=11 (UnsupportedOrderCharacteristic), Text="Unsupported OrdType value"`. |
| 59 | TimeInForce | 0=Day, 1=GTC, 3=IOC, 4=FOK, 6=GTD |
| 54 | Side | 1=Buy, 2=Sell |
| 55 | Symbol | Instrument symbol |
| 60 | TransactTime | Client timestamp; validated for staleness and future skew when `market.pre-trade.transact-time-max-age-seconds` is configured (no default — validation is disabled when the key is absent). Stale: `serverClock - transactTime > maxAgeSeconds` → `OrdRejReason=4`, `Text="TransactTime too old"`. Future skew: `transactTime - serverClock > maxAgeSeconds` → `OrdRejReason=4`, `Text="TransactTime too far in the future"`. Recommended value for MiFID II algorithmic trading: 2 (seconds). |
| 432 | ExpireDate | For GTD orders: `YYYYMMDD`. The order is good through that day in the venue's time zone (`market.trading-schedule.timezone`): it expires when the instrument closes that day, or at the end of the day if no close runs (F-004 Rule TIF-2). A GTD order must carry `ExpireDate` or `ExpireTime` (T-0230) |
| 126 | ExpireTime | For GTD orders: a UTC timestamp, `YYYYMMDD-HH:MM:SS[.sss]`. The order expires at that instant. When both are sent, `ExpireTime` decides and `ExpireDate` is only echoed. An expiry that is not in the future by the venue clock, or cannot be read, rejects the order (`Text="GTD expiry is in the past"`). At expiry the participant receives an `ExecutionReport` with `ExecType=C`, `OrdStatus=C`, `LeavesQty=0` and the order's `CumQty`. An order whose `ExpireTime` falls after a market close and before the next open expires at that close. With `market.pre-trade.max-gtd-days` set, an expiry further ahead than that many calendar days is rejected with `OrdRejReason=11` (T-0236) |
| 1 | Account | Used for self-match prevention detection |
| 14 | CumQty | Total filled quantity |
| 151 | LeavesQty | Quantity still open for execution. `0` on every report whose `OrdStatus` is Canceled, Rejected or Expired, whoever ended the order (the participant, self-match prevention, an IOC/FOK/market residual, a mass cancel, the venue): an order that has ended has nothing left open. What was cancelled is `OrderQty (38)` less `CumQty (14)`. (T-0227: several unsolicited cancels used to carry the cancelled quantity here.) |
| 6 | AvgPx | Average fill price: cumulative notional ÷ `CumQty`, rounded half up to 9 decimals (ADR 046) |
| 31 | LastPx | Fill price for this event |
| 32 | LastQty | Fill quantity for this event |
| 58 | Text | Human-readable rejection reason |
| 103 | OrdRejReason | 0=BrokerCredit, 1=Unknown symbol, 2=Exchange closed, 3=Order exceeds limit, 4=Too late to enter, 5=Unknown order (**`OrderCancelRequest`/`OrderCancelReplaceRequest` only** — FIX 4.4 reserves this code for cancel/cancel-replace requests referencing an unknown order; it is never emitted on `NewOrderSingle` rejects), 11=UnsupportedOrderCharacteristic, 99=Other. **Consolidated mapping:** For the complete mapping from each pre-trade validation rule (P-1, Q-1, I-1, N-1, etc.) to its emitted `OrdRejReason` code and `Text` value, see [Feature 004 Pre-Trade Checks requirements.md](../../features/004-pre-trade-checks/requirements.md) — the per-rule rejection table there is the normative source. |
| 102 | CxlRejReason | 0=Too late to cancel, 1=Unknown order, 3=Order already in pending status, 6=Duplicate ClOrdID, 99=Other (the cause is in `Text (58)`). See "OrderCancelReject content" below |
| 37 | OrderID | Server-assigned order identity; required on every `ExecutionReport` and `OrderCancelReject`; on an `OrderCancelReject` for an order the venue cannot resolve it is the literal `NONE`; see OrderID generation below |
| 17 | ExecID | Server-assigned execution identity; required on every `ExecutionReport`; unique across the lifetime of the system. Its forms are under "ExecID and trade ids" below |
| 434 | CxlRejResponseTo | 1=OrderCancelRequest, 2=OrderCancelReplaceRequest, set from the type of the rejected request |

#### Prices and quantities are held exactly (T-0288)

The venue holds prices to 9 decimals (fixed-point × 10⁹, ADR 046) and quantities as whole numbers. A price or quantity on an inbound message that it cannot hold exactly (more decimals, a fractional quantity, or a value too large) is rejected with the reason in `Text (58)`. It is never truncated or rounded. Trailing zeros are fine. The rules and texts are Feature 004 Rule P-0; RFQ prices are also checked against the instrument's tick and limits (Rule RF-P).

**Price precision (ADR 046).** Every price the venue accepts or sends is held to 9 decimals, one scale for every instrument. On FIX (order entry, drop copy, RFQ, market data) a price is sent at full precision with trailing zeros dropped: `99.515625`, `100`, `10.5`. A price with more than 9 decimals, or not a multiple of the instrument's tick, is rejected (Rules P-0, P-1). A client learns an instrument's tick from SecurityList or SecurityDefinition (MinPriceIncrement, 969), or from admin REST (`GET /admin/instruments`, where `tick`, `lowestPrice` and `highestPrice` are decimal strings).

**Instrument reference data and discovery (Feature 041, T-0294).** An instrument may have a reference block: SecurityType (167), SecurityID (48) with SecurityIDSource (22: `1` CUSIP, `2` SEDOL, `4` ISIN, `5` RIC, `8` exchange symbol), CouponRate (223), MaturityDate (541), IssueDate (225) and Currency (15).
- **Naming an instrument.** NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest, OrderMassCancelRequest, QuoteRequest and MarketDataRequest name it by Symbol (55), by SecurityID with SecurityIDSource, or by both, which must agree.
  - An unknown pair is rejected as an unknown instrument: `Unknown SecurityID <id> (SecurityIDSource <n>)`.
  - A pair naming another instrument than the Symbol is rejected: `SecurityID <id> (SecurityIDSource <n>) is not Symbol <s>`.
  - A SecurityID without its source, or the reverse, is rejected: `SecurityID requires SecurityIDSource`.
- **Reports.** ExecutionReport, TradeCaptureReport, SecurityStatus and FIX market data carry Symbol and, for an instrument with a reference block, 48, 22, 167, 541, 225 and 223.
- **SecurityListRequest (35=x)** is answered with a SecurityList (35=y).
  - SecurityListRequestType (559) 4 lists every instrument; 0 lists the one named.
  - Each entry carries the Instrument component, Currency, RoundLot (561, the lot size) and MinPriceIncrement (969, the tick), with TotNoRelatedSym (393, the instruments in the whole answer). A long list is split into fragments of under 16 KB each (T-0343): LastFragment (893) is N on each but the last, which has Y.
  - SecurityRequestResult (560) is 0, 2 (none found) or 1 (unsupported request type).
- **SecurityDefinitionRequest (35=c)** naming one instrument is answered with a SecurityDefinition (35=d): SecurityResponseType (323) 1 with the same fields, or 6 when the venue has no such instrument.
- **Where and when.** Both are answered on the order-entry and market-data ports, gated by the catalog values `SECURITY_LIST_REQUEST` and `SECURITY_DEFINITION_REQUEST`.
- **MinPriceIncrement** is a FIX 5.0 field the venue sends as an extension on FIX 4.4. The price precision follows from it: a FIX price is a decimal string, and the venue holds 9 decimals. The SBE market-data feed (schema version 3 since T-0307) carries each price as a `Price` composite: an `int64` mantissa with a constant exponent of −9.

#### RFQ over FIX 4.4 (Feature 011, ADR 047)

The rules of engagement for RFQ: what a requester and a dealer send and receive, field by field.
It is the target the RFQ roadmap builds (`features/011-rfq-engine/roadmap.md`); the item that
builds each part is named in brackets, e.g. [RQ-2]. Where the venue differs from this section,
the venue is wrong. Every message and value below is in the FIX 4.4 dictionary as it stands; no
extension tags are used. A client encoding with the standard FIX 4.4 dictionary (QuickFIX/J's
`FIX44.xml`) can send and read all of it (T-0351, checked by `RfqStandardFix44SystemTest`).

**As built (T-0302 RQ-2, T-0303 RQ-3, T-0342, T-0311 RQ-11, T-0313 RQ-13).** The messages of the flow are the ones below: the
invitation (35=R), the acknowledgement and every status (35=AI), the presented quotes (35=S, under
the venue's QuoteIDs, which are the only ones a requester can accept by), QuoteRequestReject
(35=AG) for a refused request and for a dealer's pass, QuoteResponse (35=AJ) for what a dealer is
told, QuoteStatusRequest (35=a), and fills with OrdType `D`. The lifecycle of 3, 7 and 10 is built:
`LIVE` and `SEALED` presentation, revisions, withdrawals, passes, ValidUntilTime, ExpireTime, the
selection timeout, the requester-closed window, AUTO_BEST, disconnects and the instrument's close.
Where the venue still differs:
- The venue's messages name the other side of an RFQ only as its disclosure model says ("Who is
  named", T-0313); under `ANONYMOUS`, the default, none do.
- A dealer that has passed, withdrawn or let its quote expire is not told the RFQ's end again (it
  had its answer); the table in 7 lists it among "each invited dealer without one".
- Under `SEALED`, a requester-closed window (W-3) closes only at its safety bound,
  `quote-window.max-timer-seconds`: the requester sees no quote to accept before then.
- Under AUTO_BEST the requester's fill carries its QuoteReqID as ClOrdID. QuoteReqIDs are not in
  the session's shared id space, so it can equal one of the requester's order ClOrdIDs; OrdType `D`
  tells the RFQ report apart.
- Under AUTO_BEST a requester-closed window (W-3) closes at its safety bound, unless every dealer is
  done sooner: the requester may not accept.
- A refused acceptance's ExecutionReport has OrderID `R<n>-1`, the same as the requester's fill,
  and an ExecID derived from the RFQ event journal, as a fill's is (T-0306, ADR 048).
- A dealer whose quotes are being withdrawn after its disconnect is refused at logon until that is
  done (Feature 011 Rule DC-3), at most 10 s.
- A fill's OrderID is `R<n>-1` (requester) or `R<n>-2` (dealer). Its ExecID is the decimal of
  `(1 << 62) | (0x3FFF << 48) | p`, `p` the fill's position in the RFQ event journal, and both fills
  of a trade carry one trade id in SecondaryExecID (527). RFQ ids, quote ids and ExecIDs never repeat across
  restarts of a venue with persistence (Topology B/C); Topology A starts afresh (T-0306, ADR 048).
- The QuoteRespIDs the venue sends dealers are `R<n>-N<p>`, `p` the notice's journal position; on RFQ's
  cluster (T-0617, ADR 067) `p` is the notice's record number in RFQ's output.
- What losing dealers are told when an RFQ trades is the instrument's `dealer-feedback` level
  (T-0314, "What losing dealers learn" below).

##### Sessions and roles

- RFQ runs on the **order-entry sessions**. There is no separate RFQ port.
- Each session has an RFQ role: `REQUESTER`, `DEALER` or `BOTH` (Feature 011 Rule RF-PR) [RQ-1].
  A message the session's role does not allow is refused with BusinessMessageReject (35=j),
  BusinessRejectReason 6 (Not Authorized). It is set per session: `rfq-role` in the settings, the
  `rfq_role` column with the JDBC source, `rfqRole` on the admin API; `BOTH` when not set.
- An instrument takes RFQs when its trading mode is `RFQ` or `BOTH`: its `trading-mode` setting,
  whose default, `ORDER`, refuses every QuoteRequest (658=2) (T-0354). It is named as on every
  order-entry message: by Symbol (55), or by SecurityID (48) with SecurityIDSource (22)
  (Feature 041).
- Prices are decimals on the instrument's tick, held to 9 decimals and refused if more precise
  (T-0288, ADR 046). For an instrument whose price basis is `PERCENT_OF_PAR` the price is a
  percent of face value and the quantity is face value.
- **RFQs follow the order book** (user, 2026-10-29): an RFQ can be opened, quoted and accepted
  only while its instrument is in continuous trading. See "10. Disconnects, the close and
  restarts".
- **Times** (ExpireTime 126, ValidUntilTime 62) are UTC and are compared with the venue's clock,
  not the client's. The TransactTime (60) on the venue's messages gives the venue's time. A
  client's own TransactTime on an RFQ message is informational.
- **Firm ids.** Where a dealer or a requester is named (PartyID 448 under PartyRole 35, 13 or 17),
  the id is the firm's id in the venue's membership (`market.firms[*].id`, as a decimal string,
  PartyIDSource `D`). Participants are given them when they are set up; no FIX message lists
  them.

##### Identifiers

| Id | Assigned by | Seen by | Rule |
|----|-------------|---------|------|
| QuoteReqID (131), requester's | the requester | the requester | Unique among the session's RFQs while they are open and while the venue remembers them after, its most recent RFQs (ADR 044). A duplicate is refused. Echoed on every message to the requester about that RFQ. |
| QuoteReqID (131), venue's | the venue | the dealers | The RFQ's own id, the same for every dealer invited; `R` followed by digits. The requester's id is never shown to dealers. |
| QuoteID (117), dealer's | the dealer | the dealer | Unique for the dealer, like a ClOrdID, across its logons: a QuoteID it sent on an earlier logon is still its own while the venue remembers that quote's RFQ, so it is refused for a new quote (QuoteStatusReport 297=5, "QuoteID … has already been used") and names the earlier quote to a QuoteStatusRequest and a QuoteCancel (T-0353). A revised quote has a new QuoteID. Echoed on every message to the dealer about that quote, on whichever logon the dealer has then. |
| QuoteID (117), venue's | the venue | the requester | One per quote revision shown to the requester; `Q` followed by digits. The requester accepts by it. A dealer's revision gets a new one, so a requester never trades at a price it was not shown. |
| QuoteRespID (693) | the requester on its QuoteResponse; the venue on the QuoteResponses it sends dealers | each its own | The requester's must be unique within its session. |
| QuoteID (117) on a report about a whole RFQ | the venue | both sides | FIX 4.4 requires a QuoteID on every QuoteStatusReport. One about the RFQ rather than a quote carries the RFQ's own id, `R` and digits, which no quote id a requester is shown (`Q` and digits) can equal; a dealer tells it from a report about its quote by its own QuoteIDs. `R0` where no RFQ is known (an answer about nothing found); the Symbol is then `[N/A]` if the message named none (T-0351). |
| Trade id: SecondaryExecID (527) on ExecutionReports; TrdMatchID (880) and SecondaryExecID (527) on TradeCaptureReport | the venue | both sides | One per trade, the same on both ExecutionReports (T-0306) and on the drop-copy TradeCaptureReport (T-0307) [RQ-7]. A decimal number, from the RFQ command that executed (ADR 048). FIX 4.4's ExecutionReport has no TradeReportID. The TradeCaptureReport's TradeReportID (571) is the drop copy's own counter, not the trade id (ADR 049 §6). |
| ExecID (17) | the venue | each side | Per report, derived from its position in the RFQ event journal, as an order fill's is from the event journal's (ADR 045, ADR 048). The same in every run of a venue with persistence. |

Ids are printable ASCII, at most 64 characters, and compared exactly [RQ-1]. Since T-0310 a
client's id that is longer, or has a character outside ASCII, is refused, Text "QuoteReqID (131) is
longer than 64 characters" or "QuoteReqID (131) must be ASCII" (QuoteID (117), QuoteRespID (693),
QuoteStatusReqID (649) the same), each by its message's refusal below; the venue checks a repeated
id after it has taken the message in order, so an id sent just before is known.

**One id space per session.** A session's ClOrdIDs (11), the QuoteIDs it sends as a dealer and
the QuoteRespIDs it sends as a requester are unique across all three, for as long as the
venue keeps them (ClOrdIDs as `market.session.closed-orders` keeps them, RFQ ids while the venue
remembers their RFQ, ADR 044; a dealer's QuoteIDs on every logon of the dealer, T-0353): one that repeats
any of them is refused. So an ExecutionReport's ClOrdID always names exactly one thing the
session sent. RFQ reports are also marked: OrdType (40) `D` (Previously Quoted) on every RFQ
ExecutionReport, fills and refusals alike, where an order's report carries the order's OrdType
[RQ-1, RQ-2].

##### The flow

```mermaid
sequenceDiagram
    participant Rq as Requester
    participant V as Venue
    participant D as Dealer
    Rq->>V: QuoteRequest 35=R
    V-->>Rq: QuoteStatusReport 35=AI, QuoteStatus 0 (RFQ open)
    V->>D: QuoteRequest 35=R (venue QuoteReqID)
    D->>V: Quote 35=S (dealer QuoteID)
    V-->>D: QuoteStatusReport 35=AI, QuoteStatus 0
    V->>Rq: Quote 35=S (venue QuoteID)
    Rq->>V: QuoteResponse 35=AJ, QuoteRespType 1 (hit or lift)
    V->>Rq: ExecutionReport 35=8, ExecType F
    V->>D: ExecutionReport 35=8, ExecType F
    V->>D: to each other dealer, by dealer-feedback, QuoteResponse 35=AJ 694=5 (done away) by default
```

**1. Request** (requester → venue: QuoteRequest 35=R) [RQ-1, RQ-2]

| Tag | Field | Req | Use |
|-----|-------|-----|-----|
| 131 | QuoteReqID | Y | The requester's id. |
| 146 | NoRelatedSym | Y | 1 for a single request; 2 to `market.rfq.list.max-lines` for a list, one entry a line (see "Lists", T-0355). The fields below are each entry's. |
| 55 / 48 / 22 | Symbol / SecurityID / SecurityIDSource | Y | The instrument. |
| 54 | Side | N | 1 Buy or 2 Sell: the requester's side. Absent: a two-way request; dealers quote both sides and the requester names its side when it accepts (5, 8) [RQ-12, T-0312]. Under `execution-mode: AUTO_BEST` a two-way request is refused (658=99, see "Refusals"). |
| 38 | OrderQty | Y | The quantity, a whole number. |
| 537 | QuoteType | N | 1 (Tradeable) asks for firm quotes: a dealer's indicative quote is refused (297=5). 0 (Indicative) lets dealers send indicative ones too; an indicative quote is shown, never executable (Feature 011 Rule QT-2): only a tradeable quote can be accepted. Absent: `market.rfq.quote-type.request-default` (TRADEABLE unless set). Any other value is refused (658=99). |
| 126 | ExpireTime | N | When quoting closes: at most `market.rfq.quote-window.max-timer-seconds` from now and at least `market.rfq.quote-window.min-timer-seconds` (T-0361); one beyond the maximum is cut to it and one closer than the minimum raised to it, neither refused, and the acknowledgement's ExpireTime gives the close set (below). Already past: refused, 658=4. Absent: the instrument's window. |
| 453 | NoPartyIDs (inside NoRelatedSym) | N | Named dealers: one entry per dealer firm, PartyID (448) the firm's id (a decimal number from 1 to 2147483647), PartyIDSource (447) `D`, PartyRole (452) 35 (Liquidity Provider). A firm named twice counts once; entries with another PartyRole are ignored; every entry needs a PartyRole. None named: every eligible dealer. See "Who is invited" (T-0311). |
| 60 | TransactTime | N | The requester's time. |
| 58 | Text | N | Free text, not passed on. |

The venue answers with one of:
- **QuoteStatusReport (35=AI)**, QuoteReqID (the requester's), QuoteID (117) the RFQ's id (`R` and digits), QuoteStatus (297) 0 (Accepted), ExpireTime (126) when quoting closes, Symbol: the RFQ is open.
- **QuoteRequestReject (35=AG)**, QuoteReqID, QuoteRequestRejectReason (658), Text (see "Refusals"), and the request's instrument in NoRelatedSym, which FIX 4.4 requires.

**2. Invitation** (venue → each invited dealer: QuoteRequest 35=R) [RQ-2]

| Tag | Field | Use |
|-----|-------|-----|
| 131 | QuoteReqID | The venue's RFQ id. |
| 146 | NoRelatedSym | 1. |
| 55 / 48 / 22 | Symbol / SecurityID / SecurityIDSource | The instrument; SecurityID where the instrument has one. |
| 54 | Side | The requester's side; absent for a two-way request. A dealer quotes the other side: an offer to a buyer, a bid to a seller. |
| 38 | OrderQty | The quantity; absent where the RFQ hides the size from dealers (`show-size-to-dealers` false for its instrument, group or venue, resolved when it opens) [RQ-12, T-0312]. |
| 537 | QuoteType | What the requester asked for: 1 or 0 (T-0342). |
| 126 | ExpireTime | When quoting closes. |
| 453 | NoPartyIDs | Inside the NoRelatedSym entry. The requester under `FULL_DISCLOSURE`: PartyID its firm id (the CompID of a session with no firm), PartyIDSource `D`, PartyRole 13 (Order Origination Firm). Absent under `POST_TRADE` and `ANONYMOUS` ("Who is named", T-0313). |
| 60 | TransactTime | When the venue sent it. |

**3. Quote** (dealer → venue: Quote 35=S) [RQ-2, RQ-3]

| Tag | Field | Req | Use |
|-----|-------|-----|-----|
| 131 | QuoteReqID | Y | The venue's RFQ id from the invitation. |
| 117 | QuoteID | Y | The dealer's id; a new one for each revision. |
| 55 / 48 / 22 | Symbol / SecurityID / SecurityIDSource | Y | As in the invitation. |
| 537 | QuoteType | N | 1 Tradeable or 0 Indicative; absent: `market.rfq.quote-type.default-value`. An indicative quote on a request for tradeable quotes is refused (297=5). 3 (Counter) only on a re-quote answering a counter on the dealer's quote, taken as tradeable; otherwise refused (297=5, T-0357). |
| 693 | QuoteRespID | N | On a re-quote answering a counter, the venue's QuoteRespID of the counter passed on; taken and not checked (T-0357, 8. Counter). |
| 132 / 133 | BidPx / OfferPx | C | The side the requester can trade on is required: OfferPx for a buyer, BidPx for a seller, both for a two-way request. A quote without it is refused; a price of 0 is refused. |
| 134 / 135 | BidSize / OfferSize | N | Each side's size: BidSize the bid's, OfferSize the offer's, else OrderQty (38) for both; a side's own size wins over OrderQty (T-0358). Absent (with OrderQty absent too): the requested quantity, under every `quantity-matching` (T-0312: such a quote was refused until then). Each side the requester may take (a buy's offer, a sell's bid, both on a two-way request) is checked on its own size (T-0358): under `EXACT` it must be the requested size ("Quoted quantity must match requested quantity"); under `DEALER_QUANTITY` and `MINIMUM` a size stated may be less than asked, down to the instrument's minimum (`min-quote-size`; with the size shown, the smaller of the minimum and the requested size), and one below it is refused, 297=5, "Quoted OfferSize *n* is below the minimum, *f*" (BidSize, or OrderQty where the side's size is OrderQty). A side stating no size is for the requested size and is always taken. A size of 0 or less sent in OrderQty or on a side the requester may take is refused, "Quoted quantity must be above 0" (until T-0358 a 0 was taken as no size). Where the RFQ hides the size under `EXACT`, none may be stated: a quote stating a size is refused (297=5, "The size is not shown on this RFQ: quote without BidSize, OfferSize or OrderQty"). A dealer's own minimum, MinBidSize (647) or MinOfferSize (648), is not read. |
| 62 | ValidUntilTime | N | The quote's own expiry [RQ-3]. Under the instrument's quote life `PAST_CLOSE` (`market.rfq.quote-life`, the default, T-0361) it may be after quoting closes: the quote stays good until then, or until the RFQ ends. Under `END_AT_CLOSE` it must be no later than the RFQ's ExpireTime while quoting is open (297=5, "ValidUntilTime (62) is after the RFQ's ExpireTime"). Already past: refused. |
| 60 | TransactTime | N | The dealer's time. |

- **A revision** is a new Quote with the same QuoteReqID and a new QuoteID; it replaces the dealer's live quote on that RFQ, where `market.rfq.allow-dealer-quote-update` allows it.
- **The venue acknowledges** with QuoteStatusReport (35=AI): QuoteReqID (venue's), QuoteID (dealer's), QuoteStatus 0 (Accepted), or 5 (Rejected) with the reason in Text. A refused Quote that carried no QuoteID is answered with the RFQ's id as QuoteID, or `R0` when the QuoteReqID names no RFQ.
- **Withdrawing** (dealer → venue: QuoteCancel 35=Z): QuoteReqID, QuoteID, QuoteCancelType (298) 1 (Cancel for Symbol) withdraws that quote; QuoteCancelType 4 (Cancel All) withdraws all the dealer's live quotes; QuoteID, required by FIX 4.4, is then ignored. The venue answers with QuoteStatusReport, QuoteStatus 1 (Canceled for Symbol) or 4 (Canceled All), or 9 (Quote Not Found).
- **Declining** (dealer → venue: QuoteRequestReject 35=AG): QuoteReqID (venue's), QuoteRequestRejectReason 10 (Pass), and the instrument in NoRelatedSym (required by FIX 4.4). The dealer takes no further part in that RFQ [RQ-3].

**4. Presentation** (venue → requester: Quote 35=S) [RQ-2]

| Tag | Field | Use |
|-----|-------|-----|
| 131 | QuoteReqID | The requester's id. |
| 117 | QuoteID | The venue's QuoteID for this revision. |
| 55 / 48 / 22 | Symbol / SecurityID / SecurityIDSource | The instrument. |
| 537 | QuoteType | As the dealer sent it (3 on a re-quote answering a counter, T-0357). |
| 693 | QuoteRespID | On a re-quote answering the requester's counter, the counter's QuoteRespID; else absent (T-0357). |
| 132 / 133 / 134 / 135 | BidPx / OfferPx / BidSize / OfferSize | As the dealer sent them, each side's size its own: BidSize the bid's (BidSize, else OrderQty), OfferSize the offer's (OfferSize, else OrderQty); a size it did not state is left out (T-0312; one size was written at both sides until T-0358). |
| 62 | ValidUntilTime | The quote's own expiry, where it has one (the venue never writes the RFQ's close here). |
| 453 | NoPartyIDs | The dealer under `FULL_DISCLOSURE`: PartyID its firm id (the CompID of a session with no firm), PartyIDSource `D`, PartyRole 35 (Liquidity Provider), the role a request names a dealer by. Absent under `POST_TRADE` and `ANONYMOUS` ("Who is named", T-0313). |
| 60 | TransactTime | When the venue received the dealer's quote. |

- **When.** With `quote-presentation: LIVE` (the default) each quote is sent as it arrives and can be accepted at once. With `SEALED` all live quotes are sent together when quoting closes, and none can be accepted before. Set per instrument, group or venue (`market.rfq.quote-presentation`) [RQ-3].
- **A quote that stops being live** is reported to the requester with QuoteStatusReport (35=AI): QuoteReqID (requester's), QuoteID (venue's), QuoteStatus 6 (Removed from Market) when the dealer revised or withdrew it, or 7 (Expired) when its ValidUntilTime passed, while quoting is open or after it closes (T-0361, quote life `PAST_CLOSE`); the dealer is told 7 too. A requester that was not shown the quote (`SEALED`, before the close) is not told. Once quoting has closed, the RFQ ends ("All quotes expired", 297=7) when no tradeable quote is left.

**5. Acceptance** (requester → venue: QuoteResponse 35=AJ) [RQ-1, RQ-2]

| Tag | Field | Req | Use |
|-----|-------|-----|-----|
| 693 | QuoteRespID | Y | The requester's id; echoed on its ExecutionReport. |
| 117 | QuoteID | Y | The venue's QuoteID of a live, tradeable quote. It names the RFQ too: the one the quote is on, which must be the session's own. |
| 694 | QuoteRespType | Y | 1 (Hit/Lift). |
| 54 | Side | C | Required for a two-way request: 1 (Buy) lifts the offer, 2 (Sell) hits the bid; without it BusinessMessageReject 380=5, another value 380=0. On a one-way request optional, and if sent the request's side, else 380=0 ("Side (54) must be 1 (Buy) on this request") [RQ-12, T-0312]. |
| 38 | OrderQty | N | The size to trade (T-0358): at most the quote's tradeable size on the side taken (the requested quantity under `market.rfq.quantity-matching: EXACT`, the side's size under `DEALER_QUANTITY`, the smaller of the two under `MINIMUM`), and at least the smaller of the instrument's minimum (`min-quote-size`) and that size, under every policy. Absent: the tradeable size. Above it refused, "OrderQty (38) is above the quote's size, *t*"; below the floor, "OrderQty (38) is below the minimum, *f*" (ExecutionReport 150=8; the quote stays live). 0 or less: BusinessMessageReject 380=0, "OrderQty (38) must be above 0", the QuoteRespID not used up. (It was not read until T-0358.) An acceptance by NewOrderSingle (RQ-15, #315, not built) will take the same bounds. |
| 55 / 48 / 22 | Symbol / SecurityID / SecurityIDSource | N | If present, must be the RFQ's. |
| 60 | TransactTime | N | The requester's time. |

FIX 4.4's QuoteResponse has no QuoteReqID (131), so none is needed. The venue still reads one where
a client sends it (the venue's dictionary keeps 131 on QuoteResponse, optional, for such clients):
it must then name the session's RFQ that the quote is on. A QuoteResponse naming neither is refused
(BusinessMessageReject 380 = 5) (T-0351).

The venue executes at the quote's price on the requester's side [RQ-2]: its offer for a buy, its
bid for a sell, on a two-way request by the Side the acceptance named (T-0312). A refused
acceptance's ExecutionReport (150=8) carries the Side the acceptance named, else the request's
(it carried 7, Undisclosed, on a two-way request before T-0312). The same acceptance can
be sent as **NewOrderSingle (35=D)** with OrdType (40) `D` (Previously Quoted), QuoteID (117) the
venue's QuoteID, Side, OrderQty, Price (44) equal to the quote's price, ClOrdID (11) [RQ-15].
Whichever of an acceptance and a withdrawal or expiry reaches the venue first decides [RQ-15].

**6. Fills** (venue → requester and dealer: ExecutionReport 35=8) [RQ-2]

| Tag | Field | Requester's report | Dealer's report |
|-----|-------|--------------------|-----------------|
| 37 | OrderID | The venue's id for the requester's side of the trade | The venue's id for the dealer's side |
| 11 | ClOrdID | The QuoteRespID (or the NewOrderSingle's ClOrdID): of its hit, or of its counter the dealer accepted (T-0357); under AUTO_BEST, where the requester sends none, its QuoteReqID | The dealer's QuoteID |
| 693 | QuoteRespID | The requester's QuoteRespID, as ClOrdID | The QuoteRespID of the dealer's accept of a counter (T-0357); else absent |
| 17 | ExecID | Per report, from its journal position (ADR 048) | Per report |
| 527 | SecondaryExecID | The trade's id, the same on both reports (T-0306; FIX 4.4's ExecutionReport has no TradeReportID) | The same |
| 150 / 39 | ExecType / OrdStatus | F (Trade) / 2 (Filled) | F / 2 |
| 40 | OrdType | `D` (Previously Quoted) | `D` |
| 55 / 48 / 22 | Instrument | The RFQ's | The RFQ's |
| 54 | Side | The side the requester took: a one-way request's own, a two-way request's as its acceptance named (T-0312; it was Sell on every two-way trade) | The opposite |
| 38 / 32 / 31 | OrderQty / LastQty / LastPx | The traded quantity, the size accepted (T-0358), and price (see "One trade per RFQ") | The same |
| 14 / 151 / 6 | CumQty / LeavesQty / AvgPx | The quantity, 0, the price | The same |
| 60 / 75 | TransactTime / TradeDate | The time the trade executed: the venue time logged with the RFQ command that executed it, the same on both reports, on a resend and on a report held for an offline session (T-0307). The trading date of that time (T-0291). A trade journaled before T-0307 has no time; its report takes the clock when it is built | The same |
| 1 | Account | The account named by Account (1) on the requester's QuoteRequest (inside NoRelatedSym) (T-0307). Absent when it named none, or one the venue does not know | The account named by Account (1) on the dealer's Quote; likewise |
| 453 | NoPartyIDs | The dealer, PartyRole 35 (Liquidity Provider), under `FULL_DISCLOSURE` and `POST_TRADE` (T-0313) | The requester, PartyRole 17 (Contra Firm), under `FULL_DISCLOSURE` and `POST_TRADE` |

RFQ trades also go to drop copy (TradeCaptureReport 35=AE, TrdType 0, TrdSubType the RFQ value,
TrdMatchID and SecondaryExecID the trade id; see "TradeCaptureReport" below), the trade print
(marked, see "Market Data Message Layouts"), the last price, daily volume and positions, audit,
settlement and the event feed (T-0307, ADR 049) [RQ-7].

**One trade per RFQ.** The first acceptance the venue takes ends the RFQ, and the accepted quote
is used whole: nothing of it stays live, and any later acceptance, of that quote or another, is
refused as no longer live. The traded quantity is the acceptance's OrderQty (T-0358), else the quote's
tradeable size on the side taken, which follows `market.rfq.quantity-matching` (Feature 011 Rule TE-4):
the requested quantity (`EXACT`, the default), the side's size (`DEALER_QUANTITY`), or the smaller of
the two (`MINIMUM`). Each report's OrderQty is that traded quantity, so CumQty equals it and LeavesQty
is 0; the trade print, drop copy, positions, settlement and the event feed carry it. A requester that
traded part and wants the rest sends a new request. Several quotes
filling one request (crypto block RFQ) is RQ-28, Phase 6.

**7. The end of an RFQ** [RQ-3, RQ-14]

An RFQ ends when it trades, when quoting closes (and, with `SEALED`, the selection timeout
passes) with no trade, when every invited dealer has passed or withdrawn, when the requester
passes, or when the venue ends it (the requester disconnects, the instrument leaves continuous
trading; see 10). Each party is told once:

| Outcome | Requester | Each dealer with a live quote | Each invited dealer without one |
|---------|-----------|-------------------------------|---------------------------------|
| Traded | ExecutionReport | the winner: ExecutionReport; the others: see "What losing dealers learn" | QuoteStatusReport, QuoteStatus 6 (Removed from Market), Text "Done away", unless the feedback level is `NONE` |
| Expired (no trade in time) | QuoteStatusReport, QuoteStatus 7 (Expired) | QuoteResponse, QuoteRespType 3 (Expired) | QuoteStatusReport, QuoteStatus 7 |
| Requester passed | QuoteStatusReport, QuoteStatus 4 (Canceled All) | QuoteResponse, QuoteRespType 6 (Pass) | QuoteStatusReport, QuoteStatus 4 |
| Every dealer passed or withdrew | QuoteStatusReport, QuoteStatus 7, Text "No quotes" | — | — |
| Ended by the venue | QuoteStatusReport, QuoteStatus 6 (Removed from Market), Text the reason | QuoteResponse, QuoteRespType 6, Text the reason | QuoteStatusReport, QuoteStatus 6, Text the reason |

A QuoteResponse names a quote, not an RFQ: FIX 4.4's has no QuoteReqID. So it goes only to a dealer
with a quote, naming it by the dealer's own QuoteID. A dealer that never quoted is told by
QuoteStatusReport, QuoteReqID and QuoteID both the venue's RFQ id, with the status the requester is
told (T-0351).

**Which the requester was told about.** Every QuoteStatusReport carries a QuoteID (117), as
FIX 4.4 requires. To the requester, one whose QuoteID is a venue QuoteID (`Q` and digits) is about
that one quote: 6 (Removed from Market) when the dealer revised or withdrew it, 7 (Expired) when
its ValidUntilTime passed. One whose QuoteID is the RFQ's id (`R` and digits) is about the whole
RFQ: 0 (open), 4, 6 or 7 as in the table above, or 5 (Rejected) for a Counter or Pass that
reached it after it ended (see "Refusals"). To a dealer, the QuoteID is its own for a report
about its quote, and the RFQ's id for one about the RFQ.

A QuoteResponse to a dealer carries QuoteRespID (the venue's), QuoteID (the dealer's),
QuoteRespType, the instrument, and Text: "Done away" (5), "Cover" (4), or the reason the RFQ
ended (3, 6). A counter (2) carries its price as Price (44), Side (54), OrderQty (38) (its size; none
where the RFQ hides the size and the counter is for the whole quote, T-0312, T-0358) and Text "Counter", and no BidPx or OfferPx (T-0312; T-0357 sent both on a
two-way request); a cover or done-away notice carries Price (44), the traded price, under `BEST`
only, with Side (54) the side the requester traded (T-0312), and never BidPx or OfferPx. It carries no
QuoteReqID: the dealer's QuoteID names the quote, and so the RFQ (T-0351).

**What losing dealers learn** (`market.rfq.dealer-feedback`, per instrument, group or venue,
resolved when the RFQ opens and kept for its life; replaces `done-away-notification`, which start-up
refuses) [RQ-14, T-0314]:

| Level | The cover dealer | Every other losing dealer with a live quote | A losing dealer with no live quote |
|-------|------------------|---------------------------------------------|------------------------------------|
| `NONE` | QuoteStatusReport, QuoteStatus 6 (Removed from Market), no Text | the same | nothing |
| `TRADED_AWAY` (default) | QuoteResponse, QuoteRespType 5 (Done Away) | the same | QuoteStatusReport 6, Text "Done away" |
| `COVER` | QuoteResponse, QuoteRespType 4 (Cover) | QuoteResponse 5 | QuoteStatusReport 6, Text "Done away" |
| `BEST` | QuoteResponse 4, Price (44) the traded price, Side (54) the side the requester traded | QuoteResponse 5, Price (44) and Side (54) likewise | QuoteStatusReport 6, Text "Done away" |

- **The cover dealer** is the dealer of the best-execution record's cover quote (Feature 011 Rule
  BX-3): of the firm quotes standing at the trade (live, ValidUntilTime after the trade) other than
  the executed one, the best price on the side the requester traded (offers for a buy, bids for a
  sell; on a two-way request the side it chose, T-0312), ties to the quote received first. With no such quote there is no cover,
  and under `COVER` and `BEST` every losing dealer with a live quote is told 5. When the requester
  takes a quote that is not the best, the best is the cover.
- **The traded price** is the price on both fills.
- **No level names the winner**, its firm or, under `COVER`, its price. A dealer that passed,
  withdrew or let its quote expire has had its answer and is told nothing more.
- **A list** (T-0355): each line keeps its own instrument's level, so lines may differ.

The cover is recorded whatever the level (RQ-9), and the dealer told "Cover" is the record's.

**The requester passes** (requester → venue: QuoteResponse 35=AJ): QuoteRespID, QuoteID (the
venue's QuoteID of a quote of the RFQ it was shown), QuoteRespType 6 (Pass). It ends the RFQ.
FIX 4.4's QuoteResponse is a response to a quote: a requester that has been shown no quote has
nothing to pass on, and its request ends when quoting closes. (A client that still sends the
RFQ's QuoteReqID may pass by it without a QuoteID; see 5.) A requester's QuoteCancel is refused: the
QuoteCancel belongs to the quote's originator (ADR 047).

**8. Counter** [RQ-18, T-0357]

A requester shown a quote may counter it: propose its own price to that dealer, who accepts (the trade
is done at the counter's price), re-quotes, or declines (its quote stands). Only where
`market.rfq.allow-negotiation` is on (off by default; a counter is otherwise refused, BusinessMessageReject
380 = 0, "Negotiation is not enabled for this venue"). One counter may be outstanding on an RFQ at a time,
and a dealer is countered at most once per RFQ: a re-quote cannot be countered again. A counter is taken
once quoting has closed, or under `LIVE` presentation while it is open, on a quote shown, as a hit is
(Feature 011 design "Counters").

*The counter* (requester → venue: QuoteResponse 35=AJ):

| Tag | Field | Req | Use |
|-----|-------|-----|-----|
| 693 | QuoteRespID | Y | The requester's id, unique as on a hit. The fill, if the dealer accepts, echoes it as ClOrdID and QuoteRespID; a re-quote shown carries it in QuoteRespID; every QuoteStatusReport about the counter carries it |
| 117 | QuoteID | Y | The venue's QuoteID of a quote the requester was shown |
| 694 | QuoteRespType | Y | 2 (Counter) |
| 44 | Price | C | The counter's price: what the requester would pay on a buy, receive on a sell (on a two-way request, on the side Side names) |
| 132 / 133 | BidPx / OfferPx | C | Instead of Price, the side's own: OfferPx on a buy, BidPx on a sell; with Price, they must agree. The other side's field, if sent, is ignored (T-0312; T-0357 passed a two-way counter's OfferPx on) |
| 54 | Side | C | The side the counter trades. Required on a two-way request, 1 (Buy) or 2 (Sell): without it BusinessMessageReject 380=5, another value 380=0 (T-0312). On a one-way request optional, and if sent the request's side |
| 38 | OrderQty | N | The size the counter trades, bounded as an acceptance's (5. Acceptance; refused by QuoteStatusReport 5 with the counter's QuoteRespID, "OrderQty (38) is above the quote's size, *t*" or "OrderQty (38) is below the minimum, *f*"; 0 or less by BusinessMessageReject 380=0). Absent: the quote's tradeable size (T-0358; until then it had to be that size) |
| 55 / 48, 22 | Instrument | Y | As FIX 4.4 requires |

*The counter passed on* (venue → the countered dealer only: QuoteResponse 35=AJ): QuoteRespID (the
venue's), QuoteID (the dealer's own), QuoteRespType 2, the instrument, Price (44) the counter's price,
Side (54) the side the requester trades, OrderQty (38) the counter's size (where the RFQ hides the size,
none for a counter of the whole tradeable size, and the counter's size for one of less: the dealer must
know what it is asked to trade, T-0358), Text "Counter"; no BidPx or OfferPx (T-0312). It names no one.
The dealer's accept trades the counter's size; its own OrderQty is not read. A QuoteStatusRequest answer
about the countered quote restates the counter's price and side, not its size.

*The dealer's answer* (dealer → venue), within the reply window (`market.rfq.negotiation-timeout-seconds`,
else the selection timeout; none when both are 0):

| Answer | Message | Effect |
|--------|---------|--------|
| Accept | QuoteResponse (35=AJ), QuoteRespType 1 (Hit/Lift), QuoteID its own, QuoteRespID its own; Price (44) optional and, if sent, the counter's | The trade at the counter's price, as any RFQ trade: both fills (the dealer's ClOrdID its QuoteID, QuoteRespID its accept's), the other dealers told by the dealer-feedback level ("What losing dealers learn"), the trade print |
| Re-quote | Quote (35=S), QuoteReqID the venue's, a new QuoteID, QuoteType 1 (Tradeable) or 3 (Counter), QuoteRespID (693) optional and not checked | Its new quote replaces the countered one, whatever `allow-dealer-quote-update` says. The requester is told QuoteStatusReport 297 = 6 on the old one, "Quote revised by the dealer", and shown the new one (35=S, QuoteRespID its counter's, QuoteType as sent), which it may accept or pass on as any quote |
| Decline | QuoteResponse, QuoteRespType 6 (Pass), QuoteID its own | The counter ends and the quote stands: the requester is told QuoteStatusReport, QuoteID the venue's QuoteID of the countered quote, 297 = 0, Text "Counter declined: the quote stands", QuoteRespID its counter's |
| Withdraw | QuoteCancel (35=Z) | The quote is withdrawn, and the counter with it; the requester is told 297 = 6 as for any withdrawal |
| No answer | — | When the reply window passes the counter ends and the quote stands: the requester and the dealer are each told QuoteStatusReport 297 = 0, Text "Counter expired: the quote stands" (the dealer about its own QuoteID) |

A dealer's answer may carry QuoteReqID (131); if it does, it must be the venue's QuoteReqID of the RFQ.
A QuoteID naming both a quote the session was shown on its own RFQ and one of its own quotes is refused
unless a QuoteReqID settles it (BusinessMessageReject 380 = 0). QuoteType 3 is taken only on a quote
answering a counter; a re-quote may not be indicative.

While a counter is outstanding: the other dealers' quotes stay acceptable, and the requester may hit any
of them (the countered dealer is then a losing dealer); a hit on the countered quote is refused
(ExecutionReport 150 = 8, "The quote is countered: await the dealer's answer"); the requester may pass;
quotes from the other dealers are taken only while quoting is open; the selection timer is suspended and
runs its full length again when the counter ends. A QuoteStatusRequest answer about the countered quote
carries Text "Counter outstanding" and, to the dealer, the counter's price in Price (44).

**9. Status** (requester or dealer → venue: QuoteStatusRequest 35=a) [RQ-3]

A session asks where its own RFQs and quotes stand, typically after a reconnect (T-0363). The answer
is only ever about the session's own: the RFQs it requested, the RFQs it was invited to as a dealer,
and their quotes. FIX 4.4's QuoteStatusRequest has no QuoteReqID, so each way of asking is by its
QuoteID and Instrument:

| Tag | Field | Req | Use |
|-----|-------|-----|-----|
| 649 | QuoteStatusReqID | Y | Echoed on every report of the answer |
| 117 | QuoteID | N | Narrows the answer. An RFQ's id (`R` and digits, the QuoteID of every report about a whole RFQ): that RFQ. The venue's QuoteID of a quote the requester was shown (`Q` and digits), or the dealer's own QuoteID: that quote. Absent: everything. |
| 55 / 48, 22 | Instrument | Y | Narrows the answer to the instrument. Symbol `[N/A]` (with no SecurityID) is every instrument: FIX 4.4 requires the Instrument, so a client asking about all of them sends `[N/A]`. The venue also takes a request without the Instrument, as every instrument. |
| 453 | NoPartyIDs | N | Taken; does not narrow the answer, which is the session's own |
| 1, 660, 581 | Account, AcctIDSource, AccountType | N | Taken; do not narrow the answer |
| 336, 625 | TradingSessionID, TradingSessionSubID | N | Taken; do not narrow the answer |
| 263 | SubscriptionRequestType | N | Absent or `0` (Snapshot): the answer. `1` (Snapshot + Updates): the answer, the same as `0`; every later change is sent to the session anyway, as the flow above gives it. `2` (Disable): refused, there is no subscription to end. |

The answer is one QuoteStatusReport (35=AI) per matching item, each echoing the QuoteStatusReqID:

| Item | QuoteReqID (131) | QuoteID (117) | QuoteStatus (297) | Other fields |
|------|------------------|---------------|-------------------|--------------|
| An open RFQ the session requested | its own | the RFQ's id | 0 | ExpireTime (126): when quoting closes, while it is open |
| A live quote it was shown on one | its own | the venue's QuoteID | 0 | BidPx/BidSize, OfferPx/OfferSize (a size only as the dealer stated it, T-0312); under `FULL_DISCLOSURE` the dealer in Parties (453), PartyRole 35 (T-0313); Text "Counter outstanding" while its counter on the quote is (T-0357) |
| An open RFQ it was invited to as a dealer | the RFQ's id | the RFQ's id | 0, or 11 (Pass) if it passed | ExpireTime while quoting is open; under `FULL_DISCLOSURE` the requester in Parties (453), PartyRole 13 (T-0313) |
| Its live quote on one | the RFQ's id | its own QuoteID | 0 | BidPx/BidSize, OfferPx/OfferSize (a size only as it stated it, never the size the venue takes the quote for, T-0312); while a counter on it is outstanding, Text "Counter outstanding" and the counter's price in Price (44) (T-0357), with the side the counter trades in Side (54) (T-0312) |
| An RFQ it requested that its disconnect ended (Rule DC-1) | its own | the RFQ's id | 6 (Removed from Market) | Text "Requester disconnected" |
| A quote of its that its disconnect withdrew (`rfq-cancel-on-disconnect` on, Rule DC-2) | the RFQ's id | its own QuoteID | 6 (Removed from Market) | Text "Quote withdrawn: the dealer disconnected", the quote's prices |

What a disconnect ended is reported on every later logon of the same CompID, for as long as the
venue remembers the RFQ (its latest 100 000 RFQs, ADR 044): the requester's own QuoteReqID and the
dealer's own QuoteID are those it sent on the earlier logon. An RFQ or quote that ended in another
way (traded, expired, passed, withdrawn by the dealer) is not reported: the session was told when
it ended, or, for a fill while it was away, is sent the ExecutionReport at its logon.

When nothing matches, the answer is one report with QuoteStatus 9 (Quote Not Found), Text "No RFQ or
quote of this session's found": its QuoteID is the one the request named, else `R0`; its Symbol the
one the request named, else `[N/A]` (T-0351). A QuoteID the venue does not know at all, and an
unknown instrument, are answered the same way, with the reason in Text. FIX 4.4 has no count or
last-report flag on QuoteStatusReport, so the answer carries none.

**Who is named** (T-0313) [RQ-13]

Each RFQ is under one disclosure model, its instrument's `anonymization.strategy` (resolved from the
instrument, its group, then the venue when the RFQ opens, and kept for its life):

| Model | While quoting | On the fill |
|-------|---------------|-------------|
| `FULL_DISCLOSURE` | Each side is named to the other | Each side is named to the other |
| `POST_TRADE` | Neither side is named | Each side is named to the other |
| `ANONYMOUS` (the default) | Neither side is named | Neither side is named |

A side is named in Parties (453), one entry: PartyID (448) its firm id (`market.firms[*].id`, the id
a request names a dealer by), or the CompID of a session with no firm; PartyIDSource (447) `D`.

| Message | To | Where, PartyRole (452) | `FULL_DISCLOSURE` | `POST_TRADE` | `ANONYMOUS` |
|---------|----|------------------------|:-:|:-:|:-:|
| QuoteRequest (35=R), the invitation | dealer | each NoRelatedSym entry, 13 (Order Origination Firm) | the requester | no one | no one |
| QuoteStatusReport (35=AI) answering a QuoteStatusRequest about an open RFQ it was invited to | dealer | body, 13 | the requester | no one | no one |
| Quote (35=S), a quote shown | requester | body, 35 (Liquidity Provider) | the dealer | no one | no one |
| QuoteStatusReport (35=AI) answering a QuoteStatusRequest, naming a quote | requester | body, 35 | the dealer | no one | no one |
| ExecutionReport (35=8), the fill | requester | body, 35 | the dealer | the dealer | no one |
| ExecutionReport (35=8), the fill | dealer | body, 17 (Contra Firm) | the requester | the requester | no one |
| TradeCaptureReport (35=AE), drop copy | each firm's drop-copy sessions | the other side's Account (1) and ClOrdID (11) | sent | sent | left out |

No other RFQ message names anyone under any model: acknowledgements, a quote's status, refusals,
the notices to dealers (a counter, done away, expired) and a dealer's answers about its own quote.
Losing dealers are not told the winner [RQ-14]. A fill held for an offline session, resent, or read
back after a restart names what it named when it was made. Under `ANONYMOUS` a request must reach
`anonymization.min-dealers` dealer firms, counted as the instrument's minimum counts them ("Who is
invited"), else it is refused (658 = 8, "Too few dealers for an anonymous request: *k* can be asked,
at least *m* are needed"). A list has one model: one whose lines' instruments resolve to different
models is refused as a whole (658 = 99, "Line *k*: lines *j* and *k* have different disclosure
models", numbered as sent), since a line naming the requester would name it on every line.

**10. Disconnects, the close and restarts** [RQ-3]

- **The requester disconnects:** its open RFQs end, "Ended by the venue", Text "Requester
  disconnected".
- **A dealer disconnects:** with the session's `rfq-cancel-on-disconnect` (default true, Feature
  011 Rule DC-2) its live quotes are withdrawn, and the requester is told for each
  (QuoteStatusReport, QuoteID, QuoteStatus 6). With it off, the quotes stay live until their
  ValidUntilTime or the RFQ's end; on its next logon the dealer names them by their QuoteIDs (to
  withdraw them, ask their status, or be told their outcome), and may not use those QuoteIDs again
  (T-0353).
- **Only logged-on dealers are invited.** An invitation is sent to the dealers whose sessions are
  logged on when the RFQ opens; a dealer that logs on later is not invited to RFQs already open,
  and invitations are not kept for it. Nor are other RFQ notices for a dealer or requester that
  is away, with one exception: an RFQ ExecutionReport is kept for a logged-off participant and
  sent at its logon, as order reports are (T-0237). A reconnecting session learns where its RFQs
  and quotes stand with QuoteStatusRequest (see 9): what is still open, and what its disconnect
  ended (T-0363).
- **Resends.** Within a FIX session the RFQ messages are application messages like any other: a
  ResendRequest is answered with them too, PossDupFlag (43) Y. A client recognises one it has
  already seen by its ids (ExecID for a fill).
- **The close, a break, a halt** (RFQs follow the order book). A QuoteRequest is taken only
  while its instrument is in continuous trading; otherwise it is refused (QuoteRequestReject,
  658 = 2, Exchange Closed). When the instrument leaves continuous trading (its close, a
  `PRE_OPEN` or `CLOSED` break, a halt, a suspension), every open RFQ on it ends at once, "Ended by
  the venue", Text "Instrument closed" or "Instrument halted". So no RFQ or quote outlives its
  trading session: the end of day has nothing of RFQ's to do, and in the Treasury week (T-0291)
  RFQs run from each 18:30 open to the 17:30 close, none in the break.
- **A venue restart** (T-0306, ADR 048). With persistence (Topology B/C), an RFQ open at the restart
  ends, Text "Venue restarted" (`market.rfq.restart.open-rfqs` END, the default): the requester is sent QuoteStatusReport, QuoteStatus
  6, its own QuoteReqID, QuoteID the RFQ's id; every dealer it invited is sent QuoteStatusReport about
  the RFQ (QuoteReqID and QuoteID the RFQ's id, QuoteStatus 6), whether or not it had a quote. These,
  and every RFQ message the venue had decided but not sent before the restart, go to the
  participant's session held offline, so it receives them by its resend at logon (PossDupFlag Y),
  before anything new; this is the one exception, with ExecutionReports, to the rule above. A
  QuoteStatusRequest after the restart reports them (297=6, "Venue restarted"), and what earlier
  disconnects ended, while the venue remembers the RFQ. A trade done before the restart stands; its
  reports keep their ExecIDs and trade id. Ids continue: the next RFQ's id is above every
  earlier one. Topology A keeps nothing across a restart.
- **RFQ on its cluster** (T-0614, ADR 066: Topologies B and C, with persistence, and every orchestrated
  deployment). A restart of RFQ's cluster, or the loss of its leader, ends no RFQ: the RFQs open go on with
  their timers, and the participants' sessions (the gateways') stay logged on. **A gateway's restart** is what
  ends its participants' RFQs under `END`: by the disconnect rules (Rule DC-1, DC-2), Text "Requester
  disconnected" to the requester (QuoteStatusReport 297=6) and to every dealer it invited (QuoteResponse 694=6),
  and "Quote withdrawn: the dealer disconnected" for its dealers' quotes, sent at logon as above; in the
  one-gateway Topologies B and C that is every RFQ, as "Venue restarted" was. Under `REBUILD` (one gateway only)
  they go on. Every consumer of RFQ's trades reads RFQ's output (T-0617, ADR 067). ExecIDs and trade ids come from RFQ's output record (`<incarnation hex>…`, as a matching shard's),
  and do not repeat after its directories are moved away; an RFQ trade's market-data print still carries the bare
  trade number (the plugin API's `TradePrintEvent.tradeIncarnation` is 0 for an RFQ trade; #628). A gateway sends
  RFQ messages only to the sessions reference data assigns to it.
  Under `REBUILD` (T-0310, ADR 065) nothing is ended at the restart: each RFQ open goes on, under its
  own ids, and its participants log on again to find it in progress. A deadline that passed while the
  venue was down (the window, a quote's ValidUntilTime, the selection timeout) is applied at once, so
  an RFQ can end before its participants are back; they are told by resend at logon. A dealer's
  quotes are not withdrawn by the restart, nor a requester's RFQs ended (Rule DC-1 applies to a
  participant's disconnect, not the venue's). RFQ directories written by another release are refused
  at start: the operator moves them away, and ids then start again.

##### Lists (T-0355, RQ-21)

A QuoteRequest whose NoRelatedSym (146) has two or more entries is an **RFQ list**. Each entry is a
**line**: an RFQ of its own, with its own id (`R` and digits), quoted, accepted, passed on and
expired as a single request is, so one list may trade with several dealers. The list has an id of
its own, `L` and digits, from the counter of RFQ ids. Settings choose how dealers are invited and
whether an invalid line refuses the list, so that the venue can behave as the D2C platforms and
dealer-side RFQ hubs do (Feature 011 design, "Lists").

**The request** (requester → venue: QuoteRequest 35=R)

| Tag | Field | Req | Use |
|-----|-------|-----|-----|
| 131 | QuoteReqID | Y | The requester's id for the list; unique as a single request's. |
| 146 | NoRelatedSym | Y | The lines, 2 to `market.rfq.list.max-lines` (default 50, at most 300). |
| → 55 / 48 / 22 | Symbol / SecurityID / SecurityIDSource | Y | The line's instrument. Symbol (55) begins each entry, as FIX's delimiter of the group; SecurityID may be sent with it. A list whose entries do not begin with Symbol may be refused (99), or misread: the venue tells entries apart by their first field. An instrument may be on one line only. |
| → 54 | Side | N | The line's side, as in 1. |
| → 38 | OrderQty | Y | The line's quantity. |
| → 537 | QuoteType | N | As in 1, for the line. |
| → 126 | ExpireTime | N | When the line's quoting closes, as in 1, within the minimum and the maximum (T-0361). Absent: `market.rfq.list.quote-window-seconds` after the request where that is set (start-up refuses one below `min-timer-seconds`), else the instrument's window. |
| → 1 | Account | N | The line's account, as in 1. |
| → 453 | NoPartyIDs | N | Named dealers, as in 1: PartyID (448) the dealer's firm id, PartyIDSource (447) `D`, PartyRole (452) 35. Every line names the same firms (in any order, a firm named twice counting once) or none; see "Named dealers on a list". |
| → 60 | TransactTime | N | The requester's time. |
| 58 | Text | N | Free text, not passed on. |

**The answers.** Each line is answered on its own, and the client tells them apart by their
instruments:
- a line taken: QuoteStatusReport (35=AI), QuoteReqID the requester's, QuoteID (117) the line's id,
  QuoteStatus (297) 0, ExpireTime (126), and the line's instrument;
- a line refused: QuoteRequestReject (35=AG), QuoteReqID the requester's,
  QuoteRequestRejectReason (658) and Text (58) as for a single request (see "Refusals"), and
  NoRelatedSym 1 with the line's instrument.

One message gets one consistent answer. The venue makes every check before it answers: a
request-level refusal (below), the throttle (Feature 027, which counts a list as one message) and a
full engine queue (BusinessMessageReject, "venue busy") each answer the request alone. Otherwise the
session layer's line refusals and the engine's answers are sent from different threads and may
interleave: a client tells the lines apart by their instruments, not by the order of the answers.
Under `market.rfq.list.reject-mode: INVALID_LINES` (the default) a refused line refuses only
itself, and a list whose every line is refused gets one QuoteRequestReject a line. **The whole list
is refused** with one QuoteRequestReject, NoRelatedSym every line as sent (Symbol `[N/A]` for a line
naming none), when:

| Case | 658 | Text |
|------|-----|------|
| The session's role may not request | 6 | "Session may not request quotes (its RFQ role is DEALER)" |
| A duplicate QuoteReqID | 99 | "Duplicate QuoteReqID: …" |
| More lines than `max-lines` | 3 | "List of *n* lines: the most is *m*" |
| An instrument on two lines | 99 | "Instrument *s* is on lines *j* and *k*" |
| NoRelatedSym (146) not the number of entries read | 99 | "NoRelatedSym (146) is *n* but *m* entries were read; each begins with Symbol (55)" |
| Lines naming different dealer firms, or some firms and others none (lines with malformed Parties left out) | 99 | "Lines *j* and *k* name different dealers" |
| More distinct firms named than `market.rfq.max-dealers` | 8 | "More dealers named (*n*) than the venue's maximum (*m*)" |
| Under `reject-mode: WHOLE_LIST`, any line refused | that line's | "Line *k*: " and that line's Text (*k* counted from 1) |

A list the session layer refuses reserves nothing: its QuoteReqID may be sent again. A list sent to
the engine has used its QuoteReqID, whatever the engine answers, as a single request's has. Since
T-0310 the engine, not the session layer, checks a QuoteReqID, so one refused for a full queue
("Venue busy") has not reached it and may be sent again. Under the throttle's QUEUE action a list longer than its
2,048-byte slot (about ten lines) is refused as too large to queue, as any message is.

**Named dealers on a list** (T-0379). A client names the dealers for the list as a whole, as on the
D2C platforms: every line carries the same PartyRole 35 firms in its Parties (453), and the list
invites those firms' dealers to every line, as a single request naming them does (1). A list whose
lines name no PartyRole 35 entry asks all, each line its own instrument's eligible dealers. Lines
that disagree refuse the list (above). The list's firms count once:
- refused for the list as a whole, whatever `reject-mode` says, when it follows from the named
  firms alone, with "Line *k*: " and the single request's Text, *k* the first line, in line order,
  refused so: a named firm that is no dealer firm, the requester's own or outside the requester
  firm's relationships (658=6, "Dealer firm *f* may not be asked"); more firms named than a line's
  instrument's maximum (8); fewer named than a line's instrument's minimum (8, "Fewer dealers than
  this instrument's minimum (*m*): *n* can be asked", *n* the firms named); more than one named on
  a line under a FIRST_RESPONSE window (99, Rule W-4); under `ANONYMOUS`, fewer named than a line's
  instrument's anonymous minimum (8, "Too few dealers for an anonymous request: *n* can be asked, at
  least *m* are needed", T-0313). Every line's bounds apply; the refusal gives the first failing
  line's;
- refused for the line only (an invalid line, by `reject-mode`), when it depends on the line's
  instrument or on who is logged on: a named firm with no dealer on that line's instrument's dealer
  list (6, "Dealer firm *f* may not be asked"); no named firm with a listed dealer logged on (8, "No
  eligible dealers for this instrument") or too few (8, the minimum's Text, or under `ANONYMOUS` the
  anonymous minimum's, *n* those that can be asked); and every refusal that is not about dealers (the instrument closed, limits, capacity, no
  dealer list).

This refusal is the engine's, after the session layer's checks: its QuoteRequestReject names the
lines that reached the engine (NoRelatedSym those lines), and *k* is the line's place in the request
as sent. Under `INVALID_LINES` the lines the session layer refused have had their own
QuoteRequestReject before it, so such a list is answered by several messages, each line once.

**Invitations** (`market.rfq.list.invitation`):
- **`PER_LINE`** (default): each line is sent to its dealers as a single request's invitation (2):
  QuoteReqID the line's id, NoRelatedSym 1, and RFQReqID (644) the list's id unless
  `market.rfq.list.per-line-list-id` is `NONE`. The dealer quotes, passes and withdraws by the
  line's id, as for a single request. RFQReqID is FIX's id of an RFQRequest (35=AH); the venue sends
  no RFQRequest and uses the field for the list's id.
- **`WHOLE_LIST`**: each dealer is sent one QuoteRequest: QuoteReqID (131) the list's id, NoRelatedSym
  the lines it is invited to, in line order, each entry with the fields of a single invitation (2:
  the instrument, Side, OrderQty, QuoteType, ExpireTime, the requester's Parties where disclosed,
  TransactTime). It is always one message: start-up refuses a `max-lines` whose invitation, at 352
  bytes a line, would not fit `market.artio.engine.session-buffer-size` less 2 KB (a 16 KB buffer
  holds 40 lines). Then:
  - a Quote (35=S) carries QuoteReqID the list's id and names the line by its instrument (55 / 48,
    22). An instrument not on the list is refused (297=5, "Instrument *s* is not on list *L*"), as is
    a line the dealer was not invited to ("Not invited to quote on this RFQ"). The line's id is taken as
    QuoteReqID too;
  - a pass (QuoteRequestReject 35=AG, 658=10) carries QuoteReqID the list's id and names in
    NoRelatedSym the lines passed on. Every line named is passed; an instrument not on the list
    refuses the message and passes none (BusinessMessageReject 380=0, "Instrument *s* is not on list
    *L*");
  - a QuoteCancel (35=Z), QuoteCancelType 1, names the quote by the dealer's QuoteID, as for a single
    request; QuoteCancelType 4 (Cancel All) with QuoteReqID the list's id withdraws the dealer's live
    quotes on every line of the list, with a line's id on that line, with none everywhere;
  - every message to the dealer about a line carries QuoteReqID the list's id where a single
    request's carries the RFQ's id, and the line's instrument; a QuoteStatusReport about the whole
    line has QuoteID the line's id;
  - a QuoteStatusRequest (35=a) with QuoteID the list's id is answered for the list's lines; with a
    line's id (`R` and digits), for that line; with the dealer's QuoteID, for that quote.

**Each line on its own.** A dealer quotes any lines, one Quote a line. The requester sees each
line's quotes (4) and accepts by the venue's QuoteID (5); a QuoteResponse that also names the
list's QuoteReqID must carry a QuoteID (BusinessMessageReject 380=5, "QuoteID (117) is required for
a list"). A requester passes on a line it has been shown no quote on, as it passes a single request
by its QuoteReqID, with QuoteResponse QuoteRespType 6, QuoteReqID the list's and QuoteID the line's
id (`R` and digits, the QuoteID of the line's acknowledgement); the line's id names no quote to hit
or counter (380=1). Accepting, passing or the expiry of a line ends that line alone; losing dealers on it are
told as in 7. Each line's trade is reported (6), printed, settled and fed as a single request's.
Under AUTO_BEST each line's fill carries the requester's QuoteReqID as ClOrdID, as a single
request's does, so the lines' fills share it; OrderID (`R<n>-1`) and Symbol tell them apart.
A requester's disconnect, the instrument's close and a restart end each open line as in 10. A
line's selection timeout is `market.rfq.list.selection-timeout-seconds` where set, else
`market.rfq.selection-timeout-seconds`.

##### Refusals

The reason is always in Text (58), in the words of Feature 011.

| Refused | Message | Code |
|---------|---------|------|
| QuoteRequest: unknown instrument | QuoteRequestReject | 658 = 1 (Unknown Symbol) |
| A list (T-0355): more lines than `market.rfq.list.max-lines` ("List of *n* lines: the most is *m*") | QuoteRequestReject naming every line | 658 = 3 |
| A list: an instrument on two lines ("Instrument *s* is on lines *j* and *k*"), NoRelatedSym not the entries read ("NoRelatedSym (146) is *n* but *m* entries were read; each begins with Symbol (55)"), or under `reject-mode: WHOLE_LIST` a line refused ("Line *k*: " and its Text, with its code) | QuoteRequestReject naming every line | 658 = 99, or the line's |
| A list's line, under `reject-mode: INVALID_LINES`: as a single request | QuoteRequestReject naming the line | as a single request |
| A list whose lines' instruments have different disclosure models ("Line *k*: lines *j* and *k* have different disclosure models", T-0313) | QuoteRequestReject naming every line that reached the engine | 658 = 99 |
| Quote on a `WHOLE_LIST` list: an instrument not on the list ("Instrument *s* is not on list *L*"), or a line the dealer was not invited to ("Not invited to quote on this RFQ") | QuoteStatusReport | 297 = 5 (Rejected) |
| Dealer's pass on a `WHOLE_LIST` list naming an instrument not on it ("Instrument *s* is not on list *L*"); no line is passed | BusinessMessageReject | 380 = 0 (Other) |
| QuoteRequest: instrument not in an RFQ mode, or not in continuous trading (closed, in a break, halted, suspended) | QuoteRequestReject | 658 = 2 (Exchange Closed) |
| QuoteRequest: quantity not whole, over limits, or the requester's concurrent-RFQ cap reached | QuoteRequestReject | 658 = 3 (Quote Request Exceeds Limit) |
| QuoteRequest: a price field more precise than the venue holds | QuoteRequestReject | 658 = 5 (Invalid Price) |
| QuoteRequest: an ExpireTime already past | QuoteRequestReject | 658 = 4 (Too Late to Enter) |
| QuoteRequest: an ExpireTime that is not a UTCTimestamp | QuoteRequestReject | 658 = 99 (Other) |
| Dealer's QuoteRequestReject with a reason other than 10 (Pass) | BusinessMessageReject | 380 = 0 (Other) |
| QuoteStatusRequest naming an instrument or a QuoteID the venue does not know for the session, or matching nothing of the session's | QuoteStatusReport | 297 = 9 (Quote Not Found), QuoteStatusReqID and the QuoteID named echoed; a dealer's own QuoteID it does not know, Text "Unknown QuoteID: *x*"; a venue id (`R`, `Q` or `L` and digits) it does not know, no Text (T-0310: was "Unknown QuoteID: *x*") |
| QuoteStatusRequest with SubscriptionRequestType (263) 2 ("SubscriptionRequestType (263) 2: there is no subscription to end; the venue sends each change") or a value other than 0, 1, 2 ("SubscriptionRequestType (263) must be 0, 1 or 2") | QuoteStatusReport | 297 = 5 (Rejected), QuoteStatusReqID echoed (T-0363) |
| QuoteRequest: the session is not a requester, or names a dealer firm it may not ask: not a dealer firm, its own, without a dealer on the instrument's list, or outside its firm's relationships, all "Dealer firm *f* may not be asked" (T-0311) | QuoteRequestReject | 658 = 6 (Not Authorized to Request Quote) |
| QuoteRequest: no eligible dealer logged on ("No eligible dealers for this instrument"), or no dealer list with `market.rfq.no-dealer-list: REJECT` ("No dealer list for this instrument"); more dealer firms named than the instrument's maximum ("More dealers named (*n*) than this instrument's maximum (*m*)") or the venue's `max-dealers` ("More dealers named (*n*) than the venue's maximum (*m*)"); fewer dealer firms to ask than the instrument's minimum ("Fewer dealers than this instrument's minimum (*m*): *k* can be asked") (T-0311); under `ANONYMOUS`, fewer than the instrument's anonymous minimum, named or reached ("Too few dealers for an anonymous request: *k* can be asked, at least *m* are needed", T-0313) | QuoteRequestReject | 658 = 8 (No Market for Instrument) |
| QuoteRequest: duplicate QuoteReqID, a QuoteType (537) other than 0 or 1 ("QuoteType (537) must be 0 (Indicative) or 1 (Tradeable)"), the venue's RFQ capacity full, a malformed Parties entry ("PartyID (448) must begin each Parties entry", "PartyRole (452) is required on each Parties entry", "PartyIDSource (447) of a named dealer must be D (the venue's firm id)", "PartyID (448) of a named dealer must be a firm id: *x*"), more than one dealer firm under a FIRST_RESPONSE window ("FIRST_RESPONSE window type requires a single-dealer RFQ", Rule W-4, T-0311), a two-way request (no Side) under `execution-mode: AUTO_BEST` ("A two-way request needs the requester's acceptance: the venue executes against the best quote (AUTO_BEST)", T-0312), any other | QuoteRequestReject | 658 = 99 (Other) |
| Quote: not invited, quoting closed, the side the requester needs missing, a price of 0, off tick, more precise than the venue holds, ValidUntilTime past the RFQ's under quote life `END_AT_CLOSE` (T-0361), already past or not a UTCTimestamp, the dealer has passed, a revision where `allow-dealer-quote-update` is off, an indicative quote on a request for tradeable quotes ("Indicative quote refused: the request asked for tradeable quotes (QuoteType 1)", T-0342), a size stated on an RFQ hiding the size under `EXACT` ("The size is not shown on this RFQ: quote without BidSize, OfferSize or OrderQty", T-0312), a side's size below the instrument's minimum ("Quoted OfferSize *n* is below the minimum, *f*", or BidSize, or OrderQty, T-0358), a size of 0 or less sent in OrderQty or on a side the requester may take ("Quoted quantity must be above 0", T-0358), a QuoteID the session has already used (as a QuoteID, ClOrdID or QuoteRespID) | QuoteStatusReport | 297 = 5 (Rejected) |
| QuoteCancel: no such live quote of the session's; one naming a QuoteID the dealer never sent, Text "Unknown QuoteID: *x*" and that QuoteID echoed in 117 (T-0310; was "No live quote *x* of this dealer") | QuoteStatusReport | 297 = 9 (Quote Not Found) |
| QuoteResponse or NewOrderSingle (D): the quote is no longer live (withdrawn, expired, revised, or the RFQ already traded), indicative, or the quantity or side does not fit (T-0358: OrderQty above the quote's tradeable size, "OrderQty (38) is above the quote's size, *t*", or below the smaller of the minimum and that size, "OrderQty (38) is below the minimum, *f*") | ExecutionReport | 150 = 8, 39 = 8, OrdType `D`, OrdRejReason 0, ClOrdID the QuoteRespID (or the order's ClOrdID) |
| QuoteResponse: a QuoteRespID the session has already used (as a QuoteRespID, ClOrdID or QuoteID) | ExecutionReport | 150 = 8, OrdRejReason 6 (Duplicate Order) |
| QuoteResponse or NewOrderSingle (D): the trade would break one of the requester's limits (MAX_ORDER_NOTIONAL on the instrument's notional, a position limit, a daily-volume limit), Text as for an order ("Order notional exceeds maximum", "Position limit exceeded", "Daily volume limit exceeded"); or one of the dealer's, Text "Refused by the dealer's risk limits". Nothing trades; the requester may accept another quote. The dealer is not told; its quote stays live, or is withdrawn under `market.rfq.risk.dealer-limit-refusal: WITHDRAW_QUOTE` (T-0308, Feature 011 Rule RK) | ExecutionReport | 150 = 8, 39 = 8, OrdRejReason 3 (Order Exceeds Limit; the reject-code preset's, ADR 021) |
| QuoteResponse or NewOrderSingle (D): the requester is killed (session, firm or the account its QuoteRequest named) or its firm suspended, Text "Kill switch active" or "Firm suspended" (T-0308). A session or firm kill and a suspension are refused by the session layer, which echoes the QuoteRespID as ClOrdID only; a kill on the account by the engine, with OrdType D and QuoteRespID (693) as well | ExecutionReport | 150 = 8, 39 = 8, OrdRejReason 2 (Exchange Closed: the mapper's code for a kill switch) |
| QuoteResponse or NewOrderSingle (D): the quote's dealer was killed or suspended after quoting, Text "Quote no longer active: the dealer cannot trade". The dealer's live quotes on every open RFQ are withdrawn (QuoteStatusReport 297 = 6 to the dealer, Text "Withdrawn by the venue"); an RFQ left with no tradeable quote ends (T-0308) | ExecutionReport | 150 = 8, 39 = 8, OrdRejReason 0 |
| Quote: the dealer is killed (session, firm or account) or its firm suspended, Text "Kill switch active" or "Firm suspended" (T-0308) | QuoteStatusReport | 297 = 5 (Rejected) |
| QuoteRequest: the requester is killed on the account its NoRelatedSym names (T-0308; session, firm and suspension as before) | QuoteRequestReject | 658 = 6 (Not Authorized to Request Quote) |
| AUTO_BEST: no quote's trade passes both sides' risk checks (quotes of killed or suspended dealers, and under `WITHDRAW_QUOTE` those refused for the dealer's limits, are withdrawn on the way, 297 = 6 "Withdrawn by the venue") | QuoteStatusReport to the requester | 297 = 7 (Expired), Text "No quote within the risk limits: " and the requester's own first refusal (a kill switch or suspension before a limit), or "Refused by the dealer's risk limits" when it had none; each dealer not done is told as when an RFQ expires (QuoteResponse 3 with a live quote, else QuoteStatusReport 297 = 7), Text "No quote within the risk limits", no reason (T-0308, Rule RK-7) |
| QuoteResponse: from a session whose RFQ role is `DEALER`, naming a venue QuoteID (`Q` and digits) rather than one of its own quotes (380 = 6), or a QuoteID it never used (380 = 1, "Unknown QuoteID: *x* (no quote of this dealer's)", T-0357; a dealer's QuoteResponse on its own quote answers a counter, 8. Counter); QuoteRespType 3, 4, 5 from a requester; QuoteRespType absent | BusinessMessageReject (35=j) | 380 = 6 (Not Authorized), 1 (Unknown ID) as above, or 0 (Other) for an unsupported type, BusinessRejectRefID the QuoteRespID |
| Any RFQ message naming a QuoteReqID or QuoteID the venue does not know for this session (a QuoteResponse's QuoteID on another session's RFQ among them) | BusinessMessageReject | 380 = 1 (Unknown ID) |
| QuoteResponse Hit/Lift or Counter with OrderQty (38) of 0 or less ("OrderQty (38) must be above 0", T-0358) | BusinessMessageReject | 380 = 0; BusinessRejectRefID the QuoteRespID, which is not used up |
| QuoteResponse Hit/Lift or Counter on a two-way request without Side ("Side (54) is required on a two-way request: 1 (Buy) or 2 (Sell)"), or with a Side other than 1 or 2 ("Side (54) must be 1 (Buy) or 2 (Sell) on a two-way request"); on a one-way request a Side not the request's ("Side (54) must be 1 (Buy) on this request", or 2 (Sell)) (T-0312) | BusinessMessageReject | 380 = 5 for the missing Side, else 0; BusinessRejectRefID the QuoteRespID, which is not used up |
| QuoteResponse with neither QuoteID nor QuoteReqID, or with a list's QuoteReqID and no QuoteID ("QuoteID (117) is required for a list", T-0355) | BusinessMessageReject | 380 = 5 (Conditionally Required Field Missing), BusinessRejectRefID the QuoteRespID (T-0351) |
| QuoteResponse Counter or Pass on an RFQ that has ended | QuoteStatusReport | 297 = 5 (Rejected), QuoteID the RFQ's id, Text "The RFQ has ended"; a counter's carries its QuoteRespID (T-0357) |
| QuoteResponse Counter where `market.rfq.allow-negotiation` is off (the default) | BusinessMessageReject | 380 = 0 (Other), Text "Negotiation is not enabled for this venue", BusinessRejectRefID the QuoteRespID (Rule NEG-0; T-0304 sent QuoteStatusReport 5 until T-0357) |
| QuoteResponse Counter without a price ("Price (44) is required on a counter, or OfferPx (133)" or BidPx (132)); with Price and the side's own field disagreeing ("Price (44) and OfferPx (133) disagree"), a price of 0, or a Side that is not the side it trades ("Side (54) must be 1 (Buy) on this request") (T-0357) | BusinessMessageReject | 380 = 5 for the missing price, else 0; BusinessRejectRefID the QuoteRespID |
| QuoteResponse Counter: one already outstanding ("Counter already outstanding"), a dealer countered before on the RFQ ("A dealer is countered once per RFQ"), a quote not live ("Quote no longer active"), indicative ("Cannot counter an indicative quote") or past its ValidUntilTime, before the quotes are shown under `SEALED` ("Quotes are shown when quoting closes"), an OrderQty above the quote's tradeable size ("OrderQty (38) is above the quote's size, *t*") or below the minimum ("OrderQty (38) is below the minimum, *f*") (T-0358; until then any OrderQty but the quote's size was refused), under AUTO_BEST ("Negotiation not enabled") (T-0357) | QuoteStatusReport | 297 = 5 (Rejected), QuoteID the RFQ's id, QuoteRespID the counter's |
| A dealer's QuoteResponse on its own quote: QuoteRespType other than 1 or 6 ("QuoteRespType *n* is not supported from a dealer (1 or 6)"), a QuoteReqID not its RFQ's (380 = 1), a QuoteID both the session's own and one it was shown, no QuoteReqID to settle it (T-0357) | BusinessMessageReject | 380 = 0, or 1 for the QuoteReqID; BusinessRejectRefID the QuoteRespID |
| A dealer's accept or decline: no counter outstanding on its quote ("No counter outstanding on this quote"), an accept whose Price is not the counter's ("Price (44) is not the counter's price"), past the quote's ValidUntilTime, on an RFQ that has ended ("The RFQ has ended"), the dealer killed or suspended ("Kill switch active", "Firm suspended"), the trade refused by its own risk limits (the check's text) or the requester's ("The counter could not be traded"; the requester is told "Counter ended: " and its own reason), a QuoteRespID already used (T-0357) | QuoteStatusReport | 297 = 5 (Rejected), QuoteID the dealer's own |
| Quote: QuoteType 3 (Counter) not answering an outstanding counter ("QuoteType 3 (Counter) answers a counter"), or an indicative quote answering one ("A counter is answered by a firm quote: QuoteType 0 is refused") (T-0357) | QuoteStatusReport | 297 = 5 (Rejected) |
| A requester's QuoteCancel | BusinessMessageReject | 380 = 6 (Not Authorized), Text "A requester ends its RFQ with QuoteResponse QuoteRespType 6 (Pass)" |
| An RFQ request whose log entry would pass 65,536 bytes (T-0614, ADR 066: on RFQ's cluster; a long list of many-dealer lines) | BusinessMessageReject | Text "Request too large: *n* bytes, the venue's limit is 65536"; the request reaches no RFQ |
| Any RFQ message while the RFQ engine's queue is full, or (T-0310) while the session's own logon or logoff waits for room in it, so that the engine never sees a session's message before its logon nor after its logoff | BusinessMessageReject | 380 = 3, Text "Venue busy - request not processed (queue full)"; the message reaches no RFQ, so the engine has used up none of its ids |
| QuoteResponse or NewOrderSingle (D): the requester's gateway does not answer the trade's risk check within `market.rfq.risk.answer-timeout` (T-0310, Rule RK) | ExecutionReport | 150 = 8, 39 = 8, Text "Risk check unavailable"; under AUTO_BEST the next quote is tried |
| QuoteResponse Hit/Lift or Counter, or a dealer's answer to a counter, on an RFQ whose trade's risk check is pending (T-0310) | as the message's other refusals | Text "Selection in progress" |

##### Settings that change what is on the wire

| Setting | Values | Default | Effect |
|---------|--------|---------|--------|
| `quote-presentation` (venue `market.rfq.quote-presentation`, group `market.instrument-groups.groups[*].rfq-quote-presentation`, instrument `market.instruments[*].rfq.quote-presentation`) | `LIVE`, `SEALED` | `LIVE` | When the requester sees quotes (Presentation) |
| Dealer list (instrument `market.instruments[*].rfq.dealers`, group `market.instrument-groups.groups[*].rfq-dealers`; both changeable through the admin API) | SenderCompIDs | as `no-dealer-list` says | Which dealers are invited (below) |
| `market.rfq.no-dealer-list` | `EVERYONE`, `REJECT` | `EVERYONE` | What a request on an instrument that names no dealer list gets: every dealer logged on, or a refusal (658 = 8, "No dealer list for this instrument") (T-0352) |
| `market.rfq.restart.open-rfqs` | `END`, `REBUILD` | `END` | What a restart does with an RFQ that was open. On RFQ's cluster (T-0614): what a gateway's restart does to its sessions: `END` applies the disconnect rules, `REBUILD` keeps its RFQs going, refused with more than one gateway (above). No effect in Topology A, where `REBUILD` is refused at start-up (T-0306) |
| `anonymization.strategy` (venue `market.rfq.anonymization.strategy`, group `market.instrument-groups.groups[*].rfq-anonymization-strategy`, instrument `market.instruments[*].rfq.anonymization-strategy`; an instrument's changeable through `POST` and `PATCH /admin/instruments/{id}` `rfqAnonymizationStrategy`) | `FULL_DISCLOSURE`, `ANONYMOUS`, `POST_TRADE` | `ANONYMOUS` | Who is named, and where ("Who is named", T-0313) |
| `anonymization.min-dealers` (venue `market.rfq.anonymization.min-dealers`, group `rfq-anonymization-min-dealers`, instrument `rfq.anonymization-min-dealers`; admin `rfqAnonymizationMinDealers`) | 1 to `max-dealers` | 1 | The fewest dealer firms an `ANONYMOUS` request must reach (T-0313) |
| `market.rfq.quantity-matching` | `EXACT`, `DEALER_QUANTITY`, `MINIMUM` | `EXACT` | Whether a quote of another size than the request's is taken (each side on its own, T-0358), and what an acceptance without OrderQty trades: the requested quantity, the side's size, or the smaller (TE-4). A fill's `OrderQty`, `LastQty` and `CumQty` are the traded quantity |
| `market.rfq.allow-dealer-quote-update` | boolean | `true` | Whether a dealer may revise its quote |
| `market.rfq.risk.dealer-limit-refusal` | `KEEP_QUOTE`, `WITHDRAW_QUOTE` | `KEEP_QUOTE` | What an acceptance refused for the dealer's risk limits does to its quote: leaves it live, or withdraws it (297 = 6 to the dealer) (T-0308) |
| `market.rfq.allow-negotiation` | boolean | `false` | Whether a requester may counter (8. Counter) |
| `market.rfq.negotiation-timeout-seconds` | 0 or more | `0` | The dealer's reply window on a counter; 0 takes the selection timeout's (8. Counter, T-0357) |
| `market.rfq.quote-type.require-dealer-specification` | boolean | `false` | Whether a Quote without QuoteType (537) is refused |
| `market.rfq.quote-type.request-default` | `TRADEABLE`, `INDICATIVE` | `TRADEABLE` | What a QuoteRequest without QuoteType (537) asks for, and its invitation carries: firm quotes only, or indicative ones as well (T-0342) |
| `dealer-feedback` (venue `market.rfq.dealer-feedback`, group `market.instrument-groups.groups[*].rfq-dealer-feedback`, instrument `market.instruments[*].rfq.dealer-feedback`; an instrument's changeable through `POST` and `PATCH /admin/instruments/{id}` `rfqDealerFeedback`, a group's through the group service) | `NONE`, `TRADED_AWAY`, `COVER`, `BEST` | `TRADED_AWAY` | What losing dealers learn ("What losing dealers learn", T-0314) [RQ-14] |
| `market.rfq.done-away-notification` | — | — | Retired by T-0314: start-up refuses it, naming `dealer-feedback` (`true` is `TRADED_AWAY`, `false` is `NONE`) |
| `market.rfq.show-size-to-dealers` | boolean | `true` | Whether the invitation carries OrderQty [RQ-12, T-0312]. Per group (`market.instrument-groups.groups[*].rfq-show-size-to-dealers`) and instrument (`market.instruments[*].rfq.show-size-to-dealers`, admin `rfqShowSizeToDealers` on POST and PATCH /admin/instruments, `null` clears), resolved when each RFQ opens. Start-up warns on an instrument hiding the size under `quantity-matching: EXACT`. Was refused at start-up as not built, and the invitation always carried OrderQty |
| `min-quote-size` (venue `market.rfq.min-quote-size`, group `market.instrument-groups.groups[*].rfq-min-quote-size`, instrument `market.instruments[*].rfq.min-quote-size`; an instrument's changeable through `POST` and `PATCH /admin/instruments/{id}` `rfqMinQuoteSize`, `null` clears, a group's through the group service) | 0 or more, a whole number | `0` (none) | The smallest size a quote may state below the size asked, and an acceptance or counter take (T-0358), resolved when each RFQ opens. Supersedes Feature 004 Rule RF-5's `rfq.min-qty`, never built |
| `market.rfq.quote-window.min-timer-seconds`, `.max-timer-seconds` | seconds; the minimum 0 or more, at most the maximum | `0` (none), `120` | The shortest and longest window a request's ExpireTime may give (1. Request): a closer one raised to the minimum, a later one cut to the maximum (T-0361; the maximum T-0303) |
| `quote-life` (venue `market.rfq.quote-life`, group `market.instrument-groups.groups[*].rfq-quote-life`, instrument `market.instruments[*].rfq.quote-life`; an instrument's changeable through `POST` and `PATCH /admin/instruments/{id}` `rfqQuoteLife`, `null` clears, a group's through the group service) | `PAST_CLOSE`, `END_AT_CLOSE` | `PAST_CLOSE` | Whether a quote's ValidUntilTime (62) may fall after quoting closes (3. Quote), resolved when each RFQ opens (T-0361) |
| `market.rfq.dealers-per-request.min`, `.max` (group `market.instrument-groups.groups[*].rfq-dealers-per-request-min`, `-max`; instrument `market.instruments[*].rfq.dealers-per-request-min`, `-max`; an instrument's changeable through `PATCH /admin/instruments/{id}`, a group's through the group service, not the admin API) | integers, 1 or more; the maximum at most `max-dealers` | 1, `market.rfq.max-dealers` (64) | The minimum: the fewest dealer firms a request must reach, named or not (e.g. 3 for an SEF's Made-Available-to-Trade swaps). The maximum: the most dealer firms a request may name; asking all is bounded only by `max-dealers` (T-0311) |
| `market.firms[*].rfq-dealer-firms` (JDBC: `market_firm_rfq_dealer_firms`) | firm ids | none: any dealer | The dealer firms the firm's sessions may ask, named or by asking all (T-0311) |
| `market.rfq.list.max-lines` | 1 to 300 | 50 | The most lines in a list; 1 refuses every list (658 = 3) (T-0355) |
| `market.rfq.list.reject-mode` | `INVALID_LINES`, `WHOLE_LIST` | `INVALID_LINES` | Whether a refused line refuses only itself, or the whole list ("Lists") (T-0355) |
| `market.rfq.list.invitation` | `PER_LINE`, `WHOLE_LIST` | `PER_LINE` | One invitation a line, or one a dealer for the list ("Lists") (T-0355) |
| `market.rfq.list.per-line-list-id` | `RFQ_REQ_ID`, `NONE` | `RFQ_REQ_ID` | Under `PER_LINE`, whether each invitation carries the list's id in RFQReqID (644) (T-0355) |
| `market.artio.engine.receiver-buffer-size`, `market.artio.engine.session-buffer-size` | 16,384 to 1,048,576 bytes | 16,384 | The largest FIX message the venue reads and sends on an order-entry session (the receiver at least the session's). Start-up refuses a `max-lines` whose `WHOLE_LIST` invitation or whole-list QuoteRequestReject would not fit the session's, and warns when requester lines of 256 bytes would not fit the receiver's; a longer inbound message is never read, and the session stalls until its heartbeat times out (T-0355) |

The windows, timers, quote type default and selection strategy are in Feature 011
"Configuration", which has every RFQ setting.

**Who is invited (T-0304, T-0352, T-0311).** An RFQ is sent to the instrument's dealer list, else
its group's. Where neither names one, `market.rfq.no-dealer-list` decides: `EVERYONE` (the
default) sends it to every dealer, every session whose RFQ role is `DEALER` or `BOTH` (the
default), firm sessions (`market.firms[*].sessions`) and `market.sessions.list` alike; `REJECT`
refuses the request (`QuoteRequestReject` 658 = 8, Text "No dealer list for this instrument"),
whether or not it names dealers. The lists are read when each RFQ opens, so one changed while the
venue runs applies to the next RFQ. Of those dealers:

- **A request that names dealer firms** reaches only their dealers. It may name at most the
  instrument's maximum (`dealers-per-request.max`, 658 = 8). Each firm named must be a dealer firm
  (a firm with a session whose RFQ role lets it quote), not the requester's own, with a dealer on
  the instrument's list when it has one, and one the requester firm's relationships
  (`market.firms[*].rfq-dealer-firms`) allow; the first that isn't is refused, 658 = 6, "Dealer
  firm *f* may not be asked", the one Text for every reason. The checks run in this order (T-0379):
  the maximum; each firm against the requester (dealer firm, own firm, relationships); fewer firms
  named than the instrument's minimum (658 = 8, "Fewer dealers than this instrument's minimum
  (*m*): *n* can be asked", *n* the firms named); more than one named under a FIRST_RESPONSE window
  (658 = 99, Rule W-4); each firm against the instrument's list; then the dealers logged on (below).
- **A request that names none** reaches every listed dealer but the requester's own firm's, and,
  where the requester firm has relationships, only the firms they name. The maximum doesn't apply.
- **Only dealers logged on when the RFQ opens are invited**, a dealer that logged on after the
  venue started included, never the requesting session, up to `max-dealers` sessions, filled
  firm by firm (one session of each firm first). A named firm with no dealer logged on is left out.
- **Counted in firms**, a firm's sessions once and a session with no firm as one of its own: with
  none to invite the request is refused (658 = 8, "No eligible dealers for this instrument"); with
  fewer than the instrument's minimum (`dealers-per-request.min`), 658 = 8, "Fewer dealers than
  this instrument's minimum (*m*): *k* can be asked"; under a FIRST_RESPONSE window, with more than
  one, 658 = 99, "FIRST_RESPONSE window type requires a single-dealer RFQ" (Rule W-4).

`quote-window.min-dealers` sets when a MIN_DEALER window closes, counting quoting sessions, not how
many dealer firms a request needs.

##### Later phases

Lists are built (T-0355, "Lists"). Packages and portfolios (Phase 4) use the QuoteRequest's
NoRelatedSym and NoLegs groups, already in the 4.4 dictionary. Request for stream and last look (Phase 5) may need FIX 5.0 values
(QuoteRequestType 3, QuoteStatus 19 and 20); each will be added here as a documented extension when
its task is designed.

#### Market-data Key FIX Fields

| Tag | Name | Notes |
|-----|------|-------|
| 262 | MDReqID | Client-assigned identity on `MarketDataRequest`; echoed in `MarketDataSnapshotFullRefresh` and `MarketDataRequestReject` |
| 281 | MDReqRejReason | Used in `MarketDataRequestReject (35=Y)`. One FIX 4.4 character, optional. The venue sends `0` (unknown symbol), `2` (a limit was exceeded), `4` (SBE control plane: unsupported SubscriptionRequestType), `6` (unsupported MDUpdateType) or `8` (unsupported MDEntryType), or omits the field. See "Market data request reject reasons" |

#### ExecType: FIX 4.4 Symbolic → SBE Numeric Mapping

In FIX 4.4, both partial and full fills are reported with `ExecType=F (Trade)`; this system emits only `ExecType=F` on the wire for all fills, regardless of whether the fill is partial or full. FIX 4.2 used separate values `ExecType=1 (Partial Fill)` and `ExecType=2 (Fill)` — those values are superseded in this system's external API. The SBE encoding retains the numeric values `1` (PartialFill) and `2` (Fill) internally to distinguish partial from full fills without an additional field. Feature 002 uses FIX 4.4 symbolic names; the table below maps between the external FIX 4.4 wire values and the internal SBE numeric values.

| FIX 4.4 Symbolic | FIX 4.4 Value | SBE Numeric Value | Description |
|-------------------|---------------|-------------------|-------------|
| New | `0` | `0` | Order accepted |
| Trade | `F` | `1` | Partial fill (`OrdStatus=1`, `leavesQty > 0`) |
| Trade | `F` | `2` | Full fill (`OrdStatus=2`, `leavesQty = 0`) |
| Cancelled | `4` | `3` | Order cancelled |
| Replace | `5` | `5` | Cancel/replace accepted (note: `OrdStatus` carries current fill state — not `OrdStatus=5 (Replaced)`, which this system does not use; see Key FIX Fields tag 39 above) |
| Rejected | `8` | `4` | Order rejected |
| Expired | `C` | `6` | GTD order expired (`OrdStatus=C`, `leavesQty=0`) |

The SBE codec distinguishes partial from full fill by checking `leavesQty`; the FIX session layer always emits `ExecType=F` on the wire. FIX wire values and SBE numeric values are identical only for New (`0`) and Replace (`5`). Cancelled (FIX `4` → SBE `3`), Rejected (FIX `8` → SBE `4`), and Expired (FIX `C` → SBE `6`) differ. The normative SBE numeric values are in [java-conventions.md Appendix: SBE Field Values](../../tech-design/reference/java-conventions.md).

#### Stop Order Trigger Reporting (FIX 4.4 Convention)

FIX 5.0+ defines `ExecType=W` (Triggered) for stop order triggers, but this value is not available in FIX 4.4. This system reports stop triggers using two `ExecType=New` reports:

1. **At acceptance:** `ExecType=0 (New)`, `OrdType=3 (Stop)` or `OrdType=4 (StopLimit)`, `OrdStatus=0 (New)` — the stop order is accepted and resting in the stop list.
2. **At trigger:** `ExecType=0 (New)`, `OrdType=1 (Market)` or `OrdType=2 (Limit)`, `OrdStatus=0 (New)` — the stop has triggered and converted to a market or limit order. The `OrdType` change from Stop/StopLimit to Market/Limit is the client's signal that a trigger has occurred.

The trigger `ExecType=New` is emitted before the converted order's matching sweep begins. FIX clients receive the trigger report before any fill reports from the converted order. Both reports share the same `OrderID`.

**Note:** The trigger `ExecType=New` report does **not** include `OrigClOrdID` (tag 41). Tag 41 is present only on a report that answers a request which renamed the order: an `OrderCancelReplaceRequest` confirmation (`ExecType=Replace`) or an `OrderCancelRequest` confirmation (`ExecType=Canceled`). A client receiving the trigger report and seeing `ExecType=New` with a changed `OrdType` should not expect tag 41.

**OrigClOrdID on cancel reports (T-0214).** The `ExecType=Canceled` report that answers an `OrderCancelRequest` carries `ClOrdID (11)` = the cancel request's id and `OrigClOrdID (41)` = the id the order had before the cancel. A cancel the participant did not request carries no tag 41 and keeps the order's own `ClOrdID`: expiry, the unfilled remainder of an IOC/FOK order, self-match prevention, cancel-on-disconnect, mass cancel, admin and kill-switch cancels, and cancel-if-not-best.

**An order acknowledged after a cancel or replace for it was accepted (T-0378).** A participant may send an `OrderCancelRequest` or `OrderCancelReplaceRequest` for an order before the order's acknowledgement reaches it; the session layer accepts the request at once (with a throttle's queue, Feature 027 Rule RL-15, the order and the request are often released together). The order's acknowledgement (`ExecType=New`) still carries the order's own `ClOrdID (11)` and no `OrigClOrdID (41)`, as its rejection on entry does (T-0219); so does every `ExecType=New` report while the request is pending, a stop order's trigger report among them (Stop Order Trigger Reporting, above: it shares the acceptance's `ClOrdID`). The request's confirmation that follows carries the request's `ClOrdID` and the order's as `OrigClOrdID`. This holds across a restart of the session layer and a spare's takeover (ADR 043, 045): the request is recorded when it is accepted, so an answer matching made before either and reported after it is reported the same way; so are the request's confirmation (with its `OrigClOrdID`, and a replace's new terms) and its refusal (an `OrderCancelReject` that puts the order's `ClOrdID` back). Before T-0378 the acknowledgement carried the request's `ClOrdID`, and after a restart or a takeover a refusal of a request accepted before it was taken for a venue cancel and not answered.

**Reports while a cancel or replace is pending (T-0387).** Until the request is confirmed, every report about the order carries the order's last accepted `ClOrdID (11)`, the one it had before the request, and no `OrigClOrdID (41)` (FIX 4.4 Volume 4, Appendix D). That covers its acknowledgement and rejection (above), a fill (`ExecType=Trade`), a cancel or expiry the participant did not request, an order-status answer to a `MassStatusRequest` (`ExecType=Order Status`) and the order's side of a drop-copy `TradeCaptureReport`. Only what follows the request carries the request's `ClOrdID`: its confirmation, with the earlier one as `OrigClOrdID`, and the fills a replace makes when its new terms cross the book. Those fills are reported before the replace's confirmation (`150=F 11=RPL-1`, then `150=5 11=RPL-1 41=ORD-1`), as before T-0387; the matching layer marks them (`replaceFill` on the matching event) so the session layer can tell them apart without comparing ids. A refused request is answered by an `OrderCancelReject` and the order keeps its `ClOrdID`. So an order that partly fills on entry, with a cancel right behind it, is reported `150=0 11=ORD-1`, `150=F 11=ORD-1`, then `150=4 11=CXL-1 41=ORD-1`. Before T-0387, a fill and a status answer carried the request's `ClOrdID` once the request was accepted.

**OrderCancelReject content (T-0214).**

| Field | Known order | Unknown order |
|-------|-------------|---------------|
| `OrderID (37)` | the order's id | `NONE` |
| `OrdStatus (39)` | the order's current status: 0 New, 1 Partially filled, 2 Filled, 4 Canceled, C Expired, 9 Suspended | 8 Rejected |
| `ClOrdID (11)` / `OrigClOrdID (41)` | echoed from the request | echoed from the request |
| `CxlRejResponseTo (434)` | 1 for a rejected cancel request, 2 for a rejected cancel/replace request | same |
| `CxlRejReason (102)` | see the causes below | 1 |

| Cause | Raised by | `CxlRejReason (102)` | `Text (58)` |
|---|---|---|---|
| `OrigClOrdID` names no order the venue can resolve: it never existed on this venue, its retention has ended, or it is not one the order answers to (see "When a cancel of an order the venue knows is answered unknown order" below) | session | 1 Unknown order | `Unknown OrigClOrdID: <id>` |
| The order is fully filled, or was cancelled, expired or rejected | session | 0 Too late to cancel | `Order already terminal` |
| The order is no longer open in the matching engine (the request lost a race with a fill, cancel or expiry) | matching | 0 Too late to cancel | `Order already terminal` |
| A cancel/replace is already pending for the order | session | 3 Order already in pending status | `Order is pending replace` |
| A cancel is already pending for the order | session | 3 Order already in pending status | `Order is pending cancel` |
| The cancel/replace reuses a `ClOrdID` already used | session | 6 Duplicate ClOrdID | `Duplicate ClOrdID: <id>` |
| The cancel/replace would change the order's type (market, limit, stop, stop-limit) | session; matching as a backstop | 99 Other | `OrdType cannot be changed via cancel/replace` |
| The cancel/replace's `OrderQty` is not above the quantity already filled (including 0) | session; matching for a fill in flight | 99 Other | `OrderQty must exceed the quantity already filled` |
| A cancel inside an auction's cancel-freeze window | matching | 99 Other | `Auction freeze in effect` |
| A cancel while the book uncrosses | matching | 99 Other | `Book frozen during uncrossing` |
| A cancel/replace in a state that gates new orders (halted, suspended, uncrossing, an auction freeze window), when `market.matching.cancel-replace-state-gating` is on | session pre-trade check where it sees the state; matching otherwise | 99 Other | the pre-trade text, or `Cancel/replace not accepted in the current trading state` / the two freeze texts above |
| The cancel/replace would need a price level beyond the book's level limit | matching | 99 Other | `Price level limit reached` |
| A cancel or a cancel/replace of an order whose firm is at the breach-level action `halt` (T-0587) | session | 99 Other | `Breach level: firm <firmId> halted` |
| A cancel/replace of an order whose firm is at `reject-new` or `cancel-all` (T-0587) | session | 99 Other | `Breach level: firm <firmId>: new orders refused` |
| A cancel/replace of an order whose firm is at `throttle`, sent less than the gap after the firm's last admitted request on the gateway (T-0587) | session | 99 Other | `Breach level: firm <firmId> throttled` |
| A cancel/replace while a kill switch blocks the order's session, firm or account | session | 99 Other | `Kill switch active: order entry blocked` |
| Symbol does not match the order; unknown symbol; side changed; quantity increase or reduction forbidden by the order's `ExecInst`; unsupported or changed `ExecInst`; a pre-trade check on the replacement fails; cancel/replace of a suspended order; the venue is too busy to queue the request; internal error | session | 99 Other | the cause |

**A rejected or refused request leaves the order as it was (T-0219).** Whoever raises the reject, the order keeps its `ClOrdID`, its quantity, price, peg parameters, `ExecInst` and exposure, and a later cancel or cancel/replace against the original `ClOrdID` is processed normally. A refusal raised by the matching engine arrives after the request was forwarded; the session then undoes what forwarding changed.

**Kill switch and breach-level refusals (Feature 020 step 0; T-0587, ADR 059).** Every gateway refuses a request of a blocked target before any other check:

| Cause | `NewOrderSingle` | `OrderCancelReplaceRequest` | `OrderCancelRequest` | `Text (58)` |
|---|---|---|---|---|
| A kill switch on the session, firm or account | rejected, `OrdRejReason (103)` 2 | `OrderCancelReject`, `CxlRejReason (102)` 99 | goes through | `Kill switch active: order entry blocked` |
| The firm at `reject-new` or `cancel-all` | rejected, `OrdRejReason` 99 | `OrderCancelReject`, 99 | goes through | `Breach level: firm <firmId>: new orders refused` |
| The firm at `halt` | rejected, `OrdRejReason` 99 | `OrderCancelReject`, 99 | `OrderCancelReject`, 99 | `Breach level: firm <firmId> halted` |
| The firm at `throttle`, less than the gap after its last admitted request on this gateway | rejected, `OrdRejReason` 99 | `OrderCancelReject`, 99 | goes through | `Breach level: firm <firmId> throttled` |

- `OrdRejReason` is the reject-code preset's (ADR 021): the cause `KILL_SWITCH_ACTIVE` is 2 and `BREACH_LEVEL` is 99 in the FIX preset.
- A breach level at `alert` refuses nothing.
- An `OrderMassCancelRequest` is not refused under `halt`: only single cancels go through step 0.
- **The cancels of a block.** A kill switch, and a breach level at `cancel-all` or `halt`, cancel the target's open orders in every shard. The client gets an unsolicited `ExecutionReport` with `ExecType (150)` = 4, its order's own `ClOrdID` and no `OrigClOrdID`. The engine's cancels carry no `Text (58)`.
- **The sweep (matching cluster).** An order of a blocked target that the gateway admitted before it read the block, and that a shard accepted after the block, is cancelled by its own gateway as soon as the gateway reads its acceptance: the client sees the acceptance, then an unsolicited cancel as above. Between the two the order is on the book and can trade. When the gateway builds that cancel's report live, `Text (58)` is `Kill switch` or `Breach level`; the same report sent again from a replica's report tail (after a gateway's restart, ADR 056) carries no text.
- **A suspended order** of a firm at `cancel-all` or `halt` is ended by its gateway. No report is sent for it yet, as for a client's cancel of a suspended order today (T-0496).
- **RFQ.** A kill switch or a firm at `reject-new` or stronger refuses an RFQ party: a QuoteRequest (`QuoteRequestReject`, 658 = 6 Not Authorized), a Quote (`QuoteStatusReport`, 297 = 5) and a QuoteResponse or its order (`ExecutionReport`, `OrdRejReason` 2 for a kill switch, 99 for a breach level), with the texts above (`Breach level: firm <firmId> halted` under `halt`). `throttle` does not apply to RFQ messages.

**A refused request's `ClOrdID` still names the order (T-0274).** A request refused by the matching engine was forwarded, so the participant may have sent a cancel of its `ClOrdID` before the refusal reached it. Most often the order has just filled and the refusal says so (`Order already terminal`). That cancel is answered as a cancel of the order: too late (`CxlRejReason=0`) if the order has closed, and accepted if it is still working. The `ClOrdID` stays the order's for as long as the order's own `ClOrdID` is kept (ADR 044), so a new order or a replace that reuses it is a duplicate. Only the latest refused request's `ClOrdID` is kept for each order. A request rejected by the session layer was never forwarded, and its `ClOrdID` is not kept.

**When a cancel of an order the venue knows is answered unknown order.** Within the retention windows (ADR 044), `CxlRejReason=1` is answered only when the `OrigClOrdID` is not one the order answers to:
- a `ClOrdID` the order has been renamed from by an accepted replace or cancel (FIX: `OrigClOrdID` names the order's current `ClOrdID`; the venue also accepts the latest refused request's, above);
- an earlier refused request's `ClOrdID`, when a later request of the same order was refused too;
- after a restart, any `ClOrdID` but an open order's current one.

**Cancels the venue generates** (mass cancel, cancel-on-disconnect, cancel-if-not-best) can be refused by the matching engine for the same reasons. The participant asked for nothing, so nothing is sent for the order; a mass cancel's `OrderMassCancelReport (35=r)` is still sent, counting the order among those the request addressed.

**Setting.** `market.matching.cancel-replace-state-gating` (boolean, default `true`, one value for every instrument): whether a cancel/replace is refused wherever a new order is. `false` admits a replace in every state.

A cancel or cancel/replace request that carries no `ClOrdID` or no `OrigClOrdID` cannot be answered with an `OrderCancelReject` (both are required on it). It is answered with a `BusinessMessageReject (35=j)`, `BusinessRejectReason (380) = 5` (conditionally required field missing), `RefMsgType (372)` = the request's type, and a text naming the missing field.

**Not implemented (F-002 Rule 7, items 4 and 8).** A cancel/replace that changes nothing is accepted and confirmed as a Replace, and a `Price` on a cancel/replace of a plain stop order is not rejected.

**Stop trigger dual ExecType=New — client integration note:** Clients receive two `ExecType=New` reports for a stop order — one at submission (`OrdType=3 Stop` or `OrdType=4 StopLimit`) and one at trigger (`OrdType` changes to `1 Market` or `2 Limit` respectively). Clients must distinguish these by `OrdType`: the first New has the original stop `OrdType`; the second New has the converted `OrdType`. Both carry the same `OrderID` (tag 37).

#### OrderID (Tag 37) Generation

The internal `orderId` (a signed 64-bit integer with session and counter bits) is transmitted on the FIX wire only as a decimal string — never as a raw binary integer. The FIX wire `OrderID` (tag 37) is the decimal string representation of the internal `orderId`. `ExecutionReportBuilder` converts the internal `orderId` to its decimal string form when constructing each `ExecutionReport` and `OrderCancelReject`. This value is stable across the lifetime of an order — cancel/replace operations retain the same `OrderID`.

`ExecID` (tag 17) is generated as a monotonically increasing decimal string by the session layer, unique across all sessions and restarts. The counter is persisted to ensure uniqueness across restarts. On a venue whose matching runs as a cluster the forms are those of "ExecID and trade ids", below.

#### ExecID and trade ids (T-0511, ADR 054 step 1)

A participant must treat both as opaque text and compare them as text. Neither is a number to parse or to order by.

**On a venue whose matching runs as a cluster** (ADR 041), the report of a matching event takes its ids from the identity of the event's output record, so that a log that is emptied or restored never gives one again:

| Id | Form | Where |
|---|---|---|
| `ExecID` | 20 characters of the URL-safe 64-character alphabet (`A`–`Z`, `a`–`z`, `0`–`9`, `-`, `_`): 10 for the low 60 bits of the shard's log incarnation, then 10 for the shard (4 bits) and the record's number (56 bits, of which the venue fills 48 today: a shard's `ExecID`s are unique for its first 2^48 records in an incarnation, about nine years at a million records a second). The same on a resend, in every process and after every restart | `ExecID (17)` on FIX 4.4 and FIX 5.0 SP2; `execId` (`char[20]`) on FIXP |
| A book trade's id | The trade's log incarnation and its 64-bit number (the fill id). In FIX, one text of 22 characters in the same alphabet: 11 for the incarnation, 11 for the number, each unsigned and most significant first. Equal only if both parts are. The same text for one trade on every interface | `TradeReportID (571)` on a FIX 4.4 `ExecutionReport`; `TrdMatchID (880)` on a FIX 5.0 SP2 `ExecutionReport` and on the drop copy's `TradeCaptureReport`; `MDEntryID (278)` on a trade print |
| A book trade's id, binary | The number as before, and the incarnation in a field of its own beside it | FIXP `ExecutionReport`: `tradeReportId` and `tradeIncarnation` (`uint64`, null with no trade or no incarnation; schema version 2). SBE market data `TradeReport`: `tradeId` and `tradeIncarnation` (`uint64`, 0 for none; schema version 4) |

**The reports that a gateway on a cluster makes itself** (a pre-trade rejection, an order status), which are in no log, have an `ExecID` of the form `<20 characters>.<n>` (T-0513, ADR 056): the 20 characters are the identity of the gateway's fence record in its first shard, written as a matching event's `ExecID` is, and `<n>` is a decimal count that starts at 1 at each start of the gateway. A fence record's identity never repeats, so these never repeat, and the full stop sets them apart from a matching event's `ExecID`, which has none.

**Elsewhere** (Topology A, and Topologies B and C until ADR 054's step 9), the ids are as before: an `ExecID` is a decimal number of at most 19 digits, so it never equals a 20-character one, and a trade id is the fill id's decimal. A reject's `ExecID` is `0`. RFQ's ids are not changed (ADR 048; they change with ADR 054's step 7). `ExecRefID (19)` on a bust or a correction is not changed (T-0537). The drop copy's `TradeReportID (571)` is its own counter, as before.

**When a matching shard has used up its command numbers** (2^39 − 1 commands, which a fill id holds; T-0535 widens it), it takes no more orders: a new order is rejected with `Text (58)` = `Order rejected: the matching shard takes no more orders (command range used up)`, and a cancel or a replace is answered with an `OrderCancelReject` whose text is `Request refused: the matching shard takes no more requests (command range used up)` (`CxlRejReason` = other).

#### A matching shard's output recording (T-0533, ADR 054 step 1)

On a venue whose matching runs as a cluster, each member records its shard's output in its own archive (Aeron Archive), beside the cluster's log. This is an interface between the venue's processes, not one for participants. Its readers: the aggregation replicas (T-0539), settlement in gateway 1 (T-0599), and audit in gateway 1 and the event feed (T-0524, [ADR 063](decisions/063-consumers-read-the-output.md)), each from a follower. The session processes and market data read the leader's live stream.

| | |
|---|---|
| Where | One Aeron recording in each member's archive: stream id 4200, a local (`aeron:ipc`) stream. A reader finds it by the stream id and the alias of its channel, and replays it through the member's archive control channel (the member's port block, `+5`). |
| Alias | `market-output-` and the log's first incarnation in 16 hex digits. A fork does not change it. A recording with another first incarnation is of another log. |
| Contents | The shard's output records, in order, each once, with none missing between two: one record to a frame, the bytes that the live output stream carries (the record header with the identity of T-0511, then the body). Every member's recording is the same sequence of bytes from its first record on. |
| First record | Record 1, or the record after the oldest snapshot from which the member could apply its log (a member that was seeded). A reader that asks for an earlier record is refused. |
| Retention | T-0524: with `market.cluster.output-retention` set, a member removes from the front of its recording, once a minute, the whole segment files last written longer ago, never the one being written; unset (the default), nothing. A member keeps its log from the entry of the recording's first record on (T-0520, below), so every record's entry can be read. |

**A reader's place** is a record's identity with what a reader needs to find it again: the log's first incarnation, the record's incarnation, shard, command number, count, record number, and the log position of its entry. A reader starts after a place, or at the recording's first record. To find its place it reads the recording from its start; there is no index.

**A reader stops, and delivers nothing more,** when:

| Reason | When |
|---|---|
| Ahead of a fork (R4) | At a fork's record (`OUT_INCARNATION` with a parent), the reader's last record, delivered or the place that it started after, has a log position past the fork's restore boundary. It has read output of the lost end of a log, or of the window between a restore and its fork. Also when the scan for the place passes the fork that follows the place's incarnation and has not found the place. An operator decides, and starts the consumer again at or after the fork's record. |
| Behind the recording (R8) | The place's record number is lower than the recording's first. |
| Not of this log | The place names another first incarnation, or an incarnation that the recording does not hold at that record number. |
| The recordings disagree | The recording holds another record with the place's number, in the place's incarnation. |
| Broken | Bytes that are not a record of this format version, a record that is not numbered one more than the one before it, or a record of an incarnation that does not follow from the one before it. |
| Unavailable | The member has no output recording, or its archive ended the replay (the member stopped, or its recorder is opening the recording again). The reader can go to another member with its place. |

A reader whose place is past the end of a member's recording waits: that member's recording may be behind the one that the reader read before.

**RFQ's output recording (T-0614, T-0617; ADR 066, ADR 067)** is recorded the same way by each `rfq-member` (shard 15, records up to 32 KiB, reassembled from fragments), and never pruned. Its readers, each from a follower by the same rules, and each from the first record kept: every RFQ gateway's response poller (its position a record number), audit (gateway 1, or a one-host `audit` role), settlement (gateway 1), the event feed (source `shard-15`), the `drop-copy` role, an orchestrated `market-data-primary` (RFQ's trade prints) and the aggregation replicas. A process that reads it and is not a gateway is given RFQ's cluster under `market.rfq.output.*`. A reader with a saved place first reads the context records up to it, then reads on from it by the rules below.

**T-0524 (ADR 063, section 1): the rules of the venue's consumers.** Audit and the event feed keep a place for each shard and each log (by the log's first incarnation): a new log starts at its first record; with no place, a reader starts at the first record kept and says so. Behind the kept output on every follower, the reader stops with the record it needs, the recording's first and how many are gone between. Ahead of a fork it stops, unless the operator lists the fork in `market.output.resume-after-fork` (`<shard>:<incarnation hex>`): audit then takes up at the fork's record, and the feed starts every shard again from its first record kept. Records of `PRICE_REFERENCE` (with session 0) are in the output since T-0524, for the feed; a reader that is not the feed passes them over.

**Audit's keys (T-0524).** JDBC: `market_trade_records` is unique by `(shard_id, log_incarnation, seq_no, record_n)`. A row of a cluster's output: its shard, incarnation, command number (`seq_no`) and count (`record_n`), with `record_no` and `log_position`; RFQ's rows are its output's, shard 15 (T-0617); a row of a queue (Topologies B and C's matching event log; before T-0617 also the RFQ journal, source 15): its source and queue index, with incarnation and count 0; a row fed by the pollers: no key. Each shard's place in each log is in `audit_output_places (shard_id, first_incarnation, incarnation, command_no, record_n, record_no, log_position, updated_at)`. Files: each CSV line ends `…,source,position,logIncarnation,count,recordNumber,logPosition` (the incarnation in hex; the four 0 for a queue's record), and a JSON line has the same four fields; the places are in `output-places`.

**Audit's best-execution keys (T-0617, ADR 067).** `market_rfq_best_execution` gains `log_incarnation`, `record_n`, `record_number` and `log_position`, and is unique by `(shard_id, log_incarnation, seq_no, record_n)` in place of `(shard_id, seq_no)` (Flyway `V25`; earlier rows of a queue get incarnation and count 0). A best-execution line of the audit files carries the same identity, and a line is a repeat by identity. RFQ's place is the output place `(15, first incarnation)` in `audit_output_places` or `output-places`; `audit_watermarks` row 15 and `position-15` are no longer written.

**The event feed's `trades` (T-0524).** Record version 4: `eventId` (the field a reader drops repeats by) in place of `eventSeqNo` and `rfqEventSeqNo`, with its parts `incarnation` (hex), `shard`, `commandNo` and `n`. A cluster's record: `<incarnation hex>:<shard>:<command number>:<n>`; a queue's: `q:0:<event-log index>`. An RFQ leg (T-0617): `<incarnation hex>:15:<command number>:<n>`, from RFQ's output (the `q:15:<journal index>` form is gone). The key is the instrument, as before (ADR 037, rule 5).

#### A matching shard's log entry and the client block (T-0520 and T-0543, ADR 054 steps 2 and 3)

On a venue whose matching runs as a cluster, each request of a gateway is one entry in the shard's log. This is an interface between the venue's processes, not one for participants. The layouts are `ClusterProtocol`'s (market-cluster) and `ClientBlock`'s (market-api); ADR 041, "The client block in the log entry", has the reasons. All integers are little-endian.

**An entry** is a 28-byte header and a body, at most 2,048 bytes together (T-0543 made the header 28 bytes from 20, and the format version 3):

| Offset | Field | |
|---:|---|---|
| 0 | kind | int: the format version (4 since T-0522; 3 before) in its high byte, then the kind |
| 4 | producer id | int: the gateway or admin process that sent it |
| 8 | producer epoch | int: the epoch that the shard gave the producer (`OPEN_EPOCH`, below); 0 in an entry that is not numbered |
| 12 | request number | long: for each producer and epoch, from 1, with no gaps |
| 20 | client sequence | long: the number of the client's message that the request came from (FIX `MsgSeqNum`, or FIXP's sequence number), or 0 for a request that the gateway made itself. No member reads it |
| 28 | body | by kind |

| Kind | Body |
|---|---|
| `COMMAND` (1) | The SBE `MatchingCommand`, 164 bytes with no SBE header. **For a new order and for a gateway's replace, a client block follows.** Any other command has no block |
| `SUSPENDED` (12) | A client block alone: an order that entered suspended (`ExecInst` S). The matching engine never sees it. The service writes one output record for it, of kind `OUT_SUSPENDED` (6), which is a record header with no body |
| `SUSPENDED_END` (13) | The end of a suspended order (T-0543): its order id (long), the reason (int: 1 its expiry, 2 its client's cancel), and the `ClOrdID` of the client's cancel as a 16-bit length and that many bytes (at most 64; none for an expiry). One output record of kind `OUT_SUSPENDED_END` (7), a header alone |
| `OPEN_EPOCH` (14) | A producer asks for its epoch (T-0543, ADR 056): a token (long). Not numbered. The shard gives the producer an epoch that its log has never given it (the higher of its last one plus one and the log's time in seconds since 2026-01-01), and from this entry on refuses every request of the producer in another epoch. One output record, **the fence record**, of kind `OUT_FENCE` (8): the producer id and the epoch (ints). The answer to the producer has the epoch, the token and the fence record's number |
| `SESSION_LOGON` (15), `SESSION_LOGOFF` (16) | A session logged on or off at the gateway (T-0543): its number in the gateway's commands (int), then its `SenderCompID` as a 16-bit length and that many bytes (at most 64). One output record of kind `OUT_SESSION` (9), a header alone |
| `ALIVE` (17) | A gateway that has sent the shard nothing for `market.session.alive-interval` says that it is there (T-0543): no body. One output record of kind `OUT_ALIVE` (10), a header alone |
| others | As before: a collar change, a fork (not numbered since T-0543), a move's entries (ADR 041). The `FENCE` request (7) is gone: `OPEN_EPOCH` is the fence |

**The client block** is the order as the gateway accepted it, at most 1,856 bytes (1,864 before T-0543, whose header is 8 bytes longer). The service never reads it:

| Offset | Field | |
|---:|---|---|
| 0 | version | short: 2 (T-0543: the counted value, and the replace's type) |
| 2 | type | short: 1 an order that has a command, 2 a suspended order, 4 an order as it is after a replace, behind the replace's command. 3 is not used |
| 4 | length | int: the whole block |
| 8 | order id | long |
| 16 | instrument, session, side, order type, time in force | five ints, as the venue holds them (`OrderContext`) |
| 36 | price, quantity, display quantity, minimum quantity | four longs |
| 68 | account id, firm id | two ints |
| 76 | expiry time, receipt time, stop price | three longs |
| 100 | peg type | byte, then three bytes of zero |
| 104 | peg offset | int |
| 108 | peg limit price | long |
| 116 | `ExecInst` | int: the flags (`ExecInstFlags`) |
| 120 | counted | long: the value that the gateway counted against the session's open exposure for the order, or 0 if no open-exposure limit applies (T-0543). The price behind it, for a market or pegged order, is not in the order |
| 128 | the texts | `ClOrdID`, the expiry date, the account, `SenderCompID`, and `ExecInst` as sent |

A text is a 16-bit length and that many bytes, one byte for each character as the order-entry decoder gave it, read back as ISO-8859-1. A byte of 0x80 or more that the decoder could not read as ASCII is `?` in the block. A text that the order does not have has the length 65,535 and no bytes. A text has no limit of its own, and a block is never cut.

- **What a text can hold today:** the FIX 4.4 and SP2 decoders keep 64 characters of each of these fields and drop the rest without saying so, before the block is made (T-0508), and FIXP's fields are fixed (`ClOrdID` 20). The block holds what they pass.
- **An order whose block would be longer than 1,856 bytes is rejected,** and nothing of it is stored or sent: `ExecutionReport` with `ExecType (150)` = `8`, `Text (58)` = `Order's text fields are too long together: with its other fields an order holds at most 1856 bytes`, and `OrdRejReason (103)` from the cause `ORDER_TOO_LONG` (99 unless `market.session.reject-codes` says otherwise; ADR 021). No order can reach the limit with today's decoders.
- **A new order and a gateway's replace have a block.** A cancel's entry is its command, with the command's 64-byte `ClOrdID`, which since T-0543 is the cancel's own `ClOrdID` for a client's cancel (it was empty) and empty for a cancel that the gateway makes itself (an expiry, cancel on disconnect, a mass cancel's legs).
- **A replace's block (T-0543)** is the order as the gateway holds it after the replace, whole, with the replace's own `ClOrdID`: a replace that names no peg field keeps the order's peg values in it, the account is the replace's or else the order's, and `ExecInst` as sent is the replace's own text, only where a replace may change `ExecInst` (else the block has the applied flags and no text). **A replace whose block would be longer than 1,856 bytes is refused** before any check counts it: `OrderCancelReject` with `CxlRejReason (102)` = `99` and the same text as for an order.
- **Lengths:** the service reads no message that is shorter than a header, or whose body is shorter than its kind's fixed part (a block, when there is one, is at least 138 bytes), or that is longer than 2,048 bytes, or whose block alone, in a `SUSPENDED` entry, is longer than 1,856 bytes, or, for an alive entry or a request for an epoch, of any other length than its own, or, for a suspended order's end, of another length than its `ClOrdID` says (T-0543). A numbered request of such a length is acknowledged `REFUSED` and changes nothing but its producer's mark and the command number; any other is dropped. The values inside an entry are not checked.

**Reading a record's entry.** `OutputRecordingReader.openWithBlocks` reads a member's output recording as above and gives, with each record, what the member's log holds at the record's position: the entry's kind, its producer id and epoch, its time in the log, the client's sequence number, a session entry's session, a suspended end's order and reason (T-0543), and its client block (none for an entry that has no block). It needs the id of the log's recording in the member's archive, which the cluster's recording log names.

**The reader stops** (`ClientBlockException`, whose message names the shard, the log position and the record's identity) at:

| Reason | When |
|---|---|
| Unknown version, unknown type | The block's version is not 2, or its type is not 1, 2 or 4 |
| Other format | The entry is of another format version of the cluster's protocol |
| Bad length | The block's length disagrees with its entry's, or its texts with its length; a session entry or a suspended order's end is not of its length |
| Not an entry | No request of a client ends at the record's position |
| Before the kept log | The record's position is before the start of the log that the member has kept |

**What a member keeps.** A member that prunes its log (`market.cluster.log-prune-interval`) removes nothing from the entry of its recording's first record on, and nothing after the snapshot that T-0533's rule pins. Until the recording itself has a retention time (`market.cluster.output-retention`, T-0524), a member whose recording starts with its log frees nothing by pruning.

#### ExecutionReportBuilder: SBE-to-FIX Translation

`ExecutionReportBuilder` performs the following translations when converting a `MatchingEvent` into a FIX `ExecutionReport`:

1. **ExecType mapping:** SBE numeric values are translated to FIX 4.4 wire values — `1` (PartialFill) and `2` (Fill) both become `F` (Trade); SBE `3` (Cancelled) becomes FIX `4`; SBE `4` (Rejected) becomes FIX `8`; SBE `6` (Expired) becomes `C`. Only `0` (New) and `5` (Replace) have identical SBE and FIX 4.4 wire values.
2. **OrdStatus derivation:** `OrdStatus` is derived from `leavesQty` and `execType` — not copied from the SBE event. If `leavesQty > 0` and the event is a fill, `OrdStatus=1` (Partially Filled); if `leavesQty = 0` and the event is a fill, `OrdStatus=2` (Filled).
3. **OrderID/ExecID assignment:** Internal `orderId` is converted to decimal string for tag 37; `ExecID` is made from the event's output record on a cluster, and from the session layer's monotonic counter elsewhere ("ExecID and trade ids", above).
4. **AvgPx computation:** `OrderContext.cumNotional / OrderContext.cumQty`, where `cumNotional` is a 128-bit sum, rounded half up to the price scale (10⁻⁹); never carried on the matching wire format.
5. **OrderContext enrichment:** `ClOrdID`, `Symbol`, `Side`, `Account`, and other session-level fields are read from `OrderContext` — not from the `MatchingEvent`.

#### TradeCaptureReport (MsgType=AE) — Drop Copy

Sent to drop copy sessions (port C) for every fill of the order book and every RFQ trade (T-0307). Each report describes a single trade with both counterparty sides. See [../features/017-drop-copy/design.md](../features/017-drop-copy/design.md) for the full design.

| Tag | Name | Notes |
|-----|------|-------|
| 571 | TradeReportID | Server-assigned unique report identifier, the same for every recipient and every time the report is sent (T-0606, ADR 064; Feature 017 Rule DC-13). It is not a counter and does not rise one by one: on a matching cluster it is the first leg's `ExecID` (made from that fill record's identity), off a cluster the fill id, and for an RFQ trade (off a cluster) `R` and the trade id. A client drops a repeat by it. Not the trade's id: that is TrdMatchID (880) |
| 487 | TradeReportTransType | 0=New (normal fill), 1=Cancel (trade bust), 2=Replace (trade correction). **Note:** when `TradeReportTransType=1 (Cancel)` or `2 (Replace)`, the `OrigTradeReportID` (tag 572) carrying the original `TradeReportID` must be included in the report to identify which trade is being corrected. |
| 828 | TrdType | 0=Regular Trade, on every report (T-0307) |
| 829 | TrdSubType | T-0307 (ADR 049 §6): a venue-defined value for the trade's mechanism: `market.drop-copy.trd-sub-type.order-book` (default 1) for an order-book trade, `market.drop-copy.trd-sub-type.rfq` (default 2) for an RFQ trade. A setting of `-1` leaves the tag off |
| 880 | TrdMatchID | T-0307: the id both sides of the trade share: an order-book trade's id, or an RFQ trade's trade id. Omitted when it is 0 (an auction fill). T-0511: an order-book trade's id is the fill id's decimal, or, on a cluster, the 22 characters that the trade's `ExecutionReport`s carry ("ExecID and trade ids") |
| 527 | SecondaryExecID | T-0307: RFQ reports only: the trade id, as on both of the trade's ExecutionReports |
| 55 | Symbol | Instrument symbol |
| 32 | LastQty | Fill quantity |
| 31 | LastPx | Fill price |
| 75 | TradeDate | Date of the trade (YYYYMMDD) |
| 60 | TransactTime | Timestamp of the fill: T-0606, the fill record's execution time converted to venue time (`market.clock.*`). It is the time of the execution, not of the ExecutionReport, so the two can differ by the gateway's delay |
| 17 | ExecID | Execution identity from the matching layer. T-0606: the first leg's `ExecID`, as on its ExecutionReport (the same text as 571); off a cluster the fill id |
| 552 | NoSides | Always 2 (buy side and sell side) |
| 97 | PossResend | T-0606: `Y` on a report that may be a repeat (see "Recovery on a drop-copy session"); left off otherwise |
| 568 | TradeRequestID | T-0606: on the reports a TradeCaptureReportRequest asked for, its id |
| 912 | LastRptRequested | T-0606: `Y` on the last report of a request's snapshot |

**NoSides repeating group** (two entries per report):

| Tag | Name | Notes |
|-----|------|-------|
| 54 | Side | 1=Buy, 2=Sell |
| 37 | OrderID | Server-assigned order identity. An RFQ trade's sides: `R<n>-1` (the requester's) and `R<n>-2` (the dealer's), `R<n>` the RFQ's venue id, as on their ExecutionReports |
| 11 | ClOrdID | Client-assigned order identity. An RFQ trade's sides: as on their ExecutionReports (the requester's QuoteRespID, or its QuoteReqID under AUTO_BEST; the dealer's QuoteID) |
| 1 | Account | Client account (omitted if not set). T-0606: the registered account's name, looked up by the fill's account id; an account that is not registered is not sent |
| 14 | CumQty | Cumulative filled quantity for this order |
| 151 | LeavesQty | Remaining open quantity |
| 39 | OrdStatus | 1=Partially Filled, 2=Filled |

`CumQty` (14), `LeavesQty` (151) and `OrdStatus` (39) are listed by Feature 017 but have never been sent (noted on T-0412).

An RFQ trade's report (T-0307) is one per trade, the requester's side as the aggressor: TransactTime
(60) is the time the trade executed (the venue time logged with the executing RFQ command), and each
side's Account (1) the one its QuoteRequest or Quote named. It goes to both firms' drop-copy
sessions, as a fill's does. Under the RFQ's `ANONYMOUS` disclosure model (T-0313, "Who is named")
each firm's copy leaves out the other side's ClOrdID (11) and Account (1); its OrderID and Side stay.
A drop-copy session with no firm (firm 0, shared by every session outside `market.firms`) gets
neither side's. On a matching cluster a drop-copy session of firm 0 is refused at Logon (T-0606, ADR 064).
A trade journaled before T-0313 is copied that way too, since its legs name no one.

**Where drop copy runs (T-0606, ADR 064).** On a matching cluster, port C is the `drop-copy` role's, not
a gateway's: each instance serves one partition of firms, two instances a partition, and either serves,
so a client is given both addresses. A session whose firm is not its partition's, or of firm 0, is
refused at Logon. An instance accepts Logons only once it has read every shard's output up to its end.
Off a matching cluster drop copy stays in the session process.

**Sessions not logged on (T-0606, Feature 017 Rule DC-7).** There is no queue and no message store.
The venue keeps the reports of the last `market.drop-copy.replay-days` trading dates (default 2) in a
window, and a session that was not logged on gets them at its next Logon: by its default subscription,
or by a TradeCaptureReportRequest. Before T-0606 reports queued for each configured session from
start-up (`market.drop-copy.queue-size`, now retired). This holds for both mechanisms.

**Recovery on a drop-copy session (T-0606, ADR 064 section 4).** `market.drop-copy.recovery` is
`subscription` (sequence-number recovery, `sequence`, is T-0611):

- **At Logon** the session starts at 1 (`ResetSeqNumFlag=Y` is accepted). A ResendRequest is not
  answered with the earlier messages. The venue sends a **News (35=B)** whose text says what the default
  subscription covers and the earliest trading date kept, and that a TradeCaptureReportRequest with `TradeDate (75)`
  of that date recovers
  anything since then. Then the **default subscription**: every report whose `TradeDate` is its
  instrument's current trading date or later (`market.drop-copy.default-subscription`: `current-date`, the
  default, or `none`), then every report as it is read.
- **TradeCaptureReportRequest (35=AD)** is the one application message a drop-copy session may send.
  `TradeRequestType (569)` must be 0 (all trades); its start is the `TransactTime` or `TradeDate` in its
  `NoDates` group, or the window's start without one, moved back by `market.drop-copy.recovery-margin`
  (default 1 minute) and held at the window's start. `SubscriptionRequestType (263)` 0 is a snapshot of the
  reports read so far from the start; 1 is the snapshot and the updates, every later report tagged with the
  request's `TradeRequestID (568)` until a request of type 2 with that id ends the tagging (the live
  reports go on). A new request replaces the last. Other request types and filters are refused.
- **TradeCaptureReportRequestAck (35=AQ)** answers it: accepted, with the number of reports in the
  snapshot, or rejected with a text naming the earliest trading date kept (and that a request with that `TradeDate`
  recovers every report kept) when the start is older than
  the window. The snapshot's reports carry its 568, and the last one `LastRptRequested (912)=Y`.
- **`PossResend (97)=Y`** marks a report whose execution time is before the session's Logon, or the
  request that asked for it, plus `market.drop-copy.resend-margin` (default 1 second), both in real time.
  Such a report may already have been sent, by the other instance or by this one before a restart. Later
  reports are not marked. A report's 571 and 17 are always the same, so a client drops a repeat by 571.
- **A slow session** loses nothing until its next report leaves the window; it is then sent a Logout whose
  text says how many reports it was behind and the earliest date kept.

### Binary Order Entry over FIXP (Feature 042)

The binary order-entry protocol: FIXP 1.1 as the session layer, the venue's SBE schema for the
application messages. The rules are in
[../features/042-binary-order-entry/](../features/042-binary-order-entry/) (requirements, design §2
to §5); ADR 050 gives the choice. Off by default; `market.order-entry.fixp.*` switches it on, on
a port of its own (T-0439).

**Framing.** Each message is a Simple Open Framing Header (`uint32` message length including the
header, `uint16` encoding type `0xEB50`, both big-endian), the SBE message header (`blockLength`,
`templateId`, `schemaId`, `version`, each `uint16` little-endian) and the body. The schema id tells
the two schemas apart: **2748** is the FIX Trading Community's published FIXP 1.1 session schema
(Negotiate, Establish, Sequence, Retransmission, Terminate and the rest, unchanged), **300** the
venue's application schema below (`market-session/src/main/resources/sbe/oe-sbe-v1.xml`, version
1, little-endian).

**Conventions of schema 300.**

- Enumerations are single `char` fields with FIX 4.4's values (Side `1`, OrdType `2`, ExecType `F`,
  ...). A `char` field is absent when 0; a byte that is not a printable character is no valid value.
- A request without a field FIX 4.4's dictionary requires (ClOrdID; Side on templates 1 to 3; OrdType
  on 1 and 3; MassCancelRequestType on 4) is refused with a BusinessMessageReject, reason 5, naming
  the field. On FIX the venue does not check an application message's body against the dictionary: a
  mass cancel with no type is refused as below ("Mass cancels").
- Strings are fixed-length `char` arrays, ending at the first 0 or at their length: ClOrdID,
  OrigClOrdID, ExecID, OrderID as text, MassStatusReqID `char[20]`; Account, Symbol,
  SecurityType `char[16]`; SecurityID `char[12]`; ExpireDate, MaturityDate, IssueDate
  (`YYYYMMDD`) `char[8]`; ExpireTime (`YYYYMMDD-HH:MM:SS[.sss]`) `char[21]`. An empty array is absent.
- ExecInst is `char[8]`, one FIX 4.4 ExecInst value per character, without the spaces FIX puts
  between them.
- Prices (`PriceNULL`) are an `int64` mantissa with the constant exponent -9 (ADR 046), null
  `INT64_MIN`. Quantities are `int64` whole units; an optional one is null at `INT64_MIN`. Optional
  `int32`, `uint16` and `uint64` fields take SBE's default null values.
- Times are `uint64` nanoseconds since the epoch.
- Text (58) is the last field, a `uint16` length (at most 4,000) and ASCII characters.
- Every outbound message starts with the venue's header: `seqNum` (`uint64`), the message's number
  in the Recoverable flow; `sendingTimeEpochNs` (`uint64`); `possRetrans` (`uint8`, 1 on a
  retransmitted copy). Inbound messages carry none: the Idempotent flow numbers them implicitly.

**Inbound (client to venue).**

| Template | Message | Fields, in order (FIX tag) |
|----------|---------|----------------------------|
| 1 | NewOrderSingle (35=D) | clOrdId 11, account 1, symbol 55, securityId 48, securityIdSource 22, side 54, ordType 40, timeInForce 59, price 44, stopPx 99, orderQty 38, maxFloor 111, minQty 110, execInst 18, pegPriceType 1094, pegOffsetValue 211 (`int32` ticks), pegLimitPrice 1096, expireDate 432, expireTime 126, handlInst 21 |
| 2 | OrderCancelRequest (35=F) | clOrdId 11, origClOrdId 41, orderId 37 (`uint64`, not read), symbol 55, securityId 48, securityIdSource 22, side 54 |
| 3 | OrderCancelReplaceRequest (35=G) | clOrdId 11, origClOrdId 41, orderId 37 (not read), then template 1's fields from account on |
| 4 | OrderMassCancelRequest (35=q) | clOrdId 11, massCancelRequestType 530, symbol 55, securityId 48, securityIdSource 22 |

**Outbound (venue to client)**, each after the venue's header.

| Template | Message | Fields, in order (FIX tag) |
|----------|---------|----------------------------|
| 10 | ExecutionReport (35=8), every ExecType | orderId 37 (`uint64`), clOrdId 11, origClOrdId 41, massStatusReqId 584, execId 17, execRefId 19 (`uint64`), execType 150, ordStatus 39, ordRejReason 103 (`uint16`), account 1, symbol 55, securityId 48, securityIdSource 22, securityType 167, maturityDate 541, issueDate 225, couponRate 223 (a price), side 54, orderQty 38, ordType 40, price 44, stopPx 99, pegOffsetValue 211, timeInForce 59, expireDate 432, execInst 18, lastQty 32, lastPx 31, leavesQty 151, cumQty 14, avgPx 6, transactTime 60, tradeReportId 571 (`uint64`), pegPriceType 1094, pegLimitPrice 1096, handlInst 21, text 58 |
| 11 | OrderCancelReject (35=9) | orderId 37 (text: the order's id, or `NONE`), clOrdId 11, origClOrdId 41, ordStatus 39, cxlRejResponseTo 434, cxlRejReason 102 (`uint16`), text 58 |
| 12 | OrderMassCancelReport (35=r) | orderId 37 (text, `NONE`), clOrdId 11, massCancelRequestType 530, massCancelResponse 531, massCancelRejectReason 532 (`uint16`), totalAffectedOrders 533 (`int32`), symbol 55, transactTime 60, text 58 |
| 13 | BusinessMessageReject (35=j) | refSeqNum 45 (the refused message's FIXP number), refMsgType 372 (its template id), businessRejectReason 380 (`uint8`), businessRejectRefId 379 (`char[20]`), text 58 |

**The same values as FIX.** An ExecutionReport carries exactly the fields the FIX 4.4
ExecutionReport carries for the same report, with the same values; a field FIX leaves out is null
(the order's details, from orderQty to execInst and transactTime, pegPriceType, pegLimitPrice and
handlInst, only on a report that has them; lastQty and lastPx only on a fill; the instrument's
reference fields only with a symbol). A request is validated as its FIX counterpart is and gets the
same reject (an ExecutionReport rejected, an OrderCancelReject, or a BusinessMessageReject with
reason 5 for a cancel or replace without its ClOrdID or OrigClOrdID); a template that is not a
request gets a BusinessMessageReject, reason 3, `Unsupported message type`; a request the venue's
catalog does not enable (a mass cancel without `MASS_OPERATIONS.MASS_CANCEL`) a BusinessMessageReject,
reason 3, with the catalog's text. The throttle's rejects are the type's FIX counterpart, referring
to the request (Feature 027, Feature 042 THR-2). Where the encodings differ is design §5.3.

### Human-Readable Codec Format (TextCodec)

When the text codec is active, commands and events are encoded as pipe-delimited `key=value` pairs, one message per line. Numbers are decimal integers; prices are fixed-point × 10⁹ (e.g. 123.00 → `123000000000`); symbolic enums (side, orderType, execType) are human-readable text names.

#### MatchingCommand Field Mapping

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

#### MatchingEvent Field Mapping

| `type=` value | Fields | Notes |
|---------------|--------|-------|
| `ExecReport` | `type`, `orderId`, `execType`, `lastPx`, `lastQty`, `leavesQty`, `cumQty` | `lastPx=0`, `lastQty=0` for non-fill events (New, Cancelled, Rejected, Replace) |
| `BookChanged` | `type`, `instId`, `bidPx{N}`, `bidQty{N}`, `bidOrdCnt{N}`, `askPx{N}`, `askQty{N}`, `askOrdCnt{N}` | One triple per configured depth level; N=1 is the best level; omitted if no liquidity on that side; `bidOrdCnt{N}` and `askOrdCnt{N}` fields present only when ORDER_COUNT field group is enabled |
| `PriceReference` | `type`, `instId`, `bestBidPx`, `bestAskPx` | `bestBidPx=0` if no bid; `bestAskPx=0` if no ask |

**Enum values:**

| Field | Values |
|-------|--------|
| `execType` | `New`, `PartialFill`, `Fill`, `Cancelled`, `Rejected`, `Replace`, `Expired` |

#### Examples

```
# NewOrder — limit buy
type=NewOrder|instId=1|orderId=281474976710656|side=B|orderType=Limit|acct=42|px=123000000000|stopPx=0|qty=100

# NewOrder — market sell (no price)
type=NewOrder|instId=1|orderId=281474976710657|side=S|orderType=Market|acct=42|px=0|stopPx=0|qty=50

# Cancel
type=Cancel|instId=1|orderId=281474976710656

# CancelReplace — price change only
type=CancelReplace|instId=1|orderId=281474976710656|side=B|px=124000000000|qty=100

# CancelAll — session disconnect
type=CancelAll|sessId=1

# ExecReport — acknowledged (New)
type=ExecReport|orderId=281474976710656|execType=New|lastPx=0|lastQty=0|leavesQty=100|cumQty=0

# ExecReport — partial fill
type=ExecReport|orderId=281474976710656|execType=PartialFill|lastPx=123000000000|lastQty=40|leavesQty=60|cumQty=40

# ExecReport — cancelled
type=ExecReport|orderId=281474976710656|execType=Cancelled|lastPx=0|lastQty=0|leavesQty=0|cumQty=40

# BookChanged — depth=2
type=BookChanged|instId=1|bidPx1=123000000000|bidQty1=500|bidPx2=122900000000|bidQty2=200|askPx1=123100000000|askQty1=300|askPx2=123200000000|askQty2=150

# PriceReference
type=PriceReference|instId=1|bestBidPx=123000000000|bestAskPx=123100000000
```

#### RfqCommand Field Mapping

| `type=` value | Fields | Notes |
|---------------|--------|-------|
| `QuoteRequest` | `type`, `sessId`, `side`, `rfqId`, `instId`, `qty` | `side`: the requested side (`Buy`, `Sell`, `TwoWay`); `qty` is the requested quantity |
| `Quote` | `type`, `sessId`, `rfqId`, `quoteId`, `instId`, `bidPx`, `askPx`, `bidQty`, `askQty` | Unused price/qty fields are `0`; one-sided quotes set unused side to `0` |
| `QuoteCancel` | `type`, `sessId`, `rfqId`, `quoteId` | `quoteId=0` cancels the entire RFQ session; non-zero cancels a specific quote |
| `QuoteResponse` | `type`, `sessId`, `rfqId`, `quoteId`, `side`, `px`, `qty` | `px=0` for non-counter responses (HIT_LIFT, PASS); `qty=0` for PASS |
| `TimerExpiry` | `type`, `rfqId`, `quoteId`, `timerType` | Synthetic command; `quoteId=0` for window expiry; non-zero for per-quote expiry |

**Enum values:**

| Field | Values |
|-------|--------|
| `side` | `Buy`, `Sell`, `TwoWay` |
| `timerType` | `WindowExpired`, `QuoteExpired` |

#### RfqEvent Field Mapping

| `type=` value | Fields | Notes |
|---------------|--------|-------|
| `DEALER_INVITED` | `type`, `targSessId`, `rfqId`, `instId`, `side`, `qty` | Sent to each eligible dealer; `side` is the requested side |
| `QuoteStatusUpdate` | `type`, `targSessId`, `rfqId`, `quoteId`, `status` | `status=0` accepted; `status=5` rejected; sent to the quoting dealer |
| `QuotePresented` | `type`, `targSessId`, `rfqId`, `quoteId`, `side`, `px`, `qty` | One event per presented quote; sent to requester; `px` is fixed-point × 10⁹ |
| `TradeExecuted` | `type`, `targSessId`, `rfqId`, `quoteId`, `side`, `px`, `qty` | Sent to both requester and winning dealer; `px` is the executed price |
| `RfqCancelled` | `type`, `targSessId`, `rfqId`, `status` | `status` encodes cancellation reason code; 0 if none |
| `QuoteExpired` | `type`, `targSessId`, `rfqId`, `quoteId` | `quoteId=0` for session-level expiry (all dealers terminal); non-zero for per-quote `ValidUntilTime` expiry |

**Enum values:**

| Field | Values |
|-------|--------|
| `side` | `Buy`, `Sell` |

#### RFQ Examples

```
# QuoteRequest — requester buys 1000 units of instrument 5
type=QuoteRequest|sessId=1|side=Buy|rfqId=9000000001|instId=5|qty=1000

# Quote — dealer submits two-sided quote
type=Quote|sessId=2|rfqId=9000000001|quoteId=8000000001|instId=5|bidPx=122900000000|bidQty=1000|askPx=123100000000|askQty=1000

# QuoteCancel — dealer withdraws their quote
type=QuoteCancel|sessId=2|rfqId=9000000001|quoteId=8000000001

# QuoteResponse — requester accepts a quote (HIT_LIFT)
type=QuoteResponse|sessId=1|rfqId=9000000001|quoteId=8000000001|side=Buy|px=0|qty=0

# QuoteResponse — requester counters a quote
type=QuoteResponse|sessId=1|rfqId=9000000001|quoteId=8000000001|side=Buy|px=123000000000|qty=1000

# TimerExpiry — window timer fired
type=TimerExpiry|rfqId=9000000001|quoteId=0|timerType=WindowExpired

# DEALER_INVITED — RFQ engine notifies dealer
type=DEALER_INVITED|targSessId=2|rfqId=9000000001|instId=5|side=Buy|qty=1000

# QuoteStatusUpdate — quote accepted
type=QuoteStatusUpdate|targSessId=2|rfqId=9000000001|quoteId=8000000001|status=0

# QuotePresented — requester sees a quote
type=QuotePresented|targSessId=1|rfqId=9000000001|quoteId=8000000001|side=Buy|px=123100000000|qty=1000

# TradeExecuted — both sides notified
type=TradeExecuted|targSessId=1|rfqId=9000000001|quoteId=8000000001|side=Buy|px=123100000000|qty=1000

# RfqCancelled — session-level cancellation
type=RfqCancelled|targSessId=1|rfqId=9000000001|status=0
```

---

## 3. Protocol Interactions

### FIX Session Behaviour Notes

**Heartbeat timeout:** Session-level heartbeat miss threshold and disconnection threshold are governed by QuickFIX/J default behaviour: after `HeartBtInt + tolerance` seconds (default tolerance: 10% or 10s, whichever is larger) without a message, the session sends a `TestRequest`; if no `Heartbeat` response arrives within the same window, the session is disconnected. These thresholds are not overridden by application config in v1.

**Order entry on a matching cluster: after a gateway is lost or restarted (T-0513, ADR 056).** On a
venue whose matching runs as a cluster (ADR 041), the order-entry process (the gateway) keeps no FIX
session state across its own start. This holds after a crash, after a takeover by the spare, and
after a planned restart (until T-0531 hands sessions over). Topologies A, B and C are not changed:
a session there keeps its numbers, its offline session and its resend.

- **The client must ask for a sequence reset.** A session's first Logon to a gateway since that
  gateway started must be at `MsgSeqNum (34)` = 1, which a Logon with `ResetSeqNumFlag (141)=Y`
  has. Any other Logon (one with the flag and another number than 1 too) is answered with a
  `Logout (35=5)` and the connection is closed. A client whose engine or operator does not send
  the reset stays out until one does. The venue never starts a reset itself here.

  | `Text (58)` of the Logout | When |
  |---|---|
  | `This gateway has started since your last session: log on with ResetSeqNumFlag(141)=Y and MsgSeqNum(34)=1` | the session's first Logon since the gateway started is not at `MsgSeqNum` 1 |
  | `The reports that wait for this session cannot be fetched now: log on again shortly` | the reports that wait for the session could not be fetched within 5 seconds of the Logon (no aggregation replica answered). Nothing of the session has changed: log on again, the same way |
  | `A report could not be sent on this session: log on again to receive your reports` | a logged-on session did not take a report (ten seconds of back-pressure on its connection, for one). The session is logged out, and its reports are sent at its next Logon |
  | `The reports that wait for this session were not all sent: log on again` | the session was logged on, and the reports that waited for it could not all be sent to it (it came in on a second connection while its first Logon was held, or it ended while they were sent). They are sent at its next Logon |
  | `More reports arrived for this session during its Logon than are held: log on again` | more than 100,000 reports of the session's orders arrived while its Logon was under way |
  | `Session <CompID> is served by gateway <N>, not by this gateway (<M>): log on to gateway <N>` | T-0522 (ADR 057 section 5): the session is assigned to another gateway. A FIXP `Negotiate` is refused the same way, with a `NegotiationReject` (`Unspecified`) whose reason is `Session <CompID> is served by gateway <N>, not by this gateway (<M>): negotiate with gateway <N>` |

- **The session's reports arrive again after the Logon.** After a first Logon the venue sends every
  report of the session's orders from at least 30 seconds before the gateway was lost
  (`market.aggregation.report-hold`), however long the gateway was away, in their original order,
  each with its original `ExecID (17)`. Those that the gateway before may already have sent are
  marked `PossResend (97)=Y`; those made after it was lost are not marked. They are new messages
  with new sequence numbers, not a resend: `PossDupFlag (43)` is not set. A client drops a repeat
  by its `ExecID`.
  - A report sent again is the report as it was: its quantities, average price, terms and
    `OrigClOrdID (41)` are those right after its event. The `Text (58)` of a cancel that the venue
    made (cancel on disconnect, an expiry) is not sent again.
  - The engine's refusal of a client's cancel or replace is sent again as an
    `OrderCancelReject (35=9)`, marked `PossResend=Y`. It has no `ExecID`: a client knows the
    repeat by the request's `ClOrdID (11)`. Its `OrigClOrdID` is the order's `ClOrdID` at that
    time, which differs from the first one's only when the request named the `ClOrdID` of a
    replace that the engine had refused.
  - **Not sent again:** a report that had not arrived and is older than the 30 seconds; an answer
    that the gateway made itself and that had not arrived (a pre-trade rejection, an answer to an
    `OrderStatusRequest`): the client asks again; the engine's refusal of a cancel or a replace
    that reached matching after its order had closed, and a bust of a fill of an order that had
    closed (T-0545).
- **The venue sends no `ResendRequest (35=2)`** for the client's requests after a gateway loss, and
  never asks the client to send a request again. A client that got no answer for a request sends
  it again by itself:
  - a `ClOrdID` that the venue knows (an open order's, one that an order had before a replace, a
    cancel's own, or a closed order's for `market.aggregation.clordid-retention`, 10 minutes) is
    refused as a duplicate (Rule D-1, Feature 005), and is not sent to matching
    again;
  - a `ClOrdID` that is in no log is a new request: the first one reached no log and does not
    exist. So is one whose order closed more than the retention before, and one with a byte above
    0x7F (the decoder's side of that is T-0508).
- **While logged off from a running gateway,** a participant's reports are not kept in an offline
  FIX session on a cluster. They are sent at its next Logon as new messages, in order, not marked
  (not `PossResend`, not `PossDupFlag`), and not as the answer to a `ResendRequest`. A later Logon
  to the same running gateway continues the session's numbers without a reset, and that
  gateway's store answers the client's own resend requests. A shard's day end drops the reports
  that a logged-off participant had not collected, as the daily reset does elsewhere.
- **An `ExecID` that the gateway makes itself** (a pre-trade rejection, an order status) is
  `<20 characters>.<n>`: the identity of the gateway's fence record, a full stop, and a count from
  1. It has a full stop, which the `ExecID` of a matching event's report never has, so the two
  never meet ("ExecID and trade ids").
- **Also to know:** after a matching shard's log is restored, its gateways stop and their sessions
  reset in the same way. An `OrderID` that the old gateway showed only in a refusal of its own,
  for a request that reached no log, can be given to another order by its successor. A mass
  cancel that the gateway had only partly sent to the shards stays partial: the client sees the
  orders that are still open, and sends a new one.
- **FIXP sessions** follow the same rule at a gateway's start: the session's store is not
  continued, the client negotiates again, and the session's store then holds the reports that the
  gateway before may not have delivered.

**Order-entry dialect at Logon (T-0181, Feature 040):** with `OE_DIALECT_NEGOTIATION` in
`market.features.session-layer`, each order-entry Logon is resolved to its dialect
(`market.oe-fix.dialects.<SenderCompID>`, else `market.oe-fix.default-dialect`), and the session's
application messages are decoded and encoded by that dialect. A Logon whose credentials fail is
refused as before, by closing the connection with no Logout. A Logon whose dialect does not match is
answered with a `Logout (35=5)` in the Logon's own `BeginString` (`8=FIXT.1.1` for a FIXT.1.1 Logon,
the Logon's for any other), whose `Text (58)` says why, and the connection is closed after 1 s:

| `Text (58)` | When |
|-------------|------|
| `BEGINSTRING_MISMATCH: expected=<dialect's> received=<Logon's>` | the Logon's `BeginString` is not its dialect's |
| `UNSUPPORTED_DIALECT: <BeginString> order entry (<formatId>) is not supported` | its dialect's `BeginString` has no session dictionary on the order-entry engine (FIX.4.2 until T-0183; until T-0513 also FIXT.1.1 on a process with session replication, which is removed), or it is FIXT.1.1 with an ApplVerID other than 9. This comes before `APPLVERID_MISMATCH` |
| `APPLVERID_MISMATCH: expected=9 received=<Logon's, or <absent>>` | a FIXT.1.1 Logon's `DefaultApplVerID (1137)` is not its dialect's |
| `SESSION_VERSION_MISMATCH: session uses <BeginString>` | a session that is already logged on does not use its dialect's version; its application messages are dropped |
| `DIALECT_NOT_LOADED: <formatId>` | its dialect names no loaded plugin |
| `INVALID_DIALECT_CONFIG: <SenderCompID>` | it has no dialect and there is no default |

Without the switch every session uses the default dialect, and a Logon of another `BeginString`
closes with no Logout, as before. On a session, an order-entry message type its dialect does not
take (`D`, `F`, `G`, `q`) is answered with `BusinessMessageReject (35=j)`, `BusinessRejectReason (380)
= 3`, `Text (58) = Unsupported message type for dialect <formatId>`. On a session of a FIXT.1.1
dialect, an `ApplVerID (1128)` other than the dialect's is answered with `Reject (35=3)`,
`RefTagID (371) = 1128`, `SessionRejectReason (373) = 18`, and the message is dropped.

**FIX 5.0 SP2 order entry (T-0182, Feature 040 design §6.2).** The dialect is `fix.5.0sp2.oe.standard`, over
FIXT.1.1 with `ApplVerID` 9. It takes `D`, `F`, `G` and `q`, and writes `8`, `9`, `j` and `r`. Every FIXT.1.1
Logon the venue sends has `1137=9`, and every application message `1128=9`. A message with no
`1128` is taken as 9. `BE` is answered with a `UserResponse` on a session with the throttle extension (Feature 027 Rule TX-3, T-0376), and with a `35=j`, `380=3`, on any other. FIX 4.4 does not change,
but for the exceptions in `RELEASES.md`.

- **A session for each version.** A participant has a session of its own, with its own numbers and
  messages, for each FIX version it has used (ADR 052). It cannot collect one version's reports in
  another.
- **What is not supported is refused, not ignored,** if it could change how or when an order trades. Fields that only
  describe are ignored. The design's lists are complete. Among the refused are pegs (`OrdType` P and
  every `PegInstructions` field, until #479), short sales (`Side` 5 and 6, until #493), triggering,
  matching and disclosure instructions, `PartyRole (452)` on orders (#486), 529, 388 and 847.
  `PriceType (423)` (T-0482), `QtyType (854)` with `ContractMultiplier (231)` (T-0483), and the
  `NoTradingSessions (386)` group (T-0485) are taken, below. RFQ messages keep their `Parties`.

**What an order's price means, `PriceType (423)`** (T-0482, Feature 040 §6.4 and Rule PT-1; FIX 4.4 and
SP2 alike). On `NewOrderSingle` and `OrderCancelReplaceRequest`, the type of `Price (44)` and `StopPx (99)`:

| `PriceType` | On an instrument priced as a percentage of par | On one priced per unit |
|---|---|---|
| absent | the prices as sent | the prices as sent |
| 1 (percentage) | the prices as sent | refused |
| 2 (per unit) | refused | the prices as sent |
| 4 (discount) | 100 − each price; refused on a pegged order | refused |
| 5 (premium) | 100 + each price; refused on a pegged order | refused |
| any other value | refused | refused |

A price of 0, or an empty one, is not converted: it is no price, as without 423. The venue converts before any other price or risk check, so the tick, the price limits, the collars and the
notional limits apply to the converted price. Every report, drop copy, trade report and market data message
shows the venue's price in the instrument's basis, and none carries 423. A `G` without 423 has the instrument's
own prices. On a `D` the refusal is a rejected `ExecutionReport`, on a `G` an `OrderCancelReject` with
`CxlRejReason (102)` 99:

| Case | `Text (58)` | `OrdRejReason (103)` |
|---|---|---|
| A value other than 1, 2, 4 or 5 | `Unsupported PriceType (423) value <v>` | 11 (cause `UNSUPPORTED_PRICE_TYPE`) |
| A type that does not fit the instrument | `PriceType (423) <v> does not apply to <symbol>, priced <per unit \| as a percentage of par>` | 11 |
| 4 or 5 on a pegged order (on a `G`, also an order pegged now) | `PriceType (423) <v> is not supported on a pegged order` | 11 |
| A value that is not one or two digits, empty included | FIX 4.4: `Invalid PriceType (423)`; SP2: as any unreadable number above | FIX 4.4: 11; SP2: 99 |
| 423 more than once | FIX 4.4: `Invalid PriceType (423)`; SP2: as any repeated field above | FIX 4.4: 11; SP2: 99 |
| A negative discount or premium | `PriceType (423) 4 needs a discount of 0 or more; send 5 for a premium` (5: `a premium`, `send 4 for a discount`) | 0 |
| A discount that leaves no price | `Discount <v> gives a price of <p>` | 0 |
| A premium whose price cannot be held | `Premium <v> gives a price too large for the venue to hold` | 3 |

**What an order's quantity counts, `QtyType (854)`, and `ContractMultiplier (231)`** (T-0483, Feature 040
§6.5 and Rule QT-1; FIX 4.4 and SP2 alike). On `NewOrderSingle` and `OrderCancelReplaceRequest`, what
`OrderQty (38)`, `DisplayQty (1138)` (`MaxFloor (111)`) and `MinQty (110)` count. The venue's quantity is in
contracts, each of the instrument's `contract-multiplier` units (1 by default):

| `QtyType` | At a contract multiplier of 1 | At a multiplier above 1 |
|---|---|---|
| absent | contracts, as sent | contracts, as sent |
| 0 (units) | as sent: a unit is a contract | refused |
| 1 (contracts) | as sent | as sent |
| 2 (units of measure per time unit), or any other value | refused | refused |

A `ContractMultiplier (231)`, with or without 854, must be the instrument's multiplier (`50` and `50.0` are
50); any other is refused. Nothing is converted: every report, drop copy, trade report and market data
message shows contracts, and none carries 854 or 231. A `G` without 854 has contracts. The checks come right
after `PriceType`'s, before any other quantity or risk check. On a `D` the refusal is a rejected
`ExecutionReport`, on a `G` an `OrderCancelReject` with `CxlRejReason (102)` 99:

| Case | `Text (58)` | `OrdRejReason (103)` |
|---|---|---|
| A value other than 0 or 1 | `Unsupported QtyType (854) value <v>` | 11 (cause `UNSUPPORTED_QTY_TYPE`) |
| 0 at a multiplier above 1 | `QtyType (854) 0 does not apply to <symbol>, whose contract multiplier is <m>; send 1 and the quantity in contracts` | 11 |
| A 231 other than the instrument's multiplier | `ContractMultiplier (231) <v> does not match <symbol>'s contract multiplier <m>` | 11 |
| An 854 that is not one or two digits, empty included | FIX 4.4: `Invalid QtyType (854)`; SP2: as any unreadable number below | FIX 4.4: 11; SP2: 99 |
| A 231 that is not a decimal number (digits, and a point between digits), empty or longer than 20 characters included | FIX 4.4: `Invalid ContractMultiplier (231)`; SP2: as any unreadable number below | FIX 4.4: 11; SP2: 99 |
| 854 or 231 more than once | FIX 4.4: `Invalid QtyType (854)` or `Invalid ContractMultiplier (231)`; SP2: as any repeated field below | FIX 4.4: 11; SP2: 99 |

**Which trading sessions an order is for, the `NoTradingSessions (386)` group** (T-0485, Feature 040 §6.6
and Rule TS-1; FIX 4.4 and SP2 alike). On `NewOrderSingle` and `OrderCancelReplaceRequest`, one entry of
`TradingSessionID (336)` and `TradingSessionSubID (625)`. The venue runs one session, `1` (Day), as market
data's `TradingSessionStatus` says:

| Field | Taken | What it does |
|---|---|---|
| `336` | `1` | nothing: the venue's one session |
| `625` | `2` (opening auction) | the order trades at the opening, as `TimeInForce (59)` 2 |
| `625` | `4` (closing auction) | the order trades at the close, as `TimeInForce` at the close (`5` on FIX 4.4, `7` on SP2) |

A 625 without a 336 is taken. With 625 the order's `TimeInForce` must be Day (or absent) or that auction's,
and the order must not be pegged; from there it is an at-the-opening or at-the-close order in every way: the
order types, phases and catalog that time in force has, and reports carry that `TimeInForce` and no 336 or
625. A `G` with 625 does what the same `G` with that `TimeInForce` does: a replace never leaves an order
at the opening or at the close today (#581). Every other value and shape is refused, on a `D` with a rejected
`ExecutionReport`, on a `G` with an `OrderCancelReject` with `CxlRejReason (102)` 99:

| Case | `Text (58)` | `OrdRejReason (103)` |
|---|---|---|
| 336 other than `1` | `Unsupported TradingSessionID (336) value <v>; the venue's session is 1` | 11 (cause `UNSUPPORTED_TRADING_SESSION`) |
| 625 other than `2` or `4` | `Unsupported TradingSessionSubID (625) value <v>` | 11 |
| 625 on a pegged order | `TradingSessionSubID (625) <v> does not apply to a pegged order` | 11 |
| 625 with another time in force | `TradingSessionSubID (625) <v> does not fit TimeInForce (59) <name>` (`Good Till Cancel`, `At the Close`, ...) | 11 |
| More than one entry; a 386 other than `0` with no entry or `1` with one, or of more than three characters; a 336 or 625 without a 386 or out of place; 386 twice | `One trading session entry is supported: NoTradingSessions (386) 1 with one TradingSessionID (336) and TradingSessionSubID (625) at most` | 11 |

| Problem, in the order checked (but see `G` below) | `Text (58)` | `D`: `OrdRejReason (103)` | `G`: `CxlRejReason (102)` |
|---|---|---|---|
| A field the dialect reads comes more than once, whatever its values | `Repeated field: <name> (<tag>)` | 99 | 99 |
| A required field is missing or empty | `Required field missing: <name> (<tag>)` | 99 | 99 |
| A field or value is not supported | `Unsupported on FIX 5.0 SP2: <name> (<tag>)`, and for a value of `ExecInst`, `OrdType`, `Side` or `TimeInForce`, ` value <v>` | 11 | 99 |
| A number cannot be read (a sign, digits and one decimal point at most), or `OrderQty (38)` is zero or negative | `Invalid <name> (<tag>)` | 99 | 99 |
| A number cannot be held exactly | as on FIX 4.4 | as on FIX 4.4 | as on FIX 4.4 |

  - **A `G` with a number that cannot be held exactly is refused first,** as on FIX 4.4. The other
    problems are answered, in the order above, only once its order is known to be one that can be replaced.
  - **An `F` with a repeated field** gets `35=9` with `102=99` and the same text, once its order is known
    to be one that can be cancelled. The order is unchanged.
  - A data field, such as `EncodedText (355)`, is read by its length, if that comes just before it and
    ends at an SOH, on a message that has that field. So what is inside it is never taken for a field, on
    `D`, `F`, `G` and `q`.
  - The three `103` codes are the defaults of `REQUIRED_FIELD_MISSING`, `UNSUPPORTED_REQUEST_FIELD` and
    `INVALID_REQUEST_FIELD` (ADR 021). No preset changes them, and settings can.
  - `CashOrderQty (152)` alone counts as no `OrderQty`. A refused `G` leaves its order as it was.
  - A reject that repeats the request's `Side` writes 1, 2, 5 or 6, and `54=7` for anything else, a longer
    value included. `35=9` has no `Side`.
- **Mass cancel (`q`):** see "Mass cancels" below.
- **The other messages** (RFQ, `f`, `h`, `y` and `d`) are sent in SP2. In a `y` entry, `MinPriceIncrement
  (969)` is in the Instrument, then come `RoundLot (561)` and `Currency (15)`. `d` has no `RoundLot`.
  The rate warning's `h` has the venue's own `336=SESSION` and `340=101`, which SP2 allows.

**Mass cancels (T-0487, Feature 040 Rules MC-1 to MC-6).** On FIX 4.4, SP2 and FIXP, an
`OrderMassCancelRequest` (`35=q`, template 4) cancels only the client's own open orders that match **every**
condition it has. `TotalAffectedOrders (533)` counts only those. If none match, it is accepted with 0.

- **Type:** `MassCancelRequestType (530)` is 1 (one security, which it must name) or 7 (all orders). Type 7 may
  also name an instrument, and then cancels only that instrument's orders.
- **Instrument:** `Symbol`, or `SecurityID` with `SecurityIDSource`, or both.
- **`Side (54)`** (FIX only): 1 cancels buys, and 2 cancels every sell, short sales included. With no `Side`, both
  are cancelled.

A request that is refused cancels nothing. The venue sends one `OrderMassCancelReport` (`35=r`, template 12)
with the request's 530 and `531=0`, or a business reject where the table says so:

| Refused | 532 | `Text (58)` |
|---------|-----|-------------|
| A type other than 1 or 7 | 0 | `Unsupported MassCancelRequestType (530) value <v>`. On SP2, `Unsupported on FIX 5.0 SP2: MassCancelRequestType (530) value <v>` |
| It names no instrument the venue knows, and `market.session.mass-cancel.unknown-instrument` is `REJECT` (the default). With `ACCEPT` it is accepted with `533=0` | 1 | why, `Unknown symbol: <symbol>` for one |
| A `SecurityID` that is another instrument's than the `Symbol`, or an unknown one with a known `Symbol`, with either setting | 1 | why |
| A `SecurityID` with no `SecurityIDSource`, the reverse, or a source the venue does not take | 99 | why |
| Type 1 that names no instrument | 99 | `MassCancelRequestType (530) 1 requires Symbol (55) or SecurityID (48)` |
| FIX: `TradingSessionID (336)`, `TradingSessionSubID (625)` (#481), any `UnderlyingInstrument` field, and on type 7 the other `Instrument` fields. SP2 also: `Parties`, `TargetParties`, 1300 and 1301 (#480) | 99 | `Unsupported on <version>: <name> (<tag>)` |
| FIX: a `Side` of one character other than 1 and 2, 5 and 6 (#493) included | 99 | `Unsupported on <version>: Side (54) value <v>` |
| FIX: a `Side` that is empty or longer, or a `Symbol`, `SecurityID` or `SecurityIDSource` that is empty or over 64 characters, with either setting, even if a valid one follows it | 99 | `Invalid <name> (<tag>)` |
| FIX 4.4: a malformed field (no `=`, or a tag that is not a positive number of up to 9 digits). SP2 skips it | 99 | `Malformed field` |
| SP2: a repeated field that the venue reads, other than 530. FIX 4.4 uses the last value (#499) | 99 | `Repeated field: <name> (<tag>)` |
| The venue fails before it sends anything, and could read 530 | 99 | `Internal error` |
| 530 is missing or empty | a business reject (`380=5`) | `Required field missing: MassCancelRequestType (530)`. On FIXP, `MassCancelRequestType (530) is required` |
| FIX: 530 is longer than one character, or repeated on SP2 | a business reject (`380=0`) | `Invalid MassCancelRequestType (530)`, or `Repeated field: ...` |
| The venue fails before it sends anything, and could not read 530 | a business reject (`380=0`) | `Internal error` |

- On type 1, the other `Instrument` fields are ignored, because they describe the security.
- On both FIX versions, every answer has the whole `ClOrdID`, up to 1,024 characters, and the first 1,024 of a
  longer one. A `35=r` for a request that had none has no tag 11.
- On both FIX versions, a data field, such as `EncodedText (355)` or `Signature (89)`, is read by its length, as
  above. What is inside it is never malformed, or a field of the message.
- A mass cancel that the throttle rejects has the throttle's text, in a `35=r` with `532=99`. On FIX, one whose
  530 cannot be reported, or that cannot be decoded or read, gets a `35=j` with `380=4`.

**Order mass status (`35=AF`)** with no `Symbol` is for every open order of the client, and gets a report
for each one, in every version. Before T-0182 it was not answered. `AF` and mass cancels reach all of the
participant's own open orders, those from before a reconnect or a restart included, and nobody else's.
An `F` or `G` (over FIXP too) reaches only its own participant's order: another's gets `102=1`,
`Unknown OrigClOrdID: <id>`. An `F` whose `ClOrdID (11)` is another participant's order's gets `102=6`,
`Duplicate ClOrdID: <id>`. Neither changes anything. While a cancel or replace waits for matching, the
`ClOrdID` its order had before it is a duplicate on another participant's `D`, `G` or `F`. Once a closed order's context is released, its owner
is not known, and neither check applies to its `ClOrdID`.

**Drop copy on the order-entry port** is refused in every version (T-0182, Feature 017 DC-02): the
connection is closed with no Logout, after the password is checked. Drop copy is FIX 4.4, whatever the default dialect is.

**ResendRequest gap-fill timeout:** QuickFIX/J re-sends `ResendRequest` on every session reconnect (after Logon) if the expected inbound sequence number is higher than received. There is no separate gap-fill timeout distinct from the heartbeat/test-request timeout (`HeartBtInt`, default 30 s). A persistent gap causes repeated `ResendRequest` on each reconnect cycle. There is no configurable application-level timeout for gap-fill completion in v1; QuickFIX/J's built-in session-level timeout (governed by `HeartBtInt`) determines when a session without progress is disconnected.

### New Order Submission

- **Request:** FIX NewOrderSingle (MsgType=D) from participant
- **Response:** FIX ExecutionReport (MsgType=8) with ExecType=New (acknowledged) or ExecType=Trade (immediate fill for market/IOC/FOK orders)
- **Error:** FIX ExecutionReport (MsgType=8) with ExecType=Rejected and OrdRejReason; or FIX Reject (MsgType=3) for malformed messages
- **Idempotency:** No. Each NewOrderSingle with a unique ClOrdID creates a new order. Duplicate ClOrdID within a session is rejected.

### Order Cancel

- **Request:** FIX OrderCancelRequest (MsgType=F) from participant
- **Response:** FIX ExecutionReport (MsgType=8) with ExecType=Cancelled
- **Error:** FIX OrderCancelReject (MsgType=9) with `CxlRejResponseTo=1` and CxlRejReason (0=Too late to cancel, 1=Unknown order, 3=Order already in pending status, 99=Other); see "OrderCancelReject content"
- **Success:** the `ExecType=Canceled` report carries `OrigClOrdID (41)` = the order's previous `ClOrdID`
- **Idempotency:** No. A cancel of an already-cancelled or filled order returns OrderCancelReject.

### Order Cancel/Replace

- **Request:** FIX OrderCancelReplaceRequest (MsgType=G) from participant
- **Response:** FIX ExecutionReport (MsgType=8) with ExecType=Replace
- **Error:** FIX OrderCancelReject (MsgType=9) with CxlRejReason. If a CancelReplaceRequest or CancelRequest arrives while pendingReplace=true, it is immediately rejected with CxlRejReason=3 (OrderAlreadyInPendingStatus) without forwarding to the matching queue.
- **Idempotency:** No. Each request is processed independently.

### Market Data Subscription

- **Request:** FIX MarketDataRequest (MsgType=V) from participant
- **Response:** an initial FIX MarketDataSnapshotFullRefresh (MsgType=W), then, per book change, a MsgType=W for a full-refresh subscriber or a MarketDataIncrementalRefresh (MsgType=X) for an incremental one. See "Market Data Delivery Contract"
- **Status on join:** when the instrument is not in continuous trading, the first snapshot is followed by a FIX SecurityStatus (MsgType=f) carrying its current `SecurityTradingStatus (326)`. See "Market Data Message Layouts"
- **Several symbols in one request (T-0231).** A `MarketDataRequest` may name several instruments in its `NoRelatedSym (146)` group. The request is one unit:
  - It is served for **every** symbol it names; each subscription carries the request's `MDReqID`, and each symbol gets its own initial snapshot. A symbol named twice is subscribed once.
  - It is **all or nothing**. If any check below fails for any symbol, one `MarketDataRequestReject` is sent and none of the request's symbols is subscribed. For an unknown symbol the `Text` names it.
  - `max-subscriptions-per-session` counts the symbols the request would add to the session; `max-symbols-per-request` counts the symbols named (whatever `NoRelatedSym` says). The venue reads at most 256 symbols from one request and rejects a request naming more.
  - An unsubscribe (`SubscriptionRequestType=2`) removes every symbol it names.
  - A replay request (a `35=V` carrying `ApplBegSeqNo`/`ApplEndSeqNo`) addresses one instrument's sequence. One naming more than one symbol is rejected (`281` omitted, `Text="A replay request names one instrument"`).

  Before T-0231 only the last symbol of a multi-symbol request was subscribed, and nothing was rejected.
- **Error (unknown symbol):** FIX MarketDataRequestReject (MsgType=Y), `MDReqRejReason=0 (Unknown Symbol)`, `Text="Unknown symbol"`
- **Error (subscription or request limit exceeded):** FIX MarketDataRequestReject (MsgType=Y), `MDReqRejReason=2` (insufficient bandwidth), Text indicates which limit was exceeded
- **Error (update type not offered):** FIX MarketDataRequestReject (MsgType=Y), `MDReqRejReason=6`, when the venue's delivery model does not offer the requested `MDUpdateType` (and `update-type-mismatch=REJECT`, the default)
- **Error (entry type not published):** FIX MarketDataRequestReject (MsgType=Y), `MDReqRejReason=8`, when `NoMDEntryTypes` names a type other than Bid, Offer or Trade, or none
- **Market data request reject reasons.** `MDReqRejReason (281)` is a single character with a closed set of FIX 4.4 values (`0`–`9`, `A`–`C`) and no "other". The venue sends only these, each the closest value for its case, and leaves the field out (it is optional) where none fits. `Text (58)` is always present and says what happened. Before T-0217 four of these cases carried `281=99`, which is not a FIX 4.4 value and which a one-character decoder reads as `9` (unsupported TradingSessionID).

  | Case | `281` | `Text (58)` |
  |------|-------|-------------|
  | Symbol not known to the venue | `0` unknown symbol | `Unknown symbol: <symbol>` |
  | Session's subscription limit reached (`max-subscriptions-per-session`) | `2` insufficient bandwidth | `Subscription limit exceeded` |
  | More symbols than one request may carry (`max-symbols-per-request`, and never more than 256) | `2` insufficient bandwidth | `Too many symbols in request` |
  | `MDUpdateType=1` while the incremental feed is off | `6` unsupported MDUpdateType | `Feature MARKET_DATA.INCREMENTAL is not enabled at this venue` |
  | `MDUpdateType` the venue's delivery model does not offer | `6` unsupported MDUpdateType | `Unsupported MDUpdateType: …` |
  | Entry type the venue does not publish, or none listed | `8` unsupported MDEntryType | `Unsupported MDEntryType: …` |
  | No market-data dialect bound to the session (a venue configuration fault) | omitted | `Dialect binding not resolved` |
  | A replay request naming more than one symbol | omitted | `A replay request names one instrument` |

  `2` is the nearest FIX 4.4 value for a limit: the standard has no "limit exceeded". The SBE feed's FIX control plane uses the same rule: `0` for an unknown or not-entitled instrument (entitlement failures are reported as unknown symbols), `4` for an unsupported SubscriptionRequestType, and no `281` when the feed has no channel for the instrument.

- **SBE feed control plane: several symbols in one request (T-0232).** The SBE feed's FIX control plane answers a `MarketDataRequest` with `35=Y` replies: an accept carries the request's `MDReqID` and the channel tags `10000`–`10004`, a reject carries `281` and `58`, an unsubscribe ack carries only the `MDReqID`. A request naming several instruments in `NoRelatedSym (146)` is one unit, as on the FIX feed:
  - **Subscribe:** every symbol must be known, entitled and have a channel. Then each is subscribed and answered with **its own accept reply**, in request order, carrying the request's `MDReqID` and that instrument's `Symbol (55)` ahead of the channel tags (instruments may be on different channels). A symbol named twice is answered once. The accept to a single-symbol request is unchanged and carries no `55`.
  - **All or nothing:** if any symbol fails, one reject is sent and none of the request's symbols is subscribed.
  - **Unsubscribe:** every symbol must be known; all are unsubscribed, with one ack.
  - More than 256 symbols in one request is rejected (`281=2`, `Too many symbols in request`).

  Before T-0232 the control plane read only the last symbol of such a request and answered for that one alone.

- **SBE feed control plane: what an accept reply carries (T-0232).** An accept tells the subscriber where to listen:

  | Tag | Meaning |
  |-----|---------|
  | `10000` | Transport kind of the live channel: `AERON_IPC` for an `aeron:ipc` channel, `AERON_MULTICAST` for an Aeron UDP channel |
  | `10001` | Live channel, A feed: `<Aeron channel URI>;stream=<stream id>`, e.g. `aeron:udp?endpoint=239.10.0.1:14001;stream=1` |
  | `10002` | Live channel, B feed, in the same form; present only when a B feed is configured |
  | `10003` | Snapshot channel, in the same form; present only when a snapshot channel is configured |
  | `10004` | Retransmission port; present only when one is configured |

  Before T-0232 a started venue's reply carried only `10000`, and that said `AERON_MULTICAST` whatever the channel was: the endpoints were never filled in, and the acceptor looked for channels under names the venue's own plugin does not use.
- **MDReqID echo requirement:** tag 262 (`MDReqID`) MUST be echoed from the original `MarketDataRequest` in every `MarketDataRequestReject (35=Y)` message. FIX 4.4 requires this for client correlation. No `MarketDataRequestReject` is sent without the original `MDReqID` value present.
- **Error (wrong port):** FIX BusinessMessageReject (MsgType=j), `BusinessRejectReason=3 (UnsupportedMessageType)` — `MarketDataRequest` received on the order-entry port (port A)
- **Idempotency:** Conditional. Repeated subscription requests for the same instrument are idempotent.

### Cross-Port Rejection Rules

- **RFQ messages** travel on the order-entry sessions (ADR 047); there is no RFQ port. A session whose RFQ role does not allow a message gets `BusinessMessageReject (35=j, BusinessRejectReason=6 Not Authorized)` (see "RFQ over FIX 4.4", Refusals).

### Feature-Catalog Rejection Rules

When the venue feature catalog (`market.features`, see [architecture.md §5.12](architecture.md) and [Feature 034](../features/034-feature-catalog/_index.md)) disables a feature that an inbound message exercises, the platform replies with the canonical FIX 4.4 reject for that violation. The `Text (58)` value follows a uniform vocabulary `"Feature {CATEGORY}.{VALUE} is not enabled at this venue"` so participants and operators can mechanically correlate rejections to catalog entries.

| Cause | Response | Code(s) | `Text (58)` |
|-------|----------|---------|-------------|
| Disabled / unknown `MsgType` (e.g. `OrderMassCancelRequest (35=q)` when `mass-operations.MASS_CANCEL` is off) | `BusinessMessageReject (35=j)` with `RefMsgType (372)` echoed | `BusinessRejectReason=3 (UnsupportedMessageType)` | `"Feature {CATEGORY}.{VALUE} is not enabled at this venue"` |
| Disabled `OrdType` on `NewOrderSingle (35=D)` (e.g. `OrdType=Stop` when `order-types.STOP` is off) | `ExecutionReport (35=8)` `ExecType=8 (Rejected)`, `OrdStatus=8 (Rejected)` | `OrdRejReason=11 (UnsupportedOrderCharacteristic)` | `"Feature ORDER_TYPES.{VALUE} is not enabled at this venue"` |
| Disabled `TimeInForce` on `NewOrderSingle` (e.g. `TimeInForce=GTC` when `time-in-force.GTC` is off) | `ExecutionReport (35=8)` `ExecType=8`, `OrdStatus=8` | `OrdRejReason=8 (UnknownOrInvalidTimeInForce)` | `"Feature TIME_IN_FORCE.{VALUE} is not enabled at this venue"` |
| Disabled `Side` on `NewOrderSingle` (e.g. `Side=5 (SellShort)` when `sides.SELL_SHORT` is off) | `ExecutionReport (35=8)` `ExecType=8`, `OrdStatus=8` | `OrdRejReason=99 (Other)` | `"Feature SIDES.{VALUE} is not enabled at this venue"` |
| Disabled `ExecInst` flag on `NewOrderSingle` | `ExecutionReport (35=8)` `ExecType=8`, `OrdStatus=8` | `OrdRejReason=11 (UnsupportedOrderCharacteristic)` | `"Feature EXEC_INST.{VALUE} is not enabled at this venue"` |
| Disabled `PegPriceType` on `NewOrderSingle` (with `OrdType=PEGGED`) | `ExecutionReport (35=8)` `ExecType=8`, `OrdStatus=8` | `OrdRejReason=11 (UnsupportedOrderCharacteristic)` | `"Feature PEG_TYPES.{VALUE} is not enabled at this venue"` |
| `MarketDataRequest (35=V)` with `MDUpdateType=1 (Incremental)` when `market-data.INCREMENTAL` is off | `MarketDataRequestReject (35=Y)` (with the original `MDReqID` echoed) | `MDReqRejReason=6` (unsupported MDUpdateType) | `"Feature MARKET_DATA.INCREMENTAL is not enabled at this venue"` |
| Authorisation failure (e.g. `OrderMassActionRequest (35=CA)` on a non-admin session even though `MASS_ACTION` is enabled) | `BusinessMessageReject (35=j)` | `BusinessRejectReason=6 (Application Not Available)` | `"MASS_ACTION requires admin session"` |
| Outbound feature disabled (e.g. `SECURITY_STATUS` off): platform does **not** emit `SecurityStatus (35=f)`. | *no message emitted* | n/a | n/a — absence is the signal |
| Pre-trade behaviour disabled (e.g. `SELF_MATCH_PREVENTION` off): matching engine simply skips the SMP step. | *no participant-visible reject* | n/a | n/a — internal engine concern |
| Inbound feature accepted in config but **unimplemented** (per `FeatureStatus.UNIMPLEMENTED("T-NNNN")`) | same response as the disabled-feature row above | same | `"Feature {CATEGORY}.{VALUE} is not yet implemented (T-NNNN); requests will be rejected"` (also logged as startup WARN) |

`{CATEGORY}` is the SCREAMING_SNAKE_CASE category name (`ORDER_TYPES`, `TIME_IN_FORCE`, …); `{VALUE}` is the SCREAMING_SNAKE_CASE enum value. Operators reading rejection logs can grep their `market.features` config for the catalog entry directly. The reject paths reuse the existing `OrdRejReason` and `BusinessRejectReason` codes — no custom code is introduced — so off-the-shelf FIX clients continue to interpret the rejects without platform-specific code.

### RFQ

The RFQ flows, fields and refusals are in "RFQ over FIX 4.4" (section 2, FIX Protocol Messages; ADR 047).

#### RFQ best-execution records (T-0309, RQ-9)

Audit keeps one record per RFQ the venue accepted (Feature 011 Rule BX; design "The best-execution
record"). The admin API exports them, behind `AdminApiKeyFilter` like every `/admin` path:

| Request | Answer |
|---------|--------|
| `GET /admin/rfq/{rfqId}/best-execution` | `200` the record: the latest complete one with the id (`R<n>` or `<n>`), else the latest incomplete; `404 NOT_FOUND` when none is kept; `400 INVALID` for an id that is not one |
| `GET /admin/rfq/best-execution?date=YYYY-MM-DD[&offset=n][&limit=m]` | `200 {"date", "offset", "records": [...], "next"}`: the trading date's records in end order, at most `limit` (default 500, 1 to 5,000); `next` the next page's offset, or null after the last; `400 INVALID` for a missing or malformed date, offset or limit |
| either | `500 READ_FAILED` when the store cannot be read |

A record (JSON; prices decimals, times ISO-8601 UTC with `…TimeMs` epoch milliseconds beside them,
null when not known):

- `rfqId`, `venueRfqId` (`R<n>`), `venueStartTime` (this run of the RFQ engine: without persistence
  RFQ ids start again in each run, so the date export can hold one id twice), `instrumentId`, `side`
  (`BUY`, `SELL`, `TWO_WAY`), `quantity`, `quoteType` (`TRADEABLE`, `INDICATIVE_ALLOWED`);
- `requester`: `compId`, `quoteReqId`, `participantId`, `firmId`, `accountId`;
- `executionMode` (`EXPLICIT`, `AUTO_BEST`), `presentation` (`SEALED`, `LIVE`), `selectionStrategy`;
- `openTime` (accepted), `quotingClosedTime` (null when quoting never closed: an acceptance or end
  while open), `endTime` (the trade, or the end), `timeInCompetitionMs` (end less open, 0 when the
  open is not known);
- `outcome` (`TRADED`, `EXPIRED`, `CANCELLED`, `ENDED_BY_VENUE`, `VENUE_RESTARTED`) and `endText`
  (the requester's Text, empty for a trade); `trade` (`tradeId` the SecondaryExecID, `quoteId`,
  `price`, `quantity`, and `side` `BUY` or `SELL`, the side the requester took, on a two-way request
  the one it chose, T-0312; `side` above is the request's) or null;
- `coverPrice` and `coverQuoteId`: the best price, on the side the requester traded (offers for a
  buy, bids for a sell; on a two-way request the side it took, T-0312), of a standing quote other
  than the executed one; null when none.
  Captured whatever losing dealers are told;
- `dealersAsked`, `firmsAsked`, `dealersAnswering` (quoted or passed), `dealersQuoting`,
  `dealersPassing`, `quotesNotListed` (left out by `market.rfq.best-execution.max-quotes`, or, in the
  database table only, dropped because the record was too long for its `record_json` column),
  `incomplete` (a partial record: an RFQ a restart or a crash ended, with no quotes; since T-0310 the
  venue writes none, a start's replay giving such an RFQ a complete record);
- `dealers`, in invitation order: `compId`, `participantId`, `firmId`, `quoted`, `passed`,
  `firstResponseTime`;
- `quotes`, in arrival order (a revision is a quote of its own): `quoteId`, `venueQuoteId`
  (`Q<n>`), `dealerCompId`, `dealerQuoteId` (the dealer's own QuoteID), `dealerParticipantId`,
  `dealerFirmId`, `quoteType`, `bidPrice`, `offerPrice`, `bidSize`, `offerSize`, `validUntilTime`,
  `receivedTime`, `endedTime` (null while standing), `end` (`STANDING`, `EXECUTED`, `REPLACED`,
  `WITHDRAWN_BY_DEALER`, `WITHDRAWN_BY_VENUE`, `DEALER_DISCONNECTED`, `EXPIRED` at its
  ValidUntilTime, `PASSED`), `bidRank`, `offerRank` (by price, best first, ties by receipt then
  arrival) and `strategyRank` (the venue's quote-selection strategy): from 1 over the quotes standing
  when competition ended, 0 for every other.

Client ids (CompIDs, QuoteReqID, the dealers' QuoteIDs) are null when the session layer no longer
remembered the RFQ when audit recorded it. Since T-0310 every `participantId` and `dealerParticipantId` is the RFQ
participant number (the engine numbers each CompID the first time a logon names it), no longer the
venue's participant id (ADR 023). In the RFQ event journal the record is event type 15
(`BEST_EXECUTION`), journal-only, never sent: an ordinary entry (target and participant 0, the RFQ,
instrument and end time) followed by the `RfqBestExecution` body (SBE schema version 11). From T-0309
`REQUEST_ACCEPTED` carries the open time in `transactTimeMs`.
- **Idempotency:** a QuoteReqID, QuoteID or QuoteRespID used again by the same session is refused, so a resent message does not open a second RFQ, quote twice or trade twice.

---

## 4. Error Codes

| Code | Name | Description | Recovery |
|------|------|-------------|----------|
| OrdRejReason=0 | BrokerCredit | General rejection (catch-all for rejections not covered by other codes, including rate-limit exceeded, duplicate ClOrdID, stop price invalid, lot-size non-conformance, etc.) | Review order parameters |
| OrdRejReason=0 | BrokerCredit (REJECT_IF_EMPTY) | Market order rejected because `no-liquidity` mode is `REJECT_IF_EMPTY` and the book is completely empty at submission | Check instrument liquidity before submitting market orders |
| OrdRejReason=1 | Unknown symbol | Instrument symbol not found in config | Use a valid symbol |
| OrdRejReason=2 | Exchange closed | Trading state does not accept this order type | Wait for appropriate trading phase |
| OrdRejReason=3 | Order exceeds limit | Order fails pre-trade validation (e.g. price band check) | Adjust price or quantity |
| OrdRejReason=4 | Too late to enter | Order arrived after market close or cutoff | Submit during active trading |
| OrdRejReason=5 | Unknown order | Referenced order (by `OrigClOrdID`) not found. **This code applies only to `OrderCancelRequest` (35=F) and `OrderCancelReplaceRequest` (35=G); it is never emitted in response to `NewOrderSingle` (35=D).** FIX 4.4 reserves `OrdRejReason=5` specifically for cancel/cancel-replace requests that reference an unknown order; for unrecognised orders on a new-order flow a different rejection code is used. | Verify OrigClOrdID |
| OrdRejReason=8 | UnknownOrInvalidTimeInForce | `TimeInForce` (tag 59) carries a value the venue does not enable (e.g. `TimeInForce=1 (GTC)` when `market.features.time-in-force` does not include `GTC`). Emitted by the feature-catalog gate in `FIXTranslator.translateNewOrderSingle`. | Use a `TimeInForce` value enabled at the venue; see startup banner `FEATURE_CATALOG time-in-force: [...]` |
| OrdRejReason=11 | UnsupportedOrderCharacteristic | Order contains a field with an unsupported value (e.g. `HandlInst` ≠ 1, unsupported `OrdType`, `ExecInst` flag or `PegPriceType` not enabled by the feature catalog) | Correct the field value |
| OrdRejReason=99 | Other | Unclassified rejection, price-level cap exceeded (matching layer rejection), or `Side` not enabled by the feature catalog (e.g. `Side=5 (SellShort)` when `sides.SELL_SHORT` is off) | Check Text field (tag 58) for details |
| CxlRejReason=0 | Too late to cancel | Order already filled or in terminal state | No recovery needed |
| CxlRejReason=1 | Unknown order | Cancel target not found | Verify OrigClOrdID |
| CxlRejReason=3 | Order already in pending status | A cancel or cancel/replace is already pending for this order | Wait for pending operation to resolve before retrying |
| CxlRejReason=6 | Duplicate ClOrdID | The cancel/replace request's `ClOrdID` was already used | Retry with a new ClOrdID |
| CxlRejReason=99 | Other | Any other cause; `Text (58)` describes it | Read the text |
| QuoteRequestRejectReason, QuoteStatus, BusinessRejectReason (RFQ) | — | The RFQ refusals and their codes | See "RFQ over FIX 4.4", Refusals |

---

## 5. Versioning Strategy

Not yet documented.
