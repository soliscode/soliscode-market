# Test Design: market-sequencer

> Source: `docs/tech-design/modules/market-sequencer.md`, `docs/system-design/system/decisions/010-sequencer.md`, `docs/system-design/system/decisions/011-lease-management.md`, `docs/tech-design/features/012-matching-ha.md`, `docs/system-design/system/constitution.md`, `docs/tech-design/reference/build-and-test.md`, `docs/tech-design/reference/java-conventions.md`, `docs/tech-design/reference/framework-patterns.md`
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `SequencerProcessorTest` | `com.soliscode.market.sequencer` | unit | 18 | Core drain loop, sequence numbering, frame-type discrimination, lease-check-on-write guard, batch drain limit, graceful shutdown flush |
| `SequencerAdminCommandHandlerTest` | `com.soliscode.market.sequencer` | unit | 10 | Fencing token validation, `OK` / `NOT_LEADER` response paths, state-mutating vs read-only command discrimination |
| `SequencerLogWriterTest` | `com.soliscode.market.sequencer` | unit | 8 | Frame format (8-byte seqNo + verbatim payload), roll cycle configuration, `flush()` and `close()` lifecycle, `lastIndex()` contract |
| `SequenceNumberStoreTest` | `com.soliscode.market.sequencer` | unit | 12 | Fresh start (no file → 0), round-trip persist/read, atomic rename crash safety, corrupt file fallback, overwrite on repeated writes |
| `EmbeddedSequencerTest` | `com.soliscode.market.sequencer` | unit | 8 | Monotonic increment, multi-threaded concurrent access, no gaps, `lastAssigned()` consistency |
| `SequencerMetricsTest` | `com.soliscode.market.sequencer` | unit | 5 | Counter slot name formatting for all four metrics, no double-claim guard |
| `SequencerProcessorIntegrationTest` | `com.soliscode.market.sequencer` | integration | 14 | End-to-end: frames enqueued on MPSC queue are written to a real (temp-dir) Chronicle Queue log with correct seqNo and verbatim payload; admin frame callback is invoked after append; shutdown persists sequence number |
| `SequencerRecoveryTest` | `com.soliscode.market.sequencer` | integration | 8 | Crash recovery (stale metadata file, log tail authoritative), clean restart from metadata, fresh start no-file case, sequence-number invariant (no reuse) |
| `SequencerLeaseGuardTest` | `com.soliscode.market.sequencer` | integration | 6 | `leaseCheckOnWrite=true` with revoked lease causes `System.exit(1)` (SecurityManager intercept), `leaseCheckOnWrite=false` bypasses guard, lease-held path proceeds normally |
| `SequencerProcessorBenchmark` | `com.soliscode.market.sequencer` | perf (JMH) | 3 | Throughput (ops/sec) and append latency (ns) for single-frame and batch-drain scenarios |

---

## Fixtures and Builders

### `FrameEnvelopeFixtures`

**Purpose:** Creates pre-built `FrameEnvelope` instances for matching-command and admin-command frame types.
**Used by:** `SequencerProcessorTest`, `SequencerProcessorIntegrationTest`, `SequencerAdminCommandHandlerTest`, `SequencerLeaseGuardTest`
**Key methods:**
- `matchingCommandFrame(int payloadSizeBytes)` — builds a `FrameEnvelope` with `frameType=0x01` and a `ByteBuffer` filled with deterministic bytes; `adminCommand=null`, `responseCallback=null`
- `adminCommandFrame(AdminCommand cmd, Consumer<AdminResponse> callback)` — builds a `FrameEnvelope` with `frameType=0x02`, the provided `AdminCommand`, and callback
- `opaqueBytes(int size)` — returns a `ByteBuffer` of fixed size filled with a repeating byte pattern (value = `size & 0xFF`); used to verify verbatim copy without inspecting payload semantics

### `MockLeaseManager`

**Purpose:** Provides a controllable `LeaseManager` stub for lease-state-dependent tests without an etcd dependency.
**Used by:** `SequencerProcessorTest`, `SequencerAdminCommandHandlerTest`, `SequencerLeaseGuardTest`
**Key methods:**
- `MockLeaseManager held()` — configures `isHeld()` to return `true` and `currentFencingToken()` to return a fixed token (e.g. `42L`)
- `MockLeaseManager notHeld()` — configures `isHeld()` to return `false`
- `MockLeaseManager revokeAfter(int calls)` — transitions from held to not-held after N calls to `isHeld()`, used to test mid-batch revocation

### `TempChronicleQueueDir`

