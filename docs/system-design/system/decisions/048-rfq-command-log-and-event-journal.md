# ADR 048 — RFQ through a command log and an event journal of its own: numbered commands, journaled events, ExecIDs and one trade id derived from them, durable RFQ ids, and an RFQ open at a restart ended by setting

> **Changed by [ADR 067](067-rfq-consumers-read-the-output.md)** (T-0617, ADR 054 step 7b-2; built 2026-12-09): no Chronicle command log or event journal of RFQ remains in any deployment (sections 1, 2 and 6): `ChronicleRfqCommandLog`, `ChronicleRfqEventJournal` and the gateway's copy are gone, and a gateway's RFQ directory holding `commands` or `events` refuses the start. On a cluster every RFQ consumer reads RFQ's recorded output; Topology A keeps its in-memory journal.

> **Changed by [ADR 066](066-rfq-on-a-cluster.md)** (T-0614, ADR 054 step 7b; built 2026-12-08): in Topologies B and C and every orchestrated deployment RFQ's command log is RFQ's cluster log (the Chronicle command log is gone); the event journal is each gateway's copy of RFQ's output, its records stamped with their record number and log incarnation; ExecIDs and trade ids come from the output record's identity (section 3); `market.rfq.restart.open-rfqs` says what a gateway's restart does to its sessions (section 5). Topology A is as this ADR and ADR 065 say. The event journal's readers move to RFQ's output in T-0617.

