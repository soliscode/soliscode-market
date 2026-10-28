# Electronic Market — Test Infrastructure

> Shared test utilities, fixtures, base classes, and conventions across modules. For build commands and test execution, see [../reference/build-and-test.md](../reference/build-and-test.md). For dependency versions, see [../reference/dependency-management.md](../reference/dependency-management.md).

---

## 1. Test Module Organization

| Module | Contents | Consumers |
|--------|----------|-----------|
| `market-api` (test scope) | Domain object builders (`MatchingCommandBuilder`, `MatchingEventBuilder`), enum test data, shared assertion helpers | All modules |
| `market-transport` (test scope) | `RecordingTransport`, `StubCodec`, SBE buffer builders | `market-session`, `market-matching`, `market-app` |
| `market-matching` (test scope + JMH) | Matching engine benchmarks, order book property tests | `market-matching` |
| `market-app` (test scope) | Integration test configuration, Spring context test helpers | `market-app` |

No dedicated `market-test-support` module. Shared test utilities live in the test scope of the module that owns the type being tested. Since all modules depend on `market-api`, test builders for API types in `market-api/src/test/java` are available to all downstream module tests via test-scoped dependency.

## 2. Test Framework

| Concern | Library | Version | Notes |
|---------|---------|---------|-------|
| Test runner | JUnit 5 (Jupiter) | Latest | `@Test`, `@ParameterizedTest`, `@Tag` |
| Assertions | AssertJ | Latest | Fluent assertions; custom assertion classes for domain objects |
| Mocking | Mockito | Latest | Used for cold-path tests only; never on hot-path test infrastructure |
| Benchmarks | JMH | Latest | Throughput and latency benchmarks; `-prof gc` for allocation verification |
| In-memory DB | H2 | Latest (test scope only) | Loaded with same Flyway migrations as production PostgreSQL |

## 3. Builders and Factories

### MatchingCommandBuilder

Produces valid `MatchingCommand` instances with sensible defaults for the most common test scenario (BUY limit order).

| Field | Default Value | Notes |
|-------|--------------|-------|
| templateId | 1 (NewOrder) | |
| sessionId | 1 | |
| instrumentId | 1 | |
| orderId | Auto-generated (sessionId << 48 \| counter++) | Unique per builder instance |
| side | 0 (Buy) | |
| orderType | 0 (Limit) | |
| accountId | 0 | |
| firmId | 0 | |
| price | 1_000_000 (100.0000 fixed-point) | |
| stopPrice | 0 | |
| quantity | 100 | |
| displayQty | 0 (non-iceberg) | |
| minQuantity | 0 | |

```java
// Usage: produces a valid BUY LIMIT order with defaults
MatchingCommand cmd = new MatchingCommandBuilder().build();

// Override specific fields for test scenario
MatchingCommand sell = new MatchingCommandBuilder()
    .side(Side.SELL)
    .price(101_000_000_000L)  // 101.0 (price × 10⁹)
    .quantity(50)
    .build();
```

### MatchingEventBuilder

Produces valid `MatchingEvent` instances.

| Field | Default Value |
|-------|--------------|
| templateId | 1 (ExecReport) |
| orderId | Auto-generated |
| execType | 0 (New) |
| fillPrice | 0 |
| fillQuantity | 0 |
| leavesQuantity | 100 |
| cumulativeQuantity | 0 |

### FIXMessageBuilder

Produces valid FIX 4.4 messages for session-layer testing.

```java
// NewOrderSingle with defaults
Message nos = FIXMessageBuilder.newOrderSingle()
    .clOrdId("ORDER-1")
    .symbol("AAPL")
    .side(Side.BUY)
    .ordType(OrdType.LIMIT)
    .price(123.0)
    .orderQty(100)
    .build();

// OrderCancelRequest
Message cancel = FIXMessageBuilder.cancelRequest()
    .origClOrdId("ORDER-1")
    .clOrdId("CANCEL-1")
    .symbol("AAPL")
    .side(Side.BUY)
    .build();
```

