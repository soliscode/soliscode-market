# ADR 041 — The matching layer runs as an Aeron Cluster service: one replicated, sequenced command log per shard

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the output: its identity with a log incarnation is built (step 1, T-0511: "The output's identity and the log incarnation", below), and so is its recording on disk (T-0533: "The output on disk", below). It also changes the live move, which is replaced by a move at rest (step 8, T-0525), and snapshots outside trading hours, which a venue that runs 24/7 does not have (T-0521). Until each merges, this ADR describes the venue as it is.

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

   *As built:* the leader's archive never recorded the stream. Since T-0533 every member records
   every output record in its own archive, off the matching thread ("The output on disk", below).
   The live stream, the ring and the replays that consumers ask the leader for are as described
   here, and consumers still read the live stream; they move to the recording in T-0513 and T-0524.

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

## The output on disk (T-0533, ADR 054 step 1, second half)

**Status of this section:** built by T-0533 (#533). It was written as the design before the code,
reviewed (seven rounds of the stand-in, three of Codex), and is kept as written. Where the code
differs, "As built" at the end of the section says how. The user's decisions are marked *(user)*.

### What is wrong today (read in the code on 2026-12-02)

- A member keeps its last output records in a ring in memory (`market.cluster.output-ring`, 32,768
  records). The leader offers each record once to the output publication and drops it if the offer
  fails. A consumer asks for a replay from the ring. A record that the ring no longer holds is lost
  to it.
- Nothing records the output. Item 3 of the decision says that the leader's archive records it;
  that was never built.
- Nothing prunes a member's log or its snapshots. They grow without end.

### One recording for each member, with no gap in it

- **Each member records every output record** in its own archive, the one that holds its log and
  its snapshots. The recording is one Aeron recording of a local stream (`aeron:ipc`, stream 4200).
  Its channel carries an alias that names the log's first incarnation, which a fork never changes:
  `market-output-<the incarnation, 16 hex digits>`.
- **The recording holds the records in order, each once, with none missing between two.** A gap is
  never written: when the service cannot give a record to the recording, nothing after it is
  written until that record is. So "the end of the recording" and "where the recording has no gap"
  are the same point, and a reader reads one recording from front to back.
- **A recording holds only what its member's log makes.** Every member's recording of a shard is
  the same sequence of bytes from its first record on. A recording that holds a record that the
  log does not make (the end of a lost log, after a restore that did not replace the archive with
  the log) is refused, below.
- **Records are the bytes of today's output records,** with the identity of T-0511 in each header.
  The format of a record does not change.

### The service never waits

- **The service offers a record to the recording's publication and does not wait.** The archive
  writes it to disk on its own thread. The service keeps the number of the next record that the
  recording needs. If an offer fails (the archive is behind, or not connected), the service keeps
  that number and goes on. Between entries it offers the records that it owes from its ring, at
  most 256 at a time, again without waiting.
- **A gap begins when the ring no longer holds the next record that the recording needs.** The
  service then gives the publication up, in one step, and writes nothing more to the recording. It
  does no other work for it until it is handed a publication again.
- **On the service thread this adds,** for each record: one comparison and one offer while it
  records; one read of a shared field while it does not. No allocation.
- The leader's output publication, its ring and its replays are as they were. The session
  processes and market data read as today; they move to the recording in T-0513 and T-0524.

### The recorder: a thread of the member, outside the service

Each member runs one recorder thread. It owns the recording and the publication, and lends the
publication to the service.

- **At the member's start** it waits for the service to know the log's first incarnation (from the
  snapshot, or from the log's first entry). Then it looks for the output recording in the archive.
  - None: it starts one.
  - One, of this log: it reads the last record of it, and extends the recording from its end.
  - One of another log, or more than one: the member stops (below, "Old data").
- **It hands the service the publication with the number of the next record to write.** The service
  takes it when it reaches that number, or at once if its ring still holds that record. A member
  that restarts replays its log from a snapshot and makes again records that the recording has: the
  service skips those, by their number.
- **When the service gives the publication up,** or cannot take it because its ring is already past
  the record, the recorder fills the gap (next section), and offers the publication again.
- **The last record of the recording is checked before anything is written after it.** The
  recorder reads it from disk and gives its identity with the publication. When the service makes
  the record with that number, it compares the identity (incarnation, command number, count, log
  position). If they differ, the recording holds something that this log did not make: the service
  does not take the publication, nothing is appended, and the recording is refused ("Old data").
  When the service is already past that number, the filler makes the check (next section).
- **The end of a lost log is also told by its number,** so that such a recording is refused
  before trading starts again and not when the restored log reaches that number, which can be
  hours later. The log's list of incarnations now also holds, for each fork, the number of the
  fork's record (it is in the snapshot, whose version changes). In a recording that this log
  made, every record numbered as a fork's record or higher is of that fork's incarnation or a
  later one. So a last record of an incarnation that the log has forked from, numbered as that
  fork's record or higher, is one that the restored log never made, and the recording is refused.
  The service makes this check in two places: when it is offered the publication, against the
  forks that it has applied, and when it applies a fork while it holds or is offered the
  publication. So the order of the two does not matter: a recorder that is slow to open the
  archive, with the fork applied meanwhile, gets the refusal when it offers.
- **A last record with a lower number than the fork's is one that the log has made,** so its
  identity can be compared at once, with no new output: by the service when it makes that number
  in its start's replay, from the service's ring when the ring holds that record, and by the
  filler in every other case. The service takes a publication from its ring only when the ring
  holds the recording's last record too, so that it is compared. Only a recording that is ahead
  of a log with no fork after it waits, and it is not reported as checked.
- **The restore procedure waits for it.** A member reports, in a gauge of its own, that its
  recording's last record has passed the comparison of its identity (whatever a fill is doing).
  After the fork, the operator starts the gateways when the shard has a leader and every member that is up reports
  both the fork's incarnation (T-0511's gauge and log line) and this check: a member that has not
  applied the fork yet has not made the check against it. A member that is down or slow is not
  waited for: it makes the check when it offers its recording, and stops itself if
  the recording fails it.
- **A service that starts from a snapshot taken exactly at the recording's last record** (a member
  stopped in order takes one) never makes that record. It compares the record's number,
  incarnation and log position with the snapshot's record number, its incarnation and its
  position of the last entry that wrote output. (The number matters: one entry can write several
  records with one position, and a recording can end among them.) If they are equal it takes the publication at once, so a planned restart needs no fill.
  The command number and the count are not in the snapshot, so this is weaker than the full
  comparison; a difference, or a snapshot that is not at that record, goes to the filler.
