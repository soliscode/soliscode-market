# ADR 062 — Settlement from the output: each shard's records between two day closes, and no settlement cuts

**Status:** Accepted and built (T-0599, the second half of step 5 of [ADR 054](054-shard-log-only-truth.md);
2026-12-06). Design review: the stand-in reviewer in five rounds, Codex in two passes; the user chose to build on
the stand-in's approval rather than a third Codex pass ("Build now"). The user split step 5 in two on 2026-12-06
("Split in two"); [ADR 061](061-venue-commands-and-close-day.md) built the first half: `CLOSE_DAY`, the
`DAY_CLOSED` records and settlement's own catch-up. Everything here was decided without asking (the user's rule:
take the safest option and report it) and is listed under "The choices". The user chose to build all of #599 in
one task ("Attempt it all"). Where the build differs from the text, "As built" says so.

> **Changed by [ADR 067](067-rfq-consumers-read-the-output.md)** (T-0617, ADR 054 step 7b-2; built 2026-12-09): RFQ's settlement source (section 4) is RFQ's recorded output, read from its first record (`RfqSettlementRecords`; positions are record numbers), on gateway 1; `RfqSettlementJournal` is gone.

> **Changed by [ADR 066](066-rfq-on-a-cluster.md)** (T-0614, ADR 054 step 7b; built 2026-12-08): RFQ's settlement source is the journal of gateway 1, which copies RFQ's output, with any number of gateways; RFQ's day cut is sent wherever an RFQ venue outbox is made.

## Context

- **ADR 054, decision 7:** "settlement reads the output between two day closes". Decision 1: a shard's log is
  the only truth. The user's rule on #513: no second store beside the log to keep a nicety.
- **Settlement today** (Feature 029, ADR 061 section 6) runs in the session process (gateway 1 on a cluster),
  inside the end-of-day run. It reads one or two **sources**: matching's records (the Chronicle event log
  joined with the order-context store where persistence is on, or else the events the session layer
  receives, kept in memory: `InProcessSettlementCapture`), and the RFQ trades (the RFQ event journal, or an
  in-memory capture). Each source has its **cuts**: for each settled date, the position of its last record,
  committed before the file is written (`watermark_<D>_<shard>.txt`, or in memory), and the RFQ source a
  **floor** (`floor_15.txt`) below which nothing is read. A date's records are those after the previous
  date's cut, up to the date's record that ends it (`SettlementCuts`).
