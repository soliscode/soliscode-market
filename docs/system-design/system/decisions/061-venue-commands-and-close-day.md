# ADR 061 — Venue commands: one command for every shard, with an id, applied once and taken up again; end of day as `CLOSE_DAY`

**Status:** Accepted and built (T-0523, the first half of step 5 of [ADR 054](054-shard-log-only-truth.md);
2026-12-06). Design review: the stand-in reviewer in ten rounds, Codex in three passes. Where the build
differs from the text below, "As built" says so. The user split step 5 in two on 2026-12-06 ("Split in two"): settlement from the output,
the removal of the settlement cuts and the lifting of ADR 057's refusal of settlement files with several
gateways are T-0599. The user's decisions are marked *(user)*. Everything else was decided without
asking (the user's rule: take the safest option and report it), and is listed under "The choices".

> **Changed by [ADR 067](067-rfq-consumers-read-the-output.md)** (T-0617, ADR 054 step 7b-2; built 2026-12-09): RFQ's cut (`EOD_CUT`) carries a venue command id of the sending gateway, applied once by RFQ's service and reported by `VENUE_COMMAND_TAKEN`; a gateway's take-up also reads RFQ's output. The owed RFQ cuts of section 3 wait for RFQ's settlement source to read RFQ's output to its end (up to `market.eod.close-timeout`; past it the run is `FAILED`).

## Context

- **ADR 054, decision 7 and the review's R1:** a command for several shards carries an id, and a repeat
  changes nothing. Its sender sends it to each shard until that shard's output reports it. A sender that
  starts takes up again an id that is in one shard's output and not in another's. End of day is one such
  command; kill switches and venue-wide state changes use the same mechanism (#523's seventh box).
- **End of day today** (Feature 029 Rule EOD-1a, ADR 040): `EndOfDayRun` runs in the session process,
  on a matching cluster in gateway 1 only (ADR 057 section 5); the other gateways follow the first
  `EOD_CUT` they see. A run sends `CANCEL_ALL_DAY`, then `EOD_CUT` (date in `price`), then the RFQ cut,
  runs the settlement cut, resets the daily volume counters, moves the closed instruments to `PRE_OPEN`
  and records the date in `end-of-day.last` (`EndOfDayLedger`). The ledger is the only thing that stops
  a second run for a date (#493's finding 3 is that it can be lost), and the triggers and the timed task
  read it. On a cluster the two commands fan out to every shard (`ShardedClusterTransport`) with nothing
  more than each shard client's outbox, which sends again until the leader acknowledges; a gateway that
  dies between two shards' sends leaves the second without its close until a later run. A shard with no
  instruments writes no `EOD_CUT`. No shard knows a business date.
- **`EOD_CUT`'s readers** besides settlement: every gateway's daily sequence reset (T-0237,
  `DailySequenceReset.onDayEnd` through `ArtioOutboundEventPoller.routeEodCut`), a follower gateway's
  `onCut`, and the aggregation replica (`Totals.dayEnd` for volumes, `ReadBackState.dayEnd` for the
  report tails of sessions logged off).
- **Daily volumes** are reset in four places: the run (`DailyVolumeStore.resetAll`), a follower
  gateway at the cut, the old `TradingScheduler.runEndOfDayReset`, and the aggregation replica, which
  removes a shard's rows at that shard's `EOD_CUT` record (ADR 058).
- **Kill switches and venue-wide state changes** on a cluster fan out the same way, from whichever process
  serves admin: a gateway (`session-active` with admin) or the admin process (producer 4095, ADR 057),
  once per shard through the outbox, with no id of their own. The shards echo kill switches as
  `KILL_SWITCH_ACK` records with session 0 (ADR 059 section 3); a venue-wide `STATE_TRANSITION`
  (instrument −1) has no record of its own, only each instrument's `PHASE_CHANGE`. On an orchestrated
  cluster no admin path works today (#594).
- **The pattern exists once already:** the deciding replica's `BREACH_LEVEL` (ADR 059, ADR 060) states a
  whole state, so a repeat changes nothing, and is resent to each shard until that shard reports it. It
  stays as it is; this ADR makes the same rule general for commands that are not states.
- **Rules that stand:** the matching engine holds no client rule and keeps only matching state (ADR
  054); the venue runs 24/7, so end of day happens while instruments trade (administrative cut,
  continuous instruments); a command that fails part-way is not solved (R7; T-0213's rule that a failed
  cut stops the shard stays).

## Decision

### 1. Venue commands

A **venue command** is a command that goes to every shard: `CLOSE_DAY`, the kill switches
(`KILL_SWITCH_SESSION`, `_FIRM`, `_ACCOUNT`) and their release (`KILL_SWITCH_RELEASE`), and a venue-wide
`STATE_TRANSITION` (instrument −1). On a matching cluster:

- **Its id** is `[0:1][producer:12][count:51]` (as built; the design said 52 count bits), in the command's `orderId`, which none of these commands uses
  otherwise (`MatchingCommand` gains no field). Id 0 means "no venue id".
- **Who gives ids: gateways only** (producers 1 to 4093). The gateway's **venue command sender** is the one
  place that sends a venue command. Under one lock it takes the id and appends the command to a **queue of
  its own for each shard**, and the take-up's commands (below) go into the same queues first; nothing waits
  under that lock. Each shard's queue is handed to that shard's client in order, by an offer that does not
  wait: a command the client's outbox cannot take now stays at the head of its queue and is offered again
  on the sender's next turn (every millisecond while a queue is not empty), and the queues of the other
  shards go on. So in each shard the order of first sends is the order of the ids, each shard client's
  outbox keeps that order after a change of leader too (`ClusterCommandClient`), and a shard whose outbox
  is full (it cannot acknowledge) holds up only its own queue. A queue is bounded by what was sent while
  its shard could not take it (venue commands are a few a day, and a run for a date is not sent again
  while it waits, section 3).
  The count goes up by one for each venue command; at the gateway's start it continues above the highest
  count of the producer that its read-back reports (section 1's take-up). **The admin process**
  (producer 4095) has no read-back, so until #594 it sends venue commands with id 0, as today: applied
  each time, never passed over, not taken up (a note on #594 says so).
- **Applied at most once in each shard.** Each shard keeps, for each producer, the highest venue command id
  it has applied (its **venue marks**, at most 4,093 entries, in its snapshot). A venue command whose id is
  at or below its producer's mark is passed over in log order on every member alike: it changes nothing and
  writes no record. Id 0 is never passed over.
- **Reported in the shard's output** by a record with session 0 that carries the id in `fillId`: the
  `KILL_SWITCH_ACK` (which has the field free), the new `DAY_CLOSED` (section 2), and a new `STATE_ACK`
  for a venue-wide `STATE_TRANSITION` (target state, sub-phase and marker as the command has them),
  which the clustered service writes after the engine has applied the transition. Every gateway reads
  them (ADR 057 section 4).
- **Sent to each shard until that shard reports it.** Within one gateway instance the shard client's
  outbox does this: it sends a request again until the leader acknowledges it, and an acknowledged request
  is in the log; a shard that is down gets it when it is back. A timer of its own would only add copies
  that the marks pass over, and fill the outbox of a shard that is down, so there is none.
- **Taken up again after the sender is lost.** An aggregation replica keeps, for each producer, each
  shard's venue mark and every venue command that some shard has reported and another has not, with the
  command as its log entry holds it (the replica reads each record's entry, ADR 055); it drops a command
  once every shard's mark is at or past it. Both are in its checkpoint (format 7) and in the read-back
  answer to the producer's gateway (read-back protocol 5), which is given as of each shard's fence, so
  everything of the old instance is in it (ADR 056 section 4). The gateway that starts or takes over sends
  each of its producer's outstanding commands, in id order and with its own id, to the shards whose marks
  are below it, before any new venue command. A command that no shard had logged when its sender was lost
  is not taken up: its answer said only that it was queued (as today). The list is bounded by what was
  sent while some shard was down.
- **Off a matching cluster** (Topologies A, B and C, and the role-driven channels) there is one matching
  shard and one path into it. The sender gives ids from a count of the process that starts at the venue
  clock's time in milliseconds (so a record can be matched to its command, and a restarted process that
  reads old records again does not take one of them for its own), and the engine checks no mark: a
  restarted process's commands must not be passed over. There is no take-up; `CLOSE_DAY`'s date rule
  (section 2) applies everywhere.

`BREACH_LEVEL` and `BREACH_RELEASE` are not venue commands: the first is a state that the deciding
replica resends until reported (ADR 060), the second goes to shard 0 alone.

### 2. `CLOSE_DAY(D)`: the date is in each shard's state

- **The command.** `CLOSE_DAY` replaces `EOD_CUT` (wire value 9; `EOD_CUT` goes, and so does the
  run's venue-wide `CANCEL_ALL_DAY`; the per-instrument `CANCEL_ALL_DAY` that the schedule sends when one
  instrument closes stays). `price` is the business date `D` as `yyyymmdd`; `quantity` is 1 for a
  **start** (below), 0 otherwise; `orderId` the venue command id.
- **Each shard keeps the last date it closed** (`closedDate`, `yyyymmdd`, 0 if it never closed one): in
  its snapshot on a cluster (snapshot version 9, with the venue marks), in the venue snapshot in Topologies
  B and C (format 5), and in memory in Topology A, where it lasts as long as the process (as the ledger
  does there today). The test-only `RESET` sets it to 0, so a system test that moves the venue clock back
  closes its dates again. Old snapshots are refused, never misread (the user's rule before 1.0.0); and the
  refusal of an old venue snapshot names the command and event logs of Topologies B and C too, which carry
  no format version (see "As built").
- **Applying `CLOSE_DAY(D)`** in log order, after the venue mark's check:
  - `D` ≤ `closedDate`: nothing changes. The shard writes `DAY_CLOSED` with outcome **already** and its
    `closedDate`, so a sender that sent it with a new id learns where the shard is; outcome **already, at a
    starting point** when `closedDate` was set by a start and no close has followed it (the shard keeps
    that one bit beside the date, in the same snapshots, with its starting point and its first close
    date).
  - `D` > `closedDate`: every instrument of the shard cancels its Day orders (time in force `DAY`), as
    `CANCEL_ALL_DAY` does today (good-till-date orders stay with the session layer's expiry; nothing reads
    `gtc-carry-over` today, T-0600); `closedDate` becomes `D`; the shard writes `DAY_CLOSED`
    with outcome **closed**, the previous `closedDate` and `D`. **So one command closes every date up to
    `D` that the shard had not closed**, in one record that names both ends (#523's third box).
  - **A start** on a shard whose `closedDate` is 0 sets `closedDate` to `D` and cancels nothing (outcome
    **started**): a venue on a new log that starts inside trading hours takes `D` as its starting point,
    as the ledger's "no record" rule does today. On a shard that has closed a date, a start is an
    ordinary close.
- **`DAY_CLOSED`** (event type 7, the wire value of the retired `EOD_CUT` event) is written once by every
  shard for every `CLOSE_DAY` it applies, with or without instruments: by the clustered service to its
  output with session 0, and by the engine to its event stream off a cluster (not again at a replay, as
  today). Fields: `fillPrice` the date of the command, `cumulativeQuantity` the shard's `closedDate`
  before it, `fillQuantity` its `closedDate` after it, `execType` the outcome (0 already, 1 closed,
  2 started, 3 already at a starting point; 3 counts as already for every reader and for the run, and
  section 3 says what it means at start-up), `fillId` the venue command id, `leavesQuantity` the command number, `receiptTimestampNs` the
  shard's starting point (0 if none) and `orderId` its first close date (0 if none), for section 3's first
  settled date.
- **Only `closed` ends a day, for every reader:** the daily volumes (section 4), the replica's report
  tails (`ReadBackState.dayEnd`), settlement (section 6) and the gateways' daily sequence reset (T-0237),
  which fires once for the record's `closedDate` after it (the range's end). A `started` record only marks
  where settlement starts (section 6), as the ledger's starting point ends no day today; an `already`
  record changes nothing anywhere. So a re-run, a start-up's probe or a start on a new log in the middle of
  a day resets no session and no volume.
- **An instrument that is being moved** (ADR 041's live move) gets no `CLOSE_DAY` in its shadow: the
  command is not tapped. When the source closes, it taps a per-instrument `CANCEL_ALL_DAY` of each
  instrument it is copying out, which is the close's effect on that instrument; an `already` taps
  nothing. (The business date moving with the instrument is step 8, T-0525.)
- **The date carries no clock.** Which date a command names is the sender's (the trading calendar and
  the triggers stay in the session process, ADR 040); the shard only orders the closes and refuses to go
  back.

### 3. The end-of-day run without a saved date

`EndOfDayRun` stays in the session process (gateway 1 on a cluster, ADR 057 section 5) with its four
triggers, its calendar and the move to `PRE_OPEN`. `EndOfDayLedger`, `end-of-day.last` and
`market.eod.state-dir` go (#523's sixth box). The run has two jobs that no longer depend on each other
*(user, 2026-12-06: "Settlement owns its catch-up", after Codex's third design pass)*: **closing a date in
every shard**, which the shards decide; and **settling every date that every shard has closed**, which
settlement decides from its own files. The run never infers from a close's replies which dates to settle.

- **What the run knows** of each shard, from its latest `DAY_CLOSED` record and only from those records
  (in memory, made from the log, not a second store): its `closedDate`, whether that date is only a
  starting point, and its **first settled date** (below). It is unknown for a shard until the shard's
  first record after the process starts (the start-up's run makes one). **`C`**, the latest date every
  shard has closed, is the lowest `closedDate` among the shards, when every shard is known and none is
  only at a starting point.
- **One run at a time for a date:** while a run for `D` is waiting (below), a trigger for `D` sends
  nothing, and an operator's run for `D` answers `WAITING` again without sending.

**Closing a date.**

- **`run(D)`** sends `CLOSE_DAY(D)` to every shard (through the venue command sender), then the RFQ cuts
  (below), then waits for every shard's `DAY_CLOSED` of that command, matched by id, for up to
  `market.eod.close-timeout` (30 s, the settlement cut's wait today). The close's outcome:
  - **every shard answered already** (0 or 3): nothing in any shard changes. **So end of day cannot run
    again for a date that every shard has reported** (#493's finding 3; #523's fourth box), whatever the
    process remembers: no Day order is cancelled, no volume and no session is reset. `ALREADY_COMPLETED`,
    unless the settlement catch-up (below) fails.
  - **some shard closed it:** `COMPLETED` once the settlement catch-up succeeds, after the move to
    `PRE_OPEN` (once, for the run).
  - **every shard answered started, or started and already at a starting point:** a starting point, as
    the ledger's today. `STARTED`; nothing to settle.
  - **a shard has not answered in time:** `WAITING`, naming the shards. The command stays in the sender's
    queues and the shard clients' outboxes; when the last shard reports, the end-of-day thread does the
    move and the settlement catch-up. An operator sees `WAITING` over REST (HTTP 202) and in the timed
    task.
- **The close is never held back by settlement.** A new date's close is always sent, so its Day orders are
  cancelled and its volumes reset whatever an earlier date's settlement does. (Today a failing date also
  stops the later dates' cancels, `catchUpTo`.)
- **Catching up** (start-up and the schedule's trigger) is `run(due)` for the latest trading day that has
  ended, sent as a **start** when it is start-up inside trading hours or with the administrative cut (the
  two cases where today's ledger "records a starting point"). A shard that missed several dates closes
  them in one record. Today each missed date had its own pair of commands; the trades of a venue that was
  down are the first missed date's in both, and the dates after it are empty in both (Rule EOD-1a,
  "Catching up"; section 6).
- **A sender lost mid-way** (#523's second box): on a cluster, the next gateway 1 (its spare, or itself
  restarted) first sends the outstanding `CLOSE_DAY` from its read-back, with its old id, to the shards
  that lack it (section 1); then its start-up runs `run(due)`, and the settlement catch-up settles what
  every shard has closed. No operator is needed.

**The RFQ cuts go out in date order.** Each date's RFQ marker is sent with that date's close, at once and
without waiting for a reply, so RFQ trades after the close are the next date's however long the shards'
replies take (as today). Before it, the run sends the RFQ cut of every trading date after the **latest marker
date in the RFQ source** (the highest date of any RFQ marker it holds; durable, and readable at start-up
before any shard has answered) and before `D`, oldest first; one that the RFQ engine does not take stops
the rest, and the new date's RFQ cut is not sent. A leftover older marker (a re-run's) never raises the
latest date. After a long outage the missing dates' cuts go out together, in date order: the first takes
the trades and the rest are empty, as section 6 has it. Where RFQ does not run, there are no RFQ cuts. So
the RFQ markers are always in date order, and a later date's marker never stands for an earlier date whose
own cut was refused (section 6's "at or after" lookup then spans only a real catch-up range). A refused
cut is retried by the next trigger or operator's run, as today; a late marker gives its date the RFQ
trades up to it, as a late retry does today.

**Settling every date that every shard has closed.**

- **The unsettled dates** are the trading dates up to **`C`** that have no settlement file in
  `market.eod.output-dir`, from the latest of the shards' **first settled dates**, oldest first (as built;
  the design said "after the latest file", which a file of a later date, an older log's or a test's, would
  have stopped). A shard's first settled date is the trading day after its
  starting point if it has one, or else the date of its first close (a venue's first close from 0 covers
  that date alone, section 2); each shard keeps its starting point and its first close date beside
  `closedDate` (in the same snapshots) and reports both in each `DAY_CLOSED`. **The files in `market.eod.output-dir` are settlement's
  record of what is settled:** moving a file out (housekeeping after downstream has taken it) makes its
  date, and every later one, be settled again at the next trigger; Feature 029 Rule EOD-11 and the settings
  catalog's entry for `market.eod.output-dir` say so (today removing a file is already how an operator asks
  for a date to be run again). Both ends are durable (the files, the shards' state), so the same dates are found on every path: a run, a trigger, an operator's
  run, a start-up after any failure or restart.
- **The settlement catch-up** settles the unsettled dates oldest first and stops at the first that fails
  (settlement throws or times out; a missing RFQ marker is a time-out), so the files never have a gap and
  settlement never runs out of date order (each date needs the previous date's committed cut). A date
  whose file exists writes nothing, so a date settled twice is harmless.
- **When it runs:** after every close's outcome but `WAITING` and `STARTED` (and when a waiting close
  completes); at start-up, after the start-up's run; and at every trigger (the administrative cut's
  check, the schedule's trigger) and operator's run while `S` < `C`. A failure answers `FAILED` and is
  retried by the next of these. Without settlement configured there is nothing to settle.
- **The move to `PRE_OPEN`** is done once in a run that closed a date, and at start-up whatever the close
  answered (the process cannot know whether the move was done before it stopped): marked as the
  schedule's (the engine does not move a halted or suspended instrument with it, T-0250), of instruments
  that are `CLOSED` outside their hours with break state `PRE_OPEN`. It does nothing that the start-up
  reconcile to the schedule (ADR 040, `reconcile-on-start`) does not already decide from the schedule.
- **The triggers' guard:** the administrative cut's check and the schedule's trigger send no close for a
  date that every shard has closed, and run the settlement catch-up only while `S` < `C`. The timed task's
  "behind" counts the trading days after `C` up to the latest ended (unknown: "not known yet"), and says
  how many closed dates are unsettled.
- **Followers** (the other gateways on a cluster): no `onCut`, no ledger, no run. Each gateway resets its
  daily volumes and its sessions' sequence numbers from the records (sections 2 and 4), as every copy is
  made from the log.

### 4. Daily volumes are reset at each shard's `DAY_CLOSED`, from the log

- **The aggregation replica** removes a shard's volume rows at that shard's `DAY_CLOSED` with outcome
  closed (`Totals.dayEnd`, as today at `EOD_CUT`). Each date's reset happens once, in log order,
  and the published totals carry it (ADR 058).
- **A gateway's own copy** (`DailyVolumeStore`) removes the rows of the shard's instruments at the same
  record; off a cluster, where one shard holds every instrument, every row. The read-back after a gateway
  start installs the replica's rows, which already have the reset.
- **Nothing else resets them:** `EndOfDayRun` no longer calls `resetAll`, and the follower's `onCut` and
  `TradingScheduler.runEndOfDayReset`'s reset go. The engine never held them (#523's fifth box).

### 5. Kill switches and venue-wide state changes on the same mechanism

On a cluster a gateway sends `KILL_SWITCH_*`, `KILL_SWITCH_RELEASE` and a venue-wide `STATE_TRANSITION`
through its venue command sender (section 1): with an id, applied once in each shard, taken up by its next
instance. What each one does in a shard does not change, nor does how gateways enforce a block (ADR 059
section 5). The answer to the operator stays "sent" (the command is queued for every shard);
`QUERY_BLOCKED` and the records show where it is. Kill switches remain not single-writer across gateways
(ADR 059 section 4: a block and a release through two gateways can be applied in opposite orders in two
shards, which fails safe). From the admin process they keep id 0 until #594 (section 1).

### 6. Settlement until T-0599

> **Replaced by T-0599 ([ADR 062](062-settlement-from-the-output.md)).** No cut is committed: each source's
> dates are found from its own day-end records, each shard is a source of its own (read from its recording on a
> cluster), and an RFQ marker ends the dates after the marker before it rather than "every date up to its own".
> `SettlementCuts` and the watermark and floor files are gone. The text below is what T-0523 built.

The settlement cut keeps its sources and watermarks until T-0599. It ends a date at the records that
close it: for each shard, the first `DAY_CLOSED` with outcome closed whose range (previous date exclusive,
date inclusive; from a previous date of 0, the date alone) covers it, or the shard's `started` record; it
waits for one per shard, as it waits for `EOD_CUT` records today (`SettlementCuts`). A range of several
dates gives the first its trades and the others nothing, as catching up does today: **a date whose
previous date's committed cut is at a record whose range also covers it has that same position as its
cut**, so the locator does not look past the committed position for a record that will never come, and
reads no trade twice (its events run from the cut to the same cut). A test settles both dates of one
record through the real watermark (`FileEodWatermark`) and checks the second file is empty.

**The RFQ source takes the same rule.** Its markers go out one for each run, with the close of the run's
date (section 3), so after a catch-up there is one marker, for the range's last date. An RFQ marker for date
`Y` ends every unsettled date up to `Y`: a date's lookup takes the first marker after the previous date's
committed cut whose date is **at or after** it (today: equal to it), and a date whose previous date's
committed cut is at a marker of the same date or a later one takes that same position (empty). Markers sent again (a
re-run, a start-up's probe, a refused cut's retry) change nothing: a later date wants a marker of its own
date or later, and an earlier one has its cut. A test settles a three-date range with RFQ trades through
the real `SettlementCuts` and `FileEodWatermark`: the first date has the trades up to the marker, the
other two are empty, and the trades after the marker are the next date's.

## Settings

| Key | Default | What |
|---|---|---|
| `market.eod.close-timeout` | `30s` | How long a run waits for every shard's `DAY_CLOSED` before it answers `WAITING` |
| `market.eod.state-dir` | — | **Retired**: setting it stops the venue at start-up, naming it (the date is in the shards) |

## What an operator sees

`POST /admin/end-of-day` answers `COMPLETED`, `ALREADY_COMPLETED`, `STARTED`, `WAITING` (HTTP 202, with
the shards that have not reported) or `FAILED`. The timed task `end-of-day/run/...` shows the same. Kill
switches and venue-wide state changes answer as today.

## Consequences

- **Formats:** cluster snapshot 9, venue snapshot 5,
  aggregation checkpoint 7, read-back protocol 5, event type 7 and command type 9 redefined. Every store
  from before is refused; an upgrade needs new cluster directories and checkpoints again.
- **Gone:** `EndOfDayLedger`, `end-of-day.last`, `market.eod.state-dir`, `EOD_CUT` (command and event), the
  run's venue-wide `CANCEL_ALL_DAY`, the follower's `onCut`, and every daily-volume reset outside the
  `DAY_CLOSED` records.
- **Documents that change as built:** Feature 029 (and Features 011 and 014 where they name the cut),
  `api-contracts.md` (the command, the event, the REST answers), `architecture.md`,
  `docs/tech-design/reference/settings.md`, ADR 040 (catch-up guarded by the ledger), ADR 041 (the
  snapshot, the output's records), ADRs 037, 045 and 049 (they name `EOD_CUT`), ADR 057 (section 5's
  follower) and ADR 059 (section 3: the kill switch records carry an id), and `RELEASES.md`.
- **A shard that is down holds up the date's local steps** (settlement, `PRE_OPEN`) until it is back,
  since settlement needs every shard's records. The other shards have closed, and their volumes are
  reset. T-0599 makes settlement read each shard's records on its own (built: ADR 062).

## Not covered (to file)

- An instrument that moves between shards carries its business date (R2): step 8 (T-0525). After a move,
  a gateway removes volume rows by the instrument's present shard, while the replica keeps them by the
  shard of each fill, so the two copies can differ for the moved instrument (a note on T-0525).
- A venue command that conflicts with another producer's (a kill switch and its release through two
  gateways) can be applied in opposite orders in two shards (ADR 059 section 4, unchanged). A taken-up
  venue-wide halt can land in a shard after an operator has resumed instruments one at a time there (the
  resumes are not venue commands); it fails safe (a note on #594).
- With `market.session.read-back.allow-incomplete`, a read-back can report a count below some shard's
  mark; that gateway's new venue commands are then passed over in that shard until its count passes the
  mark (an operator's override; a note on #594).
- The admin process's venue commands (id 0) are not taken up (#594).
- A venue command held in the sender's queue because its shard's outbox is full can be overtaken by a
  per-instrument admin command sent after it through the matching transport (a halt of every instrument,
  then one instrument resumed: the shard applies the resume first, and the instrument ends halted). It
  happens only while a shard cannot acknowledge, and fails safe (review of T-0523; a note on #594).

## Tests, by acceptance box

| Box | Test |
|---|---|
| 1. `CLOSE_DAY(D)` twice, or again after the sender restarts | Engine: a second `CLOSE_DAY(D)`, and one with a new id, cancel nothing and answer already. Cluster service: a resend with the same id writes nothing. System (cluster, two shards): end of day twice, and again after gateway 1 restarts, cancels Day orders once and leaves none from before the cut |
| 2. Sender lost after some shards applied | Unit: a sender's take-up from a read-back sends to the shard whose mark is below, before a new command. System (cluster, two shards): `CLOSE_DAY` reaches one shard only, gateway 1 is restarted, both shards end closed with no operator |
| 3. A shard down for a date | Engine: `closedDate` D−3, `CLOSE_DAY(D)` closes in one record (D−3, D). Settlement: the three dates of one record (and one RFQ marker) through the real `SettlementCuts` and watermark: the first has the trades, the others are empty |
| 4. No second run for a reported date | Run: every shard answers already → `ALREADY_COMPLETED`, nothing sent but the close and its RFQ cut; system: an operator's run for a closed date after a restart changes nothing and resets no session's sequence numbers. Settlement catch-up (unit, real watermark): Monday closed and its settlement failed, a restart on Tuesday whose close closes Tuesday settles Monday then Tuesday; three dates closed with no file yet, a restart settles all three from the shards' first settled date; a restart after a starting point, before the first close, settles nothing; Monday's RFQ cut refused, Tuesday's run sends Monday's before its own, and Monday never takes Tuesday's marker, also when the process restarts between the two |
| 5. Volumes reset once, in the aggregation cluster | Replica: `DAY_CLOSED` closed resets a shard's rows, already does not; gateway copy follows; no `resetAll` in the run |
| 6. Saved date gone | `MarketConfigValidatorTest`: `market.eod.state-dir` refused; `EndOfDayLedger` removed |
| 7. Kill switch and venue-wide state change, with a repeat | Cluster service: a kill switch and a `STATE_TRANSITION`(−1) sent again with the same id write nothing the second time; with a new id the effect is unchanged |
| 8. Documents | Those listed under "Consequences", and this ADR's "As built" |

## The choices

- **The id in `orderId`, and venue marks in the shard,** rather than a field in `MatchingCommand`: the
  command stays small (CLAUDE.md), and the marks make any repeat harmless, not only those of commands that
  are states.
- **One lock around taking an id and queueing, a queue per shard, and offers that do not wait,** so that
  marks never pass over an unapplied command and a shard that cannot take a command holds up no other.
- **Gateways give ids; the admin process keeps id 0 until #594,** because only a gateway has a read-back
  to continue its count from.
- **No resend timer:** the outbox already sends until the leader has the request, within an instance; the
  take-up covers a lost instance.
- **The sender stays in the gateway** (gateway 1 for end of day): the calendar, the triggers, the RFQ cut
  and settlement are there today; the deciding replica's lease is for breach levels. A lost gateway 1 is
  replaced by its spare, which takes up from the read-back.
- **One record per close naming both ends**, rather than one record per missed date: the shard does not
  know the calendar, and the sender has the dates.
- **`already` writes a record** when its id is new, so that a sender started afresh learns each shard's
  date without a read-back field of its own; and only `closed` ends a day for any reader.
- **The run's knowledge of each shard's date is learned from the records,** in memory, so the triggers
  and the timed task keep their guards without a saved date.
- **Settlement owns its catch-up** *(user)*: the dates to settle come from settlement's files and the
  shards' state, both durable, never from which shards a close's replies say closed; so every failure and
  restart path finds the same dates.

## Rejected

- **Keeping the ledger as a cache** beside the shards' dates: a second store that can disagree with the
  log (the user's rule on #513: state only from the log).
- **The deciding replica as end-of-day sender:** it has no calendar, no RFQ path and no settlement, and a
  second lease would be needed for one command a day.
- **A venue command that waits for every shard before the next is sent:** a shard that is down would
  stop kill switches in every other shard.
- **Ids for the admin process from the epoch the shard gives it:** the epochs differ between shards, so
  one id could not name the command in all of them.

## As built (T-0523)

- **The engine** (`market-matching`): `DayState` holds the closed date, whether it is a starting point,
  the starting point and the first close date, in the venue snapshot (version 5) and so in the cluster's
  (version 9, which adds the venue marks after the producer marks). `MatchingInstruments` applies a
  `CLOSE_DAY` and writes one `DAY_CLOSED`: off a cluster through the first instrument's route, on a
  cluster through the service's sink, so a shard with no instrument answers too. On a close the command
  itself reaches each active instrument, which takes it as its Day-order cancel. `RESET` clears the day state.
- **The service** (`market-cluster`): `VenueMarks` (one `long` per producer, allocated once) passes over a
  venue command at or below its producer's mark before the engine sees it, writing nothing. A venue-wide
  `STATE_TRANSITION` is echoed as `STATE_ACK`; a `KILL_SWITCH_ACK` carries the venue id in `fillId`. A
  close is tapped to a moving instrument's shadow only when the shard closed: the tapped `CLOSE_DAY` is the
  shadow's Day-order cancel (the design said a per-instrument `CANCEL_ALL_DAY`; the effect is the same).
  `ClusterSessionTransport.offer` sends without waiting (`OFFERED`, `FULL`, `REFUSED`).
- **The replica** (`market-aggregation`): `VenueCommands` keeps each producer's marks in each shard, the
  outstanding commands rebuilt from their records (a kill switch's scope and target, a close's date, a
  state change's state, sub-phase and marker), and each shard's day state (`ShardDay`), in the checkpoint
  (format 7) and the read-back answer (protocol 5: the producer's highest venue count, its outstanding
  commands, every shard's day). A close is rebuilt as a start if any shard reported `STARTED` for its id; a
  start that no shard reported as one is rebuilt as an ordinary close (it would close, not start, a shard
  that had never closed a date: noted on #594). Only a `closed` record ends a day for the volumes and the
  report tails.
- **The gateway** (`market-session`, `market-app`): the poller routes `DAY_CLOSED` with its shard to the
  settlement capture, to the daily sequence reset (`closed` only, once for the last date closed) and to the
  `ShardDays` view, and passes over `STATE_ACK`. `VenueCommandSender` takes the id and queues the command
  under one lock, tells the run the id before the command can reach a shard (so the answers are expected
  first), and offers each queue again every millisecond while it is not empty. The read-back installer
  seeds `ShardDays` and calls the sender's take-up before the acceptor opens. `SequencerAdminCommandHandler`
  sends kill switches, their release and a venue-wide state change through the sender when the process is a
  gateway on a cluster; the admin process sends id 0 (#594). Every matching cluster gets the cluster sender,
  one shard too (its shard checks the venue marks). **A sender on a cluster sends nothing until the take-up
  has run** (the gateway has read its state back): a spare that waits for the binding would otherwise open
  the producer's epoch with its first request and fence the gateway, and its count, below the producer's
  mark, would be passed over. Until then the run answers `FAILED` and its triggers do nothing (review of
  T-0523).
- **The run** (`EndOfDayRun`): as section 3, with these choices made in the build:
  - the triggers' guard is "every shard is at or past the date", a starting point included, so a starting
    point is not closed again every minute;
  - the administrative cut's poll, when it comes before the start-up's close has been answered, acts as
    the start-up (a venue on a new log takes the last cut as its starting point);
  - at start-up, when every shard is already known to be at or past `due` (the schedule's trigger closed it
    as the venue came up), no close is sent and the last result stays; the move and the settlement still run;
  - `WAITING` is answered to the admin command as `ACCEPTED` (HTTP 202).
  - the closes a run waits on are kept by venue id with their dates, so a later date's waiting close does
    not replace an earlier one's, and each completes its own run (Codex's branch review);
  - the triggers send the missing RFQ cuts again before they settle a date every shard has closed;
  - the venue command sender keeps one scheduled retry at a time.
- **After Codex's second branch pass:**
  - the id is `[0:1][producer:12][count:51]`, so that it is positive for every producer (with 52 count bits a
    producer of 2048 or more set the sign bit, and its commands read as having no id);
  - each `DAY_CLOSED` carries in its side whether the command was a start, so a replica rebuilds a start
    as a start even when every shard that reported it had closed a date;
  - `SettlementCuts` keeps every cut it reads, per shard, until it ends only earlier dates (a shard's cut of
    a later date read while an earlier date waits for another shard is kept for that later date), and a
    retried lookup keeps nothing twice;
  - with no RFQ marker in the source yet, the RFQ cuts start at the shards' first settled date, so a refused
    first cut goes before a later date's;
  - the settlement catch-up has no 400-day bound: it starts at the shards' first settled date.
- **After Codex's third branch pass** *(user: "Fix 2-4, file 1, stand-in only")*:
  - a date whose records an in-memory source let go of after its cut counts as settled
    (`EodProcessor.isSettled`): a file moved out is settled again only where the records are still held,
    never written again empty;
  - a refused RFQ cut leaves the run `FAILED` (the close stands) until a trigger sends it again, settlement
    configured or not;
  - the RFQ cuts have no 400-day jump: every owed date's cut goes, oldest first;
  - **not changed (noted on T-0599):** a gateway taken over loses its in-memory settlement records (as on
    `master`), so a date closed but not settled before the takeover waits; settlement from the output removes
    the case.
  - on a matching cluster the start-up runs once the gateway has read its state back (it holds its epochs
    in every shard then), on the end-of-day thread, not at the process's start: a spare that waits for the
    binding sends nothing (found by `GatewayReadBackSystemTest`'s takeover, whose spare otherwise waited the
    close's timeout on its main thread).
- **Settlement until T-0599:** `SettlementRecordReader.covers` and `SettlementCuts` implement section 6, **by
  shard** (Codex's branch review): each `DAY_CLOSED` names its shard in its instrument field, `SettlementCuts`
  keeps each shard's first record that ends the date being looked up, and a date ends at the last of them,
  never before the previous date's cut. So shards whose closes cover different ranges (one closed Monday
  and Tuesday apart, another both in one record) each count for each date. The in-memory capture lets go of
  what a settled date read, so the ranges are kept in the locator; a new locator reads the record at the
  previous date's cut back while the records hold it. For the same reason the in-memory RFQ capture
  keeps the highest marker date it has seen apart from its records (the RFQ cuts' order needs it).
- **Volumes:** `DailyVolumeStore.resetInstruments` at each shard's close, by the instruments' route on a
  cluster, every row off one. `EndOfDayRun` and `TradingScheduler.runEndOfDayReset` reset nothing; the
  scheduler's `DailyVolumeStore` parameter is kept and not used.
- **Old logs of Topologies B and C are not refused by their entries:** the matching command and event logs
  hold SBE blocks with no message header, so no version can be read from them. Section 2's raised schema
  version is not built; the refusal of a venue snapshot of version 4 says to move the command and event logs
  too, and step 9 (T-0526) retires them (noted there).
- **Settings:** `market.eod.close-timeout` (30 s) is in `EodProperties`; `market.eod.state-dir` stops the
  venue at start-up.

### The tests, by acceptance box

| Box | Tests |
|---|---|
| 1. A close twice, and after the sender restarts | `CloseDayTest` (engine), `VenueCommandServiceTest` (service), `VenueCommandClusterTest.aCloseSentTwiceAndAgainByTheNextInstanceCancelsOnce` (two three-member shards in one process), `EndOfDayRunTest` |
| 2. The sender lost after some shards applied | `VenueCommandClusterTest.aCloseThatReachedOneShardReachesTheOtherAtTheTakeUp`, `VenueCommandSenderTest.theTakeUpSendsTheOutstandingCommandsFirst`, `VenueCommandsTest` (replica) |
| 3. A shard down for dates | `CloseDayTest.aShardBehindBySeveralDatesClosesThemAllInOneRecord`, `EndOfDayRunTest.aShardThatMissedDatesClosesThemInOneRecord`, `EodCutSettlementTest.oneCloseOfThreeDatesGivesTheFirstTheTradesAndTheOthersNothing` |
| 4. No second run for a reported date | `EndOfDayRunTest` (already, retries, restarts), `PersistenceRestartSystemTest`, `ArtioOutboundEventPollerOfflineTest` (no session reset by an already or a start) |
| 5. Volumes reset once, from the records | `VenueCommandsTest` (replica), `EodResetSystemTest`, `TopologyCEodResetSystemTest` |
| 6. The saved date gone | `MarketConfigValidatorTest`, `EndOfDayLedger` removed |
| 7. Kill switch and venue-wide state change, with a repeat | `VenueCommandServiceTest`, `VenueCommandClusterTest.aKillSwitchAndAStateChangeSentAgainChangeNothing` |

**Not tested as the design's table said:** boxes 1 and 2 are tested on two real shard clusters in one
process (`market-cluster`), not by an orchestrated system test with a gateway restarted: the orchestrated
tests run one shard, and no admin path reaches an orchestrated gateway (#594).

