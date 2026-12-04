# Electronic Market — Persistence

> Schema, migrations, storage engine, and caching strategy.

---

## 1. Storage Architecture

Persistence is active only in Topology B (multi-process, single machine) and Topology C (multi-machine). Topology A is fully in-memory; all persistence calls are no-ops.

| Data | Storage Engine | Durability | Notes |
|------|---------------|-----------|-------|
| Sequencer command log | Chronicle Queue (memory-mapped append-only) | OS page-cache (no fsync) | One segment file per calendar day (DAILY roll cycle); ~64 bytes per entry |
| Matching event log | Chronicle Queue (memory-mapped append-only) | OS page-cache (no fsync) | ~128 bytes per entry; tailed independently by audit consumer |
| Session OrderContext log | Chronicle Queue (memory-mapped append-only) | OS page-cache (no fsync) | 104-byte fixed-length binary records |
| BookChanged event log | Chronicle Queue (memory-mapped append-only) | OS page-cache (no fsync) | Derived data; ~512 bytes variable; Topology B only |
| Venue snapshots (T-0210) | One binary file per snapshot, all instruments | Periodic (`snapshot-interval-seconds`, default 300 s); newest two kept | `VenueSnapshots` format (complete matching state + fill index) with CRC32 trailer |
| Configuration (JDBC mode) | PostgreSQL (production) / H2 (test) | Transactional | Flyway-managed schema (§2, §3) |
| Watermarks | Small metadata files | Updated after each event batch | `SessionEventLogWatermark` (session); audit keeps each source's position in its store (T-0307: `audit_watermarks`, or `position-<source>` files). The matching layer has none since T-0210: its recovery point is the venue snapshot's sequence number |
| Reference prices | File (CSV) or JDBC table | On shutdown and periodic | Selected by `market.session.reference-price.store-type` |

### fsync Policy

All Chronicle Queue use cases use OS page-cache backing only -- no explicit `fsync` per write. Rationale:
1. Process crashes do not affect the page cache (kernel preserves dirty pages across process termination)
2. Hardware/power-failure durability is provided by infrastructure (redundant disks, battery-backed DRAM)
3. fsync per write is incompatible with the 1 ms latency NFR (NVMe fsync takes 50-200 us)

### Failure-Mode Policy

| Chronicle Queue Use | Failure Policy | Reason |
|---------------------|----------------|--------|
| Sequencer command log | Log FATAL, terminate sequencer process | Cannot guarantee ordering; continuing risks log corruption |
| Matching event log | Log FATAL, terminate matching process | Event log is audit record and recovery source; gap unacceptable |
| Session OrderContext log | Log FATAL, terminate session process | Full OrderContextStore reconstruction requires complete log |
| BookChanged event log | Log WARN, drop event, increment counter, continue | Derived data; market data consumer re-derives on restart |

### Segment Sizing

| Log | Estimated Entry Size | Estimated Daily Volume (10k orders/s) |
|-----|---------------------|--------------------------------------|
| Sequencer command log | 64 bytes (SBE + sequence header) | ~55 GB at max throughput |
| Matching event log | 128 bytes (SBE MatchingEvent) | ~55 GB at max throughput |
| Session OrderContext log | 256 bytes (variable) | ~1 GB typical |
| BookChanged event log | 512 bytes (variable depth) | ~500 MB typical |

`SingleChronicleQueueBuilder` default block size (64 MB) is appropriate for all four. No custom `blockSize` override needed.

### Topology A: No-Ops

In Topology A (`market.topology=single-process`):
- `EventLogWriter` replaced by `NoOpEventLogWriter` (null object pattern)
- `SequencerLogTransport` replaced by `InProcessSequencerTransport` (no log file)
- `OrderContextStore` does not open a Chronicle Queue log
- `VenueSnapshotStore` and `VenueSnapshotter` are not instantiated
- `RecoveryHealthIndicator` reports UP immediately

## 2. Schema

### Configuration Tables (Flyway-Managed)

#### market_config_properties

| Field | Type | Indexed? | Description |
|-------|------|----------|-------------|
| key | VARCHAR(255) | Yes (PK) | Configuration property key |
| value | VARCHAR(1000) | No | Configuration property value |

#### market_instruments

