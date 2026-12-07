# ADR 045 — Matching's events reach the session layer through the event journal: matching writes and never waits, the session layer reads from its own position, and a slow client is disconnected alone and recovers by resend

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the outbound event journal, which the recorded output replaces (steps 1 and 9, T-0511 and T-0526). Until that merges, this ADR describes the venue as it is.

**Status:** Accepted (2026-10-23). Decided in T-0278 (#278), which builds it; found in T-0273
(#273). It supersedes `architecture.md` §4.1's per-session outbound queue policy ("terminate +
count", never built) and its §4.4 ownership protocol for matching events, extends ADR 013 (the
event log relay serves live delivery as well as catch-up) and replaces the catch-up of §3.12.
It applies to Topologies A, B and C and to `ROLE_DRIVEN` deployments; the cluster topology
(ADR 041, 043) already works this way and takes only §5 and §6.

## Context

Matching hands each event to the session layer by reference through an in-memory queue:
`InstrumentProcessor.routeEvent` copies the event into a 64-entry ring and offers it to an
`InProcessTransport` whose event queue holds `market.transport.inbound-queue-capacity` entries
(128 in the `restart-test` profile, 4,096 by default). One queue and one poller thread
(`ArtioOutboundEventPoller`) serve every session.

#273 found what that does under a burst: `routeEvent` ignored a refused offer, so an event that
did not fit was dropped and its order never answered, and the ring was reused while its entries
were still queued, so some orders were reported twice and others not at all. The interim fix on
#273's branch (the transport copies events into slots of its own, and matching waits for room)
is lossless, but makes matching wait for the session layer.

`architecture.md` §4.1 documents a third policy: terminate the session whose queue is full. It
was never built, and it does not fit a queue shared by all sessions: a full queue says the session
layer as a whole is behind, not which client is.

Real venues do none of these. Matching writes each result to a sequenced, persisted journal and
carries on. Each order-entry gateway reads the journal at its own pace, from its own position. A
gateway that falls behind is behind; nothing is lost and matching does not notice. A client that
cannot take its reports is handled at its gateway, alone: its reports are buffered, and past a
limit it is disconnected and recovers them by resend when it logs on again.

What the venue already has (T-0278's survey of the code):

- **The event log** (`EventLogWriter`, Chronicle Queue, daily roll) already receives every event
  `routeEvent` handles, synchronously on the matching thread, before routing (rule P-04), plus a
  few the session never sees (price references, kill-switch acknowledgements, the recovery
  fence). It exists only where persistence is on: required in Topologies B and C, forbidden in A,
  chosen per role in `ROLE_DRIVEN`. Events carry no sequence number of their own (`eventSeqNo` is
  0 except on `EOD_CUT`, since T-0523 `DAY_CLOSED`, ADR 061); the Chronicle index is the only position.
- **Its readers**: settlement (`SettlementEventLog`), the event feed (ADR 037), and the session
  layer's start-up catch-up (`EventLogCatchUpReader`), which re-applies fills to the order
  contexts and sends nothing. The catch-up's watermark (`SessionEventLogWatermark`) is written
  only when a catch-up ends. The relay (`EventLogRelayServer`, ADR 013) is started in B and C but
  its client (`EventLogRelayTransport`) is not wired anywhere.
- **Sending to clients**: every application message the session layer sends (execution reports,
  cancel rejects, mass-cancel reports, business rejects, RFQ responses) is logged and dropped
  when Artio refuses it (a negative position). Only the drop copy retries.
- **Artio** buffers each connection's outbound bytes in its engine, up to
  `senderMaxBytesInBuffer`, and disconnects a connection that stays slow for
  `slowConsumerTimeoutInMs`. It numbers a message, and records it in the engine's archive, when
  the engine accepts it from the library; the client's resend request is served from there
  (ADR 043, T-0237).
- **The cluster topology** (ADR 041, 043): each shard's output is a numbered stream with replay,
  read by the session layer through `ClusterSessionTransport`. It is already a journal.
  *(T-0513, ADR 056: a gateway on a cluster now reads that stream from its own fence record on, and
  what a session lacks from before it comes from an aggregation replica at the session's Logon.
  ADR 043's session journal, which is another thing than this ADR's event journal, is removed.)*

## Decision

### 1. The event journal

Matching's events go to one **event journal** per shard: an ordered record each reader reads from
a position of its own. Positions only increase. It has three forms, behind one interface
(`EventJournal` to write, `EventJournalReader` to read, in `market-api`):

| Where | The journal | Readers' positions |
|---|---|---|
| Persistence on (Topologies B and C, `ROLE_DRIVEN` matching with persistence) | The Chronicle event log, as written today | The Chronicle index |
| Persistence off (Topology A, and any process without an event log) | An **in-memory journal**: a ring of pre-allocated event slots, `market.transport.event-journal-capacity` (default 65,536, a power of two) | The number of events written |
| The cluster topology | The shard's output stream (ADR 041) | The stream's event number (unchanged) |

The in-memory journal keeps a position for each registered reader. Its writer waits (parks) when
the slowest reader is a whole ring behind: the one case where matching waits for a reader, as in
LMAX's Disruptor. It is counted (`matching.journal.writer.waits`) and logged at WARN the first
time and then every 1,024 waits. With a 65,536-event ring it is reached only by a session layer
that has stopped.

### 2. Matching only writes

`routeEvent` appends the event to the journal and no longer hands it to the session layer. Every
event the session layer reads is in the journal: executions, refusals, busts and corrections,
phase changes, `EOD_CUT` (since T-0523 `DAY_CLOSED`, ADR 061). The rules on what is written are unchanged: nothing while the lease is
not held (a standby) or during recovery replay, except (T-0404) the events of a command logged
before a stop that it did not get to write. Each record says which command wrote it and its
index within the command; recovery reads the log back to the last command with events and how many
it wrote, replays the commands before it silently, and then writes the rest of that command's
events and every later command's, before the recovery fence, which names the last command applied
(Feature 009 Rules P-03, P-04, P-19). The session layer reports them as it does live events: they
are after its `reported` position (§4). Replay makes the same events again only for decisions that
don't read the clock, so recovery checks the last event of a partly written command against the
log and writes nothing more of it if they differ. Events the session does not route (price
references, kill-switch acknowledgements, the recovery fence) stay in the journal, and the
session's reader passes over them.

The 64-entry copy ring and #273's interim (`SessionEventDelivery`, `InProcessTransport.forMatching`)
go: the in-process transport carries commands only. Market data is unchanged (its own buffer pool
and policy, §3.6).

### 3. The session layer reads the journal

The outbound-event poller reads the journal itself, from its own position, routes each event as
today, and advances its position. Which reader it uses follows from where matching runs:

| Deployment | Reader |
|---|---|
| Topology A | The in-memory journal, in the same process |
| Topologies B and C (one JVM, persistence on) | A Chronicle tailer of `market.persistence.event-log-path` |
| `ROLE_DRIVEN`, matching channel `CHRONICLE` | **Left to T-0283 (#283)** (2026-10-24): the orchestrated deployments run matching without an event log. Until then the channel's events queue (a persisted log that never refuses) is read by the session process's default tailer. Designed here: a Chronicle tailer of the matching process's event log, on the shared path |
| `ROLE_DRIVEN`, matching channel `AERON` | **Left to T-0283 (#283)**: until then events are pushed on the Aeron channel, and a send that times out is lost. Designed here: the **event log relay** (ADR 013), wired for live delivery (`market.persistence.event-log-relay.host`/`port`, the reader naming its position) |
| `ROLE_DRIVEN`, matching channel `CLUSTER` | `ClusterSessionTransport` over the output stream, unchanged |

The poller's lag is the journal's tail minus its position (`session.journal.lag.events`), and the
time since the routed event was made (`session.journal.lag.millis`). Past
`market.session.journal.lag-alert` (default 5 s) it is logged at WARN and the health indicator
says so.

### 4. Start-up and restart: one path

*As changed by T-0182 (2026-11-30):* the rebuild below is made by `OrderContextRecovery`, before the order-entry
port opens. It keeps the fills' last-trade updates back. `EventLogCatchUpReader.complete()` applies
them after RFQ's catch-up, and only then may the poller read (ADR 052 §3). Each
FIX version of a participant has a session of its own, and the session store has a format marker
(ADR 052 §1, §2).

Live delivery and restart catch-up become one reading of the journal. The session layer keeps two
positions, in a memory-mapped file next to the event log (`<event-log-path>-session-position`):

- **reported**: written after each event is routed (an ordered write, no `fsync`; a process that
  crashes loses nothing, since the operating system keeps the page);
- **rebuild-from**: where the order contexts' fill state is rebuilt from, as today's watermark
  (the reported position when the previous run's rebuild ended).

At start-up the order contexts are replayed from their log (as today), then the journal is read
from **rebuild-from**: up to **reported** each event is applied to its order's context and nothing
is sent (`EventLogCatchUpReader`, now this rebuild); then rebuild-from moves up to reported.
(T-0389) The context log records no fill state as it changes, so before rebuild-from moves the
rebuild records in it each order whose fill state it changed: its cumulative quantity and
notional, leaves and closed status, as of reported (record type 6, FILL_STATE). Replay restores
it, and a rebuild applies an order's events only after the position its recorded state is as of,
so a restart between the record and the move of rebuild-from applies none of them twice. Without
it, a second restart lost every fill before the first restart's reported position.
(T-0182) Both are done only when recovery is completed, after the check of moved participants (ADR
052) and RFQ's catch-up: a start stopped before then changes neither, and the next one rebuilds from
the same events.
(T-0378) The rebuild applies fills, leaves and closed status only: it leaves each order's pending
cancel or cancel/replace request as the context log left it (the log records a request when it is
accepted, and its end once its answer is sent or held for the participant offline, so a restart
before then answers it again; a refused request's end puts back what the request changed), since it applies the previous run's events to
contexts replayed to their final state and an earlier replace's confirmation would be taken for the
request pending now. It skips refusals of requests (ADR 038), which the log records. A crash
between a request's end being logged and reported being written routes its answer again with the
request ended, the "possibly reported" case below: the answer was sent, and the copy sent again
(the same `ExecID`, which the client drops as a duplicate) may lack the request's `OrigClOrdID`, and
a refusal's `OrderCancelReject` is not sent again. The
poller then reads the events after reported and reports them as usual, to the live session or to
the participant's session held offline (T-0237): the events the previous run made but did not
report (while the session layer was down) are reported then. Logons are accepted once the rebuild
is done, as the recovery flag does today; a participant that logs on while the poller is still
reporting those events receives the earlier ones by resend. `SessionEventLogWatermark` is retired.
A new positions file (the first start, or the first after ADR 045) starts reported at the
journal's last entry, so nothing reported before is reported again, and rebuild-from at the old
watermark.

`ExecID` is derived from the event's journal position (and its shard), as ADR 043 derives it from
the cluster stream, so an event gives the same `ExecID` in every process and every run. If the
machine itself fails, the reported position may be a little behind what was sent; the events in
between are then reported again with the same `ExecID`, which a FIX client deduplicates.

With the in-memory journal (Topology A) a restart starts afresh, as it does today: nothing of the
previous run is kept.

### 5. Sending to clients never drops

All application messages to clients go through one sending path in the session layer:

- **Artio refuses the send because the library's path to the engine is behind** (back-pressure,
  shared by all sessions): the send is retried until it goes through. Only the poller waits;
  matching does not (§2), and the lag shows it (§3).
- **The client is not connected**: the message goes to the participant's session held offline
  (T-0237), as reports already do.

### 6. A slow client is disconnected alone

A client that does not read its connection fills its own buffer in Artio's engine. The engine is
configured with `market.artio.engine.slow-consumer.max-buffer-bytes` (default 4 MiB, about 10,000
execution reports) and `market.artio.engine.slow-consumer.timeout` (default 30 s): a connection
past either is disconnected by the engine, alone; no other session waits for it. Every message the
engine accepted was numbered and archived, so on its next logon the client receives all of it by
resend; in between, its reports go to its session held offline. Disconnects are counted
(`session.slow-consumer.disconnects`) and logged with the participant.

### 7. Documents

`architecture.md` §3.2, §3.12, §4.1, §4.2 and §4.4, and `tech-design/cross-cutting/concurrency.md`
(§3 and its overflow table), are rewritten to this ADR. The latency budget's "per-session SPSC
enqueue/dequeue" stages become "journal append" (in-memory < 1 µs; Chronicle 1–5 µs, already
counted in Topology B and C) and "journal read on the session poller" (< 1–2 µs).

### 8. Found while building it: the command's time in force

The SBE `MatchingCommand` carried no time in force, so a command read back from the command log
(recovery, Topologies B and C) or from another process had DAY, and the end-of-day Day-order cancel
(`CANCEL_ALL_DAY`) took recovered GTC and GTD orders too. On the in-memory path the command object
kept it. A test of the restart after the close had passed only because the old push delivered the
close before the recovered orders were registered for expiry, a race the journal's ordering
removed. Schema version 6 adds `timeInForce` in the command's padding (offset 66); records written
before decode as DAY, as then.

## Consequences

- No event is lost or repeated between matching and the session layer, under any burst: the
  journal holds every event and each reader reads it once, in order, from its own position.
- Matching never waits for the session layer where the journal is the event log. In Topology A
  it waits only when the session layer is a whole in-memory ring behind, which is counted.
- A slow session layer delays reports; it does not lose them or slow matching. A slow client
  delays only its own reports, and past its limit is disconnected and recovers them.
- A restart reports what the previous run had not, from where it stopped, and no more. The
  rebuild of fill state replays the previous run's events only, on top of the fill state the
  previous rebuild recorded in the context log (T-0389). The context log itself is still replayed
  whole; compacting it is outside this ADR.
- The session layer gains a dependency on reading the journal (Chronicle or the relay) in every
  topology with persistence; `market-session` keeps to `market-api` (the readers are injected by
  `market-app`, as the transports are).
- Two new settings blocks (`market.transport.event-journal-capacity`,
  `market.session.journal.lag-alert`, `market.artio.engine.slow-consumer.*`) and the relay's
  host and port for `ROLE_DRIVEN` `AERON`; all appear in the settings catalog (T-0277).

## Rejected

- **Matching waits for room in a shared queue** (#273's interim): lossless, but a stalled session
  layer stalls every instrument.
- **Log out the session whose event did not fit** (`architecture.md` §4.1): the queue is shared,
  so it would log out whichever session's event came next, not a slow one.
- **A queue per session, then log out on overflow**: matching would decide disconnects, and every
  session's queue would still fill when the one poller falls behind.
- **Drop and count**: silent loss, the #273 bug.
- **A venue-side backlog per session**: duplicates the per-connection buffer Artio's engine
  already keeps; the engine's limit (§6) gives the same bound and logout rule.
- **Aeron Archive replay for remote readers**: new code where the relay (ADR 013) exists and is
  tested.
- **`fsync` of the reported position per batch**: a cost on the poller for a case (the machine
  failing) that the `ExecID` rule already covers.
- **The event log always on in Topology A**: one code path everywhere, but disk writes in the
  single-process latency path, where persistence is forbidden today.
