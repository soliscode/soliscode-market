# Serialization and Wire Format Design

> Defines the SBE schema, codec contracts, buffer management, serialization boundaries per topology, sequencer log format, Chronicle Queue integration, and market data encoding. This document is the authoritative reference for all serialization decisions in the system.

**Module:** `market-transport` (all concrete codec and wire format implementations)
**Interfaces:** `market-api` (`Codec<C, E>`, message accessor interfaces)

---

## 1. SBE Schema Design

### 1.1 Schema Location and Code Generation

The SBE XML schema is the single source of truth for all binary message layouts. It lives in `market-transport/src/main/resources/` and is compiled by the `sbe-tool` Maven plugin during the `generate-sources` phase. Generated flyweight encoder/decoder classes land in `market-transport/target/generated-sources/`.

```xml
<!-- market-transport/pom.xml -->
<plugin>
  <groupId>uk.co.real_logic</groupId>
  <artifactId>sbe-tool</artifactId>
  <executions>
    <execution>
      <phase>generate-sources</phase>
      <!-- schema input: src/main/resources/market-messages.xml -->
      <!-- output: target/generated-sources/ -->
    </execution>
  </executions>
</plugin>
```

### 1.2 Message Schemas

#### MatchingCommand (templateId=1, 144 bytes)

The command from the session layer to the matching layer. The first 72 bytes contain matching-critical fields; the remaining 72 bytes contain audit enrichment fields (`receiptTimestampNs`, `clOrdId`) added by Feature 028. The sequencer does not read or validate the audit fields — they are opaque payload forwarded to the matching layer unchanged.

```xml
<sbe:messageSchema package="com.soliscode.market.transport.sbe"
                   id="1" version="0" byteOrder="littleEndian">
  <types>
    <type name="uint8"  primitiveType="uint8"/>
    <type name="uint16" primitiveType="uint16"/>
    <type name="int32"  primitiveType="int32"/>
    <type name="int64"  primitiveType="int64"/>
  </types>

  <sbe:message name="MatchingCommand" id="1" blockLength="144">
    <!-- Matching-critical block (72 bytes) -->
    <field name="commandType"    id="1"  type="uint8"  offset="0"/>
    <field name="sessionId"      id="2"  type="uint16" offset="1"/>
    <field name="instrumentId"   id="3"  type="int32"  offset="3"/>
    <field name="orderId"        id="4"  type="int64"  offset="7"/>
    <field name="side"           id="5"  type="uint8"  offset="15"/>
    <field name="orderType"      id="6"  type="uint8"  offset="16"/>
    <field name="accountId"      id="7"  type="int32"  offset="17"/>
    <field name="firmId"         id="12" type="int32"  offset="21"/>
    <field name="price"          id="8"  type="int64"  offset="25"/>
    <field name="stopPrice"      id="9"  type="int64"  offset="33"/>
    <field name="quantity"       id="10" type="int64"  offset="41"/>
    <field name="displayQuantity" id="13" type="int64" offset="49"/>
    <field name="minQuantity"    id="11" type="int64"  offset="57"/>
    <!-- 7 bytes padding at offset 65-71 for 8-byte boundary alignment -->
    <!-- Audit enrichment block (72 bytes, Feature 028) -->
    <field name="receiptTimestampNs" id="14" type="int64" offset="72"/>
    <field name="clOrdId"            id="15" type="char64" offset="80"/>
    <!-- char64 = 64 bytes null-padded ASCII (see Feature 028 Rule AT-4) -->
  </sbe:message>
```

**Field layout (byte map):**

| Offset | Size | Field | Type |
|--------|------|-------|------|
| 0 | 1 | commandType | uint8 |
| 1 | 2 | sessionId | uint16 |
| 3 | 4 | instrumentId | int32 |
| 7 | 8 | orderId | int64 |
| 15 | 1 | side | uint8 |
| 16 | 1 | orderType | uint8 |
| 17 | 4 | accountId | int32 |
| 21 | 4 | firmId | int32 |
| 25 | 8 | price | int64 |
| 33 | 8 | stopPrice | int64 |
| 41 | 8 | quantity | int64 |
| 49 | 8 | displayQuantity | int64 |
| 57 | 8 | minQuantity | int64 |
| 65 | 7 | *(padding)* | — |
| 72 | 8 | receiptTimestampNs | int64 (Feature 028) |
| 80 | 64 | clOrdId | char[64] null-padded (Feature 028) |
| **144** | | **Total** | |

Unused fields for a given command type are set to zero. For example, a Cancel command sets only `commandType=2`, `instrumentId`, and `orderId`; all other fields are zero.

**StateTransition command field usage** (`commandType=5`): `instrumentId` carries the target instrument (int32; `-1` = all instruments). `orderId` carries a packed encoding: upper 8 bits = target `TradingState` ordinal; next 8 bits = `AuctionSubPhase` ordinal (0=NONE, 1=COLLECTION, 2=UNCROSSING); lower 48 bits = unused (zero). All other fields are zero.

**KillSwitch command field usage** (`commandType=6/7/8`): `commandType=6` (`KillSwitchSession`) uses `sessionId` (offset 1, uint16). `commandType=7` (`KillSwitchFirm`) uses `firmId` (offset 21, int32). `commandType=8` (`KillSwitchAccount`) uses `accountId` (offset 17, int32). All other fields are zero.

#### MatchingEvent (templateId=2, 136 bytes)

```xml
  <sbe:message name="MatchingEvent" id="2" blockLength="136">
    <!-- Core event fields (52 bytes) -->
    <field name="eventType"          id="1" type="uint8"  offset="0"/>
    <field name="orderId"            id="2" type="int64"  offset="1"/>
    <field name="execType"           id="3" type="uint8"  offset="9"/>
    <field name="fillPrice"          id="4" type="int64"  offset="10"/>
    <field name="fillQuantity"       id="5" type="int64"  offset="18"/>
    <field name="leavesQuantity"     id="6" type="int64"  offset="26"/>
    <field name="cumulativeQuantity" id="7" type="int64"  offset="34"/>
    <field name="eventSeqNo"         id="8" type="int64"  offset="42"/>
    <!-- 2 bytes padding at offset 50-51 -->
    <!-- Audit enrichment fields (84 bytes, Feature 028) -->
    <field name="receiptTimestampNs"    id="9"  type="int64"  offset="52"/>
    <field name="executionTimestampNs"  id="10" type="int64"  offset="60"/>
    <!-- 4 bytes padding at offset 68-71 for 8-byte boundary alignment -->
    <field name="clOrdId"               id="11" type="char64" offset="72"/>
    <!-- char64 = 64 bytes null-padded ASCII (see Feature 028 Rule AT-4) -->
  </sbe:message>
```

**Field layout (byte map):**

| Offset | Size | Field | Type |
|--------|------|-------|------|
| 0 | 1 | eventType | uint8 |
| 1 | 8 | orderId | int64 |
| 9 | 1 | execType | uint8 |
| 10 | 8 | fillPrice | int64 |
| 18 | 8 | fillQuantity | int64 |
| 26 | 8 | leavesQuantity | int64 |
| 34 | 8 | cumulativeQuantity | int64 |
| 42 | 8 | eventSeqNo | int64 |
| 50 | 2 | *(padding)* | — |
| 52 | 8 | receiptTimestampNs | int64 (Feature 028) |
| 60 | 8 | executionTimestampNs | int64 (Feature 028) |
| 68 | 4 | *(padding)* | — |
| 72 | 64 | clOrdId | char[64] null-padded (Feature 028) |
| **136** | | **Total** | |

