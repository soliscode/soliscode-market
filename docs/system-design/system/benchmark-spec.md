# Benchmark Specification

> Validates SC-10 (throughput ≥ 10,000 matched orders/second) and N-01 (order-to-execution-report round trip ≤ 1 ms p99).
> See [quality-requirements.md](quality-requirements.md) for the full NFR definitions.

---

## 1. Purpose and Scope

This document defines the benchmark harness, order-type mix, hardware profile, GC configuration, load generation strategy, and pass/fail criteria required to produce reproducible, rigorous measurements for SC-10 and N-01. A benchmark that does not conform to this specification is not considered valid evidence for either criterion.

Two benchmark modes are defined:

| Mode | Validates | Primary metric |
|------|-----------|---------------|
| **Throughput benchmark** | SC-10 | Matched orders/second sustained over the measurement window |
| **Latency benchmark** | N-01 | p50 / p99 / p999 / max round-trip time under target load |

Both modes run against the same matching-engine configuration. The latency benchmark must be run at the SC-10 target load rate (10,000 orders/second) to validate N-01 under realistic throughput conditions.

---

## 2. Benchmark Harness

### 2.1 Framework

All benchmarks must be implemented using **JMH** (Java Microbenchmark Harness, `org.openjdk.jmh`). Hand-rolled loop benchmarks are not acceptable — they do not account for JIT dead-code elimination, constant folding, loop unrolling, or OSR compilation artefacts.

Required JMH annotations:

```java
@BenchmarkMode(Mode.SampleTime)         // per-invocation latency distribution
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 3, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 10, time = 5, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1, jvmArgsPrepend = {"-XX:+UseZGC", "-XX:+ZGenerational",
        "-Xms4g", "-Xmx4g", "-XX:+AlwaysPreTouch"})
@State(Scope.Benchmark)
```

`@BenchmarkMode(Mode.SampleTime)` is mandatory. `Mode.Throughput` alone is not sufficient — it averages over the measurement window and hides tail latency, which is the primary risk dimension for N-01.

### 2.2 Dead-Code Elimination

The result of every `MatchingEngine.submit()` call must be consumed via `Blackhole.consume()` to prevent the JIT from eliminating the computation as dead code:

```java
@Benchmark
public void matchOrder(Blackhole bh) {
    bh.consume(matchingEngine.submit(nextCommand()));
}
```

### 2.3 Non-Constant Inputs

Order parameters (price, quantity, side) must vary across benchmark iterations using a pre-generated `@State`-backed command array. A benchmark driven by constant inputs allows the JIT to constant-fold the matching computation, producing results that are not representative of production behaviour.

### 2.4 Warmup

The 5-iteration × 3-second warmup is the minimum required for the JIT to reach tier-4 (C2) compilation on the hot matching methods (`ClobMatchingEngine.submit()`, `SortedLongKeyMap` operations, `ArrayDeque` head/tail). Reducing warmup below this threshold risks measuring partially-compiled or interpreted code.

---

## 3. Order-Type Mix

The benchmark command stream must use the following mix. A benchmark consisting entirely of resting limit orders (no fills) does not exercise the fill path, `BookChanged` emission, or `StopList.checkTriggers()` and is not a valid SC-10 measurement.

| Order type | Share | Rationale |
|------------|-------|-----------|
| Resting limit order (passive, no immediate fill) | 45% | Exercises insert path, `SortedLongKeyMap.put()`, pool claim |
| Aggressive limit order (crosses spread, produces fill) | 25% | Exercises fill path, `MatchingEvent` emission, `StopList.checkTriggers()` |
| Market order | 15% | Exercises market sweep path, partial fill, `ExecType=Cancelled` on no liquidity |
| Cancel | 10% | Exercises `OrderManager.cancel()`, pool return, `BookChanged` emission |
| IOC / FOK | 5% | Exercises FOK dry-run traversal, IOC immediate expiry |

