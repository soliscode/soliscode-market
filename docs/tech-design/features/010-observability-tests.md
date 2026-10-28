# Test Design: Feature 010 — Observability

> Source: docs/system-design/features/010-observability/requirements.md, docs/system-design/features/010-observability/design.md, docs/tech-design/features/010-observability.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Module | Category | AC Coverage |
|---|---|---|---|
| `LatencyRingBufferTest` | `market-app` | Unit | AC-OB-01 |
| `MetricsReporterTest` | `market-app` | Unit | AC-OB-03, AC-OB-07 |
| `MetricsConfigurationDisabledTest` | `market-app` | Unit | AC-OB-08 |
| `MarketConfigValidatorMetricsTest` | `market-app` | Unit | AC-OB-01 (sample-rate WARN) |
| `MatchingCounterSlotsTest` | `market-app` | Unit | AC-OB-02, AC-OB-06 |
| `InstrumentCounterSlotsTest` | `market-app` | Unit | AC-OB-06, AC-OB-07 |
| `SessionCounterSlotsTest` | `market-app` | Unit | AC-OB-06 |
| `InstrumentProcessorMetricsTest` | `market-matching` | Unit | AC-OB-02, AC-OB-07 |
| `SessionHandlerMetricsTest` | `market-session` | Unit | AC-OB-02, AC-OB-06 |
| `PreTradeValidatorMetricsTest` | `market-session` | Unit | AC-OB-02 |
| `MarketAcceptorMetricsTest` | `market-session` | Unit | AC-OB-02 |
| `FIXTranslatorStructuredLogTest` | `market-session` | Unit | AC-OB-09 |
| `ExecutionReportBuilderStructuredLogTest` | `market-session` | Unit | AC-OB-09 |
| `PrometheusEndpointIntegrationTest` | `market-app` | Integration | AC-OB-04 |
| `StatsdPushIntegrationTest` | `market-app` | Integration | AC-OB-05 |
| `StructuredLogFormatIntegrationTest` | `market-app` | Integration | AC-OB-09 |
| `LatencyRingBufferBenchmark` | `market-app` | JMH | N-03 |
| `CounterSlotWriteBenchmark` | `market-matching` | JMH | N-03 |

---

## Fixtures and Builders

### `CountersManagerFixture`

