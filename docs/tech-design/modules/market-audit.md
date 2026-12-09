# market-audit Module Design

> Java design for the `market-audit` module: off-critical-path audit trade records. One recorder
> thread writes one record per side of every trade, order book and RFQ, in every topology. Rewritten
> for T-0307 (ADR 049 §4, §9), which replaced `AuditEventConsumer` (built, never started) and its
> watermark, recovery and writer classes. The system design is Feature 011's design, "Audit trade
> records", and Feature 028's design, "As built (T-0307)".

**Package:** `com.soliscode.market.audit`

---

## 1. Module Constraints

| Constraint | Rationale |
|-----------|-----------|
| Annotation-free | No Spring, no framework annotations. All wiring is in `market-app` (`AuditConfiguration`). JDBC uses raw `java.sql.Connection` and `PreparedStatement`; the `DataSource` is a constructor argument. |
| Depends only on `market-api` at compile time (and, T-0309, Jackson 3 `jackson-databind` for the best-execution JSON lines; no Spring) | Layer isolation. The readers it tails (`EventLogTailer`, `RfqEventReader`) are `market-api` interfaces; `market-app` passes the Chronicle implementations. |
| Off-critical-path only | Nothing here runs on the matching thread. The pollers' feed never makes its producers (the outbound poller, on the order path, and the RFQ response poller) wait: it drops and counts (constitution §4 law 4). |
| No event production | Audit reads events; it never writes to the matching layer, the session layer or a journal. |

---

## 2. Classes

