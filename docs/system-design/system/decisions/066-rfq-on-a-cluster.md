# ADR 066 — RFQ on a cluster of its own: the RFQ service on the shard, its timers in the log, its sizes, its snapshot, gateways as its producers, and a one-member cluster in Topologies B and C

**Status:** Accepted and built (T-0614, step 7b of [ADR 054](054-shard-log-only-truth.md); 2026-12-08). Where the
build differs from the text, "As built" says so. The user decided, on
#614: the task is done whole ("Attempt it all"), with #617 (step 7b-2) after it; the engine's snapshot is its state,
serialised ("Serialise the state"); on #310: Topologies B and C run a one-member RFQ cluster in the session process;
on #616: RFQ's larger sizes are decided here. Everything else was decided without asking (the user's rule: take the
safest option and report it) and is listed under "The choices".

Builds ADR 054 decision 8 (RFQ has a cluster and a log of its own) and decision 10 for RFQ. Amends
[ADR 048](048-rfq-command-log-and-event-journal.md) (sections 1 to 6), [ADR 065](065-rfq-engine-replayable.md)
(sections 2, 5 and 6), [ADR 057](057-several-gateways.md) (RFQ with several gateways) and
[ADR 062](062-settlement-from-the-output.md) section 4 (RFQ's settlement source).

> **Changed by [ADR 067](067-rfq-consumers-read-the-output.md)** (T-0617, ADR 054 step 7b-2; built 2026-12-09): the gateway's copy of RFQ's output (`RfqOutputCopier`, `<event-log-path>-rfq/events`) is gone: the response poller reads RFQ's output itself, its position a record number, and audit, settlement, the event feed, drop copy, market data and the aggregation replicas read the output too (sections 5, 7 and 8). The copier's prints and its WARN are gone, and the refusals of a one-host `audit` role and of `drop-copy` beside `rfq-member` are lifted. `market.rfq.cluster.journal-path` is replaced by `market.rfq.cluster.gateway-dir`. "As built", section 8, is corrected: Topology B's relays have always printed RFQ trades, through the primary pump.

## Context

- **RFQ runs inside the gateway process** in every topology: the engine thread drains an in-process queue fed by the
  Artio library thread, the timer thread, the response poller and the venue's outbox; it numbers each command, logs it
  in a Chronicle command log and journals its events in a Chronicle journal (ADR 048). Audit, best execution,
  settlement, the event feed, the gateway's positions and daily volume, its drop copy and the market-data trade prints
  all read that journal or the engine, in the same process. The orchestrator's `rfq-active` role has never run on its
  own, and RFQ is refused with more than one gateway.
- **The engine is replayable** (ADR 065): every decision reads the command's logged time; deadlines are state and
  expiries are commands that carry their deadline; an RFQ's settings travel in its entry; participants and ids come
  from the log; risk is a question in the journal and an answer in the log.
- **The shard is generic** (T-0616): `ShardService`, `ShardMember`, `ShardClient<C>`, `OutputStream` with an
  `EventWriter`, the recorder, the gap filler, the recording and `OutputFollower`. It keeps matching's sizes (2,048-byte
  requests, 1,048-byte records), schedules no cluster timers, its gap filler replays only client messages, and its
  recording and live readers take each Aeron fragment as a whole record (the recording's MTU is 1,408 bytes).
- **RFQ's sizes are larger.** A QuoteRequest list's lines each carry the instrument's dealer CompIDs: 50 lines of 64
  dealers with 11-byte CompIDs need about 35 KB. An event's text is up to 1,024 bytes (1,214 bytes in all), and a
  best-execution record holds every dealer and quote: about 8.6 KB at the default 64 dealers, 116 KB at the codec's
  ceiling of 1,024.

## Decision

### 1. The RFQ service is a shard service

- **`RfqClusteredService extends ShardService`** (market-cluster, which holds every `io.aeron.cluster` import; it
  gains a dependency on `market-rfq`), with the engine of ADR 065 inside it. The shard does what it does for matching:
  producer marks, epochs, command numbers, log incarnations, the output's identity, the output stream, its recording,
  the recorder, the gap filler and the digests. RFQ's shard number is **15**, the number ADR 048 reserved for RFQ
  (`FillIdAllocator.MAX_SHARD` is 14).
- **A `COMMAND` entry holds one `RfqCommand`** (its SBE body as `RfqCommandCodec` writes it). The shard numbers it;
  **the command number is the engine's `seqNo`** and **the entry's log time, in milliseconds, its `timeMs`**. The
  engine applies it on the service thread (`RfqEngine.applyLogged(seqNo, timeMs, command)`); it neither numbers nor
  logs it. A command the codec cannot read is refused as matching's malformed request (counted, nothing applied). A
  command of a type only the service makes (section 5's sessions cleared) is refused from a client.
- **Each event is an `OUT_EVENT` record** (`RfqEventWriter`, the `RfqEventCodec` body), with the record identity of
  #511: `(log incarnation, shard 15, command number, n)`. On a cluster the publisher's journal is the output
  (`RfqEventJournal` over `OutputStream`), and every member writes it: the publisher is not gated by a lease there
  (the RFQ lease manager stays in Topology A only). Its journal-only records (`PARTICIPANT`, `RFQ_CONTEXT`,
  `RISK_CHECK`, `RISK_RESOLVED`, `WITHDRAWALS_DONE`) are records too.
- **Ids** (ADR 048 section 3 on a cluster): an RFQ `ExecID` is `VenueIds.execId(incarnation, 15, record number)`, as
  a matching shard's; the trade id is `VenueIds.tradeId(incarnation, fillId)` with the fill id
  `(15 << 59) | (command number << 20) | n`, as today with the command number in place of the RFQ log's number.
  Topology A keeps ADR 048's ids. Audit records and trades carry the same ids (they are read from the events).
- **Session numbers** on a cluster are `(producer << 16) | local number` (ADR 057), given by each gateway; RFQ's
  participants stay CompIDs numbered by the engine (ADR 065 section 4).

### 2. Timers are the cluster's, each one an entry in the log

- `ShardService` gains `scheduleTimer(correlationId, deadlineNanos)` for its service and a hook
  `applyServiceTimer(correlationId, number, timeMs)`. **A cluster timer event is an unnumbered entry that writes
  records:** the shard takes a command number for it (`beginUnnumberedEntry`) and gives it to the service. With no
  incarnation yet it writes nothing (as `BOOK_REFRESH`). `scheduleTimer` is retried until Aeron takes it (it returns
  `false` under back pressure), so every member's consensus module holds the timer; on a detached copy and while a
  snapshot is restored it calls nothing.
- **The engine's timer publisher becomes an interface** (`RfqTimers`): in Topology A the timer thread and its queue,
  as today; on a cluster `ClusterRfqTimers`. **A timer is keyed by what it is for:** the RFQ and the kind (the
  window, the selection, the negotiation, the risk check), and for a quote's expiry the RFQ and the dealer, whose one
  live quote it is (`RfqTimers`' quote-expiry call names the dealer). **Each arming takes a fresh correlation id**
  from a counter; the key holds only its current id and that arming's payload (the quote id, generation or check id,
  and the deadline). **Arming a key again cancels its previous id** (`cancelTimer`, retried as `scheduleTimer` is),
  and **when an RFQ ends its keys are cancelled** and removed. A timer event whose correlation id is not a key's
  current one is passed over: an earlier arming's event can reach the log after the entry that re-armed its key
  (Aeron's `scheduleTimer` and `cancelTimer` race with a timer firing), and it must not fire the new arming. So the
  timers held are bounded by the open RFQs and their dealers, one live id for each key, never by the traffic
  (ADR 044), and every id is scheduled once, so Aeron pairs the log's timer events with their schedules on a replay.
  **The counter and the keys are engine state:** written in the snapshot and restored from it (section 4), so a
  timer the consensus module restores from its own snapshot finds its entry. When a timer event of a current id is
  applied, the service removes the key, builds the `TIMER_EXPIRY` command of its payload and applies it under the
  event's command number and log time; ADR 065's checks (a stale expiry is passed over) are unchanged.
- **No re-arming on a cluster:** ADR 065's `rearmTimers` at a start command is for Topology A's timer thread; on a
  cluster the consensus module keeps every timer across a leader loss and a restart, so a start command arms nothing.
- **Leader loss:** the timers fire on the new leader; one past due fires at once. **A restart from the log alone**
  replays every entry, timers included: the consensus module drops each schedule whose timer the log shows fired
  (Aeron's count of expired timers by correlation id), and keeps the others.
- **The gap filler** (T-0533) replays timer events from the log as well as client messages, so a detached copy
  makes the same records.

### 3. Sizes are the service's, and readers reassemble records

- `ShardService` names its own **largest request** and **largest record** (`maxRequestLength()`,
  `maxRecordLength()`), and every part sized by them today takes them from the service or the reader's settings: the
  client's slots and outbox (`ShardClient`), the ingress check (`onSessionMessage`), the output's ring slot and
  encode buffer (`OutputStream`), the recording's record check (`OutputRecording.isRecord`, the recording handover's
  tail), the gap filler's detached output, and the readers' buffers (`OutputStreamReader`, `OutputRecordingReader`,
  `OutputFollower`). **Matching keeps 2,048 and 1,048**, and its formats do not change.
- **RFQ's largest request is 65,536 bytes and its largest record 32,768.** The ingress term length is the service's,
  on the members (`ShardMember`) and on the client (`ShardClient`) alike, and its eighth (Aeron's largest message)
  holds the largest request with the cluster's 32-byte session header: 1 MiB for RFQ, 64 KiB for matching as today. RFQ's output ring is a
  setting of its own, `market.rfq.cluster.output-ring` (default 1,024 slots, 32 MiB).
- **A record longer than an MTU comes in fragments,** on the live stream and in the recording. `OutputRecordingReader`
  and `OutputStreamReader` reassemble them (Aeron's `ImageFragmentAssembler` on the image they poll; the recording
  reader's own scan of a replay keeps a buffer of the service's largest record), and hand on whole records only.
  Matching's records fit one frame, so nothing changes for them. **The recorder's recovery scan**
  (`OutputRecording.readEnd`) reads whole records through the same reassembly and keeps the end of the last whole
  record apart from the replay's position: a tail that holds only the opening fragments of a record (a crash while it
  was written) is the broken tail, and is cut at the last whole record before the recording is extended, as a torn
  record is today.
- **A request too large is refused by the gateway,** before the log: a QuoteRequest (or list) whose entry would pass
  65,536 bytes is answered as a refused request, "Request too large: … bytes, the venue's limit is 65536" (a list that
  `master` takes can be refused on a cluster: in `RELEASES.md`). **An event too large cannot happen:** the settings
  validator refuses, on a cluster, `market.rfq.max-dealers` and `market.rfq.best-execution.max-quotes` whose
  best-execution record would pass the limit, naming both (about 270 each at most), and an event's text is at most
  1,024 bytes.
- **RFQ's output recording is never pruned or trimmed** (`market.cluster.output-retention` and the prune interval do
  not apply to it), as its Chronicle journal was not: a gateway's copy is made from its first record (section 5).

### 4. The snapshot is the engine's state, serialised

- **`writeServiceState` writes the engine's state** through `RfqSnapshots` (market-rfq): the counters (RFQ, quote,
  response reference, trade numbers), the run's settings, the participants and their facts, the sessions online and
  their participants, the dealers online, the instruments closed, the clients' ids with their scopes, the remembered (ended) RFQs, every open
  RFQ with its processor's state (its terms and kept settings, its quotes, its deadlines, its selection and pending
  check with its waiting effects, its list membership), the held day cuts, the deferred withdrawals, the timers' map
  and counter (section 2) and the last command number. It is bounded by the capacities
  (`max-concurrent-rfqs`, `max-dealers`, the remembered RFQs), never by the run time (ADR 044). **`readServiceState`**
  rebuilds the engine from it, in the same order. Every collection is written in a fixed order (by id), so two members
  write the same bytes.
