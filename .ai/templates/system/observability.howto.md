# HOWTO: Observability

> Guide for the agent responsible for populating [observability.md](observability.md).

---

## 1. Purpose

Defines what the system must make observable — metrics, logs, traces, profiling, and health signals — from a requirements perspective. This is not about *how* observability is implemented (that's in `tech/cross-cutting/observability.md`), but *what* questions operators must be able to answer and *what constraints* observability must respect.

**Consumers:** The tech observability agent translates these requirements into specific metrics, log levels, and health endpoints. The quality requirements agent may reference observability scenarios. The security agent cross-references to ensure sensitive data is not leaked through observability channels.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Quality requirements | `system/quality-requirements.md` | Performance and availability scenarios that need monitoring |
| Building block view | `system/building-block-view.md` | Components that need to be observable |
| Runtime view | `system/runtime-view.md` | Data flows and scenarios to instrument |
| Goals and constraints | `system/goals-and-constraints.md` | Performance constraints that observability must not violate |
| Security | `system/security.md` | Data classification that constrains what can be logged |
| Human designer | Conversation | Operational requirements, monitoring priorities |

## 3. Process

1. **Define observability goals.** Ask: "What questions must an operator be able to answer?" Each question becomes an observability goal. Prioritize as Must/Should/Could.
2. **Break down by category.** For each goal, determine which observability category addresses it — metrics, logging, tracing, profiling, or health checks.
3. **Specify per-category requirements.** For each category, define what to capture, at what resolution, for how long, and at what aggregation level.
4. **Address design considerations.** Define the performance impact budget, failure independence rules, and sensitive data exclusions.
5. **Write key scenarios.** Create observability-specific quality scenarios: "When X goes wrong, the system must make Y visible within Z time."

**When to involve the human designer:** Observability goals are operational requirements that often require input from whoever will operate the system. Ask the human about monitoring priorities. For retention and resolution, present options with recommendations.

**How to present decisions:** "For metric resolution, the options are: (1) per-second counters — low overhead, sufficient for most capacity planning; (2) per-event recording with histogram aggregation — more detail, slightly higher overhead; (3) continuous profiling — highest detail, meaningful CPU overhead. Most trading systems use per-event histograms for latency and per-second counters for throughput. I recommend per-event histograms for latency metrics (they capture percentiles accurately) and rate counters for throughput. Does this match your monitoring needs?"

## 4. Section-by-Section Guidance

### Section 1: Observability Goals

- **What it captures:** The questions operators need answered, prioritized.
- **How to populate:** Start from quality requirements — each performance or availability scenario implies monitoring needs. Add operational questions the human identifies. Each goal gets an ID (O-1, O-2, ...), a priority, and an example question.
- **Completeness check:** Every quality requirement with a performance or availability measure has a corresponding observability goal.

### Section 2: Observability Categories

- **What it captures:** Requirements for metrics, logging, tracing, profiling, and health checks.
- **How to populate per category:**
  - **Metrics:** What to measure (derive from quality scenarios), resolution, retention, aggregation dimensions. When resolution is unclear: "Most systems retain high-resolution metrics (per-second) for 24-48 hours and downsample to per-minute for longer retention. I recommend 24h high-resolution with 90-day downsampled retention."
  - **Logging:** What to log, structured vs. unstructured, correlation strategy, retention. Recommend structured logging by default: "Structured logging (JSON or key-value) enables machine parsing and correlation. I recommend structured logging for all production log output."
  - **Tracing:** Scope, granularity, sampling. If the system is single-process, tracing may be unnecessary: "Distributed tracing adds value in multi-process deployments. For a single-process system, metrics and logs are usually sufficient. I recommend deferring tracing unless you plan multi-process deployment soon."
  - **Profiling:** What to profile, when, and at what overhead. Present options: "Continuous profiling (always-on at ~1% CPU overhead) vs. on-demand profiling (zero overhead when off, high overhead when active). Most performance-sensitive systems use continuous profiling at low overhead. I recommend continuous profiling with an always-on low-overhead mode."
  - **Health and liveness:** What health signals to expose and to whom. Standard practice: "Most systems expose at least two health endpoints — liveness (process is alive) and readiness (accepting traffic). I recommend both."
- **Completeness check:** At minimum, metrics and logging are addressed. Each category that applies has requirements for what, when, and how long.

### Section 3: Design Considerations

- **What it captures:** Constraints on observability implementation.
- **How to populate:**
  - **Performance impact:** Derive from quality requirements. If the system has a strict latency budget, observability on the hot path must not exceed a fraction of that budget. Present the trade-off: "If the latency budget is 10μs, observability overhead should be under 1μs (10%). This means no heap allocation for hot-path metrics. I recommend pre-allocated counters and histograms on the hot path."
  - **Failure independence:** State that observability failures must not affect the system being observed. This is a standard best practice.
  - **Sensitive data:** Cross-reference with the security document's data classification. List what must never appear in logs, metrics, or traces.
- **Completeness check:** Performance impact, failure independence, and sensitive data are all addressed.

### Section 4: Key Scenarios

- **What it captures:** Observability-specific quality scenarios.
- **How to populate:** Write 2-3 scenarios in Stimulus-Response-Measure format. Derive from the most critical observability goals. Example: "When latency exceeds the p99 threshold, an alert fires within 30 seconds, and the root cause is identifiable from available telemetry within 5 minutes."
- **Completeness check:** Each scenario has all three elements. At least one scenario covers degraded performance detection.

### Section 5: Non-Requirements

- **What it captures:** Observability capabilities explicitly out of scope.
- **How to populate:** Ask the human what the system should NOT provide — business analytics, user-facing dashboards, real-time reporting, etc. State these explicitly to prevent scope creep.
- **Completeness check:** At least one non-requirement is stated.

## 5. Quality Criteria

- [ ] Every quality requirement with a measurable target has a corresponding observability goal
- [ ] Metrics, logging, and health checks are all addressed
- [ ] Performance impact budget is stated and derived from quality requirements
- [ ] Sensitive data exclusions are cross-referenced with the security document
- [ ] At least 2-3 observability quality scenarios are defined
- [ ] Requirements stay at the "what" level — no implementation details (no library names, endpoint paths, or configuration)

## 6. Common Pitfalls

- **Jumping to implementation:** Saying "use Prometheus" or "expose /metrics endpoint" is implementation. Say "expose metrics for pull-based collection" and let the tech agent choose the tool.
- **Forgetting the performance budget:** Observability that violates the system's quality requirements is counterproductive. Always state the overhead budget.
- **Over-observing:** Logging every field of every message creates noise. Focus on what's needed to answer the observability goal questions.
- **Under-specifying retention:** "Keep logs" is not a requirement. "30 days hot, 1 year cold archive" is.
- **Leaking sensitive data:** Client credentials in logs, order details in metrics tags — these are common mistakes. Cross-reference the security document.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Tech observability agent | Requirements to implement as specific metrics, logs, health checks | All sections |
| Tech concurrency agent | Hot-path observability constraints | Section 3 (Performance Impact) |
| Security agent | What observability outputs may contain sensitive data | Section 3 (Sensitive Data) |
| Traceability agent | Observability goals to verify tech coverage | Section 1 |
| Synthesis agent | Cross-check against quality requirements | Sections 1, 4 |
