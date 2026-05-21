# {Project Name} — Observability

> What the system must make observable, why, and the constraints on how it does so.

---

## 1. Observability Goals

<!-- Why does this system need observability? What questions must operators and developers be able to answer? -->

| ID | Goal | Priority | Example Question |
|----|------|----------|-----------------|
| O-1 | {e.g., Latency diagnosis} | Must | {e.g., "Where is time spent in the order-to-fill path?"} |
| O-2 | {e.g., Capacity planning} | Should | {e.g., "How close are we to throughput limits?"} |
| O-3 | {e.g., Incident detection} | Must | {e.g., "Is the system degraded right now?"} |

## 2. Observability Categories

### Metrics

| Requirement | Description |
|-------------|-------------|
| **What to measure** | {e.g., Latency, throughput, error rate, queue depth, resource utilization} |
| **Resolution** | {e.g., Per-second counters, sub-millisecond histograms} |
| **Retention** | {e.g., High-resolution for 24h, downsampled for 90d} |
| **Aggregation** | {e.g., Per-instrument, per-session, system-wide} |

### Logging

| Requirement | Description |
|-------------|-------------|
| **What to log** | {e.g., Session events, order lifecycle, errors, admin actions} |
| **Structured vs. unstructured** | {e.g., Structured JSON for machine parsing} |
| **Correlation** | {e.g., Trace ID, order ID, session ID threaded through log entries} |
| **Retention** | {e.g., 30 days hot, 1 year archive} |

### Tracing

<!-- Distributed tracing requirements, if applicable. -->

| Requirement | Description |
|-------------|-------------|
| **Scope** | {e.g., End-to-end from FIX ingress to market data egress} |
| **Granularity** | {e.g., Span per component, span per processing stage} |
| **Sampling** | {e.g., 100% for errors, 1% for normal traffic} |

### Profiling

<!-- Continuous or on-demand profiling requirements, if applicable. -->

| Requirement | Description |
|-------------|-------------|
| **What to profile** | {e.g., CPU hot spots, allocation sites, lock contention} |
| **Mode** | {e.g., Always-on low-overhead, on-demand deep profiling} |
| **Trigger** | {e.g., Automatic when latency exceeds threshold, manual} |

### Health and Liveness

| Requirement | Description |
|-------------|-------------|
| **Health signals** | {e.g., Liveness (process alive), readiness (accepting traffic)} |
| **Dependency checks** | {e.g., Downstream connectivity, disk space, queue backlog} |
| **Consumers** | {e.g., Load balancer, orchestrator, monitoring dashboard} |

## 3. Design Considerations

### Performance Impact

<!-- Observability must not violate system performance requirements. -->

| Constraint | Description |
|------------|-------------|
| **Hot-path budget** | {e.g., Observability overhead must be < 1% of per-message latency} |
| **Allocation policy** | {e.g., No heap allocation for hot-path metrics} |
| **Batching** | {e.g., Log writes batched and flushed off critical path} |

### Failure Independence

<!-- Observability infrastructure failures must not affect the system being observed. -->

- {e.g., Metric export failure must not block order processing}
- {e.g., Log sink unavailability degrades to local buffer, not data loss}

### Sensitive Data

<!-- What must be excluded or redacted from observability outputs. -->

- {e.g., Client credentials never appear in logs or traces}
- {e.g., Order prices may appear in metrics but not in logs below a given level}

## 4. Key Scenarios

<!-- Quality scenarios specific to observability — what must the system make visible under specific conditions? -->

### {Scenario Name}

| Element | Description |
|---------|-------------|
| **Stimulus** | {e.g., Matching latency p99 exceeds 100μs} |
| **Response** | {e.g., Alert fires within 30s, dashboard shows per-instrument breakdown} |
| **Measure** | {e.g., Root cause identifiable within 5 minutes using available telemetry} |

## 5. Non-Requirements

<!-- Observability capabilities explicitly out of scope. -->

- {e.g., Business analytics and reporting — handled by a separate system}
- {e.g., Real-time user-facing dashboards — not a system responsibility}