- **Nothing is pruned while the last record is not checked.**
- **The recorder also checks that the last record on disk is whole and of this format:** the archive
  does not sync by default, and a torn last frame can survive a power loss. A torn end is cut off
  (`truncateRecording` to the last whole record) before the recording is extended.
- **One owner of the publication at a time.** One atomic state says who owns it: the recorder,
  offered to the service with a number, the service, declined by the service, or asked back by the
  recorder. The service moves "offered" to "the service" or to "declined", and "asked back" to
  "the recorder", each with one compare-and-set. The recorder writes only in "the recorder" state,
  and the service offers only in "the service" state. Each move also makes the publication's own
  fields visible to the other thread.
- **If the archive stops the recording** while the service owns the publication (an I/O error, a
  full disk), the recorder sees it (the recording is no longer active), asks the publication back,
  closes it, and extends the recording from its end on disk with a new publication, taking the
  next number from the last record on disk. It tries again after a pause while that fails.

### Filling a gap

- **The recorder fills a gap by applying the log again, outside the service.** It runs a second
  service of the shard in the member's process: the same service class with its own output stream
  and its own venue, and with no cluster behind it (no role file, no output publication, no
  acknowledgements). It loads the member's newest snapshot that was taken before the last
  record of the recording (so that it makes that record again, for the check below), starts the venue as a member's start does, and applies the member's
  recorded log from that snapshot's position, with the log's own timestamps and positions. A
  record depends on nothing else (checked in the code: the snapshot holds the producers' marks,
  the incarnations, the moves, the collar and the three numbers; timers, role changes, replay
  requests and digests write no record). It writes the records that the recording lacks to the
  publication, and here it waits when the archive is behind.
- **The second venue is built as the member's own is,** by one factory that the member is given
  for both: the same settings and pools, the same market-data wiring (without it no market-data
  record is made, and every later number differs). It shares nothing with the live venue: not its
  instruments, its forwarders, its event or book-change writers, or its meters.
