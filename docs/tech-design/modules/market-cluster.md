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
| A trade id on the drop copy | `ArtioTradeCaptureReportBuilder`, from `DropCopyTradeRecord.matchIncarnation` | `TradePairingCoordinator` takes it from the fill's event |
| A trade id on market data | `AbstractStandardMdFormatPlugin` (tag 278), `SbeDefaultPlugin` (`tradeIncarnation`) | `MatchingEventListener.onLogIncarnation(shard, incarnation)`, which `MarketDataClusterFeed` (`market-app`) calls before a shard's first record and when its incarnation changes; `MdFixAcceptorBridge` and `MdSbeEventDispatcher` keep it by shard (`VenueIds.shardOfTrade`) |

`VenueIds` is in `market-api`. Where `logIncarnation` is 0 (no cluster), every id is as it was.

## 3. Threading and allocation

- Everything in the service runs on the service thread. `incarnation()`, `incarnationCount()`, `otherVersionRequests()` and `commandRangeUsed()` may be read from any thread: `ClusterMemberConfiguration.matchingClusterMeters` publishes the gauges `matching.cluster.command-range.used`, `matching.cluster.log.incarnations` and `matching.cluster.requests.other-version`, each with a `shard` label (`observability.md` §7).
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
| `ClusterDirectoryFormat` | The marker's own version, `DIRECTORY_FORMAT` = 2 |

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
| `MatchingClusterOutputPruneTest` | A snapshot, a lost record, a snapshot and a prune: the prune stops at the first snapshot and the gap is filled from it; with no gap the prune reaches the second; the member restarts after the prune and records |
| `MatchingClusterOutputRefusalTest` | A recording with records that the log did not make stops its member, nothing is appended, the others go on; a lost end is refused at the fork |
| `OutputRecorderTest` | A recording of another log, and two recordings, are refused |
| `OutputRecordingScanTest`, `OutputGapFillerTest` | The reader's rules; where a fill starts, a seeded member included; which snapshot a prune keeps; what counts as a record |
| `MatchingInstrumentsRecipeTest` (`market-app`) | The replica recipe and the second venue |

