# market-cluster Module Design

> Java design for the `market-cluster` module: matching as an Aeron Cluster service (ADR 041), one cluster for each shard. It holds every `io.aeron.cluster` import. This document covers the parts that T-0511 (ADR 054, step 1) built or changed: the format version, the log incarnation, the identity of an output record, the fill id's range, the directory marker and the fork command line. The system design is ADR 041, "The output's identity and the log incarnation".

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