`eventSeqNo` is the Chronicle Queue index assigned by `EventLogWriter` immediately after the event is appended to the matching event log. It is monotonically increasing per shard. The session layer uses it to discard duplicate events after an unplanned matching-layer failover (see Feature 009 Rule P-17). In Topology A (no event log), `eventSeqNo` is set to `0`.

**PhaseChange event field usage** (`eventType=5`): `orderId` carries `instrumentId` (int32 packed into low 32 bits). `execType` carries the `TradingState` ordinal (uint8). `fillPrice` carries the closing price (int64 fixed-point × 10⁹) when the state is CLOSING_AUCTION or POST_CLOSE (for `MDEntryType=5` publication); zero otherwise. Audit fields (`receiptTimestampNs`, `executionTimestampNs`, `clOrdId`) are zero for PhaseChange events.

**KillSwitchAck event field usage** (`eventType=6`): instructs the session layer to forward a kill switch signal to the RFQ engine. `execType` (offset 9, uint8) carries the scope discriminator (0=Session, 1=Firm, 2=Account). `orderId` (offset 1, int64) carries the target identifier (sessionId, firmId, or accountId cast to int64). All other fields (including audit fields) are zero. `eventSeqNo=0` on KillSwitchAck events causes the `DuplicateEventFilter` to treat them as always-deliver (same as PriceReference events).

#### PriceReference (templateId=3, 24 bytes)

Sent on the same SPSC as ExecReport events; discriminated by `eventType=3`.

```xml
  <sbe:message name="PriceReference" id="3" blockLength="24">
    <field name="eventType"    id="1" type="uint8"  offset="0"/>
    <!-- 3 bytes padding for int32 alignment -->
    <field name="instrumentId" id="2" type="int32"  offset="4"/>
    <field name="bestBidPrice" id="3" type="int64"  offset="8"/>
    <field name="bestAskPrice" id="4" type="int64"  offset="16"/>
  </sbe:message>
```

#### BookChanged (variable size, max = 8 + depth * 32 bytes)

The BookChanged event uses SBE repeating groups for variable-depth encoding.

```xml
  <!-- BookChanged: SBE blockLength=8 (instrumentId + level counts). The per-instrument
       monotonic sequence number (RptSeq, 8 bytes) is NOT part of the SBE block — it is
       prepended by the transport layer as a separate header (same pattern as SequencedCommand).
       Total buffer size = 8 (transport seq header) + 8 (SBE block) + depth × 32 (per-level entries).
       The system-design's 16 + depth × 32 formula includes the transport header. -->
  <sbe:message name="BookChanged" id="4" blockLength="8">
    <field name="instrumentId" id="1" type="int32"  offset="0"/>
    <field name="bidLevelCount" id="2" type="uint8" offset="4"/>
    <field name="askLevelCount" id="3" type="uint8" offset="5"/>
    <!-- 2 bytes padding at offset 6-7 -->
    <group name="bidLevels" id="10" dimensionType="groupSizeEncoding">
      <field name="price"    id="11" type="int64"/>
      <field name="quantity" id="12" type="int64"/>
    </group>
    <group name="askLevels" id="20" dimensionType="groupSizeEncoding">
      <field name="price"    id="21" type="int64"/>
      <field name="quantity" id="22" type="int64"/>
    </group>
  </sbe:message>
```

In practice, the matching layer writes BookChanged into pre-allocated `DirectBuffer`s from a per-instrument pool. The buffer is sized at startup to `8 + depth * 32` bytes (the maximum possible size). Level counts may be less than `depth` when the book has less liquidity. Bid prices are written best-first (descending); ask prices are written best-first (ascending).

#### RfqCommand (templateId=5, 72 bytes)

```xml
  <sbe:message name="RfqCommand" id="5" blockLength="72">
    <field name="commandType"   id="1"  type="uint8"  offset="0"/>
    <field name="sessionId"     id="2"  type="uint16" offset="1"/>
    <field name="side"          id="3"  type="uint8"  offset="3"/>
    <field name="timerType"     id="4"  type="uint8"  offset="4"/>
    <field name="quoteType"    id="13" type="uint8"  offset="5"/>  <!-- 0xFF=NotSpecified; 0=INDICATIVE, 1=TRADEABLE -->
    <!-- 2 bytes padding at offset 6-7 -->
    <field name="rfqId"         id="5"  type="int64"  offset="8"/>
    <field name="quoteId"       id="6"  type="int64"  offset="16"/>
    <field name="instrumentId"  id="7"  type="int32"  offset="24"/>
    <!-- 4 bytes padding at offset 28-31 -->
    <field name="bidPrice"      id="8"  type="int64"  offset="32"/>
    <field name="askPrice"      id="9"  type="int64"  offset="40"/>
    <field name="bidQuantity"   id="10" type="int64"  offset="48"/>
    <field name="askQuantity"   id="11" type="int64"  offset="56"/>
    <field name="quantity"      id="12" type="int64"  offset="64"/>
  </sbe:message>
```

**Note:** TextCodec does not support RfqCommand or RfqEvent. The RFQ engine uses SbeCodec in Topology B/C and direct object references in Topology A.

#### RfqEvent (templateId=6, 48 bytes)

```xml
  <sbe:message name="RfqEvent" id="6" blockLength="48">
    <field name="eventType"       id="1"  type="uint8"  offset="0"/>
    <field name="targetSessionId" id="2"  type="uint16" offset="1"/>
    <field name="status"          id="3"  type="uint8"  offset="3"/>
    <!-- 4 bytes padding at offset 4-7 -->
    <field name="rfqId"           id="4"  type="int64"  offset="8"/>
    <field name="quoteId"         id="5"  type="int64"  offset="16"/>
    <field name="instrumentId"    id="6"  type="int32"  offset="24"/>
    <field name="side"            id="7"  type="uint8"  offset="28"/>
    <!-- 3 bytes padding at offset 29-31 -->
    <field name="price"           id="8"  type="int64"  offset="32"/>
    <field name="quantity"        id="9"  type="int64"  offset="40"/>
  </sbe:message>
```

#### AdminCommand (templateId=7, 32 bytes)

Used by the admin channel between `market-admin` and each target market process. State-changing commands (types 1-9) are routed through the sequencer for deterministic ordering. Template ID 7 is reserved for this message.

```xml
  <sbe:message name="AdminCommand" id="7" blockLength="32">
    <field name="commandType"   id="1" type="uint8"  offset="0"/>
    <!-- 1 byte padding for uint16 alignment -->
    <field name="sessionId"     id="2" type="uint16" offset="2"/>
    <field name="instrumentId"  id="3" type="int32"  offset="4"/>
    <field name="firmId"        id="4" type="int32"  offset="8"/>
    <field name="accountId"     id="5" type="int32"  offset="12"/>
    <!-- 4 bytes padding at offset 16-19 for int64 alignment -->
    <field name="parameter"     id="6" type="int64"  offset="16"/>
    <field name="correlationId" id="7" type="int64"  offset="24"/>
  </sbe:message>
```

**Field layout (byte map):**