- **The snapshot's version is RFQ's** (`RFQ_SNAPSHOT_VERSION` 1, with the RFQ schema version in it): another refuses
  the restore, naming the directory (ADR 065 section 5, the venue's rule before 1.0.0).
- **The check:** ADR 065's replay extension, which runs over every engine test, also takes a snapshot after each test,
  restores it into a new engine, and compares (a) the snapshot written again from the restored engine with the first,
  byte for byte, and (b) the state digest, which is widened to every field the snapshot holds (the run's settings,
  the last command number, the timers' map and counter among them); then it applies the same next commands to both
  engines (a new `QuoteRequest` for each instrument used, under the restored settings; a timer past every deadline; a
  session down for each participant) and compares their events byte for byte. `ClusterRfqTimers`' map and counter
  are round-tripped in market-cluster's `RfqClusteredServiceTest`.
- **The digest** (`canonicalState`) is the engine's state digest of that check, moved from the tests to
  `market-rfq`'s main code.

### 5. Gateways are RFQ's producers

- **A gateway sends RFQ commands through `ShardClient<RfqCommand>`** (`RfqCommandWriter`), with its own producer id
  (the one it has on the matching shards) and an epoch of its own on RFQ's cluster, and sends an `ALIVE` entry every
  second while idle. Every sender of today's queue goes through it: the library thread (client commands, session up
  and down), the response poller (risk answers), the venue's outbox (instrument states, `EOD_CUT`). A full outbox
  refuses a client's command "venue busy"; the kept commands of ADR 065 section 2 stay kept and are offered again.
- **The start command** (`VENUE_RESTARTED`, type 12) is sent by a gateway once its epoch is open; it carries the run's
  settings (ADR 065 section 3), which apply to RFQs opened after it (an open RFQ keeps what it opened under), and
  ends no RFQ and arms no timer.
- **A gateway's sessions are cleared when it is given a new epoch** (its gateway restarted, or its spare took over):
  `ShardService` gains the hook `onEpochOpened(producer, number, timeMs)`, called after the fence record, and the
  service clears every session of that producer (a `SESSIONS_CLEARED` step, which the service makes and journals,
  under that command number). How, is `market.rfq.restart.open-rfqs`, which now means a gateway's restart:
  - **`END`** (the default): each of its sessions is ended at once, at the fence, as `master`'s `END` ends every RFQ
    (`endEveryOpenRfq`), but for that producer's participants only: each RFQ whose requester's session was on it
    ends ("Requester disconnected", DC-1), told to its requester and to every dealer it invited, as `END` tells them
    today (a dealer invited that has not quoted included), its pending risk check resolved as ended (`RISK_RESOLVED`, so a late
    answer is passed over); each live quote of a dealer whose session was on it is withdrawn (DC-2). A pending check
    that holds such a quote on an RFQ that goes on (its requester elsewhere) ends as a refusal of the dealer's leg
    (`DEALER_BLOCKED`'s path, ADR 065 section 6): its waiting effects are applied in log order, `AUTO_BEST` tries its
    next candidate, and a held cut is counted down; nothing waits behind a pending selection, as a session's disconnect
    does (ADR 065 section 6). In the one-gateway topologies that ends every RFQ, as on `master`, with the disconnect
    rules' notices in place of "Venue restarted".
  - **`REBUILD`**: the sessions are cleared without the disconnect rules (ADR 065 section 5: the venue restarted, not
    the participant), and the RFQs go on. The validator refuses it with more than one gateway, where other gateways'
    participants could trade against a restarted gateway's quotes while it is down.
- **A gateway that is lost and never started again** leaves its sessions online in the engine until an operator
  starts it, or its spare, again (filed: a gateway lost for good). A leader loss or a restart of RFQ's cluster clears
  no session: a gateway's epoch is opened once, at its start.
- **Instrument states and the day's cut are sent by gateway 1 only** (as end of day already is,
  `EndOfDayRun`), so they reach the log in the order they happened: each change of an instrument's trading state that
  its `SessionTradingStateCache` sees (its listener, as today). Nothing is announced again at a start: the closed set
  is the engine's state, from the log and the snapshot, so a halt survives a restart of either. (The gateway's cache
  is seeded "continuous" for every instrument and cannot tell a seed from a state the venue sent, so a re-announcement
  would reopen a halted instrument.) An RFQ cluster's first start knows no closed instrument until a change reaches
  it, as `master`'s engine at its first start does (filed: #625).