A shared test helper (package-private, in each module's test source root) that allocates a `CountersManager` backed by `UnsafeBuffer`s sized generously for tests. Provides a `freshCountersManager()` factory method that returns a new, zeroed instance for each test. Does not depend on Spring context.

```java
// Usage pattern in unit tests
CountersManager counters = CountersManagerFixture.freshCountersManager();
int slot = counters.allocate("test.counter");
```

### `MatchingCounterSlotsBuilder`

Convenience builder that allocates a full set of `MatchingCounterSlots` from a given `CountersManager`. Ensures all slot IDs are distinct and non-negative.

```java
MatchingCounterSlots slots = MatchingCounterSlotsBuilder.allocate(countersManager, threadId = 0);
```

### `InstrumentCounterSlotsBuilder`

Allocates an array of `InstrumentCounterSlots` (one per instrument) from a given `CountersManager`.

```java
InstrumentCounterSlots[] slots = InstrumentCounterSlotsBuilder.allocate(countersManager, instrumentIds = new int[]{1, 2});
```

### `SessionCounterSlotsBuilder`

Allocates a `SessionCounterSlots` record from a given `CountersManager` for a given `sessionId`.

```java
SessionCounterSlots slots = SessionCounterSlotsBuilder.allocate(countersManager, sessionId = 1);
```

### `MinimalMatchingCommandFixture`

Creates a `MutableMatchingCommand` with a given `commandType`, leaving all other fields at defaults. Used in metrics tests that need to trigger counter increments without exercising matching logic.

### `MeterRegistryCapture`

A `SimpleMeterRegistry` wrapper (test-only) that records all `gauge.set()` and `counter.increment()` calls with timestamps, enabling assertions like "gauge X had value V during report cycle N."

### `StructuredLogCapture`

A Log4j2 `Appender` implementation (test-only) that captures `LogEvent` objects in a `List<LogEvent>`. Registered programmatically via the Log4j2 API before each test and deregistered in `@AfterEach`. Allows assertions on JSON field values without parsing files.

```java
StructuredLogCapture logCapture = new StructuredLogCapture();
logCapture.install(FIXTranslator.class);

// ... trigger code path ...

LogEvent event = logCapture.first();
assertThat(event.getMessage().getFormattedMessage())
    .contains("\"event\":\"ORDER_REJECTED\"")
    .contains("\"rejCode\":\"TICK_SIZE\"");
```

### `FakeMetricsProperties`

A pre-built `MarketProperties.Metrics` record factory for test scenarios:
- `FakeMetricsProperties.enabled()` — all defaults, enabled
- `FakeMetricsProperties.disabled()` — `enabled=false`
- `FakeMetricsProperties.sampleRateOne()` — `latencySampleRate=1`
- `FakeMetricsProperties.withWindowSize(n)` — custom window size

---

## Unit Tests

### `LatencyRingBufferTest`

**Purpose:** Validates sliding-window latency statistics computed by `LatencyRingBuffer` (AC-OB-01).

| Method | Scenario | Assertion |
|---|---|---|
| `emptyBuffer_returnsZeroStats` | No samples recorded | `min()`, `max()`, `mean()`, `sampleCount()` all return 0 |
| `singleSample_allStatsEqualSample` | Record one sample (100 ns) | `min()=100`, `max()=100`, `mean()=100`, `sampleCount()=1` |
| `multipleSamples_computesCorrectMinMaxMean` | Record samples [50, 200, 150] | `min()=50`, `max()=200`, `mean()=133` (truncated integer division) |
| `windowSizeOne_evictsImmediately` | Window=1; record 100 then 300 | `min()=max()=mean()=300`, `sampleCount()=2` |
| `ringWraparound_evictsOldestSample` | Window=3; record [10,20,30,400] | `min()=20`, `max()=400`, oldest sample (10) evicted |
| `fullWindow_countDoesNotExceedCapacity` | Window=5; record 10 samples | `sampleCount()=10` (total recorded), array scan covers only 5 valid entries |
| `multipleFullWraps_statisticsRemainConsistent` | Window=3; record 100 samples in a loop | `min()`, `max()`, `mean()` each reflect only the last 3 samples |
| `headIsVolatile_readerSeesLatestIndex` | Write from one thread, read from another via `Thread.join` | Reader observes the updated `head` without a `synchronized` block |

**Notes:** Do not test implementation details of `head` field visibility directly; test observable statistics instead. The volatile-head thread-safety test uses `Thread.join` (not `sleep`) as the happens-before edge.

---

### `MetricsReporterTest`

**Purpose:** Validates that `MetricsReporter.report()` reads off-heap slots and updates the Micrometer registry (AC-OB-03, AC-OB-07). All dependencies are injected via constructor; no Spring context needed.

| Method | Scenario | Assertion |
|---|---|---|
| `report_commandsReceived_updatesGauge` | Set `commandsReceivedSlot` to 42 before calling `report()` | Registry gauge `matching.commands.received.total` equals 42 |
| `report_fillsTotal_updatesGauge` | Set `fillsTotalSlot` to 99 | Registry gauge `matching.fills.total` equals 99 |
| `report_bookOpenOrders_updatesInstrumentGauge` | Set `openOrdersSlot` for instrument 1 to 7 | Gauge `book.open_orders{instrumentId=1}` equals 7 |
| `report_stopOrders_updatesInstrumentGauge` | Set `stopOrdersSlot` to 3 | Gauge `book.stop_orders{instrumentId=1}` equals 3 |
| `report_bidAskLevels_updatesInstrumentGauges` | Set `bidLevelsSlot=5`, `askLevelsSlot=6` | Both instrument gauges updated |
| `report_tradeVolumeNotional_updatesCounters` | Set cumulative slots | Counters reflect accumulated values |
| `report_sessionMessages_updatesSessionGauges` | Set `messagesReceivedSlot` for session 2 to 100 | Gauge `session.messages.received.total{sessionId=2}` equals 100 |
| `report_latencyWindow_computesMinMaxMean` | Record samples [50, 100, 150] into `LatencyRingBuffer` | Gauges `matching.command.latency.min.ns`, `max.ns`, `mean.ns` equal 50, 150, 100 |
| `report_poolExhaustedSlotNonZero_logsPoolExhaustedEvent` | Set `poolExhaustedSlot` to 1; call `report()` | `StructuredLogCapture` captures event with `"event":"POOL_EXHAUSTED"` and `"level":"ERROR"` |
| `report_queueOverflowSlotNonZero_logsQueueOverflowEvent` | Set `queueOutboundOverflowSlot` to 2; call `report()` | `StructuredLogCapture` captures event with `"event":"QUEUE_OVERFLOW"` and `"level":"WARN"` |
| `report_poolExhaustedSlotZero_doesNotLogEvent` | Leave `poolExhaustedSlot` at 0 | No `POOL_EXHAUSTED` log event captured |
| `report_allTagsPresent_instrumentTagIncluded` | Register instrument 5 gauge | Micrometer tag `instrumentId=5` present on `book.open_orders` meter |
| `report_allTagsPresent_threadTagIncluded` | Register thread 2 counter | Micrometer tag `threadId=2` present on `matching.commands.received.total` meter |
| `report_allTagsPresent_sessionTagIncluded` | Register session 3 gauge | Micrometer tag `sessionId=3` present on `session.messages.received.total` meter |
| `report_exceptionInSlotRead_logsWarnAndContinues` | Mock `CountersManager` to throw on specific slot read | `report()` does not propagate exception; subsequent slots are still processed |

---

### `MetricsConfigurationDisabledTest`

**Purpose:** Validates that `MetricsConfiguration` and `MetricsReporter` are absent when `market.metrics.enabled=false` (AC-OB-08).

Uses a minimal Spring Boot test slice (`@SpringBootTest` with `@TestPropertySource`) that includes only `MetricsConfiguration`.

| Method | Scenario | Assertion |
|---|---|---|
| `whenMetricsDisabled_metricsConfigurationBeanAbsent` | `market.metrics.enabled=false` | `ApplicationContext` does not contain a `MetricsConfiguration` bean |
| `whenMetricsDisabled_countersManagerBeanAbsent` | `market.metrics.enabled=false` | `ApplicationContext` does not contain a `CountersManager` bean |
| `whenMetricsDisabled_metricsReporterBeanAbsent` | `market.metrics.enabled=false` | `ApplicationContext` does not contain a `MetricsReporter` bean |
| `whenMetricsEnabled_allBeansPresent` | `market.metrics.enabled=true` | `CountersManager` and `MetricsReporter` beans both present |

---

### `MarketConfigValidatorMetricsTest`

**Purpose:** Validates the latency-sample-rate WARN rule in `MarketConfigValidator`.

| Method | Scenario | Assertion |
|---|---|---|
| `sampleRateOne_singleProcess_noWarning` | `latency-sample-rate=1`, `topology=SINGLE_PROCESS` | No warnings emitted |
| `sampleRateOne_multiProcessLocal_emitsWarn` | `latency-sample-rate=1`, `topology=MULTI_PROCESS_LOCAL` | Validator emits WARN containing "latency-sample-rate=1" |
| `sampleRateOne_multiMachine_emitsWarn` | `latency-sample-rate=1`, `topology=MULTI_MACHINE` | Validator emits WARN |
| `sampleRateHundred_anyTopology_noWarning` | `latency-sample-rate=100`, any topology | No warnings emitted |
| `sampleRateWarn_doesNotFailStartup` | `latency-sample-rate=1`, `topology=MULTI_MACHINE` | Validator returns without throwing; startup proceeds |

---

### `MatchingCounterSlotsTest`

**Purpose:** Validates that `MatchingCounterSlots` allocates distinct, non-negative slot IDs for all fields (AC-OB-02, AC-OB-06).

| Method | Scenario | Assertion |
|---|---|---|
| `allSlotsDistinct` | Allocate via `MatchingCounterSlotsBuilder` | All nine slot IDs are pairwise distinct |
| `allSlotsNonNegative` | Allocate via builder | All slot IDs >= 0 |
| `counterWriteIsVisibleFromManager` | Write to `commandsReceivedSlot` via `CountersManager`; read back | Read value equals written value |

---

### `InstrumentCounterSlotsTest`

**Purpose:** Validates per-instrument slot allocation and tag correctness (AC-OB-06, AC-OB-07).

| Method | Scenario | Assertion |
|---|---|---|
| `instrumentIdStoredCorrectly` | Allocate slots for `instrumentId=5` | `slots.instrumentId()` equals 5 |
| `allSlotsDistinctPerInstrument` | Allocate slots for one instrument | All six slot IDs pairwise distinct |
| `twoInstruments_noSlotCollision` | Allocate slots for instruments 1 and 2 | No slot ID is shared between the two `InstrumentCounterSlots` |

---

### `SessionCounterSlotsTest`

**Purpose:** Validates per-session slot allocation (AC-OB-06).

| Method | Scenario | Assertion |
|---|---|---|
| `sessionIdStoredCorrectly` | Allocate slots for `sessionId=3` | `slots.sessionId()` equals 3 |
| `allSlotsDistinct` | Allocate slots for one session | All seven slot IDs pairwise distinct |
| `twoSessions_noSlotCollision` | Allocate slots for sessions 1 and 2 | No shared slot IDs |

---

### `InstrumentProcessorMetricsTest`

**Purpose:** Validates that `InstrumentProcessor` increments off-heap counter slots correctly on the matching thread without heap allocation (AC-OB-02, AC-OB-07).

Dependencies: real `ClobMatchingEngine`, real `CountersManager`, mock `Transport` for outbound events.

| Method | Scenario | Assertion |
|---|---|---|
| `processNewOrder_incrementsCommandsReceivedAndOrdersNew` | Submit a single `NewOrder` command | `commandsReceivedSlot` = 1, `ordersNewSlot` = 1 |
| `processCancel_incrementsCommandsReceivedAndOrdersCancelled` | Submit a `Cancel` command for a resting order | `ordersCancelledSlot` = 1 |
| `processFillProducingMatch_incrementsFillsTotal` | Submit two crossing orders | `fillsTotalSlot` >= 1 (each side of match counted) |
| `processNewOrder_updatesOpenOrdersGauge` | Submit a resting limit order | `openOrdersSlot` for the instrument equals 1 |
| `matchingFill_updatesBidAskLevelGauges` | Submit orders that consume all levels | `bidLevelsSlot` or `askLevelsSlot` decrements accordingly |
| `matchingFill_accumulatesTradeVolumeSlot` | Submit two crossing orders at qty=50 | `tradeVolumeTotalSlot` >= 50 |
| `matchingFill_accumulatesTradeNotionalSlot` | Crossing orders at qty=100, price=123000000000 (123.00) | `tradeNotionalTotalSlot` = 100 × 123.00 in currency × 10,000 = 123000000 |
| `sampledCommand_recordsLatencySample` | `latencySampleRate=1`; submit one command | `LatencyRingBuffer.sampleCount()` = 1, `latencyRingBuffer.max() > 0` |
| `unsampledCommand_doesNotRecordLatencySample` | `latencySampleRate=1000`; submit 999 commands | `LatencyRingBuffer.sampleCount()` = 0 |
| `mpscQueueDepthWrittenAtDrainStart` | Enqueue 5 commands; start drain loop | `queueMpscDepthSlot` written with value >= 0 before first command is processed |
| `mpscHighwaterAdvancesButNeverDecreases` | Vary queue depth across multiple batches | `queueMpscHighwaterSlot` is monotonically non-decreasing |
| `poolExhaustion_incrementsPoolExhaustedSlot` | Configure pool size = 1; submit 2 resting orders | `poolExhaustedSlot` >= 1 |
| `noHeapAllocationOnHotPath` | Submit 1,000 commands with metrics enabled | `Runtime.totalMemory()` delta is zero (using `ThreadMXBean` allocation counting via `-Djdk.management.jmxremote` or JVM TI if available; alternatively assert indirectly that no GC occurs by checking `GarbageCollectorMXBean.getCollectionCount()` before and after) |

**Note on allocation assertion:** A pragmatic approach is to record `GarbageCollectorMXBean.getCollectionCount()` before and after processing 1,000 commands in a tight loop in Topology A (where GC is not suppressed). If count is unchanged, the test passes. A stricter assertion requires a Java agent; this is acceptable as a best-effort unit-test check, with the authoritative assertion in the JMH benchmark.

---

### `SessionHandlerMetricsTest`

**Purpose:** Validates that `SessionHandler` increments session-scoped counter slots on inbound and outbound FIX messages (AC-OB-02, AC-OB-06).

Dependencies: mocked `ExecutionReportBuilder`, real `CountersManager` and `SessionCounterSlots`.

| Method | Scenario | Assertion |
|---|---|---|
| `onMessage_incrementsMessagesReceivedSlot` | Call `onMessage()` once | `messagesReceivedSlot` = 1 |
| `sendMessage_incrementsMessagesSentSlot` | Trigger one outbound message | `messagesSentSlot` = 1 |
| `drainOutboundQueue_writesSpscDepthGauge` | Place 3 events in the outbound queue; call drain | `queueSpscDepthSlot` written with a non-negative value |
| `multipleMessages_countsAccumulateCorrectly` | Call `onMessage()` five times | `messagesReceivedSlot` = 5 |

---

### `PreTradeValidatorMetricsTest`

**Purpose:** Validates that `PreTradeValidator` increments `ordersRejectedSlot` on every rejection (AC-OB-02).

Dependencies: real `PreTradeValidator`, real `CountersManager` and `SessionCounterSlots`. Instrument config set to require tick-size conformance.

| Method | Scenario | Assertion |
|---|---|---|
| `tickSizeViolation_incrementsRejectedSlot` | Submit order with price not a multiple of tick size | `ordersRejectedSlot` = 1 |
| `validOrder_doesNotIncrementRejectedSlot` | Submit conformant order | `ordersRejectedSlot` = 0 |
| `multipleRejections_counterAccumulates` | Submit three invalid orders | `ordersRejectedSlot` = 3 |
| `rejection_doesNotIncrementOnce_thenAccept_counterStaysAtOne` | Reject then accept | `ordersRejectedSlot` = 1 after two calls |

---

### `MarketAcceptorMetricsTest`

**Purpose:** Validates that `MarketAcceptor` increments `disconnectsTotalSlot` on unexpected disconnect (AC-OB-02).

| Method | Scenario | Assertion |
|---|---|---|
| `unexpectedDisconnect_incrementsDisconnectsSlot` | Simulate `onLogout()` with unclean reason | `disconnectsTotalSlot` = 1 |
| `cleanLogout_doesNotIncrementDisconnectsSlot` | Simulate `onLogout()` with clean reason | `disconnectsTotalSlot` = 0 |

---

### `FIXTranslatorStructuredLogTest`

**Purpose:** Validates that `FIXTranslator` emits the correct structured log events with correct fields (AC-OB-09).

Uses `StructuredLogCapture` installed on `FIXTranslator.class`.

| Method | Scenario | Expected log event |
|---|---|---|
| `acceptedOrder_emitsOrderNewEvent` | Valid order forwarded to transport | `event=ORDER_NEW`, `level=INFO`, `session`, `instId`, `orderId`, `clOrdId`, `side`, `orderType`, `px`, `qty` all present |
| `rejectedOrder_emitsOrderRejectedEvent` | Order rejected by validator | `event=ORDER_REJECTED`, `level=WARN`, `rejCode` matches catalogue, `reason` non-empty |
| `tickSizeRejection_rejCodeIsTickSize` | Price not a multiple of tick size | `rejCode=TICK_SIZE` |
| `cancelRejected_emitsOrderCancelRejectedEvent` | Cancel for unknown orderId | `event=ORDER_CANCEL_REJECTED`, `level=WARN` |
| `orderNew_threadFieldMatchesSessionThread` | Check log event thread field | `thread` field contains the session thread name |
| `orderRejected_stopPxAbsentForNonStopOrder` | Non-stop order rejected | Log event JSON does not contain `stopPx` field |
| `orderNew_allRequiredCommonFieldsPresent` | Any accepted order | `ts`, `level`, `thread`, `logger`, `event`, `msg` all present |

---

### `ExecutionReportBuilderStructuredLogTest`

**Purpose:** Validates that `ExecutionReportBuilder` emits correct structured log events for execution report types (AC-OB-09).

| Method | Scenario | Expected log event |
|---|---|---|
| `fillEvent_emitsOrderFillEvent` | `ExecType.FILL` event received | `event=ORDER_FILL`, `lastPx`, `lastQty`, `cumQty`, `leavesQty` present |
| `partialFillEvent_emitsOrderPartialFillEvent` | `ExecType.PARTIAL_FILL` | `event=ORDER_PARTIAL_FILL`, `leavesQty > 0` |
| `cancelledEvent_emitsOrderCancelEvent` | `ExecType.CANCELLED` | `event=ORDER_CANCEL`, `level=INFO` |
| `replacedEvent_emitsOrderReplacedEvent` | `ExecType.REPLACE` | `event=ORDER_REPLACED`, `origClOrdId` present |
| `fillEvent_lastPxIsZeroForNewAck` | `ExecType.NEW` ack | `event` is `ORDER_NEW` (or none if produced by FIXTranslator); no `lastPx` or `lastQty` on NEW |
| `logonEvent_emitsSessionLogonEvent` | `onLogon()` triggered | `event=SESSION_LOGON`, `level=INFO`, `session` field present |
| `cleanLogoutEvent_emitsSessionLogoutEvent` | Clean `onLogout()` | `event=SESSION_LOGOUT`, `level=INFO` |
| `unexpectedDisconnect_emitsSessionDisconnectEvent` | Unclean `onLogout()` | `event=SESSION_DISCONNECT`, `level=WARN` |
| `cancelOnDisconnect_emitsCodCancelAllEvent` | CoD triggered in `onLogout()` | `event=COD_CANCEL_ALL`, `level=INFO` |

---

## Integration Tests

### `PrometheusEndpointIntegrationTest`

**Purpose:** Validates that the Prometheus scrape endpoint at `/actuator/prometheus` exposes all configured metrics (AC-OB-04).

**Setup:** `@SpringBootTest(webEnvironment = RANDOM_PORT)` with `market.metrics.enabled=true`, `market.metrics.prometheus.enabled=true`, `market-metrics-prometheus` on the classpath. Uses `TestRestTemplate` to scrape the endpoint.

| Method | Scenario | Assertion |
|---|---|---|
| `prometheusEndpointReturns200` | GET `/actuator/prometheus` | HTTP 200, content-type `text/plain` |
| `prometheusResponse_containsMatchingLatencyMetrics` | Scrape after one `MetricsReporter` cycle | Response body contains `matching_command_latency_min_ns` (Prometheus normalizes `.` and `_`) |
| `prometheusResponse_containsBookStateMetrics` | Scrape after seeding a counter slot | Response body contains `book_open_orders` |
| `prometheusResponse_containsSessionMetrics` | Scrape after seeding a session counter | Response body contains `session_messages_received_total` |
| `prometheusResponse_containsInstrumentIdTag` | At least one instrument registered | Response body contains `instrumentId=` label |
| `prometheusDisabled_endpointAbsent` | `market.metrics.prometheus.enabled=false` | GET `/actuator/prometheus` returns 404 or endpoint not mapped |

**Note:** Prometheus metric name normalization converts `.` to `_`. Assertions use the normalized forms (e.g. `matching_command_latency_min_ns`).

---

### `StatsdPushIntegrationTest`

**Purpose:** Validates that StatsD push sends UDP datagrams when enabled (AC-OB-05).

**Setup:** Bind a `DatagramSocket` on `localhost` at a random port before the Spring context starts. Pass the port as `market.metrics.statsd.port`. Set `market.metrics.statsd.enabled=true` and a short `reporting-interval-ms=100`. Wait up to 2 seconds for at least one datagram to arrive. `@SpringBootTest` with `market-metrics-statsd` on the classpath.

| Method | Scenario | Assertion |
|---|---|---|
| `statsdEnabled_datagramReceivedWithinTimeout` | Wait 2s | At least one UDP datagram received on the test socket |
| `statsdDatagram_containsKnownMetricName` | Parse first datagram | Datagram body contains at least one known metric name fragment (e.g. `matching`) |
| `statsdDisabled_noDatagramSent` | `market.metrics.statsd.enabled=false` | No UDP datagram received within 1s |

**Note:** This test requires binding a real UDP socket. It is marked `@Tag("integration")` and excluded from the default Surefire unit-test run; included explicitly with `-Dgroups=integration`.

---

### `StructuredLogFormatIntegrationTest`

**Purpose:** Validates that structured log output is JSON Lines format via the async appender and that the matching thread does not emit any log events (AC-OB-09).

**Setup:** `@SpringBootTest` with `market.metrics.enabled=true`. Replace the Log4j2 appender with `StructuredLogCapture` installed globally. Submit a sequence of orders (reject one, accept one, trigger a fill). Stop the context.

| Method | Scenario | Assertion |
|---|---|---|
| `allCapturedEvents_areValidJson` | Submit 10 orders | Each captured log event message is a valid JSON object (parsed with Jackson) |
| `allCapturedEvents_haveRequiredCommonFields` | Any log event | `ts`, `level`, `thread`, `logger`, `msg` present in every event |
| `orderRejectedEvent_hasRejCodeAndReason` | Submit invalid order | Event with `event=ORDER_REJECTED` has non-empty `rejCode` and `reason` |
| `fillEvent_hasLastPxLastQtyCumQtyLeavesQty` | Trigger a fill | Event with `event=ORDER_FILL` has all four numeric fill fields |
| `matchingThreadEvents_absent` | Submit orders that exercise matching | No captured log event has a `thread` field value matching `matching-*` pattern |
| `sessionLogon_emittedOnContextStart` | Start context with FIX session configured | At least one event with `event=SESSION_LOGON` captured |

---

## Performance Tests (JMH)

### `LatencyRingBufferBenchmark`

**Module:** `market-app` (benchmark source set)
**Run:** `java -jar market-app/target/benchmarks.jar LatencyRingBufferBenchmark -f 1 -wi 5 -i 10`

```java
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
public class LatencyRingBufferBenchmark {

    private LatencyRingBuffer ringBuffer;

    @Setup
    public void setup() {
        ringBuffer = new LatencyRingBuffer(1000);
    }

    @Benchmark
    public void record() {
        ringBuffer.record(42L);
    }

    @Benchmark
    public long scanMin() {
        return ringBuffer.min();
    }
}
```

**Target:** `record()` must complete in < 10 ns (array write + volatile head update); `scanMin()` for window size 1000 must complete in < 5 µs.

**Rationale:** The `record()` path executes on the matching thread on every sampled command (once per `latencySampleRate` commands). With `latencySampleRate=1000` and a 10 ns budget, the amortized overhead per command is < 0.01 ns — negligible relative to the 1 ms N-01 budget.

---

### `CounterSlotWriteBenchmark`

**Module:** `market-matching` (benchmark source set)
**Run:** `java -jar market-matching/target/benchmarks.jar CounterSlotWriteBenchmark -f 1 -wi 5 -i 10`

```java
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
public class CounterSlotWriteBenchmark {

    private CountersManager countersManager;
    private int slot;

    @Setup
    public void setup() {
        UnsafeBuffer metadata = new UnsafeBuffer(new byte[4096 * 256]);
        UnsafeBuffer values   = new UnsafeBuffer(new byte[4096 * 8]);
        countersManager = new CountersManager(metadata, values);
        slot = countersManager.allocate("bench.counter");
    }

    @Benchmark
    public void incrementCounter() {
        countersManager.incrementCounter(slot);
    }

    @Benchmark
    public void setCounterValue() {
        countersManager.setCounterValue(slot, 42L);
    }

    @Benchmark
    public long getCounterValue() {
        return countersManager.getCounterValue(slot);
    }
}
```

**Target:** `incrementCounter()` and `setCounterValue()` each complete in < 5 ns (one `Unsafe.putLong` + cache-line consideration). `getCounterValue()` (volatile read) < 10 ns.

**Rationale:** Multiple counter slot writes occur per command in `InstrumentProcessor.process()`. With 10 writes at < 5 ns each = < 50 ns total overhead per command — well within the 1 ms N-01 budget and does not allocate.

---

### `MetricsReporterCycleBenchmark`

**Module:** `market-app` (benchmark source set)

```java
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Thread)
public class MetricsReporterCycleBenchmark {

    private MetricsReporter reporter;

    @Setup
    public void setup() {
        // Construct MetricsReporter with real CountersManager, SimpleMeterRegistry,
        // and pre-populated slot arrays for 10 instruments and 10 sessions
        ...
    }

    @Benchmark
    public void oneReportCycle() {
        reporter.report();
    }
}
```

**Target:** One `report()` cycle covering 10 instruments and 10 sessions must complete in < 1 ms. This verifies that the MetricsReporter's wake cycle does not consume excessive CPU on the background thread.

---

## Acceptance Criteria Coverage

| AC ID | Criterion | Test Methods |
|---|---|---|
| AC-OB-01 | Latency min/max/mean over configurable sliding window; only sampled commands incur nanoTime | `LatencyRingBufferTest.*`, `InstrumentProcessorMetricsTest.sampledCommand_*`, `InstrumentProcessorMetricsTest.unsampledCommand_*`, `LatencyRingBufferBenchmark` |
| AC-OB-02 | Off-heap counters updated on matching thread with no heap allocation | `InstrumentProcessorMetricsTest.*`, `SessionHandlerMetricsTest.*`, `PreTradeValidatorMetricsTest.*`, `MarketAcceptorMetricsTest.*`, `CounterSlotWriteBenchmark`, `InstrumentProcessorMetricsTest.noHeapAllocationOnHotPath` |
| AC-OB-03 | MetricsReporter reads off-heap slots and updates registry at configurable interval | `MetricsReporterTest.report_*` |
| AC-OB-04 | Prometheus endpoint exposes all configured metrics | `PrometheusEndpointIntegrationTest.*` |
| AC-OB-05 | StatsD push sends UDP datagrams when enabled | `StatsdPushIntegrationTest.*` |
| AC-OB-06 | Instrument-level tag `instrumentId`; thread-level tag `threadId`; session-level tag `sessionId` | `MetricsReporterTest.report_allTagsPresent_*`, `InstrumentCounterSlotsTest.*`, `SessionCounterSlotsTest.*`, `PrometheusEndpointIntegrationTest.prometheusResponse_containsInstrumentIdTag` |
| AC-OB-07 | Book-state gauges (open orders, stop orders, bid/ask levels, volume, notional) readable from MetricsReporter | `MetricsReporterTest.report_book*`, `InstrumentProcessorMetricsTest.processNewOrder_updatesOpenOrdersGauge`, `InstrumentProcessorMetricsTest.matchingFill_*` |
| AC-OB-08 | Metrics disabled: no reporter thread, no off-heap slots, zero overhead | `MetricsConfigurationDisabledTest.*` |
| AC-OB-09 | Structured log output in JSON Lines format via async appender; no logging on matching thread | `FIXTranslatorStructuredLogTest.*`, `ExecutionReportBuilderStructuredLogTest.*`, `StructuredLogFormatIntegrationTest.*` |

---

## Test Configuration

### `application-test.yml` (for Spring-based tests)

```yaml
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: true
    reporting-interval-ms: 100
    latency-sample-rate: 1
    latency-window-size: 100
    prometheus:
      enabled: true
    statsd:
      enabled: false
  order-entry:
    port: 0
  market-data:
    port: 0
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.01"
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: false
      allowed-instruments: "*"
```

**Notes:**
- `latency-sample-rate: 1` — sample every command in tests to guarantee measurable samples with small test order counts
- `reporting-interval-ms: 100` — short interval so integration tests do not need long waits
- Ports 0 allow OS to assign free ports, preventing conflicts in parallel test runs

### JUnit 5 Tag Taxonomy

| Tag | Meaning | Default Surefire Behavior |
|---|---|---|
| `unit` | No Spring context, no I/O, < 100 ms | Included in `mvn test` |
| `integration` | Spring context or real I/O (UDP, file) | Excluded from `mvn test`; run via `-Dgroups=integration` |
| `benchmark` | JMH benchmarks | Never run by Surefire; run via benchmark JAR |

### Maven Surefire Configuration

```xml
<!-- market-app/pom.xml -->
<plugin>
  <artifactId>maven-surefire-plugin</artifactId>
  <configuration>
    <excludedGroups>integration,benchmark</excludedGroups>
  </configuration>
</plugin>
```

Integration tests are run in a separate Maven execution or CI stage after the unit-test stage:

```bash
mvn test -Dgroups=integration -pl market-app
```

### Testcontainers Requirement

`StatsdPushIntegrationTest` does not require Docker (it uses a plain `DatagramSocket`). No Testcontainers dependency is added by Feature 010 tests. The Prometheus integration test uses only Spring Boot's built-in Actuator; no external container is required.

---

## Gaps and Risks

### Gap 1 — Allocation assertion precision

The `noHeapAllocationOnHotPath` unit test relies on `GarbageCollectorMXBean.getCollectionCount()` as a proxy for allocation. This is a coarse signal: a GC may not be triggered even if allocation occurred (if the heap has free space). The authoritative allocation check is in the JMH benchmark via `-prof gc` (JMH GC profiler, which uses `ThreadMXBean` allocation counters). Recommendation: mark the unit test as a best-effort guard and document that the JMH `CounterSlotWriteBenchmark` with `-prof gc` is the definitive test for AC-OB-02 allocation freedom.

### Gap 2 — Matching thread log absence is not enforced at compile time

The design prohibits Log4j2 calls on the matching thread but enforces this only architecturally (by convention that `InstrumentProcessor` has no logger field). The `StructuredLogFormatIntegrationTest.matchingThreadEvents_absent` test provides a runtime check, but only covers the test scenario's command set. A static analysis rule (e.g. ArchUnit) could enforce that no class in the `market-matching` module imports `org.apache.logging.log4j` except in test scope. This is noted as a potential follow-on ArchUnit test not designed here.

### Gap 3 — StatsD integration test is timing-dependent

`StatsdPushIntegrationTest.statsdEnabled_datagramReceivedWithinTimeout` waits up to 2 seconds for a UDP datagram. If the CI host is under heavy load and the Spring context starts slowly, the test may flake. Mitigation: use a `CountDownLatch` released by the test socket's `receive()` call, with a 5-second timeout and a clear failure message identifying the timing issue.

### Gap 4 — LatencyRingBuffer concurrent-read test uses Thread.join

The `headIsVolatile_readerSeesLatestIndex` test uses `Thread.join` to establish a happens-before relationship, making the test deterministic. If the implementation omits the `volatile` keyword on `head`, the reader may still see the updated value due to x86 TSO cache coherency. On ARM (weaker memory model), the test would reliably detect the missing volatile. Document that this test provides meaningful coverage only on ARM or with JVM reordering stress tools (e.g. jcstress). This is a known limitation of memory-model tests on x86.

### Gap 5 — Log4j2 JsonTemplateLayout field schema not tested

The tests capture structured log events via `StructuredLogCapture` and assert on JSON field presence. They do not validate the `JsonTemplateLayout` template file (`log4j2-json-template.json`) directly. A configuration integration test that starts the full Spring context with file-based logging and parses the output `structured.log` file would provide stronger coverage. This is deferred to an operational validation step rather than a unit or integration test.

### Gap 6 — MetricsReporter rate computation not covered

`MetricsReporter` computes per-interval rates (commands/second, fills/second) by comparing current and previous slot values. The current test design (`MetricsReporterTest`) only asserts on the raw gauge values read from slots, not on the derived rate values registered as Micrometer meters. A follow-on test should call `report()` twice with a known delta between calls and assert that the rate meter reflects the delta divided by the interval.