| Offset | Size | Field | Type |
|--------|------|-------|------|
| 0 | 1 | commandType | uint8 |
| 1 | 1 | *(padding)* | — |
| 2 | 2 | sessionId | uint16 |
| 4 | 4 | instrumentId | int32 |
| 8 | 4 | firmId | int32 |
| 12 | 4 | accountId | int32 |
| 16 | 8 | parameter | int64 |
| 24 | 8 | correlationId | int64 |
| **32** | | **Total** | |

#### AdminResponse (templateId=8, 280 bytes fixed)

```xml
  <sbe:message name="AdminResponse" id="8" blockLength="280">
    <field name="status"         id="1" type="uint8"  offset="0"/>
    <!-- 7 bytes padding at offset 1-7 for int64 alignment -->
    <field name="correlationId"  id="2" type="int64"  offset="8"/>
    <field name="sequenceNumber" id="3" type="int64"  offset="16"/>
    <field name="payload"        id="4" type="char256" offset="24"/>
    <!-- char256 = 256 bytes null-padded ASCII; unused bytes are zero -->
  </sbe:message>

#### BustCorrectionEvent (templateId=9, 168 bytes)

Sent on the same SPSC as `MatchingEvent`; discriminated by `eventType=4`. Carries both sides of a busted or corrected fill. Added by Feature 022.

```xml
  <sbe:message name="BustCorrectionEvent" id="9" blockLength="168">
    <field name="eventType"            id="1"  type="uint8"  offset="0"/>
    <field name="correctionType"       id="2"  type="uint8"  offset="1"/>  <!-- 0=Bust, 1=Correction -->
    <field name="sessionId"            id="3"  type="uint16" offset="2"/>
    <field name="instrumentId"         id="4"  type="int32"  offset="4"/>
    <field name="fillIdentity"         id="5"  type="int64"  offset="8"/>  <!-- TradeReportID of original fill -->
    <field name="correctedFillIdentity" id="6" type="int64"  offset="16"/> <!-- TradeReportID of correction (0 for bust) -->
    <field name="buyOrderId"           id="7"  type="int64"  offset="24"/>
    <field name="sellOrderId"          id="8"  type="int64"  offset="32"/>
    <field name="buyCumQty"            id="9"  type="int64"  offset="40"/>
    <field name="sellCumQty"           id="10" type="int64"  offset="48"/>
    <field name="buyLeavesQty"         id="11" type="int64"  offset="56"/>
    <field name="sellLeavesQty"        id="12" type="int64"  offset="64"/>
    <field name="buyCumNotional"       id="13" type="int64"  offset="72"/>
    <field name="sellCumNotional"      id="14" type="int64"  offset="80"/>
    <field name="buyOrdStatus"         id="15" type="uint8"  offset="88"/>
    <field name="sellOrdStatus"        id="16" type="uint8"  offset="89"/>
    <!-- 6 bytes padding at offset 90-95 -->
    <field name="correctedPrice"       id="17" type="int64"  offset="96"/>  <!-- 0 for bust -->
    <field name="correctedQuantity"    id="18" type="int64"  offset="104"/> <!-- 0 for bust -->
    <field name="originalExecId"       id="19" type="char64" offset="105"/> <!-- 64-byte fixed ASCII -->
    <!-- 1 byte padding at offset 169 not needed — total is 168 from offset 105 + 63 -->
  </sbe:message>
```

</sbe:messageSchema>
```

**AdminResponse status codes:**

| Value | Name | HTTP Equivalent |
|-------|------|-----------------|
| 0 | `OK` | 200 |
| 1 | `ERROR` | 500 |
| 2 | `INVALID_STATE` | 409 |
| 3 | `NOT_FOUND` | 404 |
| 4 | `TIMEOUT` | 504 |
| 5 | `NOT_LEADER` | 503 |
| 6 | `UNAUTHORIZED` | 401 |
| 7 | `BAD_REQUEST` | 400 |
| 8 | `RATE_LIMITED` | 429 |

### 1.3 SBE Message ID Routing and Payload Discriminators

**Naming clarification:** SBE uses two levels of discriminator:
- **Schema-level (`templateId`):** the `id` attribute on `<sbe:message>` in the XML schema; present in the SBE `MessageHeader` frame and used by the SBE-generated header decoder to select the correct message template. This is a transport/framing concern.
- **Payload-level (`commandType` / `eventType`):** the byte-0 field within each message payload, named `commandType` for command messages and `eventType` for event messages. This is the application-level discriminator exposed via the `MatchingCommand.commandType()` and `MatchingEvent.eventType()` accessor methods.

Business-logic modules (`market-session`, `market-matching`) use `commandType` and `eventType` exclusively. The `templateId` concept belongs to the transport/codec layer and is never referenced by application code.

| Message | SBE Message ID (templateId) | Payload Discriminator Field | Payload Discriminator Values |
|---------|-----------------------------|-----------------------------|------------------------------|
| MatchingCommand | 1 | `commandType` (byte 0) | 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll, 5=StateTransition, 6=KillSwitchSession, 7=KillSwitchFirm, 8=KillSwitchAccount, 9=CloseDay (T-0523; was EodCut), and later values per `api-contracts.md` |
| MatchingEvent | 2 | `eventType` (byte 0) | 1=ExecReport, 2=BookChanged, 3=PriceReference, 4=BustCorrection, 5=PhaseChange, 6=KillSwitchAck |
| BustCorrectionEvent | 9 | `eventType` (byte 0) | 4=BustCorrection (always) |
| PriceReference | 3 | `eventType` (byte 0) | 3=PriceReference (dedicated message for session SPSC routing) |
| BookChanged | 4 | (no payload discriminator) | Dedicated message for market data path |
| RfqCommand | 5 | `commandType` (byte 0) | 1=QuoteRequest, 2=Quote, 3=QuoteCancel, 4=QuoteResponse, 5=TimerExpiry |
| RfqEvent | 6 | `eventType` (byte 0) | 1=QuoteRequestBroadcast, 2=QuoteStatusUpdate, 3=QuotePresented, 4=TradeExecuted, 5=RfqCancelled, 6=QuoteExpired |
| AdminCommand | 7 | `commandType` (byte 0) | 1=HaltInstrument, 2=ResumeInstrument, 3=ResumeInstrumentAuction, 4=SuspendInstrument, 5=UnsuspendInstrument, 6=TriggerIntradayAuction, 7=KillSwitchSession, 8=KillSwitchFirm, 9=KillSwitchAccount, 10=SuspendParticipant, 11=UnsuspendParticipant, 12=BlockTarget, 13=UnblockTarget, 14=QueryBlocked, 20=QueryInstrumentState, 21=QueryInstrumentBook, 22=QueryAllInstruments, 23=QueryAllSessions, 24=QuerySessionDetail, 25=QueryParticipant, 26=QuerySystemHealth |
| AdminResponse | 8 | `status` (byte 0) | 0=OK, 1=Error, 2=InvalidState, 3=NotFound, 4=Timeout, 5=NotLeader, 6=Unauthorized, 7=BadRequest, 8=RateLimited |

On the matching-to-session SPSC (outbound events), the session-layer consumer reads `eventType` from byte offset 0 and dispatches:
- `1` (ExecReport): full 136-byte `MatchingEvent` decode, routed to `ExecutionReportBuilder`
- `3` (PriceReference): 24-byte `PriceReference` decode, routed to `BestPriceCache`
- `4` (BustCorrection): 168-byte `BustCorrectionEvent` decode (templateId=9); routed to `BustCorrectionCommandHandler` in `market-session`
- `5` (PhaseChange): 136-byte `MatchingEvent` decode; `orderId` field carries instrumentId; `execType` carries `TradingState` ordinal; routed to the market data layer's phase-change SPSC queue
- `6` (KillSwitchAck): 136-byte `MatchingEvent` decode; routed to the RFQ engine via `forwardKillSwitchToRfqEngine()`

