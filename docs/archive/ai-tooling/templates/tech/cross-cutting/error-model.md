# {Project Name} — Error Model

> Error categories, hierarchy, propagation rules, and protocol mapping.

---

## 1. Error Categories

| Category | Description | Example |
|----------|-------------|---------|
| Programming error | Bug in the code — should never happen in production | {e.g., Null argument to internal method} |
| Business error | Valid request that violates a domain rule | {e.g., Insufficient quantity, unknown instrument} |
| Infrastructure error | External dependency failure | {e.g., Disk full, network timeout} |
| Validation error | Malformed or out-of-bounds input at trust boundary | {e.g., Negative price, missing required field} |

## 2. Error Hierarchy

<!-- Base types and key subtypes for errors/exceptions. -->

| Type | Parent | Category | Description |
|------|--------|----------|-------------|
| {e.g., MarketException} | {e.g., RuntimeException} | Base | {Root of project exception hierarchy} |
| {e.g., ValidationException} | {e.g., MarketException} | Validation | {Invalid input at boundary} |
| {e.g., BusinessRejectException} | {e.g., MarketException} | Business | {Domain rule violation} |

## 3. Error Codes

<!-- Enumerated error codes for structured error reporting. -->

| Code | Name | Category | Description | Protocol Mapping |
|------|------|----------|-------------|-----------------|
| {code} | {name} | {category} | {when this occurs} | {e.g., FIX OrdRejReason=X} |

## 4. Propagation Rules

<!-- Which layer catches, translates, or propagates errors. -->

| Layer / Module | Behavior | Rationale |
|---------------|----------|-----------|
| {e.g., Session layer} | {e.g., Catches validation errors, translates to protocol reject} | {Why} |
| {e.g., Matching engine} | {e.g., Returns error code in result — never throws on hot path} | {Why} |
| {e.g., Application layer} | {e.g., Catches infrastructure errors, logs, and signals shutdown} | {Why} |

## 5. Hot-Path Error Handling

<!-- Errors on the critical path must not allocate or throw. -->

| Mechanism | Description |
|-----------|-------------|
| {e.g., Return codes} | {e.g., Matching methods return an enum result — SUCCESS, REJECT_NO_LIQUIDITY, etc.} |
| {e.g., Error field in result object} | {e.g., MatchingResult carries an optional error code, checked by caller} |

## 6. Error Reporting

| Channel | What is Reported | Detail Level |
|---------|-----------------|-------------|
| {e.g., Protocol response} | {e.g., Business rejects, validation errors} | {e.g., Error code + human-readable text} |
| {e.g., Log} | {e.g., All errors with stack trace for programming errors} | {e.g., Full context} |
| {e.g., Metrics} | {e.g., Error counters by category and code} | {e.g., Count only} |