- **Every gateway reads RFQ's whole output** from a member's recording (`OutputFollower`, the reader's rule of
  ADR 055: a follower when there is one) and **copies it into its local RFQ journal** (`RfqOutputCopier`; gone since
  ADR 067, where the poller reads the output itself, its position a record number), each event
  with its record number and log incarnation (two new `RfqEvent` fields, 0 outside a cluster), from the record after
  the journal's last place (the incarnation and record number of its last event). The response poller reads that
  journal as ADR 048 section 2 says (its `reported` position, the context records from the journal's start).
- **A gateway delivers only to its own participants:** the poller sends an event to a client (or parks it for an
  offline session) only when the event's participant's CompID is assigned to this gateway in reference data
  (ADR 057 section 5, the session's `gateway`); it passes over every other event's delivery, as one with no one to go
  to. **The journal's own records are taken in by every gateway, before that filter:** `PARTICIPANT` and
  `RFQ_CONTEXT` records, each `RISK_CHECK` (answered for the legs whose participants are this gateway's, the dealer
  being the record's counterparty), each `RISK_RESOLVED` (by its check id, releasing this gateway's in-flight
  count), and every trade's legs for positions and daily volume (below). Topology A and the one-gateway topologies assign every session to gateway 1, as today.
- **Risk is answered for each leg by that leg's gateway.** The `RISK_CHECK` record names each leg's CompID; the
  gateway each CompID is assigned to answers for that leg (one answer for both when they share a gateway), with
  `RfqPreTradeRisk` over its own sessions, kill switch and totals. `RISK_ANSWER` names the legs it answers; the engine
  holds the trade until every leg is answered. **The requester's leg decides first,** as today (Feature 011, RK-3 to
  RK-5): a requester's refusal refuses the trade, whatever the dealer's answer; a dealer's refusal is acted on (its
  quote withdrawn, the blocked scope swept, ADR 065 section 6) only once the requester's leg has passed, whichever
  answer reached the log first. A leg not answered by the risk timeout is refused "Risk check unavailable", as today.
  A gateway that starts answers each unresolved `RISK_CHECK` it finds in its journal's whole scan (the poller's
  start), for its legs.