- **What is wrong with it on a cluster:**
  - the records are the live stream as gateway 1 received it, in memory: a restart or a takeover loses them,
    and a date that every shard closed and no file holds can never be settled (#599's notes from #523);
  - every shard's records go into one source, and a date ends at the **last** shard's close: a shard's fills
    between its own close and the last shard's go into the date that ends, which depends on arrival order;
  - the cuts are a store beside the log;
  - ADR 057 refuses `market.eod.output-dir` with several gateways (`GatewayCountCheck`), because the
    records came from the gateway that holds the executions.

## Decision

### 1. A date's records are found from the records, never saved

For every source, the records of business date `D` are those after **`start(D)`**, up to and including
**`end(D)`**, both worked out from the source's own **day-end records** each time they are needed:

- A **day-end record** ends a range of dates `(from, to]`, or its own date `to` alone when `from` is 0:
  - a shard's `DAY_CLOSED` with outcome closed: the range it carries (ADR 061 section 2);
  - an RFQ `EOD_CUT` marker of date `Y`: the dates after the highest date of any marker before it in the
    source, up to `Y`; the source's first marker ends `Y` alone (`from` 0). A marker whose date is not above
    every earlier marker's (a re-run's, a probe's) ends nothing. This replaces ADR 061 section 6's "every
    date up to its own", so that a date without a marker of its own (a refused cut sent with the next date's)
    is still the first date of its range (design review, round 1).

  Nothing else is one: a start or an already ends nothing.
- **`end(D)`** is the position of the day-end record in the source that ends `D`. A source's ranges follow
  one another without overlap, so at most one record ends each date. Until such a record is in the source,
  `D` cannot be settled in it.
- **`start(D)`** is `end(P)`, where `P` is the trading day before `D` in the venue's trading calendar; or the
  source's start (position 0) if no record ends `P`. **If `P` is before the first settled date** (ADR 061
  section 3: the latest of the shards' first settled dates, which the run passes to settlement), `P` is never
  settled and bounds nothing: `start(D)` is then `end(Q)`, where `Q` is the latest date before `D` that has a
  settlement file, or 0 if there is none or no record of this source ends it. (Codex's design review: an RFQ
  marker sent with a starting point's close, or a shard's close of a date before another shard's starting
  point, would otherwise drop the records before it, which `master` settles. Design review, round 3: and a
  durable RFQ journal that outlives an upgrade's new matching logs starts after its last settled date, as on
  `master`, not again from its first record.) So:
  - the first date of a range has the range's trades, and its other dates are empty (`end(P) = end(D)`), as
    ADR 061 section 6 has it;
  - a shard's first close (from 0) has every record before it;
  - a date after a starting point (ADR 061's `started`, which ends nothing) has every record before its own
    close; the start is where settlement begins (ADR 061 section 3, the first settled date), so no earlier
    date is ever asked for;
  - an RFQ marker's first date takes the RFQ trades up to the marker, and the trades after it are the next
    marker's first date's. Monday's cut refused and sent with Tuesday's (ADR 061 section 3): Monday's marker
    is the first, and takes both days' RFQ trades up to it; Tuesday's takes those between the two markers,
    none. As on `master`, a late marker gives its date the trades up to it.
- **The same records give the same answer** on every path: a run, a retry, a restart, a takeover. Nothing is
  committed before the file is written, because nothing needs to be: the records do not change.
- **Each source indexes its day-end records in memory** as it reads them (position, from, to), from its
  first record at each start, and never lets go of them (one a day). So `start` and `end` are looked up, not
  scanned for: the matching event log of Topologies B and C is read from its start once per process, not once
  per date. The index is made from the log at every start; it is not a store.
- **A date's lookback `L(D)`** is the earliest trade date whose fills can be in `D`'s file: `D` itself, or,
  where an instrument is settled `CONTINUOUS` (T-0253), `D` less the longest such lag in business days, not
  bounded by the first settled date (a fill dated before it can mature after it). **`needed(D)`** is the
  position after which a source holds every record `D`'s file needs: `start(D)`, or, with `CONTINUOUS`
  instruments, the earlier of `start(D)` and the end of the trading day before `L(D)`, or 0 if no record of
  the source ends it (where the fills dated on `L(D)` begin; a fill's date is its first day-end record's, whatever the first settled date). (Codex's
  second design pass: bounded by the first settled date, a release before it made the next date count as
  settled with every record it needs still held.)
- **What the committed cuts gave, and what replaces it:**
  - `positionBefore(D)` and a date's cut: `start(D)` and `end(D)`;
  - a date whose records an in-memory source let go of (ADR 061's `isSettled`): a source that has let go of
    a record its file needs, released **past `needed(D)`**. Such a date cannot be written again whole and
    counts as settled; a date with no file whose records are all held is settled again. (Codex's design
    review: with "released at or past `end(D)`", a moved-out file of a date whose `CONTINUOUS` fills from
    earlier dates were let go of would be written again without them; this was so on `master` too);
  - the continuous pass's previous settled date (T-0253): the trading day before `D`;
  - a `CONTINUOUS` fill's trade date: the first date of the day-end record at or after it; a fill after the
    last day-end record is the open date's (as `TradeDates` today).

**Gone:** `EodWatermark`, `FileEodWatermark`, `InMemoryEodWatermark`, the files `watermark_<D>_<shard>.txt`
and `floor_<shard>.txt`, and what writes and reads them. A venue's output directory may still hold such files
from an earlier release: they are not read, and `RELEASES.md` says they can be removed.

### 2. On a matching cluster: one source for each shard, read from its output recording

- **Settlement has one source for each shard,** in the same settlement file. Each shard's dates are found
  from its own `DAY_CLOSED` records (section 1), so a shard's fills are its date's by its own close, whatever
  the other shards did or when their records arrived. A date can be settled once every shard's source has
  a record that ends it (a shard that is down holds the date's settlement up, as today).
- **A shard's source is its output, read from a member's recording of it** by identity (ADR 041, "Reading
  by identity", `OutputRecordingReader`), from the recording's first record, and followed as the member
  writes it. The member is chosen by the aggregation replica's rule (ADR 055 section 2): the highest
  member that is not the leader, whose archive answers and whose recording holds the place; on a shard of
  one member, that member. The reader is the replica's (`ShardReader`, with its leader watch), opened
  **without blocks**: it reads the output recording alone, not the log (settlement takes nothing from the
  client blocks, below). It runs on a thread of settlement's own in the process that runs the end of day.
  An error of the recording itself (another log, a place ahead of a fork), which stops a replica, stops that
  shard's reader: settlement then answers `FAILED`, naming the shard and the error, and the gateway goes on.
- **A record's position is its record number** in the shard's output, which is the same on every member
  and after every restart of the same log. (A restored log numbers again from an old point, ADR 041; what
  settlement does across a fork is filed as T-0605.)
- **The source keeps, in memory,** each fill of its dates not yet settled (its order, fill id, account,
  instrument, side, price and quantity: 64 bytes) and every day-end record. The rest of the output (market
  data, other reports) is passed over as it is read.
- **A fill's account, instrument and side are the output's,** written into each fill by the engine from the
  matching command (T-0271), which the gateway made from the same order context as the order's client
  block. *Changed from #599's text*, which says "from its entry's client block": a fill of a resting order
  is written under the aggressor's entry, whose client block is the aggressor's, so the block would have to
  be kept for every open order from the recording's start, as the replica does. The fill's own fields need
  nothing kept, cover auction fills, and are what the log says. No settlement record comes from the
  order-context store on a cluster.
- **Busts and corrections:** none can be made on a cluster until T-0537 (ADR 041), so a shard's source has
  fills and day-end records only.
- **Records of dates already settled are let go of as they are read.** At each day-end record it reads, the
  source lets go of every record before `end(X)`, where `X` is the latest date before that record's first
  date that is settled (ADR 061's `isSettled`) and, where an instrument is settled `CONTINUOUS`, whose fills
  have all matured by a settled date (`X` plus the longest such lag, in business days, is settled; T-0271's
  rule). After each run, T-0271's release lets go as today. So the source holds the unsettled dates, and the
  dates a `CONTINUOUS` fill still needs, whether it reads history after a start or follows the shard live.
  A date whose file was moved out (Feature 029 Rule EOD-11) is settled again only while no later date is
  settled: once a later date's file exists, the date's records were let go of, and it counts as settled
  (as ADR 061 "As built" has it for the in-memory records; Rule EOD-11 says so for a cluster).
- **The test reset** forgets each source's day-end index with its records.
- **A recording that does not start at the log's first record** (a member whose recording was started on a
  later record) holds no record before its first. A date whose file needs a record before it (its
  `needed(D)` lies before the source's first record: its own records, or the `CONTINUOUS` fills that
  mature on it) is not settled: settlement fails with a message naming the shard, and never writes a file
  with part of a day (Codex's design review).
- **Settlement waits for its readers.** The settlement catch-up (ADR 061 section 3) waits, as today, up to
  `market.eod.close-timeout` for each source's day-end record of the date it settles. While a reader is still
  reading the history it found when it opened, the catch-up answers `FAILED` ("the shards' output is still
  being read"); **when every shard's reader has caught up once, the catch-up is run again** on the end-of-day
  thread, so a start settles what is owed without waiting for the next trigger (design review, round 1).
- **Where it runs:** where the end-of-day run runs and settlement is configured: gateway 1. Its readers start
  with the run's start-up, once the gateway has read its state back (ADR 061 "As built": a spare that waits
  for the binding runs nothing), so **a spare reads nothing and holds nothing** until it takes over; then it
  reads the history as a restart does. The other gateways make no settlement source and read no recording.
- **The output directory** is where settlement's record of what is settled is (ADR 061 section 3). A spare on
  another host with a directory of its own settles again, at its takeover, every date from the shards' first
  settled date (as a restart does on `master` after the files are moved out); gateway 1 and its spare share
  `market.eod.output-dir` where that is not wanted. `settings.md` says so.

### 3. Off a cluster: as today, without the cuts

Topologies A, B and C have one shard. Its source stays the matching event log with persistence (B and C,
joined with the order-context store until step 9 retires them) or the in-memory capture (A). Its dates are
found by section 1 from its `DAY_CLOSED` records, in place of the cuts.

### 4. The RFQ trades: no floor

The RFQ source stays the RFQ event journal (or its in-memory capture), with its dates found by section 1
from its markers. The floor kept the legs journaled by 0.1.28 out of settlement: they have no account (ADR
049). Such an entry is known by what it is: it has no schema version, and is read as version 9 (ADR 049
section 3). **Settlement leaves out an RFQ leg read at a schema version below 10**, with a warning, in place
of the floor. A leg of account 0 written since (a quote with no Account, which resolves to 0) is settled, as
on `master` (design review, round 1). RFQ on a cluster is step 7 (T-0310); until then RFQ is refused with several gateways (ADR
057), so the RFQ source is only ever in a venue of one gateway.

### 5. Several gateways

Settlement no longer depends on which gateway holds the executions: on a cluster it reads every shard's
output. **`GatewayCountCheck` no longer refuses `market.eod.output-dir` with `market.session.gateways` above
1.** Gateway 1 settles (section 2).

## Settings

| Key | Default | What |
|---|---|---|
| `market.eod.replay-endpoint` | — | On a matching cluster with `market.eod.output-dir`: where the members' archives send settlement's replays, this host and a port. Required there; the start-up fails without it. |
| `market.eod.archive-response-endpoint` | the replay endpoint's host, any port | Where the members' archives answer settlement |
| `market.eod.egress-endpoint` | the replay endpoint's host, any port | Where the shards' clusters answer the leader watch |

A shard's members are found from its ingress endpoints
(`market.transport.matching-channel.cluster.[shard-<n>.]ingress-endpoints`): the member's host, and its base
port from the fixed port layout (`MatchingClusterMember.Spec`), as the replica finds them from its own
settings. The orchestrator gives gateway 1 and its spare a replay endpoint where settlement is configured.

## Formats

No store changes: the shards, the replica and the gateways write what they wrote. The cut and floor files
are no longer written or read.

## Costs

- **A start reads every shard's whole output again,** market data included, from the first record: the
  time it takes grows with the venue's history, and the settlement catch-up waits for it (it answers
  `FAILED` until then, and runs again when the readers have caught up). Memory holds what is unsettled and
  what a `CONTINUOUS` fill still needs (section 2). A starting place (the replica could keep each shard's
  day-end places, from the log) is filed as **T-0604**.
- **Off a cluster,** the matching event log of Topologies B and C is read from its start once per process,
  to index its day-end records (section 1), until step 9 retires it.
- **Settlement reads a member's archive,** as a replica does: the same load on the same followers.

## The tests, by acceptance box

| Box | Tests |
|---|---|
| 1. Every trade between the two closes, once, with several shards; a restart part-way | Two real shard clusters of three members (market-app, integration): trades on both shards over three dates, with the shards' closes in different orders and one shard closing two dates in one record; settlement from the recordings writes the files; a second settlement, started again after the first date (a new process: new readers, new sources), writes the rest; the files equal those of one uninterrupted settlement, and every fill is in exactly one file. Unit: section 1's rules on each kind of range and on RFQ markers |
| 2. The cuts gone | `EodWatermark`, `FileEodWatermark`, `InMemoryEodWatermark` and their tests removed; the processor's tests settle from the records alone; `PersistenceRestartSystemTest`'s watermark assertions replaced by a restart that settles the same file; a test that no `watermark_` or `floor_` file is written; RFQ: a refused first cut sent with the next date's, and an old-version leg left out. Code comments that name the cuts (`TestResetService`, `AdminRestController`, `TopologyCEndOfDaySystemTest`) |
| 3. Several gateways | `GatewayCountCheckTest`: `market.eod.output-dir` with two gateways is accepted |
| 4. Documents | Feature 029 (`docs/system-design/features/029-*`, and `docs/tech-design/features/029-end-of-day-processing.md` and its tests document), Feature 011's design (the RFQ cut), ADR 041, ADR 044 (the release against the cuts), ADR 049 (the floor), ADR 057, ADR 061 (section 6 replaced), `docs/tech-design/modules/market-app.md`, `market-session-tests.md`, this ADR's "As built", `settings.md`, `RELEASES.md` |

## The choices

- **Each shard its own source**, rather than one source with a date ending at the last shard's close: a fill's
  date is then its own shard's, and does not depend on arrival order.
- **Read from the recording, not the live stream:** the live stream is gone after a restart; the recording is
  the output itself, and has its identity.
- **From the recording's first record at each start**, rather than from a place kept somewhere: a place kept
  in settlement would be the cut again; one kept by the replica is a new protocol, filed as T-0604 (see "Costs").
- **The fill's own account, instrument and side** (section 2).
- **Records of settled dates let go of as read**, so neither a restart nor a long run holds the venue's
  history in memory (ADR 044's bound).
- **No floor:** a 0.1.28 leg is left out by what it is (its schema version), not by where it is.
- **A spare reads nothing until it runs,** rather than following the shards: it would hold every unsettled
  date without settling one, and a takeover reads the history once.

## Rejected

- **Saving where each date ended,** in a file or in memory across a takeover: a store beside the log (the
  user's rule on #513), and what #599 removes.
- **Settlement in the aggregation replica:** it reads every shard already, but it has no calendar, no RFQ
  path and no files; the run and its catch-up are in gateway 1 (ADR 061, "The choices").

## As built (T-0599)

- **`market-eod`:** `DayEnds` (a source's day ends) and `DayEndIndex` (the rules of section 1, over the records
  kept in memory in the order read; `addClose` for a shard's close, `addMarker` for an RFQ marker). `EodProcessor`
  takes a `DayEnds` for each source in place of an `EodWatermark`: `run(date, firstSettled)` throws, writing
  nothing, while a source has no record that ends the date or holds no record before `needed(date)`;
  `isSettled(date, firstSettled)`, `letGoBefore` (section 2's let-go rule) and `latestFileBefore` (section 1's
  `Q`). `EodController(processor, timeout)` waits for every source's record (`awaitEnds`, 30 s) and runs it.
  `EodWatermark`, `FileEodWatermark`, `InMemoryEodWatermark` and `EodCutLocator` are removed.
- **`market-app`:** `RecordDayEnds` (the day ends of the event log, the in-memory capture or the RFQ journal,
  indexed as read); `ShardSettlementRecords` (a shard's fills at their record numbers, decoded from the output
  records, and its `DayEndIndex`); `ClusterSettlementSources` (the shards' records and their `OutputFollower`).
  `EodConfiguration` makes `MatchingSources` (one source for each shard on a cluster, one off it) and
  `RfqSettlementSource`, and adds every source to the processor; `SettlementCuts` is removed. `ShardDays` gained
  `firstSettled()`, which the shards' let-go uses. The run (`EndOfDayRun`) starts settlement's sources at its first
  start-up (`Settlement.start`; on a cluster the start-up runs after the read-back, ADR 061 "As built"), and runs
  the settlement catch-up again on its own thread when they have caught up.
- **`market-aggregation`:** `OutputFollower` (public) runs one `ShardReader` for each shard, with its own Aeron
  client and `LeaderWatch`, on a thread of its own; `ShardReader` takes its endpoints (`ShardReader.Endpoints`) and
  opens a reader without blocks (`OutputRecordingReader.open`) when told to; `ShardSource.ofIngressEndpoints` finds
  a shard's members from its ingress endpoints.
- **RFQ:** `RfqSettlementJournal` leaves out a leg read at schema versions 1 to 9; version 0 is an event that was
  never encoded (`RfqEvent.schemaVersion`), which a durable journal does not hold.
- **The orchestrator** gives the session processes of gateway 1 (the active and its spare) on a cluster
  `market.eod.replay-endpoint`, on the process's fourth port, whether or not settlement is configured (the
  orchestrator does not know: `market.eod.output-dir` comes from the configuration overlay).
- **Built otherwise than written** (review of the branch):
  - while a reader is still reading the history, the catch-up waits `market.eod.close-timeout` (30 s) for the date's day-end record and
    then answers `FAILED` with "no day-end record of `D` reached the settlement records of source `n` in time"
    (not "the shards' output is still being read"); it runs again when the readers have caught up, as written;
  - what a shard's source lets go of as it reads is visible to the processor (`DayEnds.heldFrom`): a date whose
    file needs one of those records counts as settled and is not written again, also after a restart;
  - the test reset also clears what the processor released (`EodProcessor.startAfresh`);
  - the cluster sources read their settings when the run starts them, so a gateway other than gateway 1, which never
    starts them, needs no replay endpoint;
  - a record of another format version stops the shard's reader (`OutputRecordUnreadableException`, which the
    reader does not take for a member that is gone);
  - gateway 1 reads the cluster sources' settings at wiring (a missing replay endpoint stops its start), and a
    failed start of the sources stops nothing else of the run's start-up;
  - (Codex's branch review) a run checks again, after reading a date's records and before writing its file, that no
    source let go of one of them meanwhile (a shard's source can, reading its history at a start): the date then
    writes nothing and counts as settled; and settlement waits `market.eod.close-timeout` for the day-end records, as
    section 2 says (it waited a fixed 30 s).

### The tests, by acceptance box

| Box | Tests |
|---|---|
| 1. Every trade between the two closes, once, with several shards; a restart part-way | `SettlementFromTheOutputIT` (market-app): two real shards of three members in one process, a three-date script in which the shards close in different orders and one closes two dates in one record; the files' contents are worked out from the script; a settlement stopped after Monday and started again (new follower, sources and processor) writes the same files, and its shard 0 holds only the unsettled trade after reading the history. Unit: `DayEndIndexTest`, `EodProcessorDayEndsTest`, `EodCutSettlementTest` (one source per shard; a date waits for every shard; an RFQ marker's range), `OutputFollowerClusterTest`, `ShardSourceTest` |
| 2. The cuts gone | `EodWatermark`, `FileEodWatermark`, `InMemoryEodWatermark`, `EodCutLocator`, `SettlementCuts` and their tests removed; `EodProcessorCutTest`, `EodProcessorTest` and `PersistenceRestartSystemTest` check that nothing but the settlement files is written; `RfqSettlementJournalTest` (an old leg left out) |
| 3. Several gateways | `GatewayCountCheckTest.severalGatewaysAreChecked`: `market.eod.output-dir` with two gateways on a cluster is accepted |
| 4. Documents | Feature 029 (requirements, design, tech design and its tests document), Feature 011's design, ADRs 041, 044, 049, 054, 057 and 061, `market-app.md`, `java-conventions.md`, `settings.md` (generated), `RELEASES.md` |

**Not tested as written:** settlement is not run in an orchestrated system test (no system test configures settlement
on a cluster, and no admin path reaches an orchestrated gateway, #594); box 1's restart is a new set of readers,
sources and processor in one process, not a gateway's takeover.
