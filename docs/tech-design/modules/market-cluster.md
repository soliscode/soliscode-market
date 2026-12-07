# market-cluster Module Design

> Java design for the `market-cluster` module: matching as an Aeron Cluster service (ADR 041), one cluster for each shard. It holds every `io.aeron.cluster` import. Sections 1 to 4 cover the parts that T-0511 (ADR 054, step 1) built or changed: the format version, the log incarnation, the identity of an output record, the fill id's range, the directory marker and the fork command line (ADR 041, "The output's identity and the log incarnation"). Section 5 covers T-0533: the output recording, its recorder, the gap filler, pruning and the reader (ADR 041, "The output on disk").

**Package:** `com.soliscode.market.cluster`

---

## 1. Classes

| Class | Responsibility |
|---|---|
| `ClusterProtocol` | The layouts of ingress messages, acknowledgements and output records. `FORMAT_VERSION` is in the high byte of every kind (`versioned`, `versionOf`, `kindOf`). New in T-0511: the kinds `INCARNATION`, `FORK`, `INCARNATION_REPLY`, `OUT_INCARNATION`, the outcomes `NO_INCARNATION`, `WRONG_VERSION`, `EXHAUSTED`, `REFUSED`, the record header's shard, incarnation, count and log position, and `FILL_ID_COMMAND_LIMIT`. The longest record is 1,048 bytes |
| `MatchingClusteredService` | The service. `propose` sets the incarnation from the first proposal and answers each with the incarnation and the restore boundary. `fork` starts a new incarnation. `refuseVersion` answers a request of another format version. `refuseExhausted` answers an order, a cancel or a replace past the fill id's range. A book refresh takes a command number. The snapshot is version 4 and holds `LogIncarnations` and the last output position; any other version is refused |
| `LogIncarnations` | The list of a log's incarnations: each with its first command number, its fork entry's position and its restore boundary. `clashes` compares the 60 bits that an `ExecID` holds |
| `OutputStream` | Writes each record's identity into its header (`beginEntry` starts an entry's count at 0) and keeps the position of the last entry that wrote a record. `incarnationChanged` writes an `OUT_INCARNATION` record |
| `OutputStreamReader` | Skips a record of another format version or of a kind that it does not know, and gives the record's incarnation to its handlers (`recordIncarnation`) |
| `ClusterCommandClient` | Proposes an incarnation when it connects and after a reconnect, and sends no request before the answer. `sendFork`, `incarnation`, `restoreBoundary`, `askIncarnation`. It stops sending after `WRONG_VERSION`. It gives `ClusterFormatCredentials` when it opens its session |
| `ClusterFormatCredentials`, `ClusterFormatAuthenticator` | The format version as the session's credentials, and the members' refusal of a session with others or none (`ConsensusModule.Context.authenticatorSupplier`), before anything of the client reaches the log |
| `ClusterDirectoryFormat` | The marker file `market-cluster-format` in a member's base directory, beside Aeron's `cluster` and `archive` directories. `MatchingClusterMember.launch` checks it before it starts Aeron |
| `ClusterSessionTransport`, `MarketDataStreamReader` | Give each event, and each market-data record, its record's incarnation (`MatchingEvent.logIncarnation`, `recordIncarnation`) |
| `ForkShardLogMain` | The operator's command line that forks a restored log. `fork(Shard, earlier, timeout)` is the logic, over a small interface that a test stands in for |

## 2. Where the ids are made

| Id | Made by | From |
|---|---|---|
| `ExecID` | `ArtioExecutionReportBuilder.derivedExecId` (`market-session`) | `VenueIds.execId(event.logIncarnation(), shard, record number)`; the shard and the record number are in `streamEventId`, which holds 48 bits of record number (the text has room for 56) |
| A trade id on a FIX `ExecutionReport` | `ArtioExecutionReportBuilder.tradeIdText` (Artio FIX 4.4), `OeFixFields.tagTradeId` (the plugin dialects) | `VenueIds.tradeId(event.logIncarnation(), event.fillId())` |
| A trade id on FIXP | `SbeReportEncoder` | `tradeReportId` and `tradeIncarnation` |
| A trade id on the drop copy | `ArtioTradeCaptureReportBuilder`, from `DropCopyTradeRecord.matchIncarnation` | `DropCopyPairer` takes it from the fill's record (T-0606; `TradePairingCoordinator` before it) |
| A trade id on market data | `AbstractStandardMdFormatPlugin` (tag 278), `SbeDefaultPlugin` (`tradeIncarnation`) | `MatchingEventListener.onLogIncarnation(shard, incarnation)`, which `MarketDataClusterFeed` (`market-app`) calls before a shard's first record and when its incarnation changes; `MdFixAcceptorBridge` and `MdSbeEventDispatcher` keep it by shard (`VenueIds.shardOfTrade`) |