**Purpose:** JUnit 5 `@TempDir`-based helper that creates an isolated Chronicle Queue directory per test and deletes it after the test.
**Used by:** `SequencerLogWriterTest`, `SequencerProcessorIntegrationTest`, `SequencerRecoveryTest`
**Key methods:**
- `path()` — returns the temp directory path as a `String`
- `openReader()` — opens a Chronicle Queue tailer on the same directory for assertion-side reads

### `SequencerProcessorBuilder`

**Purpose:** Fluent builder for `SequencerProcessor` instances with injected mocks, isolating each test from Chronicle Queue I/O when desired.
**Used by:** `SequencerProcessorTest`, `SequencerLeaseGuardTest`
**Key methods:**
- `withLogWriter(SequencerLogWriter writer)` — inject real or mock writer
- `withLeaseManager(LeaseManager lm)` — inject `MockLeaseManager`
- `withLeaseCheckOnWrite(boolean flag)` — toggle fencing guard
- `withShardId(int id)` — set shard identifier for metric slot names
- `build()` — returns a constructed `SequencerProcessor` (not yet started)

### `AdminCommandFixtures`

**Purpose:** Creates `AdminCommand` records for the full set of `AdminCommandType` values, covering both state-mutating and read-only subtypes.
**Used by:** `SequencerAdminCommandHandlerTest`
**Key methods:**
- `stateMutatingCommand(long correlationId)` — returns an `AdminCommand` with `commandType` where `isStateMutating()` is `true` (e.g. `INSTRUMENT_STATE_TRANSITION`)
- `readOnlyCommand(long correlationId)` — returns an `AdminCommand` with `commandType` where `isStateMutating()` is `false` (e.g. `QUERY_INSTRUMENT_STATE`)

---

## Unit Tests

### `SequencerProcessorTest`

