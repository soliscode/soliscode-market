# market-aggregation Module Design

> Java design for the `market-aggregation` module: a replica of the aggregation cluster (ADR 054, decision 4; ADR 055). T-0539 built its first half: the process, its reading, the order records and the checkpoints. The totals, the publications to gateways and the deciding replica are T-0522; gateways read their state back from a replica since T-0513 (ADR 056, sections 4 and 5: at every start and takeover, and a session's report tail at its Logon), through `ReadBackClient`. The design and its reasons are in ADR 055; this page says where each part is in the code.

**Package:** `com.soliscode.market.aggregation`

**Depends on:** `market-api`, `market-cluster` (the readers of a member's recordings, and the cluster client that follows a shard's leader) and `market-transport` (the event codec). No Spring, and no `io.aeron.cluster` import. `market-app` runs a replica as the role `aggregation-replica` (`AggregationReplicaConfiguration`).

---

## 1. Classes

| Class | Responsibility |
|---|---|
| `Replica` | One replica. T-0588: `onStep` sets a `Step` run on the applying thread after each turn (the deciding replica's, `market-app`); its fault is logged and the replica reads on. The constructor loads the newest checkpoint and throws if it is refused. `start` opens the Aeron client, the leader watch and the checkpoint server, and starts the applying thread. That thread starts from a checkpoint, a peer's or nothing, then reads every shard, writes checkpoints, keeps the readiness file, and stops everything at a reader's error (`stoppedBecause`). `inspect` runs a reader of the records on the applying thread; `checkpointNow` asks for a checkpoint |
| `ReplicaSettings`, `ShardSource` | What a replica is started with. A `ShardSource` is a shard's hosts and base port; a member's archive control channel and the ingress endpoints follow from the member's port layout |
| `OrderRecords` | The state: every open order's record by its name (the shard and the number of its entry's first output record), the indexes by `(SenderCompID, ClOrdID)` and by order id within a shard, each shard's place, the instruments marked as moved, and the shards that the state is incomplete from. `report` is ADR 055's table of section 4. The counts of reports passed by and of clashes are kept apart: they are not part of the state |
| `OrderRecord` | One order: its origin, the block's bytes, the current `ClOrdID`, the open and done quantities, and whether it is suspended or was replaced. T-0543: the block in force (an accepted replace's becomes the record's), the previous `ClOrdID`, the fills' value, and the log position of the replace whose block it has |
| `ReadBackState` (T-0543, ADR 056 section 3) | What a gateway reads back beside the records, in `OrderRecords.readBack()`: the used `ClOrdID`s with their retention, each producer's highest order-id count and latest fence record in each shard, each session's state in each shard, and its report tail. `settle` applies the tail's rule to every tail: a checkpoint and an answer are made from the settled form |
| `ReadBackProtocol`, `ReadBackServer`, `ReadBackClient` (T-0543, ADR 056 section 4) | A gateway's three requests and their answers: the messages and the bodies, the thread that answers (the body is assembled on the applying thread through `Replica.inspect`, and sent in chunks), and the client. Since T-0513 a gateway uses it (`GatewayReadBack`, `GatewayLogons` and `GatewayReadBackConfiguration` in `market-app`): the heading to choose a replica, the state as of its fence at each start and takeover, and a session's tail at its Logon |
| `RecordApplier` | Applies one output record with its entry: an entry's block makes a record at the entry's first output record (`OrderRecords.firstOfEntry`), an execution report (event type 1 only) changes or ends one, a move's fence ends an instrument's. The block's bytes are written again from the decoded block by `ClientBlock`, which writes one layout for one order |
| `CheckpointFile` | The checkpoint's layout: a mark, the format version (2 since T-0543, which added the read-back state after the records; 5 since T-0587, with the blocks and breach states after the totals; 6 since T-0588, with shard 0's pending breach releases after them; 8 since T-0617, with RFQ's place at the end of the body, not in the heading, which `progress()` and the copy's trial read), the whole length, the heading (places, incomplete marks), the moved instruments, the records in the order of their names, and a CRC-32C. `check` refuses a file before a record of it is read. `heading`, `headingBytes` and `parseHeading` serve the copy between replicas |
| `CheckpointStore` | A directory of checkpoints named by a count. `write` and `install` go through a temporary file, a force, an atomic rename and a force of the directory. `load` never passes over a refused newest file. The history (two newest, and one for each hour of `checkpoint-history`) counts back from the newest file's time on disk |
| `ShardReader` | Reads one shard from the member that the rule names: the highest id that is not the leader, whose archive answers, and whose recording holds the place (`MemberRecordings.survey`). It moves when its member becomes the leader or stops serving it, applies the rule again every 10 seconds, passes by a member that cannot serve it, and waits when none can. It never reads the leader of a shard with several members. A recording's own errors are thrown |
| `LeaderWatch` | A cluster client for each shard that sends nothing (`ClusterCommandClient`, producer 0), each on a thread and an egress stream of its own. A leader that its client has not vouched for in 2 seconds is not known. A shard of one member has none |
| `CheckpointServer`, `CheckpointClient`, `CheckpointCopy` | The copy of a checkpoint between replicas (ADR 055, section 8): the messages, the thread that answers a peer, and the requester, which ranks the peers' headings, copies, checks, tries the copy with `ShardReader`s that apply nothing, and installs it |
| `CheckpointPlacesMain` | The operator's command line that lists a directory's checkpoints with their place in each shard (ADR 055, section 7: a restore) |
| `AggregationException` | Why a replica stops or refuses a checkpoint |
| `BlockStates` (T-0587, ADR 059 sections 3 and 6; T-0588) | T-0588 (ADR 060, section 4): also shard 0's pending release for each firm and limit (`release`, `pendingReleases`), set by a `BREACH_RELEASE_ACK` and cleared by a shard-0 `BREACH_LEVEL_ACK` of that firm and limit that names it or a later one (`executionTimestampNs`), written to a checkpoint (not a read-back's answer); and, in memory only, each key's last breach record (`lastBreachRecord`), for the decider's resend rule. Before T-0588: | A replica's blocks and breach states, by shard, made only from the shards' `KILL_SWITCH_ACK` and `BREACH_LEVEL_ACK` records (`RecordApplier`): for each blocked kill-switch target its latest record and the record that began its continuous block (a repeat does not move it, a release removes the row); for each firm and limit the latest record's values and the record from which it has been refusing (`REJECT_NEW` or stronger). In `OrderRecords.blockStates()`, in the checkpoint after the totals (format 5), and in the read-back's state (protocol 4: `ReadBackProtocol.Block`, `Breach`, and each open order's origin record number, which a gateway's sweep compares). Ordered maps, so equal places give equal bytes |

