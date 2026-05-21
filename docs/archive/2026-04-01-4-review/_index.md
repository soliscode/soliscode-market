# docs/reviews/

Design review outputs produced by the `/design-review` command. Each file is a timestamped finding report from one reviewer agent.

## File Naming

`YYYY-MM-DD-{reviewer}.md` — e.g., `2026-03-04-rfq.md`

| Reviewer keyword | Agent | Domain |
|-----------------|-------|--------|
| `matching` | [matching-algorithm-validator](../agents/system-review/matching-algorithm-validator.md) | CLOB matching algorithm correctness |
| `fix` | [fix-standard-validator](../agents/system-review/fix-standard-validator.md) | FIX protocol and session correctness |
| `rfq` | [rfq-workflow-validator](../agents/system-review/rfq-workflow-validator.md) | RFQ state machine and workflow |
| `consistency` | [consistency-checker](../agents/system-review/consistency-checker.md) | Cross-document consistency |
| `pretrade` | [pretrade-validation-expert](../agents/system-review/pretrade-validation-expert.md) | Pre-trade validation completeness |
| `latency` | [low-latency-reviewer](../agents/system-review/low-latency-reviewer.md) | Low-latency design |
| `architecture` | [architecture-reviewer](../agents/system-review/architecture-reviewer.md) | System architecture |
| `persistence` | [persistence-recovery-validator](../agents/system-review/persistence-recovery-validator.md) | Persistence and recovery correctness |
| `marketdata` | [market-data-validator](../agents/system-review/market-data-validator.md) | Market data pipeline correctness |
| `completeness` | [feature-completeness-reviewer](../agents/system-review/feature-completeness-reviewer.md) | Feature structural completeness and tech-design readiness |
| `synthesize` | [synthesis-reviewer](../agents/system-review/synthesis-reviewer.md) | Cross-review synthesis (auto-runs after `all`; output saved as `YYYY-MM-DD-synthesis.md`) |