`VenueIds` is in `market-api`. Where `logIncarnation` is 0 (no cluster), every id is as it was.

## 3. Threading and allocation

- Everything in the service runs on the service thread. `incarnation()`, `incarnationCount()`, `otherVersionRequests()`, `malformedRequests()` (T-0520, the gauge `matching.cluster.requests.malformed`) and `commandRangeUsed()` may be read from any thread: `ClusterMemberConfiguration.matchingClusterMeters` publishes the gauges `matching.cluster.command-range.used`, `matching.cluster.log.incarnations` and `matching.cluster.requests.other-version`, each with a `shard` label (`observability.md` §7).
- The record header's new fields are written into the encode buffer that was there. `refuseExhausted` reuses one `MutableMatchingEvent`. `LogIncarnations` grows only at a fork.
- `ClusterFormatAuthenticator` runs on the consensus module's thread, once for each session.

## 4. Tests

| Test | Shows |
|---|---|
| `MatchingClusteredServiceTest` (the T-0511 tests) | A request before the incarnation is refused, the first proposal sets it, a record's identity, two members' records are equal, a fork and its refusals, the snapshot, a request of another version, the fill id's range |
| `MatchingClusterIncarnationTest` | On three members: the same incarnation after a restart from the log and from a snapshot, no `ExecID` or trade id of a log before after emptied directories and after a restore with a fork, the restore boundary, a client with no format version refused, the client's handling of `NO_INCARNATION` and `WRONG_VERSION` |
| `ForkShardLogMainTest`, `ClusterDirectoryFormatTest`, `LogIncarnationsTest` | The fork command line's steps and failures, the marker, the list |
| `VenueIdsTest` (`market-api`) | The two texts |

## 5. The output on disk (T-0533)

### 5.1 Classes

