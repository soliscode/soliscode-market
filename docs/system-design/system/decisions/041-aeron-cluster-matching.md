# ADR 041 — The matching layer runs as an Aeron Cluster service: one replicated, sequenced command log per shard

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the output, which is recorded on disk under an identity with a log incarnation (step 1, T-0511), and the live move, which is replaced by a move at rest (step 8, T-0525), and snapshots outside trading hours, which a venue that runs 24/7 does not have (T-0521). Until each merges, this ADR describes the venue as it is.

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
