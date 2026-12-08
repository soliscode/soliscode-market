# ADR 057 — Several gateways: a 32-bit session, order ids numbered by producer, and a binding for each gateway

**Status:** Accepted and built (T-0522, step 4 of [ADR 054](054-shard-log-only-truth.md), first half;
2026-12-04). "As built", at the end, says where the building departed from the text. The second half of step 4, the firm-wide totals and the breach levels, is T-0584.
The user's decisions are marked *(user)*. Everything else was decided in this design without
asking (the user's rule: take the safest option and report it), and is listed under "The choices".

It changes [ADR 022](022-orderid-uniqueness-across-restart.md) on a matching cluster, and builds
what is kept of [ADR 056](056-gateways-read-state-back.md) section 6.

## Context

ADR 054 lets a firm's sessions sit on several gateways at once, each one a producer to every shard.
Three things stop that today:

- **Order ids repeat across gateways.** An order id is `[session number:16][count:48]`. Each
  gateway gives its session numbers from 1, and its count is raised above its own producer's
  highest count from the replica (ADR 056, section 4). Two gateways therefore make the same id,
  and the engine keys its orders by it.
- **The session number is 16 bits and only the gateway's own.** The engine indexes orders by it
  for a cancel of all (when no participant id is set), and the gateway routes an event to a
  session by the id's top 16 bits. A shard's output carries every gateway's events, and a gateway
  keeps those it has a context for, but also feeds the others to its cancel-all count, its GTD
  monitor and its drop-copy and settlement listeners (a fault today with one gateway and the
  admin process, which is producer 2).
- **One gateway per deployment.** The manifest allows exactly one `session-active`; every session
  process is producer 1 (a cold spare shares it); the binding is one record for the region; an
  active process never reads it, so an old active started again after a takeover fences the new
  one and takes the gateway back.

Two more come from ADR 056 section 6: the supervisor counts a fenced exit (status 71) as a crash,
and in fact reads no exit status at all (it keeps only a `ProcessHandle`, and records `-1`).

## Decision

### 1. The producer id

- **Every producer has an id from 1 to 4095,** checked when the process starts: a value out of
  range, or missing on a cluster, refuses the start and names the setting
  (`market.transport.matching-channel.cluster.producer-id`). A market-data process sends no
  commands and keeps 0.
- **Gateway `g` is producer `g`** (1 to 4094; 4095 is reserved; *since T-0588, ADR 060: 1 to 4093, and 4094 is
  the deciding replica's*). Its cold spare shares the id, as today, so that its
  takeover fences it. **The admin process is producer 4095.**
- Why 4095: a session (section 2) then stays below `0x1000_0000`, where RFQ dealer ids start
  (`DEALER_ID_BASE`), and order ids and sessions stay positive.
- **Outside a cluster** (Topologies A, B and C) there is one gateway and no producer: sections 2
  and 3 apply on a matching cluster only, and outside one the order id and the session keep
  today's layout (ADR 022: the session in the order id's top 16 bits). Topologies B and C deliver
  events from the Chronicle event log, whose records carry no session, and read it from the
  order id as today.

### 2. The session is 32 bits *(user: "Widen the session to 32 bits")*

- **On a cluster, a session is `(producer << 16) | local number`.** The local number is the gateway's, from 1 to
  65535, given as today (not 0, not in use, not held by a pending cancel of all; above every local
  number in the orders read back). It is an `int`, always positive.
- **Commands and events carry it as a field of its own, compatibly with what is stored.**
  `MatchingCommand` bodies are stored without a header in the command logs of Topologies B and C
  and replayed at the current version, so the layout is not moved: `MatchingCommand` gains
  `session int32` in its padding (offsets 67 to 70, `sinceVersion` 17), and the old `uint16
  sessionId` stays where it is. A writer puts the session in the new field, and in the old one
  too when it fits in 16 bits (outside a cluster), 0 otherwise; a reader takes the new field, and
  the old one when the new one is 0 (a command written before). The block's length does not
  change, nor `ClusterProtocol.COMMAND_LENGTH` or `ClientBlock.MAX_LENGTH`. `MatchingEvent` gains
  `sessionId int32` at its end (`sinceVersion` 17), on the cluster's output only. SBE schema
  version 17. `AdminCommand` and `BustCorrectionEvent` have no users and are not changed.
- **Where the engine takes an event's session.** From the order's state for an event of an open
  order. From the command for an event that a command makes with no order state: a refused cancel
  or replace of an order no longer open, a new order refused for want of room or capacity. **The
  fill index keeps each side's session**, so that a bust or a correction of a closed order's fill
  carries it. 0 only on an event that belongs to no session (a system event, a book event, an
  end-of-day cut).
- **On a cluster nothing reads a session from an order id.** The gateway's outbound poller, the
  read-back installer and the GTD monitor take it from the event or the order's context. Outside
  a cluster they read the order id as today (one helper, by the deployment's layout).
- **The engine's routing of events.** Each shard sends every event to one output; the array of
  256 session transports, indexed by the id's top 16 bits, goes. Every slot held the same
  transport, and on the path without an event journal (no topology uses it now) an event for a
  session number of 256 or more was dropped; with producer ids in the top bits that path would
  drop every event of a producer of 256 or more.

### 3. An order id is `[producer:16][count:48]`

- **The count is the producer's**, and unique for it: on a cluster it starts above the producer's
  highest count in the replica's answer (built in T-0513), at every start and takeover. **On a
  cluster the watermark file of ADR 022 is not used**: the count comes from the logs only (the
  rule of ADR 056). Outside a cluster ADR 022 stands unchanged.
- **So no two orders get the same id**: two producers differ in the top bits, and one producer's
  counts only rise, across its restarts and its spare's takeovers, since every count it has used
  in an order is in a log that the replica reads.
- **What is not covered:** a count used in a refusal that the gateway makes itself (the order never
  reaches a log) can be used again after a restart, for another order. The refused order is not
  an order, and the client saw the id only on a rejection. Filed (see "Filed"). The tests count
  the orders that reached a log, not every `OrderID` a client saw.

### 4. A gateway keeps only its own events

- **On a cluster a gateway drops, at once, every event whose session's producer is not its own**
  (`sessionId >>> 16`), before any context lookup or listener. Its cancel-all count, its GTD
  monitor, drop copy and settlement then see only its own.
- **An event with no session** (0: a system event, a book event, an end-of-day cut) is handled by
  every gateway, as today. Section 2 leaves no session's event at 0.

### 5. Several gateways in a deployment

- **Each session host names its gateway**, `gateway: g` on the host (default 1), so that a
  gateway's number does not change when hosts are reordered or added. The gateways are 1 to `N`
  with none missing, `N` at most 4094: the validator wants exactly one `session-active` host for
  each, in Topology D exactly one `session-cold-spare` for each, and at most one session process
  on a host, as today. The orchestrator passes the producer id `g`, the gateway's binding key and
  `N` (`market.session.gateways`), and passes `N` to the admin processes too (the membership API
  runs there).
- **Each session is assigned to one gateway** in reference data: the session's `gateway` (default
  1), the producer id of the gateway that serves it. It is a field of the session in every source
  of sessions: `market.sessions.list`, `market.firms[].sessions[]`, the JDBC `market_sessions`
  table, and the admin API's new session. **A `SenderCompID`'s gateway never changes**: an update
  that changes it is refused, and so is adding a session again, after its removal, with another
  gateway. The durable record is the session's `market_sessions` row, which a removal keeps (it is
  written, not deleted, today) with its `gateway`; the membership service loads the removed rows'
  gateways at its start for this check. **A client moves to another gateway only with
  a new `SenderCompID`**, so no session's orders, exposure, used `ClOrdID`s or reports are ever on
  two gateways (the read-back is filtered by producer). A gateway refuses a Logon or a FIXP
  Negotiate for a session assigned to another gateway, with a text that names it. A session's
  gateway must be one of 1 to `N`: the venue's start-up check refuses a configured session outside
  it, and the admin API a new one. **Not covered:** a session in the static configuration
  (`market.sessions.list`, `market.firms[].sessions[]`) has no history of its own: an operator who
  edits its gateway between two deploys moves it, and the rule above is then the operator's to
  keep (the settings catalog says so). Without JDBC membership, a removed session's gateway is
  known only until the admin process restarts (the admin broadcast's history is in memory on a
  cluster), and the rule is again the operator's after that.