## 2. Threads

| Thread | Does |
|---|---|
| `aggregation-replica` | Everything that touches the records: the start, every shard's reader, the applier, checkpoints, the readiness file. A connection to a member's archive that does not answer holds this thread for up to 2 seconds, and with it the other shards |
| `aggregation-leader-watch-<shard>` | One for each shard of several members: connects and polls that shard's cluster client. Neither a long checkpoint write nor another shard's missing leader times its session out |
| `aggregation-checkpoint-server` | Answers one peer's request at a time, reading the checkpoint's file from disk |
| `aggregation-read-back-server` (T-0543) | Answers one gateway's request at a time. It reads none of the state itself: the applying thread makes the answer's bytes between two records, and this thread sends them |

The getters of `Replica` read values that the applying thread publishes (`openRecords`, `reportsPassedBy`, `place`, and so on); the gauges use only these.

## 3. Streams

A replica is a client of several members' archives and of several clusters at once. **Each connection has an answer stream of its own.** With one channel and one stream for all of them, one connection took another's answers, and the reader of shard 0 was handed shard 1's records (found by `ReplicaClusterTest`).

| Stream | Use |
|---|---|
| 4210, 4211 | A request for a checkpoint, and its answer |
| 4212, 4213 | A gateway's request (T-0543), and its answer |
| 4220 + 4 × shard, + 0 to 2 | The replay of the shard's output, of its log, and of a survey's first record |
| 4240 + shard | The egress of the shard's cluster to the leader watch |
| 4400 + 16 × shard + member | The answers of that member's archive |