### RfqCommandBuilder

Produces valid `RfqCommand` instances for RFQ engine testing.

| Field | Default Value |
|-------|--------------|
| commandType | 1 (QuoteRequest) |
| sessionId | 1 |
| side | 0 (Buy) |
| rfqId | Auto-generated |
| instrumentId | 1 |
| quantity | 100 |

## 4. Mock / Stub Implementations

| Interface | Test Implementation | Behavior | Module |
|-----------|-------------------|----------|--------|
| `Transport<C, E>` | `RecordingTransport` | Captures all `send()` calls in an in-memory list; `receive()` returns from a pre-loaded queue; supports assertion on sent message count and content | `market-transport` (test scope) |
| `Codec<C, E>` | `StubCodec` | Pass-through: `encode()` writes raw bytes, `decode()` reads them back; no real SBE schema needed for unit tests | `market-transport` (test scope) |
| `MatchingEngine` | `StubMatchingEngine` | Returns pre-configured `MatchingEvent` results; records submitted commands for assertion | `market-api` (test scope) |
| `LeaseManager` | `InMemoryLeaseManager` | `AtomicBoolean` + `AtomicLong` fencing token; always grants lease in tests | `market-matching` (production class, used in Topology A and tests) |
| `ReferencePriceStore` | In-memory map implementation | Stores prices in a `HashMap`; no file or database I/O | `market-session` (test scope) |
| `TimeSeriesSink` | `RecordingTimeSeriesSink` | Captures all `write()` calls for assertion; no database connection | `market-marketdata` (test scope) |

### RecordingTransport Details

```java
public class RecordingTransport<C, E> implements Transport<C, E> {
    private final List<C> sent = new ArrayList<>();
    private final Queue<E> receiveQueue = new LinkedList<>();

    @Override
    public void send(C command) { sent.add(command); }

    @Override
    public E receive() { return receiveQueue.poll(); }

    // Assertion helpers
    public List<C> sentMessages() { return Collections.unmodifiableList(sent); }
    public int sentCount() { return sent.size(); }
    public void preloadReceive(E... events) { receiveQueue.addAll(Arrays.asList(events)); }
}
```

## 5. Test Configuration

### Topology A Test Profile

All tests run in Topology A (single-process) unless explicitly tagged as integration tests requiring multi-process setup.

| Aspect | Test Configuration | Differs From Production |
|--------|-------------------|------------------------|
| Transport | `InProcessTransport` | No network; direct object references |
| Codec | None (in-process) | No SBE encoding/decoding |
| Database | H2 (in-memory) | No PostgreSQL required |
| Persistence | Disabled | No Chronicle Queue files |
| Metrics | Disabled | No Agrona counters or Micrometer registry |
| FIX sessions | QFJ with `MEMORY` store type | No file-based session state |
| Config source | YAML | No JDBC connection |

```yaml
# application-test.yml
market:
  config:
    source: YAML
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: false
  session:
    store-type: MEMORY
```

### JDBC Integration Test Profile

For tests that verify Flyway migrations, JDBC config loading, and reference price persistence:

```yaml
# application-test-jdbc.yml
market:
  config:
    source: JDBC
    datasource:
      url: jdbc:h2:mem:testdb;MODE=PostgreSQL
      username: sa
      password:
```

H2 in PostgreSQL compatibility mode ensures Flyway migrations written for PostgreSQL also work in tests.

## 6. Assertion Helpers

| Helper | Purpose | Module |
|--------|---------|--------|
| `OrderBookAssert` | Fluent assertions on order book state: best bid/ask prices, depth per side, resting order count, no crossed book invariant | `market-matching` (test scope) |
| `MatchingEventAssert` | Fluent assertions on matching events: exec type, fill price/quantity, leaves/cumulative quantities | `market-api` (test scope) |
| `FIXMessageAssert` | Fluent assertions on FIX message fields: tag values, message type, required field presence | `market-session` (test scope) |
| `BookChangedAssert` | Fluent assertions on BookChanged events: level counts, price/quantity at each depth level | `market-marketdata` (test scope) |

