# HOWTO: Tech Stack

> Guide for the agent responsible for populating [tech-stack.md](tech-stack.md).

---

## 1. Purpose

Records the chosen technologies — language, build tool, frameworks, libraries — with rationale for each choice. This is the definitive reference for what technologies the project uses and why.

**Consumers:** All tech design agents use this to determine available libraries and frameworks. The coding conventions agent derives language-specific patterns from the language choice. The build-and-ci agent derives build commands from the build tool choice. The dependency management agent inventories the specific versions.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Goals and constraints | `system/goals-and-constraints.md` | Constraints that limit technology options (e.g., "must run on JVM") |
| Quality requirements | `system/quality-requirements.md` | NFRs that drive technology selection (e.g., "allocation-free hot path" narrows serialization options) |
| Solution strategy | `system/solution-strategy.md` | High-level approach that constrains the tech stack |
| Technology decisions | `tech/reference/tech-decisions.md` | Detailed decision records for each technology choice |
| Human designer | Conversation | Final technology selections |

## 3. Process

1. **Read quality requirements and constraints.** Extract NFRs that constrain technology choices — latency targets, allocation constraints, durability requirements, deployment environment.
2. **Identify technology categories.** Standard categories: language, build tool, application framework, serialization, persistence, messaging/queuing, testing, metrics/monitoring, logging.
3. **For each category, propose options.** Present 2-4 viable alternatives with pros and cons, citing what comparable systems use. Make a specific recommendation.
4. **Record the human's choices.** Populate the stack overview table with the selected technology, version, and rationale.
5. **Document selection criteria.** Capture the criteria that drove decisions — these help future maintainers understand why alternatives were rejected.
6. **Record rejected alternatives.** For each category, list what was considered but not chosen, and why.

**When to involve the human designer:** Every technology choice should be confirmed by the human. However, never present a blank question. For each category, research the options, cite comparable systems, and recommend. The human should be choosing from well-analyzed alternatives.

**How to present decisions:** "For the serialization library, the options are: (1) SBE (Simple Binary Encoding) — zero-allocation flyweight access, used by LMAX and most FIX-based exchanges, excellent for fixed-size messages but limited for variable-length data; (2) Protobuf — widely adopted, good tooling, but allocates on decode; (3) FlatBuffers — zero-copy like SBE but more complex schema evolution. Given the allocation-free hot path requirement from Q-3, I recommend SBE. It's the industry standard for low-latency financial messaging. Does this match your preference?"

## 4. Section-by-Section Guidance

### Section 1: Stack Overview

- **What it captures:** One row per technology category with the chosen technology, version, and rationale.
- **How to populate:** Fill in each category from the technology decisions document. The rationale column should be concise (one sentence) and reference the driving requirement or constraint. When a technology serves multiple purposes, list it once under its primary category and note secondary uses: "Spring Boot — primary framework for DI and configuration. Also provides health checks and metrics export."
- **Completeness check:** Every technology category relevant to the project has an entry. Every entry has a version pinned. Every rationale references a specific requirement or constraint.

### Section 2: Selection Criteria

- **What it captures:** The weighted criteria used to evaluate technologies.
- **How to populate:** Derive from quality requirements and constraints. Use "Must" for non-negotiable criteria (e.g., "allocation-free hot path support") and "Should" for preferences (e.g., "active community"). For each criterion, note how it influenced the choices. When criteria conflict, document the trade-off: "Community support (Should) was sacrificed for allocation-free operation (Must) in the serialization choice — SBE has a smaller community than Protobuf but meets the zero-allocation requirement."
- **Completeness check:** Every quality requirement that influenced a technology choice appears as a criterion. Must/Should weighting is applied consistently.

### Section 3: Rejected Alternatives

- **What it captures:** Technologies that were considered but not chosen, with rejection reasons.
- **How to populate:** For each category, list the alternatives from the technology decisions document. The rejection reason should be specific and reference a criterion: "Protobuf rejected because it allocates on decode, violating the allocation-free hot path criterion (Must)." Do not include obviously unsuitable alternatives — only list technologies that were genuinely considered.
- **Completeness check:** Every category has at least one rejected alternative. Rejection reasons reference specific criteria.

## 5. Quality Criteria

- [ ] Every technology category relevant to the project has an entry
- [ ] Every entry specifies an exact version (not "latest" or a range)
- [ ] Every rationale references a specific requirement or constraint
- [ ] Selection criteria cover all quality requirements that influenced choices
- [ ] Rejected alternatives are genuinely viable options, not straw men
- [ ] Rejection reasons are specific and reference criteria
- [ ] No technology is listed without a clear purpose

## 6. Common Pitfalls

- **Missing version pins:** "Java" without a version is ambiguous. Pin to a specific version (e.g., "Java 25") so the build is reproducible.
- **Vague rationale:** "It's popular" is not a rationale. "Widely adopted with extensive documentation, reducing onboarding time (criterion: developer productivity)" is.
- **Straw-man rejected alternatives:** Listing Python as a rejected alternative for a low-latency matching engine is not useful. Only list alternatives that were genuinely considered.
- **Forgetting test and observability tools:** The stack isn't just production code. Test frameworks, assertion libraries, benchmarking tools, and monitoring libraries are part of the tech stack.
- **Over-specifying:** If a technology is only used in one module, it might belong in that module's design rather than the global tech stack. Reserve this document for project-wide technology choices.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Coding conventions agent | Language and framework to derive conventions from | Section 1 |
| Build-and-ci agent | Build tool and framework for build commands | Section 1 |
| Dependency management agent | All technologies to inventory with versions | Sections 1, 3 |
| Module design agents | Available libraries for implementation | Section 1 |
| Cross-cutting concern agents | Libraries for serialization, persistence, metrics, etc. | Section 1 |