In `market-cluster`, 4200 is the output recording, 4201 the member's own replays and 4202 the marker that names the log's recording.

## 4. Tests

| Test | Shows |
|---|---|
| `OrderRecordsTest` | Each row of ADR 055's table; a clash by key and by order id; a move's fence; a report with no record; an entry met once |
| `RecordApplierTest` | Records as a shard writes them: one record for an entry, a restart from a checkpoint written in the middle of an entry's records (and the same bytes as without the stop), a phase change that is not read as a report, a suspended order, a fence, a record of another format version |
| `CheckpointFileTest`, `CheckpointStoreTest` | A state read back whole; one file for a state, byte for byte; each refusal (another version, a wrong mark, a changed byte, a cut or longer file); the newest refused stops the load; the history; a copy checked before it is installed; the operator's list of places |
| `CheckpointCopyTest`, `CheckpointClientTest` | The copy between replicas over Aeron, on a media driver of the test's own: a copy of many chunks, the complete peer before the furthest, a peer with none, a silent peer waited for, a peer of another version, a checkpoint gone between its heading and the copy, a chunk out of place |
| `ReplacedAndFilledRecordsTest`, `ReadBackStateTest`, `ReportTailTest` (T-0543) | ADR 056, section 3: the switch to a replace's block (once for an entry, across a restart too), the fills' value and a bust, a suspended order's end; where used `ClOrdID`s come from, their retention by each shard's own time; the producers' counts and fence records; logon, logoff, a displaced connection's logoff, a fence; the tail's rule (the hold, only the gateway's entries in that shard, nothing leaves after a gateway's last entry, a log time that goes back, the day end) |
| `CheckpointBytesTest` (T-0543) | One script with all of it, applied in five interleavings of two shards, restarted from a checkpoint after every record, and touched or not: the checkpoints are equal byte for byte |
| `ReadBackAnswersTest` (T-0543) | A gateway's three requests against `ReadBackClient` over Aeron: the heading, the state as of a fence (and each way it is not at the fence), a tail as of the asker's places, an answer of many chunks, another version, bad requests, no server |
| `BlockStatesRecordsTest` (T-0587) | Kill switches and releases, repeats that do not move the first record, breach states and their refusing record, a row removed by a release or an empty state; a checkpoint and a read-back with them; equal places, equal checkpoints |
| `ReplicaStartTest` | Box 5: a checkpoint of another format, or with more shards than are set, stops the start, and the file is left as it is |
| `ReplicaClusterTest` | Two shards of three members. Box 1 against a client of the cluster, and box 3: a script of orders whose outcome the test works out; exactly the open orders with their blocks and quantities; a second replica copies the first one's checkpoint; equal bytes at equal places; the same follower for both; a stop and a start from its own checkpoint. The moves: the read member stops, comes back, and the leader stops. A checkpoint of another log stops the replica |
| `ReplicaSeededMembersTest` (package `com.soliscode.market.cluster`, for the fixtures it shares) | Boxes 2 and 4: every member seeded by hand; the replica that kept its checkpoint has the old order as sent, and its fill ends the record; a replica with no checkpoint reads every block from the oldest kept record, is marked incomplete, and lacks the old order. A replica stopped early has a place that no follower holds: it waits and is not ready, and its checkpoint, copied by a peer, is refused by the copy's trial |
| `AggregationReplicaSystemTest` (`market-system-tests`) | Box 1 over the FIX wire, with two replicas as orchestrated processes |