**Tests:** `SequencerProcessor`
**Mocks:** `SequencerLogWriter` (Mockito mock), `SequencerAdminCommandHandler` (Mockito mock), `SequenceNumberStore` (Mockito mock), `LeaseManager` via `MockLeaseManager`, `CountersManager` (real, with in-memory buffers)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_assignSequenceNumbersMonotonically_when_multipleFramesEnqueued` | 5 matching-command frames enqueued | `logWriter.append()` called 5 times with seqNos 1, 2, 3, 4, 5 in order |
| `should_resumeFromPersistedSequenceNumber_when_startingWithStoredValue` | `sequenceNumberStore.read()` returns 99 | First assigned seqNo is 100; verified via `logWriter.append()` capture |
| `should_assignSequenceNumber1_when_startingFresh` | `sequenceNumberStore.read()` returns 0 | First assigned seqNo is 1 |
| `should_copyPayloadVerbatim_when_processingMatchingCommandFrame` | Single 144-byte matching-command frame | `logWriter.append()` receives the exact same bytes, verified via `ArgumentCaptor` |
| `should_notInvokeAdminHandler_when_frameTypeIsMatchingCommand` | Matching-command frame (0x01) enqueued | `adminHandler.onSequenced()` is never called (Mockito `verifyNoInteractions`) |
| `should_invokeAdminHandler_when_frameTypeIsAdminCommand` | Admin-command frame (0x02) with a populated `AdminCommand` and callback | `adminHandler.onSequenced(seqNo, adminCommand, callback)` called once with the assigned seqNo |
| `should_appendBeforeCallingAdminHandler_when_processingAdminCommandFrame` | Admin frame | Order of Mockito invocations: `logWriter.append()` before `adminHandler.onSequenced()` |
| `should_drainUpToDrainLimitPerIteration_when_queueHasMoreThanLimit` | 300 frames enqueued (drain limit = 256) | First `drainBatch()` call processes 256; remaining 44 available in next iteration |
| `should_updateCommandsSequencedCounter_when_frameAppended` | 3 frames processed | Agrona counter value at `commandsSequencedSlot` equals 3 |
| `should_updateDrainBatchSizeCounter_when_batchDrained` | Batch of 5 frames | Agrona counter at `drainBatchSizeSlot` equals 5 |
| `should_callFlushAndPersistSequenceNumber_when_stopCalledAndQueueDrained` | `stop()` called after 10 frames processed | `logWriter.flush()` called; `sequenceNumberStore.write(10)` called |
| `should_drainRemainingFramesAfterStop_when_shutdownRequested` | `stop()` called with 3 frames still in queue | All 3 frames processed; `logWriter.append()` called 3 times after `stop()` |
| `should_terminateProcess_when_leaseRevokedBeforeWrite` | `leaseCheckOnWrite=true`, `MockLeaseManager.notHeld()` | `System.exit(1)` is triggered (intercepted via a custom `SecurityManager` or `ProcessExitCaptor` pattern) |
| `should_proceedNormally_when_leaseHeldBeforeWrite` | `leaseCheckOnWrite=true`, `MockLeaseManager.held()` | `logWriter.append()` called normally; no exit |
| `should_proceedNormally_when_leaseCheckOnWriteFalse` | `leaseCheckOnWrite=false`, `MockLeaseManager.notHeld()` | `logWriter.append()` called normally; lease state irrelevant |
| `should_spinWait_when_queueEmpty` | Queue initially empty, then one frame added after 10 ms | Frame eventually processed; test completes within timeout |
| `should_notAllocateHeapObjects_when_processingMatchingCommandFrames` | Hot-path drain of 1000 frames | No `new` allocations on sequencer thread (verified with allocation-tracking agent or AllocationInstrumenter via JMH in perf tests) |
| `should_handleBackToBackFrameTypes_when_mixingMatchingAndAdminCommands` | Alternating matching / admin frames × 4 | All seqNos assigned in order; admin handler invoked exactly for admin frames; matching handler never invoked |

---

### `SequencerAdminCommandHandlerTest`

**Tests:** `SequencerAdminCommandHandler`
**Mocks:** `LeaseManager` via `MockLeaseManager`; response callback via `java.util.function.Consumer` captured with `ArgumentCaptor`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnOkResponse_when_stateMutatingCommandAndLeaseHeld` | `isStateMutating()=true`, `MockLeaseManager.held()` | `responseCallback` receives `AdminResponse` with status=OK and correct `seqNo` and `correlationId` |
| `should_returnNotLeaderResponse_when_stateMutatingCommandAndLeaseNotHeld` | `isStateMutating()=true`, `MockLeaseManager.notHeld()` | `responseCallback` receives `AdminResponse` with status=NOT_LEADER and same `correlationId`; `seqNo` field is irrelevant |
| `should_returnOkResponse_when_readOnlyCommandAndLeaseNotHeld` | `isStateMutating()=false`, `MockLeaseManager.notHeld()` | `responseCallback` receives `AdminResponse` with status=OK (read-only commands skip lease check) |
| `should_returnOkResponse_when_readOnlyCommandAndLeaseHeld` | `isStateMutating()=false`, `MockLeaseManager.held()` | `responseCallback` receives `AdminResponse` with status=OK |
| `should_passCorrectSeqNoInOkResponse_when_seqNoIs42` | `seqNo=42L` passed to `onSequenced()` | `AdminResponse.seqNo()` equals 42 |
| `should_passCorrectCorrelationId_when_correlationIdIsNonZero` | `correlationId=12345L` | `AdminResponse.correlationId()` equals 12345 |
| `should_notCheckLease_when_commandIsReadOnly` | `isStateMutating()=false` | `leaseManager.isHeld()` never called (Mockito `verifyNoInteractions`) |
| `should_checkLeaseExactlyOnce_when_stateMutatingCommand` | `isStateMutating()=true` | `leaseManager.isHeld()` called exactly once |
| `should_invokeCallbackExactlyOnce_when_onSequencedCalled` | Any valid combination | Response callback invoked exactly once per `onSequenced()` call |
| `should_notInvokeCallbackTwice_when_notLeaderPathTaken` | NOT_LEADER path | Callback invoked exactly once even though early return taken |

---

### `SequencerLogWriterTest`