BookChanged events flow on a separate off-path queue/log and are never intermixed with ExecReport or PriceReference on the session SPSC.

### 1.4 Enum Wire Values

All enums use compact sequential integer wire values for array-indexable lookup. The translation to FIX 4.4 symbolic values happens once at the session layer boundary.

**commandType (MatchingCommand):**

| Value | Name |
|-------|------|
| 1 | NewOrder |
| 2 | Cancel |
| 3 | CancelReplace |
| 4 | CancelAll |
| 5 | StateTransition |
| 6 | KillSwitchSession |
| 7 | KillSwitchFirm |
| 8 | KillSwitchAccount |

**eventType (MatchingEvent):**

| Value | Name | Description |
|-------|------|-------------|
| 1 | ExecReport | Order lifecycle event; full 52-byte decode |
| 2 | BookChanged | Off-path; never on session SPSC |
| 3 | PriceReference | Best bid/ask update for `BestPriceCache`; 24-byte decode |
| 4 | PhaseChange | Instrument state machine transition; carries `TradingState` ordinal in `execType` field |
| 5 | KillSwitchAck | Kill switch signal to RFQ engine; scope in `execType` field; target id in `orderId` field |

**side:**

| Value | Name | FIX Tag 54 |
|-------|------|-----------|
| 0 | Buy | 1 |
| 1 | Sell | 2 |

**orderType:**

| Value | Name | FIX OrdType |
|-------|------|------------|
| 0 | Limit | 2 |
| 1 | Market | 1 |
| 2 | IOC | 2 (with TIF=3) |
| 3 | FOK | 2 (with TIF=4) |
| 4 | Stop | 3 |
| 5 | StopLimit | 4 |

**execType (MatchingEvent):**

| Value | Name | FIX 4.4 Wire | Notes |
|-------|------|-------------|-------|
| 0 | New | `0` | |
| 1 | PartialFill | `F` | SBE distinguishes via leavesQty > 0 |
| 2 | Fill | `F` | SBE distinguishes via leavesQty = 0 |
| 3 | Cancelled | `4` | SBE value 3 differs from FIX value `4` |
| 4 | Rejected | `8` | SBE value 4 differs from FIX value `8` |
| 5 | Replace | `5` | |
| 6 | Expired | `C` | |

The `ExecutionReportBuilder` in `market-session` translates SBE numeric values to FIX 4.4 wire characters. PartialFill (1) and Fill (2) both map to `F` (Trade); the distinction is conveyed by `leavesQty`.

---

## 2. Codec Contracts

### 2.1 Codec\<C, E\> Interface

Defined in `market-api` (dependency-free). Uses `java.nio.ByteBuffer` to avoid Agrona dependency at the API level.

```java
public interface Codec<C, E> {
    int encode(C command, ByteBuffer buffer, int offset);
    E decode(ByteBuffer buffer, int offset);
    int encodeEvent(E event, ByteBuffer buffer, int offset);
    C decodeCommand(ByteBuffer buffer, int offset);
}
```

Key constraints:
- Not thread-safe. Each encoding/decoding thread owns its own `Codec` instance (or uses thread-local instances).
- Implementations pre-allocate internal buffers at construction time.
- Zero-copy flyweights returned by `decode`/`decodeCommand` are valid only until the next decode call.
- Malformed input throws `IllegalArgumentException`; the calling transport catches this and logs without crashing the consumer thread.

### 2.2 SbeCodec

Production default. Lives in `market-transport`. Zero-allocation on every encode/decode call.

```java
public class SbeCodec implements Codec<MatchingCommand, MatchingEvent> {

    // Pre-allocated at construction -- no per-call allocation
    private final UnsafeBuffer encodeBuffer = new UnsafeBuffer(new byte[72]);
    private final MatchingCommandEncoder commandEncoder = new MatchingCommandEncoder();
    private final MatchingCommandDecoder commandDecoder = new MatchingCommandDecoder();
    private final MatchingEventEncoder eventEncoder = new MatchingEventEncoder();
    private final MatchingEventDecoder eventDecoder = new MatchingEventDecoder();

    @Override
    public int encode(MatchingCommand cmd, ByteBuffer buffer, int offset) {
        commandEncodeBuffer.wrap(buffer, offset, 144);  // pre-allocated per-session; no heap alloc
        commandEncoder.wrap(wrapped, 0);
        commandEncoder.commandType((short) cmd.commandType());
        commandEncoder.sessionId(cmd.sessionId());
        commandEncoder.instrumentId(cmd.instrumentId());
        commandEncoder.orderId(cmd.orderId());
        commandEncoder.side((short) cmd.side());
        commandEncoder.orderType((short) cmd.orderType());
        commandEncoder.accountId(cmd.accountId());
        commandEncoder.firmId(cmd.firmId());
        commandEncoder.price(cmd.price());
        commandEncoder.stopPrice(cmd.stopPrice());
        commandEncoder.quantity(cmd.quantity());
        commandEncoder.displayQuantity(cmd.displayQuantity());
        commandEncoder.minQuantity(cmd.minQuantity());
        return 72;
    }

    @Override
    public MatchingCommand decodeCommand(ByteBuffer buffer, int offset) {
        commandEncodeBuffer.wrap(buffer, offset, 144);  // pre-allocated per-session; no heap alloc
        commandDecoder.wrap(wrapped, 0, commandDecoder.sbeBlockLength(),
                           commandDecoder.sbeSchemaVersion());
        // Returns flyweight backed by the buffer -- valid until next decode
        return commandDecoder;
    }
    // encodeEvent / decode follow the same pattern for MatchingEvent
}
```

**Critical property:** The `UnsafeBuffer` wrapping in the encode path reuses the caller-provided `ByteBuffer`. No intermediate `byte[]` is allocated. The SBE-generated encoder writes field values directly into the buffer at computed offsets using `unsafe.putLong()`, `unsafe.putInt()`, etc.

**Flyweight validity contract:** The object returned by `decodeCommand()` or `decode()` is a flyweight backed by the source buffer. It remains valid only until:
- The next `decodeCommand()` or `decode()` call on the same `SbeCodec` instance, or
- The underlying buffer is reused by the transport.

Callers must consume all field values before the next decode. This is naturally satisfied by the matching layer's single-threaded processing model: each command is fully processed before the next is read.

### 2.3 TextCodec

Development and debugging codec. Lives in `market-transport`. May allocate (acceptable since it is never used on the production hot path).

Encodes commands and events as pipe-delimited `key=value` pairs, one message per line. Numbers are decimal integers. Prices are fixed-point × 10⁹ (no decimal representation). Enums use human-readable text names.

```
type=NewOrder|instId=1|orderId=281474976710656|side=B|orderType=Limit|acct=42|firmId=0|px=123000000000|stopPx=0|qty=100|displayQty=0|minQty=0
type=ExecReport|orderId=281474976710656|execType=PartialFill|lastPx=123000000000|lastQty=40|leavesQty=60|cumQty=40
type=BookChanged|instId=1|bidPx1=123000000000|bidQty1=500|askPx1=123100000000|askQty1=300
type=PriceReference|instId=1|bestBidPx=123000000000|bestAskPx=123100000000
```