> **Changed by [ADR 065](065-rfq-engine-replayable.md) (T-0310, ADR 054 step 7a; built 2026-12-07).** Section 4 is replaced: an RFQ participant is its CompID, numbered by the engine in log order (not `ParticipantIdAllocator`'s id), the engine gives the RFQ, quote and response ids from counters a replay rebuilds, and the clients' own ids travel in the command-log entries and are journaled as `RFQ_CONTEXT` records; the RFQ context log is gone. Section 5: every start replays the command log against the journal (a difference refuses the start), then logs the start command, which under `END` ends what was open and under `REBUILD` (built) keeps it; the journal scan of `END` and the lone-leg repair go. Section 7: the RFQ schema is version 19, a command-log entry starts with `0xFF` and the version too, and the log and journal of any other version are refused, not read. Section 8 is done. Sections 1 to 3 and 6 stand.

**Status:** Accepted (2026-11-03, T-0306, RQ-6 of the RFQ roadmap). Decisions 5 and 6 were taken by
the user; the rest were made in T-0306 (#306). Extends ADR 010 (sequencing) and ADR 045 (the event
journal) to RFQ. RFQ under HA (the standby, timers across a failover) stays RQ-10 (#310).

## Context

Matching numbers each command, logs it before applying it, and writes its events to a journal the
session layer reads from its own position (ADR 010, ADR 045); a fill's ExecID derives from its
journal position and its trade id from its command's number, so both are the same in every run.
RFQ has none of this (the 2026-10-29 code audit, and the T-0306 code map):

- **No log, no journal.** `RfqCommand` reaches the engine and `RfqEvent` the session layer as Java
  objects on in-process queues, in every topology. The SBE schema has templates for both (5 and
  6), but nothing encodes them. A full outbound queue drops the event.
- **Ids restart.** The RFQ id and quote id counters (`RfqIds`, session layer) start again at 0 on
  every start, so the ExecIDs built from them (`R<n>-E1`, `R<n>-E2`), the refusals' `R<n>-X<k>`
  and the dealer notices' `R<n>-N<k>` repeat across restarts. There is no trade id.
- **State is in memory.** A restart loses every open RFQ without telling anyone (api-contracts
  "RFQ over FIX 4.4", 10).
- **Identities last one run.** The engine knows a participant by its session id (numbered from 1
  in each run) or, for a dealer, its dealer id (assigned at first logon when no list names it);
  its participant id (T-0363) is numbered in memory by first sight and set on disconnects only.
- **The schema would truncate.** `RfqCommand.sessionId` is `uint16`, but a dealer's commands carry
  its dealer id (from `0x10000000`) there; `RfqEvent.side` is `uint8`, but a refusal carries −1.
- **The engine is not replayable.** It reads the wall clock while handling commands (quote validity,
  window, selection and negotiation deadlines), its timers fire from a wall-clock thread, it reads
  live configuration (dealer lists, presentation, window strategy) when an RFQ opens, and it keys
  its state by run-local ids. Replaying its commands would not give the same state.
- **A restart disconnects everyone.** In Topologies A, B and C the RFQ engine runs in the session
  process. A restart ends every FIX session, and a requester's disconnect already ends its open
  RFQs (Feature 011 Rule DC-1).

## Decision

### 1. An RFQ command log, numbered by the engine

The RFQ engine numbers each command it takes, gap-free from 1 (with persistence: continuing from
the log's last number at start-up), stamps it with the venue clock, and appends it to the **RFQ
command log** before applying it, as `MatchingShard` does for matching. Every input the engine acts
on goes through it: the clients' messages, the timers' expiries, sessions up and down, instruments
opened and closed, and the start-up's restart (5).

- With persistence (`market.persistence.enabled`, Topology B/C): a Chronicle queue of its own,
  `<event-log-path>-rfq/commands`, rolled daily, each entry the SBE `RfqCommand` body with its
  number and time. A separate queue, not matching's: matching's replayer and the event feed's
  projections decode every frame of matching's log as a `MatchingCommand`.
- Without (Topology A): numbered in memory, not logged (nothing of RFQ survives a restart there, as
  for matching).
- The log records every input with its time. It is not yet enough to rebuild from (8). In this ADR
  nothing reads it back but the start-up's last number.
- *Rejected:* a standalone RFQ sequencer process (Feature 011 Rule RH-01 as written). Matching
  doesn't run one either (its `SequencerProcessor` has no caller); the engine that applies the
  commands numbers them, and a second process would add a hop with nothing to fence yet (RQ-10).

### 2. An RFQ event journal, read by the session layer from its own position

The engine writes every event to the **RFQ event journal** and never waits for the session layer;
the RFQ response poller reads it from its own position, as matching's poller reads matching's
(ADR 045 sections 1 to 4).

- With persistence: a Chronicle queue, `<event-log-path>-rfq/events`, rolled daily, SBE `RfqEvent`
  bodies. The poller keeps its **reported** position in `<event-log-path>-rfq/session-position`,
  advanced after it has handled each event (sent it, or found it has no one to go to), and never
  past the oldest ExecutionReport still waiting for a session (below), so a fill pending when the
  process stops is sent at the next start.
- Without: an in-memory ring with the poller's position; the writer waits only when the poller is
  a whole ring behind (ADR 045's Topology A journal).
- No event is dropped for want of room: the outbound queue that dropped on full is gone. What the
  poller does with an event whose participant has no session is unchanged in a running venue (an
  ExecutionReport waits for the participant's session held offline, up to 5 s; no other notice is
  kept for a participant who is away, api-contracts 10).
- **Every event names its target's participant** (`RfqEvent.participantId`), so that it can be
  routed after the session it was made for is gone (4).
- *(T-0182, ADR 052 §3: the poller is created only after `OrderContextRecovery`, so nothing is sent
  before its check of moved participants. Its catch-up still comes before the order fills' last-trade
  updates are applied, and before the outbound poller reads.)*
- **At start-up** (with persistence) the poller reads from **reported** to the journal's end
  before logons are taken, the restart's own events (5) included, and sends **every** event of
  that stretch to its participant's session held offline (or its live session), by participant id:
  fills, refusals, the outcomes of RFQs that ended in the stretch (expired, done away, passed) and
  the restart's notices. Three kinds are not sent: the engine's journal-only records (5), the
  withdrawals-done signal (no FIX message), and answers to an earlier run's QuoteStatusRequests
  (their QuoteStatusReqID is not kept; the client asks again). The participant receives them by its resend at logon, PossDup Y, before
  anything new. They are the venue's reports of what happened while it was away, under durable
  ids, so the confusion the away rule guards against (#298: a notice taken for a new RFQ's, the ids
  having restarted) cannot arise.
- A standby's engine (RQ-10) still writes nothing: the lease check stays before every write.

### 3. ExecIDs and the trade id derive from the log and the journal

- **ExecID** (17) of every RFQ ExecutionReport the engine causes, fills and refused acceptances
  alike: the decimal of `(1L << 62) | (0x3FFFL << 48) | position`, the RFQ journal's own stream in
  matching's derived-ExecID space (ADR 045: `(1L << 62) | ((shard + 1) << 48) | position`).
  `0x3FFF` is a stream number no matching shard reaches, reserved for RFQ. The RFQ queues roll
  daily, as matching's event log does, so a position stays below 2^48. Topology A uses the
  in-memory journal's position: unique within the run, as its order ExecIDs are. A refusal the
  session layer makes itself, before the engine (a duplicate QuoteRespID), keeps the session's
  counter ExecID, as an order refusal does.
- **Trade id**, on both ExecutionReports of a trade as SecondaryExecID (527), and on RQ-7's
  TradeCaptureReport as TradeReportID (571). FIX 4.4's ExecutionReport has no TradeReportID, and RFQ
  speaks standard FIX 4.4 (ADR 047); SecondaryExecID is its field for an execution id another
  system assigns, here the id both legs share. The id: `(15L << 59) | (rfqSeqNo << 20) | n`, the fill-id form (`FillIdAllocator`)
  with shard 15 reserved for RFQ, `rfqSeqNo` the number of the RFQ command that executed and `n`
  counting from 1 the trades that command made, across RFQs (one command can execute several:
  AUTO_BEST after a disconnect or a close). Matching's shards are 0 to 14:
  `FillIdAllocator.MAX_SHARD` becomes 14, so a matching cluster
  started for shard 15 fails at start (as one for shard 16 did).
- **The venue's QuoteRespID** (693) on a dealer notice: `R<n>-N<position>`, the notice's journal
  position (was a counter that restarted).
- **OrderID** (37) stays `R<n>-1` (requester) and `R<n>-2` (dealer): with the RFQ id durable (4) it
  no longer repeats.
- The trade id travels on `RfqEvent` (a new field), so the session layer does not compute it.

### 4. Durable ids: the participant id, and the session layer's RFQ context log

*(T-0310, ADR 065 section 4: replaced. The participant is its CompID, numbered by the engine; the
context log is gone, the clients' ids carried in the command log and journaled as context records.)*

**The participant id** is the identity across runs. With persistence it is the venue's
`ParticipantIdAllocator`'s (ADR 023), the same for a CompID in every run, with a lookup back to
the CompID; without, `RfqIds` numbers CompIDs in memory as now. Every `RfqCommand` carries its
sender's (the requester's or the dealer's; a session's logon too, so the engine knows each
dealer's), and the engine keeps it for each requester and dealer it may address, stamping it on
every event (2).

**The RFQ context log** keeps what the session layer must echo to clients: each RFQ (its id, the
requester's CompID and QuoteReqID, instrument and side), each quote (its id, the dealer's CompID and
its own QuoteID, the RFQ), and each acceptance (its reference, the requester's QuoteRespID, the
RFQ). The library thread appends each record before it sends the command it belongs to; it is the
only writer. With persistence it is a Chronicle queue, `<event-log-path>-rfq/context`; without, there
is none.

- At start-up it is replayed from its start, before logons are taken; the store keeps the last
  `RfqIds.REMEMBERED_RFQS` RFQs (ADR 044). The RFQ id, quote id and acceptance-reference counters
  continue from the highest logged, so no id is used twice. Reports about earlier RFQs carry the
  clients' own ids (a fill's ClOrdID is its acceptance's QuoteRespID). A dealer's QuoteIDs stay its
  own across the restart (T-0353), being keyed by its CompID.
- **Nothing replayed is keyed by a session id.** Session ids are numbered again in every run. The
  requester's QuoteReqID and QuoteRespID uniqueness is per session, as now, so a new logon starts
  afresh; a restored RFQ has no requester session, and the poller knows its requester by
  participant id.
- Every id a client sees was logged first: the context before the command, the command before the
  engine acts, the event before it is sent. An entry whose command never reached the engine (the
  inbound queue was full, the process stopped) opened nothing the engine knows of; nothing is told
  of it at the restart.

### 5. An RFQ open at a restart is ended, by setting: `END` built, `REBUILD` refused until #310

`market.rfq.restart.open-rfqs` (user, 2026-11-03): what a restart does with an RFQ that was open.

**`END`** (default).

- **What was open is read from the RFQ event journal**, which only the engine writes, in the order
  of its decisions. An RFQ opened when the engine accepted it (the requester's acknowledgement,
  with the requester's participant id), was quoted for by the dealers it invited (each invitation,
  with the dealer's), and is closed by its end or its trade, whether or not the poller had sent
  them. The engine's start-up reads the journal from its start and keeps the open
  RFQs, their instrument, requester and invited dealers. It also re-reads, from records the engine
  journals for itself (never sent), what disconnects and earlier restarts ended (T-0363), so a
  QuoteStatusRequest after the restart still reports "Requester disconnected", "Quote withdrawn: the
  dealer disconnected" and "Venue restarted" while the venue remembers the RFQ.
- **The restart is one logged command**, applied before the engine takes any other: each RFQ still
  open ends, Text "Venue restarted", with events to:
  - the **requester**: QuoteStatusReport, QuoteStatus 6 (Removed from Market), its own QuoteReqID,
    QuoteID the RFQ's id, as for an RFQ the venue ends;
  - **each invited dealer**: QuoteStatusReport about the RFQ (QuoteID and QuoteReqID the RFQ's id,
    QuoteStatus 6, T-0351). The journal does not keep which quotes were still live or which dealers
    had passed, so every invited dealer is told the RFQ ended, rather than a QuoteResponse naming a
    quote (api-contracts 7's "Ended by the venue" row). A dealer that had passed hears of the end
    once more; a dealer with a live quote learns that it ended with the RFQ.
- They reach the participants as every event of the start-up's stretch does (2): through their
  sessions held offline, by resend at logon. A participant that logs on with a sequence reset (no
  resend) learns of them from its QuoteStatusRequest: the requester's RFQ is reported 297=6 "Venue
  restarted", a dealer's invitation 297=6.
- **Logons wait** until the engine has applied the restart command and the poller has then read
  the journal to its end, the restart's events included.
- A trade done before the restart stands; its ExecutionReports are in the participants' sessions,
  or sent at start-up from the journal. An acceptance the engine never answered (its command lost
  with the process) gets no ExecutionReport: the RFQ's end answers it.

**`REBUILD`**: the open RFQs restored from the RFQ command log, their timers re-armed. Listed in the
settings catalog, refused at start-up ("not built: RQ-10, #310") until #310 builds it.
*(T-0310, ADR 065 section 5: built. The open RFQs go on after the start's replay, their requesters and
dealers known by participant number, no disconnect rule applied, their timers re-armed.)*

Without persistence (Topology A) nothing survives a restart; the setting has no effect, and
`REBUILD` is refused there too.

### 6. Topologies

Topology A: in-memory numbering and journal, no context log (1, 2, 4). Topologies B and C: the
Chronicle queues next to the event log (user, 2026-11-03). The orchestrated cluster deploys no RFQ
(ADR 041 left it out): RFQ there is RQ-10 (#310), which chooses between a cluster service of its
own and the matching cluster's log.

### 7. The SBE messages are laid out again, schema version 9

No RFQ message had ever been encoded or stored, so templates 5 and 6 are laid out afresh rather
than extended: `RfqCommand` gains the log number, the venue time and a 32-bit session id (the
dealer's id fits); `RfqEvent` gains the target's participant id and the trade id, and its side
becomes `int8`. Hand-written codecs in `market-transport` (`RfqCommandCodec`, `RfqEventCodec`)
round-trip every field. Bodies stay headerless; every process is upgraded together (the schema's
rule). From version 9 the RFQ log and journal are stored data: later changes extend the messages
(new fields at the end, `sinceVersion`), as for matching's.

### 8. What a rebuild still needs (#310)

*(T-0310, ADR 065: built, each item below.)*

`REBUILD`, and the standby #310 builds, need a deterministic replay of the log of 1, which needs
more than this ADR logs: the engine's decisions reading the logged time rather than the clock;
timers re-armed, not fired again, on replay, with their deadlines logged when set (Rule RH-06);
the configuration an RFQ opened under (its dealers, presentation, window) logged with it; state
keyed by participant id. #310 adds them, as new fields and command types, and gets the `REBUILD`
value of 5 as an acceptance box.

## Consequences

- RFQ ExecutionReports are stable across restarts: a resend gives the original ExecID, a report
  the last run journaled but did not send is sent with its own, and no new report reuses one.
- Both legs of an RFQ trade carry one trade id (SecondaryExecID), ready for drop copy and trade
  reporting (RQ-7).
- A restart tells every participant of an open RFQ that it ended, and delivers what the last run
  decided but had not sent, instead of nothing.
- Three more Chronicle queues and a position file per venue, never truncated (as matching's are
  not, ADR 044's "still growing"). The start-up reads the RFQ event journal from its
  start (small fixed-size records) and the context log from its start (the store keeping the remembered RFQs).
- Matching's shards are capped at 15 (0 to 14), one fewer than before.
- A dealer that had passed on an RFQ open at the restart is told of its end again.

## Rejected

- **Rebuild only** (no setting): the engine work of #310 pulled into #306, for clients that would
  in any case reconnect to find their RFQ in progress. Kept as `REBUILD`, refused until #310.
- **The open RFQs from the session layer's records**: the session layer learns of an RFQ's end
  only when the poller reads it, after the engine decided, so a crash between the two would end
  "Venue restarted" an RFQ that had traded. The engine's journal is the record of its decisions.
- **RFQ commands in matching's command log** with a frame type: matching's replayer, the event
  feed and every reader would have to skip RFQ frames, and RFQ's numbering would follow matching's.
- **ExecIDs from the RFQ id** (`R<n>-E1` with a durable `n`): stable, but not derived from the
  journal, so a refused acceptance or a second trade on one RFQ (lists, partial sizes) has no
  natural id; the journal position gives every report its own.
- **Dropping the start-up stretch's notices** but its ExecutionReports: the outcome of an RFQ that
  ended in the stretch would reach no one, and a QuoteStatusRequest could not report it.