- **Each gateway has its own order-entry port** (its host's), as a market-data process has today;
  how clients reach it is the operator's (a load balancer, or each client given its gateway's
  address).
- **What stays one per deployment:** the admin process, the aggregation replicas (each reads every
  shard, and answers every gateway by its producer id), and the end of day's commands: **only gateway 1 runs the end-of-day trigger** and sends the
  commands (`CANCEL_ALL_DAY`, `EOD_CUT`, `PRE_OPEN`). **Every gateway runs the end of day's local
  steps when it sees the cut**: it resets its daily volume counters, records the business date,
  and resets its session numbers once.
  *As built by T-0523 (ADR 061):* gateway 1 sends one venue command, `CLOSE_DAY`, to every shard
  (and the move to `PRE_OPEN`); the run's `CANCEL_ALL_DAY` and `EOD_CUT` are gone. The other gateways
  have no run, no ledger and no `onCut`: each follows the shards' `DAY_CLOSED` records, resetting the
  daily volumes of a shard's instruments and its sessions' sequence numbers at each record with
  outcome closed, and records no business date. A gateway 1 that is lost is replaced by its spare,
  which takes up an outstanding `CLOSE_DAY` from its read-back.
- **What waits for its own step while there is more than one gateway.** Each of these runs today
  inside the gateway on the assumption that it sees the whole venue's executions, and gets it
  wrong when it sees only its own sessions. The orchestrator passes the number of gateways to
  each session process (`market.session.gateways`); the venue's start-up check
  (`MarketConfigValidator`) refuses drop copy and settlement files when it is above 1, the
  manifest validator refuses an RFQ role, and the coordinator a live move. Each refusal names the
  feature and its step:
  - **drop copy** (it pairs a trade's two legs by their order of arrival, so a leg on another
    gateway pairs the wrong fills): step 6, T-0524; *split off to T-0606 by the user (2026-12-06)*;
    *lifted by T-0606* ([ADR 064](064-drop-copy-from-the-output.md)): on a matching cluster drop copy is a role
    of its own that pairs a trade's legs from its shard's output, whichever gateways hold the sessions, and a
    gateway with drop copy on a cluster is refused at start;
  - **settlement files** (each gateway would write a part of the day's positions): step 5, T-0523;
    *lifted by T-0599* ([ADR 062](062-settlement-from-the-output.md)): settlement reads every shard's output
    from its recording, whichever gateway holds the executions, and gateway 1 writes the files;
  - **a live instrument move** (each gateway's route is moved by its own migration follower, and
    a second one would go on sending to the source shard): the gateways get no migration settings,
    and the coordinator refuses a live move, until T-0525 removes it;
  - **RFQ** (the RFQ process routes events to sessions on one gateway): step 7, T-0310. *Lifted by ADR 066
    (T-0614): RFQ runs on a cluster of its own, every gateway its producer.*
  - `gateways > 1` without a matching cluster is refused too.
- **A lost gateway's sessions wait for it**, or for its spare's takeover: they do not move to
  another gateway.

### 6. A process binds only if the binding names it (from ADR 056 section 6)

- **One binding for each gateway:** gateway 1's is today's key, `<prefix><region>/active-binding`,
  so that a takeover made before the upgrade still holds after it; gateway `g` of 2 or more has
  `<prefix><region>/gateway-<g>/active-binding`. The record is the same JSON as today (the host's
  id, when, by whom). `POST /coordinator/v1/session/bind` and the CLI's
  `session-bind` take the gateway (default 1).
- **On a cluster with etcd, every session process is started as a cold spare is today**, whatever
  its manifest role (the read-back runs on the takeover path, `SessionColdSpareConfiguration`'s,
  and not during the process's start), **and starts the same way:**
  1. It reads its gateway's binding from etcd (a direct read, not a watch's copy).
  2. If the binding names it, it goes on. If there is none and its role is `session-active`, it
     creates one that names it, only if none exists (a compare on revision 0), and reads again.
  3. Otherwise it waits as a spare: it watches the key, and when a change names it, it reads the
     key again from etcd and goes back to step 2.
  4. **Before it opens its epochs**, after it has chosen a replica, it reads the binding from etcd
     again. If it no longer names it, it opens nothing and goes back to waiting (step 3). Nothing
     is bound yet at that point, and the read-back can run again.
  - **etcd configured but out of reach** is waited for and retried, and never taken as "no
    binding": the process does not bind until it has read the key.
- **At a deploy, the coordinator replaces a binding that names a host that is no longer one of
  that gateway's session hosts** (compare-and-set), with the gateway's active; so a manifest that
  swaps a spare's host does not leave order entry waiting for an operator.
- So **an old active started again after a takeover waits as a spare**, and does not fence the
  new one. The race ADR 056 section 6 describes (a read from before the takeover, then a slow
  start) is left: it drops the sessions once more and loses nothing, and it does not repeat.
- **Without etcd** (a cluster started by hand, as some system tests do, and Topologies A, B and C),
  there is no binding and the process binds as today.
- **Dropped from ADR 056 section 6** *(user, 2026-12-04, closing #547)*: the takeover request with
  an id, its answer and result, supersede and cancel, the 30-day results and the audit record of a
  request. The fence and the read-back make a takeover safe without them. The binding's write
  keeps its audit record, as today.

### 7. A fenced exit is not a crash

- **Status 71 means fenced and nothing else:** a shard's fence record gave the producer's epoch to
  another process (a newer epoch). The other exits that use it today get **status 72**, which
  counts as a crash: a shard's log restored under the gateway, its output lost, and a takeover's
  read-back that failed. So a spare that cannot read back (no replica in reach) still opens the
  breaker.
- **The supervisor keeps the `Process` it starts, and reads its exit status.** A status of 71
  restarts it, logged as a fenced exit, and is not counted towards the circuit breaker's limit.
  Every other unrequested exit counts, as today. The status is reported as
  `lastExitCode` (it was always `-1`).
- A process that the agent re-attached to after the agent's own restart has no `Process`: its exit
  status is unknown, and counts, as today.

## The formats

New data is refused from old directories and checkpoints, never misread (the rule before 1.0.0):

| What | Was | Becomes |
|------|-----|---------|
| SBE `market-messages.xml` | version 16 | 17 |
| cluster protocol (`ClusterProtocol.FORMAT_VERSION`; the command's session and the longer `MatchingEvent` in output records) | 3 | 4 |
| cluster directory (`ClusterDirectoryFormat`) | 5 | 6 |
| cluster snapshot (`SNAPSHOT_VERSION`) | 6 | 7 |
| venue snapshot (`VenueSnapshots.VERSION`; the fill index's sessions) | 3 | 4 (3 still read, each side's session as 0: outside a cluster the session comes from the order id) |
| replica checkpoint (`CheckpointFile.FORMAT_VERSION`) | 2 | 3 |
| the `market_sessions` table | no `gateway` | a `gateway` column, default 1 |
| read-back protocol (`ReadBackProtocol.VERSION`) | 1 | 2 |

The upgrade needs new cluster directories and no replica checkpoints, as after T-0543. A command
log of Topology B or C from before reads as before (section 2), and its order ids keep their
layout.

## Settings

- `market.transport.matching-channel.cluster.producer-id`: 1 to 4095, checked.
- A session's `gateway` (in `market.sessions.list[]`, `market.firms[].sessions[]`, the
  `market_sessions` table and the admin API): the producer id of the gateway that serves it
  (default 1). It never changes for a `SenderCompID`.
- `market.session.gateways`: the number of gateways (default 1), passed by the orchestrator to
  the session and admin processes.
- Manifest: `gateway` on a session host (default 1). The binding's key prefix stays
  `etcdSessionBindingsKeyPrefix`.

## What a client sees

- On a cluster, `OrderID` (37) values change (the producer, not the session, in the top bits).
  They stay positive decimal numbers below 2⁶³. Outside a cluster nothing changes.
- A session that logs on to a gateway it is not assigned to is refused with a Logout (FIXP: a
  `NegotiationReject`) whose text names the gateway it is assigned to.

## Consequences

- The engine changes only in the width of a field and in copying it to its events; it decodes
  nothing new. One `int` more per event on the output.
- A firm-wide limit across gateways is not exact until T-0584: each gateway counts only its own
  sessions' exposure against firm-wide limits.

## What is measured

The order-to-ack latency on the laptop, the way #519 measured it (`performance-targets.md`), with
the branch against `master`: the change must add no wait on the order path.

## Tests, by acceptance box

1. Two gateways, one firm: an orchestrated system test with three members, two replicas and two
   gateways on separate hosts (each host its own agent), a firm with a session on each; orders,
   fills between the two sessions, a cancel of all for each session touching only its own.
2. Unique order ids: unit tests of the id and session layout and of the count's floor; the system
   test of box 1 restarts one gateway and takes the other over by its spare's binding, then checks
   every order id in the shards' logs is distinct (a gateway's own refusals are not orders,
   section 3).
3. Rules for one session under load: a system test drives both sessions at a rate above the
   throttle, and over the open-exposure limit, and counts each refusal against the limits exactly.
4. Latency: as above.
5. Binding by name: unit tests of the start procedure (each path of steps 1 to 4); a system test in
   Topology D: after a takeover, the old active is started again and waits as a spare (its port
   stays closed, the new active is not fenced).
6. Status 71: a supervisor unit test and IT with a process that exits 71 more times than the
   breaker's limit.
7. ADR 056 section 6, the session and HA documents, the settings catalog and `RELEASES.md`.

## Filed

Edge cases and faults found while designing, not built here (the user's rule: file edge cases):

- A count used in a gateway's own refusal can be used again after a restart (section 3).
- The admin's session kill switch looks up `sessionOrders` by session while the index is keyed by
  participant when one is set, so it can find nothing.
- A separate admin process resolves a `SenderCompID` to a session by its own registry, which knows
  no gateway's sessions.

## The choices

- *(user)* Split #522 in two; the totals and limits are T-0584.
- *(user)* Widen the session to 32 bits; rejected: splitting the 16-bit session by producer, fixed
  session numbers in membership.
- *(user)* Drop ADR 056 section 6's request protocol (#547).
- Decided after Codex's design reviews: explicit gateway numbers on hosts; gateway 1 keeps
  today's binding key; gateways up to 4094; a `SenderCompID`'s gateway never changes, removed
  sessions included (a first fix, a Logon held while another producer had the session's open
  orders, left orders in flight, a move back and used `ClOrdID`s uncovered, and was dropped).
- Decided here: producer ids 1 to 4095, gateway `g` = producer `g`, admin 4095; the new layout on
  a cluster only; the session in `MatchingCommand`'s padding, the old field kept; the engine takes
  a session from the command or the fill index where no order state is left; sessions assigned to
  a gateway in reference data, refused elsewhere;
  only gateway 1 runs the end of day; drop copy (allowed since T-0606, ADR 064), settlement files (allowed since T-0599, ADR 062), live
  moves and RFQ refused with `gateways > 1` until their steps; every session process on a cluster with etcd started as a
  spare; one binding per gateway, a stale one replaced at deploy, etcd out of reach waited for; no
  watermark file on a cluster; the engine's session-transport array removed; the gateway's
  producer filter; status 71 for a fence only, 72 for the other stops; a re-attached process's
  exit counts.

## Rejected

- **Any gateway takes any session** (a session moves to the gateway it logs on to). The old
  gateway's in-flight requests and exposure counts would then be on two gateways at once, and the
  per-session rules would not be exact without a hand-over between gateways.
- **Order ids given by the shard.** The gateway needs the id before it sends the order (it keys its
  context by it), and the engine would gain a duty that is not matching.

## As built (T-0522, 2026-12-04 and 05)

Built as the sections above say, with these departures and details:

- **Section 1.** The producer id is checked in `MatchingChannelCluster.Settings` (0 to 4095; 1 to 4094 in
  a `session-active` process). A market-data process keeps 0.
- **Section 2.** The new field of `MatchingCommand` is named `fullSession` (an SBE field named `session`
  generates a `sessionId()` method of its own, which collides with the 16-bit field's). The engine
  takes an event's session from the order's book entry (`OrderEntry.sessionId`, new) and state, and
  from the command where there is neither; the fill index keeps both sides' sessions for busts and
  corrections. **Venue snapshot 3 is refused, not read** (the book entries have no session; a session
  of 0 would send their fills to no gateway): a Topology B or C venue upgrading starts without its
  snapshot, and replays its command log, which reads as before. The engine's array of session
  transports became the shard's one output (`EventRouter`), its constructor unchanged. `SessionIds` (in
  `market-session`) holds the layout; outside a cluster the acceptor, poller, installer and GTD monitor
  behave as before.
- **Section 5.** A session's gateway is a component of the plugin API's `Session` record, which makes
  the plugin API 8.0.0 (ADR 051), which T-0585 renumbered 0.1.0 by the user's decision. A removed session's
  gateway is loaded from its `market_sessions` row (V23) into the membership service
  (`noteRemovedGateway`). A manifest host can name its `orderEntryPort` (the test's gateways share one
  address); gateways 2 and up have Aeron port blocks of their own from `aeronBasePort + 4000` (and
  shard outputs from `+ 5000`), gateway 1 keeps its role's. Every venue process is given
  `market.session.gateways`, the market-data layer's processes included (each checks the sessions'
  gateways at its start); the admin API's new session reads an optional `gateway` (a positive integer); the "needs a matching
  cluster" check runs in session processes only (a member or replica has no matching channel), the
  manifest validator refusing several gateways off a cluster.
- **Section 6.** The binding source hands each watch event to a thread of its own: the takeover it
  starts reads the binding from etcd again before the epochs, which deadlocked when it ran on etcd's
  event loop (found by the system test). The coordinator's stale-binding repair is
  `SessionFailoverPolicy.replaceStaleBindings`, at each manifest apply.
- **Section 7.** `stopToReadBack` (status 72) beside `stopFenced` (71) in `AeronClientTerminationGuard`.

### The tests, by acceptance box of T-0522

1. `SeveralGatewaysSystemTest.twoGatewaysServeOneFirm` (Topology C, two gateways on separate hosts'
   agents and drivers): each session on its own gateway, a Logon on the other refused naming it, a trade
   between them.
2. The same test: gateway 2 killed and restarted by its agent, and every order id in the
   acknowledgements and fills distinct, its top 16 bits its gateway; the takeover test of box 5: an
   order id after the takeover differs from one before it, both gateway 1's. Unit: `SessionIdsTest`,
   `SbeCodecMatchingCommandTest`, `EventSessionTest`.
3. The same test: a burst of twenty resting orders from each session at once, each session's throttle
   (a bucket of 12, refilled by one a second) its own gateway's: exactly the orders past its bucket and
   the refills since are refused for the rate; of those that pass, exactly five are accepted (the
   open-exposure limit); a `ClOrdID` sent twice is accepted once.
4. `performance-targets.md`, "Several gateways — T-0522 measurements": at p50 and p90 the branch is
   within 3 µs of `master` at 1,000 and 5,000 orders/s, the p99 ranges overlap, and the matching thread
   allocates as on `master`.
5. `SeveralGatewaysSystemTest.anOldActiveStartedAgainAfterATakeoverWaitsAsASpare` (Topology D): the
   binding moved to host-2 while host-1 is up; host-1 exits 71, is restarted uncounted, reads that the
   binding names host-2 and stays unbound; host-2 serves. Unit: `SessionColdSpareControllerTest`,
   `GatewayReadBackTest`, `FixpWiringTest`, `EtcdSessionBindingSourceTest`, `SessionFailoverPolicyTest`.
6. `ProcessSupervisorTest` (three fenced exits past a breaker of two; status 72 counted),
   `AeronClientTerminationGuardTest`, `MatchingChannelSettingsTest`, and the system test of box 5.
7. ADR 056 section 6 "as built".
8. `RELEASES.md`, the settings catalog, Feature 036's design, the orchestration tech design, ADR 022,
   ADR 051, the plugin API's module page.

### Not tested

- A firm's sessions on several gateways against a firm-wide limit (T-0584).
- Two gateways with FIXP sessions (unit-tested only: `FixpEstablishmentTest`).
- A session added at runtime through the admin API with a gateway, across an admin restart without JDBC
  (stated as not covered in section 5).