- **Positions and daily volume** are counted by every gateway for every RFQ leg it copies, whatever gateway its
  participant is on, so each gateway's checks see the venue's RFQ trades. Nothing is counted twice: the replicas'
  published totals hold the matching shards' records only, and no RFQ trade (ADR 058).

### 6. What restarts, and what the participants see

- **Leader loss** (planned or not): the members elect a leader; the gateways' clients reconnect and send again what is
  not acknowledged (ADR 056's resend, unchanged); the timers fire on the new leader at their deadline, or at once if it
  passed meanwhile; the gateways' followers read on. The participants' FIX sessions are the gateways' and are not
  touched, and no session is cleared.
- **A whole-cluster restart** restores the state from the snapshot and the log; open RFQs go on, their timers fire;
  the gateways reconnect and send again, under the epochs they hold.
- **A gateway restart** (a lone process, or the session process of Topologies B and C, with its member) is a new
  epoch: its sessions are cleared as `market.rfq.restart.open-rfqs` says (section 5); RFQs between participants of
  other gateways go on. It catches its journal up from the recording before its poller starts; its participants log
  on again and receive what ADR 048 section 2 sends them.

### 7. Topologies and roles

- **Topology A** is unchanged: the engine in memory, its thread, its timer thread, the in-memory journal.
- **The application's Topologies B and C** (one gateway, `MarketApplication`) run a **one-member RFQ cluster in the
  session process** (`ShardMember<RfqClusteredService>`, its directory `<event-log-path>-rfq/cluster`, its ports
  from `market.rfq.cluster.base-port`), the gateway connected to it as producer 1. The Chronicle command log goes
  (`<event-log-path>-rfq/commands`: a directory found there refuses the start, naming it); the journal at
  `<event-log-path>-rfq/events` stays, as the gateway's copy, so its readers (audit, settlement, the event feed) read
  it as today until #617 (ADR 067: the journal is gone, and every reader reads RFQ's output).
- **Orchestrated deployments** (every manifest kind) run RFQ only in the role **`rfq-member`**, one or three of them
  (its ports `aeronBasePort + 400 + 10 × member`, its directory `<transportRoot>/rfq-cluster/member-<id>`); each
  gateway is given `market.transport.rfq-channel.cluster.*` (its members' ingress endpoints and archives) and runs the
  RFQ gateway (client, copier, poller). The roles `rfq-active` and `rfq-standby`, which never ran, go; a manifest
  naming them is refused. The refusal of RFQ with several gateways goes. **Until #617, RFQ's journal readers that
  write venue-wide records (audit and best execution, settlement, the event feed) run on gateway 1 only**; the
  refusal of RFQ beside the drop-copy role stays (#617 lifts it: ADR 067).

### 8. Market data's trade prints

The engine's trade reporter (`RfqTradeReporter`, its print channel to the market-data pump) moves from the engine to
the copier on gateway 1: it prints a trade when it copies its requester's `TRADE_EXECUTED` record, as the engine
printed it when it made it. A copy made while catching up prints nothing (as ADR 065 section 1's replay). Topology A
keeps the engine's. (ADR 067: the copier's prints are gone; the poller's reader, or an orchestrated
`market-data-primary`'s own reader, prints from RFQ's output.)

### 9. The edge cases left on #614 by T-0310's reviews

| Case | Here |
|---|---|
| The journal ahead of the command log after a host crash | Gone: the journal is a copy of the output, and the command log goes |
| A pending risk check across a restart; a check behind the poller's `reported` at a restart | On a cluster the check, its timer and its answer are in the log; a gateway that starts answers every unresolved `RISK_CHECK` in its journal's whole scan for its legs (section 5) |
| Gateway 1 down: instrument states not forwarded, trades not printed (Codex) | Filed: #619 |
| Capacities lowered between runs under `REBUILD` | Filed: a start command's settings while RFQs are open |
| Ids repeat after the operator moves the RFQ directories away | `ExecID`s and trade ids do not repeat (a new log incarnation); RFQ and quote ids do, as today; filed with the one above |
| A refused command's client id kept across the poller's start-up; a refusal's client id keyed by one slot | Fixed here: `RfqIds` keys a refused command's context by its command number, and the poller's start clears it |
| Closed instruments surviving a restart | The closed set is the engine's state, kept across restarts from the log and the snapshot; an instrument with no state change after a first start: filed (#625) |
| A deferred withdrawal outlasting the logon gate's limit; the counter-reply window across a `REBUILD`; two cuts within one pending check | Filed, one task each: not changed by the cluster |

## The choices (made without asking; the safest option)

- **Timers as cluster timers, one entry each,** rather than a timer thread on the leader sending entries as a producer:
  Aeron keeps them across leader loss and restarts, and an entry for each keeps one command number per expiry.
- **Sizes per service** rather than splitting a command or event over several entries or records: one record stays one
  event; readers reassemble Aeron's fragments, which is Aeron's own mechanism.
- **Gateways read the recording, not the live stream:** one path for catch-up and for live, which the other output
  readers use (ADR 063); the cost is the recorder's latency on every RFQ notice (Consequences).
- **The journal stays as each gateway's copy** until #617, so that every consumer reads what it reads today.
- **A gateway's sessions are cleared at its new epoch only,** with the disconnect rules by default: its participants'
  sessions did drop, and other gateways' participants go on trading. `REBUILD` stays for one gateway, as built on
  `master`. A gateway lost for good is left to the operator (filed), rather than a timeout in log time: a timeout
  would fire after every unplanned leader loss, whose detection alone takes the leader heartbeat timeout.
- **Each leg's risk by its own gateway:** a gateway knows only its own sessions' kill switches and counts.
- **A restart of RFQ's cluster clears nothing:** the acceptance list asks that it restore open RFQs; only a gateway's
  restart clears its sessions.
- **"Topologies B and C" in the user's decision on #310 are the application's** (one gateway, `MarketApplication`):
  their session process hosts the one-member cluster. Orchestrated manifests run RFQ as `rfq-member` processes (one
  or three), since they may have several gateways and the failover tests need three members.

## Test plan

| Box | Tests |
|---|---|
| 1. A cluster with a replicated log | Unit (market-cluster): `RfqClusteredServiceTest` on `ClusteredServiceHarness`: a command applied once under its number and log time, a duplicate and a gap refused, events as records with their identity, a malformed command refused, a service-only command from a client refused, a timer event as an entry, a snapshot and its restore to the same digest, a new epoch clearing its producer's sessions under `END` (the disconnect rules) and `REBUILD` (without them), `ClusterRfqTimers`' map and counter round-tripped. Both legs refusing, in either order of their answers: the requester's refusal is the trade's, and the dealer's quote stays. Under `END`, a dealer invited that has not quoted is told the RFQ ended. A risk key and a selection key re-armed in an entry before their earlier arming's timer event: the event is passed over, and the new arming expires at its own deadline. A halt before a snapshot still refuses a request after a restore with no later state; under `END`, a dealer on the restarted gateway whose quote a pending check holds, the requester elsewhere: the check refused as the dealer's, a waiting selection timeout then fires; under `END` a pending check at the fence resolved as ended and a late `PASS` passed over. `ShardServiceTest`: a service with sizes above matching's (a request and a record over 2,048 bytes and over an MTU, read back through `OutputStreamReader`, `OutputRecordingReader` and `OutputFollower`), a timer, the gap filler over a timer event. `OutputRecordingTest`: a recording whose tail holds only a record's opening fragments is cut at the last whole record. Unit (market-rfq): the snapshot round trip over every engine test (section 4). Integration: `RfqClusterTest` on a three-member `SpikeCluster`: a request, a quote and a selection acknowledged only once a majority has them (one member stopped: acknowledged; two stopped: not). |
| 2. Leader loss | Integration: `RfqClusterTest`: the leader stopped with an open RFQ; its window expires at its deadline on the new leader; an acknowledged quote is selected and trades; a member restarted from a snapshot taken with a timer pending applies that timer's expiry with the others. System: `RfqClusterFailoverSystemTest` (orchestrated, three `rfq-member`s, two gateways, the requester on one and the dealer on the other): planned (agent stop) and unplanned (`kill -9`) loss of RFQ's leader with open RFQs; the sessions stay logged on; timers expire on time; acknowledged quotes trade; each leg's report reaches its own gateway's participant only. |
| 3. The identity of #511 | Unit: `ExecID`s and trade ids from the record's identity; the copier's record number and incarnation in the journal; audit's best-execution and trade records with them. |
| 4. Whole-cluster restart | Integration: `RfqClusterTest` restarts every member from the log and from a snapshot with an open RFQ and a pending timer. System: `RfqClusterRestartSystemTest` stops every `rfq-member` and starts them again with an open RFQ, which then trades. |
| 5. System tests of leader loss | `RfqClusterFailoverSystemTest` above. |
| 6. One-member cluster in B and C | Every RFQ system test of Topologies B and C runs on it; `RfqRestartSystemTest` restarts the session process: under `END` its sessions go down with the disconnect rules, under `REBUILD` the RFQ goes on and trades (as on `master`); ids stay unique; a `commands` directory refuses the start. |
| 7. Documents | ADR 048, 057, 062, 065, Feature 011, `api-contracts.md`, the RFQ and cluster modules' documents, `build-and-test.md` §2 (`market-cluster` → `market-rfq`), the settings catalog, `RELEASES.md`. |

## As built (T-0614, 2026-12-08)

Built as the sections above say, with these departures and details:

- **Section 1, the engine's time is the venue clock's.** A venue clock may run at another rate or from another
  epoch (a simulation, a test), and an RFQ's times, its fills' trade dates and its day cuts follow it, as the
  engine's did before it was on a cluster. The consensus module keeps the system's clock (its elections, heartbeats
  and session timeouts run on it); each gateway's start command carries the venue clock's mapping (its venue time at
  a real instant, the instant, the rate, in the command's `bidPrice`, `askPrice` and `quantity`), and the service
  reads each entry's log time through the last mapping, never going back within it (a mapping to an earlier time is
  the time from then on, as a new run's clock was), and arms its timers at the cluster times
  their venue deadlines map to (all again when a mapping changes; a stopped clock arms none). A gateway sends its
  mapping again when the venue clock is moved. The mapping is service state, in the snapshot. The ids of section 1
  are built: an RFQ ExecID and trade id on a cluster come from the record's identity (the poller), and audit's RFQ
  rows carry the record's incarnation and number; an RFQ trade's market-data print keeps the bare number, as the
  plugin API's contract says (#628).
- **Section 3.** `RecordShape` (the shortest event body and the longest record) replaces the shortest body that
  the recording's readers took; `ShardSource` carries it for `OutputFollower`. `MemberArchive`'s assembler passes
  over the fragments of a message whose first fragment it did not see (a scan from a term's start).
- **Section 5, the restart mode is the log's.** A producer's new epoch marks its sessions to clear; they are cleared
  when its start command comes (its first request in the epoch), under that command's restart mode, so a replay
  clears them as the run did; the start command names its producer in its session. **Session cold spares are
  refused beside `rfq-member`** by the manifest validator (a spare would open RFQ's epoch at its start and fence its
  active gateway's): a spare's RFQ gateway at its takeover is #626, so Topology D runs no RFQ until then. **The copy
  refuses a journal of another RFQ log** (its first event's incarnation is not the recording's log's), naming the
  journal to move away, rather than passing over the new log's records by number.
- **Section 5.** Off a matching cluster (the application's Topologies B and C) a session number has no producer
  in it, and is gateway 1's (`RfqParticipants.producerOf`). Under `END`, a dealer is told its requester's RFQ
  ended by Rule DC-1's QuoteResponse (694=6, "Requester disconnected"), as at a requester's disconnect, and the
  RFQ's best-execution record ends `ENDED_BY_VENUE`. The refusal "Request too large" is a BusinessMessageReject.
  A refused command's client id is forgotten at the end of the poller's start-up scan; a refusal parked for an
  offline session already kept its echo (T-0310), so it is not keyed by command number. End of day sends RFQ's cut
  wherever an RFQ venue outbox is made (was: where an engine is), and audit records RFQ on gateway 1 only.
- **Section 7.** A `LOCAL` member with no `market.rfq.cluster.base-port` takes the first block of ten free UDP
  ports from 40400, searched from a place given by the process id (several venues on one host). `REMOTE` gateways
  run a media driver of their own for RFQ (`RfqClientDriver`). The roles `rfq-active` and `rfq-standby` stay in
  the orchestrator's list of roles, refused by the validator, so that the roles after them keep their Aeron
  ports; `rfq-member` is last.
- **Section 8.** Where market data runs in a process of its own (every orchestrated deployment), gateway 1 has no
  market-data pump and RFQ's trades are not printed (it says so at its start, WARN) until market data reads RFQ's
  output (T-0617). **Topology B's relays are not among them** (corrected by ADR 067): the session process runs the
  primary pump (`topology-b-primary`), which forwards each RFQ print to the relays. **Audit:** an orchestrated
  one-host manifest with an `audit` role (which records matching's queue, the session process then recording
  nothing) is refused beside `rfq-member` until audit reads RFQ's output (T-0617). ADR 067 built both: the WARN and
  the refusal are gone.
- **Section 9, the totals at a start.** The RFQ trades a gateway's journal holds up to its poller's start (a
  gateway joining the cluster copies the log from its start; one restarting reads a durable journal) count in its
  positions at the start, and those after the journal's last end-of-day cut in its daily volumes too; the catch-up
  counts the rest, so none counts twice. The gateway keeps RFQ's share apart as well, and a matching cluster's
  read-back (whose replicas hold no RFQ trade), whenever it runs, puts it back after it starts the stores again.
- **Section 5, sends.** A gateway's send never waits on its transport's thread for more than a few milliseconds:
  that thread polls the client and reconnects it after a leader's loss; a send that finds it busy is refused as a
  full queue is (ADR 065, section 2): a client's command is answered "venue busy", a session's or the venue's is
  kept in its outbox and offered again.
- **Test plan, box 2.** `RfqClusterSystemTest` runs one gateway (Topology C); a gateway delivering only to its
  own participants and answering only its own risk legs is shown by unit tests (`RfqRestartSessionTest`,
  `RfqRiskAnswersTest`), not by a system test of two gateways.

## Consequences

- RFQ survives the loss of any process but a majority of its members; every persistent deployment uses its log.
- One more hop for every RFQ notice: the recorder and an archive replay before the gateway copies it (measured on the
  laptop, reported on #614).
- A gateway's restart under `END` (the default) ends its requesters' RFQs and withdraws its dealers' quotes (DC-1,
  DC-2); in Topologies B and C,
  where the one gateway holds every session, that is every RFQ, as `master`'s default `END` did, now by the
  disconnect rules' notices rather than "Venue restarted".
- RFQ's directories change: old ones are refused (the venue's rule before 1.0.0).
- RFQ's output recording is never pruned; its size grows with the venue's RFQ traffic, as the Chronicle journal did.

## Rejected

- **Splitting large commands and events** over several entries or records (#616's second option): every reader would
  reassemble entries of its own kind, and a record would no longer be an event.
- **A snapshot of the commands applied** (replayed at a restore): it grows with the run time, against ADR 044 (the
  user chose the state).
- **A timer thread on the leader** sending expiries through a client: lost with the leader, and a client inside the
  member.
- **Gateways reading the live output stream** (`ShardClient.follow`): a second path for catch-up, and the ring's
  replay is bounded.
- **Raising the recording's MTU** above the largest record rather than reassembling: the live stream would rely on IP
  fragmentation.
- **The requester's gateway answering both legs:** it cannot see a session-scope kill switch on another gateway's
  session.
