# {Project Name} — Observability

> Metrics, logging, tracing, and health checks.

---

## 1. Metrics

### Metric Categories

| Category | Examples | Collection Method |
|----------|---------|------------------|
| {e.g., Latency} | {e.g., Order-to-fill p50/p99} | {e.g., Timer} |
| {e.g., Throughput} | {e.g., Orders/sec, fills/sec} | {e.g., Counter} |
| {e.g., Queue health} | {e.g., Queue depth, backpressure} | {e.g., Gauge} |

### Hot-Path Metrics

<!-- Metrics collected on the critical path must not allocate. -->

| Metric | Collection | Allocation-Free? |
|--------|-----------|-----------------|
| {metric} | {mechanism} | Yes/No |

### Export

| Backend | Protocol | Configuration |
|---------|----------|--------------|
| {e.g., Prometheus} | {e.g., Pull /metrics} | {config key} |

## 2. Logging

| Level | Usage | Hot-Path Safe? |
|-------|-------|---------------|
| ERROR | {When to use} | {Yes/No} |
| WARN | {When to use} | {Yes/No} |
| INFO | {When to use} | {Yes/No} |
| DEBUG | {When to use} | No |

## 3. Tracing

<!-- Distributed tracing strategy, if applicable. -->

{Approach to trace propagation, span creation, and sampling.}

## 4. Health Checks

| Check | Endpoint / Mechanism | Failure Behavior |
|-------|---------------------|-----------------|
| {e.g., Liveness} | {e.g., /health/live} | {What happens on failure} |
| {e.g., Readiness} | {e.g., /health/ready} | {What happens on failure} |