- **It checks itself against the recording before it writes.** It makes again the records from
  the snapshot's number to the recording's end. It compares the last one, byte for byte, with the
  last record on disk. If they differ, nothing is written and the recording is refused ("Old
  data"): the recording holds what the log did not make, or the second venue is not built as the
  first was, and the filler cannot tell which. Trying again would give the same result.
- **It replays only what is committed.** Each replay of the log has a start and a length: from
  the filler's position to the position that the service has applied, which is committed. It asks
  for the next stretch as the service moves on. A member's log recording can hold entries past
  that point that an election later cuts off; an open-ended replay could deliver them. A replay
  that ends early (the consensus module stops the replays of the log at an election) is asked for
  again from the filler's position.
- **Handing back.** When the filler has reached that point, the recorder offers the publication to
  the service again, with the next number. The service takes it if its ring still holds that
  record, or if it is the next record that the service will make (the filler has caught up and
  nothing is owed, as when trading is idle). It declines only when the record is already gone
  from its ring. If so, the filler goes on from where it is, and tries again. Under a load that the
  filler cannot overtake, it stays the writer of the recording: the recording is then behind, and
  still whole.
- **With no snapshot before the recording's last record,** the filler starts from the beginning
  of the log, if the member has it from position 0.
- **A new recording on a member that has neither** (a member seeded with snapshots and a pruned
  log) starts at the first record after the oldest snapshot from which the member's log can be
  applied without a break: the oldest whose position is at or after the start of the log that the
  member has. Older snapshots can be there, since they are not removed, and nothing can be made
  from them. A reader that asks such a member for an earlier record is told that the member does
  not have it.
- **The cost:** a second venue's memory while a gap is filled, and the time to apply the log from
  the snapshot. Both are outside the service thread. The second venue is released after the hand
  back. A member's heap must hold two venues; `RELEASES.md` and `settings.md` say so. No check of
  free memory is made before a fill: the member has no reliable measure of a venue's size.
- **The archive's threads.** The archive records the log, and commit waits for that. The output
  recording, the filler's replays and a reader's replay run on the same archive thread
  (`ArchiveThreadingMode.SHARED`). What a fill and a reader's scan cost in acknowledgement latency
  is measured ("What is measured"), and the archive's threading, or a limit on replays, is decided
  from the result, with the user.
- **If a fill fails** (the snapshot or the log cannot be read), the recorder logs the error, reports
  it in a gauge, and tries again after a pause. The member goes on matching. Nothing is pruned
  meanwhile.

### What a member keeps *(user, 2026-12-02: "Pin until filled")*

- **A member keeps the newest snapshot taken before the last record of its recording, and its
  whole log from that snapshot on.** This is what the filler needs for the earliest gap, since a
  gap begins at the end of the recording, and the filler makes the last record again to check
  itself. (The user's words were "at or before the end"; "before the last record" keeps a little
  more.) A later snapshot cannot make a missing record again
  (Codex's finding on T-0514).
- **Pruning removes log only before that snapshot's position,** in whole segment files. It reads
  the end of the recording from disk (not what the service has offered), reads each snapshot's
  record number from the snapshot, and picks the snapshot. If there is none, it removes nothing.
- **Pruning counts only output that is forced to disk.** The archive does not sync by default, so
  a record that can be read back can still be lost with the machine's power, and the recording
  would then end before the snapshot that pruning chose. Before it picks the snapshot, the
  recorder forces to disk the recording's segment files, up to the last record that it read, the
  segment files of the snapshot that it picks, the cluster's recording log, which names that
  snapshot, the archive's catalog, which names both recordings, and the archive's directory, which
  names their segment files (`FileChannel.force` on each, on the recorder's thread). A power loss
  at this point is not tested: no test here can cut the power. The removal itself is not forced
  afterwards: if a power loss undoes it, the log only starts earlier than it needs to, and nothing
  is replayed from before the pinned snapshot. Only then does it remove
  log: a snapshot that was torn by a power loss after the log before it was removed could not be
  replaced by an older one.
- **Nothing is given up.** While a gap is not filled, the snapshot before it and the log after it
  stay, and the disk grows. Two gauges report it: the bytes of log kept before the newest
  snapshot, and how long the recording has been without the publication in the service's hands.
- **Pruning is off unless it is set** *(user, 2026-12-02: "Off by default")*:
  `market.cluster.log-prune-interval`, a duration, empty by default. With it set, the recorder
  prunes at that interval.
  - **The consequences of pruning:** a member that is replaced with an empty directory catches up
    today by taking the whole log from the others. Once they have pruned, it cannot. The same
    holds for a follower that was down, or cut off, while the leader pruned past the follower's
    position: it never catches up, and the shard runs on two members. And an operator can no
    longer fall back to a snapshot older than the pinned one. Such a member must be seeded with a
    copy of a member's snapshots and log. That procedure is not built, and whether Aeron 1.51 can
    do it alone is not verified. A prune is not bounded by the other members' positions.
    `RELEASES.md` and `settings.md` say all of this.
- **Old snapshots are not removed.** Aeron's recording log has no public call that drops a snapshot
  entry while the member runs. They are small beside the log.
- **The recording itself is not pruned here.** R8's "output is kept for a set time" needs a
  setting and the readers that depend on it; it is with the consumers' move (T-0524).

### Reading by identity

- **A reader** connects to one member's archive, finds the output recording by its stream and
  alias, and replays it. It is a class of `market-cluster`. No consumer of the venue uses it yet
  (T-0513, T-0524).
- **A reader's place is a record's identity:** the incarnation, the shard, the command number and
  the count, with the record's number and the log position of its entry, all from the record's
  header, and the log's first incarnation, from the recording's alias. A place of a log with
  another first incarnation is refused at once ("not of this log"). A reader starts after a given identity, or at the recording's first record.
- **To find its place,** the reader reads the recording from its start and skips to the record
  with that identity. This costs a read of the recording up to that place. An index is left to
  the tasks that move consumers.
- **It checks what it delivers:** each record's number is the last one's plus one, a fork's
  record too, and its incarnation is the last one's, or the record is a fork's whose parent is the
  last one's incarnation. Anything else stops the reader with an error; it is never delivered.
- **Ahead of a fork (R4),** as T-0511's text has it: at a fork's record, the reader's last record
  (delivered, or the place that it was started after) must be of the fork's parent incarnation
  and have a log position at or before the fork's restore boundary. If not, the reader stops with
  an error that names the fork and its boundary: it has read output of the lost end of the log,
  or of the window between the restore and the fork. This holds while it delivers and while it
  looks for its place, and also when the place is found in the recording: a record of the window
  is in the recording, and a place there still stops at the fork. If the scan passes the fork
  that follows the place's incarnation and has not found the place, the reader stops in the same
  way. An operator decides what to do with the consumer, and starts it again at or after the
  fork's record.
- **A record with the place's number and another identity,** in the place's own incarnation, stops
  the reader with an error: the two recordings disagree.
- **Behind the recording (R8).** A reader that asks for a record with a lower number than the
  recording's first stops with an error that says so.
- **Not yet in the recording.** A reader waits when the scan reaches the recording's end and has
  not passed the place: the place is past the end in the recording's present incarnation, or is
  of a fork that this member has not recorded yet (the first incarnation is the same, so it is
  this log). This member's recording may be behind the one that the reader read before.
  Accepted: after two restores, the second from a save older than the first fork, a place of the
  incarnation that the second restore removed waits without end. The reader reports that it is
  waiting and for which place.

### Old data

- **The directory marker's format changes,** so a member does not start on directories written by
  `master` before this task, and says so. They hold a log whose output was never recorded. The
  marker gets a version of its own (it was the protocol's format version, which does not change
  here: a record's and a request's bytes are as T-0511 left them).
- **A recording of another log is refused.** Once the service knows its log's first incarnation,
  during the start's replay: an output recording whose alias names another, or more than one
  output recording, stops the member, with an error that names both.
- **A recording that holds what the log did not make is refused** (the check of the last record,
  above): after a restore that put back the log and not the archive's recording with it, or a
  copy taken while the member ran. The member stops, with an error that says to restore the
  member's whole directory from a copy taken while it was stopped. The restore procedure of
  T-0511 already puts the saved directories in place whole; the operations text now says that
  the copy is taken from a stopped member. **What this does not close** is T-0511's window: a
  request applied to a restored log before its fork can repeat an identity of the lost end, and
  the check compares identities.
- **Nothing is appended to a refused recording.** Once the member is down, a reader does not get
  it from this member. **Before that, it can:** the archive starts with the member and serves any
  recording, and the checks come only when the service knows its log. So the restore procedure
  starts the readers as it starts the gateways, after the gate above. A reader that reads a
  member's recording during a restore, against the procedure, can get the end of a lost log; it
  is then in R4's case, as a reader that read those records before the restore is, and its next
  start says so. A reader cannot tell by itself: such records are numbered and formed as any.
  When consumers move to the recording (T-0513, T-0524), a reader should find a member's
  recording only once the member's check has passed; that is designed there.
- **"The member stops" means that this shard's member is closed: its
  service, consensus module, archive and driver. The process goes on, since it can hold a member
  of other shards, and reports the stopped member (the state gauge, an error in the log). A
  restore that left such a recording on every member stops them all at the fork: the shard has no
  majority until the directories are put right, and the operations text says so.
- **A reader refuses** a record of another format version (as today's reader skips it; here it
  stops, since a skipped record would be a gap).

### What is measured

- `MatchingClusterLatencyBenchmark`, as T-0519 and T-0511 ran it, against `master` in turn.
- The allocation gate on the service thread.
- The recorder's lag: the publication's position less the archive's recorded position, sampled
  through the run (T-0519 did not read it).
- Acknowledgement latency (p50, p99, p99.9) while the leader fills a gap, and while a reader
  scans the leader's recording from its start, against the same run without them.

### Gauges, for each shard

| Gauge | What |
|---|---|
| `matching.cluster.output.recording.lag-bytes` | the publication's position less the recorded position |
| `matching.cluster.output.recording.behind` | records that the service has made and the recording lacks |
| `matching.cluster.output.recording.state` | 0 the service writes it, 1 a gap is being filled, 2 a fill or an extension failed and is tried again, 3 refused (the member is stopping) |
| `matching.cluster.output.recording.checked` | 1 once the recording's last record has been compared with this log's, 0 before |
| `matching.cluster.output.recording.fills` | gaps filled since start |
| `matching.cluster.output.recording.unfilled-seconds` | how long the current gap has lasted, 0 with none |
| `matching.cluster.log.kept-before-snapshot-bytes` | log kept before the newest snapshot (what a gap, or no pruning, holds) |

### Tests that the acceptance list asks for

| Box | Test |
|---|---|
| 1 | Three members: each member's recording holds every record, equal byte for byte to the others'. The recorder stalled (a subscriber of the local stream that does not read): acknowledgements go on, the gap is filled after the stall, and the recording is whole. The recorder thread itself held, in a fill and in a hand back: acknowledgements go on |
| 2 | A record made by the filler equals the service's own, byte for byte, market data included. A leader change during a fill: the recording is whole and equal to the others'. Pruning with a gap open removes nothing past the snapshot before the gap; with none, it removes up to the newest covered snapshot. A member restarted after a prune starts and records |
| 3 | A fork applied while the recorder's start is held: the recording with a lost end is refused when the recorder offers. A record written between a restore's first proposal and its fork: the recording is not refused at the fork. A recording that ends a few records past the restored log's end, with the fork's record numbered below its last: refused at the fork. A recording that ends in the middle of an entry's records, and a snapshot after it: the gap is filled, the shortcut is not taken. A member seeded with an old snapshot, a later snapshot and a log that starts between them: the recording starts after the later one. A snapshot, then a lost record (a ring of a few records and a stalled recorder), then another snapshot and a prune: the gap is filled from the first snapshot, and the recording is whole |
| 4 | A reader started after an identity gets the records that follow, from another member too. A reader whose place is past a restore boundary stops at the fork, naming it, when the place is in the recording (a record of the window) and when it is not. A place of another log stops it; a place of a fork not yet recorded waits. A reader behind the recording's start stops. A record out of order stops it |
| 5 | The allocation gate, the benchmark, and the lag |
| 6 | A directory with `master`'s marker: the member does not start. An output recording of another log: the member stops and nothing is appended. A recording whose last record the log does not make: the member stops and nothing is appended, at the fork when one is applied, and the process's other shard goes on. A recording stopped by the archive under the service is extended and whole |

### As built

- **The publication is taken between entries.** The service answers an offer of the publication
  when it next makes a record, or in its background work when it is idle. The records that it owes
  go to the recording from the ring in the background work, at most 256 a turn.
- **The comparison is of the whole record,** byte for byte, in the service (against its ring) as in
  the filler. The design asked for the identity; the bytes hold it.
- **The state gauge is 1 from the member's start** until the service first writes the recording.
- **A reader stops, with "not of this log", when the recording holds a record with its place's
  number in another incarnation** that no fork leads to from the place's. The design had accepted
  that such a reader waits without end (two restores, the second from before the first fork); it
  does not wait.
- **Pruning runs only while the service writes the recording,** at the interval or when asked
  (`OutputRecorder.pruneNow`). While a gap is being filled, nothing is pruned.
- **`OutputRecorder.fillNow`** makes a member fill its recording from the log as after a gap. It is
  there to measure what a fill costs, and the latency benchmark uses it.
- **What a replay's handler throws is carried out of the poll by hand.** Aeron's `Image.poll`
  catches an exception of a fragment handler, gives it to the client's error handler, and reads
  on (found by Codex's review of the branch, and confirmed in Aeron 1.51's code). So the recorder's
  replays and the reader keep the exception, deliver nothing more, and throw it when the poll
  returns: a filler's mismatch refuses the recording, and a reader that has stopped stays stopped
  and says so at every call.
- **A recording can end with term padding** (the stream rolled its term and no record followed).
  It is read to its end, and the padding is cut off before the recording is extended.
- **While the filler waits for the archive** it checks that the recording is still active; if the
  archive stopped it, the recorder opens and extends the recording again.
- **A prune that fails** (the archive refuses it, a file cannot be forced) is counted and logged,
  and the service goes on writing the recording.
- **A refused member is closed on a thread of its own,** and keeps the reason
  (`MatchingClusterMember.stoppedBecause`). The state gauge stays at 3, and the member's `role`
  file says `STOPPED`: the process is still up, and the file would otherwise go on saying
  `LEADER` for a member that led.
- **"A whole record" is checked by its length, not by its bytes.** The end scan and the reader take
  a frame as a record when it has this format's version, a kind that this release writes, a number,
  and the shortest body of its kind. A frame of the right length with wrong bytes (what a torn
  write leaves) is not told from a record: only a checksum in each record could tell it, and the
  record format has none. Codex asked for market-data records to be checked by subtype and entry
  count; that was answered and not built *(user, 2026-12-02)*.
- **The second venue in `market-app`** is built from the recipe that builds the shard's own
  (`MatchingInstrumentsRecipe.replica`), without meters. Where the recipe's processors write to an
  event log, a book-change log or an event journal, there is no second venue (it would write to
  them too): a gap is then not filled, the state gauge is 2, and the member's log says why. A
  matching cluster member has none of the three today.
- **A member's settings for tests:** the term length of the recording's stream and of the cluster's
  log can be made small (`MatchingClusterMember.Recording`), so that a test can stall a recorder
  and prune a short log. The venue uses 16 MiB and 64 MiB.
- **Not tested:** a power loss around a prune (no test here can cut the power); a follower that
  was down while the leader pruned; a member seeded with a snapshot and a pruned log, beyond the
  choice of the snapshot that it starts from; a torn last frame written by a real power loss (the
  test appends bytes that are not a record). "The process's other shard goes on" is tested as the
  other members in the same process.
- **Measured** on the development laptop, against `master` run in turn with it
  ([`performance-targets.md`](../performance-targets.md), "The output on disk"): recording the
  output shows no cost at any percentile at 1,000 or 5,000 orders a second (the runs overlap), and
  adds no allocation for a command on the service thread. The recorder's lag had a mean of 1 to 14
  bytes and a highest sample of 1.5 KB in a plain run. A fill on the leader every 2 seconds costs 1
  to 3 µs at p50. One reader that replays the leader's recording and follows it costs about 23 µs
  at p50 and 40 µs at p90; opening about 45 replays a second costs about 40 µs at p50.
- **The archive's threads are not changed** *(user, 2026-12-02: "Record it, decide with the
  readers")*. No consumer reads the recording yet. T-0513 and T-0524, which add the first readers,
  settle whether readers read from followers only, and whether the archive gets threads of its own
  or a limit on replays.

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
