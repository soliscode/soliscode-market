# Electronic Market — Serialization

> Wire format, codecs, schema management, and encoding strategy.

---

## 1. Codec Architecture

| Codec | Format | Use Case |
|-------|--------|----------|
| `SbeCodec` | SBE (Simple Binary Encoding) | Production (Topology B/C); zero-copy flyweight encoders/decoders over pre-allocated `DirectBuffer`s |
| `TextCodec` | Pipe-delimited `key=value` | Development and debugging; Jackson-based; covers MatchingCommand, MatchingEvent, BookChanged, PriceReference only |
| In-process object references | None (direct pass) | Topology A (single-process); no encoding or decoding applied |

Codec selection is driven by topology:
- **Topology A:** `InProcessTransport` passes object references directly; no codec wired.
- **Topology B/C:** `SocketTransport` or `HighPerfTransport` delegates to the configured `Codec` (`SBE` or `TEXT`). `HighPerfTransport` does not support text codec.

`RfqCommand` and `RfqEvent` are not supported by `TextCodec` -- the RFQ engine uses `SbeCodec` in Topology B/C and direct object references in Topology A.

## 2. Schema Definition

| Schema File | Format | Generated Output |
|------------|--------|-----------------|
| `market-transport/src/main/resources/*.xml` | SBE XML | Generated Java codecs in `market-transport/target/generated-sources/` |

SBE's code generator runs as a Maven plugin at `generate-sources` phase. The XML schema is the source of truth for all binary message layouts.

## 3. Message Layout

### MatchingCommand (144 bytes)

| Field | Wire Type | Size | Encoding Notes |
|-------|----------|------|---------------|
| templateId (command type) | uint8 | 1 byte | 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll |
| sessionId | uint16 | 2 bytes | Upper 16 bits of orderId; set for CancelAll |
| instrumentId | int32 | 4 bytes | Integer symbol mapping from config |
| orderId | int64 | 8 bytes | Upper 16 bits = sessionId, lower 48 bits = per-session counter |
| side | uint8 | 1 byte | 0=Buy, 1=Sell |
| orderType | uint8 | 1 byte | 0=Limit, 1=Market, 2=IOC, 3=FOK, 4=Stop, 5=StopLimit |
| accountId | int32 | 4 bytes | Integer account ID; 0 if not supplied or SMP=NONE |
| firmId | int32 | 4 bytes | Integer firm ID; 0 if not configured |
| price | int64 | 8 bytes | Fixed-point × 10⁹; 0 for market orders |
| stopPrice | int64 | 8 bytes | Fixed-point × 10⁹; 0 if not applicable |
| quantity | int64 | 8 bytes | Order quantity |
| displayQty | int64 | 8 bytes | Iceberg display clip size; 0 = non-iceberg |
| minQuantity | int64 | 8 bytes | Minimum fill quantity; 0 if not specified |
| *(padding)* | -- | 7 bytes | Alignment to 8-byte boundary |
| receiptTimestampNs | int64 | 8 bytes | Nanosecond receipt timestamp captured in session layer (Feature 028); 0 for CancelAll |
| clOrdId | char[64] | 64 bytes | Client order identity (FIX tag 11); null-padded; empty for CancelAll (Feature 028) |

### MatchingEvent (44 bytes)

| Field | Wire Type | Size | Encoding Notes |
|-------|----------|------|---------------|
| templateId (event type) | uint8 | 1 byte | 1=ExecReport, 2=BookChanged (off-path), 3=PriceReference |
| orderId | int64 | 8 bytes | Key into session-layer OrderContextStore |
| execType | uint8 | 1 byte | 0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired |
| fillPrice | int64 | 8 bytes | Fixed-point × 10⁹; 0 if no fill |
| fillQuantity | int64 | 8 bytes | 0 if no fill |
| leavesQuantity | int64 | 8 bytes | Remaining open quantity |
| cumulativeQuantity | int64 | 8 bytes | Total filled quantity to date |
| *(padding)* | -- | 2 bytes | Alignment |

### PriceReference Event (24 bytes)

| Field | Wire Type | Size | Encoding Notes |
|-------|----------|------|---------------|
| templateId | uint8 | 1 byte | 3=PriceReference |
| *(padding)* | -- | 3 bytes | Alignment |
| instrumentId | int32 | 4 bytes | |
| bestBidPrice | int64 | 8 bytes | Fixed-point × 10⁹; 0 if no bid |
| bestAskPrice | int64 | 8 bytes | Fixed-point × 10⁹; 0 if no ask |

### BookChanged Event (variable size)

