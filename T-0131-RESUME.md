# T-0131 final close — resume plan

Branch: `T-0131-final-close` (pushed to origin)
Status as of last checkpoint: **WIP, branch does not currently compile**

## What's done

- 3 holdout TopologyA/B QFJ system tests migrated to Artio: `SessionHaFailoverSystemTest`,
  `SessionRecoverySystemTest`, `RateLimitSystemTest`. All 6 tests pass.
- 8 `ArtioFixTranslator*Test` files converted from QFJ-Message input construction
  to Artio-native encoder construction (`artiogen` encoders +
  `ArtioOutboundTestSupport.encode`). 64 translator tests pass.
- `market-session`, `market-admin`, `market-app`, `market-system-tests`:
  zero `quickfix.*` references in both `src/main` and `src/test`.
- New TCP-based `FixTestClient.java` (~600 LoC) written; zero QFJ imports;
  uses `artiogen.builder.LogonEncoder` / `HeartbeatEncoder` / `LogoutEncoder` /
  `TestRequestEncoder` for session protocol; uses `ArtioFixView` for inbound.

## What remains (in order)

1. **Rewrite `MarketDataTestClient.java`** — TCP-based mirror of new `FixTestClient`,
   ~700 LoC. Surface to preserve: `subscribe(symbol)`, `subscribeIncremental(symbol)`,
   `subscribeAndReturnReqId`, `subscribeIncrementalAndReturnReqId`,
   `unsubscribe(symbol)`, `awaitSnapshot(symbol, timeout)` → returns `FixView`,
   `awaitSnapshotWith(symbol, bidLevels, askLevels, timeout)`,
   `awaitIncremental(symbol, timeout)`, `assertNoIncrementalWithin`,
   `assertNoSnapshotWithin`, `capturedSnapshots(symbol)`,
   `capturedIncrementalCount(symbol)`, `clearCaptured()`, `drainAndClear(window)`,
   `clearLatencyTaps()`, lifecycle taps (`subscribeSendNanos`,
   `firstSnapshotArrivalNanos`, `incrementalArrivalNanos`), static throughput
   counters (`THROUGHPUT_RECEIVED_INCREMENTAL` / `SNAPSHOT`,
   `setThroughputLeanMode`, `resetThroughputCounters`).

2. **Strip QFJ-Message overloads from `ArtioFixTestClient.send(Message)`** + remove
   `injectSessionHeaderIfMissing` helper. Drop the `quickfix.Message` import.

3. **Strip QFJ-Message overloads from `MarketAssertions`** (the FixView overloads
   already exist).

4. **Delete** the QFJ-only assertion classes (FixView siblings exist):
   - `ExecutionReportAssert.java`
   - `MarketDataSnapshotAssert.java`

5. **Delete** the 3 QFJ builders (consumers use `Artio*Builder`):
   - `NewOrderSingleBuilder.java`
   - `OrderCancelRequestBuilder.java`
   - `OrderCancelReplaceRequestBuilder.java`

6. **Delete** the 3 QFJ-using test files:
   - `FixTestClientTest.java`
   - `ExecutionReportAssertTest.java`
   - QFJ-Message portions of `ArtioFixTestClientTest.java`

7. **Migrate 16 base classes** in `market-test-support/src/main/java/com/soliscode/market/test/`:
   - `PegTopologyASystemTest`, `TopologyBSystemTest`, `RateLimitTopologyASystemTest`,
     `OtrRejectTopologyASystemTest`, `CollarTopologyASystemTest`,
     `IncrementalTopologyBSystemTest`, `TopologyBHaSystemTest`, `TopologyASystemTest`,
     `IncrementalTopologyASystemTest`, `MinDealerTopologyASystemTest`,
     `TopologyBRelaySystemTest`, `TopologyCRelaySystemTest`, `AdminRestTopologyASystemTest`
   - These have BOTH `FixTestClient orderEntryClient` (legacy, type changed) AND
     `ArtioFixTestClient artioOrderEntryClient` (Artio path). Now that
     `FixTestClient` is the new TCP-based class, **either**: keep both clients
     (orderEntryClient as TCP, artioOrderEntryClient as Artio-library) so multi-JVM
     and same-JVM tests can both work, **or** strip the FixTestClient field and let
     consumers construct it directly. Recommendation: keep both fields — many same-JVM
     tests already use `artioOrderEntryClient` and don't need to switch.