```java
// Example: OrderBookAssert
OrderBookAssert.assertThat(orderBook)
    .hasBestBid(1_230_000)
    .hasBestAsk(1_240_000)
    .hasBidDepth(3)
    .hasAskDepth(2)
    .isNotCrossed();

// Example: MatchingEventAssert
MatchingEventAssert.assertThat(event)
    .hasExecType(ExecType.FILL)
    .hasFillPrice(1_230_000)
    .hasFillQuantity(50)
    .hasLeavesQuantity(0)
    .hasCumulativeQuantity(100);
```

## 7. Benchmarks (JMH)

Benchmarks live in `market-matching/src/test/java` and are packaged into a shaded benchmark JAR by the Maven build.

### 7.1 JVM configuration for `market-perf-tests`

Performance and backpressure tests in `market-perf-tests` (Failsafe `*IT.java` and the standalone `BenchmarkHarness` runnable via `exec:exec`) must run under a production-grade JVM configuration so that measurements reflect what an operator would deploy, not the developer-laptop default.

Required JVM flags (configured in `market-perf-tests/pom.xml` for both Failsafe `<argLine>` and the `exec:exec` arguments):

| Flag | Rationale |
|------|-----------|
| `-XX:+UseZGC` | ZGC is the production garbage collector for the venue. Sub-millisecond pause times are required for latency benchmarks to be meaningful; G1's stop-the-world pauses would dominate p99/p999. ZGC is generational by default in Java 25. |
| `-XX:+AlwaysPreTouch` | Forces the JVM to touch every page of the committed heap at startup, eliminating page-fault latency spikes during the measurement window. Without this, the first GB-scale allocation surface costs hundreds of microseconds the first time it is touched. |
| `-XX:+UseLargePages` | Backs the heap with OS huge pages (2 MiB on Linux x86\_64). Reduces TLB pressure on the matching hot path and removes a class of latency tail caused by TLB misses. Requires OS-level huge-page reservation (Linux: `vm.nr_hugepages`); the JVM logs a warning and falls back gracefully on platforms where huge pages are not available (e.g. macOS dev workstations). |
| `-Xms${benchmark.heap}` and `-Xmx${benchmark.heap}` set to **the same value** | Prevents the heap from growing during the measurement window. Heap expansion triggers commit/uncommit costs and can perturb GC behaviour. The default is `4g` — large enough to host the full Spring Boot context, Aeron buffers, Chronicle Queue tailers, JCTools queues, and the order/event pools without touching the upper bound, while small enough to fit in a typical CI runner. |

The heap size is parametrized via the Maven property `benchmark.heap` (default `4g`); override on the command line with `-Dbenchmark.heap=8g` for hardware that supports it. `-Xms` and `-Xmx` are bound to the same property and must remain equal — splitting them defeats the prepaging optimisation.

These flags apply to perf tests only. `mvn test` for the rest of the build continues to use the default GC and heap; perf-grade configuration is opt-in via `mvn verify -pl market-perf-tests -Dskip.perf.tests=false` or `mvn -pl market-perf-tests compile exec:exec`.

### Running Benchmarks

```bash
# Build the benchmark JAR
cd market/
mvn package

# Run all benchmarks
java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10

# Run with GC profiler to verify zero-allocation claims
java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10 -prof gc
```

### Key Benchmarks

| Benchmark | What It Measures | Target | Verification |
|-----------|-----------------|--------|-------------|
| `ClobMatchingEngineThpt` | Orders matched per second on a single thread | >= 10,000/sec (SC-10) | Throughput mode |
| `ClobMatchingEngineLatency` | Order-to-event latency distribution | p99 << 1 ms | Sample mode with HDR histogram |
| `ClobMatchingEngineAlloc` | Heap allocations per order on the hot path | 0 bytes/op (N-03) | `-prof gc` reports `gc.alloc.rate.norm` |
| `OrderBookInsertRemove` | Insert and remove operations on `SortedLongKeyMap` | O(log N) insert, O(1) best-key | Throughput mode |