| Field | Wire Type | Size | Encoding Notes |
|-------|----------|------|---------------|
| instrumentId | int32 | 4 bytes | |
| bidLevelCount | uint8 | 1 byte | <= configured `depth` |
| askLevelCount | uint8 | 1 byte | <= configured `depth` |
| *(padding)* | -- | 2 bytes | Alignment |
| bidPrices | int64[] | bidCount x 8 bytes | Best bid first (descending) |
| bidQuantities | int64[] | bidCount x 8 bytes | Aggregate per level |
| askPrices | int64[] | askCount x 8 bytes | Best ask first (ascending) |
| askQuantities | int64[] | askCount x 8 bytes | Aggregate per level |

Total: `8 + (bidCount + askCount) x 16` bytes. Max = `8 + depth x 32` bytes.

### RfqCommand (72 bytes)

| Field | Wire Type | Size | Encoding Notes |
|-------|----------|------|---------------|
| commandType | uint8 | 1 byte | 1=QuoteRequest, 2=Quote, 3=QuoteCancel, 4=QuoteResponse, 5=TimerExpiry |
| sessionId | uint16 | 2 bytes | Sender's sessionId |
| side | uint8 | 1 byte | 0=Buy, 1=Sell, 2=TwoWay |
| timerType | uint8 | 1 byte | 1=WindowExpired, 2=QuoteExpired; 0 for non-timer |
| quoteType | uint8 | 1 byte | offset 5; 0=Indicative, 1=Tradeable, 2=RestrictedTradeable, 255=NotSpecified; set only for commandType=2 (Quote); 0 otherwise. See market-api.md §4.7. |
| *(padding)* | -- | 2 bytes | Alignment to 8-byte boundary (offsets 6–7) |
| rfqId | int64 | 8 bytes | |
| quoteId | int64 | 8 bytes | 0 if not applicable |
| instrumentId | int32 | 4 bytes | 0 for timer commands |
| *(padding)* | -- | 4 bytes | |
| bidPrice | int64 | 8 bytes | Fixed-point × 10⁹ |
| askPrice | int64 | 8 bytes | |
| bidQuantity | int64 | 8 bytes | |
| askQuantity | int64 | 8 bytes | |
| quantity | int64 | 8 bytes | |

### RfqEvent (48 bytes)

| Field | Wire Type | Size | Encoding Notes |
|-------|----------|------|---------------|
| eventType | uint8 | 1 byte | 1=QuoteRequestBroadcast, 2=QuoteStatusUpdate, 3=QuotePresented, 4=TradeExecuted, 5=RfqCancelled, 6=QuoteExpired |
| targetSessionId | uint16 | 2 bytes | Recipient sessionId |
| status | uint8 | 1 byte | QuoteStatus or cancel/reject reason |
| *(padding)* | -- | 4 bytes | |
| rfqId | int64 | 8 bytes | |
| quoteId | int64 | 8 bytes | |
| instrumentId | int32 | 4 bytes | |
| side | uint8 | 1 byte | 0=Buy, 1=Sell |
| *(padding)* | -- | 3 bytes | |
| price | int64 | 8 bytes | Fixed-point × 10⁹ |
| quantity | int64 | 8 bytes | |

### AdminCommand (32 bytes, templateId=7)

| Field | Wire Type | Size | Encoding Notes |
|-------|----------|------|---------------|
| commandType | uint8 | 1 byte | 1-26 per Rule AD-9 |
| *(padding)* | — | 1 byte | |
| sessionId | uint16 | 2 bytes | |
| instrumentId | int32 | 4 bytes | |
| firmId | int32 | 4 bytes | |
| accountId | int32 | 4 bytes | |
| parameter | int64 | 8 bytes | General-purpose; scope-dependent |
| correlationId | int64 | 8 bytes | Generated by admin process (Rule AD-9) |

### AdminResponse (280 bytes fixed, templateId=8)

| Field | Wire Type | Size | Encoding Notes |
|-------|----------|------|---------------|
| status | uint8 | 1 byte | 0=OK, 1=ERROR, 2=INVALID_STATE, 3=NOT_FOUND, 4=TIMEOUT, 5=NOT_LEADER, 6=UNAUTHORIZED, 7=BAD_REQUEST, 8=RATE_LIMITED |
| *(padding)* | — | 7 bytes | |
| correlationId | int64 | 8 bytes | Matches originating AdminCommand |
| sequenceNumber | int64 | 8 bytes | For sequenced commands; 0 otherwise |
| payload | char[256] | 256 bytes | Null-padded ASCII; JSON-encoded for queries |

### BustCorrectionEvent (168 bytes, templateId=9)

