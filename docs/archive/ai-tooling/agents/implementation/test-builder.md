# Agent: Test Builder

## Purpose

Implement all test infrastructure and test classes: the `market-test-support` module (shared harnesses, fixtures, custom assertions), the `market-system-tests` module (end-to-end FIX wire tests), and module-level unit and integration test classes across all modules. Tests are implemented module by module, running `mvn test -pl {module}` after each to verify they pass.

## Tier

4 (runs after Assembly Builder completes and the application starts successfully)

## Prerequisites

- Full reactor compiles cleanly
- Application starts in Topology A with minimal config
- `MarketConfigValidator` passes

## Modules Owned

| Module | Contents |
|--------|----------|
| `market-test-support` | `TopologyAHarness`, `TopologyBHarness`, `FIXClientDriver`, `MarketDataClientDriver`, `InProcessMatchingDriver`, `ContentionCoordinator`, `ManualClock`, `ManualNanosecondClock`, custom AssertJ assertions (`ExecutionReportAssert`, `MarketDataSnapshotAssert`, `MatchingEventAssert`, `OrderBookStateAssert`) |
| `market-system-tests` | All system test classes from `system-tests.md` test class inventory |
| Per-module test classes | All `*Test.java` files in `src/test/java/` for every module |

## Skills

Before writing any code, read and apply the coding standards in:

- `.ai/skills/java-coding/java-coding.md` — naming, structure, allocation rules, threading model, test conventions
- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__diagnostics` after every test-class edit for fast compile feedback, `mcp__jdtls__references` to locate production usages of the class under test

## Documents to Read

1. `docs/tech-design/system-tests.md` — system test design, harness classes, test class inventory
2. `docs/tech-design/system-tests-scenarios.md` — all 168 test scenarios
3. `docs/tech-design/integration-tests.md` — integration test framework
4. All `docs/tech-design/features/*-tests.md` — per-feature test designs (58 files)
5. All `docs/tech-design/modules/*-tests.md` — per-module test designs (19 files)
6. `docs/tech-design/reference/build-and-test.md` — Maven test commands, JMH config

## Implementation Order

Implement module by module. Run tests after each module. Fix failures before proceeding.

### Step 1: market-test-support

Create the shared test infrastructure module:
1. `TopologyAHarness` — starts Spring ApplicationContext with topology-a profile, in-memory config
2. `FIXClientDriver` — QuickFIX/J Initiator with `sendAndAwait(message, execType)` helper
3. `MarketDataClientDriver` — QFJ Initiator for market data subscription
4. `InProcessMatchingDriver` — direct access to `InstrumentProcessor` for white-box assertions
5. `ContentionCoordinator` — utility for concurrency tests
6. `ManualClock`, `ManualNanosecondClock` — deterministic time injection
7. Custom AssertJ assertions — `ExecutionReportAssert`, `MarketDataSnapshotAssert`, etc.
8. `FakeChronicleQueue` / `InMemoryChronicleQueueStub` — consolidated into single shared implementation

Compile: `mvn compile -pl market-test-support`

### Step 2: market-api tests

Implement tests from `modules/market-api-tests.md`:
- `SortedLongKeyMapTest` — insertion, removal, iteration, boundary conditions
- `OrderContextTest` — field access, equality
- Enum tests — all values present, wire codes correct
- JMH benchmark for `SortedLongKeyMap` operations

Run: `mvn test -pl market-api`

### Step 3: market-transport tests

Implement tests from `modules/market-transport-tests.md`:
- SBE encode/decode round-trip for all 9 message types
- `TextCodec` round-trip for supported messages
- `InProcessTransport` queue tests
- `SocketTransport` loopback tests

Run: `mvn test -pl market-transport`

### Step 4: market-matching tests

Implement tests from `modules/market-matching-tests.md` and feature test files:
- `ClobMatchingEngineTest` — all 30 AC-CLOB criteria
- `OrderManagerLifecycleTest` — order states, cancel/replace
- `IocOrderTest`, `FokOrderTest`, `FokDryRunTest`
- `StopListTest` — DEFERRED and INLINE modes, cascade, fan-out
- `InstrumentProcessorTest` — state transitions, circuit breaker, kill switch
- `IcebergTest` — DISPLAY_FIRST, PRESERVE mode
- JMH benchmark: `ClobMatchingEngineBenchmark`

Run: `mvn test -pl market-matching`

### Step 5: market-session tests

Implement tests from `modules/market-session-tests.md` and feature test files:
- `PreTradeValidatorTest` — all 30 steps, ordering test
- `FIXTranslatorTest` — NewOrderSingle, Cancel, CancelReplace translation
- `MarketAcceptorLogonTest` — 5-gate Logon flow (recovery, pending-cancel-all, lockout, CN, password)
- `RateLimitCheckerTest` — session bucket, firm bucket, OTR
- `KillSwitchRegistryTest` — block/unblock, concurrent access

Run: `mvn test -pl market-session`

### Step 6: market-sequencer tests

Implement tests from `modules/market-sequencer-tests.md`:
- `SequencerProcessorTest` — sequence assignment, log append
- `EmbeddedSequencerTest` — Topology A counter

Run: `mvn test -pl market-sequencer`

### Step 7: market-rfq tests

Implement tests from `modules/market-rfq-tests.md` and feature 011 test file:
- `RfqEngineTest` — full lifecycle
- `QuoteCollectorTest` — add, replace, withdraw, pass
- `QuoteSelectorTest` — BEST_PRICE, BEST_PRICE_AND_SIZE, WEIGHTED
- `AnonymizationFilterTest`

Run: `mvn test -pl market-rfq`

### Step 8: market-marketdata, market-audit, market-admin, market-eod tests

Implement tests for each infrastructure module from their respective test design files.

Run: `mvn test -pl market-marketdata,market-audit,market-admin,market-eod`

### Step 9: market-app tests

Implement tests from `modules/market-app-tests.md`:
- `MarketConfigValidatorTest` — all validation rules
- `TopologyAWiringTest` — context starts, all beans present
- `MarketPropertiesBindingTest` — YAML binding

Run: `mvn test -pl market-app`

### Step 10: market-system-tests

Implement all system test classes from `system-tests.md`:
- `NewOrderSystemTest`, `OrderCancelSystemTest`, `FullMatchSystemTest`, etc.
- `CrossedBookSystemFuzzTest` — property-based/fuzz test
- `SessionAllocationFreeTest` — allocation-tracking test

Run: `mvn test -pl market-system-tests -Dskip.system.tests=false`

### Final: Full Test Suite

Run: `mvn test` from reactor root. All tests across all modules must pass.

## Critical Constraints

1. **No `Thread.sleep` in tests** — use `ManualClock` for timer tests, `CompletableFuture` with timeout for async assertions
2. **Port 0 for FIX acceptors** — OS selects random port to avoid conflicts in parallel runs
3. **Topology A for all CI tests** — no persistence, no external processes, sub-second startup
4. **Custom assertions** — use `ExecutionReportAssert` etc. for readable failure messages
5. **JMH benchmarks** — confined to `market-matching`; separate execution from unit tests

## Completion Criteria

- [ ] `mvn test` passes for ALL modules with zero failures
- [ ] All acceptance criteria from all 29 features have at least one test
- [ ] System tests run and pass in Topology A
- [ ] `CrossedBookSystemFuzzTest` runs 10,000+ random sequences without crossing
- [ ] No `Thread.sleep` in any test class