| Class | Responsibility |
|---|---|
| `OutputStream` | The service's side of the recording. While it owns the recording's publication it offers record `n` only when `n` is the next record that the recording needs, and never waits; a failed offer is made again from the ring in `doWork`, at most 256 records a turn. In `publish`, before a ring slot is overwritten, it gives the publication back if that slot holds the record that the recording needs (`giveBack`). `consider` answers an offer of the publication: refuse (the lost-end rule by the fork record's number, or the recording's last record differs from the ring's), wait (the record is not made yet), decline (the ring cannot settle it), or take. `fill` makes it the stream of a filler: it compares the record before the gap with the recording's last, byte for byte, and writes the records of the gap to a `FillSink` |
| `RecordingHandover` | One atomic state that says who owns the publication: `RECORDER`, `OFFERED`, `SERVICE`, `DECLINED`, `ASKED_BACK`, `REFUSED`. The fields that a state hands over are written before it and read only after it |
| `OutputRecorder` | The member's recorder thread (`output-recorder-<member>`). `open` finds the recording by stream and alias, cuts off a torn end, extends it, and makes the first offer; `step` follows the handover's state; `fill` runs an `OutputGapFiller` and offers again; `prune` forces the recording, the pinned snapshot, the recording log, the catalog and the archive directory to disk and then purges log segments. A failure closes the session's clients and tries again after a second (`RETRYING`); a `RecordingRefusedException` stops the member (`REFUSED`). Its getters are the gauges |
| `OutputGapFiller` | Runs a second service (`MatchingClusteredService.detachedCopy`, `startDetached`, `applyLogged`) over a venue from the member's replica factory, from a snapshot or the log's start, and applies the member's log recording up to the position that the live service has applied (`advance`). `base` and `oldest` pick the snapshot |
| `MemberArchive` | What the recorder reads from the member's archive and cluster directory: the service's snapshots with their record numbers (the cluster's own part of a snapshot is skipped up to its end marker), the log's recording, and `replay` of a stretch of any recording with a start and a length, asked for again when the archive ends it early. `forceSegments` and `forceNames` are the `FileChannel.force` calls |
| `OutputRecording` | The stream id (4200), the alias, and `readEnd`: the recording's last whole record, read from the start of its last term |
| `OutputRecordingReader`, `OutputRecordingScan` | The reader over a member's archive, and its rules without Aeron (`Place`, the search for the place, the checks, the reasons to stop: `OutputRecordingException.Reason`) |
| `MatchingClusterMember.Recording` | How a member records: the replica factory, the prune interval, and the term lengths that tests make small |
| `LogIncarnations` | Also keeps the number of each fork's record (`forkRecordAfter`), in the snapshot (version 5) |
| `ClusterDirectoryFormat` | The marker's own version, `DIRECTORY_FORMAT` = 2 (3 since T-0520) |

In `market-app`, `ClusterMemberConfiguration.replicaFactory` builds the second venue from `MatchingInstrumentsRecipe.replica()`: the same recipe without meters, and none at all where the processors write to an event log or journal. `market.cluster.log-prune-interval` and the seven gauges are wired there.

### 5.2 Threads and allocation

- **The service thread** does, for each record: one comparison and one offer while it owns the publication; one volatile read (`RecordingHandover.state`) while it does not. It allocates nothing for the recording. A refusal allocates its message, once.
- **The recorder thread** owns an Aeron client and an archive client of its own. It allocates freely: the filler's second venue, the snapshot's bytes, the replays.
- **The archive's thread** writes the recording. The filler's replays of the log and a reader's replay run on it too (`ArchiveThreadingMode.SHARED`); what that costs in acknowledgement latency is in `performance-targets.md`.
- A refused member is closed on a thread of its own (`cluster-member-<id>-stop`): `close` stops the recorder, whose thread asked for it.

### 5.3 Tests

| Test | Shows |
|---|---|
| `OutputStreamRecordingTest` | The stream's rules against a real publication: order, an offer made again, the publication given back on an overrun and when asked, the comparison of the last record, the lost-end rule (at the offer, at the fork, not for a record of the window), the snapshot shortcut and a recording that ends inside an entry, the filler's stream |
| `MatchingClusterOutputRecordingTest` | Three members: equal recordings byte for byte; a stalled recorder and a held recorder thread with acknowledgements going on, and the gap filled; a reader after an identity from every member; a leader change during a fill; a recording that the archive stops is extended; a last frame that is not a record is cut off; a member with no second venue goes on matching and reports that it cannot fill |
| `MatchingClusterOutputPruneTest` | (Rewritten by T-0520 for a seeded member, section 6.3.) A snapshot, a lost record, a snapshot and a prune: the prune stops at the first snapshot and the gap is filled from it; with no gap the prune reaches the second; the member restarts after the prune and records |
| `MatchingClusterOutputRefusalTest` | A recording with records that the log did not make stops its member, nothing is appended, the others go on; a lost end is refused at the fork |
| `OutputRecorderTest` | A recording of another log, and two recordings, are refused |
| `OutputRecordingScanTest`, `OutputGapFillerTest` | The reader's rules; where a fill starts, a seeded member included; which snapshot a prune keeps; what counts as a record |
| `MatchingInstrumentsRecipeTest` (`market-app`) | The replica recipe and the second venue |

## 6. The client block in the log entry (T-0520)

The design and its reasons are in ADR 041, "The client block in the log entry"; the layouts are in `api-contracts.md`, "A matching shard's log entry and the client block".

### 6.1 Classes

| Class | Responsibility |
|---|---|
| `ClusterProtocol` | `FORMAT_VERSION` 2. `MAX_MESSAGE_LENGTH` 2,048 (it was 512), `COMMAND_LENGTH` 164, `MAX_BLOCK_LENGTH` 1,864 (`ClientBlock.MAX_LENGTH`). The ingress kind `SUSPENDED` (12) and the record kind `OUT_SUSPENDED` (6); 13 and 7 are kept for the cancel (T-0496). `wholeEntry` and `shortestBody`: the lengths that each kind can have |
| `MatchingClusteredService` | `onSessionMessage` drops a message shorter than a header before it reads the kind, and checks each entry's length (`wholeEntry`): a numbered request of a wrong length takes its number and is acknowledged `REFUSED` unread, any other is dropped (`dropMalformed`, `malformedRequests()`). `applyCommand`, `refuseExhausted`, `applyArriving` and `tap` copy the command's 164 bytes and never a block. A `SUSPENDED` entry calls `OutputStream.suspended()` and nothing else, past the fill id's range too |
| `OutputStream` | `suspended()` writes a record that is its header alone |
| `OutputRecording` | `bodyLength` knows `OUT_SUSPENDED` (0 bytes), so the end scan and the reader by identity take it for a record. `firstEntryPosition` reads the log position of the recording's first record |
| `OutputRecorder` | `keepFrom`: a prune goes no further than the older of the pinned snapshot's position and the last byte of the first record's entry. The first record is read from disk at each prune |
| `ClusterCommandClient` | `send(command, block, length)` and `sendSuspended(block, length)`. The outbox is a ring of bytes (512 for each request that it may hold, at least two entries of the longest length) with each request's start and length; a request is never split over the ring's end, and `enqueue` returns -1 when the oldest unacknowledged request's bytes would be overwritten |
| `ClusterSessionTransport`, `ShardedClusterTransport` | `Transport.send(command, block)` and `sendSuspended`. A command held while its instrument cuts over is held with a copy of its block, and a suspended order's block in the same queue (`Held`) |
| `ClientBlockReader` | Reads the entries that output records point at: one bounded replay of the log's recording for the records of one poll, from a position that is the end of an earlier entry (`OutputRecordingScan.positionBelow`) to the last record's position. `Walk` matches entries with places by where they end, and refuses with a `ClientBlockException` that names the entry. Only `OutputRecordingReader` calls it |
| `OutputRecordingReader` | `openWithBlocks`: keeps the records that a poll delivers, reads their entries, and gives each record with its `ClientBlockReader.Entry`. The log's replays have a channel and a stream of their own (`MemberArchive.ofClient`), since a reader can be on another media driver than the member |
| `ClusterDirectoryFormat` | `DIRECTORY_FORMAT` = 3. The service's snapshot stays version 5 |

### 6.2 Threads and allocation

- **The service thread** does nothing new for an order with a block: the block is in the message that the cluster hands it, and is not touched. For a suspended order it writes one 44-byte record. `MatchingClusterClientBlockTest.theServiceThreadAllocatesNothingForABlock` and `MatchingClusterMigrationTest` (the tap, with the longest block on every order) measure no allocation.
- **The gateway's thread** copies the block into the client's outbox inside `ClusterSessionTransport.send`, under the transport's lock, so one `ClientBlock` serves every order.
- **A reader** allocates for each record and each entry, and asks the member's archive for one replay of the log for each poll that delivers records. Which member a reader reads, and the archive's threads, are with the first readers (T-0539, T-0513, T-0524).

### 6.3 Tests

| Test | Shows |
|---|---|
| `ClientBlockTest` (`market-api`) | The layout: every number and text read back, texts longer than 255 bytes whole, a text that the order lacks, the limit to the byte, and each refusal of a reader |
| `MatchingClusteredServiceTest` (the T-0520 tests) | A command with the longest block makes the same records and state as one without; the tap holds the command alone; a suspended order's entry reaches no book and writes one header-only record; every kind's short entry is refused or dropped, the same on two members and across a snapshot; a message shorter than a header or longer than the limit; the protocol's limits are the block's |
| `ClientBlockReaderTest` | The walk: an entry's block to each of its records, entries between passed, an entry with no block by design, and every refusal with the entry named |
| `MatchingClusterClientBlockTest` | Three members: blocks of every size (2,048-byte entries, over the MTU) and suspended orders read back whole on every member, past a gap that the filler fills; a resume inside one entry's records; a block of version 2 stops the reader, which names the entry; the outbox across a full ring and a leader change, and a recording that ends with a suspended order's record; held commands keep their blocks, in order; no allocation on the leader's service thread |
| `MatchingClusterOutputPruneTest` | On a member seeded from a snapshot: a prune moves the log's start and stops before the entry of the recording's first record, where the snapshot pin alone would have removed it; the gap is still filled; a reader reads every record's entry; a place before the kept log is refused |
| `MatchingClusterIncarnationTest` | After a restore and a fork, a consumer that resumes from a place in the lost end is stopped at the fork, and no entry is read for it |
| `MatchingClusterMigrationTest` | The live move with the longest block on every order |
| `FailoverRtoSystemTest` (`market-system-tests`) | An order sent over FIX with an `ExecInst` and an account is read back, with both, from a member's log |
| `NewOrderBlocksTest`, `ArtioFixTranslatorSuspendTest` (`market-session`) | The block that a FIX order makes, the refusal of an order too long, a suspended order's entry and its failure |

## 7. For readers on other hosts (T-0539)

The design and its reasons are in ADR 055, sections 2, 3 and 11. `market-aggregation` is the first user.

| Class | Responsibility |
|---|---|
| `OutputRecorder` | `nameLog`: a failure to name the log is counted (`logNameFailures`) and tried again at the housekeeping; the recording of the output goes on |
| `LogRecordingMarker` | Names the log's recording in a member's archive: a recording on stream 4202 whose channel's alias is `market-log-<recording id>`, holding one message. `ensure` (the recorder's thread, after the output recording is open and again at the housekeeping until the log is there) removes the markers of other recordings and writes this one; `find` gives a reader the id, and refuses a member with none or several |
| `MemberRecordings` | `survey` reads, without reading a recording through, the first record of the output recording, the log's recording that the archive names, and how far both are recorded. `Survey.holds` answers whether the recording can serve a place, by the reader's own rule (`OutputRecordingScan.startsBehind`); `reached` whether the member's log is recorded past the place's entry |
| `OutputRecordingReader` | `openFollowing`: as `openWithBlocks`, with the log's recording from the marker, and the records held until the log is read, at most once in an interval or when many wait. `held`, `replayPosition` |
| `ClientBlockReader` | An entry has its command's type. A new order's command with no block is refused (`ClientBlockException.Reason.NO_BLOCK`) |
| `MemberArchive` | A reader that is not the member (`ofClient`) waits 100 ms after a replay that the archive ended early, and adds its subscription before it asks for its first replay, and keeps it (`close`) |
| `ClusterCommandClient` | `connect` with an egress stream, for a process that is a client of several clusters |
| `ClusterDirectoryFormat` | `DIRECTORY_FORMAT` = 4: the order manager reports each order of a cancel of all once, so a log of format 3 replays to other output than it recorded |

**Tests:** `MatchingClusterLogMarkerTest` (three members: each names its log, a survey, a following reader gets every record with its block), `ClusterDirectoryFormatTest` (a directory of format 3 is refused), and `market-aggregation`'s cluster tests. `SpikeCluster` and `SpikeVenue` are public, and the module publishes a test-jar, for those tests.


## 8. The epoch that the shard gives, and the entries a gateway reads back (T-0543)

The design is ADR 056, sections 1 and 2, with "As built" for what differs. The wire layouts are in `ClusterProtocol`'s comments and in `api-contracts.md`.

| Class | Responsibility |
|---|---|
| `ClusterProtocol` | Format 3. The header is 28 bytes: the client's sequence number at offset 20. New ingress kinds `SUSPENDED_END` (13), `OPEN_EPOCH` (14, not numbered), `SESSION_LOGON` (15), `SESSION_LOGOFF` (16), `ALIVE` (17); `FENCE` (7) is gone and `FORK` (9) is not numbered any more. New egress kinds `EPOCH_GRANT` (26) and `REPLAY_REFUSED` (27). New output kinds `OUT_SUSPENDED_END` (7), `OUT_FENCE` (8), `OUT_SESSION` (9), `OUT_ALIVE` (10). `wholeEntry` knows each new kind's length |
| `ProducerMarks` | `open` gives a producer its next epoch: the higher of its last one plus one and the log's seconds. `admit` answers `STALE_EPOCH` for every epoch but the one given, and for a producer that never opened one |
| `MatchingClusteredService` | `openEpoch`: the grant, in log order, with a command number and the fence record. The new numbered kinds write one header-only record each and reach no engine. `onFork`: a fork is answered as request 0, a fork to the log's own incarnation changes nothing, and an applied fork tells every connected client the new incarnation. `replay`: a request below the ring is refused whole (`replayRefusals`). Snapshot version 6 |
| `OutputStream` | `fence`, `headerOnly`; `replay` returns the first record that the ring can give when the request starts before it, and counts from `ringFrom` on a member that started from a snapshot |
| `ClusterCommandClient` | Asks the shard for its epoch before its first numbered request, and again every half second with a new token until it is answered (`openEpoch` asks at once). A request's epoch and its number in the epoch are written when it is offered. `fenced`: a `STALE_EPOCH`, a later fence record of its producer (`fenceRecordSeen`), or, for a client that stops at a restore (`stopAtRestore`), another incarnation: it sends nothing more, and a send answers `FENCED`. Without `stopAtRestore`, another incarnation opens the epoch again. `aliveEvery`, `sendSession`, `sendSuspendedEnd`, `sendAlive`, and sends with the client's sequence number. `sendFork` is a control message |
| `OutputStreamReader` | `onFence` gives the fence records. `watchIncarnation` tells of a fork's record whose parent is the known incarnation, looked at before the record's number. `replayRefused`: the refused record is not asked for again (`refusedFrom`, `replayRefusals`) |
| `ClusterSessionTransport`, `ShardedClusterTransport` | `Transport`'s new sends. Each shard's client answers on stream 4260 plus the shard's index. `openEpoch(timeout)` asks and waits (a gateway's fence, at its start and at a takeover). A session entry goes to every shard; a suspended order's end is held with its instrument's queue during a move |
| `ClientBlockReader` | An entry has the client's sequence number, a session entry's session and a suspended end's order and reason |
| `OutputRecording` | The new record kinds are records |
| `ClusterDirectoryFormat` | `DIRECTORY_FORMAT` = 5 |
| `ForkShardLogMain` | One request, offered until the cluster takes it; no fence, no clock, no epoch |

