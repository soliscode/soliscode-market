# {Project Name} — System Design Synthesis

> Internal consistency check across all system (tech-neutral) design documents.

---

## 1. Review Scope

| Document | Path | Last Reviewed | Reviewer |
|----------|------|--------------|---------|
| Goals and Constraints | {path} | {date} | {who} |
| Context and Scope | {path} | {date} | {who} |
| Quality Requirements | {path} | {date} | {who} |
| Solution Strategy | {path} | {date} | {who} |
| Domain Model | {path} | {date} | {who} |
| API Contracts | {path} | {date} | {who} |
| Building Block View | {path} | {date} | {who} |
| Runtime View | {path} | {date} | {who} |
| Deployment View | {path} | {date} | {who} |
| Security | {path} | {date} | {who} |
| Observability | {path} | {date} | {who} |
| Decision Records | {path} | {date} | {who} |
| Glossary | {path} | {date} | {who} |

## 2. Domain Model vs. API Contracts

<!-- Every entity, value object, and enum in the domain model that appears on the wire must have a matching definition in API contracts. -->

| Domain Concept | Domain Model Definition | API Contract Reference | Status | Notes |
|----------------|------------------------|----------------------|--------|-------|
| {e.g., Order} | {e.g., Entity with id, side, qty, price, status} | {e.g., NewOrderSingle, ExecutionReport} | Consistent / Mismatch | {Details} |
| {e.g., OrderStatus enum} | {e.g., New, Filled, Cancelled} | {e.g., OrdStatus field values} | Consistent / Mismatch | {Details} |

### Unmatched Items

| Item | Found In | Missing From | Resolution |
|------|----------|-------------|------------|
| {concept or field} | {document} | {document} | {Add / Remove / Intentional omission} |

## 3. Quality Requirements vs. Solution Strategy

<!-- Each quality requirement should be addressed by at least one tactic in the solution strategy. -->

| Quality Req ID | Attribute | Addressed in Strategy? | Tactic | Sufficient? | Notes |
|---------------|-----------|----------------------|--------|-------------|-------|
| Q-1 | {e.g., Latency} | Yes / No | {e.g., Single-threaded-per-instrument} | Yes / Partial / No | {Gaps} |

## 4. Building Blocks vs. Runtime Scenarios

<!-- Each building block should appear in at least one runtime scenario. Each runtime scenario should only reference defined blocks. -->

### Building Blocks without Runtime Coverage

| Building Block | Expected Scenario | Status |
|---------------|-------------------|--------|
| {block name} | {which scenario should exercise it} | Covered / Not covered |

### Runtime References to Undefined Blocks

| Runtime Scenario | Referenced Block | Status |
|-----------------|-----------------|--------|
| {scenario name} | {block name} | Missing definition / Naming mismatch |

## 5. Decision Records vs. Design Documents

<!-- Each ADR's chosen option should be reflected in the relevant design documents. -->

| ADR ID | Decision | Reflected In | Status | Notes |
|--------|----------|-------------|--------|-------|
| {e.g., ADR-001} | {e.g., Use CLOB matching} | {e.g., Building Block View, Runtime View} | Consistent / Stale / Missing | {Details} |

### Superseded Decisions Still in Design

| ADR ID | Superseded By | Stale Reference Found In | Resolution |
|--------|--------------|------------------------|------------|
| {ADR ID} | {newer ADR ID} | {document} | {Update needed} |

## 6. Context and Scope vs. Building Blocks

<!-- External actors and systems from the context diagram should map to integration points in the building block view. -->

| External Actor / System | Context Diagram | Building Block Integration | Status |
|------------------------|----------------|--------------------------|--------|
| {e.g., Trading Participant} | {e.g., Sends orders via FIX} | {e.g., Session Layer ingress} | Consistent / Mismatch |

## 7. Glossary Consistency

<!-- Terms used across documents should match their glossary definitions. -->

| Term | Glossary Definition | Usage Conflicts | Status |
|------|--------------------|--------------------|--------|
| {term} | {definition} | {e.g., "Runtime View uses X, Domain Model uses Y"} | Consistent / Inconsistent / Missing |

## 8. Security and Observability vs. Building Blocks

### Security Alignment

| Security Concern | Security Doc Reference | Building Block | Status |
|-----------------|----------------------|---------------|--------|
| {e.g., Trust boundary at ingress} | {section ref} | {e.g., Session Layer} | Aligned / Misaligned |

### Observability Alignment

| Observable Signal | Observability Doc Reference | Building Block | Status |
|------------------|---------------------------|---------------|--------|
| {e.g., Order latency metric} | {section ref} | {e.g., Matching Engine} | Aligned / Misaligned |

## 9. Deployment View vs. Runtime View

<!-- Runtime data flows should be realizable within the deployment topology. -->

| Runtime Assumption | Deployment Support | Status | Notes |
|-------------------|-------------------|--------|-------|
| {e.g., In-process transport} | {e.g., Same process deployment} | Compatible / Conflict | {Details} |

## 10. Findings

### {Finding Title}

| Attribute | Value |
|-----------|-------|
| **Severity** | Critical / Major / Minor |
| **Documents** | {Which documents conflict or have gaps} |
| **Issue** | {What is inconsistent} |
| **Resolution** | {Proposed fix — or "Open"} |

## 11. Coverage Gaps

| Area | Expected In | Status | Notes |
|------|------------|--------|-------|
| {area} | {document} | Present / Missing / Incomplete | {Details} |

## 12. Action Items

| ID | Action | Documents Affected | Owner | Due | Status |
|----|--------|--------------------|-------|-----|--------|
| SYN-1 | {What needs to be done} | {documents} | {who} | {when} | Open / Done |