**Coverage:** TextCodec supports `MatchingCommand`, `MatchingEvent`, `BookChanged`, and `PriceReference` only. RfqCommand and RfqEvent are not supported -- the RFQ engine uses SbeCodec in Topology B/C and direct object references in Topology A. AdminCommand and AdminResponse are encoded separately by the dedicated admin transport and are not handled by this codec.

**TextCodec enum mappings:**

| Field | Text Values | SBE Values |
|-------|------------|------------|
| side | `B`, `S` | 0, 1 |
| orderType | `Limit`, `Market`, `IOC`, `FOK`, `Stop`, `StopLimit` | 0-5 |
| execType | `New`, `PartialFill`, `Fill`, `Cancelled`, `Rejected`, `Replace`, `Expired` | 0-6 |
| type (command) | `NewOrder`, `Cancel`, `CancelReplace`, `CancelAll`, `StateTransition`, `KillSwitchSession`, `KillSwitchFirm`, `KillSwitchAccount` | 1-8 |
| type (event) | `ExecReport`, `BookChanged`, `PriceReference`, `PhaseChange`, `KillSwitchAck` | 1-5 |

### 2.4 Cross-Codec Consistency

Both codecs must produce semantically identical results for the same input. Consistency is enforced by:

1. **Shared accessor interfaces:** Both `SbeCodec` and `TextCodec` read from and write to the same `MatchingCommand` / `MatchingEvent` interfaces. The codec never interprets business logic -- it only serializes accessor values.

2. **Round-trip invariant:** For any message `M`, `decode(encode(M)) == M` for both codecs. The field set, semantics, and zero-fill rules for unused fields are identical.

3. **Enum value source of truth:** The `market-api` enums (`CommandType`, `ExecType`, `OrderType`, `Side`) carry both the SBE wire value (sequential integer) and the text label. TextCodec uses the enum name; SbeCodec uses `wireValue()`.