**Tests:** `SequencerLogWriter`
**Mocks:** None (uses real Chronicle Queue in a temp directory)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_writeSequenceNumberAsFirst8Bytes_when_appendCalled` | Single append with `seqNo=7L` and 4-byte payload | Chronicle Queue entry read-back: first decoded value is `7L` |
| `should_writePayloadVerbatim_when_appendCalled` | 144-byte payload of known pattern | Bytes decoded from Chronicle Queue entry match source bytes exactly |
| `should_writeMultipleFramesInOrder_when_appendCalledRepeatedly` | 3 appends with seqNos 1, 2, 3 | Read-back yields entries in order 1, 2, 3 with correct payloads |
| `should_returnPositiveLastIndex_when_atLeastOneEntryAppended` | One append | `lastIndex()` returns a value > 0 |
| `should_returnIncreasingLastIndex_when_multipleAppendsOccur` | 3 appends | `lastIndex()` after append 3 > `lastIndex()` after append 2 |
| `should_notThrow_when_flushCalledOnEmptyQueue` | `flush()` called with no appends | No exception thrown |
| `should_releaseCQResources_when_closeCalled` | Append then `close()` | `queue.isClosed()` returns true after `close()` |
| `should_handlePayloadLengthShorterThanBufferCapacity_when_partialWriteRequested` | Buffer capacity 256 bytes, `payloadLength=144` | Only 144 bytes written; read-back confirms 144 bytes decoded |

---

### `SequenceNumberStoreTest`

**Tests:** `SequenceNumberStore`
**Mocks:** None (uses real file system via `@TempDir`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnZero_when_metadataFileDoesNotExist` | Fresh directory, no file | `read()` returns 0 |
| `should_returnWrittenValue_when_fileExistsAndIsValid` | `write(500)` then `read()` | Returns 500 |
| `should_persistValueAcrossInstances_when_newStoreOpensExistingFile` | Two separate `SequenceNumberStore` instances on the same path | Second instance reads value written by first |
| `should_overwritePreviousValue_when_writeCalledTwice` | `write(100)` then `write(200)` then `read()` | Returns 200 |
| `should_useAtomicRename_when_writing` | Verify temp file used during write | `.tmp` file does not exist after `write()` completes; target file exists |
| `should_handleCorruptFile_when_fileIsTooShort` | File exists but contains 3 bytes (< 8) | Falls back without throwing (returns 0 or recovered value) |
| `should_handleCorruptFile_when_fileIsEmpty` | Empty file | Does not throw; returns 0 |
| `should_throwUncheckedIOException_when_parentDirectoryNotWritable` | Read-only parent directory | `write()` throws `UncheckedIOException` |
| `should_writeExactly8Bytes_when_storing` | `write(Long.MAX_VALUE)` | File on disk is exactly 8 bytes |
| `should_preserveMaxLongValue_when_storedAndRetrieved` | `write(Long.MAX_VALUE)`, `read()` | Returns `Long.MAX_VALUE` |
| `should_preserveZeroValue_when_storedAndRetrieved` | `write(0L)`, `read()` | Returns 0 |
| `should_preserveNegativeValue_when_storedAndRetrieved` | `write(-1L)`, `read()` | Returns -1 (edge case for boundary checking) |

---

### `EmbeddedSequencerTest`

**Tests:** `EmbeddedSequencer`
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnOne_when_firstSequenceCalled` | Fresh `EmbeddedSequencer`, first `sequence()` call | Returns 1 |
| `should_incrementByOne_when_sequenceCalledRepeatedly` | 5 sequential calls | Returns 1, 2, 3, 4, 5 in order |
| `should_returnNoGaps_when_calledConcurrently` | 100 threads each call `sequence()` once | Set of returned values = {1, 2, …, 100}; no duplicates, no gaps |
| `should_notReturnDuplicates_when_calledConcurrentlyUnderHighContention` | 10 threads × 1000 calls = 10,000 total | `HashSet` of all returned values has size 10,000 |
| `should_reflectLastAssignedAfterSequenceCalls` | 3 calls to `sequence()` | `lastAssigned()` returns 3 |
| `should_startFromZero_when_freshlyCreated` | `lastAssigned()` before any `sequence()` call | Returns 0 |
| `should_beThreadSafe_when_multipleThreadsCallSequenceConcurrently` | 4 threads × 500 calls | All returned values are unique and in range [1, 2000] |
| `should_notAllocateHeapObjects_when_sequenceCalled` | 1000 sequential `sequence()` calls | No allocation beyond initial construction (verified by reflection on `AtomicLong` — trivial non-allocating increment) |

---

### `SequencerMetricsTest`

**Tests:** `SequencerMetrics`
**Mocks:** Real `CountersManager` with in-memory buffers (no Agrona off-heap allocation concerns in unit tests)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_claimCommandsSequencedSlot_when_shardIdIs0` | `claimCommandsSequenced(mgr, 0)` | Counter label contains `"sequencer.commands.sequenced.shard-0"` |
| `should_claimDrainBatchSizeSlot_when_shardIdIs1` | `claimDrainBatchSize(mgr, 1)` | Counter label contains `"sequencer.drain.batch-size.shard-1"` |
| `should_claimQueueDepthSlot_when_shardIdIs2` | `claimQueueDepth(mgr, 2)` | Counter label contains `"sequencer.queue.depth.shard-2"` |
| `should_claimAppendLatencySlot_when_shardIdIs0` | `claimAppendLatencyNanos(mgr, 0)` | Counter label contains `"sequencer.append.latency.ns.shard-0"` |
| `should_returnDistinctSlots_when_differentShardsClaimSameMetric` | `claimCommandsSequenced(mgr, 0)` and `claimCommandsSequenced(mgr, 1)` | Both slot IDs are non-negative and distinct |

---

## Integration Tests