| Field | Wire Type | Size | Encoding Notes |
|-------|----------|------|---------------|
| eventType | uint8 | 1 byte | Always 4 (BustCorrection) |
| correctionType | uint8 | 1 byte | 0=Bust, 1=Correction |
| sessionId | uint16 | 2 bytes | |
| instrumentId | int32 | 4 bytes | |
| fillIdentity | int64 | 8 bytes | TradeReportID of original fill |
| correctedFillIdentity | int64 | 8 bytes | TradeReportID of correction (0 for bust) |
| buyOrderId | int64 | 8 bytes | |
| sellOrderId | int64 | 8 bytes | |
| buyCumQty | int64 | 8 bytes | |
| sellCumQty | int64 | 8 bytes | |
| buyLeavesQty | int64 | 8 bytes | |
| sellLeavesQty | int64 | 8 bytes | |
| buyCumNotional | int64 | 8 bytes | |
| sellCumNotional | int64 | 8 bytes | |
| buyOrdStatus | uint8 | 1 byte | |
| sellOrdStatus | uint8 | 1 byte | |
| *(padding)* | — | 6 bytes | |
| correctedPrice | int64 | 8 bytes | 0 for bust |
| correctedQuantity | int64 | 8 bytes | 0 for bust |
| originalExecId | char[64] | 64 bytes | Fixed ASCII |

## 4. Versioning and Evolution

- All internal prices are signed 64-bit integer fixed-point values (price × 10⁹), one venue-wide scale held in `com.soliscode.market.api.PriceScale` (`DECIMALS = 9`, `UNIT = 1_000_000_000L`); every encoder, decoder and formatter reads it (ADR 046)
- Unused fields for a given command/event type are set to zero
- SBE schema is the source of truth; generated codecs are regenerated at build time

### Price scale and version guards (ADR 046, T-0290)

| Format or store | Version / guard | At 10⁹ |
|-----------------|-----------------|--------|
| Transport SBE schema (`market-messages.xml`) | `version="7"` | Price fields keep `int64`; the unit changed. Bodies travel without a header, so every process of a venue is upgraded together. `BustCorrectionEvent.buyCumNotional`/`sellCumNotional` are not carried (0) |
| SBE market-data schema (`md-sbe-v1.xml`, id 200) | `version="3"`, `semanticVersion="3.0"` (T-0307) | `Price` is a composite: `int64` mantissa, constant `int8` exponent −9. Version 3: `TradeReport.mechanism` (`TradeMechanism` `ORDER_BOOK` 0 / `RFQ` 1), appended |
| Admin broadcast frame | `MADC` version 2 | Instrument JSON in the decimal form; version 1 refused |
| Venue snapshots | `VSNP` version 3 | Versions 1 and 2 refused |
| Command log, event log (BookChanged and order-context logs under it), Aeron Archive | `price-scale` marker file holding `9` (`PriceScaleMarker`) | Written when the store is empty; a store with data and no marker is refused with a message to start it empty |
| Event-feed checkpoint | `@price-scale=9` line | Missing or different: the feed cold-starts from the start of its sources |
| Reference-price store | FILE: `# price-scale 9` header; JDBC: Flyway V8 | Migrated, not refused: an old file or table is multiplied by 10⁵ |
| Event-feed Kafka state rows (book, trade-stats, instrument-status, reference data) | row version 2 | Prices as decimal strings (`tick`, `lowestPrice`, `highestPrice`, `bidNPx`/`askNPx`, `vwap`, `lastPx`, `referencePrice`). The `trades` record (version 2) carries `px` as a decimal string too |
| Audit trade records (CSV, JSON), EOD corrections file | — | Prices as decimal strings; audit JDBC `fill_price` is `DECIMAL(19,9)` |

`cumNotional` (from which AvgPx is computed) is a 128-bit sum (`WideSum`) in the order context and never crosses a process. AvgPx is `cumNotional / cumQty` rounded half up to 10⁻⁹.

## 5. Performance Characteristics

| Codec | Encode Cost | Decode Cost | Allocation |
|-------|------------|------------|------------|
| `SbeCodec` | ~10-50 ns (flyweight wrap + field writes) | ~10-50 ns (flyweight wrap + field reads) | No -- pre-allocated `DirectBuffer`s, flyweight pattern |
| `TextCodec` | Higher (string formatting) | Higher (string parsing) | Yes -- Jackson-based, allocates strings |
| In-process | Zero | Zero | No -- direct object reference pass |

### Zero-Copy Usage Pattern (SBE)

```java
// Pre-allocate buffers at startup (no per-call allocation)
private final UnsafeBuffer commandBuffer = new UnsafeBuffer(new byte[144]);
private final MatchingCommandEncoder encoder = new MatchingCommandEncoder();

// Encode on each call (no allocation)
public void send(MatchingCommand cmd) {
    encoder.wrap(commandBuffer, 0);
    encoder.templateId(1);
    encoder.orderId(cmd.orderId());
    // ... etc.
    transport.send(commandBuffer);
}
```

### templateId Routing

- `MatchingCommand.templateId`: 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll
- `MatchingEvent.templateId`: 1=ExecReport, 2=BookChanged (off-path queue), 3=PriceReference (session SPSC)
