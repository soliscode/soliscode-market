# HOWTO: Observability

> Guide for the agent responsible for populating [observability.md](observability.md).

---

## 1. Purpose

Maps system-level observability requirements to concrete metrics, logging conventions, tracing strategy, and health checks. Defines what is measured, how it's collected, and where it's exported — with special attention to allocation-free instrumentation on the hot path.

**Consumers:** Module design agents use metric and logging conventions in their designs. The assembly-and-config agent wires observability backends. Operators use health checks for deployment validation. The traceability agent verifies that quality requirements for observability are addressed.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| System observability | `system/observability.md` | Observability requirements to realize |
| Quality requirements | `system/quality-requirements.md` | Latency/throughput metrics and allocation constraints |
| Tech stack | `tech/reference/tech-stack.md` | Metrics library, logging framework |
| Concurrency | `tech/cross-cutting/concurrency.md` | Threading model affects metric collection |
| Module designs | `tech/modules/*/module-design.md` | Module-specific metrics to instrument |
| Human designer | Conversation | Metric naming, export backend preferences |

## 3. Process

1. **Categorize metrics.** Group metrics by type: latency (timers), throughput (counters), resource health (gauges). Derive from quality requirements and module designs.
2. **Design hot-path metrics.** For metrics collected on the critical path, ensure zero allocation. Propose allocation-free collection mechanisms.
3. **Configure export.** Define how metrics are exported to monitoring backends.
4. **Define logging conventions.** Level usage, hot-path safety, structured logging fields.
5. **Design health checks.** Liveness and readiness checks for deployment orchestration.

**When to involve the human designer:** Metric naming and export backend are often organizational standards. Propose based on the tech stack and confirm.

**How to present decisions:** "For the metrics export backend, the options are: (1) Prometheus pull model — the application exposes a `/metrics` endpoint, Prometheus scrapes it. Standard for Kubernetes deployments, most common in the Java ecosystem. (2) Push to InfluxDB/Graphite — the application pushes metrics on a schedule. Common in legacy environments. (3) OpenTelemetry collector — vendor-neutral, supports multiple backends. I recommend Prometheus via Micrometer (already in the tech stack) with a `/metrics` endpoint. This is the most common setup for Spring Boot applications. Does your infrastructure use a different monitoring backend?"

## 4. Section-by-Section Guidance

### Section 1: Metrics

- **What it captures:** Metric categories, hot-path metrics, and export configuration.
- **How to populate:**
  - **Categories:** Derive from quality requirements. Standard categories for a matching engine: latency (order-to-fill p50/p99/p999), throughput (orders/sec, fills/sec), queue health (depth, backpressure events), error rates (rejections/sec by category). Present these as baseline: "These are the standard metric categories for a matching engine. Most exchanges monitor these plus exchange-specific metrics. I recommend this set as the baseline."
  - **Hot-path metrics:** For each metric collected on the critical path, specify the collection mechanism and confirm it's allocation-free. Common approach: "Use Micrometer's `Timer.record(long, TimeUnit)` with pre-resolved Timer instances — this avoids tag allocation on every call. Timer instances are resolved at startup and stored as fields."
  - **Export:** Specify the backend and configuration. For Prometheus: "Metrics exported via `/actuator/prometheus` endpoint. Scrape interval: 15s (standard). No additional configuration needed with Spring Boot Actuator."
- **Completeness check:** Every quality requirement with a measurable target has a metric. Hot-path metrics are verified allocation-free.

### Section 2: Logging

- **What it captures:** Log level conventions and hot-path safety.
- **How to populate:** Define when each level is used and whether it's safe on the hot path. Standard approach: "ERROR — unexpected failures, always safe. WARN — degraded operation, always safe. INFO — lifecycle events (startup, shutdown, connection), not on hot path. DEBUG — detailed operational data, never on hot path." When the logging framework offers structured logging, recommend it: "I recommend structured logging (key-value pairs) for machine-parseable logs. SLF4J with Logback supports structured appenders. This is standard for production systems that feed logs to aggregation tools."
- **Completeness check:** Every log level has usage guidance and hot-path safety documented. A formatter/appender is specified.

### Section 3: Tracing

- **What it captures:** Distributed tracing strategy.
- **How to populate:** If the system is distributed, define trace propagation and span creation. If single-process, a simple statement suffices: "This system runs as a single process. Distributed tracing is not needed. Correlation IDs (e.g., sequence numbers) serve the same purpose for request tracking." When tracing is needed, recommend: "OpenTelemetry is the industry standard for distributed tracing. I recommend the OpenTelemetry Java agent for automatic instrumentation, with manual spans for critical operations."
- **Completeness check:** The tracing strategy matches the deployment topology. If tracing is used, span creation and propagation are specified.

### Section 4: Health Checks

- **What it captures:** Liveness and readiness checks with failure behavior.
- **How to populate:** Standard health checks: liveness (is the process alive?) and readiness (is the system ready to accept traffic?). For each, specify the endpoint and what constitutes failure. Common approach: "Liveness: `/health/live` — returns 200 if the JVM is running. If this fails, the orchestrator restarts the process. Readiness: `/health/ready` — returns 200 if all matching threads are running and the FIX acceptor is listening. If this fails, the load balancer stops routing traffic." Present as standard: "These are the standard Kubernetes health check patterns. Spring Boot Actuator provides both out of the box."
- **Completeness check:** Liveness and readiness checks are defined. Failure behavior is specified. Checks are implementable with the tech stack.

## 5. Quality Criteria

- [ ] Every quality requirement with a measurable target has a corresponding metric
- [ ] Hot-path metrics are allocation-free with mechanisms specified
- [ ] Logging levels have clear usage guidance and hot-path safety annotations
- [ ] Health checks cover liveness and readiness with failure behaviors
- [ ] Export backend is specified and compatible with the tech stack
- [ ] Metric names follow a consistent naming convention

## 6. Common Pitfalls

- **Allocating on the hot path for metrics:** Creating new tag sets or Timer instances per operation allocates. Resolve metric instances at startup and reuse them.
- **Logging on the hot path:** Even DEBUG-level logging with string formatting allocates. Ensure hot-path code never logs at levels that might be enabled in production.
- **Too many metrics:** Hundreds of metrics overwhelm dashboards and increase scrape latency. Focus on the metrics that directly relate to quality requirements and operational health.
- **Missing readiness checks:** A liveness check alone is insufficient. Without readiness, traffic may be routed before the system is fully initialized.
- **Metric naming inconsistency:** Mix of `camelCase` and `snake_case` in metric names confuses consumers. Pick one convention (Prometheus recommends `snake_case`) and enforce it.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Module design agents | Metric conventions for instrumenting their modules | Section 1 |
| Assembly-and-config agent | Observability backend wiring | Sections 1 (Export), 4 |
| Test infrastructure agent | Test assertions for metric collection | Section 1 |
| Operators | Health check endpoints and dashboards | Sections 1, 4 |
| Traceability agent | Observability quality requirement coverage | All sections |
