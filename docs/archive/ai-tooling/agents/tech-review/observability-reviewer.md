# Agent: Observability Implementation Reviewer

## Purpose

Verify that the tech design for Feature 010 (Observability) correctly implements the system-level observability specification. This reviewer focuses on four implementation-specific concerns: Micrometer binder registration and correctness, Prometheus scrape safety, `MetricsReporter` semantic correctness (delta vs. cumulative, Counter vs. Gauge API usage), and Log4j2 async appender configuration. It does not re-audit metric naming or catalogue completeness (those are the system-phase observability reviewer's responsibility).

## Skills

- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__references` to verify every `MetricsReporter` call site uses the correct API (Counter vs. Gauge), `mcp__jdtls__hover` to inspect Micrometer binder signatures, `mcp__jdtls__definition` to navigate to metric registration sites

## Documents to Read (in order)

1. `docs/tech-design/features/010-observability.md` — class designs, `MetricsReporter`, `CountersManager` slot layout, `MetricsConfiguration`, Log4j2 config
2. `docs/system-design/features/010-observability/requirements.md` — metric catalogue (types and tags) and acceptance criteria to verify against
3. `docs/system-design/features/010-observability/design.md` — thread constraint table, alert rules, structured log field schema
4. `docs/tech-design/reference/framework-patterns.md` — Spring Boot auto-configuration patterns, Micrometer binder registration, Prometheus actuator setup
5. `docs/tech-design/reference/java-conventions.md` — class names, module placements
6. `docs/tech-design/reference/build-and-test.md` — module graph; JVM flags (§6 ZGC config, §7 thread affinity); GC log configuration

---

## Review Checklist

### 1. Micrometer Binder Registration

The metric catalogue lists JVM/GC metrics (`jvm.gc.pause`, `jvm.memory.used`, `jvm.threads.live`, `system.cpu.usage`, `process.cpu.usage`) as "bound automatically by JVM binders." Verify these binders are correctly registered:

- [ ] Does `MetricsConfiguration` (or a `market-metrics-*` auto-configuration class) explicitly register the following Micrometer binders: `JvmGcMetrics`, `JvmMemoryMetrics`, `JvmThreadMetrics`, `ProcessorMetrics`, `ClassLoaderMetrics`? Micrometer does not register these automatically without a binder registration step (in a pure Spring Boot app, `MeterBinder` beans are auto-discovered, but only if the `spring-boot-actuator-autoconfigure` module is on the classpath and active).
- [ ] Are the binders registered only when `market.metrics.enabled=true`? Registering binders when metrics are disabled would violate Rule O-08 (zero overhead when disabled).
- [ ] Do any binder-produced metric names collide with catalogue-defined metric names? (e.g., if a binder produces `jvm.gc.pause` and `MetricsReporter` also registers a metric with a similar name, the latter silently wins or throws a `MeterAlreadyExistsException`.)
- [ ] Is `JvmGcMetrics` closed on shutdown? It opens a `GarbageCollectionNotificationInfo` listener — if not closed, it leaks a JMX listener reference on application restart (relevant for tests that restart the Spring context).

### 2. Prometheus Scrape Safety

The Prometheus pull endpoint (`/actuator/prometheus`) is served by the Spring actuator's embedded HTTP server on the management port. A scrape triggers `PrometheusMeterRegistry.scrape()`, which iterates all registered meters and serialises their current values.

- [ ] **Thread safety during scrape:** `MetricsReporter` calls `registry.gauge(...)` / `registry.counter(...).increment(...)` on the `metrics-reporter` thread; the Prometheus scrape thread calls `registry.scrape()` concurrently. Does `PrometheusMeterRegistry` use internal synchronisation (it does — it uses a `ConcurrentHashMap` internally) that makes concurrent reads safe? Is this explicitly noted in the design or left as an implicit assumption?
- [ ] **Scrape latency at scale:** At the maximum configured instrument count × sessions × threads, how many distinct time-series does the registry contain? Estimate: `N_instruments` book-state metrics + `N_threads` latency/throughput metrics + `N_sessions` session metrics. At high counts (e.g., 500 instruments × 6 book metrics + 100 sessions × 5 session metrics = 3,500+ series), scrape serialisation takes measurable wall time. Is there a documented scrape timeout recommendation (`scrape_timeout` in Prometheus config)?
- [ ] **Scrape port isolation:** Is the Prometheus scrape endpoint served on the Spring management port (separate from the FIX acceptor ports)? Scrape HTTP requests must not share a thread pool with FIX session processing. Is the management server configured on a dedicated port (`management.server.port`)?
- [ ] **`@Timed` annotation risk:** If any `@Timed` annotation is placed on methods in `market-session` or `market-matching`, Micrometer creates a per-invocation timer that allocates a `Sample` object on each call. Verify that no `@Timed` annotations appear on hot-path methods — allocation-free Rule O-03 prohibits this.

### 3. `MetricsReporter` Semantic Correctness

This is the highest-risk implementation section. `MetricsReporter` reads off-heap `CountersManager` slots and updates a Micrometer `MeterRegistry`. The two key correctness invariants are:

#### 3a. Counter Semantics (delta vs. cumulative)

Off-heap slots accumulate monotonically since startup (e.g., `matching.commands.received.total` counts every command since the process started). Micrometer `Counter` also accumulates monotonically. The correct update pattern is:

```
delta = currentSlotValue - lastObservedSlotValue
counter.increment(delta)
lastObservedSlotValue = currentSlotValue
```

The **incorrect** pattern is calling `counter.increment(currentSlotValue)` on every reporter cycle, which would double-count.

- [ ] Does `MetricsReporter` maintain a `lastObservedSlotValue` per counter slot between reporting cycles?
- [ ] If the process restarts and the off-heap slot resets to 0 while the Prometheus TSDB retains the previous cumulative counter value, does the exported counter go backwards? (Prometheus counters must never decrease — a reset to 0 should be exposed via a `_created` timestamp or a monotonic counter.) Is this restart-reset scenario documented?

#### 3b. Gauge Semantics (supplier vs. value-set)

Micrometer gauges should be registered with a supplier function (`Gauge.builder(name, object, ToDoubleFunction)`), not by calling a value-set method on each reporter cycle. Supplying a value directly (via `registry.gauge(name, value)`) creates a `WeakReference`-backed gauge that can be garbage-collected if the referent is not strongly held elsewhere.

- [ ] Does `MetricsReporter` use `Gauge.builder(name, counterSlots, slots -> slots.getOpenOrders())` or equivalent supplier-based registration?
- [ ] Are gauges registered once at startup (in `MetricsConfiguration` or at first reporter cycle) and then updated via the supplier on scrape, rather than re-registered on every reporter wake?
- [ ] For the `queue.mpsc.depth` and `queue.spsc.depth` gauges: these are sampled at the start of each drain cycle by the matching thread and written to an off-heap slot. The Micrometer gauge supplier reads the slot value. Is there a race between the matching thread writing the slot and the scrape thread reading the gauge value? (Agrona `CountersManager` uses volatile reads/writes — is this explicitly relied upon here?)

#### 3c. Config Key Mismatch Risk

The `MetricsReporter` `@Scheduled` annotation in the tech design uses `${market.metrics.reporting-interval-ms:1000}`. The config schema in `requirements.md` defines `market.metrics.reporting-interval-seconds` (not `reporting-interval-ms`) as the canonical key, with `reporting-interval-ms` as a deprecated alias.

- [ ] Does `MetricsReporter`'s `@Scheduled` annotation reference the canonical key `reporting-interval-seconds` (converting to milliseconds) rather than the deprecated alias?
- [ ] Is there a `MarketConfigValidator` check that emits WARN when the deprecated `reporting-interval-ms` key is present (consistent with the deprecation note in the config schema)?

### 4. Log4j2 Async Appender Configuration

- [ ] **AsyncLoggerContextSelector JVM flag:** Is `-DLog4jContextSelector=org.apache.logging.log4j.core.async.AsyncLoggerContextSelector` documented as a required JVM startup argument for production deployments (alongside the ZGC flags in `build-and-test.md` §6)?
- [ ] **Ring buffer size:** The design specifies 262,144 entries. Is this configurable via system property (`log4j2.asyncLoggerRingBufferSize`)? At peak load (e.g., 10,000 fills/second × 2 session events per fill = 20,000 events/second), 262,144 entries provides ~13 seconds of buffering before the ring fills — is this headroom sufficient, and is the calculation documented?
- [ ] **Wait strategy per thread type:** The design specifies `BLOCK` for session threads (fill events must not be discarded) and `DISCARD` for non-critical threads. Verify that the `log4j2.xml` or the `AsyncLoggerConfig` applies the correct wait strategy per logger/thread combination — `BLOCK` is the Log4j2 default, but `DISCARD` must be explicitly configured per appender.
- [ ] **Matching thread exclusion:** The design states the matching thread must never call any Log4j2 method. Is this enforced architecturally (i.e., `InstrumentProcessor` and `ClobMatchingEngine` hold no `Logger` field references)? The tech design should confirm this with an explicit note in the `InstrumentProcessor` class description — absence of a `Logger` field is the architectural enforcement mechanism.
- [ ] **`JsonTemplateLayout` template file:** The design references `log4j2-json-template.json` in the classpath. Is this file's contents described in the tech design? Is there a risk of the template file being absent from the production build (not included in `market-app`'s resources)?
- [ ] **Log file path configuration:** The design specifies `structured.log` and `diagnostic.log` as output paths. Are these configurable via system property (for containerised deployments where stdout is preferred over file output)? Is there a `STDOUT`-appender variant documented for container environments?

### 5. `CountersManager` Slot Sizing

The `MetricsConfiguration` class declares `METADATA_LENGTH` and `VALUES_LENGTH` as compile-time constants with placeholder values (`/* 4096 * metadata_entry_size */`).

- [ ] Have the actual slot counts been calculated? The required slots are: `N_threads × matching_slots` + `N_instruments × instrument_slots` + `N_sessions × session_slots`. With `MatchingCounterSlots` having 9 fields, `InstrumentCounterSlots` having 6 fields (plus `fillCount` and `commandCount` not in the record), and `SessionCounterSlots` having ~5 fields, the total at maximum configured scale should be derivable.
- [ ] Is there a startup assertion or `MarketConfigValidator` check that the `CountersManager` buffer is large enough for the configured number of instruments, sessions, and threads? If the buffer is undersized, `CountersManager.allocate()` throws at startup — but only if the allocation is attempted. If slots are allocated lazily, an undersized buffer fails only when a new instrument is added at runtime.
- [ ] Is the `CountersManager` buffer size documented in the config schema as a tunable parameter (`market.metrics.counters-buffer-bytes`), or is it always derived from the instrument/session/thread counts at startup?

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — Micrometer binders are correctly registered, Prometheus scrape is thread-safe and isolated, `MetricsReporter` uses correct delta/supplier semantics, Log4j2 async config is complete and correct, and `CountersManager` sizing is validated at startup.

**APPROVED WITH CONDITIONS** — Implementation gaps exist but do not cause silent data loss or correctness failures in normal operation. Immediately follow with:

```
## Conditions
1. [Class/config, issue, recommended fix]
```

**BLOCKED** — A semantic error that would produce incorrect metric values (counter double-counting, gauge GC'd and reporting 0, matching thread calling Log4j2 on the hot path, or `CountersManager` undersized with no startup guard). Immediately follow with:

```
## Blocking Issues
1. [Class/config, issue, why blocking, recommended fix]
```

An issue is **blocking** if: counter values are incorrect due to delta/cumulative confusion; gauges silently return 0 due to GC of the weak reference; the matching thread has a reachable `Logger` reference; or the `CountersManager` can be undersized without a startup failure.

An issue is a **condition** if: a binder is missing but the metric can be added later without design changes; a config key mismatch is present but the deprecated alias still works; or the ring buffer size is not documented but the default is sufficient.

### Detail Sections

**Binder Registration Assessment** — which binders are registered, which are missing, any collision risks.

**Scrape Safety Assessment** — thread-safety analysis, scrape latency estimate at maximum scale, port isolation.

**`MetricsReporter` Correctness Assessment** — delta tracking for counters, supplier vs. value-set for gauges, config key consistency.

**Log4j2 Configuration Assessment** — JVM flag coverage, ring buffer sizing, wait strategy correctness, matching thread exclusion enforcement.

**`CountersManager` Sizing Assessment** — slot count calculation, startup validation, configurability.

**Design-Level Recommendations** — additions to `010-observability.md` or `framework-patterns.md` that would close identified gaps.