### `SequencerProcessorIntegrationTest`

**Scope:** `SequencerProcessor`, `SequencerLogWriter`, `SequenceNumberStore`, `SequencerAdminCommandHandler` against a real Chronicle Queue in a temp directory.
**Setup:** JUnit 5 `@TempDir`; real `CountersManager` with in-memory buffers; `MockLeaseManager.held()`; `SequencerProcessor` run on a dedicated test-managed thread via `ExecutorService`.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_writeFramesToLog_when_framesEnqueuedOnMpscQueue` | 10 matching-command frames placed on queue | Frames visible in Chronicle Queue via test-side tailer; seqNos 1–10; payloads byte-for-byte correct |
| `should_assignStrictlyIncreasingSeqNos_when_multipleBatchesProcessed` | 3 batches of 5 frames each, with a drain pause between batches | All 15 seqNos form a contiguous range [1, 15] with no gaps |
| `should_writeAdminCommandFrameToLog_when_adminFrameEnqueued` | One admin-command frame with a pre-built `AdminCommand` and response callback | Frame appears in Chronicle Queue at next seqNo; callback receives `AdminResponse(OK, seqNo)` |
| `should_invokeCallbackAfterAppend_when_adminCommandFrameEnqueued` | Admin frame enqueued; callback captures seqNo | Callback seqNo matches the Chronicle Queue entry's decoded seqNo |
| `should_processMixedFrameTypes_when_matchingAndAdminInterspersed` | 5 matching frames, 2 admin frames, 3 matching frames | 10 entries in Chronicle Queue in enqueue order; admin callbacks for correct seqNos |
| `should_persistSequenceNumberOnShutdown_when_stopCalledGracefully` | 7 frames processed, `stop()` called | `SequenceNumberStore` file contains 7 after shutdown completes |
| `should_resumeFromPersistedSeqNo_when_restartedAfterGracefulShutdown` | Process 5 frames, stop, create new `SequencerProcessor` reading existing store | Next assigned seqNo starts at 6 |
| `should_processBurstOf1000Frames_when_queueFillsBeforeProcessorStarts` | 1000 frames placed on queue before processor thread starts | All 1000 entries in Chronicle Queue; seqNos 1–1000 sequential; test asserts no gaps |
| `should_notProcessAfterStop_when_queueDrainedOnShutdown` | `stop()` called; new frame enqueued after stop returns | New frame is not processed (Chronicle Queue has exactly pre-stop count) |
| `should_writeCorrectPayloadLength_when_144ByteMatchingCommandAppended` | Single 144-byte payload | Decoded bytes in Chronicle Queue are exactly 144 bytes |
| `should_writePayloadVerbatim_when_adminCommandPayloadIs28Bytes` | Admin-command payload of 28 bytes | Decoded bytes in Chronicle Queue match exactly |
| `should_updateCommandsSequencedCounter_when_framesProcessed` | 20 frames processed | Agrona counter at `commandsSequencedSlot` reads 20 |
| `should_updateDrainBatchSizeCounter_when_framesProcessedInBatch` | Burst of 50 frames submitted at once | `drainBatchSizeSlot` counter reflects a batch size ≤ 256 |
| `should_callFlushOnShutdown_when_gracefulStopRequested` | Graceful stop | `SequencerLogWriter.flush()` observable via Chronicle Queue `lastIndex()` being stable post-stop |

---

### `SequencerRecoveryTest`

**Scope:** `SequenceNumberStore`, `SequencerProcessor` startup logic, interaction with Chronicle Queue log tail.
**Setup:** `@TempDir`; no running `SequencerProcessor` thread; direct method calls to verify startup state.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_startFromSeqNo1_when_noMetadataFileAndEmptyLog` | Fresh directory | `SequenceNumberStore.read()` returns 0; `nextSequenceNumber` initialized to 1 |
| `should_resumeFromPersistedSeqNo_when_cleanRestartWithMetadataFile` | 50 written to metadata file | `SequenceNumberStore.read()` returns 50; `nextSequenceNumber` initialized to 51 |
| `should_notReuseSequenceNumbers_when_metadataFileIsStale` | Metadata file says 10 but Chronicle Queue tail shows 15 | Recovery falls back to log tail; `nextSequenceNumber` is at least 16 |
| `should_notProduceDuplicateSeqNos_when_metadataAndLogAreConsistent` | Metadata = 20, log tail = 20 | `nextSequenceNumber` = 21; first new entry gets seqNo 21 |
| `should_writeToTempFileThenRename_when_persistingSequenceNumber` | `write()` called | `.tmp` file does not survive the write; target file contains correct value |
| `should_not_reuse_sequenceNumbers_whenCrashRecoveryFallsBackToZero` | Corrupt metadata file, empty log | `nextSequenceNumber` = 1 (fresh start); first written seqNo = 1 |
| `should_resumeCorrectly_when_metadataFileAndLogAreBothPresent` | Metadata = 99, log has 99 entries | Log tail is authoritative; first new seqNo = 100 |
| `should_tolerateCorruptMetadataFile_when_fileLengthIsWrong` | 3-byte corrupt metadata file | No exception propagates; sequencer starts |

