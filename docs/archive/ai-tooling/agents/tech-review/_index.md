# .ai/agents/tech-review/

Tech review agents. These agents audit technology-specific design documents for correctness, consistency with the upstream system design, and implementation feasibility. They verify that tech designs faithfully realize the system architecture without introducing gaps, contradictions, or unnecessary complexity.

Each agent reads the documents listed in its "Documents to Read" section and produces a structured gap/finding report with a status line (APPROVED / APPROVED WITH CONDITIONS / BLOCKED).

## Agents

| File | Domain | Focus |
|------|--------|-------|
| [traceability-reviewer.md](traceability-reviewer.md) | System-to-Tech Coverage | Every system entity, state machine, API message, quality scenario, and building block has a tech counterpart. No gaps, no phantom elements. |
| [module-dependency-reviewer.md](module-dependency-reviewer.md) | Module Structure | Layer isolation laws enforced. Dependency arrows correct. No circular dependencies. Annotation-free modules stay annotation-free. Library placement correct. |
| [concurrency-reviewer.md](concurrency-reviewer.md) | Threading & Allocation | Queue types match producer/consumer cardinality. Allocation-free hot path verified. Buffer ownership documented. Thread lifecycle complete. No data races. |
| [serialization-reviewer.md](serialization-reviewer.md) | Wire Format & Codecs | SBE schema matches API contract field tables. All message types have codecs. Field IDs stable. Codec is allocation-free. TextCodec consistent. |
| [convention-compliance-reviewer.md](convention-compliance-reviewer.md) | Coding Standards | Class names match conventions. Data structures match specifications. Error codes consistent. Config keys match schema. Patterns applied uniformly. |
| [test-coverage-reviewer.md](test-coverage-reviewer.md) | Test Design Adequacy | Every acceptance criterion has a test. Edge cases covered. Success criteria testable. Test infrastructure supports all test types. |
| [wiring-reviewer.md](wiring-reviewer.md) | Assembly & Configuration | All beans provided. Topology-dependent wiring complete. Config keys consistent. Startup and shutdown sequences documented. |
| [deployment-reviewer.md](deployment-reviewer.md) | Deployment & Infrastructure | Process inventory and JAR mapping. Resource sizing (CPU, heap, Chronicle Queue storage). JVM flags per process. Inter-process network topology and port matrix. Container packaging, volume mounts, health/readiness probes. IaC specification for Topology B/C. |
| [observability-reviewer.md](observability-reviewer.md) | Observability Implementation | Micrometer binder registration and collision detection. Prometheus scrape thread-safety and latency at scale. `MetricsReporter` delta/cumulative counter semantics and Gauge supplier correctness. Log4j2 async appender configuration (ring buffer sizing, wait strategy per thread, matching-thread exclusion enforcement). `CountersManager` slot sizing and startup validation. |
| [api-implementation-reviewer.md](api-implementation-reviewer.md) | API Implementation (general-purpose) | HTTP status code correctness; request validation and path parameter resolution; response schema completeness; `SocketAdminTransport` thread safety and lock/timeout behaviour; HA fencing in `AdminCommandHandler`; `AdminCommandRouter` routing correctness; audit log completeness. Primary target: Feature 021 (Admin API). |
| [synthesis-reviewer.md](synthesis-reviewer.md) | Cross-Review Synthesis | Clusters findings from all tech-review agents. Identifies compound risks. Produces prioritized three-tier action list. |

## How to Use

Invoke an agent by passing its file contents as the prompt to the Agent tool with `subagent_type=general-purpose`. The agent will read the specified documents and return a structured report.

Run individual reviewers first, then run the synthesis reviewer with all individual reports as input to get the cross-cutting analysis.

### Recommended execution order

```
Phase 1 (parallel): traceability, module-dependency, serialization, convention-compliance
Phase 2 (parallel): concurrency, test-coverage, wiring, deployment
Phase 3 (sequential): synthesis (reads all Phase 1 + Phase 2 outputs)
```

Phase 2 agents benefit from Phase 1 outputs being available (e.g., the concurrency reviewer can reference traceability gaps), but can run independently. The synthesis reviewer must run last.
