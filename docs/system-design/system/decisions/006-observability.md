# Decision 006 — Observability

## Decision

Hot-path metrics use off-heap counter slots (zero heap allocation, no synchronisation on the matching thread). A dedicated background thread bridges counters into a metrics registry at a configurable interval. Two export backends (Prometheus pull, StatsD push) are independently configurable.

## Consequences

- Business threads write only to pre-allocated off-heap counter slots; there are no heap allocations and no cross-thread synchronisation on the hot path.
- The background metrics reporter thread runs at a configurable interval (default 10 s), reads all counter slots via volatile-safe reads, computes derived values (rates, sliding-window statistics), and updates the metrics registry.
- JVM/GC metrics are bound directly to the registry by the framework and do not involve the off-heap counter mechanism.
- Latency is measured as a sampled sliding window (min/max/mean). Only every Nth command is timed (configurable). Two clock calls are made only on sampled commands, adding zero overhead to non-sampled commands.
- When metrics are disabled in config, no off-heap counter slots are allocated, the reporter thread is not started, and the overhead is exactly zero.
- All metrics are tagged with a dimension identifier (instrument, thread, session) for per-dimension filtering in Prometheus and StatsD.

## Rationale

Any per-command heap allocation or synchronisation on the matching thread would create GC pressure and lock contention, directly violating the latency and GC requirements (N-01, N-03). Off-heap counters are the standard technique used by matching-engine libraries for hot-path instrumentation. A single background reporter amortises the cost of registry updates across all counters. A Micrometer facade decouples instrumentation call sites from export backends; swapping or adding a backend requires only a config change.

## Implementation

- Off-heap counters: Agrona `CountersManager`; already a transitive dependency via the binary codec
- Metrics registry: Micrometer `CompositeMeterRegistry`; auto-configured by Spring Boot Actuator
- Export backends: each backend (Prometheus, StatsD) is an independent Maven module (`market-metrics-prometheus`, `market-metrics-statsd`) loaded via Spring Boot auto-configuration; only the module(s) on the classpath are instantiated; new backends are added as new modules without modifying `market-app`
- Latency measurement: `System.nanoTime()` on sampled commands; sliding ring buffer of sample values
- See [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) for Agrona counter patterns and Micrometer registry setup.
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for class names (`MetricsReporter`, `MetricsConfiguration`, `PrometheusMetricsAutoConfiguration`, `StatsdMetricsAutoConfiguration`).
- See [../../../tech-design/reference/build-and-test.md](../../../tech-design/reference/build-and-test.md) §2 (Module Graph) for module structure.