---

### `SequencerLeaseGuardTest`

**Scope:** `SequencerProcessor` lease-check-on-write guard, `MockLeaseManager`.
**Setup:** Real `SequencerLogWriter` in temp dir; `MockLeaseManager`; `SequencerProcessor` on test-managed thread. Process exit intercepted via a custom `SecurityManager` (JDK 17+: use `System.setSecurityManager` replacement pattern or fork-process guard).

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_exitProcess_when_leaseRevokedDuringAppend` | `leaseCheckOnWrite=true`; lease revoked on second frame | `System.exit(1)` is triggered; first frame was written; second frame causes exit |
| `should_appendNormally_when_leaseHeld` | `leaseCheckOnWrite=true`; `MockLeaseManager.held()` throughout | All frames written; no exit; Chronicle Queue shows expected entries |
| `should_appendNormally_when_leaseCheckOnWriteDisabled` | `leaseCheckOnWrite=false`; `MockLeaseManager.notHeld()` | All frames written; no exit; guard effectively bypassed |
| `should_checkLeaseBeforeEveryAppend_when_leaseCheckEnabled` | `leaseCheckOnWrite=true`; 10 frames; `revokeAfter(5)` | `isHeld()` called 6 times; exit occurs on 6th call |
| `should_writeAtLeast5Frames_when_leaseRevokedOnFrame6` | `revokeAfter(5)` with 10 frames | Chronicle Queue has 5 entries; 6th triggers exit |
| `should_notCheckLease_when_leaseCheckOnWriteDisabled` | `leaseCheckOnWrite=false`; 5 frames | `leaseManager.isHeld()` never called |

---

## Performance Tests (JMH)

### `SequencerProcessorBenchmark`

**Target:** `SequencerProcessor.processFrame()` hot path (drain loop → `SequencerLogWriter.append()`)
**Metric:** Throughput (ops/sec) and avg latency (ns/op)
**Baseline:** >500,000 frames/sec throughput; <2 µs avg latency per frame; allocation = 0 bytes/op on hot path

| Benchmark Method | Setup | Measurement |
|-----------------|-------|-------------|
| `benchmarkSingleFrameThroughput` | One frame pre-placed on queue per invocation; `@Setup(Level.Invocation)` refills the queue | JMH throughput mode; reports ops/sec; Chronicle Queue backed by RAMDisk or `/dev/shm` |
| `benchmarkBatchDrainThroughput` | 256 frames (full drain batch) pre-placed; `@Setup(Level.Invocation)` refills | JMH throughput mode; reports aggregate ops/sec for 256-frame batch |
| `benchmarkAppendLatencyNanos` | Single-frame scenario; JMH `AverageTime` mode | Reports ns/op; Chronicle Queue on tmpfs; focus is append overhead not queue overhead |

**JMH configuration:**
```
-f 1       # one JVM fork
-wi 10     # 10 warmup iterations (each 1 s)
-i 20      # 20 measurement iterations (each 1 s)
-prof gc   # enable GC profiling to confirm 0 allocations/op
```

**Allocation assertion:** Run with `-prof gc`; `·gc.alloc.rate.norm` must be 0 bytes/op for the hot path. Any non-zero value indicates a regression against NFR N-03.

---

## Acceptance Criteria Coverage

The `market-sequencer` module design document defines implicit acceptance criteria derived from module constraint table (§1), interface contracts (§4), and design notes (§12). These are enumerated below as `SEQ-AC-*` identifiers.

| AC ID | Description | Test Class | Test Method(s) | Notes |
|-------|-------------|-----------|----------------|-------|
| SEQ-AC-01 | Sequence numbers are monotonically increasing, gap-free per shard | `SequencerProcessorTest` | `should_assignSequenceNumbersMonotonically_when_multipleFramesEnqueued` | Core ordering invariant from ADR 010 |
| SEQ-AC-02 | Sequence numbers resume correctly after clean restart (metadata file present) | `SequencerRecoveryTest`, `SequencerProcessorIntegrationTest` | `should_resumeFromPersistedSeqNo_when_restartedAfterGracefulShutdown`, `should_resumeFromPersistedSeqNo_when_cleanRestartWithMetadataFile` | ADR 010 §"Consequences" |
| SEQ-AC-03 | Sequence numbers are never reused after crash recovery (log tail authoritative) | `SequencerRecoveryTest` | `should_notReuseSequenceNumbers_when_metadataFileIsStale`, `should_notProduceDuplicateSeqNos_when_metadataAndLogAreConsistent` | ADR 010 crash recovery invariant |
| SEQ-AC-04 | Payload bytes are copied verbatim into the log without modification or inspection | `SequencerLogWriterTest`, `SequencerProcessorIntegrationTest` | `should_writePayloadVerbatim_when_appendCalled`, `should_writeFramesToLog_when_framesEnqueuedOnMpscQueue` | Schema-agnostic design note §12.1 |
| SEQ-AC-05 | SequencedCommand frame layout is 8-byte seqNo header + payload | `SequencerLogWriterTest` | `should_writeSequenceNumberAsFirst8Bytes_when_appendCalled`, `should_writePayloadVerbatim_when_appendCalled` | §4.3 frame layout |
| SEQ-AC-06 | Admin-command frames are appended to log before callback is invoked | `SequencerProcessorTest`, `SequencerProcessorIntegrationTest` | `should_appendBeforeCallingAdminHandler_when_processingAdminCommandFrame`, `should_invokeCallbackAfterAppend_when_adminCommandFrameEnqueued` | §12.7 ordering guarantee |
| SEQ-AC-07 | State-mutating admin commands return `NOT_LEADER` when lease is not held | `SequencerAdminCommandHandlerTest` | `should_returnNotLeaderResponse_when_stateMutatingCommandAndLeaseNotHeld` | §5.2 NOT_LEADER guard |
| SEQ-AC-08 | State-mutating admin commands return `OK` with correct seqNo when lease is held | `SequencerAdminCommandHandlerTest` | `should_returnOkResponse_when_stateMutatingCommandAndLeaseHeld`, `should_passCorrectSeqNoInOkResponse_when_seqNoIs42` | §5.2 |
| SEQ-AC-09 | Read-only admin commands return `OK` regardless of lease state | `SequencerAdminCommandHandlerTest` | `should_returnOkResponse_when_readOnlyCommandAndLeaseNotHeld`, `should_returnOkResponse_when_readOnlyCommandAndLeaseHeld` | §5.2 |
| SEQ-AC-10 | `leaseCheckOnWrite=true` causes process termination when lease is lost before append | `SequencerProcessorTest`, `SequencerLeaseGuardTest` | `should_terminateProcess_when_leaseRevokedBeforeWrite`, `should_exitProcess_when_leaseRevokedDuringAppend` | ADR 010 fencing-on-write invariant; Feature 012 |
| SEQ-AC-11 | `leaseCheckOnWrite=false` bypasses fencing guard | `SequencerProcessorTest`, `SequencerLeaseGuardTest` | `should_proceedNormally_when_leaseCheckOnWriteFalse`, `should_appendNormally_when_leaseCheckOnWriteDisabled` | ADR 010 config escape hatch |
| SEQ-AC-12 | `SequenceNumberStore.write()` uses atomic rename for crash safety | `SequenceNumberStoreTest` | `should_useAtomicRename_when_writing`, `should_writeToTempFileThenRename_when_persistingSequenceNumber` | §5.4 |
| SEQ-AC-13 | `SequenceNumberStore.read()` returns 0 when no metadata file exists | `SequenceNumberStoreTest` | `should_returnZero_when_metadataFileDoesNotExist` | Fresh-start behavior §6.1 |
| SEQ-AC-14 | `EmbeddedSequencer.sequence()` is thread-safe and returns distinct values under concurrent access | `EmbeddedSequencerTest` | `should_notReturnDuplicates_when_calledConcurrentlyUnderHighContention`, `should_returnNoGaps_when_calledConcurrently` | §5.5 AtomicLong contract |
| SEQ-AC-15 | Sequencer hot path is allocation-free per frame | `SequencerProcessorBenchmark` | `benchmarkSingleFrameThroughput` with `-prof gc` | NFR N-03; §12.5 |
| SEQ-AC-16 | Batch drain limit is respected (no more than `DRAIN_LIMIT` per iteration) | `SequencerProcessorTest` | `should_drainUpToDrainLimitPerIteration_when_queueHasMoreThanLimit` | §5.1 |
| SEQ-AC-17 | Graceful shutdown drains remaining frames and persists final sequence number | `SequencerProcessorTest`, `SequencerProcessorIntegrationTest` | `should_callFlushAndPersistSequenceNumber_when_stopCalledAndQueueDrained`, `should_drainRemainingFramesAfterStop_when_shutdownRequested`, `should_persistSequenceNumberOnShutdown_when_gracefulStopRequested` | §7 |
| SEQ-AC-18 | `SequencerProcessor` is annotation-free (no Spring/QFJ annotations) | Static analysis / code review | N/A — enforced by compile-time module boundary | Layer isolation law §4 |
| SEQ-AC-19 | Throughput ≥ 500,000 frames/sec under steady-state single-thread | `SequencerProcessorBenchmark` | `benchmarkSingleFrameThroughput`, `benchmarkBatchDrainThroughput` | NFR N-02 (sequencer is not the bottleneck for 10K orders/sec per instrument) |

---

## Test Configuration

```yaml
# src/test/resources/application-test.yml (used by integration tests)
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: false

