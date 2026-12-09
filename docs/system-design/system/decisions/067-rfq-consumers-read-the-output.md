# ADR 067 — RFQ's consumers read its output: one reader of RFQ's recording, and every consumer on it; RFQ's Chronicle logs go; `EOD_CUT` a venue command with an id

**Status:** Accepted and built (T-0617, step 7b-2 of [ADR 054](054-shard-log-only-truth.md); 2026-12-09). Where
the build differs from the text, "As built" says so. Design review: the stand-in reviewer in seven rounds, Codex in two
passes; the two restart cases of section 6 were filed (#630), and the response poller's fork check was noted on
#605. The user decided, on
#617: the task is done whole ("Attempt it all"); on #310 (2026-12-07): the aggregation replica reads RFQ's output so
that its totals include RFQ trades, Topologies B and C run a one-member RFQ cluster, Topology A stays in memory.
Everything else was decided without asking (the user's rule: take the safest option and report it) and is listed
under "The choices".

Builds the rest of ADR 054 decision 8 for RFQ. Amends [ADR 048](048-rfq-command-log-and-event-journal.md) (sections
1, 2 and 6: no Chronicle log or journal remains), [ADR 058](058-published-totals.md) (RFQ legs in the totals),
[ADR 061](061-venue-commands-and-close-day.md) (section 3: the RFQ cut with an id), [ADR 062](062-settlement-from-the-output.md)
section 4, [ADR 063](063-consumers-read-the-output.md) (sections 2 and 4: RFQ's source), [ADR 064](064-drop-copy-from-the-output.md)
(section 6: the refusal lifted) and [ADR 066](066-rfq-on-a-cluster.md) (sections 5, 7 and 8).

## Context

- **After T-0614** RFQ runs as shard 15 of a cluster of its own (ADR 066) in every deployment but Topology A. Each
  gateway copies RFQ's recorded output into a Chronicle RFQ journal (`RfqOutputCopier`, `<event-log-path>-rfq/events`
  or `<transportRoot>/rfq-gateway/events`), and every consumer reads that copy: the gateway's response poller, audit
  (`RfqJournalSource`, keyed by the copy's queue index), settlement (`RfqSettlementJournal`), the event feed
  (`VenueSources.rfqEvents`, Topology B's path only: an orchestrated feed reads no RFQ at all), and gateway 1's
  copier prints RFQ trades to an in-process market-data pump (none where market data runs in a process of its own).
- **Refused until this task:** the `drop-copy` role beside `rfq-member` (RFQ's trades are in no output it reads), and
  a one-host `audit` role beside `rfq-member` (it reads matching's Chronicle queue and nothing of RFQ). RFQ with
  several gateways is already allowed (ADR 066).
- **The Chronicle command log** (`ChronicleRfqCommandLog`, `RfqStores.durable`) is reached by no deployment: it
  needs `market.rfq.cluster.mode=NONE` with persistence, which nothing sets.
- **The aggregation replicas** read the matching shards only; every gateway counts every RFQ leg into its positions
  and daily volumes itself, keeps RFQ's share apart, and puts it back after a read-back (ADR 066, "As built",
  section 9).
- **RFQ's day cut** (`EOD_CUT`, command type 13) carries a date and nothing else: no id, no repeat is recognised, and
  the run never learns that RFQ took it.
- **The shared reader** `OutputFollower` (market-aggregation) keys its start places and forks by the source's index
  in its list, which equals the shard number only for matching shards; its consumers decode into buffers of
  matching's largest record (1,048 bytes); RFQ's records go up to 32,768.

## Decision

### 1. One reader of RFQ's output

- **`RfqOutput`** (market-aggregation, beside `OutputFollower`): a follower of RFQ's cluster as one source (its
  members, `RfqProtocol.SHAPE`, shard number 15), read by the reader rule of ADR 063 (a follower member when there is
  one). It hands each `OUT_EVENT` record on as an `RfqEvent` decoded by `RfqEventCodec`, stamped with the record's
  number and log incarnation (as the copier stamps them), with its whole `Place`; other record kinds are passed over.
  It runs on a thread of its own or is polled by its owner's thread (`startPolled`, `poll`), as `OutputFollower`.
- **Every RFQ consumer reads from RFQ's first record kept** (the recording is never pruned: ADR 066 section 3) and
  acts only on records after its own place, where it has one. Reading from the first record is how a consumer that
  needs the context records (`PARTICIPANT`, `RFQ_CONTEXT`: the CompIDs and clients' ids, ADR 065 section 4) has
  them, whatever its place; the cost is a scan of RFQ's whole output at each start, as the gateway's copy does today
  (Consequences).
- **A consumer with a saved place reads in two passes,** so that its place keeps ADR 063's checks (R4 at a fork, R8
  behind the kept output): a **context pass** from the first record up to its place's record number, which hands on
  the context records only (`RfqOutput.contextUpTo`: a reader from the first record, closed at that number or at the
  recording's end), then its **reader from its place** by its rules (`startPlaces`, stop when behind, the listed
  forks), as a matching shard's consumer reads. A place on the lost end of a restored log is then met by the
  recording scan's fork check, not passed by a replay from the first record (Codex's design review, pass 2). A
  consumer with no saved place reads in one pass from the first record.
- **`RfqOutput` maps its one source to RFQ's shard number itself:** its `OutputFollower` has one source, at index 0,
  and `RfqOutput` gives its owner places, start places and forks under shard 15 (the number in the records), so
  `OutputFollower` and the matching consumers keep their indices. The decode buffer is RFQ's largest record.
- **Settings.** A gateway (`market.rfq.cluster.mode` `LOCAL` or `REMOTE`) reads RFQ's output with its cluster
  settings (ADR 066 section 7) and its RFQ media driver. **Any other process that reads it** (the event feed, the
  `audit` role, `market-data-primary`, `drop-copy`, `aggregation-replica`) is given it under `market.rfq.output.*`:
  `hosts`, `base-port`, `host` (its own address), `replay-endpoint` (`host:port`; its archive-response and egress
  endpoints are `host:0`) and `aeron-dir` (an embedded media driver's directory; by default one of its own under the
  temporary directory). No `market.rfq.output.hosts`: the process reads no RFQ. **A Topology B event feed** (an
  event log given) with no `market.rfq.output.hosts` says at its start (WARN) that it reads no RFQ trades and names
  the settings that give it RFQ's cluster: the venue's one-member cluster finds its ports by ADR 066's search (a
  block from 40400, several venues on one host), so a venue whose feed reads RFQ sets `market.rfq.cluster.base-port`
  and gives the feed the same port (`settings.md`, `RELEASES.md`). No profile fixes the port (parallel venues on one
  host, as the system suite's forks run them).

### 2. The gateway reads RFQ's output; its copy goes

- **The response poller reads RFQ's output** through an `RfqEventReader` over `RfqOutput`, polled on the poller's
  thread (a small queue between the follower's handler and the poller's one-event `poll`, holding at most one
  `poll`'s records). **A position is a record number.** The start is **one pass** from the first record: the records
  up to the reported position `R` are taken in for the context and the totals (`takeInContext`, which stops before
  the first record past `R`), the records after it are delivered (the catch-up, to `caughtUp`), and every
  unresolved risk check the pass met is answered at its end, as today; live, the poller reads on. Nothing past one
  `poll` is held in memory, and the output is replayed once at a start.
- **The reported position is kept** in the gateway's `session-position` file (a plain memory-mapped file, not
  Chronicle) with RFQ's log's first incarnation beside it (the file's unused first slot). **A fresh file, or a
  position of another RFQ log** (a new gateway, a new directory, new cluster directories), takes in RFQ's whole
  output as the start finds it and delivers none of it (what came before was the venue's before this gateway), and
  its last record becomes the reported position, as `master`'s copy reported from its end (corrected in the branch
  review: the design said "from the first record"). An output with no record at the start delivers from its first
  record. **After a restart, the start waits for the reported position:** a follower whose recording ends before
  it is behind, and the records up to it are taken in, never delivered or printed again; the start is refused past
  its time-out (`RfqOutputEvents`, naming the record it reached). The log is named by the recording's first record of any
  kind (a follower holding control records only, such as a gateway's fence, names it too), and a gateway that holds a
  position of some log waits for such a record rather than take its output as empty (Codex's branch review, pass 2;
  the gateway's transport connects, and its fence is recorded, before the start reads). On a new log the poller writes the position 0 and forces it before it
  writes the new incarnation, so a crash between the two never leaves the new incarnation beside the old log's
  position.
- **Caller-visible:** the notices' QuoteRespID (`<rfq>-N<position>`) carries a record number in place of a
  Chronicle index (`api-contracts.md`, `RELEASES.md`).
- **Gone:** `RfqOutputCopier`, the gateway's journal (`<root>/events`), `RfqStores.gatewayCopy` and `durable`,
  `market.rfq.cluster.journal-path` (the gateway's directory is `<event-log-path>-rfq`, or `<transportRoot>/rfq-gateway`
  as the orchestrator names it with `market.rfq.cluster.gateway-dir`), and the liveness of the copy (the poller's
  `liveCopy`: a record is read once it is recorded, so a group is read whole or waited for, as the copy's was).
- **Topology A is unchanged:** the engine in memory, its in-memory journal (`InMemoryRfqEventJournal`), its poller.

### 3. Market data prints RFQ trades from RFQ's output, wherever it runs

- **A process with a market-data pump or a cluster market-data feed reads RFQ's output** and prints each trade once,
  from its requester's `TRADE_EXECUTED` leg, after it has caught up (a print made while catching up would print the
  past again; as ADR 066 section 8). In a gateway (Topologies B and C) the poller's reader prints; in an
  orchestrated `market-data-primary` an `RfqOutput` of its own, on its own thread, prints into the broker as the
  matching shards' feed does. The print keeps the trade's bare number (#628). **Topology B's relays** already print
  RFQ trades: the session process runs the primary pump (`topology-b-primary`), which forwards each print to the
  relays (`RelayMatchingEventPublisher`); ADR 066's "As built" note that they do not is corrected, and a system test
  shows a relay's client receiving an RFQ print.
- **Gone:** the copier's prints and the WARN that RFQ trades are not printed where market data runs elsewhere. The
  orchestrator gives `market-data-primary` RFQ's cluster when the manifest has `rfq-member`.
- **Topology A keeps the engine's prints.**

### 4. Audit reads RFQ's output, by identity

- **`RfqAuditSource`** (market-app) reads RFQ's output (section 1) from the first record, takes in the context
  records (the clients' ids that best-execution rows carry, as `LazyClientIds` takes them from the poller today), and
  records each `TRADE_EXECUTED` leg and each `BEST_EXECUTION` record after its saved place. **Its place** is RFQ's
  `OutputPlace`, keyed `(15, first incarnation)` in `audit_output_places` (JDBC) or the file store's `output-places`,
  written with its rows (ADR 063 section 3), so a new RFQ log starts at its first record.
- **Its rows are keyed by identity:** a trade leg `(15, log incarnation, command number, n)` in `market_trade_records`
  (the key of ADR 063, unchanged); a best-execution row the same, in `market_rfq_best_execution`, which gains
  `log_incarnation`, `record_n`, `record_number` and `log_position` and the unique key `(shard_id, log_incarnation,
  seq_no, record_n)` in place of `(shard_id, seq_no)` (Flyway `V25`; existing rows get incarnation 0 and `record_n`
  0, as `V24` did). The file store's `writeOutput` takes best-execution records, and its best-execution lines carry
  the identity; a line is a repeat by identity.
- **Where it runs:** where audit records RFQ: gateway 1's session process (a one-gateway topology, or producer 1 of
  an orchestrated deployment), or, in a one-host manifest with an `audit` role, that role, which the orchestrator
  gives RFQ's cluster and an embedded media driver; gateway 1 then records no RFQ. RFQ's rows are written by one
  process, as matching's are.
- **Gone:** `RfqJournalSource`, the RFQ queue position (`audit_watermarks` row 15, `position-15`). Topology A keeps
  the in-memory feeds of the poller.
- **No row is recorded twice across the change:** an RFQ cluster's rows before this task were keyed by the copy's
  queue index; this task changes RFQ's cluster's directories (section 7), so the new log's rows are new, and the old
  rows stay as they are (incarnation of the old log, a different key). No release holds RFQ's cluster yet (the
  release hold).

### 5. Settlement reads RFQ's output

- **RFQ's settlement source** reads RFQ's output (section 1) from the first record, on its own thread, started with
  the matching shards' sources (`Settlement.start`): `TRADE_EXECUTED` legs (schema version 10 or more, as today) are
  fills, `EOD_CUT` markers are cuts with their date, positions are record numbers, and records are let go of as
  dates are settled (ADR 062). It runs where settlement runs (gateway 1). `latestMarkerDate` reads it.
- **Gone:** `RfqSettlementJournal`. Topology A keeps `InProcessSettlementCapture`.

### 6. `EOD_CUT` is a venue command with an id

- **The id** is a venue command id of the sending gateway (`VenueCommandIds`: `[0:1][producer:12][count:51]`),
  taken from its `VenueCommandSender`'s count, the same count as its matching venue commands, and carried in the
  command's `rfqId` (unused by `EOD_CUT`). Each RFQ cut takes a new id, whether sent with a `CLOSE_DAY` or alone by a
  trigger's catch-up.
- **Applied at most once:** RFQ's service admits it through `ShardService.admitVenueCommand` (the venue marks of
  ADR 061, already in the shard's snapshot); a repeat (an id at or below its producer's mark) writes nothing. Id 0
  (Topology A, the admin process) is never passed over.
- **Reported in RFQ's output** when admitted, by a journal-only record `VENUE_COMMAND_TAKEN` (event type new, never
  sent to a client) carrying the id in `tradeId`, under the command's number; and the `EOD_CUT` marker, when written
  (at once, or once a held cut is released), carries the id in `tradeId` too. `RfqDayCut` keeps each held cut's id
  with its date (snapshot version 2).
- **Taken up at a start:** a gateway's sender continues its count above the highest of its producer's ids in RFQ's
  output (read at the poller's start) as well as the read-back's (ADR 061 section 1), so a new id is never at or
  below RFQ's mark. Off a matching cluster the direct sender's count starts at the venue clock's milliseconds (ADR
  061), and also above RFQ's highest.
- **The sender sends no RFQ cut until both take-ups have run** (the read-back's, where there is one, and RFQ's
  output's at the poller's start): a cut asked for before is sent once they have, in order.
- **The owed cuts wait for RFQ's settlement source to catch up.** `latestMarkerDate` (the latest RFQ marker in the
  source, ADR 061 section 3) answers only once the source has read RFQ's output to its end; until then the run sends
  no RFQ cut: it waits for it up to `market.eod.close-timeout`, and past that its RFQ cuts are left as a refused cut
  is (the run `FAILED` until the next trigger or operator's run sends them, ADR 061). So a run that starts with its
  source behind does not send again the cuts the source has not read yet. Topology A's in-memory capture is always
  caught up.
- **Two restart cases are filed, not closed here** (#630; the user's rule on edge cases in exceptional events; both
  are on `master` today, where the source is the gateway's copy): a cut RFQ holds behind a selection has no marker
  yet, so a gateway 1 that restarts while it is held sends that date again; and a reader caught up to a follower's
  end can be behind the leader. In both a date can get a second marker (Codex's design review).
- **Settlement** reads cuts as before; the id makes a repeat harmless and names the command in the output. The run
  keeps sending owed cuts oldest first (ADR 061 section 3).

### 7. RFQ's Chronicle logs go, and old files are refused

- **Gone from the code:** `ChronicleRfqEventJournal`, `ChronicleRfqCommandLog`, `RfqCommandLog`, `RfqStores` (the
  gateway's directory and position become `RfqGatewayDir`), the engine start's replay from a command log on disk
  (`RfqStores.commandSource`; the engine's replay machinery stays, run by its tests), `VenueSources.rfqEvents` and
  `VenuePaths.rfqEventLogDir`; from the settings: `market.rfq.cluster.journal-path`,
  `market.event-feed.rfq-event-log-path`; from the documents: every RFQ Chronicle path.
- **Refused:** a gateway whose RFQ directory holds `events` or `commands` (a journal or command log of an earlier
  release) refuses its start, naming the directory to move away; a process given `market.rfq.cluster.journal-path`
  or `market.event-feed.rfq-event-log-path` refuses its start, naming the setting that replaces it. The cluster
  directory format (`ClusterDirectoryFormat.DIRECTORY_FORMAT`, one for every cluster) goes up one, so every member,
  RFQ's and matching's, refuses directories written before this task (RFQ's records lack section 6's record and
  fields): new cluster directories, as every step of ADR 054, the venue's rule before 1.0.0. `RfqSettingsValidator`'s
  text on `REBUILD` no longer names a command log.

### 8. The event feed reads RFQ's output

- **RFQ's output is a source of the feed, `shard-15`,** in both of its runtimes (the cluster runtime and Topology
  B's queues), read by an `RfqOutput` of its own driven by the feed's thread. Its place goes in the `output-places`
  state under `15:<first incarnation hex>`. It is independent of the matching shards' sources: its cold start (no
  place for this log, or a listed fork) resets RFQ's part of `trade-stats` only (`resetPart(false)`, as today) and
  reads RFQ from its first record; the shards' cold start leaves RFQ's part as ADR 063 says.
- **RFQ's `trades` rows** take the identity: `eventId` = `<incarnation hex>:15:<command number>:<n>`, with
  `incarnation`, `shard`, `commandNo` and `n` of the record (record version 4, unchanged; the `q:15:` form goes).
- **The orchestrator** gives the `event-feed` role RFQ's cluster when the manifest has `rfq-member`.

### 9. Drop copy reads RFQ's output

- **The `drop-copy` role reads RFQ's output** with an `RfqOutput` of its own, beside its matching shards' follower:
  it takes in the context records (each participant's CompID, the clients' ids), pairs a trade's two
  `TRADE_EXECUTED` legs by trade id, and hands the pair to its `DropCopyService` as the gateway's
  `RfqTradeDownstream` does today (`onRfqTrade`, report id `R` + trade id), each side sent to its firm's partition by
  the leg's `firmId`. It accepts Logons once both readers have caught up.
- **Lifted:** the manifest validator's refusal of `drop-copy` beside `rfq-member`. The orchestrator gives the role
  RFQ's cluster.
- **Off a matching cluster** (Topologies A, B, C) drop copy stays in the session process, fed by the poller's
  `RfqTradeDownstream`, which now reads RFQ's output (section 2).

### 10. The aggregation replicas count RFQ's trades

- **Each replica reads RFQ's output** (section 1) beside the shards it reads, and counts each `TRADE_EXECUTED` leg
  into the totals of ADR 058 under **RFQ's own producer slot** (`RFQ`, producer 0, which no gateway has: gateways are 1 to 4093, 4094 the deciding replica, 4095 the admin process): its
  position `(account, instrument, RFQ)` and its daily volume `(account, instrument, RFQ, RFQ's source slot)`, the
  slot after the matching shards. An `EOD_CUT` marker ends RFQ's slot's day (`dayEnd`), as a shard's `DAY_CLOSED`
  ends its own. The orchestrator gives the `aggregation-replica` role RFQ's cluster (its hosts, base port and a replay endpoint of
  its own) when the manifest has `rfq-member`. The checkpoint holds RFQ's place (checkpoint format up one); a replica with no RFQ place for this
  log reads RFQ from its first record. So the replicas' venue totals (positions and daily volumes, and their
  checkpoints) include every RFQ trade. No breach level reads them yet: ADR 059's levels are decided from the firm
  table (open exposure, resting orders), which RFQ legs do not enter.
- **What the gateways see is unchanged:** a gateway keeps counting every RFQ leg itself, exactly, as on `master`
  (its RFQ share kept apart across a read-back, `RfqTotalsRebuild` at its start, ADR 066 section 9), and **the
  replicas' publications and read-back answers leave out RFQ's producer slot**, as a publication leaves out its
  subscriber's own producer (ADR 058 section 3). So no leg is counted twice in a gateway, none is lost across a
  read-back, and the gateway's totals do not wait on the replica's RFQ reader (ADR 058's age rule is unchanged:
  RFQ is in no publication). The totals publication's format is unchanged.
- **The notional basis travels with the trade.** The replica has no reference data (ADR 058); a matching fill's basis
  comes from its order's client block. An RFQ's basis is the instrument's at the gateway that sends its request:
  the gateway puts it in the request's terms (`RfqGatewayTerms`: price basis and multiplier), the engine keeps it
  with the RFQ (in its snapshot), and writes it into both `TRADE_EXECUTED` legs (two new fields, RFQ schema version
  21).

### 11. What is refused, and what is lifted

- **Lifted:** `drop-copy` beside `rfq-member` (section 9); a one-host `audit` role beside `rfq-member` (section 4).
  RFQ with several gateways stays allowed (ADR 066); the validator's stale comment saying otherwise is corrected.
- **New refusals:** section 7's old files and setting.

## Settings

| Key | Default | What |
|---|---|---|
| `market.rfq.output.hosts`, `base-port`, `host`, `replay-endpoint`, `aeron-dir` | none: RFQ's output not read | Section 1: a process that reads RFQ's output and is not a gateway (the event feed, the `audit` role, `market-data-primary`, `drop-copy`, `aggregation-replica`) |
| `market.rfq.cluster.base-port` | ADR 066's search | Section 1: set it on a Topology B venue whose event feed reads RFQ, and give the feed the same port |
| `market.rfq.cluster.gateway-dir` | `<event-log-path>-rfq` | Section 2: the gateway's RFQ directory (its `session-position`); replaces `journal-path` |
| `market.rfq.cluster.journal-path` | gone, refused | Section 7 |
| `market.event-feed.rfq-event-log-path` | gone, refused | Section 7 |

## Formats

- RFQ schema version 21: `TRADE_EXECUTED` gains the notional basis (price basis, multiplier); the new event type
  `VENUE_COMMAND_TAKEN`; `EOD_CUT` (command and marker) carry the venue id.
- RFQ snapshot version 2 (`RfqDayCut`'s ids; each RFQ's notional basis); the cluster
  directory format up one (every cluster: section 7).
- Aggregation checkpoint format up one (RFQ's place and its producer slot). The totals publication and the read-back
  answer are unchanged (RFQ's slot is left out of both).
- Flyway `V25` (`market_rfq_best_execution`'s identity). The audit files' best-execution lines gain the identity.
- Kafka `trades` record version 4 unchanged; RFQ rows' `eventId` takes the output's form.

## Test plan

| Box | Tests |
|---|---|
| 1. Chronicle logs gone; old files refused | Unit: a gateway directory holding `events` or `commands` refuses the start, naming it; the feed refuses `rfq-event-log-path`; a process given `market.rfq.cluster.journal-path` refuses its start; a member refuses a directory of the previous format. A test in market-app that none of the classes listed in section 7 loads (`Class.forName` fails for each). |
| 2. The consumers read RFQ's output; `EOD_CUT` with an id | Unit: `RfqOutput` (its places, start places and forks under shard 15; `contextUpTo`; integration on a real one-member RFQ cluster: an event larger than an MTU (a best-execution record of many dealers) replayed from the recording and handed on once, whole, with its shard-15 place, and a saved place on a restored log's lost end stopping the second pass at the fork; a record over an MTU; context and trades handed on with their place). The poller over `RfqOutput`: one pass split at the reported position (context and totals up to it, delivery after it, nothing delivered twice); a fresh file and a position of another log deliver from the first record; the position written 0 before the new incarnation. `RfqAuditSource` (JDBC and files: rows by identity, a batch read again writes nothing, a new log starts at its first record; best-execution rows with clients' ids). RFQ's settlement source (fills and cuts by record number). The feed's RFQ source (`trades` and `trade-stats` from RFQ records, `eventId`, its place, its cold start resetting RFQ's part only). Market data: a print once per trade, none while catching up. The replica: RFQ legs counted under RFQ's producer slot with the leg's notional basis, RFQ's day end, its place in the checkpoint; a publication and a read-back answer without RFQ's slot; a gateway's totals across a read-back unchanged from `master` (its RFQ share kept). `EOD_CUT`: a repeat id writes nothing; an `EndOfDayRun` whose RFQ settlement source has not caught up sends no RFQ cut, then sends the owed ones once it has, and no date gets a second marker; past the timeout the run is `FAILED` and the next trigger sends them; a held cut's id kept across a snapshot; the sender sends no RFQ cut before both take-ups, and then above RFQ's highest id. Integration (market-app, real one-member RFQ cluster): audit, settlement and the feed's RFQ source together over one run, restarted part-way, every trade once. System: every RFQ system test of Topologies B and C (the gateway over the output); `RfqClusterSystemTest` gains audit rows and a settlement file with its RFQ legs; an orchestrated system test with `rfq-member` and `market-data-primary` in which a market-data client receives an RFQ trade's print; Topology B's relay test in which a relay's client receives one. |
| 3. Refusals lifted; RFQ trades reach drop copy from RFQ's output | Unit: the manifest validator accepts `drop-copy` and a one-host `audit` role beside `rfq-member`; the resolver gives those roles, the feed, `market-data-primary` and `aggregation-replica` RFQ's cluster. System: an orchestrated cluster with `rfq-member` and `drop-copy` (`DropCopyRoleSystemTest`'s set-up): an RFQ trade between two firms reaches each firm's drop-copy session once, with both sides' CompIDs and ids. |
| 4. Documents | ADR 048, 058, 061, 062, 063, 064, 066 amended; Feature 011's requirements and design; `api-contracts.md`; `market-rfq.md`, `market-cluster.md`, `market-aggregation.md`, `market-audit.md`, `market-marketdata.md`; `settings.md`; `RELEASES.md` "Unreleased". |

## The choices (made without asking; the safest option)

- **Every RFQ consumer reads from the first record:** one rule, the context records always at hand; the cost is a
  scan of RFQ's output at each start, which the gateway's copy already pays (ADR 066), bounded by RFQ's traffic.
- **The poller reads the output itself** rather than an in-memory copy: an in-memory copy of the whole output would
  grow with the run (ADR 044); the record number is a position that survives a restart.
- **`EOD_CUT`'s id from the gateway's one venue count,** rather than RFQ's own count: one id space for a producer's
  venue commands, as ADR 061 says; its take-up reads RFQ's output too, so RFQ's marks never pass over a new cut.
- **The basis in the request's terms,** rather than reference data in the replica (ADR 058 keeps the replica without
  it) or the default basis (wrong for instruments with a multiplier).
- **RFQ under a producer slot of its own in the replicas, left out of what gateways receive,** rather than the
  gateways counting only their own legs and taking the rest from the publications: the gateways' totals stay exact
  and immediate, as on `master`, with no cut-over at a read-back and no RFQ in ADR 058's age rule (design review,
  round 1).
- **The owed cuts wait for the RFQ source to catch up,** and the two restart cases in which a date can still be cut
  twice are filed (#630): a rule in RFQ's engine or cluster service that passes over a date already cut would outlive
  the shared test venues' reset, which reopens matching's dates (design review, rounds 2 and 4).
- **The feed's RFQ source independent of the shards' cold starts:** their rows never mix (RFQ's part of
  `trade-stats` is reset apart today).
- **The operator sets RFQ's port where a feed reads it** (and the feed warns without it), rather than a fixed port in
  the profiles (parallel venues on one host) or a file of endpoints beside the event log (a new store).

## As built (T-0617, 2026-12-09)

Built as the sections above say, with these departures and details:

- **Section 1, settings and ports.** `RfqOutputReaderSettings` (market-app) reads `market.rfq.output.*` for the
  `audit` role, `drop-copy` and `market-data-primary`; the event feed reads them in `RfqOutputSettings` and the
  aggregation replica in `AggregationReplicaConfiguration`. `aeron-dir` not set, or set to the process's running
  driver's directory: the reader shares that driver; another directory: an embedded driver of its own there (the
  `audit` role and the replica launch one under the temporary directory when it is not set). The orchestrator gives
  no `aeron-dir`. Each reader's replay endpoint: the `event-feed`, `audit` and `market-data-primary` roles one more
  port of their role's block; a `drop-copy` instance the second port of its block of four (`aeronBasePort + 3850 +
  4i + 1`); aggregation replica `i` `aeronBasePort + 3700 + i` (a block new here); a market-data layer process
  `aeronBasePort + 2000 + 20n + 17`. The recording `audit` role is also given `market.audit.rfq.record=true`.
- **Section 1, `contextUpTo`.** Built in `RfqOutput` and used by audit. The event feed has no context pass: it needs
  only the `TRADE_EXECUTED` legs, so it reads from its place in one pass.
- **Section 2, the gateway.** `RfqOutputEvents` (market-app) is the poller's reader; its start waits for the
  output's first record or its end, and refuses the gateway's start after two minutes or on the reader's failure.
  `RfqGatewayDir` holds the gateway's directory and its `session-position`; the poller's `takeInContextUpTo` takes
  in the records up to the reported position; `liveCopy` is gone (the catch-up never cuts a group short). The
  engine's tests record commands with `RfqCommandRecorder` (test code of market-rfq). `market.rfq.cluster.journal-path`
  is refused by both `RfqSettingsValidator` and `RfqGatewayDir`.
- **Section 3, market data.** `MarketDataRfqPrints` (market-app) reads RFQ's output in `market-data-primary` with an
  `RfqOutput` of its own and hands each print through an `RfqTradePrintChannel` ring, drained on the cluster
  market-data feed's thread, under the record context `(15, 0)`; the reader waits for room rather than drop a print.
  Market data's readiness does not wait for RFQ's reader. **The SBE market-data line carries no RFQ print in an
  orchestrated deployment** (its line channels are the matching shards'): FIX market data prints them. Filed: #632.
  **An orchestrated `market-data-primary` off a matching cluster** (role-driven Topology B, Codex's branch review)
  has no market-data pump of its own: `MarketDataRfqPrintsConfiguration` gives it one, given `market.rfq.output.*`,
  which drains the prints' ring into the broker on its thread (the FIX acceptor's snapshot drain then moves to that
  pump, as in the primary shapes). That process gets no book market data, before this task and after it: filed as
  #634. **An end-of-day run at start-up** whose RFQ cut is not sent (RFQ's settlement source behind past the
  time-out) keeps the shards' starting point and answers `FAILED`, not `STARTED`, so a trigger sends the cut
  (Codex's branch review); a close completed by a late answer keeps its RFQ note too (`EndOfDayRun.waitingRfq`;
  pass 2), so it also answers `FAILED`.
- **Section 4, audit.** `RfqAuditSource`'s start reads RFQ's first event to learn the log's first incarnation, then
  looks up its place and runs the context pass, on threads of their own (a failed start is tried again by the
  recorder's back-off); the reader from the place is polled by the recorder's thread. The two-pass fork case (a
  saved place on a restored log's lost end) is not tested on RFQ's cluster: it needs a three-member cluster restored
  from a backup; the shard reader that `RfqOutput` runs has it (`AuditFromTheOutputClusterTest`).
- **Section 5, settlement.** `RfqSettlementRecords` (market-app) is built on every RFQ gateway and started only by
  gateway 1's run; it keeps a `DayEndIndex` of its own.
- **Section 6.** `VENUE_COMMAND_TAKEN` is event type 20, written by RFQ's cluster service (not the engine), and only
  for an id other than 0; a repeat never reaches the engine. The take-up of RFQ's highest id is
  `RfqOutputEvents.takeUpVenueIds`, run when the start first reaches the output's end. The basis is part of
  `RfqInstrumentTerms` (a list's lines carry their own), with `PRICE_BASIS` codes in `RfqEventCodec`. The replay
  tests' golden data was recorded again, with a `PERCENT_OF_PAR` RFQ of multiplier 25 and a held cut with an id.
- **Section 7.** The cluster directory format is 9. `EventId.QUEUE_RFQ` is gone, and `VenuePaths` names three
  directories.
- **Section 8, the feed.** In the cluster runtime `ClusterOutput` keeps RFQ's place in `output-places`; in Topology
  B's runtime `RfqFeedSource` keeps it itself. `FeedRuntime`: after a cold start or a gap, the next commit saves the
  checkpoint even when the positions are unchanged.
- **Section 9, drop copy.** `DropCopyRfqReader` (market-app) reads in one pass from the first record, as the
  matching reader, keeping no place. **Each side's firm comes from its CompID** through the session registry, not the
  leg's `firmId` (`TRADE_EXECUTED` carries none). `RfqTradeIds` (market-session) is shared by the poller and the
  role; `RfqDropCopy` is split out of `RfqTradeDownstream`; `DropCopyService.alsoOnReset` lets the role's reader
  drop a waiting leg at drop copy's reset. Logons and the role's readiness wait for both readers.
- **Section 10, the replica.** Checkpoint format 8: RFQ's place is at the end of the body (not in the heading, which
  `progress()` and the copy's trial read). A failure of RFQ's reader stops RFQ's reader only, not the replica
  (`rfqFailure`, the gauge `aggregation.replica.rfq.stopped`); with no `market.rfq.output.hosts` the replica reads
  no RFQ and launches no driver for it (`RfqDriver`). Gauges `aggregation.replica.rfq.record` and `.rfq.stopped`
  (`observability.md`). **Filed (#633):** a replica keeps the old RFQ log's rows when RFQ's log is replaced under a
  running venue (the saved place of another log is passed over and the new log read from its first record), so its
  totals count those trades twice.

### The tests, by acceptance box

| Box | Tests |
|---|---|
| 1. Chronicle logs gone; old files refused | `RfqChronicleLogsGoneTest` (none of the removed classes loads); `RfqGatewayDirTest` (an earlier journal or command log, and `journal-path`, refuse the start; a fresh file; the position 0 forced before a new incarnation); `RfqSettingsValidatorTest` (`journal-path` refused, naming its replacement); `RfqOutputSettingsTest` (the feed refuses `rfq-event-log-path`); `ClusterDirectoryFormatTest` (a directory of the release before the RFQ cut ids refused). |
| 2. The consumers read RFQ's output; `EOD_CUT` with an id | `RfqOutputTest` (records stamped, rules and places under shard 15, one source, `contextUpTo`); `RfqOutputEventsTest` and `RfqRestartSessionTest` (one pass split at the reported position, a fresh file and an empty output from the first record, the take-up of the producer's highest id, a print once and none while catching up, a failed start refused); `RfqAuditSourceTest` and `BestExecutionAuditTest` (JDBC and files: every record once across a restart and a new log, by identity, with the clients' ids); `RfqSettlementRecordsTest`; `RfqFeedSourceTest`, `TradeStatsProjectionTest` and `RfqOutputSettingsTest` (the feed: rows and stats with their identity, its place, a restart, a new log and a listed fork resetting RFQ's part only, Topology B's feed); `MarketDataRfqPrintsTest`; `RfqTotalsTest`, `CheckpointFileTest`, `ReplicaRfqClusterTest` and `AggregationReplicaConfigurationTest` (legs under producer 0, a cut ends RFQ's day, publications and read-back answers without RFQ, the checkpoint's place); `RfqOutputFieldsCodecTest`, `RfqClusteredServiceTest` and `RfqEngineSnapshotTest` (the basis and the venue id through the codec, the service and the snapshot; a cut admitted once); `VenueCommandSenderTest` (a new id for each RFQ cut, none before both take-ups); `EndOfDayRunTest` (the cuts wait for the source, past the timeout the run fails and a trigger sends them); `AuditConfigurationTest`. Integration: `RfqConsumersFromTheOutputIT` (a real one-member RFQ cluster: audit and settlement over one run with a cut, restarted part-way, every trade once; a record longer than an MTU recorded whole, once, with its shard-15 place). The fork case is not run (above). |
| 3. Refusals lifted; RFQ trades reach drop copy | `ManifestValidatorTest` (`dropCopyRunsBesideRfq`, `rfqRunsBesideAOneHostAuditRole`); `ManifestHostResolverTest` (the readers of RFQ's output, a market-data layer process and the recording `audit` role given RFQ's cluster; none without RFQ); `DropCopyRfqReaderTest` and `DropCopyServiceTest` (a trade's two legs one report, each side's firm, the reset, Logons waiting for both readers). |
| 4. Documents | As listed. |

System tests:

- `TopologyCRfqSystemTest` (fork group 2, the shared Topology C venue on its one-member RFQ cluster): an RFQ trade's
  two legs are audited keyed by their record's identity (source 15, the log's incarnation, a record number), its
  best-execution line is written once with its identity, and an end of day writes a settlement file with both legs,
  read from RFQ's output. The test reads only the audit lines its trade wrote: the audit directory outlives each
  start of the shared venue, and a new RFQ log numbers its RFQs and trades from 1 again.
- `TopologyBRfqDownstreamSystemTest` (moved to fork group 5, the Kafka execution, which has `market-event-feed` on
  its classpath): the venue's RFQ cluster on a free port block, the feed's `RfqFeedSource` reading it; both RFQ
  `trades` rows carry the `eventId` `<incarnation hex>:15:<command>:<n>`.
- `TopologyBRelayRfqPrintSystemTest` (fork group 3): a relay's market-data client receives an RFQ trade's print
  (`275=RFQ`), forwarded by the primary's pump.
- `RfqOutputConsumersSystemTest` (fork group 4; manifest `topology-c-rfq-consumers.yaml`: three `rfq-member`s, a
  market-data layer process, two drop-copy partitions, an aggregation replica): a FIX market-data client receives
  an RFQ trade's print, and each firm's drop-copy session receives the trade's report once (`571` = `17` =
  `R<trade id>`, both sides' OrderIDs, its own side's ClOrdID).
- Every RFQ system test of Topologies B and C runs the gateway over RFQ's output (the full suite).

## Consequences

- Every RFQ consumer reads RFQ's whole output at each start (as the gateway's copy did); each process that reads it
  is one more reader of a follower member's archive (ADR 063 rule 6), at most: each gateway, audit, settlement, the
  feed, `market-data-primary`, drop copy and each replica.
- RFQ's rows, places and Kafka ids are keyed by the output's identity; nothing of RFQ depends on a Chronicle index.
- RFQ's cluster directories, the aggregation checkpoints and the gateways' RFQ directories change: old ones are
  refused (the venue's rule before 1.0.0).

## Rejected

- **Keeping a gateway's copy for the other consumers:** a second store beside the log (the user's rule, "state only
  from the log").
- **The gateway forwarding RFQ's trades to the replicas or to market data:** a consumer that depends on a gateway's
  liveness (#619).
- **Each consumer starting at its saved place without reading the context:** best-execution rows and drop copy need
  the clients' ids, which only the context records hold.
