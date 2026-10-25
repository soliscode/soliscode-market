# HOWTO: Risks and Technical Debt

> Guide for the agent responsible for populating [risks.md](risks.md).

---

## 1. Purpose

Tracks architectural risks, acknowledged technical debt, and unresolved design questions. This is a living document — risks are added as they are identified and updated as they are mitigated or accepted.

**Consumers:** The synthesis agent checks that identified risks have corresponding mitigations in the design. The planning agents use the risk register to prioritize work. Human reviewers use it as a project health dashboard.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| All system design documents | `system/*.md` | Source of identified risks and gaps |
| Solution strategy | `system/solution-strategy.md` | Trade-offs that imply risks |
| Quality requirements | `system/quality-requirements.md` | Quality targets that may be at risk |
| Synthesis findings | `system/synthesis.md` | Consistency gaps that represent risks |
| Human designer | Conversation | Risk assessment, priority decisions, debt acceptance |

## 3. Process

1. **Scan for risks.** Read all system design documents and identify: trade-offs that could go wrong, assumptions that might be invalidated, quality targets that are aggressive, and dependencies on external systems that could change.
2. **Assess each risk.** For each, estimate likelihood (Low/Med/High) and impact (Low/Med/High). Define a mitigation strategy.
3. **Catalog technical debt.** As design shortcuts are taken (deferred features, simplified approaches), record them with the rationale, ongoing cost, and remediation plan.
4. **Collect open questions.** Gather unresolved design questions from other documents and track them here with context.
5. **Present to the human.** Show the complete register and ask: are the assessments accurate? Are any risks missing? Is any technical debt unacceptable?

**When to involve the human designer:** Risk assessment is inherently subjective — likelihood and impact estimates need human validation. Present your assessment with reasoning and let the human adjust. For technical debt, always get explicit acknowledgment: "This shortcut means X. The ongoing cost is Y. Is that acceptable?"

**How to present decisions:** "The solution strategy chose asynchronous logging to avoid hot-path overhead, but this means the last N log entries could be lost on crash. In comparable systems, this is typically accepted because crash recovery replays the command log, making log entries redundant for data recovery. The risk is that crash diagnostics may lose the final entries. I'd rate this as Low likelihood / Low impact. Do you agree, or does your environment require synchronous logging?"

## 4. Section-by-Section Guidance

### Section 1: Risk Register

- **What it captures:** Identified risks with assessment and mitigation.
- **How to populate:** Each row: risk ID, description of what could go wrong, likelihood, impact, mitigation strategy, owner (human or team), and status. Derive risks from:
  - Trade-offs in the solution strategy (what was sacrificed?)
  - Aggressive quality targets (can the system actually hit p99 < 10μs?)
  - External dependencies (what if the external system changes its API?)
  - Assumptions in goals-and-constraints (what if traffic is 10x expected?)
- **Completeness check:** Every trade-off in the solution strategy has a corresponding risk entry. Every assumption in goals-and-constraints is assessed.

### Section 2: Technical Debt

- **What it captures:** Acknowledged shortcuts and their costs.
- **How to populate:** Record each shortcut with: what was done, when/why, ongoing impact, remediation plan, and priority. Common sources: deferred features, simplified algorithms, missing tests, known code quality issues.
- **Completeness check:** Every "out of scope" item that will eventually need to be in scope has a debt entry. Every known simplification is recorded.

### Section 3: Open Questions

- **What it captures:** Unresolved design questions with context.
- **How to populate:** Collect from other documents' "Open Questions" sections. For each, record the question, why it matters, and its resolution status (pending or resolved with link).
- **Completeness check:** No design document has an open question that isn't tracked here.

## 5. Quality Criteria

- [ ] Every trade-off from the solution strategy has a corresponding risk entry
- [ ] Every assumption from goals-and-constraints is assessed as a potential risk
- [ ] Likelihood and impact are assessed for every risk
- [ ] Every risk has a mitigation strategy (even if the mitigation is "accept")
- [ ] Technical debt entries include ongoing cost, not just what was deferred
- [ ] Open questions are collected from all design documents

## 6. Common Pitfalls

- **Risk theater:** Listing risks without actionable mitigations ("risk: system might fail; mitigation: try not to fail") is useless. Each mitigation should be specific and verifiable.
- **Missing the accepted risks:** Some risks are intentionally accepted. Record them with the rationale so future readers understand the decision.
- **Not updating:** This document becomes stale quickly. Update it whenever a design document changes, a risk materializes, or a debt is repaid.
- **Confusing risks with issues:** A risk is something that *might* happen. An issue is something that *has* happened. Issues belong in a bug tracker, not here.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Synthesis agent | Risks to cross-check against mitigations in design documents | Section 1 |
| Planning agents | Risk priorities to influence implementation order | Sections 1, 2 |
| Human reviewer | Project health overview | All sections |
| Change management | Baseline risks to monitor after implementation | Section 1 |
