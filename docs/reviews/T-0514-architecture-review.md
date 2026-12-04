# T-0514: the venue's logs, state, recovery and consumers

**Status: the user chose architecture 1 on 2026-12-01 (#514, checkpoint 17), and approved it going on after step 0's measurements (#519, merged on 2026-12-02). Nothing else is built.** The tasks for its steps, and the user's decisions on the related tasks, are in section 15. Code: `master` at `a1c77a85`. This replaces the draft that was withdrawn on 2026-12-01. Its designs are gone. Sections 1 and 2 are kept from it.

Evidence: **run** (executed for this review), **read** (in the code, not executed), **design** (worked out on paper). Sections 1 and 2 are *read* unless marked, and only some of their claims were checked twice. Everything from section 3 on is *design* unless marked. The decisions quoted as the user's are on #514, checkpoints 5 to 16. The design review is in section 14. The user stopped it on 2026-12-01, after its findings were folded in.

## Summary

1. **The cases come from five choices in the overall design** (section 3), not from the size of any one change. The main one: the session process is a second state machine that decides, is not replicated and is only partly saved.
2. **The matching engine is not one of them.** It stays as it is: one thread for each instrument, nothing allocated after warm-up, and only matching data and logic (the user, 2026-12-01).
3. **Recommended: architecture 1.** Each shard's replicated log (ADR 041) is the only truth. A new order's entry also carries the client's fields, which the engine does not decode. Everything else is made from the log and its numbered output: the client's orders, the totals for risk limits, reports, audit, settlement and the feed. Gateways run the rules and own no truth, so there can be many.
4. **It leaves eleven special rules** (section 7), does not solve a command that fails part-way, and has one open problem for a venue that never closes: a snapshot stops the matching service.
5. **It is measured only on the development laptop** (#519, section 15). The production hardware is not available. ADR 041's latency gate on the target hardware stays open.

## 1. The architecture as it is

### 1.1 What really runs

| Deployment | Processes | Matching input | State after a restart |
|---|---|---|---|
| **A** | One | In-process queue | None. Persistence is refused |
| **B and C profiles** | **One: sessions and matching together,** with an in-memory matching lease | In-process queue, then the command log | Snapshot + command log. T-0404 repairs the event log's tail |
| **`ROLE_DRIVEN`, Chronicle** (orchestrated, one host) | Several | `commands/` queue | No recovery. **Every retained command is applied again (run, #518)** |
| **`ROLE_DRIVEN`, Aeron** | Several; an etcd lease can decide the primary | Aeron, not stored | None. A promoted standby discarded the events of what it had applied |
| **`ROLE_DRIVEN` with persistence** | – | – | `matching-primary` **does not start (run on the Chronicle channel)** |
| **Cluster** (orchestrated; three members) | Several | Aeron Cluster log, one per shard | Cluster snapshot + log. Sessions, RFQ and consumers recover in their own ways |

The documents describe a separate sequencer, a standby that writes its own event log, and a relay found through etcd. **No main code builds the sequencer or uses the relay's client.** On one host, the manifest's topology names do not match the B and C profiles.

### 1.2 The map: stores, identities, positions and recovery

"Position" is where a reader says it has got to. CQ = Chronicle Queue. **None of the Chronicle queues or the cluster sets a file-sync level, so a power failure can lose what is only in the page cache.** Where a row says it is forced, that was read.

| # | Store | Where | Written by → read by | Record identity | Position and recovery |
|---|---|---|---|---|---|
| 1 | Command log (CQ) | B/C | Matching → recovery, feed | Command number, restarts at 1 if emptied with the snapshots | Replay after the snapshot |
| 2 | Event log, book-changed log (CQ) | B/C | Matching, busts → sessions, audit, settlement, feed | **CQ index**, plus T-0404's (command, n) for counted records | Each reader has its own. T-0404 repairs the tail only |
| 3 | Venue snapshots | B/C | Matching → recovery | Command number | Newest valid one |
| 4 | Channel `commands/`, `events/` (CQ) | `ROLE_DRIVEN`, Chronicle | Session ↔ matching; audit reads events | **None in the record** | Both channel readers start again at the beginning. Audit saves a CQ index |
| 5 | Cluster log and snapshot | Cluster | Clients → members | Command number; (producer, epoch, request) | Aeron. No main code triggers a snapshot |
| 6 | Cluster output | Cluster | Members → sessions, market data | Event number | **Memory ring, 32,768 records** |
| 7 | Client's unacknowledged requests | Cluster | Client | Request number; the epoch defaults to the start time in seconds | **Memory** |
| 8 | Order-context log (CQ) | With persistence | Session → session | Order id; no record version | Full replay. An unknown type is skipped; an empty record ends the replay |
| 9 | Reported position, order-id bound | With persistence | Session | **CQ index**; a counter | Missing position → the log's end. Missing bound → 0. The id bound is forced |
| 10 | Participant-id map | With persistence | Session → session, RFQ | Participant id | Text file, forced for each new id |
| 11 | Artio engine, archive, sequence resets | A path if `session-path` is set, else temporary | Artio | FIX `MsgSeqNum` | Artio |
| 12 | FIXP state and message ring | Off-heap files, or heap in A | FIXP session | UUID and number; **shard + journal position** to find duplicates | Reopened |
| 13 | Session journal (Aeron) | Cluster with a session spare | Active → spare | **Recording id + byte position** | In the spare's memory. **The archive is emptied at each start** |
| 14 | RFQ command log (CQ) | RFQ with persistence | Engine → engine | Command number | Last number only; not replayed |
| 15 | RFQ event log (CQ) | As above | Engine → engine, sessions, audit, settlement, feed | **CQ index** | Replayed; a lone trade leg is repaired |
| 16 | RFQ context log (CQ) and position | As above | Session | Highest id + 1; **CQ index** | Replay. Missing index → the log's end |
| 17 | End-of-day date | Session | End of day → itself | Business date | One date: every earlier one counts as complete |
| 18 | Settlement cuts, RFQ floor, settlement and correction files | Settlement | Settlement → itself, outside | Date + source; the cut is a **CQ index** or a count in memory | The cut is saved **before** the file |
| 19 | Audit tables and positions | Audit, JDBC | Recorder → itself | (source 0 or 15, **CQ index**). No log or topology | **In one transaction with the rows** |
| 20 | Audit files and positions | Audit, files | Recorder → itself | Each line has the source and position | Position saved **after** the lines |
| 21 | Feed checkpoint | Feed | Feed → itself | Positions + projections | Saved after Kafka acknowledges; no transaction with Kafka |
| 22 | Kafka topics | Feed | Feed → outside | Entity key, or a **CQ index** | Idempotent producer, no transactions |
| 23 | Admin broadcast | Admin | Admin → every process | Its own number, or position | Read from the start by readers. The config audit projector inserts again on each start |
| 24 | Configuration, members and instruments (database) | If JDBC is configured | Admin → start-up | Entity id | Written asynchronously after memory. A failed write is logged, not retried |
| 25 | Market-data relays (CQ, or an optional Aeron recording) | B/C relays | Pump → relay | Position only | CQ from the start. Aeron from 0 if recorded, else live |
| 26 | Reference prices (off by default) | Session | *Not fully read* | – | – |
| 27 | etcd: manifest, deploys, hosts, coordinator and matching leases, handoffs, worker reports, migrations, slots, session binding, audit | Orchestrated | Coordinator, agents, processes | Varies. **Worker reports have no handoff id. Migration progress has no move id** | Compare-and-set on most. Reports and progress are plain writes |

In B, C and A, a bus of memory queues also feeds audit, settlement capture, drop copy and market data. What they held at a crash is lost, except where a durable log also holds it.

**Counts**, by the rows above (a row can hold several files):

| | Today |
|---|---|
| Rows of stores or streams | 27 |
| Kinds of position used for progress or identity | **9**: command number, CQ index, cluster request number, cluster event number, Aeron recording position, RFQ command number, settlement count in memory, FIX or FIXP number, admin broadcast position |
| Ways to rebuild or resume state | **13**: B/C matching; its event-tail repair; Chronicle re-read; standby promotion; cluster; session context + catch-up; spare + takeover; FIXP; RFQ engine + lone-leg repair; RFQ context; settlement; audit; feed |
| Writers of state or facts that bypass the ordered input log | Busts, corrections and some admin commands use sequence 0 and a direct call. Outside the cluster, so do price-collar changes |

### 1.3 What the cluster already gives, and what it does not

| Already there | Missing |
|---|---|
| One order of commands on every member; deterministic replay; the matching state in a snapshot | **Durable output.** ADR 041 says it is archived, but it is a memory ring. A consumer that is too far behind cannot catch up |
| Numbered output that does not depend on a file's position | **A durable outbox.** ADR 041 requires one; it is in memory. A command sent by a process that dies can be lost, or its result unknown |
| Repeats found by (producer, epoch, request) | **Log identity.** An emptied cluster repeats its numbers, and epochs default to a clock in seconds |
| Failover under load, with nothing lost or repeated (ADR 041's test) | **Snapshots in production.** Nothing in main code triggers one, so the log grows and a restart replays more and more |
| Commands that move an instrument between shards | Sessions, RFQ, end-of-day completion and consumers **are outside it** |
| | **Failure handling.** A request's number is marked applied *before* it runs. If it throws, it is not acknowledged. A resend is answered `DUPLICATE`, and the client counts that as applied |
| | **Latency on the target hardware.** On the laptop, p50 rose by about 250–350 µs. At 5,000 orders/s, p99 was 1.6–16.3 ms, against 249–266 µs without the cluster |

## 2. Testing the diagnosis

| # | #514's point | Verdict | What it misses or gets wrong |
|---|---|---|---|
| 1 | No one record is the truth | **Right for the venue as a whole, not for every part** | In B/C, the command log is the truth for commands that go through matching, and **`EventRouter` writes only to the journal there**. It writes to the event log and then a transport only without a journal. But busts are not in the log, and session, RFQ, end-of-day and consumer state is separate |
| 2 | Identity is physical | **Right outside the cluster** | It also reaches clients: B/C order `ExecID`s and RFQ `ExecID`s come from CQ indexes. The cluster's numbers are logical, but **they also repeat if it is emptied**. So being logical is not enough: an identity must name its log too |
| 3 | Not all consumers save progress with their output | **Right, and wider** | JDBC audit does. File audit, settlement and the feed do not. The config audit projector saves none. The session can move its position past a report that failed to send |
| 4 | Durability and recovery depend on the topology | **Right, and worse** | B and C are one process. `ROLE_DRIVEN` persistence does not start. The promoted standby point is right (read). **The old-commands point was run without persistence (#518).** |
| 5 | Operations span logs with no one place that decides | **Right** | Between a move's fence and its activation, neither shard trades the instrument. The held commands and the new route are only in the session's memory. A restarted session can go back to the configured source shard, which acknowledges the instrument's commands and drops them |
| 6 | A failed command can be partly applied | **Right, and in more places** | A failed append to the event log says the thread must exit, but `MatchingShard` catches it and goes on. The cluster also acknowledges a resend of a request that failed |

**Not in the diagnosis:**
- **Some changes are not in any ordered input log** (busts, corrections and B/C collar changes), so replay cannot repeat them.
- **Some control protocols do not name the attempt they are about** (worker reports, migration progress). An old answer can pass for a new one. A better log does not fix these by itself.
- **The documents describe parts that do not exist.** A review of the documents alone would have missed this.
- **Some cases are plain code faults,** and some came from #493's own locks, approvals and fences. The architecture should not get credit for removing them. #493's ID1 (with H2) and its three codec faults were run there; most of its G2–G5 and G7 cases were read or worked out, not run.

### 2.1 Old commands: reproduced (#518)

The test used the real Chronicle channel, engine, shard loop, command log and recovery, in one JVM. Nothing new was sent before the restart.

| Mode | Result (run) |
|---|---|
| No persistence | The trade is sent again, with the same fill id |
| Persistence, separate codecs | The trade is made again **with a new fill id**. Its commands are logged again |
| Persistence, one codec, as wired in the app | Not reached: commands are logged and applied as **order 0**, so the first run does not trade |
| A real `matching-primary` process | Starts without persistence. Exits with it, as it has no `OrderContextStore` |

So the first result can happen in a deployed matching-only process. The other two are hidden by the failed start. **#283's option 2, or fixing only that error, would expose them.** A restart of real processes, and what clients, audit and the feed do with the repeats, were not tested.

## 3. The choices that cause the cases

The six points of #514's diagnosis are symptoms. These are the choices behind them. A fault is named only as evidence.

| # | Choice | What it causes | Evidence (read) |
|---|---|---|---|
| C1 | **The client's half of an order is a truth of its own.** ADR 001 keeps session data out of the matching command, which K3 below needs. But the session process then saves that half by itself, in its own log and journal, apart from the command | Every restart, takeover and upgrade joins the two halves again | #493's whole design; `ExecInst` lost (#347); suspension lost; an expiry cancel for an order matching never had (#516) |
| C2 | **The session process decides from state that only it holds,** in memory | Sessions cannot scale (ADR 025). The rules are not exact after a fault | Exposure, counts, positions, daily volumes and kill switches start empty after a restart or a takeover |
| C3 | **Outputs are saved as if they were inputs.** Event logs, journals and positions are written apart from the command that caused them | A crash between two writes is a new case each time. Identity is a place in a file | Section 1.2: nine kinds of position |
| C4 | **Operations over several shards are run from outside,** as several writes by a process that can die between them | End of day, moves and takeover each have their own protocol and their own cases | `EndOfDayRun` (in the session process) sends two commands and then writes a date; a move uses etcd, an agent, two fences and held commands |
| C5 | **Durability follows the transport.** Each topology has its own durable record and recovery | One rule needs a case for each topology | Section 1.1; #518 |

## 4. What every design must keep

### 4.1 The fixed constraints

| # | Constraint | Protects |
|---|---|---|
| K1 | One thread for each instrument's book and stops, no locks | Latency, and the same result from the same commands |
| K2 | The matching process allocates nothing after warm-up | No GC pause on the order path |
| K3 | The engine holds only matching data and logic, and its command stays small | K2 and throughput |
| K4 | Non-critical work never runs on, or waits on, the matching thread | Latency |
| K5 | RFQ and the order book share no mutable state | Each engine's correctness by itself |
| K6 | Layers meet only through `market-api` | Each layer tested and deployed by itself |
| K7 | Matching and session endpoints each scale across machines | Capacity |
| K8 | A command is durable before it is applied | No loss |
| K9 | Failover within the targets. Each report is delivered once by `ExecID` | Reliability |
| K10 | The deployment is chosen by configuration, from one process to several machines | Development, testing and production on the same code |
| K11 | The venue can run 24/7, and can be upgraded while it trades (the user, checkpoint 13) | Markets that never close |

Targets (`performance-targets.md`): new order to acknowledgement p99 under 500 µs; 10,000 matched orders/s for each instrument and 100,000 orders/s in total; 1,000 sessions; matching failover within 15 s and a session crash within 60 s.

### 4.2 The user's decisions on 2026-12-01

| Decision | The user's words, or the checkpoint |
|---|---|
| The matching engine stays minimal | "all of the non-matching data and logic was kept out of it" (checkpoint 6) |
| An instrument trades on the order book or by RFQ at one time, never both. It may switch between market phases | "I think we should add the business rule" (checkpoint 8) |
| Client fields may be in the order log, **for now** | "Let's assume the clients fields can be in the order log for now" (checkpoint 9) |
| Gateways run the rules, risk limits included. A separate cluster of processes aggregates positions and publishes them to the gateways | Checkpoint 9 |
| What a breach of a firm-wide limit does is a setting that can match real venues. The venue is also used to simulate real markets | Checkpoint 10 |
| An instrument must be able to move when its shard fails | Checkpoint 11 |
| Planned moves happen only while the instrument is not trading. This reverses ADR 041's live move | "Let's go with yes" (checkpoint 12) |
| The venue must support 24/7 operation, with upgrades during trading | Checkpoint 13 |
| A second region for disaster recovery (Topology E) stays out of scope for now | "It can stay out of scope for now" (checkpoint 16) |

## 5. Architectures

### Architecture 1: the shard's log is the only truth, and gateways own none (recommended)

**The engine and ADR 041's cluster stay as they are.** A shard is a cluster with one replicated log. A command is accepted once a majority has it.

1. **Every accepted request is one entry in a shard's log.**
   - A new order's entry holds the matching command and a **client block**: the order as sent, `ClOrdID`, account, expiry and `ExecInst`. The engine decodes only its command (K3).
   - An order that is accepted but suspended is an entry too, with only a client block. The engine never sees it: the service passes it by, as it does the `FENCE` request today.
   - An entry is at most 512 bytes today (`ClusterProtocol`). That limit must grow to hold the client block whole. A client block has a version, and a reader refuses a version that it does not know.
   - Busts, corrections and collar changes go through the log, as ADR 041 already requires. Today they bypass it.
2. **Output is numbered and can be made again.** A record's identity is `(log incarnation, shard, command number, n)`.
   - The incarnation is a random id, written as the log's first entry (and as the fork entry of a restored log), so every member has the same one. A new or restored log never repeats an old identity. Fill, trade, execution and audit ids come from it.
   - **The service does almost no new work for readers.** Each output record also carries the log position of its entry: one more number, which the service already has (`header.position()`). A reader that needs the client block reads the entry at that position from the log's recording, which Aeron's archive writes off the matching thread. The command number alone is not enough: an entry refused as a duplicate, a stale epoch or a gap is in the log too, and has no number. Such an entry has no output record either, only an acknowledgement to its sender.
   - Each member records the output to disk off the matching thread (K4). Today it is a ring in memory, and the leader drops a record that it cannot offer. **The service never waits for the recorder.** A gap in the recording is filled by replaying the log from a snapshot, outside the service. A member prunes its log only up to where its own recording of the output has no gap.
3. **Decisions about a request are made in two places only.** A gateway decides before the log, and the entry is the outcome. The engine decides in log order. The one other decision is what a breach of a firm-wide limit does, which the firm's deciding aggregation replica takes (item 4).
4. **The aggregation cluster reads every shard's output** and keeps two things: each client order's record, and the totals (positions and daily volumes by account and instrument, and each firm's open exposure and resting-order counts). It can be split by firm. Each publication names the output position of every shard that it covers.
   - **The totals at a named set of positions are the same on every replica.** But replicas read the shards at different speeds, so they pass through different totals on the way. A replica that reads one shard's increase before another's decrease can see a breach that another replica never sees. So **one replica decides for each firm** (a lease in etcd), and its action is a command with an id whose repeat changes nothing (R9). The deciding role is a producer, fenced as a gateway is: a new holder opens a new epoch in each shard, and the shards then refuse the old holder's actions.
   - **Its checkpoints are a store** (R10). A shard's log and output are kept for a set time, and a good-till-cancel order can be older than that. The client half of such an order is then only in the replicas' checkpoints. Each checkpoint names the positions that it covers. A replica that has lost its checkpoint copies one from another replica and reads on from its positions. If every replica's checkpoint is lost, the client halves of the old orders are lost. The orders are still in the engine, and can be cancelled.
5. **A gateway holds copies, not truths.**
   - When it starts or takes over, it fences the old gateway in each shard with the producer epoch (`ProducerMarks`, as today), reads its sessions' orders and the totals as of a publication, and then reads the shards' output from those positions.
   - Its view is exact for its own sessions, because it also counts the requests that it has sent and that are not yet in the output. It is behind only for what other gateways have sent since the publication.
   - A lost gateway's sessions all go to one successor, which takes its producer id for the fence.
   - A session's rate-limit bucket is not read back. It starts full at the logon after a takeover, as it does at every logon today (`SessionRateLimitContext` is made at logon and dropped at logout, read). Rules for one session (open exposure, rate limits, the `ClOrdID` index) are therefore exact.
   - There is no order-context log, session journal, spare's replay or durable outbox. A request sent again by the client whose `ClOrdID` is in the records is not sent again.
6. **A FIX session resumes as in ADR 043,** with its mechanism replaced. Now and then a gateway sends a **session mark** to the aggregation cluster's replicas: the session's sequence numbers and the output positions that it has reported. A mark is not in a shard's log. A lost or old mark is safe: it only means that more reports are sent again. After a takeover, reports after the mark are sent again from the output with `PossResend=Y` and their original `ExecID`.
7. **Firm-wide limits use the published totals.** What a breach does is set for each limit as a list of levels. Each level has a threshold, an action (alert, throttle, reject new orders, reject and cancel all, halt) and a release rule (by itself when back under, or by an operator or a raised limit). The firm's deciding replica (item 4) takes each action. **The totals that a gateway admits against have a largest allowed age** (R11). A gateway reads the shards' output itself, so it knows how far a publication is behind each shard. Past the bound, what it does is a setting: reject requests that add exposure for firms with sessions on other gateways, or go on. A limit that must be exact inline has all of the firm's sessions on one gateway.
8. **A command for several shards carries an id,** and a repeat changes nothing. Examples: `CLOSE_DAY(date)`, a kill switch, a venue-wide state change. It goes through the ingress that exists. Each shard reports it in its output. Whoever sends such a command keeps sending it to a shard until that shard's output reports it. When the sender starts, it reads every shard's output and takes up again an id that is in one shard's output and not in another's (R1). End of day is one such command: it cancels the Day orders and makes the cut. `CLOSE_DAY(D)` closes every date up to D that the shard has not closed, so a shard that was down for a date does not stay behind. The date is done when every shard has reported it. Settlement reads the output between two such records, and the aggregation cluster resets the daily volumes there: they are risk data, and are not in the engine (K3). No process saves a date or a cut.
9. **RFQ has a cluster and a log of its own** (one of #310's two options in ADR 048), with the same identity and output as a shard's. A phase change is a handoff between the two logs: the book stops the instrument at an entry in its log, and RFQ starts it when it reads that record in the book's output, as an entry in its own log. The other direction is the same. The stop always comes before the start, so the instrument never trades in both, and there is a short gap at the change. If the sender dies between the stop and the start, the instrument trades nowhere until the start is sent again, by R1. RFQ's own replay is still #310's work.
   - *Not chosen:* RFQ as a second service on the shard's log (Aeron 1.51.0 has `serviceCount` and `serviceId`; checked in the API, not run). A phase change would be one entry with no gap. But the two services would share the log's flow control, the snapshot (Aeron waits for every service) and the member's health, so a stalled RFQ service could stall matching. That is against the user's rule for the engine's process and the intent of K5.
10. **An instrument moves only while it is not trading.** On a venue that never closes, a planned move is a short halt of that one instrument, with its book kept.
   - **The source's service only writes a handoff entry,** which stops the instrument and frees its orders. It exports nothing. Today's copy allocates on the service thread, on a shard whose other instruments are trading (`MatchingClusteredService`, read).
   - **The state is read outside the service,** from a member's snapshot and its log up to the handoff entry. A planned move and a move after a shard's loss use the same step. The halt lasts as long as that replay, so it is short only if snapshots are recent. This ties it to the open snapshot problem (section 7). A process that replays the log all the time, outside the service, might answer both. That is not verified.
   - **The target loads it in chunks,** as entries in its own log, into pools that are sized beforehand. Each entry is a bounded piece of work. A load waits until the target has room. After a shard's loss, many instruments arrive at once, so the shards that remain need that room spare.
   - **After a shard has lost its majority,** there is no handoff entry, because the shard cannot commit one. The state is taken as of the end of the longest log among the members that survive. An operator names that member and position when retiring the incarnation, and the targets load only that. The end of that log is kept, for two reasons. It can hold entries that the leader had committed and acknowledged before the survivor learned that they were committed. And applying an entry that no client heard about is safe: a client that sends the request again is answered from its `ClOrdID`. **The replay that builds the state also writes the output of those last entries,** under the retired incarnation's identity, since the service never published it. Readers take that output up to the operator's named position, so that every fill in the loaded book has its report, audit record and settlement record. If the position is behind the highest output number that any gateway saw, acknowledged requests are missing: the load does not go on until the operator has accepted that loss by name (R5).
   - The operator retires the log's incarnation in the route table (etcd, by compare-and-set). **The retirement needs proof that the old members are stopped,** before any target loads. A shard that lost its majority through a network partition may still be running, and could get its majority back. Gateways send an instrument's requests only to the incarnation that the table names. A member of a retired incarnation refuses to start, and readers ignore any output of it past the operator's named position.
11. **Persistent deployments all use the cluster log,** with one member or with three. Topology A stays in memory. The Chronicle and plain Aeron matching channels, the matching lease and standby, and the B and C command log with its recovery go (K10 holds: the deployment is still a setting).

12. **An upgrade is made while the venue trades, one process at a time** (K11): a shard's members, the gateways, the aggregation replicas and the consumers.
   - Members that run different versions must give the same result for the same entry. So the new version is installed on every member first, and one entry in the log then switches the new behaviour on, at the same point on every member.
   - The engine carries both behaviours until that entry, and until every member has a snapshot taken after it. This pulls against keeping it simple, and each such change has to be small.
   - A member restarts from a snapshot and log entries that the old version wrote, so the new version must read the old formats. That starts at 1.0.0. **Before then, a change of format still needs a stop.**
   - **A shard's pause is to be as short as possible** (the user, 2026-12-01). Aeron 1.51.0 has no leadership transfer, so restarting a shard's leader costs an election (ADR 041: 0.4 to 3.2 s, in process on a laptop). The followers are upgraded first and the leader last, so there is one election for each shard. A leader that is stopped on purpose can leave at once, without the followers waiting for a timeout. The pause gets a target, and is measured at step 0. No public source was found (searched 2026-12-01) that says a later Aeron release can hand leadership over.
   - **A gateway's sessions are handed over, not dropped** (the user, 2026-12-01: this was the reason to move from QuickFIX/J to Artio). A gateway is two processes on one host: Artio's engine, which holds the TCP connections, the sequence numbers and the message log, and a library process, which runs the rules. To upgrade the library process, its sessions are released to the engine, and the new library process reads its state back and takes them, with the messages that arrived meanwhile replayed to it. The client sees a short wait and no disconnect. The engine process changes rarely, and restarting it is a reconnect. The venue already runs the engine and library over `aeron:ipc` and calls `requestSession` (read). The handover between two library processes is not built: it is T-0137's "path B" (ADR 032). Not run.

**Removed** (rows of section 1.2): the command and event logs and venue snapshots of B and C (1–3), the channel queues (4), the order-context log (8), the reported position and order-id bound (9), the session journal (13), RFQ's three Chronicle logs (14–16, replaced by its cluster log), the end-of-day date (17) and the settlement cuts (18). Also the unused sequencer, T-0404's repair, the takeover's drain and orphan orders, and the live move with its etcd records.

**New stores:** the aggregation cluster's checkpoints, and RFQ's cluster log.

**Kept:** the cluster log and snapshot (5); the output, now on disk (6); Artio's and FIXP's stores (11, 12), which hold the protocol's own numbers; audit, the feed, Kafka and settlement files (19–22), keyed by the new identity; market-data relays as readers of the output (25).

**Not changed by this design:** the admin broadcast and the configuration database (23, 24), and the orchestrator's other records in etcd (27). Their faults (section 2, "Not in the diagnosis") need tasks of their own.

### Architecture 2: client and firm state in a replicated state machine of its own

The session process's state becomes a second kind of cluster, a **firm cell**, with its own log. A request goes to the firm's cell, which checks and reserves, and then to the instrument's shard. Fills come back to the cell.

- **Better than 1:** firm-wide rules are exact with sessions on any gateway. Gateways hold nothing at all, so a takeover needs no read-back.
- **Worse than 1:** a second consensus round on each new order and each increasing replace. A third kind of process with its own log, snapshot and failover. The engine's results must be put in order again in the cell's log.
- **Removed:** the same as in architecture 1, and also the gateway's read-back, R6 and R9.
- **The cases:** as in section 6, but a lost gateway needs no fence and read-back, and a lost cell is a new failover on the order path.
- **Steps:** the same, with the cells built at steps 3 and 4 in place of the read-back and the totals.
- **The user set it aside** (checkpoint 9: gateways run the rules, to hit the latency targets).

### Ruled out

- **One order of commands for the whole venue.** No second round, and firm-wide rules are exact. But all ordering then has one ceiling and one failure domain, against K7.
- **Client data and rules inside the engine's service.** Against K2 to K4. This was in checkpoint 5, and was withdrawn.
- **Better rules in today's architecture.** #493's branch: 32 design rounds and no approval.

### Comparison

| | Today | 1 | 2 |
|---|---|---|---|
| The truth | Several records, by topology | Each shard's log | Each shard's log and each firm cell's log |
| Consensus rounds, new order to acknowledgement | 0, or 1 in the cluster | 1 | 2 |
| Kinds of durable truth for an order | 3 to 5 | 1, and the aggregation checkpoints for an order older than the kept log (R10) | 2 |
| Session endpoints on several machines | No (ADR 025) | Yes | Yes |
| Firm-wide limits with a firm on several gateways | Not possible | Behind by one publication, or exact with the firm on one gateway | Exact |
| Risk state after a gateway is lost | Empty | Read back | Not affected |
| Processes that decide | Session, matching, RFQ, end of day, the migration agent | Gateways before the log, engines in it. One aggregation replica for each firm, for breach actions | Cells and engines |
| New kinds of process | – | The aggregation cluster. RFQ's cluster | Firm cells. RFQ's cluster |
| Cost | – | A larger log entry. Output on disk. A gateway's read-back at takeover | A second round. The cells |
| What is lost | – | Moves during trading. `BOTH` trading at once. Exact firm-wide limits across gateways. A short gap at a phase change between the book and RFQ | The same, but for the limits |

### The topologies under architecture 1

The topologies are ADR 027's. "Today" is what runs (section 1.1), not what the documents describe. This section was added after the design review, and no reviewer has seen it.

| Topology | Today | Under architecture 1 | Open |
|---|---|---|---|
| **A**, one process, in memory | Everything in one JVM, with no persistence | The same engine and gateway code, with a log in memory and no cluster. The aggregation and the gateway's read-back run as threads in the process, on the same code, so that a test or a simulation takes the same paths as production | Not designed. If they were replaced by direct calls, Topology A would prove less |
| **B**, several processes on one host | One process, a Chronicle command log and a standby on the same host | A cluster of three members for each shard on the one host, with gateways and aggregation replicas. Or one member, with no failover | Three members on one host survive only a process crash |
| **C**, two hosts | A primary on one host and a standby on the other | Three full hosts, as ADR 041 already decided: two cannot hold a majority | None new |
| **D**, three hosts and a cold session spare | The spare binds when the active session host is lost | Several active gateways replace the one active process and its spare | Where Artio's engine process runs, and what the loss of its host does to its connections |
| **E**, two regions, one a warm standby | One-way replication to a second region | **Out of scope for now (the user, 2026-12-01),** as ADR 041 left it. Open-source Aeron has no warm standby cluster | A second region would need each shard's log replicated one way, and a rule for the entries that had not arrived |
| **`ROLE_DRIVEN`**, orchestrated roles | Roles over Chronicle or plain Aeron channels | Those matching channels go. The roles are cluster members, gateways and aggregation replicas | The orchestrator's manifest and role names change |

- **New kinds of process reach every topology but A:** the aggregation replicas, RFQ's cluster, and a gateway's two processes (Artio's engine, and the library with the rules). Each needs a place in the orchestrator's layout.
- **More machines or processes than B and C run today:** three members for each shard, at least two gateways and at least two aggregation replicas.

## 6. The hardest cases, on paper (architecture 1)

| Case | What happens | Special rule? |
|---|---|---|
| **A crash between any two writes** | An accepted request is one write, the log entry. Output, records and totals are made again from it. A consumer saves its position with its output: one database transaction, a file named by its range and renamed into place, or, for Kafka, delivery at least once with the identity in each record, so that a consumer drops a repeat (as the feed's consumers are told to today) | No, for the venue. R3 for a report on the wire |
| **A gateway dies after sending a report and before its mark** | The new gateway sends the report again with `PossResend=Y` and the same `ExecID` | R3, kept from ADR 043 |
| **A gateway dies with a request in flight** | The request is in a log or it is not. After the fence, the new gateway has read every entry. The client sends again what was not answered, and a known `ClOrdID` is not sent twice | No |
| **End of day with several shards** | `CLOSE_DAY(date)` reaches each shard, and each applies it once at its own point. A shard that is down gets it when it is back, because the sender keeps sending until the shard reports it. If the sender dies part-way, the next one reads every shard's output when it starts and sends the date to the shards that lack it | R1 |
| **End of day and a moving instrument** | A move's handoff and `CLOSE_DAY` are both entries in the source's log, so they have an order there. The loaded state carries its business date | R2 |
| **A restored log** | It is a new incarnation, which names its parent and the point it forked from. No identity repeats. A reader that is ahead of the fork point stops | R4 |
| **A member fails** | The cluster elects a leader (ADR 041: 3.1 s to the next acknowledgement, run on a laptop) | No |
| **A shard loses its majority** | An operator retires its incarnation, and its instruments are loaded elsewhere | R5 |
| **Audit is behind** | It reads the output on disk from its own position. A reader with no position starts at the first record that is kept, never at the end | R8, if it is behind what is kept |
| **Two aggregation replicas see a firm's total differently** | Only the firm's deciding replica acts. Its action has an id | R9 |
| **An aggregation replica loses its checkpoint** | It copies another replica's and reads on from its positions | R10 |

## 7. The special rules that remain

Each one counts against the design.

| # | Rule |
|---|---|
| R1 | A command for several shards is sent to each shard until that shard reports it. A sender that starts takes up again an id that is in one shard's output and not in another's. The same for the start that follows a stop at a phase change between the book and RFQ |
| R2 | A load applies each day close that the target has made since the state's business date |
| R3 | A report that may have been sent before a gateway was lost is sent again, marked `PossResend=Y`. The session's outbound number jumps by a margin |
| R4 | A restored log is a new incarnation. A reader that is ahead of the fork point stops, and an operator decides |
| R5 | A shard that has lost its majority is declared dead by an operator, who gives proof that its members are stopped and names the surviving log and position to load from. A member that survives alone may lack the last committed entries. That loss is found (gateways know the highest output number that they saw), must be accepted by the operator before the load, and is not undone |
| R6 | A firm with sessions on several gateways can pass a firm-wide limit by what was sent while the totals were behind, which R11 bounds. Then the level's action applies |
| R7 | A command that fails part-way is not solved. T-0213 and the user's decision (a failed cut stops the shard) stay |
| R8 | Output is kept for a set time. A reader that is further behind stops with an error. A member prunes its log only up to where its own recording of the output has no gap |
| R9 | One aggregation replica decides for each firm, by a lease. Its actions carry an id, and a new holder fences the old one in each shard |
| R10 | The aggregation cluster's checkpoints are a store, for the client half of an order older than the kept log. A replica without one copies another's |
| R11 | A gateway whose published totals are older than a set bound stops admitting requests that add exposure for firms with sessions elsewhere, or goes on, by a setting |

**An open problem, not a rule: a snapshot stops the matching service.** ADR 041 measured 765 ms for 100,000 orders, and takes snapshots outside trading hours. A venue that never closes has no such time (K11). This is so today too. It needs a spike before step 1: a faster or partial snapshot, or one built outside the service from an older snapshot and the log. No answer here is verified.

## 8. Steps, if the user chooses architecture 1

Nothing is built before the user chooses. Each step would be a task of its own.

0. **Measurements, before anything else.** The production hardware is not available (the user, 2026-12-01), so they are made on the development laptop, a MacBook Pro with an M5 Pro (6 performance and 12 efficiency cores, 64 GB; read from the machine).
   - **What the laptop can show:** the cost of the changes against a baseline on the same machine, measured the same way with `MatchingClusterLatencyBenchmark`: the client block in the entry, the output recorded to disk, and the log position in each output record. Also the development targets (`performance-targets.md`: p99 under 5 ms and p50 under 1 ms from a new order to its acknowledgement).
   - **What it cannot show:** the production target (p99 under 500 µs). Three members, a client and the recorder share one machine, and macOS cannot pin or isolate cores. ADR 041's gate on the target hardware stays open.
   - **Also here:** a spike of a snapshot that does not stop the matching service.
   - The results go to the user, who decides whether the design goes on.
1. The identity with a log incarnation, and the output on disk.
2. The client block in the entry and in the output. The aggregation cluster's order records.
3. Gateways read their state back. The order-context log, the session journal and the spare's replay go. Session marks.
4. Several gateways. The totals, and the breach levels.
5. `CLOSE_DAY` as one command. Settlement from the output.
6. Consumers (audit, the feed, Kafka) on the new identity.
7. RFQ on a cluster of its own, the handoff at a phase change, and one venue for each instrument at a time (#310).
8. Moves at rest, and after a shard is lost.
9. The other persistent paths are retired. This removes #518's fault with the Chronicle channel.

## 9. Upgrade from `master`'s formats

No backward compatibility is needed before 1.0.0, but old data must never be misread, and no store is emptied.

- **A new venue starts in new directories, with new log incarnations.** The old stores are left where they are. A new process that is pointed at one refuses it, by its marker or the lack of one.
- **The switch is made after an end of day** (on a 24/7 venue, after an administrative cut), so every trade of the old venue is recorded and settled by the old code. **This one upgrade needs a stop.** Later ones are made while trading (architecture 1, item 12).
- **Open orders are not carried over.** Before the switch, an operator's cancel-all on the old venue cancels them, and clients get their reports from the old code. A converter for old snapshots and context logs would be a reader for old formats, which the user ruled out before 1.0.0.
- **No id repeats,** because every new identity has a new incarnation. Audit and Kafka keys change shape. `RELEASES.md` must say so.

## 10. #493's findings and items, and the faults in `master`

### 10.1 #493's findings 1 to 7

| # | Finding | In architecture 1 |
|---|---|---|
| 1 | Audit skips new trades whose queue index repeats | **Impossible:** the identity has the incarnation, and no queue index |
| 2 | With no saved position, audit skips what is in the log | **Solved by a rule:** a reader with no position starts at the first record kept |
| 3 | End of day can run again for the day that just ended | **Impossible:** the date is in each shard's state, and a repeat changes nothing |
| 4 | A refused start can still change the database | **Not architectural.** A task: check before any migration |
| 5 | Stores outside the venue's files (etcd handoffs, worker reports) | **Partly gone:** the matching handoff and migration records go. The rest needs a task: each record names its attempt |
| 6 | Two processes starting together on a shared store | **Mostly impossible:** no two roles share a store. A member's directory has one owner |
| 7 | The build test cannot find every write | **Smaller, still a task:** the registry lists fewer stores |

### 10.2 #493's items that were not built

| # | Item | In architecture 1 |
|---|---|---|
| 1 | Every store is classified, and old data is refused before anything is opened | A task, on the stores that remain (section 9) |
| 2 | After the stores are emptied, every trade is recorded once | **Impossible to break:** no store is emptied, and identities do not repeat |
| 3 | Each finding has a test that fails without the fix | In each step's task |
| 4 | End-of-day retries | **Solved:** item 8 of architecture 1 |
| 5 | Audit records from one log, by one method | **Solved:** audit reads the output, and an instrument has one venue at a time |

### 10.3 The faults in `master` listed in #514

| Fault | In architecture 1 |
|---|---|
| Old commands are applied again (#518, run) | **Impossible** after step 9. Before then it is a fault in `master`: whether to fix it first is the user's decision |
| No `ExecInst` after a restart; unknown record types skipped; text cut at 255 (#347) | **Impossible, with two conditions:** the order as sent is in its entry, the entry limit holds it whole, and a reader refuses a client block of a version that it does not know |
| An order is not known to be suspended; its expiry can send a cancel for an order matching never had (#516) | **Impossible:** a suspended order is an entry, and its record says so |
| A sent message over 64 KiB does not reach the spare's journal | **Impossible:** no journal |
| A spare skips a record, misses fragments, or stops its drain early (#515) | **Impossible:** no spare's replay |
| The orchestrator gives session processes no readiness file | **Not architectural.** A task |

## 11. Proposed changes to the related tasks (the user's decision)

**Accepted by the user on 2026-12-02** ("Accept the table as is"), and done: section 15. #518 is left for step 9.

| Task | Proposal |
|---|---|
| #493 | Close. The side as sent becomes a field of the client block, in a small task after step 2. The branch stays as evidence until the user says otherwise |
| #490 | Rewrite for the stores that remain: a marker and an incarnation on each |
| #511 | Becomes step 1 |
| #512 | Close: settlement no longer depends on a store that can be emptied |
| #513 | Becomes step 3 |
| #515, #516, #517 | Close once step 3 is done |
| #518 | Keep. Fix it now, or let step 9 remove it |
| #347 | Close once step 2 is done |
| #310 | Becomes step 7 |

## 12. Still the user's

Asked one at a time, not all at once.

1. ~~Whether to choose architecture 1.~~ Chosen on 2026-12-01.
2. Whether the client block in the log entry is final. It is "for now". The same for a suspended order's entry, which the engine never sees.
3. What happens to good-till-cancel orders on the book while their instrument trades by RFQ.
4. Each setting of the breach levels.
5. The scope of `ClOrdID` uniqueness (the requirement says for each session, and the code checks the whole venue), the venue-wide total of resting orders, and whether kill switches should outlive a restart (the requirement says they do not).
6. The constitution's lines that change: "order entry, RFQ, or both" and success criterion 17; session data and the matching payload (ADR 001); every event logged before processing.
7. The target for a shard's pause in an upgrade during trading, once it is measured.
8. ~~The release hold, #493's branch, when SP2 gets short sales, and whether #518 is fixed first.~~ Decided on 2026-12-02 (section 15).

Items 2 to 6 are now points to settle in the design of the step that needs them: item 2 in #520, item 3 in #310, items 4 and 5 in #522, item 6 in #310, #520 and #526. Item 7 is in #530.

## 13. What this review did not establish

- **Latency.** Nothing was measured. ADR 041's own test failed on an older laptop. Step 0 measures the cost of the changes on the new one. The production target cannot be shown without the production hardware.
- **How to snapshot without stopping the matching service.**
- **The cost of readers joining the log's recording to the output,** and the size of the gap at a phase change between the book and RFQ.
- **How long a gateway's read-back takes** for a book of a million orders.
- **The aggregation cluster's publication interval,** which bounds R6.
- **Order ids and participant ids** across several gateways, without the files that hold them today.
- **Topology A's design,** and the orchestrator's layout for the new kinds of process.
- **Sections 1 and 2** were mostly read once.

## 14. Design review

**Round 1 (stand-in, on `8f970130`): changes requested, all folded in.**

| Finding | What changed |
|---|---|
| Breach actions are not reached alike by every replica | One replica decides for each firm (item 4, R9) |
| The client half of a long-lived order had no stated home | The aggregation checkpoints are named as a store (item 4, R10) |
| A move's export and load ran on a trading shard's service thread | The source writes only a handoff entry. The state is read outside the service. The load is chunked (item 10) |
| RFQ as a second service ties RFQ to matching | RFQ has its own cluster. A phase change is a handoff (item 9) |
| The service copied the client block. Session marks were in the matching log | Readers join the log's recording. Marks go to the aggregation cluster (items 2 and 6) |
| The output's recording had no rule for back pressure | The service never waits. A gap is refilled by replay (item 2) |
| 24/7 operation was not reflected | K11, item 12, the open snapshot problem, and section 9 |
| Minor findings | Who resends (R1); a gateway's own unsent requests; the incarnation in the log; a retired incarnation's members; the entry limit and the client block's version; daily volumes outside the engine; one successor for a gateway; architecture 2's gaps |

**Round 2 (stand-in, on `b47262b5`): one major finding and six minor ones, all folded in.** The output record carries its entry's log position, since refused entries have no command number (item 2). The deciding replica is fenced (R9). The phase change's resend is counted (R1). A move's halt is tied to the snapshot problem, and a load waits for room (item 10). Before 1.0.0 a change of format still needs a stop (item 12).

**Round 3 (stand-in, on `f074fa1f`): approved.** No finding left that needs a change.

**Codex (0.169.0, `gpt-6.2-sol`, on `b6b94bf0`): changes requested, six findings, all folded in.**

| Finding | What changed |
|---|---|
| No recovery cut for a move after a shard loses its majority | The end of the longest surviving log, named by the operator, who must accept a known loss before the load (item 10, R5) |
| A command for several shards was retried only when the sender starts | The sender keeps sending until each shard reports it (item 8, R1) |
| No bound on the age of the totals that a gateway admits against | A largest allowed age, and a setting for what a gateway does past it (item 7, R11) |
| Rate-limit state after a takeover | Stated: the bucket starts full at the new logon, as at every logon today (item 5) |
| Kafka keys do not make delivery exactly once | Stated as at least once, with the identity for consumers to drop repeats (section 6) |
| Step 7 named the second service that item 9 rejects | Step 7 corrected |

**Round 4 (stand-in, on `b959273e`): Codex's fixes 2 to 6 sound. One change to fix 1, folded in:** the replay after a shard's loss also writes the output of the log's last entries, and readers take it up to the operator's named position (item 10).

**Round 5 (stand-in, on `6e8036a5`): approved.**

**Codex, second run (0.169.0, `gpt-6.2-sol`, on `783d2f94`): changes requested, four findings.** After six passes the rule count had gone from eight to eleven, and the new findings were again in the same two areas. Claude stopped and took the pattern to the user (#514, checkpoint 14). **The user decided (2026-12-01): "Let's Fold in the three one-line answers and stop reviewing this document".** They are folded in below, and neither reviewer has seen that last change. Recovery from a lost shard, and how long sources are kept, each get a design and a review of their own in their tasks, before anything is built.

| Finding | Claude's check | The answer, folded in |
|---|---|---|
| A shard that lost its majority through a network partition can still be running, and can regain its majority after the replacement starts | **Right.** "A retired member refuses to start" does not stop a member that is running | The operator's retirement needs proof that the old members are stopped, before the targets load |
| If a shard is down for longer than output is kept, and the sender restarts, the sender cannot find the unfinished command, and the shard then refuses the next date | **Right, and rare** | `CLOSE_DAY(D)` closes every date that the shard missed, instead of refusing |
| A gap in the output's recording that is found after the log is pruned cannot be refilled | **Right** | A member prunes its log only up to where its own recording of the output has no gap |
| A refused request has no command number, so its output record has no identity | **Not a defect.** An entry refused as a duplicate, a stale epoch or a gap gets an acknowledgement to its sender and no output record (`MatchingClusteredService`, read). A request that the engine refuses has a command number | One sentence in item 2 to say so |

**What the findings since round 2 have in common:** nearly all are about two things that the venue cannot do at all today. One is moving instruments off a shard that has lost its majority. The other is how long a source is kept while something made from it is still needed. The order path, a gateway's takeover and end of day have drawn no new finding since round 2.

## 15. After the choice: step 0's results, the decisions of 2026-12-02, and the tasks

### Step 0 (#519)

Measured on the development laptop, the matching hop only. The figures and their limits are in `performance-targets.md` ("Architecture 1's changes on the order path, and the snapshot pause").

- **The three changes on the order path** (a 256-byte client block, the output recorded off the matching thread, the log position in each output record), at 5,000 orders/s with busy-spinning threads: 1–3 µs at p50 and 130–430 µs at p99.9. At p99 the runs overlap, so a cost there is likely but not shown. No allocation is added for each order.
- **A snapshot** stops acknowledgements for 286–314 ms at 1,000,000 resting orders today, and for 15–26 ms when only the followers write the state. A leader that restarts from a follower's snapshot is not built or tested (#521).
- **Not shown:** the production target. ADR 041's latency gate on the target hardware stays open.
- **The user's decision:** "Architecture 1 is approved" (2026-12-01).

### The user's decisions on 2026-12-02

| Decision | The user's words | Checkpoint on #514 |
|---|---|---|
| #518 is not fixed in `master` first | "Leave it for step 9" | 19 |
| No release from `master` until architecture 1 is built | "Keep the hold until architecture 1 is built" | 20 |
| The related tasks change as section 11 proposes | "Accept the table as is" | 21 |
| #493's branch stays local. None of its code is merged | "Keep it local" | 22 |
| The work with no task is filed | "File all ten" | 23 |
| Upgrades during trading get two tasks, one for a shard and one for a gateway | "File two tasks" | 24 |
| The choice is recorded in an ADR before #514 merges | "Write an ADR in #514 before it merges" | 25 |

### The tasks

| Task | What | Blocked by |
|---|---|---|
| #511 | Step 1: the identity with a log incarnation | |
| #537 | Busts and corrections through the log (split from #511 by the user, 2026-12-02, after its design review) | #511 |
| #533 | Step 1, second half (split from #511 by the user, 2026-12-02): the output on disk, gaps, pruning, readers by identity. #520, #513, #310, #523, #524, #525 and #526 are blocked by it too | #511 |
| #520 | Step 2: the client block, the aggregation cluster's order records | #511 |
| #513 | Step 3: gateways read their state back. *Status, 2026-12-03:* split by the user into #543 (the first half: the shard gives the epoch, and the log and the replica hold what a gateway reads back; built), #513 (the second half: the read-back at every start and takeover, the reset at Logon, and the removal of the session journal and the spare's replay; built) and #547 (the takeover as one request; open). The design is [ADR 056](../system-design/system/decisions/056-gateways-read-state-back.md): a session's sequence numbers do not continue across the loss of its gateway, and there are no session marks | #511, #520 |
| #522 | Step 4: several gateways, the totals, the breach levels | #520, #513 |
| #523 | Step 5: `CLOSE_DAY` as one command, settlement from the output | #511, #520 |
| #524 | Step 6: audit, the feed and Kafka on the new identity | #511, #520 |
| #310 | Step 7: RFQ on a cluster of its own | #511 |
| #525 | Step 8: moves at rest, and after a shard is lost | #511, #520, #521 |
| #526 | Step 9: the other persistent paths are retired | Every other step |
| #521 | A snapshot that does not stop the matching service | |
| #527 | The side as sent in the client block (SP2 short sales) | #520 |
| #490 | A marker and an incarnation on each store that remains | #511 |
| #528 | Control records name their attempt (#493's finding 5) | |
| #529 | The orchestrator gives session processes a readiness file | |
| #530 | Upgrade a matching shard while it trades (item 12): the switch entry, one short election, the pause target | #511 |
| #531 | Upgrade a gateway without disconnecting its sessions (item 12): the handover between two library processes | #513 |

- **Closed without being built:** #493 and #512.
- **Close with a step:** #515, #516 and #517 with #513; #347 with #520; #518 with #526.
- **The blockers are a first reading** of what each step needs. Each is checked when the step's design is written.

### What has no task

- **Busts, corrections and collar changes through the log** (item 1). It was a point to settle in #511's design. The user decided on 2026-12-02: busts and corrections in #537 (first in #511, then split from it after its design review), the collar change's sender in #534.
- **The constitution's lines that change** (section 12, item 6). Each is decided by the user in the step that changes it.

### Two findings on retention, not folded into the design

Codex's third run (2026-12-02, on the branch with ADR 054) found two faults in section 5's retention rules. The user stopped this document's review on 2026-12-01, so sections 5 and 7 are not changed. Both are points to settle in the design of the step that builds them.

- **Pruning by the gap-free output alone is not enough** (item 2, R8). To fill a gap in the recorded output, a member replays the log from a snapshot taken before the gap. So a member must also keep a snapshot from before its earliest unfilled gap, and the log from that snapshot on. A later snapshot cannot make the missing output again. Owned by #533 (#511 until the split of 2026-12-02).
- **A reader that is inside the kept output can still miss a client block** (items 1, 2 and 4, R8). The output names only the log position of the client block, and R8 lets the log be pruned once its output is recorded, whatever an aggregation replica's position. The log must be kept as long as the output that points into it, or the block kept beside the output. Owned by #520.

### The decision record

[ADR 054](../system-design/system/decisions/054-shard-log-only-truth.md) records the choice (the user, 2026-12-02: "Write an ADR in #514 before it merges"). The ADRs that it changes (001, 005, 010, 011, 013, 020, 022, 025, 026, 027, 028, 037, 040, 041, 043, 044, 045, 048, 049, 052) each carry a note, and are rewritten by the step that builds the change.