4. **Price representation:** Both codecs transmit prices as raw fixed-point integers (price × 10⁹, `PriceScale`, ADR 046). Neither codec applies any scaling or decimal conversion. The schema versions and store guards for the scale are listed in [cross-cutting/serialization.md §4](cross-cutting/serialization.md#price-scale-and-version-guards-adr-046-t-0290).

5. **Testing strategy:** Integration tests encode a message with one codec and decode with the other, verifying field-level equality. This catches any drift between the two implementations.

---

## 3. Buffer Management

### 3.1 Allocation Strategy

The system achieves allocation-free encoding/decoding on the hot path through three mechanisms:

**Per-thread pre-allocated encode buffers:**

Each thread that encodes or decodes owns pre-allocated `UnsafeBuffer` instances sized to the maximum message length. These are allocated once at startup (or thread creation) and reused for every encode/decode call.

```java
// Per-session thread: pre-allocated at session handler construction
private final UnsafeBuffer commandEncodeBuffer = new UnsafeBuffer(new byte[72]);
private final MatchingCommandEncoder encoder = new MatchingCommandEncoder();

// Per-matching thread: pre-allocated at InstrumentProcessor construction
private final UnsafeBuffer eventEncodeBuffer = new UnsafeBuffer(new byte[52]);
private final MatchingEventEncoder encoder = new MatchingEventEncoder();
```

**Per-instrument BookChanged buffer pool:**

Since `depth` is fixed at startup, each instrument maintains a pool of pre-allocated `DirectBuffer`s sized to `8 + depth * 32` bytes. The matching thread claims a buffer from the pool, writes the depth snapshot, and enqueues the buffer reference. The `BookChangeConsumer` releases the buffer back to the pool after reading.

```
Pool size per instrument: configurable, default = 4 buffers
Buffer size: 8 + depth * 32 bytes
Ownership: matching thread writes -> off-path queue -> BookChangeConsumer reads -> returns to pool
```

This eliminates per-event allocation on the matching thread for market data. The pool is bounded; if all buffers are in-flight, the matching thread skips the BookChanged event (acceptable for off-path market data -- the next book change will capture the current state).

**Transport-owned receive buffers:**

`SocketTransport` and `HighPerfTransport` own receive buffers that are reused across reads. The SBE decoder wraps the transport's receive buffer directly -- no copy. The flyweight returned by `decode()` is backed by this buffer and is valid only until the next read.

### 3.2 Flyweight Lifecycle

The flyweight pattern (SBE-generated encoders/decoders wrapping a `DirectBuffer`) requires careful lifecycle management:

```
 [Session Thread]                 [SocketTransport]              [Matching Thread]
       |                                 |                              |
  encode(cmd, buf, 0)                    |                              |
  --> encoder.wrap(buf, 0)               |                              |
  --> encoder.orderId(...)               |                              |
  --> transport.send(buf, 72)  --------> |                              |
       |                          write(buf) to socket                  |
       |                                 |  -----read(recvBuf)--------> |
       |                                 |                     decoder.wrap(recvBuf, 0)
       |                                 |                     cmd = decoder (flyweight)
       |                                 |                     process(cmd)
       |                                 |                     // cmd is INVALID after
       |                                 |                     // next decoder.wrap() call
```

**Rules:**
- Never store a flyweight reference beyond the current processing iteration.
- The matching layer processes each decoded command fully (submit to engine, produce events, enqueue events) before the next decode call.
- In single-process topology, `InProcessTransport` passes POJO references -- no flyweight lifecycle concern.

### 3.3 Zero-Copy Data Path (Topology B/C)

The fully zero-copy path from session encode through sequencer log to matching decode:

1. **Session thread** encodes `MatchingCommand` into pre-allocated `UnsafeBuffer` (72 bytes, no allocation).
2. **Transport** sends the buffer contents to the sequencer (socket write or Aeron publication -- no intermediate copy).
3. **Sequencer** reads incoming bytes into its receive buffer, prepends an 8-byte sequence number header, and appends the resulting frame to Chronicle Queue (memory-mapped write -- no heap copy).
4. **Matching layer** tails Chronicle Queue via `SequencerLogTransport`. Chronicle Queue's tailer returns a `DirectBuffer` pointing into the memory-mapped file -- no copy. The decoder wraps this buffer directly.
5. **Matching layer** processes the command, produces events, encodes each event into a pre-allocated `UnsafeBuffer`, and enqueues to the session's SPSC (or writes to the event log).

At no point in steps 1-5 is a heap object allocated per command. Buffer reuse is thread-local and deterministic.

---

## 4. Serialization Boundary Map

### 4.1 Topology A (Single Process)

No serialization occurs. All layers share one process. `InProcessTransport` passes object references through JCTools queues.

```
Session Thread                   Matching Thread
     |                                |
  MatchingCommand (POJO)              |
  --> MpscArrayQueue.offer(cmd) ----> |
     |                       cmd = queue.poll()
     |                       process(cmd)
     |                       events = submit(cmd)
     |                       for each event:
     |  <--- SpscArrayQueue.offer(event) --|
  event = queue.poll()                |
  buildExecReport(event)              |
```

No codec is instantiated. No encoding overhead. `MatchingCommand` and `MatchingEvent` are mutable POJO implementations of the accessor interfaces.

### 4.2 Topology B (Multi-Process, Single Machine)

Four serialization boundaries with SbeCodec (or TextCodec for debugging):

```
[Session Process]               [Sequencer Process]           [Matching Process]
     |                                |                              |
  SbeCodec.encode(cmd)                |                              |
  --> SocketTransport.send() -------> |                              |
     |                     recv() -> prepend seqNo                   |
     |                     ChronicleQueue.append(frame)              |
     |                                |  ----CQ tailer-------------> |
     |                                |              SbeCodec.decodeCommand()
     |                                |              process(cmd)
     |                                |              SbeCodec.encodeEvent(event)
     |  <----- SocketTransport.send() --------------------------------|
  SbeCodec.decode(event)              |                              |
  buildExecReport(event)              |                              |
     |                                |                              |
                                      |     [Market Data Process]    |
                                      |              |               |
                                      |              | <--CQ tailer--|
                                      |     decode BookChanged       |
                                      |     update DepthCache        |
```

| Boundary | Direction | Codec | Transport | Message |
|----------|-----------|-------|-----------|---------|
| Session to Sequencer | Outbound | SbeCodec | SocketTransport | MatchingCommand (72 bytes) |
| Sequencer to Matching | Outbound | None (raw bytes) | SequencerLogTransport (CQ tailer) | SequencedCommand (8 + 72 = 80 bytes) |
| Matching to Session | Return | SbeCodec | SocketTransport | MatchingEvent (52 bytes) or PriceReference (24 bytes) |
| Matching to Market Data | Off-path | SbeCodec | BookChangedLogTransport (CQ) | BookChanged (8 + levels * 16 bytes) |
| Matching to Audit | Off-path | SbeCodec | Event log (CQ tailer) | MatchingEvent (52 bytes) |
| Session to RFQ Engine | Outbound | SbeCodec | SocketTransport | RfqCommand (72 bytes) |
| RFQ Engine to Session | Return | SbeCodec | SocketTransport | RfqEvent (48 bytes) |
| Admin to Market Process | Direct | SbeCodec (AdminCommand) | SocketAdminTransport | AdminCommand (28 bytes) / AdminResponse (19 + variable bytes) |

### 4.3 Topology C (Multi-Machine)

Same serialization boundaries as Topology B, but `HighPerfTransport` (Aeron UDP) replaces `SocketTransport` for the session-to-sequencer and matching-to-session paths. BookChanged events use Aeron multicast instead of Chronicle Queue.

| Boundary | Transport Change from B |
|----------|------------------------|
| Session to Sequencer | Aeron UDP (fixed-size binary frames required) |
| Matching to Session | Aeron UDP |
| Matching to Market Data | Aeron multicast (replaces CQ tailer) |
| Sequencer log | Chronicle Queue (unchanged -- co-located with sequencer) |

**Constraint:** `HighPerfTransport` requires fixed-size binary frames. TextCodec is not compatible with Topology C.

### 4.4 Transport x Codec Compatibility Matrix

| Transport | SbeCodec | TextCodec | No Codec |
|-----------|----------|-----------|----------|
| InProcessTransport | N/A | N/A | Object references |
| SocketTransport | Supported | Supported | - |
| HighPerfTransport (Aeron) | Supported | Not supported | - |
| DurableTransport (Chronicle Queue) | Always binary | Not supported | - |
| SequencerLogTransport | Raw bytes (no codec) | - | Sequencer is schema-agnostic |

---

## 5. Sequencer Log Format

### 5.1 SequencedCommand Frame Layout

The sequencer prepends an 8-byte header to each command payload. The command bytes are copied verbatim -- the sequencer is schema-agnostic and never inspects the payload.

```
+-------------------+-----------------------------------+
| Sequence Number   | Original Command Payload          |
| (int64, 8 bytes)  | (variable, copied verbatim)       |
+-------------------+-----------------------------------+
```

For `MatchingCommand`: total frame = 8 + 72 = 80 bytes.
For `RfqCommand`: total frame = 8 + 72 = 80 bytes.

**Sequence number properties:**
- Monotonically increasing (gap-free within a matching shard)
- Assigned by `SequencerProcessor` from `SequenceNumberStore`
- Unique within a shard
- Global ordering: all commands for a given shard share a single sequence, regardless of originating session

### 5.2 SequencerLogWriter

```java
public class SequencerLogWriter {
    private final ChronicleQueue queue;    // memory-mapped log
    private final ExcerptAppender appender; // single-appender rule: one writer per queue

    public void append(long sequenceNumber, DirectBuffer payload, int payloadLength) {
        try (DocumentContext dc = appender.writingDocument()) {
            Wire wire = dc.wire();
            wire.write().int64(sequenceNumber);
            wire.write().bytes(payload, 0, payloadLength);
        }
    }
}
```

**Single-appender rule:** Chronicle Queue enforces a single appender per queue instance. The `SequencerProcessor` is single-threaded per shard, satisfying this constraint by construction.

### 5.3 SequencerLogTransport

The matching layer's inbound transport in Topology B/C. Both primary and standby matching processes instantiate independent tailers over the same Chronicle Queue files.

```java
public class SequencerLogTransport implements Transport<MatchingCommand, MatchingEvent> {
    private final ExcerptTailer tailer;
    private final UnsafeBuffer readBuffer = new UnsafeBuffer(new byte[80]);

    @Override
    public MatchingCommand poll() {
        try (DocumentContext dc = tailer.readingDocument()) {
            if (!dc.isPresent()) return null;
            Wire wire = dc.wire();
            long seqNo = wire.read().int64();
            wire.read().bytes(readBuffer, 0, 72);
            // Returns flyweight wrapped around readBuffer at offset 0
            // Caller processes command before next poll()
            decoder.wrap(readBuffer, 0, ...);
            return decoder; // flyweight valid until next poll()
        }
    }
}
```

The tailer reads from the memory-mapped file with zero copy -- Chronicle Queue maps the file into process memory and the `ExcerptTailer` returns a pointer into the mapped region.

### 5.4 Sequencer Recovery

On restart, the sequencer:
1. Reads `SequenceNumberStore` to find the last assigned sequence number N.
2. Resumes assigning from N+1.
3. The log itself is durable (memory-mapped file segments); no commands are lost.

Matching processes resume tailing from their last confirmed position (stored in `WatermarkStore`).

---

## 6. Chronicle Queue Serialization

### 6.1 Usage Points

Chronicle Queue is used at four persistence points (Topology B/C only; no-op in Topology A):

| Log | Owner | Writer | Reader(s) | Frame Content |
|-----|-------|--------|-----------|---------------|
| Command log | Sequencer | `SequencerLogWriter` | Matching primary, Matching standby (via `SequencerLogTransport`) | 8-byte seqNo + 72-byte command payload |
| Event log | Matching layer | `EventLogWriter` | Audit (`AuditTradeRecorder`, T-0307), Session (`EventLogCatchUpReader` on restart) | 52-byte `MatchingEvent` |
| BookChanged log | Matching layer | `BookChangedLogWriter` | Market data (`BookChangeConsumer` via `BookChangedLogTransport`) | Variable: 8 + levels * 16 bytes |
| OrderContext log | Session layer | `OrderContextStore` | Session layer (full replay on restart) | Serialized `OrderContext` fields |

### 6.2 Command Log Details

- **Location:** Co-located with the sequencer process.
- **Segment size:** Configured per deployment (Chronicle Queue default: 64MB segments).
- **Retention:** After a valid snapshot is confirmed by the matching layer, log segments whose end position precedes the snapshot position are eligible for deletion.
- **Recovery source:** The command log serves simultaneously as the durable record, the recovery source for the matching layer, and the replication channel for the standby.

### 6.3 Event Log Details

- **Location:** Co-located with the matching process.
- **Content:** Every `MatchingEvent` produced by the matching layer is appended after processing.
- **Consumers:** The audit layer tails this log from the position its store keeps (T-0307). The session layer reads it on restart from its `SessionEventLogWatermark` position.
- **Retention:** Independent configurable retention period.

### 6.4 BookChanged Log Details (Topology B Only)

- **Location:** Co-located with the matching process.
- **Content:** `BookChanged` events written by `BookChangedLogWriter`.
- **Consumer:** `BookChangeConsumer` in the market data process tails via `BookChangedLogTransport`.
- **Alternative (Topology C):** Replaced by Aeron multicast publication; no Chronicle Queue log for BookChanged.

### 6.5 OrderContext Log Details

- **Location:** Co-located with the session process.
- **Content:** Append-only log of `OrderContext` mutations.
- **Recovery:** On restart, the store is fully rebuilt by replaying the log from the beginning (P-08 hard requirement -- partial recovery is not acceptable).
- **Rationale:** An incomplete `OrderContextStore` would break `clOrdId` uniqueness checks, `pendingReplace` tracking, and cancel-on-disconnect cancel accounting.

### 6.6 Snapshot Format

Snapshots are written by `SnapshotWriter` at a configurable interval (`market.persistence.snapshot-interval-seconds`). One snapshot file per instrument.

```
+---------------------+
| Snapshot Header     |
|   instrumentId: i32 |
|   seqPosition: i64  |  <-- sequencer log position at time of capture
|   timestamp: i64    |
+---------------------+
| Order Book State    |
|   bid levels        |
|   ask levels        |
|   per-level queues  |
+---------------------+
| Stop List State     |
|   trigger prices    |
|   per-price stops   |
+---------------------+
```

On recovery, `SnapshotLoader` loads the latest valid snapshot per instrument, then `SequencerLogReplayer` replays commands from the snapshot's `seqPosition` forward, skipping any `seqNo <= lastApplied`.

---

## 7. Market Data Encoding

### 7.1 Internal Encoding (BookChanged)

The matching layer encodes BookChanged events using the SBE layout described in section 1.2. The encoding path on the matching thread:

```java
// InstrumentProcessor -- after each book-changing operation
DirectBuffer buffer = bookChangedBufferPool.claim(); // pre-allocated, no allocation
if (buffer == null) return; // pool exhausted, skip this update (acceptable)

int offset = 0;
buffer.putInt(offset, instrumentId);          offset += 4;
buffer.putByte(offset, (byte) bidCount);      offset += 1;
buffer.putByte(offset, (byte) askCount);      offset += 1;
offset += 2; // padding

// Write bid levels (best first, descending price)
bidSide.forEach((key, queue) -> {
    buffer.putLong(offset, actualPrice(key));  offset += 8;
    buffer.putLong(offset, aggregateQty);      offset += 8;
}, depth);

// Write ask levels (best first, ascending price)
askSide.forEach((key, queue) -> {
    buffer.putLong(offset, key);               offset += 8;
    buffer.putLong(offset, aggregateQty);      offset += 8;
}, depth);

offPathQueue.offer(buffer); // enqueue reference, no copy
```

### 7.2 External Encoding (FIX MarketDataSnapshotFullRefresh)

The market data layer's `SnapshotPublisher` reads from `DepthCache` and encodes FIX 4.4 `MarketDataSnapshotFullRefresh` (MsgType=W) using QuickFIX/J's message builder. This encoding is off the matching hot path and may allocate.

The FIX message includes:
- Up to `depth` bid and ask `NoMDEntries` groups
- Each entry: `MDEntryType` (0=Bid/1=Offer), `MDEntryPx` (decimal from fixed-point), `MDEntrySize` (quantity)

### 7.3 Incremental Market Data Feed

For bandwidth-efficient deep-book distribution, the system also supports incremental book deltas (add/modify/delete). The incremental feed uses the same `BookChanged` encoding but marks individual level changes rather than full snapshots. Subscribers receive periodic full snapshots interleaved with incremental updates.

---

## 8. Configuration

### 8.1 Codec and Transport Selection

```yaml
market:
  transport:
    type: IN_PROCESS    # IN_PROCESS | SOCKET | HIGH_PERF
  codec:
    type: SBE           # SBE | TEXT (ignored when transport is IN_PROCESS)
```

| `transport.type` | `codec.type` | Behavior |
|-----------------|-------------|----------|
| `IN_PROCESS` | *(ignored)* | No codec instantiated; object references via JCTools queues |
| `SOCKET` | `SBE` | SbeCodec over NIO TCP with length-prefixed frames |
| `SOCKET` | `TEXT` | TextCodec over NIO TCP; for debugging |
| `HIGH_PERF` | `SBE` | SbeCodec over Aeron IPC/UDP; production hot path |
| `HIGH_PERF` | `TEXT` | **Invalid** -- rejected at startup by `MarketConfigValidator` |

### 8.2 Persistence Configuration

```yaml
market:
  persistence:
    enabled: true                    # false in Topology A
    command-log-path: ./data/seq     # sequencer command log directory
    event-log-path: ./data/events    # matching event log directory
    snapshot-path: ./data/snapshots  # snapshot directory
    snapshot-interval-seconds: 300   # snapshot every 5 minutes
```

### 8.3 Market Data Buffer Configuration

```yaml
market:
  market-data:
    depth: 5                         # fixed at startup; determines buffer size
    # Per-instrument buffer pool size is derived:
    # bufferSize = 8 + depth * 32 = 168 bytes
    # poolSize per instrument = 4 (default)
```

---

## 9. Design Notes

### 9.1 Why SBE Over Other Binary Formats

SBE was designed specifically for financial messaging systems. Key properties:

- **Fixed-size messages:** MatchingCommand (144 bytes), MatchingEvent (136 bytes), RfqCommand (72 bytes), RfqEvent (48 bytes), AdminCommand (32 bytes), AdminResponse (280 bytes), BustCorrectionEvent (168 bytes). Fixed sizes enable pre-allocation and eliminate length-parsing overhead.
- **Zero-copy flyweight pattern:** SBE-generated decoders wrap the source buffer directly. No deserialization step, no intermediate object creation.
- **Cache-line friendliness:** The 144-byte MatchingCommand fits within three x86 cache lines (192 bytes). The matching-critical first 72 bytes fit in two cache lines. Sequential field access has excellent spatial locality.
- **Schema evolution policy:** (1) The `version` attribute in `<sbe:messageSchema>` is incremented on every schema change. (2) New fields are added at the end of the fixed block; old consumers see zeros for new fields (backward-compatible). (3) Template IDs are stable and never reassigned. (4) In Topology B/C, a startup version handshake is recommended: the sequencer logs its schema version; consumers compare on first frame and log WARN on mismatch. (5) The sequencer is schema-agnostic (ADR 010) and requires no changes for payload field additions.
- **5-10x smaller than FIX text:** A MatchingCommand is 72 bytes in SBE vs. 200-500 bytes as a FIX tag-value string.

### 9.2 Why the Sequencer is Schema-Agnostic

The sequencer treats every command payload as an opaque byte blob. It reads nothing from the payload; it only prepends a sequence number and appends the frame to the log. This design provides:

- **Tolerance to schema evolution:** Adding, removing, or reordering fields in `MatchingCommand` or `RfqCommand` requires no change to the sequencer.
- **Clean separation of concerns:** The sequencer is concerned with ordering and durability; message semantics belong to the matching layer.
- **Simplified failover:** The sequencer has no domain state -- only a monotonic counter and a log. Its recovery is trivially reading the last sequence number from `SequenceNumberStore`.

### 9.3 Allocation-Free Guarantee Scope

The allocation-free guarantee (TC-1) applies to the execution critical path in Topology B/C:

```
Inbound queue -> SBE decode -> matching engine -> SBE encode -> outbound queue
```

The following paths may allocate and are explicitly excluded:
- TextCodec (development/debugging only)
- FIX message construction (QuickFIX/J uses String-based FIX messages; off the matching thread)
- Snapshot writing (periodic, off the matching thread)
- Audit log writing (off-path)
- OrderContext creation (session thread, not matching thread)
- Topology A (allocation-free is not a requirement; retained on a best-effort basis)

### 9.4 Length-Prefixed Framing (SocketTransport)

`SocketTransport` uses a 4-byte length prefix before each message:

```
+------------------+-------------------+
| Length (int32)   | Message Payload   |
| (4 bytes, BE)    | (length bytes)    |
+------------------+-------------------+
```

This allows the receiver to read exactly `length` bytes for the payload, supporting both fixed-size (MatchingCommand, MatchingEvent) and variable-size (BookChanged) messages over the same transport.

### 9.5 Event Routing and Multi-Type SPSC Channels

The per-session SPSC channel carries `MatchingEvent` (ExecReport, 52 bytes), `PriceReference` (24 bytes), `PhaseChange` (52 bytes, same layout as MatchingEvent), and `KillSwitchAck` (52 bytes, same layout as MatchingEvent). The consumer discriminates by reading byte 0 (`eventType`):

- `eventType=1`: read 52 bytes as ExecReport
- `eventType=3`: read 24 bytes as PriceReference
- `eventType=4`: read 52 bytes as PhaseChange
- `eventType=5`: read 52 bytes as KillSwitchAck

This avoids dedicating separate queues for each event variant. The message sizes differ (PriceReference is 24 bytes), so the SPSC must handle variable-length entries or pad PriceReference to 52 bytes. The implementation pads PriceReference to 52 bytes for uniform queue slot sizing, with 28 bytes of unused padding.

### 9.6 RFQ Serialization Constraints

RfqCommand and RfqEvent follow the same SBE flyweight pattern as MatchingCommand and MatchingEvent, with the same allocation-free guarantees in Topology B/C. Key differences:

- TextCodec does not support RFQ messages. This is a deliberate simplification -- RFQ debugging uses SBE with a hex dump tool or Topology A (object references).
- RFQ timer commands (`TimerExpiry`) are synthetic (no FIX origin). They are pre-allocated from a per-thread pool and encoded identically to session-originated RfqCommands.
- The RFQ sequencer log is independent from the matching sequencer log. Each has its own sequence number space and Chronicle Queue instance.

### 9.7 Admin Channel Serialization

The admin channel uses a dedicated SBE schema (templateId=7 for AdminCommand, templateId=8 for AdminResponse) that is entirely separate from the matching hot path. Admin messages are never routed through the sequencer log. The `SocketAdminTransport` uses length-prefixed framing (same 4-byte prefix as `SocketTransport`) with pre-allocated `UnsafeBuffer` instances. The admin channel is not on the latency-critical path; `SocketAdminTransport` uses a `ReentrantLock` for thread safety on the shared socket.

The `commandType` values in `AdminCommand` (templateId=7) are a separate namespace from the `commandType` values in `MatchingCommand` (templateId=1). Business logic modules never see `AdminCommand` bytes directly; they receive decoded `AdminCommand` records from `AdminCommandListener`.

---

## Change Log

| Date | Change | Reason |
|------|--------|--------|
| 2026-03-18 | Updated `MatchingEvent` SBE schema: `blockLength` changed from `44` to `52`; added `eventSeqNo` field (id=8, int64, offset=42); updated padding note to 2 bytes at offset 50-51; added semantic note explaining `eventSeqNo` is the Chronicle Queue index assigned by `EventLogWriter` and is used for deduplication after unplanned failover | CM-01: `api-contracts.md` §MatchingEvent and updated `market-api.md` define `eventSeqNo` (8 bytes, int64) as a required field; the previous `blockLength=44` omitted this field entirely |
| 2026-03-18 | Updated all size references that previously stated `MatchingEvent (44 bytes)` to `MatchingEvent (52 bytes)`: §3.1 pre-allocated buffer size, §4.2 boundary table, §6.1 Chronicle Queue event log frame content, §9.1 fixed-message-size bullet, §9.5 SPSC channel description and padding calculation | CM-01: cascading size corrections required after adding `eventSeqNo` |
| 2026-03-18 | Updated §1.3: renamed section from "templateId Routing" to "SBE Message ID Routing and Payload Discriminators"; added naming clarification explaining the two-level discriminator hierarchy (`templateId` at the SBE framing level vs. `commandType`/`eventType` as payload-level discriminator field names); expanded routing table to show the payload discriminator field name explicitly for each message type; corrected the body paragraph which incorrectly said "session-to-matching SPSC" (should be "matching-to-session SPSC") | AL-03: `market-api.md` standardizes on `commandType` and `eventType` as the authoritative payload-level discriminator names and explicitly distinguishes them from the SBE `templateId` framing concept; this document's section 1.3 conflated the two levels and did not document the field name convention |
| 2026-03-18 | Resolved `commandType` allocation collision between Feature 016 and Feature 020: established canonical values 5=StateTransition (Feature 016), 6=KillSwitchSession, 7=KillSwitchFirm, 8=KillSwitchAccount (Feature 020, shifted up by one from previous 5/6/7). Updated §1.2 MatchingCommand field usage notes, §1.3 routing table, §1.4 commandType enum table, §2.3 TextCodec enum mappings | CM-14: Feature 016 claims commandType=5 for StateTransition; Feature 020 also claimed commandType=5 for KillSwitchSession causing a collision; KillSwitch values shifted to 6/7/8 to resolve |
| 2026-03-18 | Fixed AdminCommand templateId to 7 and AdminResponse templateId to 8. Added AdminCommand (§1.2, templateId=7, 28 bytes) and AdminResponse (§1.2, templateId=8, 19 bytes + variable payload) SBE schema definitions. Updated §1.3 routing table to include AdminCommand and AdminResponse rows. Added §4.2 Admin boundary row. Added §9.7 Admin Channel Serialization design note | CM-15: Feature 021 previously claimed templateId=5 and 6 for AdminCommand/AdminResponse, colliding with RfqCommand=5 and RfqEvent=6; AdminCommand shifted to templateId=7, AdminResponse to templateId=8 |
| 2026-03-18 | Added PhaseChange (eventType=4) and KillSwitchAck (eventType=5) to MatchingEvent enum values: §1.2 MatchingEvent field usage notes, §1.3 routing table eventType column, §1.4 eventType enum table, §2.3 TextCodec type (event) enum mappings, §9.5 SPSC channel dispatch table | CM-19: Feature 016 introduces PhaseChange (eventType=4); Feature 020 introduces KILL_SWITCH_RFQ signal (renamed KillSwitchAck, assigned eventType=5 to avoid collision with PhaseChange=4) |