The pre-loaded order book at benchmark start must contain at least 50 resting limit orders on each side across at least 10 distinct price levels, so that aggressive orders and market orders have liquidity to consume. A cold-start book (no resting orders) produces unrepresentative results for the aggressive and market-order paths.

### 3.1 Definition of "Matched Order" (SC-10)

For the SC-10 pass criterion, **"matched orders/second"** means `submit()` calls that produce at least one `MatchingEvent` with `execType = FILL` or `PARTIAL_FILL`. Resting limit orders that produce no fill are not counted toward the SC-10 rate.

The benchmark harness must track and report both:
- Total `submit()` calls/second (overall throughput)
- Fill-producing `submit()` calls/second (SC-10 metric)

SC-10 passes when the fill-producing rate ≥ 10,000/second sustained over the 10-iteration measurement window.

---

## 4. Load Generation Strategy

### 4.1 Coordinated Omission

The latency benchmark (N-01 validation) must use a **fixed-rate load generator**, not a closed-loop issuer. A closed-loop issuer (issue → wait for response → issue next) measures throughput under zero queue depth and systematically underestimates queuing latency under load. It cannot observe the latency distribution that a client at 10,000 orders/second actually experiences.

Correct approach: the producer thread issues commands at a pre-determined rate (10,000/second = one command every 100 µs) using `LockSupport.parkNanos()` or a spin-wait on `System.nanoTime()`, independent of consumer response time. If the consumer falls behind, queuing latency accumulates and is reflected in the measured distribution.

### 4.2 Queue Depth

The benchmark must drive the matching engine via the `MpscArrayQueue` (the same end-to-end path used in production) rather than calling `submit()` directly. Direct `submit()` calls bypass queue enqueue/dequeue latency and produce results that are not representative of production p99.

---

## 5. Histogram and Reporting