### Allocation Verification

The `-prof gc` JMH profiler reports `gc.alloc.rate.norm` (bytes allocated per operation). For hot-path benchmarks, this value must be 0.00 B/op. This is the primary verification mechanism for quality requirement N-03 (allocation-free hot path).

## 8. Property-Based and Invariant Testing

### Crossed-Book Invariant (SC-8)

The order book must never enter a crossed state (best bid >= best ask) after any sequence of operations. This is verified by:

1. **Property-based tests:** Generate random sequences of NewOrder, Cancel, CancelReplace operations; after each operation, assert `bestBid < bestAsk` (or either side is empty)
2. **Invariant checks in unit tests:** Every test that modifies the order book calls `OrderBookAssert.isNotCrossed()` after the operation

### Idempotent Recovery Testing (SC-11, SC-12)

Integration tests verify recovery correctness:

1. Set up an order book with known resting orders
2. Write a snapshot at a known sequencer-log position
3. Simulate crash (discard in-memory state)
4. Invoke `SnapshotLoader` + `SequencerLogReplayer`
5. Assert recovered book matches pre-crash state: same orders, same prices, same quantities, same time priority
6. Assert commands logged but not yet processed at crash time are applied exactly once (no duplicate fills, no lost orders)

### Session Layer Recovery Testing

1. Populate `OrderContextStore` with known orders
2. Simulate crash (discard in-memory state)
3. Replay `OrderContextStore` Chronicle Queue log from beginning
4. Assert all non-terminal orders are restored with correct state
5. Assert `clOrdId -> orderId` index is rebuilt correctly

## 9. Integration Test Patterns

### End-to-End FIX Test

Uses QuickFIX/J `SocketInitiator` as a test client to send FIX messages through the full stack:

1. Start `MarketApplication` with test profile
2. Connect FIX client (test `SocketInitiator`)
3. Send Logon, wait for Logon response
4. Send `NewOrderSingle`, assert `ExecutionReport(ExecType=New)` received
5. Send opposing order, assert fill `ExecutionReport`s received on both sides
6. Send Logout, assert cancel-on-disconnect events (if configured)

Tagged with `@Tag("integration")` to separate from unit tests in CI.

### Time-Series Sink Integration Tests

| Sink Module | Test Approach | Docker Required? |
|-------------|---------------|-----------------|
| `market-sink-questdb` | Embedded `CairoEngine` -- in-process, sub-second startup | No |
| `market-sink-timescaledb` | Testcontainers with `timescaledb/timescaledb:latest-pg16` | Yes |
| `market-sink-influxdb` | Testcontainers with `influxdb:2.7` | Yes |

Testcontainers-based tests are tagged with `@Tag("docker")` and excluded from the default test run.

## 10. Conventions

- Every test class name ends with the `Test` suffix (JUnit 5 convention)
- Test methods use descriptive names without `test` prefix: `priceTimePriority()`, `cancelUnknownOrderRejects()`, `fullMatchProducesFillsForBothSides()`
- Integration tests use `@Tag("integration")` for CI pipeline separation
- Docker-dependent tests use `@Tag("docker")`
- No test may depend on execution order (`@TestMethodOrder` is not used)
- Tests must not sleep -- use controllable clocks (`FixedClock`) and `CountDownLatch` for synchronization
- Builders produce valid objects with a single `build()` call; tests override only the fields relevant to their scenario
- Mockito is used for cold-path session-layer tests; hand-written recording stubs (`RecordingTransport`, `StubMatchingEngine`) are preferred for core interface tests
- Each module's tests are self-contained; no cross-module test dependencies beyond `market-api` test scope
