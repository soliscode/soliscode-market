# .ai/agents/system-review/

Review agent definitions. Each file is a prompt for a specialized review agent that can be invoked via the Claude Code Agent tool to audit a specific domain of the design. Agents read the documents listed in their "Documents to Read" section and produce a structured gap/finding report.

## How to Use

Invoke an agent by passing its file contents as the prompt to the Agent tool with `subagent_type=general-purpose`. The agent will read the specified documents and return a structured report.

## Execution Order

**Step 0 — prerequisite gate (run alone first):**

| File | Domain | Focus |
|------|--------|-------|
| [feature-completeness-reviewer.md](feature-completeness-reviewer.md) | Feature Completeness | Structural completeness of every feature folder; requirements quality (testable ACs, numbered rules, edge cases); design coverage of all rules; inter-feature dependency map; readiness gate for `/tech-design` |

Fix every blocking issue and condition this reviewer raises before running any domain reviewer. Domain reviewers assume structural completeness; running them against incomplete features produces noise findings.

**Step 1 — domain reviewers (run after gate passes):**

| File | Domain | Focus |
|------|--------|-------|
| [matching-algorithm-validator.md](matching-algorithm-validator.md) | CLOB Matching Engine | Price-time priority correctness; SMP × IOC/FOK interaction matrix; cancel/replace priority edge cases; stop trigger ordering; allocation-free path |
| [fix-standard-validator.md](fix-standard-validator.md) | FIX Protocol + Session | Protocol correctness (MsgType, tags, enumerations, version segregation) and session correctness (lifecycle, sequencing, orderId encoding, CoD, ExecutionReport flows) |
| [rfq-workflow-validator.md](rfq-workflow-validator.md) | RFQ Engine | State machine completeness; window strategy edge cases; quote type and PASS handling; DONE_AWAY / COVER / counter-quote flows; threading race conditions |
| [consistency-checker.md](consistency-checker.md) | Cross-Document | AC counts vs _index.md; rule ID cross-references; component name consistency; config key consistency; module names; state name consistency |
| [pretrade-validation-expert.md](pretrade-validation-expert.md) | Pre-Trade Validation | MiFID II / Reg SHO / wash-trade completeness; tick-size and lot-size gaps; notional cap with market orders; cancel/replace re-validation coverage gaps |
| [low-latency-reviewer.md](low-latency-reviewer.md) | Low-Latency Design | Hot-path allocation; queue backpressure and sizing; unbounded matching-thread work (stop cascades, depth traversal); JIT devirtualisation risks; Chronicle Queue write latency; timer precision; off-heap/on-heap boundary |
| [architecture-reviewer.md](architecture-reviewer.md) | System Architecture | Layer isolation law enforcement; module dependency direction; topology completeness; threading model lifecycle; data flow coverage; NFR and success criteria traceability; API contract completeness; config schema gaps; operational readiness |
| [persistence-recovery-validator.md](persistence-recovery-validator.md) | Persistence & Recovery | Command log and event log integrity; snapshot-and-replay correctness; watermark management; log trimming safety; sequence number store; session layer recovery (P-08); warm standby replication; topology-specific behaviour |
| [market-data-validator.md](market-data-validator.md) | Market Data Pipeline | BookChanged triggers; DepthCache correctness; serialize-once buffer protocol; I/O fan-out and coalescing; subscription lifecycle; relay tree; time-series sink; MDA HA failover (MDA-01..MDA-16) |
| [observability-reviewer.md](observability-reviewer.md) | Observability Design | Metric naming conventions; tag cardinality safety; metric catalogue completeness (persistence, stop triggers, auctions, RFQ); structured log event catalogue; rejection code catalogue; alert rule adequacy |
| [api-design-reviewer.md](api-design-reviewer.md) | API Design (general-purpose) | Command/endpoint set completeness; idempotency specification; error taxonomy coverage; concurrency semantics; cross-interface consistency (FIX vs REST); state machine alignment; rate limiting; audit trail. Primary target: Feature 021 (Admin API). |

**Step 2 — synthesis (run after all domain reviewers complete):**

| File | Domain | Focus |
|------|--------|-------|
| [synthesis-reviewer.md](synthesis-reviewer.md) | Cross-Review Synthesis | Clusters overlapping findings across all domain reviewers; identifies compound risks; produces a prioritised three-tier action list; run automatically after `/design-review all` or standalone via `/design-review synthesize` |
