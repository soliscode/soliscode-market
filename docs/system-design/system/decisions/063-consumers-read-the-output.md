# ADR 063 — Audit and the event feed read each shard's recorded output, by its identity

**Status:** Accepted and built (T-0524, the first half of step 6 of [ADR 054](054-shard-log-only-truth.md); 2026-12-06). The
user split step 6 in two on 2026-12-06 ("Split in two"): drop copy from the output is T-0606, which builds on
the reader rules here. T-0606 built it ([ADR 064](064-drop-copy-from-the-output.md)): the drop-copy role reads
every shard's output from followers by rule 1, keeps no place (it starts at each shard's first record kept), and
takes `market.output.resume-after-fork` as audit does. The user decided the Kafka key (section 4, "Instrument key, id field") and where the feed's cluster
source lives (section 4, "In the Kafka app"), and approved the settings and the refusal as listed ("Approve as
listed", 2026-12-07), and kept market data on the live stream (section 6). Everything else
was decided without asking (the user's rule: take the safest option and report it) and is listed under "The
choices".

> **Changed by [ADR 067](067-rfq-consumers-read-the-output.md)** (T-0617, ADR 054 step 7b-2; built 2026-12-09): audit's and the event feed's RFQ source (sections 2 and 4) is RFQ's recorded output, by identity: audit's best-execution rows are keyed as its trade rows (Flyway `V25`), the feed's RFQ `trades` rows take `<incarnation hex>:15:<command>:<n>`, and RFQ's place is kept under shard 15 in `output-places`. A consumer with a saved place reads in two passes (the context records up to its place, then its reader from the place by this ADR's rules). The RFQ journal source and the `q:15:` form are gone.

## Context

- **ADR 054, and the review it records** (`docs/reviews/T-0514-architecture-review.md`, section 5, decision 2 and
  "Kept"): audit, the feed, Kafka and the market-data relays read the output,
  keyed by `(log incarnation, shard, command number, n)`; no queue index is an identity. Its section 6: a consumer
  saves its position with its output, and Kafka is at least once with the identity in each record. Its section 7, R4: a reader
  ahead of a restored log's fork point stops, and an operator decides. R8: output is kept for a set time, and a
  reader further behind stops with an error.
- **ADR 041** built the pieces: each member records its output in its own archive with no gap ("The output on
  disk"), and `OutputRecordingReader` reads it by identity, stopping on another log, ahead of a fork (R4),
  behind the recording (R8), or where two recordings disagree ("Reading by identity"). The aggregation replica
  (ADR 055) and settlement (ADR 062, `OutputFollower`) read it, from a follower.
- **What the consumers do on a cluster today** (read on 2026-12-06):
  - **Audit** has no source on a cluster but the in-memory `AuditFeed`, fed by each gateway's outbound poller
    from the leader's live stream: it drops a record when full, loses what it holds at a crash, writes its
    records with position 0 (not keyed, so a replay writes them twice), and with several gateways each gateway
    audits only its own sessions' trades (ADR 057 section 4), into its own store. Off a cluster it reads the
    Chronicle event log (B, C) or the channel's `events/` queue (`ROLE_DRIVEN`), keyed by (source, queue
    index): #493's finding 1 (a queue index repeats after the stores are emptied) and finding 2 (with no saved
    position it starts at the end).
  - **The event feed** (ADR 037) tails five Chronicle queues that a cluster does not write: on a cluster every
    source stays absent and the feed emits nothing.
  - **Market data** on a cluster reads the leader's live output stream (`MarketDataStreamReader`), starts each
    time with a book refresh, and keeps no position.
  - **No output recording is ever pruned** (ADR 041: R8's set time is this task's).

## Decision

### 1. The reader rules, for every consumer of the output

1. **A consumer reads each shard's output recording by the replicas' rule** (ADR 055 section 2): the highest
   member that is not the leader, whose archive answers and whose recording holds the place; on a shard of one
   member, that member. It reads the recording alone, without the log: neither audit nor the feed needs a
   client block (sections 2 and 4). The reader is `OutputFollower` (market-aggregation), which gains a start
   place for each shard, and a way to be driven by its owner's thread (`poll`) in place of a thread of its own.
   **Audit and the feed drive it from their own thread:** a record goes from the reader to the consumer's batch
   on one thread, with no queue between, so nothing is dropped when the consumer is slow (the reader simply reads
   on later), and a store's failure (a database outage) is the consumer's to retry, never an error of the shard's
   reader.
2. **A consumer's saved place is a record's whole place** (`OutputRecordingScan.Place`: the log's first
   incarnation, the incarnation, the shard, the command number, `n`, the record number and the entry's log
   position), saved **for each shard and each log**: keyed by `(shard, first incarnation)`. A new log (new
   cluster directories, as an upgrade before 1.0.0 needs) has a first incarnation of its own, so it has no saved
   place, and the consumer starts at its first record (rule 3). The places of the old log stay, unused.
   The recording's first incarnation is in its alias, which the reader learns when it opens the recording, before
   it reads a record.
3. **A reader with no saved place starts at the first record kept** (the recording's first record), never at
   the end, and logs it once at `INFO`: the shard and the record number it starts at (#493's finding 2).
4. **Ahead of a fork (R4):** the reader stops, as `OutputRecordingReader` does today, with the fork's
   incarnation and restore boundary in the error. **The operator decides** with one setting, read by audit and
   the event feed at their start (not by the aggregation replicas or settlement, whose state must come from the
   log alone: they keep today's stop): `market.output.resume-after-fork`, a list of `<shard>:<incarnation hex>`.
   For audit, a reader
   that would stop at that shard's fork into that incarnation instead takes up at the fork's record and logs, at
   `WARN`, the place it had and that the records it read after the restore boundary are of the lost end of the
   log. What it wrote from those records stays in its output: they were made and sent, and their identities are
   of the old incarnation, so they collide with nothing. A listed fork that the reader never meets changes
   nothing, so the setting can stay set. Without it, the consumer stays stopped and says how to go on. **For the
   feed,** whose state tables would keep the lost end's books, phases and totals, a listed fork makes every shard
   source start cold (section 4): its projections reset and read every shard from its first record kept; its
   `trades` events are sent again with their own `eventId`s, which a reader drops as repeats.
5. **Behind the kept output (R8):** for audit and the feed, when **every** member of the shard that is not the
   leader (the members a reader may read, rule 1) answers and each
   one's recording starts after the place (`MemberRecordings`: its first record is past the place's number), the
   reader stops with an error that says how far. While a member does not answer, or its recording does not yet
   reach the place, the reader waits and says so, as today: only evidence that the record is gone stops it. The
   error gives the record it needs, the recording's first record, and the
   number between them. (`ShardReader` waits for a member that holds the place today; it keeps doing so for the
   replicas and settlement, and stops only when its owner asks it to.) A consumer does not skip ahead by itself.
   An operator can clear the shard's place (sections 3 and 4 say where), and the consumer then starts at the first record kept
   and says so (rule 3); what was lost between is lost.
6. **Where readers do not wait.** A member's output recording is read only from a follower (rule 1), so the
   leader's archive serves no consumer; the members' archives keep their one shared thread. Only one reader on
   a follower was measured (about 9 µs at p50 on the order path at 5,000 orders a second: ADR 055, whose claim
   that it costs nothing is neither shown nor refuted). With audit and the feed, the same follower serves two
   replicas, settlement, audit and the feed, so I-7 (section 4) is run with all of them reading. No index: a reader with a saved
   place finds it by reading the recording from its start, as today; the cost grows with the recording, and
   retention (section 5) bounds it. A starting place for readers is T-0604's (a comment there says it now
   covers audit and the feed too).
7. **A recording whose member's check has not passed** (ADR 041, "Old data": a reader during a restore, against
   the procedure, can read the end of a lost log) is not closed here. It is an exceptional event, so it is filed
   as T-0607 (the user's rule on edge cases); the restore procedure starts consumers after the fork,
   as it starts gateways.

### 2. Audit on a cluster: every shard's trades, from its output, in gateway 1

- **Where it runs:** in the session process of gateway 1 (the active; its spare reads nothing until it takes
  over, as settlement's readers: ADR 062 section 2). The other gateways record no matching trades. So the
  venue's matching trades are recorded once, by one process, whatever the number of gateways. Its reader uses
  gateway 1's replay endpoint, `market.eod.replay-endpoint` (with `archive-response-endpoint` and
  `egress-endpoint`; ADR 062), which the orchestrator already gives it: each follower's replays carry their own
  session ids, so settlement's and audit's share the endpoint. The settings keep their names.
- **What it records:** each `OUT_EVENT` execution report that is a fill, a partial fill, a bust or a
  correction, by one method (`TradeRecords.ofOutput`): the fill carries its account, instrument and side (T-0271),
  as settlement reads them (ADR 062 section 2). Every other record is passed over; its place still moves the
  saved place on, at the next write.
- **One method, from one log (#493's item 5).** On a cluster the book's trades come only from the output: the
  outbound poller no longer feeds `AuditFeed` with matching trades there. RFQ's trades come from RFQ's own log,
  its event journal with persistence, or its in-memory feed without: one source for each log in every
  deployment, never two. RFQ on a cluster of its own, with an output read the same way, is step 7 (T-0310).
- **Its records are keyed by identity** (section 3), and each write saves the shards' places in the same
  transaction (JDBC) or as section 3 says for files.
- **A takeover** by gateway 1's spare reads on from the saved places in the store: the shared database, or the
  audit directory under `market.eod.output-dir`. A spare on another host with a directory of its own starts at
  the first record kept, and writes the history again into its own files (as settlement does: ADR 062).
  `settings.md` says so.

### 3. Audit's stores: the identity as the key, the place saved with the records

- **JDBC.** `market_trade_records` and `market_rfq_best_execution` are keyed by `(source, log_incarnation,
  command_no, record_n)`, unique, in place of `(shard_id, seq_no)`. A cluster's row has the shard's number as
  its source (`shard_id`), the incarnation, the command number and `n` of its record, and also its record number
  and log position. A row from an off-cluster source keeps today's key in the new columns: incarnation 0, the
  queue index as `command_no`, `n` 0 (section 7). A row is inserted only if its key is absent, so a batch read
  again writes nothing twice. The places go to a new table, `audit_output_places(shard_id, first_incarnation, …
  the place's other fields)`, keyed by the shard and the first incarnation, in the same transaction as the rows.
  The migration (`V24`) moves the rows there are into the new key: incarnation 0, `command_no` = `seq_no`, `n` 0.
  A row with no position (today's `AuditFeed`, position 0) has a null key (SQL's nulls never collide), and is
  written as today. A row of incarnation 0 and a source of 15 is RFQ's journal, as today; a row with an
  incarnation is a shard's, whatever its number.
- **Files.** Each line gains the identity, the record number and the log position. A file has no transaction,
  so the store keeps **one state file** for the shard sources, always replaced atomically (a temporary file,
  forced, renamed into place): the saved places, and, while a batch is being written, a **pending** list of the
  files the batch appends to with their lengths before it. Before a batch it writes `{the old places, pending}`;
  after it, once the lines are flushed and forced, `{the new places}` with no pending list. **A start, or a retry
  after a failed write, that finds a pending list cuts each file it names back to its length** and forces it, then writes
  `{the same places}` without the list, and reads on from those places. Each rename is followed by a force of the directory, and a
  daily file the batch creates is forced with its directory before the new places are written, so a power loss
  cannot undo a rename or a new file that a later write relies on (as ADR 041's pruning forces what it relies on;
  no test here can cut the power). The places and the pending list change in one rename, so
  no crash can leave new places beside a pending list (the batch would be lost) or old places without one (it
  would be written twice). The recorder writes its sources' batches one after another on its one thread, so no
  other source's lines (RFQ's, which share the daily files) can lie past a pending list's lengths. The
  off-cluster sources keep today's position files (section 7).

### 4. The event feed on a cluster: one source for each shard

- **Each shard's output is a source of the feed** (`shard-<n>`), read by section 1's rules, with its place in
  the feed's checkpoint (`@place.shard-<n>.<first incarnation hex>=<the place>`), saved as today only after the
  sink says that what was emitted is durable (ADR 037 section 4). A checkpoint without the shard's place for this
  log, or with an unreadable one, is a cold start: the shard sources share their projections (one `book`, one
  `trade-stats`), and a projection's reset clears its whole entity, so **a cold start of one shard source is a
  cold start of every shard source**: the projections reset once, and every shard is read from its first record
  kept. `trade-stats` resets the order book's part only and keeps RFQ's, as it does today for a reset of one
  source (ADR 037, amendment 10: `resetPart`); RFQ's journal stays at its own place.
- **What each projection takes from the output:**

  | Projection | Off a cluster (unchanged) | On a cluster |
  |---|---|---|
  | `instrument-status` | event log `PHASE_CHANGE`, `PRICE_REFERENCE` | the same events, in `OUT_EVENT` records. `PRICE_REFERENCE` is written only to the event log today (`InstrumentProcessor.appendToEventLogOnly`), which a member has not: on a cluster the service now writes it to the output with session 0, as it does the control acks (T-0587). The output's other readers must pass it over: the replicas do (`RecordApplier` acts on known types only); **the gateway's outbound poller does not today** (`ArtioOutboundEventPoller.routeMarker` has no case for it, so `route` would look its instrument id up as an order), so `routeMarker` passes it over, with a unit test; audit takes fills only; market data reads `OUT_MD` records only; drop copy must pass it over too, and does (T-0606, [ADR 064](064-drop-copy-from-the-output.md): it pairs fill records and passes over the rest) |
  | `kill-switch` | command log `KILL_SWITCH_*`, confirmed by event log `KILL_SWITCH_ACK` | `KILL_SWITCH_ACK` alone, which carries the scope, the target id and block or release, so the row is added confirmed. One ack comes from each shard, and shards are read at different speeds, so the order acks are read in says nothing. The ack carries the venue command id (`fillId`, ADR 061: producer and count); for an ack with an id (a gateway's, producers 1 to 4093), **a target's row is set by the ack with the highest count of its producer**, from whichever shard it is read, and an ack of a lower count is ignored, so a release read from a fast shard stands against the older block a slow shard reports after it. The projection keeps, for each target, the highest count of each producer, in the checkpoint. The admin process (producer 4095) sends its venue commands with id 0 until T-0594: its acks, and acks of different producers for one target, are taken as read, so while a shard lags a target's row can show a block that a release has undone, until the slow shard's release is read. A cost, stated in `RELEASES.md`, that T-0594 removes for the admin process (a comment there says so) |
  | `book` | book-changed log (up to `book-changed-max-depth` levels) | `OUT_MD` book snapshots and deltas (`market.market-data.incremental`), applied to a depth kept for each instrument. **The depths the source keeps are saved with the checkpoint** (as the stateful projections' state is: ADR 037, amendment 6), so a warm restart applies the next delta to the depth it had. **After a cold start an instrument has no `book` row until its first snapshot:** a delta applied to a depth the feed never saw would publish a wrong book. Snapshots come at an overflow, at every book refresh (which the market-data process asks for at each of its starts), or at every update without incremental market data; the feed is read-only (I-2) and cannot ask for one. So after a cold start, a quiet instrument's book can stay absent until one of those: a cost, stated in `RELEASES.md`. ADR 037 section 4 ("the first event per instrument restores the row") is amended to say so |
  | `trade-stats`, `trades` | event log fills joined to the command log for instrument and side | `OUT_EVENT` fills, which carry instrument and side: no join |
  | reference data, `admin-audit` | admin broadcast | unchanged: the admin broadcast where the venue has one (one admin for a cluster is T-0594) |
  | RFQ legs | RFQ event journal | unchanged (step 7) |

- **State older than the kept output.** A cold start rebuilds every state table from the retained output only.
  With a retention set (section 5), a kill switch whose ack, or an instrument phase whose record, is older than the
  retention is not in what the feed reads, so the row is absent until the venue writes it again: an absent
  `kill-switch` row then does not mean "no block". This is a cost of setting a retention (section 5), not of the
  default, which keeps everything. An authoritative start for such state is T-0608.
- **Kafka (the user's decision: "Instrument key, id field").** Event records keep their keys, so ADR 037's
  rule 5 (per-entity order) holds: `trades` stays keyed by instrument. The dedup field becomes the identity:
  `eventId` = `<incarnation hex>:<shard>:<command number>:<n>`, with `incarnation`, `shard`, `commandNo` and
  `n` as fields of their own, in place of `eventSeqNo`; `trades` goes from record version 3 to **4**, so a reader
  of a retained topic can tell by the version which field to drop repeats by. Every version 4 row has `eventId`:
  an RFQ leg's is `q:15:<its journal index>` (its `rfqEventSeqNo` goes), and an order-book `trades` row of an off-cluster
  source's is `q:0:<queue index>` (section 7). `srcSeq` on a cluster is the
  record number within the shard's source. The producer stays idempotent, without transactions: a feed
  restarted from its checkpoint sends the records after it again, with the same `eventId`.
- **Where the code lives (the user's decision: "In the Kafka app").** The shard sources are in
  `market-event-feed`, the standalone Kafka app, which gains a compile dependency on `market-aggregation`
  (`OutputFollower`; with it `market-cluster` and `market-matching` are on the feed's classpath, and never run).
  `market-event-feed-core` keeps ADR 037 section 1's rule: its projections take decoded records (`MatchingEvent`,
  `BookChangedLogRecord`), and the shard source hands them the same types. A shard's `OUT_MD` book snapshots and
  deltas become `BookChangedLogRecord`s in the source, which keeps each instrument's depth. Market data's
  `MatchingEventCodec` (the `OUT_MD` encoding; it uses only `market-api` types) moves from `market-marketdata` to
  `market-api`, so that `market-marketdata` keeps its one compile dependency (layer isolation) and the feed needs
  no new one for it. The WebUI plugin (dev monolith) stays on Topology B's queues.
- **The `event-feed` role on a cluster** reads the shards with an embedded media driver, and the orchestrator
  gives it the shards' ingress endpoints and a replay endpoint on its own host. The manifest validator refuses
  an event-feed role on a cluster without them.
- **I-7** is run again: the latency gate on the cluster's order path with every reader of the follower at full
  input rate (two replicas, settlement, audit and the feed), against the same run without audit's and the feed's
  (as #533 and #539 measured their readers), and the Topology B gate, since
  the feed's checkpoint and Kafka records change there too. The results go to `performance-targets.md`.

### 5. Output is kept for a set time (R8)

- **`market.cluster.output-retention`,** a duration, empty by default (keep everything, as today). With it set,
  a member's recorder checks once a minute (on its own, whether or not `market.cluster.log-prune-interval` is
  set) and removes from the front of its output recording the whole segment files whose last record was written longer ago than
  the retention (a segment file's time of last change), never the segment being written. The member's log is
  then prunable up to the entry of the recording's new first record (the rule of T-0520, unchanged).
- **A reader behind it stops** (section 1, rule 5). That includes an aggregation replica, which then copies a
  peer's checkpoint (R10, as built), and settlement, which refuses a date whose records are gone (ADR 062).
- `settings.md` and `RELEASES.md` say what a retention costs: every consumer must be read within it, or be
  cleared and lose what is between; and a feed that starts cold (a new feed, or a reset) lacks kill switches and
  instrument phases older than it (section 4; T-0608).

### 6. Market data on a cluster: the live stream, unchanged

*The user, 2026-12-07: "Keep the live stream".* Market data keeps reading the leader's live output stream: it writes nothing durable and saves no position, and
starts each time with a book refresh (ADR 042), so a crash loses it nothing it must keep, and a recording
read from a follower would only add latency to the venue's public data. ADR 054's "market-data relays as
readers of the output" holds: the live stream is the output. Topology B's relays (`ChronicleRelayChannel`) and
Topology C's `EventLogRelayServer` wait for step 9.

### 7. What waits for step 9

Off a cluster (Topologies A, B, C and `ROLE_DRIVEN`), the consumers keep their Chronicle sources until step 9
(T-0526) retires those deployments' persistent paths. **Box 1 holds on a cluster only:** off it, audit's key is
still a queue index, which repeats after the stores are emptied (#493's finding 1), until T-0526 retires those
stores. **Box 2 holds everywhere:** off a cluster, audit's journal sources with no saved position now start at
the first record kept, and say so, in place of the end (`MatchingJournalSource`, `RfqJournalSource`). These
Chronicle tailers stay, listed on T-0526:

| Class | Consumer |
|---|---|
| `ChronicleEventLogTailer`, `ChronicleTransportEventReader` | audit off a cluster (B, C; `ROLE_DRIVEN`), session catch-up |
| `ChronicleRfqEventJournal` | audit's and settlement's RFQ source (until step 7) |
| `ChronicleFeedSource` (and `VenueSources`, `VenuePaths`) | the event feed off a cluster |
| `ChronicleRelayChannel`, `EventLogRelayServer` | market data relays, B and C |
| `SettlementEventLog` | settlement off a cluster |

Their keys keep today's queue index, in the new key's shape (sections 3 and 4).

## Settings

| Key | Default | What |
|---|---|---|
| `market.output.resume-after-fork` | empty | Section 1, rule 4: the forks past which a consumer of the output takes up |
| `market.cluster.output-retention` | empty (keep all) | Section 5 |
| `market.event-feed.cluster.ingress-endpoints` (and the `shard-<n>.` forms, as the venue's) | empty (the feed reads Topology B's queues) | Section 4: the shards the feed reads |
| `market.event-feed.cluster.replay-endpoint`; `.archive-response-endpoint`, `.egress-endpoint` | —; the replay endpoint's host, any port | Section 4, as settlement's (ADR 062) |

Audit in gateway 1 uses settlement's `market.eod.replay-endpoint` and its two companions (section 2).

## Formats

- JDBC: `V24` (section 3). Files: more columns on each audit line (section 3).
- Kafka `trades` record version 4, with `eventId` in place of `eventSeqNo` and `rfqEventSeqNo` (section 4). The feed's checkpoint gains `@place.` lines; an older checkpoint
  has none, so a cluster source starts cold, and a Topology B source reads it as before.
- The cluster's output gains `PRICE_REFERENCE` records (section 4), so record numbers, and the counts `n` within
  a command, differ from `master`'s for the same log. The directory marker's version goes up, so a member refuses
  directories written by `master` and says so: new cluster directories, as every format change before 1.0.0. No change to entries or snapshots.

## The tests, by acceptance box

| Box | Tests |
|---|---|
| 1. Audit records every trade once after a new log and after a restored log | Real shard clusters in one process (market-app, integration): trades, then a new log (new directories) and more trades: audit (JDBC and files) holds every trade of both logs once, the second log's from its first record. A restore: audit read the lost end, stops at the fork (R4); with the fork in `market.output.resume-after-fork` it takes up at the fork's record; every trade is then recorded once, and the lost end's rows are kept with their identities. And a restore whose audit place was before the boundary reads through the fork with no stop |
| 2. No saved place: the first record kept, and says so | The same harness: audit started after trades, with an empty store, records them all and logs the start; a recording that starts later (a retention): the first record kept |
| 3. One log, one method, book and RFQ | Unit: on a cluster the outbound poller does not feed `AuditFeed` with matching trades; audit's sources by deployment (one per log); `TradeRecords.ofOutput` |
| 4. A crash between the write and the place: none lost, none twice; Kafka repeats with the same key | JDBC: a write whose places fail rolls back, and a batch read again inserts nothing; files: a store stopped after its lines and before its state file's new places cuts them back at its start, and one stopped after the new places reads on without cutting; in both the files equal an uninterrupted run's; the feed: a checkpoint older than the records sent, restarted, sends them again with the same key and `eventId` (in-memory sink) |
| 5. Ahead of a fork: stops, the operator decides; behind: stops, says how far | Reader tests (market-cluster): a place past the boundary stops; with `market.output.resume-after-fork` naming the fork, it takes up at the fork's record; a place before a recording's first record stops with the numbers |
| 6. The feed's projections and checkpoints from the output; I-7 | The feed against real shard clusters (market-event-feed, integration): `trades`, `trade-stats`, `book`, `instrument-status`, `kill-switch` rows from the output, restarted from its checkpoint; I-7 runs in `performance-targets.md` |
| 7. Keys: `RELEASES.md`, `api-contracts.md` | The documents |
| 8. The Chronicle tailers gone or listed for step 9 | Section 7, and a comment on T-0526 |

Retention (section 5): a member test (market-cluster) that a segment older than the retention is removed from the
front of the recording and the log after it can then be pruned, and the segment being written is never removed.

## The documents this changes

ADR 037 (its header, section 1's note on the Kafka app, section 3's `instrument-status` and `kill-switch` rows,
whose promise holds for state inside the kept output, section 4: the first book row, `eventId`); ADR 041 ("Downstream
consumers"; "The ids that clients and operators see", the audit and Kafka ids; "What a member keeps" and "Reading by
identity", which name T-0524; "Old data", the check that is now T-0607; the market-data reader; the retention); ADR
054's step table; ADR 055 (the index, now T-0604's); ADR 057 (drop copy, now T-0606; audit with several gateways);
`api-contracts.md` ("A matching shard's output recording": its consumers and retention; the log entry's pruning note;
the audit keys and Kafka `trades`); feature 037's documents where they name the sources; `market-audit.md`,
`market-cluster.md`, `market-aggregation.md`, `market-marketdata.md`; `settings.md`; `RELEASES.md`;
`performance-targets.md` (I-7).

## The choices

- **Followers only, the members' archive threads as they are:** measured, and the leader serves no reader.
- **Places for each log:** a new log starts at its first record without an operator.
- **One setting for R4's decision,** naming the fork, rather than a tool for each store.
- **Audit in gateway 1, like settlement:** one writer for the venue's trades, with the endpoint it has.
- **Files: lengths saved before and after,** rather than finding the place from the last line, which a crash
  can leave torn and which a shard without trades that day does not have.
- **Market data stays on the live stream** (section 6).
- **No index, no check gate** (section 1, rules 6 and 7): costs stated, the second filed.

## Rejected

- **The identity as the Kafka key** (the user's decision): it breaks per-instrument order.
- **Audit in its own process on a cluster:** a new role with its own endpoints in the orchestrator, for no gain
  over gateway 1, which has them.
- **Audit in every gateway, deduplicated by the key:** every gateway would read every shard.

## As built (T-0524)

- **Readers** (`market-cluster`, `market-aggregation`): `OutputRecordingScan.takeUpAtForks` and `behindBy`;
  `ShardReader.Rules` and `OutputFollower.Rules` (`StartPlaces`, `stopWhenBehind`, `ForkList`, `ForkList.parse`);
  `OutputFollower.startPolled` and `poll`. Settlement keeps `Rules.FROM_THE_FIRST`, the replicas `Rules.REPLICA`.
- **The member**: `InstrumentProcessor.setVenueEventsRouted` (set for a member by `MatchingInstrumentsRecipe`)
  routes `PRICE_REFERENCE` as phase changes are; `ArtioOutboundEventPoller.routeMarker` passes it over; directory
  format 7. `OutputRecorder` applies `market.cluster.output-retention` once a minute (`trimmedStart`).
- **Audit**: `ClusterAuditSource` (`market-app`), released by the gateway's read-back; `OutputPlace`,
  `AuditSource.outputPlaces`, `AuditStore.outputPlace` and `writeOutput`; `TradeRecord` gains `logIncarnation`,
  `count`, `recordNumber`, `logPosition`, and `TradeRecords.ofOutput`; `OutputPlacesFile` for the files.
- **The feed**: `ClusterOutput` (its two sources, its state `output-places`), `BookDepths` and
  `ClusterFeedSettings` in `market-event-feed`; `EventId`, `TradeStatsProjection.outputLog` and `eventIds`,
  `KillSwitchProjection.outputLog` and `VenueProjections.standardForOutput` in the core. The orchestrator gives the
  `event-feed` role on a cluster the shards' ingress endpoints and a replay endpoint on its block's first port.
- **Built otherwise than written:**
  - JDBC: the command number keeps the column `seq_no` (not a new `command_no`), so that the key's four columns
    are the old two and two new ones; `market_rfq_best_execution` is not changed (its rows come from the RFQ
    journal, keyed as before, until step 7).
  - The feed's places are its state `output-places` in the checkpoint (a `StatefulProjection`, saved with the
    others after the sink commits), not `@place.` lines; each place is kept under the reader's shard and the log.
  - **No refusal in the manifest validator:** the orchestrator always gives the `event-feed` role on a cluster
    its endpoints, so there is nothing to refuse there; the feed refuses to start with
    `market.event-feed.cluster.ingress-endpoints` and no `replay-endpoint`. **Audit in gateway 1 without
    `market.eod.replay-endpoint` does not refuse to start** (no such refusal was decided): it records no
    order-book trade and says so in a WARN.
  - `market.event-feed.cluster.aeron-dir` (the feed's embedded media driver) is a setting the design did not
    list.
  - A market-data record the feed cannot decode is passed over with a WARN (the test venue of `market-cluster`
    writes its own encoding), not a stop of the shard.
  - `BookChangedLogRecord`'s `reset`, `bid` and `ask` are public, so that the feed's books fill one.
  - A member applies its retention in its recorder's turns while its service writes the output (as its log's
    prune): after a handover (a gap filled), that is from its next log entry on, so an idle shard applies it
    when it trades again.
  - The tests' `SpikeCluster` gives each member its venue's shard, so that two test shards' records carry
    their own shards, as members' do.

### The tests, by acceptance box

| Box | Tests |
|---|---|
| 1. Every trade once after a new log and after a restored log | `AuditFromTheOutputClusterTest` (market-app): a new log, and a restore with a fork whose lost end audit read, stopped at the fork and taken up with it listed; the files hold every trade once. `AuditStoresTest` and `JdbcSchemaContract` (H2 and PostgreSQL): the identity key |
| 2. No saved place: the first record kept, and says so | `AuditFromTheOutputClusterTest` (audit started after the trades); `MatchingJournalSourceTest` (off a cluster); `OutputFollowerClusterTest` (a polled follower, after a saved place and from the first record of another log) |
| 3. One log, one method | `AuditConfigurationTest`: on a cluster gateway 1 alone has the output source, and nothing is read before the read-back; the outbound poller feeds no matching trade there |
| 4. A crash between the write and the place | `AuditStoresTest`: a JDBC batch whose place fails rolls back, a batch read again inserts nothing; a file store stopped before its places cuts the lines back and one stopped after reads on, the files equal to an uninterrupted run's. The feed: `ClusterOutputClusterTest` (a cold start sends every trade again with the same `eventId`), `TradeStatsProjectionTest` (a repeat carries the same key and `eventId`; a parked report keeps its identity across a checkpoint) |
| 5. Ahead of a fork; behind the kept output | `OutputRecordingScanTest` (take-up at a listed fork, in the recording or not; an unlisted fork stops; the R8 error's numbers); `AuditFromTheOutputClusterTest` (on real shards); `MatchingClusterIncarnationTest` (the stop, as before) |
| 6. The feed from the output; I-7 | `ClusterOutputClusterTest` (market-event-feed: two real shards, `trades` and `trade-stats`, a restart from the checkpoint repeating nothing); `BookDepthsTest`; `KillSwitchProjectionTest` and `TradeStatsProjectionTest` (the output halves). I-7: `performance-targets.md`, "Readers of the output — T-0524" |
| 7. Keys: `RELEASES.md`, `api-contracts.md` | the documents |
| 8. The Chronicle tailers | section 7; the comment on T-0526 |

Also: `OutputRetentionTest` (which segment files the retention removes), `ClusterDirectoryFormatTest` (format 6
refused), `VenueEventEmissionTest` (a member routes its reference prices), `ArtioOutboundEventPollerBestPricesTest`
(a gateway passes them over), `ManifestHostResolverTest` (the feed's cluster arguments).

**Not tested as written:** the feed's `book` rows from a real member's market data (the test venue's encoding is
its own: `BookDepthsTest` decodes the venue's). The retention's removal on running members and R8's stop are
tested together (`OutputFollowerClusterTest`: the members remove the front of their recordings, and a consumer's
reader whose place is before every follower's first record stops, saying how far).

**I-7, as run:** on a cluster, the two more readers cost nothing measurable at p50 and p90 (`performance-targets.md`,
"Readers of the output — T-0524"). The Topology B gate (`feed-sla-gate.sh`, three runs per mode) passed 52 of
53 metrics; `md.snapshot-rtt` p99 failed its limit (4.89 ms against 4.69 ms), with the feed on the venue's cores
as I-4 allows on this host only.

**Codex's review of the branch (pass 1):** a resume of the feed needs a saved place for every shard, or every shard
starts cold (`ClusterOutput.placeForEveryShard`: a shard with none would be counted twice); audit keeps the places it
read with no trade until a write takes them (a shard that went quiet would never have its last place written);
`market.event-feed.cluster.shards` below 1 refuses the start. Answered, not changed: the feed's book depths are
saved with the checkpoint as read, which can be ahead of the shard's saved place; a delta sets a level to its
quantity after the change and a snapshot sets the book, so reading again from the place ends at the same books, a
row between at most differing for a moment. Filed: with `market.matching.book-changed-max-depth` below the deltas'
ten levels a delta can expose a level no snapshot held (T-0609).

**Codex's review of the branch (pass 2):** the `kill-switch` projection keeps, for each target, the highest count of
each producer (it kept the last producer's only, so another producer's ack between let an older command of the
first block again), in its checkpoint; on a cluster only fills join their order (a bust or correction no longer
puts a closed order back); the audit file store's pending list must be forced to disk with its directory before a
line is appended (only the save after a batch logs a failed force).

**Review of the branch (round 1):** the file store now cuts back an unfinished output batch before any write (RFQ's
lines share its files), and reads its state file again after a failed output write; a store's failure while a
reader asks for its start place makes the reader wait, not stop the shard (`ShardReader.survey`).