**Threads and allocation.** The grant and the new entries are applied on the service thread; a grant logs one line (it allocates, and is not on the order path). The client's stamping of a request's epoch and number is two writes into the outbox when the request is offered. The allocation gate of the service thread is unchanged (`MatchingClusterClientBlockTest`).

**Tests:** `ProducerMarksTest` and `MatchingClusteredServiceTest` (no epoch twice, the grant and its fence record, the new entries, a fork that is not numbered, the replay refusal, each refused older format), `ClusterEpochFenceTest` (real clusters: the old process is fenced while it still runs, an idle one learns it from the output, fence records around the grant, a lost request for an epoch, a process that only reads opens none, a changed incarnation stops a gateway and makes another producer open again), `ClusterSessionEntriesTest` (alive entries, a session entry to every shard, a consumer behind the leader's ring), `OutputStreamReaderTest` (the new records give no event, the restore watch, a refused record is not asked for again), `MatchingClusterClientBlockTest` (the client's sequence number and each new entry read back from a member's log; the recorder, the gap filler and three members compared on a stream with the new records), `MatchingClusterIncarnationTest` (a restored log that is forked: the fork's record follows the restored log's last, and a reader by identity reads through it).

## A gateway holds a shard's output while it reads its state back (T-0513)

ADR 056, section 4 ("Section 4 as built"). A gateway's transport of each shard reads nothing of the output until the shard has given the gateway's epoch, keeps every event after the gateway's fence record, unapplied, and gives them to the gateway once it has built its state from a replica's answer. The steps are driven by `GatewayReadBack` in `market-app`. No other consumer holds its output.

| Class | Responsibility |
|---|---|
| `KeptEvents` (new) | The events of a shard's output that a gateway keeps during its read-back: a queue off the heap, in the output's order, 192 bytes an event, in chunks of 4,096 events that are made as it grows and let go as it is read, with a bound on how many it holds (`market.session.read-back.kept-records`, 1,000,000: about 190 MB for a shard). One thread |
| `ClusterSessionTransport` | The hold and its release. `holdOutput(limit)`, before the first poll: the consumer reads nothing until `holdFrom`. `holdFrom(afterRecord)`: keeps every event after that record (the gateway's fence record). `holdFromNextRecord()`: starts the hold again from the next record that arrives, after the kept events were lost. `heldAfter()`, `holding()`. `heldOverflowed()`: more events arrived than may be kept, or the leader could not fill a hole; what was kept is dropped. `release(place)`: the kept events up to `place` are dropped, those after it are given to the consumer in order, and the stream goes on. `onOutputLost(listener)`: told once, on the consumer thread, when a released consumer has a hole that the leader cannot fill (a gateway then stops and reads back at its next start). `fenceIncarnation()`: with the fence record's number, the identity by which a gateway names its fence record to a replica. The asks may come from any thread; the consumer thread makes each change at its next poll |
| `OutputStreamReader` | `waitForStart()`: the reader delivers nothing until it is told where to start; a fork's record and a fence record are still looked at. `startAfter(recordNumber)`: every record up to it counts as delivered, and the leader is asked for what follows. `startAtNextRecord()`: starts at the next record that arrives. *(Before T-0513 a consumer asked the leader for the output from record 1, which a shard that had run for a while refused: a restarted gateway read no further.)* |
| `ClusterCommandClient` | `fenceIncarnation()`: the grant's incarnation of the fence record |

**Tests:** `KeptEventsTest`, `OutputStreamReaderTest` (the start that waits, after a record, at the next record), `ClusterSessionEntriesTest` (a hold and its release over real clusters, kept events that are lost).

## The shards' records of blocks (T-0587)

ADR 059, section 3, with its "As built". A member has no event log, so the engine's acknowledgement of a kill switch, a release or a breach level, which goes to the event log elsewhere, would not reach any gateway.

| Class | Responsibility |
|---|---|
| `MatchingClusteredService` | `applyCommand`: after a `KILL_SWITCH_*`, `KILL_SWITCH_RELEASE` or `BREACH_LEVEL` has been applied, writes its acknowledgement (`ControlAck` from `market-matching`, reused) to the output once, as an ordinary event (`KILL_SWITCH_ACK` or `BREACH_LEVEL_ACK`) with session 0, so every gateway and replica keeps it. An echo of the command: the service keeps nothing of it, and its snapshot does not change |

No new record kind and no directory-format change: the records are events of existing kinds. `OutputStreamReader` delivers them as any event; the session layer's poller takes them off the order path (`market-session`, "Breach levels and blocks from the log").

**Tests:** `MatchingClusteredServiceTest` (one record for each kill switch, release and breach level, with the command's values and session 0).

## The deciding replica's fence and an operator's release (T-0588)

ADR 060, sections 2 and 4.

| Class | Responsibility |
|---|---|
| `ClusterProtocol` | Format version 5: an `OPEN_EPOCH`'s body is 16 bytes, the asker's token and the lease token; an `EPOCH_GRANT` of epoch 0 is a refusal |
| `ProducerMarks` | Keeps each producer's highest lease token with its epoch and mark (snapshot version 8); `refuses` an open under a lower one; `open(…, leaseToken)` |
| `MatchingClusteredService` | `openEpoch`: an open under a lower lease token is answered with epoch 0, writing nothing and taking no command number. `applyCommand` also echoes a `BREACH_RELEASE` as `BREACH_RELEASE_ACK` (the engine applies nothing) |
| `ClusterCommandClient` | `leaseToken(token)`: the token each open carries; an epoch-0 answer fences the client (`Fenced.SUPERSEDED`) |

**Tests:** `ProducerMarksTest`, `ClusterLeaseTokenTest` (a real cluster: the old holder refused, its late open fenced without a grant, a repeated cancelling state cancelling once, a release echoed), `ClusterFormatAuthenticatorTest`.

## The output's retention, the readers' rules and reference prices (T-0524, ADR 063)

- **`OutputRecorder`** applies `market.cluster.output-retention` (`MatchingClusterMember.Recording.outputRetentionNanos`) once a minute on its own thread: `trimmedStart` finds the first segment file, from the front, last written within the retention (never the one holding the recorded position), and `purgeSegments` removes those before it. `trimNow` is a test hook. Tests: `OutputRetentionTest`.
- **`OutputRecordingScan.takeUpAtForks`**: the forks a reader takes up at when its place is past their restore boundary, found in the recording or not, with a listener (`ForkTakeUp`); `behindBy` words R8's error. Tests: `OutputRecordingScanTest`.
- **Reference prices**: a member's processors route `PRICE_REFERENCE` as phase changes are (`InstrumentProcessor.setVenueEventsRouted`, set by `MatchingInstrumentsRecipe` for a member), so it is in the output with session 0. Directory format 7.
- **Tests' fork**: `ShardLogForks` (test jar) runs `ForkShardLogMain` for other modules' tests; `SpikeCluster` sets each member's shard from its `SpikeVenue`.