# Chronicle Queue temp path injected via @TempDir — no static config path needed.
# SequencerNumberStore metadata path also injected via @TempDir.
```

```java
// JUnit 5 tag constants for selective test execution
// Unit tests:        @Tag("unit")
// Integration tests: @Tag("integration")
// Performance tests: @Tag("perf")  — excluded from normal CI run; run in dedicated benchmark job

// Maven Surefire configuration to exclude perf tests from mvn test:
// <excludedGroups>perf</excludedGroups>
// Run benchmarks separately: java -jar target/benchmarks.jar -f 1 -wi 10 -i 20
```

### Required Test Dependencies (pom.xml)

```xml
<dependency>
    <groupId>org.junit.jupiter</groupId>
    <artifactId>junit-jupiter</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.assertj</groupId>
    <artifactId>assertj-core</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.mockito</groupId>
    <artifactId>mockito-core</artifactId>
    <scope>test</scope>
</dependency>
<!-- Chronicle Queue is already a compile dependency via market-transport;
     no additional test-scope declaration needed -->
```

---

## Gaps and Risks

| Gap | Description | Mitigation |
|-----|-------------|-----------|
| `System.exit(1)` interception | Testing that `SequencerProcessor` calls `System.exit(1)` on lease loss requires intercepting the JVM exit. The standard `SecurityManager` approach is deprecated in JDK 17+. | Use a forked process approach (`ProcessBuilder` to launch the sequencer and assert exit code = 1), or refactor `SequencerProcessor` to inject an `ExitHandler` interface (default: `System::exit`) that can be stubbed in tests. The `ExitHandler` approach is preferred as it avoids process fork overhead. |
| Chronicle Queue file I/O in integration tests | Integration tests create real Chronicle Queue files in temp directories. On CI, slow disk I/O may cause flakiness in timing-sensitive assertions (drain completion windows). | Use `@TempDir` on a RAM-backed path (`/dev/shm` on Linux) in CI. Alternatively, abstract `SequencerLogWriter` with a `LogWriterPort` interface so unit tests can use a mock; integration tests use the real implementation. |
| Crash recovery full log scan | `SequenceNumberStore.recoverFromLogTail()` is documented as deferred. Crash recovery tests (`SequencerRecoveryTest`) that exercise the stale-metadata path depend on a Chronicle Queue scan implementation being present. | Mark those test methods with `@Disabled("Pending implementation of recoverFromLogTail()")` until the method is implemented. Add a TODO in the test class. |
| `leaseCheckOnWrite` race — lease revoked mid-batch | The fencing guard checks lease before each frame but does not hold any lock; a very tight window exists where the lease is lost after the check but before `appender.write()`. This is an intentional design trade-off (ADR 010: "if the check fails, the process terminates"). Testing the exact mid-write race is non-deterministic. | Document as a known gap. The guard's correctness is argued from the Chronicle Queue memory-map semantics (any partial write is truncated on append), not from a test. Do not attempt to test with artificial sleep injection on the hot path. |
| Agrona `CountersManager` in unit tests | `CountersManager` requires pre-allocated `UnsafeBuffer` instances. Tests must allocate these at setup time. The buffer sizes must be large enough for all claimed slots. | Use a shared fixture in `SequencerMetricsTest`: `new CountersManager(new UnsafeBuffer(new byte[16 * 1024]), new UnsafeBuffer(new byte[4 * 1024]))`. |
| `SequencerLogWriter.flush()` behaviour in tests | `flush()` calls `appender.pretouch()` which performs memory-mapped preloading. In test environments this is a no-op but may emit warnings on some OS configurations. | Wrap in a try-catch or verify the Chronicle Queue entry count rather than testing `flush()` side effects directly. |