| Field | Type | Indexed? | Description |
|-------|------|----------|-------------|
| id | INTEGER | Yes (PK) | Instrument identifier |
| symbol | VARCHAR(20) | Yes (UNIQUE) | Instrument symbol |
| tick_size | INTEGER | No | Minimum price increment |
| min_price | BIGINT | No | Minimum allowed price |
| max_price | BIGINT | No | Maximum allowed price |
| min_qty | BIGINT | No | Minimum order quantity |
| max_qty | BIGINT | No | Maximum order quantity |
| lot_size | INTEGER | No | Quantity must be a multiple of this |
| pb_enabled | BOOLEAN | No | Price band enabled |
| pb_reference | VARCHAR(20) | No | LAST_TRADE or BEST_OPPOSITE |
| pb_width_bps | INTEGER | No | Price band width in basis points |

Every table after a migration from an empty database (T-0296). The JDBC writers project the
admin broadcast log into these tables. A venue on the JDBC source reads four of them at start-up:
the firms and sessions (`FirmConfigLoader`), the RFQ dealer allowlist (`DealerListLoader`) and
the reference prices.

| Table | Created by | Written by | Key |
|-------|------------|------------|-----|
| `market_config_properties` | V1 | `ConfigJdbcDualWriter` | `key` |
| `market_instruments` | V1 (`tick_size` BIGINT since V8) | nothing yet (#294) | `id` |
| `market_reference_prices` | V2, rebuilt by V9 | `JdbcReferencePriceStore` (also read at start) | `instrument_id` |
| `market_firm_config` | V3 | nothing | `firm_id`, `config_key` |
| `market_config_audit` | V4 | `ConfigAuditProjector` | `id` |
| `market_firms`, `market_accounts` | V5 | `MembershipJdbcDualWriter` (firms read at start) | `firm_id`; `account_id` |
| `market_sessions` | V6 (replacing V1's) | `MembershipJdbcDualWriter` (read at start, removed ones skipped) | `sender_comp_id`, `target_comp_id` |
| `market_instrument_groups` | V7 | `InstrumentGroupJdbcDualWriter` | `group_id` |
| `market_price_scale` | V8 | the migration (one row, `9`) | |
| `market_trade_records` | V9, V15 (T-0307: `mechanism`, `exec_type`, `trade_id`, `ref_trade_id`, `account_id`, `transact_time_ms`, `trade_date`) | `JdbcAuditStore` | unique (`shard_id`, `seq_no`) = (source 0 or 15, position) |
| `audit_watermarks` | V9 | `JdbcAuditStore` (one row per source, 0 matching, 15 RFQ) | `shard_id` |
| `rfq_dealer_allowlist` | V9 | operators (read at start by `DealerListLoader`) | `instrument_id`, `dealer_comp_id` |

#### market_sessions

| Field | Type | Indexed? | Description |
|-------|------|----------|-------------|
| sender_comp_id | VARCHAR(64) | Yes (PK, composite) | FIX SenderCompID |
| target_comp_id | VARCHAR(64) | Yes (PK, composite) | FIX TargetCompID |
| firm_id | INT | Yes | Owning firm |
| session_type | VARCHAR(32) | No | `SessionType` name |
| allowed_instrument_ids | VARCHAR(1024) | No | Comma-separated ids; empty = all |
| cancel_on_disconnect | BOOLEAN | No | |
| removed | BOOLEAN | No | Soft delete |
| created_at_nanos, updated_at_nanos | BIGINT | No | |

#### market_reference_prices

| Field | Type | Indexed? | Description |
|-------|------|----------|-------------|
| instrument_id | INTEGER | Yes (PK) | Instrument id (no foreign key: instruments come from the settings and the broadcast) |
| clob_last_px | BIGINT | No | Last CLOB trade price (`PriceScale`, 10⁹) |
| rfq_last_px | BIGINT | No | Last RFQ trade price |
| last_update_source | VARCHAR(4) | No | 'CLOB' or 'RFQ' |
| updated_at | TIMESTAMP | No | Default CURRENT_TIMESTAMP |

### Session OrderContext Log (Chronicle Queue)

| Field | Type | Size | Description |
|-------|------|------|-------------|
| orderId | long | 8 bytes | Internal order identifier |
| sessionId | short | 2 bytes | Session identifier |
| clOrdId | UTF-8, null-padded | 32 bytes | Client-assigned order ID |
| origClOrdId | UTF-8, null-padded | 32 bytes | Original ClOrdID on cancel/replace |
| side | byte | 1 byte | 0=Buy, 1=Sell |
| ordStatus | byte | 1 byte | Current order status |
| pendingReplace | boolean | 1 byte | Whether a cancel/replace is pending |
| leavesQty | long | 8 bytes | Remaining open quantity |
| cumQty | long | 8 bytes | Cumulative filled quantity |
| price | long | 8 bytes | Order price |
| eventType | byte | 1 byte | NEW / UPDATE / TERMINAL |
| *(padding)* | -- | 2 bytes | |
| **Total** | | **104 bytes** | |

### Venue Snapshot (Binary File, T-0210)

One file per snapshot holding **every instrument's complete matching state at one command sequence number** (taken on the matching thread between command batches, so it is a consistent cut), plus the bustable-fill index. Per instrument: last applied sequence number, trading state (state, sub-phase, intraday auction count, uncross deadline, pending transition), market-data sequence and delta caches, the book (both sides in price then time priority), every live order state (leaves, cum, iceberg display/hidden and pending refill, peg fields, AON flag), the participant / firm / account order indexes in order, stops, the AON facility, peg slots, dormant pegs and their entries, staged auction orders, the closing price and circuit-breaker state. Layout: see `VenueSnapshots` (magic `VSNP`, version, sequence number, sections, end marker), followed by a CRC32 trailer. The current version is 3, with prices at 10⁹ (ADR 046); versions 1 and 2 were written at 10⁴ and are refused with a message to start empty.

**Price-scale marker (ADR 046, T-0290).** Every Chronicle or Archive store that holds prices (the command log, the event log with the BookChanged and order-context logs under it) has a `price-scale` file at its root holding `9`. `PriceScaleMarker.require` runs before a store is opened: an empty store gets the marker; a store with the marker opens; a store with data (`.cq4` or `.rec` files) and no marker, or another value, was written at 10⁴ and is refused with a message naming the directory and telling the operator to start it empty. (The session journal of ADR 043 needed none; T-0513 removed it. A gateway on a matching cluster keeps no store of its own: it reads its state back from an aggregation replica, ADR 056.) The reference-price store is migrated instead: the file store gains a `# price-scale 9` header (an old file is multiplied by 10⁵ and rewritten), and the JDBC store is migrated by Flyway `V8__price_scale_9.sql`.

Naming convention: `{snapshot-path}/venue-{seqNo, 20 digits}.snap`, written to a temporary file and atomically renamed; the newest two are kept.

## 3. Migrations

| Strategy | Tool | Notes |
|----------|------|-------|
| Versioned SQL scripts | Flyway | Scripts named `V{N}__{description}.sql`; applied at startup; idempotent; H2 used for test scope |

Migration files:
- `V1__init_config_tables.sql`: `market_config_properties`, `market_instruments`, and an early `market_sessions` and `market_session_instruments` that V6 replaces
- `V2__add_reference_prices.sql`: `market_reference_prices`
- `V3__add_firm_config.sql`, `V4__add_config_audit.sql`, `V5__add_membership_tables.sql`
- `V6__add_sessions_table.sql`: drops V1's session tables and creates `market_sessions` (T-0296: it used to create it a second time and failed on every database)
- `V7__add_instrument_groups_table.sql`: `market_instrument_groups` (JSON columns VARCHAR(65536), which both databases accept)
- `V8__price_scale_9.sql`: reference prices to 10⁹, `market_price_scale`
- `V9__jdbc_tables_portable.sql`: rebuilds `market_reference_prices` without its foreign key, and creates the audit tables and `rfq_dealer_allowlist`

Production uses PostgreSQL, through Flyway's `flyway-database-postgresql` module (Flyway 10+ has no PostgreSQL support in `flyway-core`); tests use H2 in PostgreSQL mode. The writers' SQL is portable: an upsert is an `UPDATE` by key followed by an `INSERT` when no row was updated (`JdbcUpsert`), because H2's `MERGE … KEY(…)` and PostgreSQL's `ON CONFLICT … DO UPDATE` each run on one database only. `H2JdbcSchemaContractTest` and `PostgresJdbcSchemaContractTest` (PostgreSQL 16 in a container, skipped without Docker) migrate an empty database and run every writer and start-up reader; `JdbcConfigSourceSystemTest` starts a venue on the JDBC source.

## 4. Recovery

### Crash Recovery Protocol (Matching Layer, Topology B/C)

`MatchingRecoveryCoordinator` (T-0210):

1. `VenueSnapshotStore.latest()` returns the newest snapshot whose CRC is valid (corrupt or truncated files are skipped, falling back to the next older one). If there is one, it is restored into the fresh instrument processors and the fill index (`InstrumentRouter.restoreSnapshot`) — every instrument as of its sequence number `S`.
2. T-0404: `EventLogWriter.scanTail` reads the event log back from its tail to the last record that says how far its commands' events go: a counted record (its command `L`, how many of `L`'s records were written, `k`, and what the last was), or a fence written since T-0404 (every command up to the one it names has its records). Records no command counts are passed over; a record written before T-0404 ends the scan with nothing known (WARN, replay silent as before).
3. `SequencerLogReplayer` replays the command log from `S + 1`, or from the start when there is no snapshot. Commands before `L` (or up to the fence's) are replayed in recovery mode (no event-log writes or session delivery). From `L` on recovery mode is off, on the init thread (the event log keeps an appender per thread): command `L`'s first `k` records are dropped and the `k`-th is compared with the one read back (`EventLogWriter.recoverCommand`; if it differs, or `L` makes fewer, nothing more of `L` is written, WARN); every later command's are written. Where the event log is not the journal (`ROLE_DRIVEN`: no stamp) or the matching lease is not held, nothing is written (WARN). Each processor skips commands at or below its own last applied sequence number.
4. The RECOVERY_FENCE is written to the event log, in the full record layout, naming the last command applied, and the coordinator reports recovered before the matching thread starts.

**The stamp** (T-0404, `CommandEventStamp`): `MatchingInstruments.dispatch` calls `begin(seqNo)` and `end()` around each command; `EventLogWriter.append` writes the command and a running index as the record's last two fields (`long`, `int`) when called on the thread that began it and not paused, and 0 and -1 otherwise. `InstrumentProcessor` pauses it around what a replay does not make again: `announceState` (also made inside a command that creates the instrument), `publishBestPricesIfChanged` and a lease promotion. No allocation: two field writes per command and a thread compare per record. Replay is exact only for decisions that don't read the clock (the matching clock is the replaying process's), which is why the `k`-th record is checked.

The command log is never truncated, so a full replay always rebuilds the exact pre-crash state; a snapshot only shortens it. Restoring a snapshot and replaying the rest gives state byte-identical to a full replay (`VenueSnapshotEquivalenceTest`). *(Before T-0210 recovery skipped every command up to a watermark written every 64 commands without restoring any state, so resting orders were lost on restart; the per-instrument snapshot path was never triggered.)*

### Crash Recovery Protocol (Session Layer, Topology B/C)

1. `OrderContextStore` replays its Chronicle Queue log from the beginning; TERMINAL entries mark removable orders (retained in `clOrdId -> orderId` index for duplicate detection)
2. `EventLogCatchUpReader` tails the matching-layer event log from the stored `SessionEventLogWatermark` position and processes missed fill events into the QFJ message store
3. `RecoveryHealthIndicator` (session-scoped) sets RECOVERED when both steps complete
4. QFJ acceptor is opened for Logon requests only after session recovery complete

### Snapshot Strategy

| Trigger | Format | Retention |
|---------|--------|-----------|
| `VenueSnapshotter` on the matching thread, between command batches, at most every `market.persistence.snapshot-interval-seconds` (default 300 s) and only when commands were applied since the last one; serialized in memory, written by a single I/O thread (a snapshot due while one is still being written waits for the next batch) | `VenueSnapshots` format, all instruments at one sequence number, CRC32 trailer | Newest two snapshots kept; the command log is kept in full (recovery can always fall back to a full replay); corrupt snapshots skipped (next-oldest attempted) |

Snapshot consistency: synchronous serialization on the matching thread. Single-threaded ownership means no concurrent readers/writers during serialization -- no locks, copy-on-write, or sequence barriers required.

### Command Log Lifecycle

- Location: `market.persistence.command-log-dir`
- File naming: `{command-log-dir}/{yyyyMMdd}.cq4`
- Segment deletion eligibility: segment whose end sequence number <= latest confirmed snapshot's recorded position
- Retention floor: at least two days of segments kept regardless of snapshot age

### Event Log Lifecycle

- Location: `market.persistence.event-log-dir`
- File naming: `{event-log-dir}/{yyyyMMdd}.cq4`
- Retention: `market.persistence.audit-log-retention-days` (independent of snapshot age)
- Segment deletion: only segments older than retention period where audit consumer watermark has advanced past

## 5. Caching

| Cache | Scope | Eviction | Consistency |
|-------|-------|----------|------------|
| `LastTradePriceCache` | Per session thread | Manual (updated on each fill) | Eventual -- updated from MatchingEvent fills; CLOB and RFQ slots tracked separately |
| `BestPriceCache` | Per session thread | Manual (updated from PriceReference events) | Eventual -- updated from templateId=3 events on per-session SPSC |
| `DepthCache` | Market Data Consumer thread | Overwritten on each BookChanged event | Last-write-wins; kept current in both primary and standby roles |