| Class | Kind | Responsibility |
|-------|------|----------------|
| `AuditTradeRecorder` | final class, `Runnable` | The recorder's loop on the `audit-consumer` thread: each source in turn, a batch at a time (`pollOnce`), each batch written with its source's position, a failed batch retried after a back-off. `stop()` from any thread; `run()` drains once more, then closes the sources and the store. |
| `AuditSource` | interface | Where executions come from: `id()` (0 matching, 15 RFQ, -1 the feed), `durable()`, `poll(into, max)` (events read; records added for those audit records), `position()` of the last event read, `close()`. |
| `MatchingJournalSource` | final class | Matching's events from a queue on disk through an `EventLogTailer` opened after the kept position: the event log (persistence), or the matching transport's Chronicle events queue (`ChronicleTransportEventReader`, orchestrated Topology B). Durable, id 0. |
| `RfqJournalSource` | final class | Gone (T-0617, ADR 067): RFQ's source on its cluster is `RfqAuditSource` (`market-app`, §5.2), over RFQ's recorded output. |
| `AuditFeed` | final class | The pollers' feed (Topologies A and C): a bounded ring of pre-allocated primitive slots, many producers and one consumer (Vyukov-style sequence per slot). `offerMatching(MatchingEvent)` and `offerRfq(RfqEvent)` copy the fields of an execution or a trade leg into a slot and never wait; a full ring drops the record, counts it (`dropped()`) and logs at ERROR once a second at most. Capacity a power of two of at least 1,024 (`market.audit.feed-capacity`), else `IllegalArgumentException`. Not durable (id -1, position 0). One feed takes both mechanisms. |
| `AuditStore` | interface | Where records and positions go: `position(source)` (-1 when none is kept), `write(records, source, position)` (source -1: no position), `close()`. A failure throws `AuditWriteException` and nothing counts as written. |
| `FileAuditStore` | final class | Daily files `{dir}/trades-<yyyy-mm-dd>.log` (by the record's trading date), one line per record (`TradeRecordFormatter`), and (T-0309) `{dir}/best-execution-<yyyy-mm-dd>.log`, one JSON line per best-execution record, flushed per batch; then each durable source's position in `{dir}/position-<source>`, written to a temporary file and moved atomically. A stop between the flush and the position repeats that batch's lines at the restart; each line names its source and position, so a reader can drop the repeat. |
| `JdbcAuditStore` | final class | T-0309: best-execution records in `market_rfq_best_execution` (V16), keyed and checked as trade records, an incomplete record not written beside its RFQ's complete one and replaced by it. The `market_trade_records` table: one transaction per batch, each record inserted unless its (`shard_id`, `seq_no`) = (source, position) is already there, and the source's position in `audit_watermarks` (update, else insert). A replay writes nothing twice. A record from the feed (position 0) is not keyed: `shard_id` and `seq_no` are null. H2 and PostgreSQL. |
| `TradeRecord` | record | One side of a trade (§3). Constants `ORDER_BOOK` 0, `RFQ` 1, `SOURCE_MATCHING` 0, `SOURCE_RFQ` 15; `mechanismName()`. |
| `TradeRecords` | final class, static | What audit records of an event: `isRecorded(MatchingEvent)` (an execution report, not a request's refusal, with ExecType 1, 2, 7 or 8); `ofMatching(...)` (a correction's trade id is `fillId ^ Long.MIN_VALUE`, its `refTradeId` the fill; a bust's `refTradeId` the fill); `ofRfq(RfqEvent)` (a `TRADE_EXECUTED` leg: ExecType 2, the trade id, the RFQ id as order, cum the quantity, leaves 0, `transactTimeMs`). |
| `TradeRecordFormatter` | class | One line per record, CSV (no header) or JSON lines; reuses one `StringBuilder`, not thread-safe. Prices as decimals (`PriceScale`, ADR 046). `market-app` selects CSV. |
| `TradeDateFunction` | functional interface | An execution's trading date (`yyyymmdd`) from instrument and epoch milliseconds. `market-app` passes the venue's `TradingSessions`; `UTC` for tests and where none is known. |
| `AuditMetrics` | class | Counters: records written, writes failed. Not registered with a metrics registry. |
| `AuditWriteException` | runtime exception | A batch or a position could not be written or read. |
| `AuditRecord` | sealed interface | T-0309: what a batch holds, `TradeRecord` or `BestExecutionRecord`; `source()`, `position()`, `tradeDate()`. `AuditSource.poll` and `AuditStore.write` take lists of it. |
| `BestExecutionRecord` | record | T-0309 (RQ-9): an RFQ's best-execution record (`RfqBestExecution`, with its client ids), its trading date (its end's), source and position (0 from the feed). `BestExecutionRecords.of(view, clientIds, tradeDates, source, position)` builds it off the RFQ consumer. |
| `BestExecutionFeed` | final class | T-0309: the RFQ response poller's feed of best-execution records where the RFQ journal is not durable: an `ArrayBlockingQueue` of references (`market.audit.best-execution-feed-capacity`, a power of two of at least 256); `offer` never waits, a full feed drops, counts (`dropped()`) and logs at ERROR once a second at most. Not durable; records have position 0. |
| `BestExecutionJson` | final class, static | T-0309: a `BestExecutionRecord` as one JSON line and back (Jackson 3 `JsonMapper`; the record's fields as `RfqBestExecution` names them). T-0312: `FAIL_ON_NULL_FOR_PRIMITIVES` is off, so a field the record gained since a line was written reads as its default: a line written before T-0312 has no `tradeSide` and reads as 0 (none). |
| `FileBestExecutionRecords`, `JdbcBestExecutionRecords` | final classes | T-0309: `RfqBestExecutionRecords` (market-api) over each store, for the admin API: `find(rfqId)` (the latest complete record with the id, else the latest incomplete: files from the newest date back, the table by `incomplete`, `venue_start_ms`, `end_time_ms`), `forDate(date, offset, limit)` (the file read in two passes: the day's complete RFQs, then the page, a repeated (source, position) once and an incomplete record with a complete one left out; the table by `end_time_ms`, `id`). A store that cannot be read throws `ReadFailedException`. |

---

## 3. The record

Fields of `TradeRecord`, in the order of the CSV columns:

`mechanism, execType, tradeId, refTradeId, orderId, accountId, instrumentId, side, price, quantity,
cumulativeQuantity, leavesQuantity, transactTimeMs, tradeDate, source, position, logIncarnation, count,
recordNumber, logPosition` (T-0524: the last four, the incarnation in hex, are a matching cluster's output
record's; 0 for a record of a queue or the feed, whose `source` and `position` are as below. A cluster's record
has its shard in `source` and its command number in `position`.)

| Field | Order book | RFQ leg |
|-------|------------|---------|
| `mechanism` | `ORDER_BOOK` | `RFQ` |
| `execType` | 1, 2, 7 (bust), 8 (correction) | 2 |
| `tradeId` | the fill id (0 for an auction fill); a correction's own id `fillId ^ Long.MIN_VALUE` | the RFQ trade id |
| `refTradeId` | a bust's or correction's original fill id; else 0 | 0 |
| `orderId` | the order | the RFQ id |
| `accountId` | the order's account (T-0271), 0 for none | the leg's account (Account on its QuoteRequest or Quote), 0 for none |
| `instrumentId`, `side` | from the event | from the leg (0 buy, 1 sell) |
| `price`, `quantity` | the fill's | the leg's |
| `cumulativeQuantity`, `leavesQuantity` | the order's after the fill | the quantity, 0 |
| `transactTimeMs` | `executionTimestampNs` in milliseconds | `transactTimeMs`, the venue time logged with the executing command |
| `tradeDate` | `TradeDateFunction` of instrument and time | the same |
| `source`, `position` | 0 and the queue index; 0, 0 when fed | 15 and the journal index; 15, 0 when fed |

The JDBC table keeps its earlier columns (`shard_id` = source, `seq_no` = position, `order_id`,
`instrument_id`, `side`, `fill_price`, `fill_qty`, `cum_qty`, `leaves_qty`, `timestamp_nanos`, set
from `transactTimeMs`) and gains, by `market-app`'s migration `V15__audit_trade_record_fields.sql`:
`mechanism` (default `ORDER_BOOK`), `exec_type` (2), `trade_id`, `ref_trade_id`, `account_id`,
`transact_time_ms`, `trade_date` (each default 0). V9 created the table and `audit_watermarks`. T-0524
(`V24__audit_output_identity.sql`): `log_incarnation`, `record_n` (0 for a queue's row, null for a fed one),
`record_no` and `log_position`; the unique key is `(shard_id, log_incarnation, seq_no, record_n)`; each shard's
place in each log is in `audit_output_places`.

---

## 4. Wiring (`market-app` `AuditConfiguration`)

Active under the `audit` or `session-active` profile when `market.audit.record` is `true` (the
default). The orchestrator sets `market.audit.record` on every process so that one per venue
records (`ManifestHostResolver`: the `audit` role when it is on matching's host and the matching
channel is `CHRONICLE`, else the `session-active` process).

| Store | When |
|-------|------|
| `JdbcAuditStore` | `market.persistence.enabled` and a `DataSource` |
| `FileAuditStore` (CSV) | otherwise, in `{market.eod.output-dir}/audit` (`java.io.tmpdir/market-audit` without an output directory) |

| Mechanism | Source, first that applies |
|-----------|----------------------------|
| Order book | `MatchingJournalSource` over matching's event log (`EventLogTailerSupplier`, not `ROLE_DRIVEN`); `MatchingJournalSource` over `ChronicleTransportEventReader` on `<chronicle-path>/events` (`ROLE_DRIVEN`, no session layer here, matching channel `CHRONICLE`; decoded by the configured codec); the feed, offered by `ArtioOutboundEventPoller.addExecutionListener`; else none, with a WARN |
| RFQ | `RfqAuditSource` over RFQ's output (T-0617: gateway 1 of RFQ's cluster, or the one-host `audit` role with `market.audit.rfq.record`); the feed, offered by an `ArtioRfqResponsePoller` trade listener's `onJournaled` (each leg as read; Topology A); else none |

**First start.** A durable source with no kept position starts at the first event its queue keeps
(T-0524, #493's finding 2; before, it started at the queue's end), and says so.

**Thread.** A `SmartLifecycle` starts `audit-consumer` (a daemon) at context start and, at stop,
calls `stop()` and joins for up to 5 seconds. Batch size 256 events per source; back-off 1 second.

---

## 5. Behaviour

- **A batch.** `pollOnce` reads up to the batch size from a source whose last batch was written,
  then writes the records with the source's position (a durable source's position moves even for a
  batch of events none of which is a trade). A source with a failed batch keeps it and is retried
  after the back-off; the others go on.
- **A failed write** is logged at ERROR (at most every 10 seconds), counted
  (`AuditMetrics.writeFailures`), and the same batch written again: the position never passes a
  record not written. The feed keeps dropping and counting while the recorder is stuck.
- **A crash.** JDBC: the transaction rolls back; the restart reads from the kept position and the
  replay writes nothing twice. Files: at most one batch's lines repeat. The feed: the records it
  still holds are lost (Topology A, and Topology C until #367).
- **Stop.** One last pass, then the sources and the store are closed.

---

### 5.1 A matching cluster's output (T-0524, ADR 063)

- **`ClusterAuditSource`** (`market-app`): gateway 1's source on a cluster. It drives an `OutputFollower` (`market-aggregation`) from the recorder's thread (`startPolled`, `poll`): every shard's output recording, read from a follower, after the place the store keeps for the shard in the recording's log, or from the first record kept. It reads nothing until the gateway has read its state back (`release`). Each `OUT_EVENT` fill, bust or correction becomes a record (`TradeRecords.ofOutput`), keyed by the output record's identity; the places reached go to the store with the batch (`AuditSource.outputPlaces`, `AuditStore.writeOutput`). A shard whose reader stops (R4, R8) is logged at ERROR, the others are read on. The other gateways have no matching source.
- **`OutputPlace`**: a shard's place, as audit keeps it. `JdbcAuditStore` keeps it in `audit_output_places` in the batch's transaction (V24); `FileAuditStore` keeps it in `OutputPlacesFile` (`{dir}/output-places`), replaced atomically with a pending list of the files a batch appends to, which a start or a retry cuts back.
- **`MatchingJournalSource`** starts at the first event kept when no position is kept (#493's finding 2).

### 5.2 RFQ's output (T-0617, ADR 067)

- **`RfqAuditSource`** (`market-app`): RFQ's source on its cluster. Each `TRADE_EXECUTED` leg is a trade record (`TradeRecords.ofRfqOutput`) and each `BEST_EXECUTION` record a `BestExecutionRecord` (`BestExecutionRecords.ofOutput`, with the clients' ids the context records give), keyed by the output record's identity, shard 15. Its place is RFQ's `OutputPlace`, keyed `(15, first incarnation)`, written with its rows, so a new RFQ log starts at its first record. With a saved place it reads in two passes (`RfqOutput.contextUpTo` up to the place's record number, then a reader from the place by ADR 063's rules); with none, one pass from the first record. The first event's read (to learn the log's first incarnation) and the context pass run on threads of their own, retried by the recorder's back-off; the reader from the place is polled by the recorder's thread. Nothing is read until `release` (gateway 1 on a matching cluster after its read-back).
- **Best execution by identity.** `JdbcAuditStore` writes best-execution rows with `log_incarnation`, `record_n`, `record_number` and `log_position`, unique by `(shard_id, log_incarnation, seq_no, record_n)` (V25); `FileAuditStore.writeOutput` takes best-execution records, and their JSON lines carry the identity; a line is a repeat by identity. RFQ's queue position (`audit_watermarks` row 15, `position-15`) is no longer written.
- Tests: `RfqAuditSourceTest` (JDBC and files: every record once across a restart and a new log; a failed start tried again), `BestExecutionAuditTest` (`aRecordOfRfqsOutputIsRecordedWithItsIdentityClientIdsAndDate`, `theFileStoreWritesOutputRecordsAndALineIsARepeatByIdentity`, `theJdbcStoreWritesOutputRecordsOnceByIdentity`), `RfqConsumersFromTheOutputIT` (`market-app`, a real one-member RFQ cluster).

## 6. Configuration

| Key | Default | Effect |
|-----|---------|--------|
| `market.audit.record` | `true` | Whether this process records |
| `market.audit.feed-capacity` | `65536` | The feed's records; a power of two of at least 1,024, else start-up fails |

The keys of the replaced design (`market.audit.enabled`, `market.audit.watermark.store-type`,
`market.audit.ha.max-consecutive-corrupt-entries`) were never read and are not in the settings
catalog.

---

## 7. Tests

Unit tests in `market-audit/src/test`: `AuditTradeRecorderTest` (a batch and its position, a failed
write retried with the position unmoved, the feed keeping no position), `AuditFeedTest` (executions
and RFQ legs in order, other events not kept, a full feed dropping and counting, several producers,
the capacity check), `AuditStoresTest` (the file store's dated files and position, the JDBC store's
one transaction and a replay written once), `TradeRecordsTest` (fills, busts, corrections, an
acknowledgement not recorded, RFQ legs); `AuditFixtures` builds events. End to end:
`RfqDownstreamSystemTest` (Topology A, the audit file's two RFQ lines).

---

## Change Log

| Version | Date | Change | Reason |
|---------|------|--------|--------|
| 2 | 2026-03-18 | Feature 015 classes (watermarks, recovery coordinator, JDBC writer) | Feature 015 |
| 4 | 2026-11-08 | `AuditRecord`, `BestExecutionRecord`, `BestExecutionRecords`, `BestExecutionFeed`, `BestExecutionJson`, `FileBestExecutionRecords`, `JdbcBestExecutionRecords`; the sources and stores take `AuditRecord` lists; Jackson | T-0309, RQ-9 |
| 3 | 2026-11-04 | Rewritten: `AuditTradeRecorder`, `AuditSource` (`MatchingJournalSource`, `RfqJournalSource`, `AuditFeed`), `AuditStore` (`FileAuditStore`, `JdbcAuditStore`), `TradeRecord`, `TradeRecords`, `TradeRecordFormatter`, `TradeDateFunction`, `AuditMetrics`, `AuditWriteException`. Removed `AuditEventConsumer`, `AuditEventLogWatermark` and its file and JDBC forms, `AuditRecoveryCoordinator`, `ShardTailerState`, `FileTradeRecordWriter`, `JdbcTradeRecordWriter`, `TradeRecordWriterImpl` | T-0307, ADR 049 |