8. **Migrate 5 container-tests** at `/Users/evanbergstrom/aidev/market/market-container-tests/src/test/java/com/soliscode/market/containertests/`:
   - `ContainerTestBase.java` (replace `FixTestClient.buildInitiatorSettings` with
     `new FixTestClient(host, port, sender, target)`; switch types to FixView etc.)
   - `phase1/HappyPathContainerTest.java`
   - `phase1/IncrementalMarketDataContainerTest.java`
   - `phase1/MarketDataRelayContainerTest.java`
   - `phase2/CrashAndPromoteContainerTest.java`

9. **Migrate 18 perf-tests** at `/Users/evanbergstrom/aidev/market/market-perf-tests/src/test/java/com/soliscode/market/perf/`:
   - `MarketDataLatencyIT.java`, `MarketDataLatencyTopologyBIT.java`,
     `MarketDataLatencyTopologyBRelayIT.java`, `MarketDataLatencyTopologyCIT.java`
   - `MarketDataThroughputIT.java`, `MarketDataThroughputTopologyBIT.java`,
     `MarketDataThroughputTopologyBRelayIT.java`, `MarketDataThroughputTopologyCIT.java`
   - `AdminEventLatencyIT.java`, `AdminEventLatencyTopologyBIT.java`
   - `MassOperationsLatencyIT.java`, `MassOperationsLatencyTopologyBIT.java`
   - `MdLifecycleReproducerIT.java`, `SustainedThroughputIT.java`,
     `SustainedThroughputTopologyBIT.java`
   - `multijvm/MultiJvmSmokeIT.java`, `MassOperationsLatencyMultiJvmIT.java`,
     `SustainedThroughputMultiJvmIT.java`
   - Plus `BenchmarkHarness.java` in `src/main`

10. **Drop `quickfixj-core` dep** from `market-test-support/pom.xml` (parent-pom
    drop is T-0124).

11. **Run perf gates**:
    - `mvn -pl market-perf-tests test -Dskip.perf.tests=false -Dit.test=BrokerPathLatencyIT`
    - `mvn -pl market-perf-tests test -Dskip.perf.tests=false -Dit.test=HotPathAllocationProfilingIT`
    - Compare results to T-0037 QFJ baseline.

12. **Full reactor**: `mvn -Djacoco.check.skip=true install`, then `mvn -Djacoco.check.skip=true test`. Both BUILD SUCCESS, zero new checkstyle / NullAway / ErrorProne findings.

13. **Close T-0131 + T-0123**: tick acceptance, move to BOARD-DONE, reconcile T-0123 umbrella.

14. **Delete this file** (`T-0131-RESUME.md`).

## Notes

- The new `FixTestClient` API surface is documented in its Javadoc. Consumer
  migration is mechanical: swap `NewOrderSingleBuilder` → `ArtioNewOrderSingleBuilder`,
  swap `Message` returns → `FixView`, drop `SessionSettings` construction.
- Some container-tests / multi-JVM perf-tests use specific QFJ field constants
  (e.g. `Side.BUY`, `OrdType.LIMIT`). For these, switch to the char-literal form
  the Artio builders accept (`.side('1')`, `.orderType('2')`, etc.).
- Reverse path: if at any point this becomes infeasible, revert
  `market-test-support/src/main/java/com/soliscode/market/test/fix/FixTestClient.java`
  to the QFJ version (commit before `f31d2ae`) and the branch builds; T-0131
  stays In Progress with the residual work descoped.