Results must be reported using **HDR Histogram** (via JMH's built-in `SampleTime` histogram output or `org.HdrHistogram` directly). Simple mean and standard deviation are not sufficient — they discard tail information.

Required reported percentiles for each benchmark run:

| Percentile | SC-10 benchmark | N-01 benchmark |
|------------|----------------|----------------|
| p50 | Report | Report |
| p99 | Report | Must be ≤ 1 ms |
| p999 | Report | Report |
| max | Report | Report |

A benchmark run is valid for N-01 only if the p99 round-trip time ≤ 1,000 µs at 10,000 matched orders/second sustained load.

---

## 6. Hardware Profile

Benchmark results are only meaningful relative to a specified hardware class. The SC-10 and N-01 criteria are validated against the following **minimum reference hardware class**:

| Component | Minimum specification |
|-----------|-----------------------|
| CPU | Modern x86-64, ≥ 4 physical cores, ≥ 3.0 GHz base clock (e.g. Intel Xeon E-2300 series or equivalent) |
| Memory | 16 GB DDR4-3200, dual channel |
| Storage (Topology B/C Chronicle Queue) | NVMe SSD, ≥ 3 GB/s sequential write |
| OS | Linux kernel ≥ 5.15, `CONFIG_HZ=1000` |
| Network (N-01 end-to-end) | Loopback (`lo`); no external NIC required for the matching-engine-only benchmark |

Results obtained on hardware materially below this specification (e.g. cloud VMs with shared vCPUs, spinning-disk storage) are not valid for SC-10 / N-01 pass/fail determination but may be reported as informational baseline measurements.

### 6.1 Thread Affinity

The matching thread must be pinned to a dedicated physical core using `taskset` (Linux) before the benchmark run:

```bash
taskset -c 2 java [jvm-args] -jar market-benchmark.jar
```

Core 0 and core 1 should be avoided (OS scheduler and interrupt affinity). Without affinity, OS scheduler jitter inflates p999 and max measurements.

### 6.2 CPU Frequency Scaling

CPU frequency scaling (`cpufreq` governor) must be set to `performance` for the duration of the benchmark run:

```bash
cpupower frequency-set -g performance
```

Variable-frequency CPUs (Intel Turbo Boost, AMD Precision Boost) introduce latency variance that is not representative of steady-state production behaviour.

---

## 7. GC Configuration

The following GC configuration must be used for both the benchmark run and the production deployment being validated. A benchmark run under a different GC than production does not validate N-01 for that deployment.

**Required (Topology B/C production and benchmark):**

```
-XX:+UseZGC -XX:+ZGenerational
-Xms4g -Xmx4g
-XX:+AlwaysPreTouch
-XX:+DisableExplicitGC
```

**Topology A (development/test; N-03 does not apply):**

```
-XX:+UseZGC -XX:+ZGenerational
-Xms2g -Xmx2g
-XX:+AlwaysPreTouch
```

`-XX:+AlwaysPreTouch` is required to ensure heap pages are faulted in at JVM startup rather than on first access during the benchmark run, which would produce misleading latency spikes.

### 7.1 Chronicle Queue Storage Isolation (Topology B/C)

When benchmarking Topology B/C (including Chronicle Queue write latency on the sequencer path), the Chronicle Queue store directory must be located on a `tmpfs` or RAM disk:

```bash
mount -t tmpfs -o size=1g tmpfs /mnt/cq-bench
```

This isolates the matching-engine latency contribution from storage I/O variance. If the intent is to measure end-to-end latency including Chronicle Queue NVMe write latency, the benchmark report must state this explicitly and use the NVMe specification from §6.

---

## 8. Scope of Measurement

Each benchmark run must clearly state which components are on the measured path:

| Benchmark scope | Components included |
|----------------|---------------------|
| **Matching engine only** (SC-10 primary) | `MpscArrayQueue` enqueue/dequeue + `InstrumentProcessor` + `ClobMatchingEngine.submit()` + `SpscArrayQueue` enqueue |
| **End-to-end Topology A** (N-01 primary) | Full session thread → matching thread → session thread round trip via `InProcessTransport`; excludes FIX TCP socket I/O |
| **End-to-end Topology B** | As above plus Chronicle Queue append (sequencer) and Chronicle Queue tail-read (matching); includes IPC transport hop |

SC-10 is validated by the **matching engine only** scope. N-01 is validated by the **end-to-end Topology A** scope (loopback, no external NIC).

---

## 9. Pass/Fail Traceability

| Criterion | Benchmark scope | Pass condition |
|-----------|----------------|----------------|
| SC-10 | Matching engine only | Fill-producing `submit()` calls ≥ 10,000/second sustained over 10 JMH measurement iterations |
| N-01 | End-to-end Topology A | p99 round-trip ≤ 1,000 µs at 10,000 matched orders/second fixed-rate load |

Each benchmark report must include:

1. Hardware profile (CPU model, memory, storage, OS)
2. GC configuration flags
3. JMH annotation values (iterations, time, fork count)
4. Order-type mix used
5. Fill-producing rate measured (SC-10)
6. Latency percentile table: p50 / p99 / p999 / max (N-01)
7. Explicit PASS or FAIL against each criterion with the measured value

---

## 10. Re-Run Policy

The benchmark must be re-run and the results recorded whenever any of the following occur:

| Trigger | Rationale |
|---------|-----------|
| Any change to `ClobMatchingEngine`, `SortedLongKeyMap`, `OrderManager`, or `StopList` | Core matching-thread hot path changed |
| Any change to `InstrumentProcessor` main loop | Queue drain strategy or stop trigger mode changed |
| Any dependency upgrade affecting `market-matching` or `market-api` | JVM, Agrona, JCTools, Chronicle upgrades can change JIT behaviour |
| Change to GC algorithm or heap size in production config | Benchmark GC must match production |
| Hardware change to the reference benchmark host | Results are host-relative |
| Any change to `stop-trigger-mode`, `stop-trigger-batch-size`, or `stop-trigger-fan-out-limit` | Stop cascade behaviour affects matching-thread burst latency |

A one-time baseline measurement is not sufficient for a system under active development. Benchmark results must be stored in version control alongside the commit that triggered the re-run to enable regression detection.
