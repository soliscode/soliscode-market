# ADR 041 — The matching layer runs as an Aeron Cluster service: one replicated, sequenced command log per shard

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the output: its identity with a log incarnation is built (step 1, T-0511: "The output's identity and the log incarnation", below), and its recording on disk is T-0533. It also changes the live move, which is replaced by a move at rest (step 8, T-0525), and snapshots outside trading hours, which a venue that runs 24/7 does not have (T-0521). Until each merges, this ADR describes the venue as it is.

**Status:** Accepted (2026-10-17), by the user, after the spike (see "Spike results"): every
functional criterion passed; the latency criterion failed as measured on a laptop that is not the
hardware it is set for, and stays a gate before production, measured on the target hardware
(members on their own hosts or pinned cores, on a LAN). Until the snapshot pause is fixed,
snapshots are taken outside trading hours. Proposed 2026-10-16 from T-0092 (#92), revised the same
day after an independent review, with its open questions decided by the user (see "Decided
questions"). T-0092's criteria 1, 7, 9 and 10 are built on it within T-0092. It supersedes the
parts of [ADR-010](010-sequencer.md) that make the sequencer a separate process and that reject a
consensus-based log, and amends [ADR-026](026-production-orchestration.md),
[ADR-027](027-multi-machine-deployment-topology.md) and [ADR-028](028-instrument-migration.md) as
described under "Consequences". It covers CLOB matching only: RFQ keeps its own path, timers and
failover ([ADR-009](009-rfq-design.md)).

## Context

### What T-0092 found

T-0092 put the matching channel and the admin broadcast on Aeron for the topologies whose hosts
share no file system (C, D, E), and deployed those topologies through the orchestrator for the
first time. Two things came out of it that no transport choice fixes:

1. **There is no single command order across a shard's replicas.** In Topology C and later, a
   matching primary and its standby both receive the commands, from two senders: the session
   process (orders, cancels) and the admin process (the trading scheduler's transitions, operator
   commands). Aeron keeps each sender's messages in order, but nothing makes the two receivers see
   the two senders' messages interleaved the same way. Two replicas of a deterministic engine that
   apply different orders diverge. Topology B gets its order from one Chronicle Queue file that
   both read, which cannot cross hosts.
2. **A matching process that restarts, or joins, has no state.** With no shared log it cannot catch
   up: it starts with an empty book and every instrument `CLOSED`, and once it holds the lease the
   session layer refuses orders on its word (`RollingDeploySystemTest`). The same missing piece,
   the leader's state at a sequence number and the commands after it, is what live instrument
   migration needs (ADR-028; T-0092 criteria 1 and 9).

A third observation is smaller. A planned handoff loses the acknowledgements of the orders sent
while the lease moves (up to one lease heartbeat), because the standby applies them before it
holds the lease and so does not report them.

The T-0092 system tests are evidence of these problems, not a bar for their solution: Topology C
tolerates one lost order, the rolling-deploy test counts unacknowledged orders and asks for half
acknowledged, and the failover test checks only the next acknowledgement, not the book from before
the failure or duplicate events. The spike below sets the bar.

### How electronic markets solve this

Nasdaq INET, LMAX, NYSE Pillar and CME Globex describe, in their public material, the same
pattern: every input to a matching engine passes through **one sequencer**, which numbers it and
writes it to a durable journal. The engine is **deterministic**: the same numbered inputs give the
same book and the same outputs. Replicas replay the same stream, and only the primary's outputs
reach participants. A replica recovers or joins from a **snapshot at sequence N plus the journal
from N + 1**. On failover the backup is already at the same sequence, and the gateways resend what
was not acknowledged, which the engine discards if it has seen it. Venues differ in where the
sequencer sits and how the journal is replicated; none runs replicas that may see different orders.

ADR-010 adopted this pattern: a sole-writer sequencer process whose log the matching replicas
consume, with an active-passive standby for the sequencer, fenced by a lease, and an accepted loss
on a machine crash (constitution, RPO). It rejected a consensus-based log as "significantly higher
complexity", a judgement that assumed writing consensus ourselves. Aeron Cluster provides it as a
library on the transport the venue already uses (Artio runs on Aeron, and the market-data relay
uses Aeron Archive).

The code has not reached ADR-010's design either: `MatchingShard` numbers the commands and logs
them itself, through a matching-owned `PersistentCommandLogger` (`PersistenceConfiguration`). The
comparison below is with ADR-010 as designed; that gap is current debt, whichever way this ADR goes.

### Aeron Cluster

Aeron Cluster is part of open-source Aeron, released with the `aeron-client`, `aeron-driver` and
`aeron-archive` 1.51.0 the venue pins (root `pom.xml`). `aeron-cluster` is not yet a dependency.
It runs a **deterministic service** on every member of a cluster of 2f + 1 members:

- Clients send to the cluster's **ingress**. The leader sequences each message into the **cluster
  log** and replicates the log stream to the followers over Aeron; each member's Archive records
  it. A message is delivered to the service on every member once a majority has it (Raft). The log
  is the total order and the durable journal at once.
- The service sees `onSessionMessage` for each message, with the log's timestamp, which is the
  same on every member, and `onTimerEvent` for timers it scheduled. Timers fire no sooner than
  their deadline, not at it. Replies go to the client's **egress**, from the leader only, and
  unicast egress reaches only the client that sent the message.
- `onTakeSnapshot` writes the service's state to a publication; a member that starts or restarts
  loads the latest snapshot and replays the log after it.
- Leader election is part of the cluster: no external lease. Clients follow the leader.
- A member runs `ClusteredMediaDriver` (media driver, archive, consensus module) and a
  `ClusteredServiceContainer` hosting the service.

What open-source Aeron provides is a **fixed membership**: a configured member that restarts
catches up and rejoins. Cluster Standby (warm disaster recovery, replacing a failed member,
background snapshots) is part of the commercial Aeron Premium. Whether 1.51.0 has a leadership
transfer (a voluntary step-down) could not be confirmed; `ClusterControl` offers snapshot, suspend,
resume, shutdown and abort. The design below relies only on a fixed membership; a step-down is a
spike question.

## Decision

**Each matching shard runs as an Aeron Cluster of fixed membership.** The CLOB matching engine of
the shard (`MatchingInstruments` and its `InstrumentProcessor`s) is the cluster's service, on every
member.

1. **The cluster log is the command log and the sequencer.** Every input that changes matching
   state goes through the shard's ingress, from the session layer and the admin process alike:
   orders, cancels and replaces, kill switches, trading-state transitions, end-of-day commands,
   and every configuration and reference-data change the engine reads (item 2). The separate
   sequencer process (ADR-010) and the matching process's own command log are retired in the
   topologies that use the cluster.

   The log position is **not** the command sequence number: it is a byte position, advances by
   frame sizes and counts the cluster's own entries (timers, session events). The service keeps
   its own command number, incremented once per matching command, in its replicated and snapshotted
   state; fill ids and everything else keyed by the sequence number use it. The log position is
   the recovery and commit coordinate.
2. **The matching engine is made deterministic.**
   - *Time.* `market-matching` reads `System.nanoTime()` 28 times (no `currentTimeMillis()`,
     `Instant.now()` or random numbers). Five are decision inputs: the three freeze and refusal
     gates in `InstrumentProcessor`, the circuit breaker, and the conversion of the scheduler's
     deadline in `AuctionUncrossDeadlineCalculator`. They read the log timestamp of the message
     being applied. The others stamp events, entries and metrics, or schedule snapshots: stamps
     that reach participants or the audit trail also take the log timestamp, at the resolution
     the constitution's audit requirement asks for; local latency measurements stay on the process
     clock, outside replicated state. A full classified inventory is part of the work.
   - *Timers.* The market's boundaries (open, uncross, close, intraday auctions) stay commands from
     the trading scheduler, sent through ingress, as ADR-040 has them: a cluster timer fires no
     sooner than its deadline, which suits internal tolerant deadlines but not closing a market on
     time.
   - *Inputs outside the stream.* Today some state reaches the engine without a command: collar
     changes, which `CollarConfigReloader` applies from the config thread to volatile fields of the
     engine; admin mutations that `SequencerAdminCommandHandler` applies directly through
     `AdminCommandProcessor`; and instrument create, update and delete, which are unsequenced
     (`AdminCommandType`). Each becomes a command in the log, applied on the service's thread, and
     part of the snapshot. No other thread changes replicated state. The admin broadcast stays only
     for consumers outside matching.
   - *Ids.* Fill ids are `(commandNumber << 20) | n` (`FillIdAllocator`), unique within one command
     log. With a log per shard, two shards produce the same ids; the scheme gains shard bits (or
     shards get disjoint ranges) before a second shard exists, with the bit budget restated.
3. **The session layer is the cluster's client; the engine's output is one leader-written stream.**
   The cluster client lives in `market-transport` (or `market-app`), behind the existing
   `market-api` abstraction that `SessionDispatcher` uses: no `io.aeron` import reaches
   `market-session` or `market-matching` (constitution, layer isolation).

   Unicast egress is not enough for the engine's output. A trade produces an event for the
   aggressor and one for the passive order, whose owner may be another session process, and
   market data, audit, drop copy and the event feed all consume the events. The leader's service
   publishes its events, each numbered by a deterministic event number, on
   **one output stream** that the leader's archive records and every consumer subscribes to, each
   keeping its own position. Every member computes the same events, so a new leader resumes the
   stream from the event number its predecessor reached, and a consumer discards an event number
   it has already seen. Multicast egress to every session process, filtered by owner, is the
   alternative; it needs multicast, which cloud networks often lack. The stream is written off the
   matching thread's critical path, and a slow consumer reads from the archive rather than holding
   the service back. The stream also carries what matching's event log and book-change log carry
   today. Its details (failover gap handling, retention, backpressure) are settled by the spike.

   Market data's primary and standby both read the output stream, so their depth caches are the
   same; the one that holds an etcd lease (as the matching lease of T-0092 does, in place of
   today's in-memory leases) publishes, and on failover the standby continues from the event number
   the primary reached, so the feed's sequence numbers have no gaps or repeats.
4. **Resends are idempotent, by request identity.** The order id cannot be the key: a cancel and a
   replace carry the id of the order they act on (`ArtioFixTranslator`), and scheduler transitions,
   kill switches and end-of-day cancels carry none. Every ingress message carries a request
   identity: `(producerId, producerEpoch, requestNumber)`, where the producer is a session or admin
   process and the epoch changes when one is replaced. The service keeps, per producer, the highest
   request number applied, in its snapshotted state (bounded by the number of producers), discards
   a message at or below it, and answers it with the original outcome or a "duplicate" status, as
   the command type requires.

   For a resend to carry the same identity after the session process restarts, or a cold spare
   takes over, the client keeps a **durable outbox**: each command, its request identity, its shard
   and whether it was acknowledged. `OrderIdAllocator`'s watermark only stops new ids colliding, and
   the order-context log does not record pending commands, so the outbox is new. After a leader
   change or a restart the client resends what the outbox holds unacknowledged. This also closes the
   acknowledgement gap of a planned handoff.
5. **Snapshots and recovery come from the cluster.** `onTakeSnapshot` writes the state that
   `VenueSnapshots` already serialises (books, order state, stops, pegs, auctions, the fill index),
   framed for a publication with a version, and the service restores it in `onStart` from the
   snapshot's image. The snapshot also holds what is new: the command number, the per-producer
   request marks, the collar configuration and the reference data that are now in the log.
   `VenueSnapshotter` (its file writer) and `MatchingRecoveryCoordinator` are retired in the cluster
   topologies.
6. **Topologies.** Topology A stays single-process and in-memory, with no cluster and none of the
   persistence components. Topology B runs a three-member cluster per shard on its one host
   (process failures only). Topologies D and E run one member per host on three hosts.

   Topology C, two venue hosts, cannot hold a majority through the loss of either: with three
   members on two hosts it survives only the loss of the host with one member. ADR-027's third
   machine in C is an etcd arbiter that runs no venue processes, and a voting member is not small:
   it runs the whole service, holds the log and snapshots, and may become leader. Topology C
   therefore becomes three full venue hosts, one member each, and survives the loss of any one
   host; the etcd arbiter's role is taken by the third host. No two-host cluster topology is kept.

### Before adopting: a spike, with pass/fail criteria

A spike on one shard, in `market-perf-tests` and system tests, decides adoption. SLOs are from
`performance-targets.md`.

| Criterion | Pass |
|-----------|------|
| `NewOrderSingle` → `New` ack, three members on one host | p99 < 5 ms (dev SLO, §4) and no more than 150 µs above today's measured multi-JVM p99 (1.15 ms), over repeated runs against a baseline measured the same way; p99.9 reported |
| Same, three members on three hosts on one LAN | p99 < 5 ms; p99.9 reported; the consensus round trip measured separately |
| Throughput | ≥ 5,000 orders/sec sustained (dev SLO, §5) at the latency above |
| Allocation and GC | no new allocation per order on the critical path, session to ack (Critical Design Constraint); no GC pause above the latency budget during the run |
| Leader killed under load | no order lost, no fill or event duplicated, event and command numbers gap-free; the book after failover equals the book before; election to serving < 30 s (§4.9, matching failover, dev) and crash to the next normal order < 60 s (§4.9, aggregate, dev) |
| Restart and catch-up | a restarted member catches up from snapshot plus log; catch-up time, snapshot duration, the service's pause while snapshotting, and snapshot size reported for a book of the production size |
| Log growth | bytes of log per order and the retention needed between snapshots reported |
| Slow follower and partition | a slow follower does not raise the leader's p99 above the bar; a partitioned leader steps down and the majority side keeps serving |
| Replay determinism | two members' books byte-identical after a run with auctions, pegs, stops, transitions and configuration changes |
| Leadership transfer | whether 1.51.0 can move the leader without a kill; if not, the orchestrator's failover is a planned stop of the leader, and the resulting interruption is measured |

If the spike fails the latency criteria, the fall-back is ADR-010 as designed, a single sequencer
process ordering the stream, with the same determinism, request identity, output stream and
snapshot work (items 1 to 5).

### Spike results (2026-10-17)

The spike is the `market-cluster` module (T-0092 branch): the clustered service around the real
matching engine (`MatchingClusteredService`), the member launcher, the session-side client with its
outbox (`ClusterCommandClient`), the output stream and its reader, and the engine's
`MatchingClock`. Its tests drive a four-instrument venue with pegs, icebergs, stops, all-or-none
orders, auctions and a circuit breaker.

**Where it ran.** One laptop: Intel i9-8950HK, 6 cores / 12 threads, on battery, thermally limited
to 72 % of its clock during the latency runs. The three members (four agent threads each: driver,
archive, consensus module, service) and the client shared it. The baseline is today's T-0092 Aeron
matching channel to one matching process, measured by the same harness with the same channel
tuning. Both measure the matching hop only (command sent to `New` event received), not FIX end to
end. Each figure below is from one run unless a range is given.

| Criterion | Result | |
|-----------|--------|-|
| `New` ack p99, three members on one host | 5 000 orders/s: cluster p99 1.6 / 4.4 / 4.5 / 16.3 ms over four runs, baseline 249–266 µs; p50 cluster 326–460 µs, baseline 91–96 µs. 1 000 orders/s: cluster p99 1.1–7.5 ms, baseline 2.1–2.5 ms (its wake-up). The cluster adds about 250–350 µs at p50 | **fails** "≤ 150 µs above today's p99"; < 5 ms in 6 of 8 runs |
| Same on three hosts | not measured: one host | open |
| Throughput | 5 000 orders/s sustained for 20 s, every order acknowledged | pass |
| Allocation and GC | 0–1 bytes per command on the service thread, 0 bytes per order on the session side; no GC in any member during the runs | pass |
| Leader killed under load (200/s) | every request applied once and in order, output stream gap-free at the consumer, the survivors' book equal to a venue that applied the same commands outside the cluster. Crash (`kill -9`) to next ack: 3.1 s with a 2 s heartbeat timeout; an in-process stop: 0.4–3.2 s | pass (< 30 s and < 60 s) |
| Restart and catch-up | 100 000 resting orders: replay of 100 000 commands from the log 0.9–1.0 s; snapshot 20.4 MB (204 bytes per order) taken in 0.76–1.25 s; restart from the snapshot plus 21 000 commands 2.5–3.2 s | pass, but see the snapshot pause |
| Log growth | 256 bytes of log per command | reported |
| Slow follower and partition | a follower stopped for 5 s: the leader keeps its role and its latency, the follower catches up; the leader stopped past the heartbeat timeout: a new leader serves in 3.3 s, the old one rejoins as a follower, one leader throughout | pass |
| Replay determinism | three members byte-identical (timestamps included, not the canonical form) after 20 000 commands with auctions, pegs, stops, icebergs, a kill switch and a collar change sent through the log | pass |
| Leadership transfer | 1.51.0 has none (`ClusterControl.ToggleState`: suspend, resume, snapshot, shutdown, abort). A planned failover stops the leader: 0.4–3.2 s to the next ack in-process | measured |

**Findings beyond the criteria.**

1. *The snapshot stops the service.* A snapshot of 100 000 orders blocks the service thread for its
   whole duration (765 ms longest wait for an acknowledgement). Background snapshots are Aeron
   Premium. Without them, snapshots go outside trading hours or in quiet moments, and serialising
   faster matters (the venue snapshot is written into a buffer, copied to an array, and offered).
2. *Today's auction deadlines cross processes as `System.nanoTime()`.* The trading scheduler (in
   the admin process) sends the uncross deadline as a `nanoTime` value, which another process can
   only compare on the same host, by chance of a shared monotonic clock. Across hosts (Topologies
   C, D, E) the freeze windows are wrong today. With the cluster the deadline is in cluster time
   (epoch nanoseconds), compared with the log timestamp.
3. *Start-up announcements are not in the log.* A member announces every instrument's state when it
   starts; another member would not, so the spike drops them. The build makes the announcement a
   logged command.
4. *The output stream under bursts.* The leader never waits for a consumer: what a slow consumer
   misses it asks for again, and the leader serves it from a ring of 65 536 events in the
   background. Older events need the archive (build work). A consumer's receive window has to be
   sized (2 MB in the spike; 128 KB, Aeron's default, drops under bursts).
5. *The outbox is in memory.* It covers a leader change, not a restart of the session process; the
   durable outbox is build work (item 4).

**Reading.** The design does what the ADR needs: one order on every member, catch-up from snapshot
and log, failover with no loss and no duplicate, and nothing allocated per order. The latency bar
was not met on this hardware, where three members and a client share six cores, and it cannot be
judged here: it has to be measured on the target hardware (members on their own hosts or pinned
cores, on a LAN), which also gives the three-host figure.

## Consequences

### Code

- **New:** the `aeron-cluster` 1.51.0 dependency; a `ClusteredService` adapter around
  `MatchingInstruments` and the cluster client, in `market-transport` or a dedicated integration
  module, wired in `market-app`; a cluster-member role in `market-app`; in `market-api`, the
  interfaces the matching engine reads time and output through; the session's durable outbox; the
  output stream (item 3).
- **Changed:** the time reads and the out-of-stream inputs of `market-matching` (item 2); the fill-id
  scheme; `SessionDispatcher`'s pending-command tracking (item 4); the admin process, which sends
  configuration and reference-data changes as commands; the snapshot (item 5); `ManifestHostResolver`
  (cluster member ids and the consensus, log and archive channels in place of the matching channel).
- **Retired in the cluster topologies:** the T-0092 `AERON` matching channel and the etcd matching
  lease (`EtcdMatchingLease`, `matchingLeaseHolder`); `market-sequencer` as a separate process;
  the matching command log (`MatchingCommandLogger`, `PersistentCommandLogger`),
  `CommandLogReplayer` and `MatchingRecoveryCoordinator`. Topology A, in memory, uses none of them.
  When Topology B moves to the cluster is set by the implementation plan: until then B keeps them.
- **Kept:** the Aeron admin broadcast (control plane to the processes outside matching), the
  cold-spare session (ADR-027 Topology D), the orchestrator's deploy path, RFQ as it is.

### Operations and orchestration

- The orchestrator deploys cluster members as roles (`matching-member-0..2` per shard) and no longer
  chooses the matching leader: ADR-026's matching failover policy becomes observation of the
  cluster's roles. `/failover/{shardId}` moves the leader by the mechanism the spike establishes (a
  transfer if 1.51.0 has one, otherwise a planned stop of the leader). A rolling deploy restarts one
  member at a time; the cluster keeps its majority throughout.
- Each member runs a `ClusteredMediaDriver` and a `ClusteredServiceContainer`; disk for the log,
  the archive and the snapshots is sized per shard from the spike's log-growth figure.
- The venue uses open-source Aeron only. Replacing a failed member with a new one, warm disaster
  recovery (Cluster Standby) and background snapshots are Aeron Premium features and are not used:
  a lost machine is replaced by a member with the same identity on new hardware, which catches up
  from the log; cross-site disaster recovery stays out of scope; the service pauses while it
  snapshots, for the time the spike measures. Premium is reconsidered only if the spike's snapshot
  pause or planned-failover interruption fails its bar.

### Downstream consumers

ADR-037's event feed reads four sources: the command log, the event log, the book-change log and
the admin broadcast. The cluster log holds only the first. The output stream (item 3) carries what
the event log and the book-change log carry today, so that market data, audit, drop copy and the
feed consume it without holding the service back. Drop copy is derived in
the session process today (`TradePairingCoordinator`) and stays there, fed by the output stream.
How the feed's projections map onto the stream's records is settled with the feed's owners
during the work.

**Market data, as built (T-0266, [ADR 042](042-scaled-out-market-data.md)).** The stream carries
the processors' market data as `OUT_MD` records, each numbered in the shard's own gap-free
market-data sequence (in the service snapshot, version 3), and the books on demand: a
`BOOK_REFRESH` writes every instrument's book and trading state, then an `OUT_REFRESHED` record. A
consumer the members were not started with adds itself to the stream's destinations through the
log (`ADD_OUTPUT_DESTINATION`). A record is at most 1024 bytes; the members keep 32768 for replay.

### Migration (ADR-028)

Within a shard there is nothing to migrate: every member is a replica. Moving an instrument
**between shards** keeps ADR-028's shape, with the cluster supplying its pieces: the source shard
writes the instrument's snapshot at a log position (a command in its log), the target shard loads it
from a command in its own log, the commands for the instrument after the source position are
forwarded, and a fence command in both logs switches the session's routing. The fill-id scheme must
keep ids unique across the move (item 2). T-0092's criteria 1 and 9 would be met this way.

#### The protocol: pre-copy, then catch up on commands (decided 2026-10-18)

The user chose this over a fenced handover (snapshot and move at the fence, a pause that grows
with the book) and over ADR-028's event replay (a book rebuilt from events can diverge: stops, pegs
and clock-derived state are not all in the events). The instrument trades on the source until a
cut-over of a few commands, whatever the book's size, and the target rebuilds it the way every
member does, from commands.

Instrument `X` moves from shard `S` to shard `T`. A **migration agent** in the session process
moves the data: it is already a producer to both clusters and reads both output streams. The
coordinator's `InstrumentMigrator` drives the phases, keeps the record in etcd (Rules MIG-3, MIG-5)
and audits them, and reaches the agent over the session process's REST surface.

| ADR-028 phase | What happens |
|---------------|--------------|
| SUBSCRIBE | The agent sends `MIGRATE_BEGIN(X)` into `S`'s log. From that command on, `S` taps every command that changes `X`: `X`'s own, and the venue-wide ones (kill switches, all-instrument transitions). Each tap record goes on `S`'s output stream with the command's number, its log timestamp and its bytes. |
| INITIAL_SNAPSHOT | At `MIGRATE_BEGIN`, `S` writes `X`'s book (open orders, stops, auction and peg state: `BookSnapshotProvider`) to its output stream, in chunks, as of that command. The agent sends the chunks into `T`'s log (`MIGRATE_LOAD`). `T` restores `X` muted: it applies `X`'s commands but publishes none of `X`'s events. |
| CATCH_UP | The agent forwards the tap records into `T`'s log (`MIGRATE_APPLY`). `T` applies each one with the source's timestamp as the clock, and only once: it keeps the last source command number it applied for `X`, and a resend after a leader change is skipped. The tap is `InstrumentEventStream`: its applied number is `T`'s, and its lag is `S`'s head minus that. |
| SYNC | Ends when the lag is under `catchUpGapThreshold`. A lag over the abort threshold aborts the migration. Nothing is lost: `S` still owns `X`. |
| CUT_OVER | The agent holds `X`'s new commands and sends `MIGRATE_FENCE(X)` into `S`'s log. `S` stops accepting `X` (the fence is in its log, so every member stops at the same command), drops `X`'s book and writes the last tapped number. The agent forwards the rest of the taps, then sends `MIGRATE_ACTIVATE(X, last)` into `T`'s log. `T` unmutes `X` once it has applied `last`. The agent routes `X` to `T` and releases the held commands, in order. |
| ABORT | Before the fence: `MIGRATE_CANCEL` in both logs; `T` drops its muted copy, and `S` stops tapping. |

The pause clients see is the cut-over: one command in `S`'s log, the last few taps and one command
in `T`'s log.

Consequences:
- **Fill, trade and execution ids carry the shard id** in their top bits, so `T`'s ids never meet
  `S`'s. A muted copy's fills are not added to `T`'s bust index; the fills of `X` before the move
  stay bustable on `S`.
- **The session routes by instrument to a shard's cluster**, reads every shard's output stream, and
  moves an instrument's route at the cut-over. The order-id floor (`epoch << 20`) is per producer, not
  per shard, so order ids stay unique across shards.
- **A deployment has a shard id per matching member** in the manifest; members of different shards
  have their own ports and directories.
- The orchestrator's `SeqNumFencedHandoff` (T-0081, a primary and standby) does not take part: the
  fence is a command in `S`'s log.

Built in T-0092 (2026-10-18):
- **The coordinator and the agent meet in etcd.** `InstrumentMigrator` writes the migration record
  (`.../migrations/<id>`) as before; the session process's `MigrationFollower` follows it (SUBSCRIBE
  starts the move, CUT_OVER cuts it over, ABORTED cancels it) and writes the agent's progress beside
  it (`.../migrations-progress/<id>`: state, the copy's source command, head, applied, fence).
  `VenueMigration` gives the migrator that progress as its snapshot provider, event stream and
  cut-over; CATCH_UP and SYNC wait on it, and a lag beyond the abort threshold aborts.
- **One member process per host is a member of every shard** (`market.cluster.shards`, the
  manifest's `matchingShards`): each shard has its own media driver, archive, log, ports
  (`+ 100` per shard) and service thread, and its own instruments, pools and admin processor
  (`MatchingInstrumentsRecipe`).
- **The session's transport to the shards** (`ShardedClusterTransport`) routes each command to its
  instrument's shard and venue-wide ones to every shard; it holds a moving instrument's commands
  from the fence and releases them to the target once the consumer has drained the source's
  stream up to its fence record, so an order's reports from the source come before the target's.
- `MatchingClusterMigrationTest` (in process, two clusters) and `MigrationDuringTradingSystemTest`
  (orchestrated, 200 orders a second): no order lost, rejected or out of order, no fill twice; the
  cut-over takes a few milliseconds, the whole move about 1.5 s; the source's and the target's
  service threads allocate nothing while the instrument is tapped and applied.

### What this means for T-0092

T-0092's criteria 1, 7, 9 and 10 depend on this decision. If it is accepted, they are rebuilt on the
cluster:
- criterion 1: the snapshot and event stream come from the cluster;
- criterion 7: a rolling deploy restarts members;
- criterion 9: migration between shards as above;
- criterion 10: the chaos scenarios kill members.

Criteria 2 and 4 would then be met for the admin broadcast, and replaced for the matching channel.
The user decided (2026-10-16) that this happens inside T-0092: the spike first, then the cluster
build, with one merge at the end.

## The output's identity and the log incarnation (T-0511, ADR 054 step 1)

**Status of this section:** built by T-0511 (#511). It was written as the design before the code,
reviewed (eight rounds of the stand-in, three of Codex), and is kept as written. Where the code
differs, "As built" at the end of the section says how. Busts and corrections were taken out of the
design after Codex's review, into T-0537. The output stays a ring in memory here: recording it on
disk, filling gaps and readers by identity are T-0533. The user's decisions are marked *(user)*.

### What was wrong before (read in the code on 2026-12-02)

- A shard's command numbers and record numbers start again at 1 when its cluster directories are
  emptied, and continue from an old point when a log is restored. Fill ids are
  `(shard, command number, n)` and an `ExecID` is `(shard, record number)`, so both repeat.
- A bust or a correction never goes through the log: the admin handler calls the matching layer's
  admin processor directly. On a cluster only that one member would change. No admin interface makes
  either command today (no REST, FIX or JMX operation builds one). This is T-0537's to change.
- A log or a snapshot of an older release is not told apart from a current one, except by the
  snapshot's version.
- A fill id holds 39 bits of the command number, and a larger number is cut off silently.

### The incarnation

- **A log incarnation is a random 64-bit number, never 0.** The service cannot make it: every member
  must have the same one, and a member's random number is not in the log. So a client proposes it,
  as a log entry (`INCARNATION`, with a random number from the client). The first proposal applied
  sets the shard's incarnation and takes command number 1. A later one changes nothing and takes no
  number. Each is answered with the incarnation that the shard has, so every client learns it
  before its first request.
- **Every cluster client proposes before anything else,** each time it connects. While the shard
  has no incarnation, a numbered request is refused (`NO_INCARNATION`), as a gap is: the client
  proposes and sends it again. An entry that is not numbered and would write output (a book
  refresh) writes nothing then, and its sender asks again. So no record is ever written without an
  incarnation.
- **A fork entry (`FORK`, with a new random number) starts a new incarnation in the same log.** The
  shard keeps its incarnations as a list: each with the first command number that belongs to it,
  and, for a fork, two log positions: the fork entry's, and **the restore boundary,** which the
  fork entry carries: the end of the last entry that the restored log held. They differ, because
  the fork is not the first entry after a restore (a proposal and a fence come before it, and so
  does any request of the window below). The list is in the snapshot. Command and
  record numbers go on, they do not start again. A fork is a numbered request, so a repeat of it
  changes nothing. A fork whose number has the same low 60 bits as one in the list is refused (the
  `ExecID` holds those 60 bits).
- **The fork is sent by an operator's command line,** which can be run again after it was cut off.
  It is a producer of its own (a producer id from its settings, an epoch from the clock as the
  other producers take theirs).
  - **The boundary does not move while the fork is tried.** The service keeps the log position of
    the last client message that wrote an output record, from the log and in its snapshot, and
    the answer to a proposal gives it. A proposal that changes nothing and a fence write no
    record, so every attempt reads the same boundary, until the fork itself is applied. It is the
    end of the restored log's output when the command line is the first to send after the
    restore. The cluster's own entries never reach the service and write no output.
  - **The steps:** a proposal (which gives the shard's incarnation and the boundary), a fence, the
    fork with a new random number and that boundary, and a proposal again. It prints the new
    number before it sends the fork, and the incarnation and boundary at the end.
  - **Run again,** it is given the number that it printed. If the first proposal's answer already
    names that incarnation, the fork was applied, and it only prints the result. If not, it sends
    the fork with the same number and the boundary that the answer gives, which is the one of the
    first attempt. Without the number, a second run after an applied fork would fork again, and
    the operations document says so.
- **The restore procedure:** stop every gateway and consumer of the shard, put the saved
  directories in place on every member, start the members, send the fork, and only then start the
  gateways, with new stores of their own (record numbers go on from the restore point, and a
  gateway's saved positions would be ahead of them, until T-0513 removes those stores).
  **What this does not close:** a request that reaches the restored log before the fork is applied
  under the old incarnation, and can repeat an identity of the lost end of the log. The service
  cannot refuse it: a member cannot know from the log that it was restored, and anything that it
  knows from outside the log would make members disagree on replay. Until the route table names
  each shard's incarnation and gateways send only to that one (ADR 054, decision 9; T-0490 and
  T-0525), this is the operator's procedure, and `RELEASES.md` and the operations document say so.
- **Every member reports its incarnation** (a gauge and the start-up log line), after a restart from
  the log and after a restart from a snapshot.

### The identity of an output record

- **Every log entry that writes output has a command number.** Today a book refresh writes records
  under the last command's number. It now takes the next number, as a command does. So a record's
  count within its command, `n`, starts at 1 with each command and needs no saved state. Nothing
  else reads the command number as a count of producers' requests (acknowledgements, the producers'
  marks, fill ids and the move's tapped numbers were checked). The tests' reference venue numbers
  the same entries, so its fill ids and digests still equal the cluster's.
- **A record's header** is: record number, command number, kind, and now the incarnation, the shard,
  `n` (32 bits), and the log position of its entry. The identity is
  `(incarnation, shard, command number, n)`. The record number stays: it is how a consumer of the
  live stream finds a gap. The position is where the entry ends in the log, which is what the
  cluster gives the service; T-0520's reader, which needs the entry itself, reads back from it.
- **A change of incarnation is a record too** (`OUT_INCARNATION`: the new incarnation, its parent
  or 0, the first command number, the fork's log position, the restore boundary). It is the first
  record of a new log and the record of a fork. Today's readers skip it. T-0533's readers stop on
  it when they are ahead of the restore boundary, not of the fork entry (R4): a reader between the
  two has read output of the lost end of the log, or of the window.
- **A member that replays the log makes the same identities,** since each part comes from the log:
  the incarnation from its entry, the command number and `n` from the order of entries, the position
  from the entry's header. The members' state digest covers the incarnation list.
- **The service thread allocates nothing new for a command.** The header grows by 24 bytes (the
  incarnation 8, the shard 4, `n` 4, the position 8),
  written into the buffer that is there. The longest
  record grows by the same 24 bytes, from 1,024 to 1,048, so the largest book depth and delta that
  the market-data settings allow stay exactly as they are.

### The ids that clients and operators see

- **A trade's identity is its incarnation and its 64-bit number** *(user, 2026-12-01)*. The number
  is the fill id of today, unchanged. The matching engine knows no incarnation: a fill's
  incarnation is that of the record that reports it, which the output's header carries. A
  market-data trade print is a new fill too, so market data takes its record's incarnation.
  - **FIX text fields:** 22 characters, the incarnation (11) then the number (11), each as an
    unsigned number in the URL-safe 64-character alphabet, most significant first. Two are equal
    only if both parts are. The fields are those that carry a book trade's id today, and no tag is
    added to a message: on an `ExecutionReport`, `TradeReportID` (571) in FIX 4.4 and `TrdMatchID`
    (880) in FIX 5.0 SP2. On the drop copy's trade capture report, `TrdMatchID` (880). On a trade
    print, `MDEntryID` (278). **The same trade has the same text on all of them:** the drop copy
    takes the incarnation from the fill's event, as order entry does. A trade capture report's
    `TradeReportID` (571) is the drop copy's counter and does not change.
  - **FIXP order entry and SBE market data** keep the 64-bit number and add a 64-bit incarnation
    field beside it, in a new version of each schema (order entry 2, market data 4).
  - **Plugins** get the incarnation beside each trade id (`market-plugin-api`, a major version by
    ADR 051's rule, since the views gain methods without defaults).
- **`ExecID` (17) is 20 characters on every protocol** *(user, 2026-12-01)*, in the same alphabet:
  10 characters for the low 60 bits of the incarnation, then 10 for the shard (4 bits) and the
  record number (56 bits). The same record gives the same `ExecID` in every process and after
  every restart, because the record number is the same on every member and in the snapshot. The
  record number and `(command number, n)` name the same record. A shard writes 2^56 records in
  more than 2,000 years at a million a second. *Changed from the first design* (9 and 11
  characters over the 64-bit value of today), and in review from the command number and `n`: with
  the record number, no limit on commands or on records in a command applies to it.
- **Two logs never share an `ExecID` because their incarnations are random,** not because of a
  check: record numbers overlap between logs, so the 60 bits must differ. For a shard that has had
  `k` incarnations, the chance that two share them is about `k² / 2^61`. The fork's check against
  the list is an extra, and it does not see an incarnation that a restore removed from the list,
  or one of emptied directories. A history that outlives a restore would be a store outside the
  log, which this design does not add.
- **Counter-issued `ExecID`s** (an order status, a suspended order's report) stay decimal numbers of
  at most 19 digits, so they never equal a 20-character one. Rejects still write `0`.
- **The fill id's 39 bits are enforced** *(user, 2026-12-02: "Enforce here, widen later")*. A gauge
  shows how much of the range a shard has used, and the member warns from a set share of it on.
  **Past the limit nothing reaches the matching engine,** on every member, so no fill is made and
  no trade number repeats. The shard's book is frozen, and every request is still answered:
  - A matching command is a done request. It takes a command number (the header's is 64 bits) and
    is not dispatched. Its sender gets an answer as a record, of the two kinds that an instrument's
    processor makes today: a reject for a new order, and a refused request for a cancel or a
    replace. **The service builds it from the command,** in an event that it allocates once, since
    the processor never sees the command (today a shard drops a command that it cannot take, for a
    moving or retired instrument, with only a log line, which would leave the order unanswered).
    The reason is a new refusal reason, which the session layer maps to a text on each protocol,
    and the new-order reject, which carries no reason today, carries it. A mass cancel reaches
    matching as single cancels, so each is refused in this way.
  - A command that no client sent (a phase change, a kill switch, the end-of-day cut, from the
    admin, the scheduler or end of day) is acknowledged `EXHAUSTED`, and the member logs an error.
  - **A move into the shard goes on,** every step of it. The source's commands are applied to the
    arriving copy with the output muted and the bust index off, as today, so the fill ids that
    they take under this shard's command numbers are never in a record, a report or the index: the
    source reported those fills under its own ids. Refusing a step would be worse: after the
    source's fence the instrument would trade on neither shard, and its held orders would never be
    answered. Once it is activated, the instrument is frozen with the rest of the shard, and every
    request for it is answered as above.
  - A fence, a fork and a book refresh go on: none makes a fill id.
  - Every one of these advances its producer's mark, so no client sends it again for ever.

  Only new directories take such a shard on. T-0535 widens the number.
- **Where the event has no incarnation** (Topology A, and Topologies B and C until step 9 retires
  them), every id stays as it is today. RFQ's ids change with RFQ's own log (step 7, T-0310).
- **Audit, the event feed, Kafka and settlement keep the 64-bit numbers** until step 6 (T-0524).

### Busts and corrections: not here

Busts and corrections through the log were in this design until Codex's review of it, and are now
T-0537 *(user, 2026-12-02: "Move busts to their own task")*, with what the reviews found: the log
entry, the check of the trade's incarnation, an outcome that survives a resend, and `ExecRefID`
(19), which Feature 022's rule TB-8 requires to be the original report's `ExecID`. Nothing of them
changes here. On a cluster no bust or correction can be made until then, as today, so no report
with an `ExecRefID` is sent there. The collar change's sender is T-0534.

### Old data

- **A member's cluster directory has a format marker,** a small file that this release writes into
  an empty directory. A member whose directory has contents and no marker, or another format's
  marker, does not start, and says that the directory is of another release. This is how a log of
  `master` is refused: before the cluster replays one entry of it. The member checks and writes the
  marker before it starts the cluster's own processes, which write their files into the same
  directory. A start that is asked to empty the directory (the tests' fresh start) empties it at
  that point, and then writes the marker. A member that is replaced with an empty directory writes
  its marker and catches up from the others.
- **A cluster never mixes releases.** The marker does not catch a member of this release that joins
  members of `master`: it would refuse entries that they apply. The upgrade stops every member
  first, and `RELEASES.md` says so.
- **A snapshot of an earlier version is refused** at start (versions 2 and 3 were read until now).
  The service's snapshot has a new version, since the incarnation list changes it. The venue
  snapshot inside it does not change, so the saved snapshots of Topologies B and C are still read.
- **Every ingress message and output record also carries the format version** (in the high byte of
  its kind). An entry of another version, from a client of another release, is refused on every
  member with an outcome that says so (`WRONG_VERSION`), is counted, and changes nothing. It never
  stops a member: an entry that is in the log is replayed at every start. A client of
  this release stops sending on `WRONG_VERSION` and reports an error.
- **A client of another release is refused when it connects,** before anything of it reaches the
  log. A client gives its format version as its credentials when it opens its cluster session, and
  the leader refuses a session with other credentials or none, as a failed authentication. A
  client of `master` gives none, so its connection fails with that error, on every attempt, and
  writes no entry. This is what such a client sees: it does not read this release's
  acknowledgements, and without the refusal it would send its window of requests again and again,
  each one an entry in every member's log. The refusal of an entry (above) stays for what is in a
  log already. The members' output records need no such step: a reader skips a record of another
  version. A reader skips a record
  of a kind that it does not know.
- `RELEASES.md` says that the upgrade needs a stop of every member and new cluster directories
  (the review's section 9), and names the other caller-visible changes: the `ExecID` and trade-id
  forms, the plugin API's major version, and the new versions of the two SBE schemas.

### Tests that the acceptance list asks for

A test that says "changes nothing" compares the books and the bust index (the canonical digest of
the venue), not the service's whole digest, which also holds the producers' marks and the command
and record numbers. Those are asserted by themselves.

| Box | Test |
|---|---|
| 1 | Three members: the same incarnation on each, after one restarts from the log and after one restarts from a snapshot. A second proposal changes nothing. A request before any proposal is refused and applied after one |
| 2 | Two members' records compared field by field after a workload with a book refresh. A member that replays makes the same identities and positions |
| 3 | A new log after emptied directories, and a restored log forked by the procedure: the `ExecID`s and trade ids of the earlier log and of the later one share no member. The fork's record carries a restore boundary that is the end of the restored log's output, below the fork entry's position. The command line cut off after its first proposal, and again after its fork, and run again each time, gives one fork with that same boundary. One fill's trade id is the same text on its `ExecutionReport`, on the drop copy's trade capture report and on its trade print |
| 4 | The allocation gate on the service thread, and `MatchingClusterLatencyBenchmark` as T-0519 ran it |
| 5 | A cluster directory and a snapshot written by `master` (kept as test resources): the member does not start, with the message. A client that gives no format version, as a client of `master` does, cannot open a session, and the log does not grow. An entry of version 0 applied by the service is refused and the venue does not change. A client of this release that is answered `WRONG_VERSION` reports the error and sends nothing more. A mix of releases is named in `RELEASES.md`, not tested. A shard started near the fill id's limit: a new order past it is rejected to its client with the reason, a cancel is refused with it, the venue does not change, the producer's mark and the command number advance, and no request is sent again. A move into such a shard completes, no record of the target carries a fill id made past the limit, and an order for the arrived instrument is rejected with the reason |

### As built

- **The format marker is in the member's base directory,** the file `market-cluster-format`, beside
  the `cluster` and `archive` directories that the cluster writes. A fresh start deletes those two
  and not the marker, so the member only writes it again. A directory is of another release if
  either of the two has contents and the marker is missing, or names another format.
- **A fork that is refused** (its number is 0, or has the low 60 bits of an incarnation of the log)
  is acknowledged `REFUSED`: done, and nothing changed.
- **Market data is told each shard's incarnation in line with its trades:** before a shard's first
  record and whenever the incarnation of its records changes. A trade print's id is made with the
  incarnation that was told last for the shard that the trade's number names.
- **A test that says "changes nothing" compares the venue's snapshot written at a fixed command
  number.** The canonical digest holds the command number, so it changes with every command.
- **A member reports** three gauges for each shard (the share of the fill id's command numbers
  used, the count of the log's incarnations, the requests of another format refused), and its
  incarnation in its log lines: at start, when it is set, and at a fork. It warns once at 90% of
  the fill id's range.
- **The reject past the fill id's range** carries the text "Order rejected: the matching shard
  takes no more orders (command range used up)", and the refusal of a cancel or a replace
  "Request refused: the matching shard takes no more requests (command range used up)".
- **An `ExecID`'s record number is 48 bits today,** in a field of 56: the session layer still takes
  it from the stream id of ADR 043, which holds 48 (2^48 records are about nine years at a million a
  second). The field is filled whole when the session journal goes (T-0513).
- **Measured** on the development laptop, against `master` run in turn with it
  ([`performance-targets.md`](../performance-targets.md), "The output's identity and the log
  incarnation"): 2 to 3 µs more at p50 at 5,000 orders a second on the matching hop, no cost shown
  at p99 or p99.9 (the runs overlap), and no allocation added for a command on the service thread.
- **Not built here, and named in the design:** the route table's guard for the window between a
  restore and its fork (T-0490, T-0525).

## Alternatives considered

- **A sequencer process (ADR-010 as designed).** One process orders and journals the shard's
  commands and publishes one stream to the matching replicas, with a passive standby fenced by a
  lease. A correct design with a different guarantee: a machine crash may lose the commands the
  standby had not received (the accepted RPO), where the cluster commits on a majority. It needs
  single-writer active-passive replication and fencing for the sequencer, a catch-up protocol for
  replicas, and the same determinism, request identity, output stream and snapshot work. The
  fall-back if the spike fails on latency.
- **The matching leader as the sequencer, by hand.** Sessions send to the lease holder; the leader
  streams its ordered inputs to the standbys. No extra hop on the order path, but it is replication
  and leader election written from scratch, the thing Aeron Cluster provides.
- **Snapshot catch-up on the present channel.** Fixes a restarted replica's empty state but not the
  ordering: replicas can still diverge. Rejected.
- **Other consensus libraries (Apache Ratis, SOFAJRaft) or a replicated broker (Kafka).** Not on the
  venue's transport, higher latency and allocation per message; rejected for the order path.
- **Chronicle Queue Enterprise replication.** Commercial; replicates a queue but gives no leader
  election or deterministic-service model. Not pursued.

## Decided questions (2026-10-16)

1. **Topology C** becomes three full venue hosts, one member each (item 6). No two-host variant.
2. **One cluster per shard**, each with its own log, leader and members; fill ids gain shard bits
   before a second shard exists (item 2).
3. **The output stream** is leader-written, numbered and archived, read by every consumer, and
   carries the event and book-change logs for ADR-037 (item 3). Not multicast egress.
4. **Open-source Aeron only**; no Premium feature (see "Operations"). Whether 1.51.0 can transfer
   leadership stays a spike question.
5. **Market data** reads the output stream, with an etcd lease between its primary and standby
   (item 3). **Superseded by [ADR 042](042-scaled-out-market-data.md)** (2026-10-20, T-0266): the
   market-data layer reads the output stream as N active processes on slots with warm spares, no
   lease.

The spike remains the adoption gate.

## References

- [ADR-009](009-rfq-design.md) — RFQ, out of this ADR's scope
- [ADR-010](010-sequencer.md) — the sequencer layer (superseded in part if accepted)
- [ADR-022](022-orderid-uniqueness-across-restart.md) — venue-unique order ids
- [ADR-026](026-production-orchestration.md), [ADR-027](027-multi-machine-deployment-topology.md),
  [ADR-028](028-instrument-migration.md) — orchestration, topologies, migration
- [ADR-037](037-market-event-feed.md) — the event feed's sources
- [ADR-040](040-scheduled-tasks.md) — timers send commands; the scheduler's boundaries
- T-0092 (#92) — the findings; `TopologyCSystemTest`, `TopologyDSystemTest`, `FailoverRtoSystemTest`,
  `RollingDeploySystemTest`
- `docs/system-design/system/performance-targets.md` §4, §4.9 and §5 — latency, recovery and
  throughput SLOs
- Aeron: [Cluster overview](https://aeron.io/docs/aeron-cluster/overview/),
  [cluster timers](https://aeron.io/docs/aeron-cluster/cluster-timers/),
  [Cluster tutorial](https://github.com/aeron-io/aeron/wiki/Cluster-Tutorial),
  [Premium Cluster Standby](https://aeron.io/premium-docs/aeron-cluster-standby/standby-overview.html)