**Not tested** (ADR 055, "As built"): a restore of a shard's log end to end with a replica; a member passed by because its recording starts after the place while another follower holds it; a shard without a leader beside one with a leader; that a replica keeps up while a shard trades (the benchmark's reader does).

## 5. The venue's consumers (T-0524, ADR 063)

- **`OutputFollower`** takes a consumer's `Rules`: `StartPlaces` (the place saved for a shard in a log, by the log's first incarnation, used while nothing has been given), `stopWhenBehind` (R8: stop, rather than wait, when every follower answers and starts after the place) and a `ForkList` (`market.output.resume-after-fork`, parsed by `ForkList.parse`). `startPolled` and `poll` run it on its owner's thread, with no thread of its own: audit and the event feed drive it so, and nothing is queued between the reader and the consumer. Settlement keeps `Rules.FROM_THE_FIRST` and its own thread.
- **`ShardReader.Rules`** carries the same to each shard's reader; the replicas keep `Rules.REPLICA` (their own place, waiting when behind, no fork taken up at).
- Tests: `OutputFollowerClusterTest` (a polled follower after a saved place; another log's place not taken; the listed forks).

## 6. RFQ's output (T-0617, ADR 067)

| Class | Change |
|---|---|
| `RfqOutput` | The one reader of RFQ's recorded output for every RFQ consumer: an `OutputFollower` with one source (RFQ's cluster, `RfqProtocol.SHAPE`) at index 0, its places, start places and forks given under shard 15. Hands on each `OUT_EVENT` record as an `RfqEvent` stamped with its record number and log incarnation, with its `Place`; other kinds are passed over. Runs on its own thread (`start`) or polled (`startPolled`, `poll`); `caughtUp`, `failure`, `place`. `contextUpTo(settings, recordNumber, handler)`: a reader from the first record that hands on the context records (`PARTICIPANT`, `RFQ_CONTEXT`) only, closed at that record number or at the recording's end: a consumer's first pass before it reads from its saved place. `settings(hosts, basePort, ...)` builds the follower's settings |
| `ReplicaSettings` | `rfqOutput`: RFQ's cluster and the replica's reader settings; none, no RFQ is read (and `market-app` launches no driver for it) |
| `Replica` | Polls RFQ's reader on the applying thread beside the shards. With no RFQ place for this log (a saved place of another first incarnation is not used) it reads RFQ from its first record. An error of RFQ's reader stops that reader alone and is kept as `rfqFailure()`; the replica reads on. `rfqPlace()` for the gauges |
| `OrderRecords` | `rfqApplied`: a `TRADE_EXECUTED` leg counts into the totals under `Totals.RFQ_PRODUCER` (producer 0), its position `(account, instrument, 0)` and its daily volume under RFQ's source slot (the one after the matching shards), valued by the leg's notional basis; an `EOD_CUT` marker ends RFQ's slot's day. Keeps RFQ's place, saved in the checkpoint |
| `Totals`, `TotalsProtocol`, `ReadBackProtocol` | `RFQ_PRODUCER` = 0, which no gateway has. Publications and read-back answers leave out RFQ's rows, as they leave out the subscriber's own producer's: a gateway keeps counting RFQ legs itself. The formats are unchanged |

Gauges (`market-app`): `aggregation.replica.rfq.record` (RFQ's last record applied) and `aggregation.replica.rfq.stopped` (`observability.md`).

Tests: `RfqOutputTest` (stamped records, rules and places under shard 15, one source, `contextUpTo`), `RfqTotalsTest` (legs under producer 0, a cut ends RFQ's day, publications and read-backs without RFQ, the checkpoint's place, a place of another log not used), `CheckpointFileTest`, `ReplicaRfqClusterTest` (a real one-member RFQ cluster beside a matching shard: RFQ trades in the replica's totals).

**Not handled** (to file): when RFQ's log is replaced under a running venue, a replica keeps the old log's rows and reads the new log from its first record, so its totals count those trades twice.
