# Agent: Feature Completeness Reviewer

## Purpose

**Prerequisite gate — run this reviewer first, before any domain reviewer.**

Domain reviewers (matching-algorithm-validator, fix-standard-validator, rfq-workflow-validator, consistency-checker, pretrade-validation-expert, low-latency-reviewer, architecture-reviewer, persistence-recovery-validator, market-data-validator, observability-reviewer, api-design-reviewer) assume that the features they audit are structurally complete. Running them against incomplete features wastes review cycles: every missing AC, undocumented edge case, or absent config default becomes a domain-reviewer finding that would not exist if the feature were complete first.

The correct workflow is:
1. Run `feature-completeness-reviewer` alone.
2. Fix every structural gap it finds before proceeding.
3. Only then run domain reviewers.

This reviewer audits every feature folder for structural completeness and internal quality before the tech-design phase begins. It verifies that each feature has all required documentation files, that requirements are fully specified with testable acceptance criteria, that design documents address all rules, that edge cases are documented, and that inter-feature dependencies are explicit. A feature that does not reach **APPROVED** or **APPROVED WITH CONDITIONS** should not proceed to implementation design or domain review.

## Documents to Read

Read all of the following:

**Feature index:**
- `docs/system-design/features/_index.md` — master feature list with status and AC counts

**Per-feature folders** (read every file in each):
- `docs/system-design/features/001-clob-matching-engine/`
- `docs/system-design/features/002-order-lifecycle/`
- `docs/system-design/features/003-ioc-fok-orders/`
- `docs/system-design/features/004-pre-trade-checks/`
- `docs/system-design/features/005-fix-session/`
- `docs/system-design/features/006-market-data/`
- `docs/system-design/features/007-stop-order-trigger/`
- `docs/system-design/features/008-cancel-on-disconnect/`
- `docs/system-design/features/009-persistence/`
- `docs/system-design/features/010-observability/`
- `docs/system-design/features/011-rfq-engine/`
- `docs/system-design/features/012-matching-ha/`
- `docs/system-design/features/013-marketdata-ha/`
- `docs/system-design/features/014-session-ha/`
- `docs/system-design/features/015-audit-ha/`
- `docs/system-design/features/016-market-phases-auctions/`
- `docs/system-design/features/017-drop-copy/`
- `docs/system-design/features/018-pre-trade-risk-limits/`
- `docs/system-design/features/019-fat-finger-protection/`
- `docs/system-design/features/020-kill-switch/`
- `docs/system-design/features/021-operator-admin-api/`
- `docs/system-design/features/022-trade-bust-correction/`
- `docs/system-design/features/023-iceberg-orders/`
- `docs/system-design/features/024-minimum-quantity-orders/`
- `docs/system-design/features/025-peg-orders/`
- `docs/system-design/features/026-incremental-market-data/`
- `docs/system-design/features/027-rate-limiting/`
- `docs/system-design/features/028-order-audit-trail/`
- `docs/system-design/features/029-end-of-day-processing/`

**Reference documents** (for cross-checking):
- `docs/system-design/system/constitution.md` — NFRs, success criteria, scope
- `docs/system-design/system/domain-model.md` — order types, states, message fields
- `docs/system-design/system/architecture.md` — config schema, data flows
- `docs/system-design/system/api-contracts.md` — FIX message fields

## Review Checklist

### 1. File Structure Completeness

For each feature folder, verify which of the following files exist:

| File | Required for fully designed feature | Purpose |
|------|-------------------------------------|---------|
| `_index.md` or `README.md` | Yes | Feature summary, file manifest, AC count |
| `requirements.md` | Yes | Rules, acceptance criteria, edge cases, configuration |
| `design.md` | Yes | Scope, derivation notes, implementation approach |

Classify each feature into one of these maturity levels:

| Level | Criteria |
|-------|----------|
| **Complete** | All 3 files present and substantive |
| **Partial** | requirements.md exists but design.md is missing |
| **Stub** | Only a README.md or _index.md placeholder exists |
| **Missing** | Feature folder does not exist or is empty |

Produce a summary table:

```
| Feature | _index/README | requirements | design | Level |
```

### 2. Requirements Quality (per feature with requirements.md)

For each feature that has a `requirements.md`, check:

- [ ] **Rules are numbered**: every rule has a unique identifier (Rule 1, Rule 2, ... or a prefix like P-01, D-01, HA-01).
- [ ] **Rules are unambiguous**: each rule uses precise language ("must", "shall") rather than vague language ("should consider", "may want to").
- [ ] **Acceptance criteria exist**: there is a dedicated "Acceptance Criteria" section with numbered or labeled ACs.
- [ ] **ACs are testable**: each AC describes a verifiable condition, not a subjective quality (e.g., "order is rejected with OrdRejReason=13" vs. "system handles gracefully").
- [ ] **ACs trace to rules**: every rule has at least one AC that verifies it. Flag any rule with zero ACs.
- [ ] **Edge cases documented**: there is an "Edge Cases" or "Boundary Conditions" section that lists non-obvious scenarios.
- [ ] **Configuration documented**: any configurable parameters are listed with key names, types, defaults, and valid ranges.
- [ ] **Error/rejection behaviour**: for each validation or check, the rejection reason or error handling is specified.

### 3. Design Quality (per feature with design.md)

For each feature that has a `design.md`, check:

- [ ] **Scope section**: the design states what is in scope and out of scope for this feature.
- [ ] **All rules addressed**: every rule from `requirements.md` is referenced or addressed in the design. Flag any rule that has no corresponding design coverage.
- [ ] **Derivation notes / Q&A**: the design includes a derivation table or Q&A section that records design decisions and their rationale.
- [ ] **Component identification**: the design names the components or classes responsible for implementing each rule.
- [ ] **Inter-feature dependencies**: the design explicitly lists which other features this feature depends on or is depended on by.
- [ ] **Configuration mapping**: each config parameter from requirements.md appears in the design's config section (YAML examples or similar).
- [ ] **No forward references to unspecified features**: the design does not depend on behaviour from a feature that is still at Stub level.

### 4. Acceptance Criteria Coverage Analysis

For each fully designed feature (Complete level), produce a coverage matrix:

```
| Rule | AC(s) covering it | Design section | Covered? |
```

Flag:
- Rules with no acceptance criteria (untestable)
- Rules with no design coverage (unimplemented)
- Acceptance criteria that reference rules from other features without a cross-reference link

### 5. Inter-Feature Dependency Map

Build a dependency graph from the cross-references found in requirements.md and design.md files:

- [ ] Every cross-feature reference (e.g., "see Feature 003 for IOC/FOK handling") points to a feature that exists and is at least Partial level.
- [ ] No circular dependencies exist at the feature level.
- [ ] Features at Stub or Missing level are not depended on by Complete features (this would be a blocking gap).
- [ ] HA features (012–015) reference the corresponding base features (001, 006, 005, 010) — verify these links exist.

### 6. Index File Accuracy

- [ ] `docs/system-design/features/_index.md` lists every feature folder that exists.
- [ ] The status column in `_index.md` matches the actual maturity level from check 1.
- [ ] The AC count in `_index.md` matches the actual count in `requirements.md`.
- [ ] The summary description in `_index.md` is consistent with the feature's actual scope.

### 7. Readiness for Tech Design

For each feature, assess whether it is ready for `/tech-design`:

| Readiness | Criteria |
|-----------|----------|
| **Ready** | Complete level; all rules have ACs; design addresses all rules; no dependencies on Stub features |
| **Needs Work** | Complete level but has gaps (missing ACs, unaddressed rules, missing edge cases) |
| **Not Ready** | Partial, Stub, or Missing level — requirements and/or design must be written first |

Produce a final readiness table:

```
| Feature | Level | Readiness | Blocking Gaps |
```

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — All features targeted for the current implementation phase are at Complete level with full rule-to-AC-to-design traceability. Ready for tech design.

**APPROVED WITH CONDITIONS** — Most features are ready, but some have minor gaps (missing edge cases, undocumented config defaults) that can be resolved quickly. Immediately follow the status line with:

```
## Conditions
1. [Feature NNN, gap description, recommended action]
```

**BLOCKED** — One or more features targeted for implementation have missing requirements, missing design documents, rules with no acceptance criteria, or dependencies on unspecified features. These must be resolved before proceeding to tech design. Immediately follow the status line with:

```
## Blocking Issues
1. [Feature NNN, why blocking (missing file, untestable rule, unspecified dependency), recommended action]
```

An issue is **blocking** if: a feature targeted for implementation lacks requirements.md or design.md; a rule has no acceptance criteria (untestable); a design depends on a Stub-level feature's behaviour; or more than 20% of a feature's rules have no design coverage.

An issue is a **condition** if: a feature not yet targeted for implementation is at Stub level; an edge case section is brief but the core rules are complete; a config parameter lacks a default value but the key and type are specified.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Maturity Summary** — the file structure table from check 1 showing every feature's maturity level.

**Requirements Quality** — per-feature findings from check 2, grouped by feature.

**Design Quality** — per-feature findings from check 3, grouped by feature.

**Coverage Gaps** — rules without ACs or design coverage (from check 4).

**Dependency Map** — the inter-feature dependency graph and any broken or risky links (from check 5).

**Readiness Table** — the final readiness assessment for each feature (from check 7).
