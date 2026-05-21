# HOWTO: Error Model

> Guide for the agent responsible for populating [error-model.md](error-model.md).

---

## 1. Purpose

Maps system-level error cases to a concrete exception/error-code hierarchy, defines propagation rules per layer, and specifies hot-path error handling that meets allocation-free constraints. This is the single source of truth for how errors are represented, propagated, and reported.

**Consumers:** Module design agents use the error hierarchy in their API designs. The serialization agent maps error codes to wire format. The observability agent instruments error metrics. The test infrastructure agent creates test assertions for error conditions.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| API contracts | `system/api-contracts.md` | Error codes and protocol-level error responses |
| Domain model | `system/domain-model.md` | Business rejection reasons |
| Quality requirements | `system/quality-requirements.md` | Allocation-free constraints on the hot path |
| Tech stack | `tech/reference/tech-stack.md` | Language exception model |
| Solution strategy | `system/solution-strategy.md` | Error handling philosophy |
| Human designer | Conversation | Error severity classification, recovery strategies |

## 3. Process

1. **Define error categories.** Standard categories: programming errors (bugs), business errors (domain rule violations), infrastructure errors (external failures), validation errors (malformed input). These rarely change — propose them as settled.
2. **Design the error hierarchy.** Map categories to a type hierarchy in the target language. Keep it shallow — 2-3 levels is enough.
3. **Map error codes.** Align the API contract error codes with the hierarchy. Each error code maps to a specific exception/error type and a protocol-level response.
4. **Define propagation rules.** For each layer (session, matching, transport), specify which errors are caught, translated, or propagated.
5. **Design hot-path error handling.** On the critical path, errors must not allocate. Define the allocation-free mechanism (return codes, error fields in result objects).
6. **Specify error reporting.** Where and how errors are reported: protocol responses, logs, metrics.

**When to involve the human designer:** Error categories and the hierarchy are standard — propose and confirm. Propagation rules may need human input when the error handling philosophy isn't clear from existing documents.

**How to present decisions:** "For the error hierarchy base type, the options are: (1) a single project root exception extending RuntimeException — simple, unchecked, lets errors propagate naturally; (2) separate checked and unchecked hierarchies — enforces handling at compile time but adds boilerplate; (3) result types (no exceptions) — functional style, allocation-free, but changes the API signature. Most Java-based trading systems use option 1 (unchecked root exception) for cold-path errors and option 3 (result codes) for hot-path errors. I recommend this hybrid: `MarketException` extends `RuntimeException` for cold-path errors, and `MatchingResult` enum for hot-path returns."

## 4. Section-by-Section Guidance

### Section 1: Error Categories

- **What it captures:** Classification of all error types in the system.
- **How to populate:** The four standard categories (programming, business, infrastructure, validation) cover virtually all cases. Present them as established: "These are the standard error categories used by most production systems. Programming errors crash the process — they represent bugs. Business errors are expected operational outcomes — an order rejected for insufficient liquidity is not a bug. I recommend these four categories as-is." Add project-specific examples for each.
- **Completeness check:** Every error case from the API contracts and domain model fits into exactly one category.

### Section 2: Error Hierarchy

- **What it captures:** Base types and subtypes for exceptions/errors.
- **How to populate:** Map categories to types. Keep the hierarchy flat — one base type per category is usually sufficient. Name types consistently with the coding conventions. When the language offers multiple hierarchy approaches, recommend: "In Java, I recommend: `MarketException` (base, extends RuntimeException) → `ValidationException` (malformed input) → `BusinessRejectException` (domain rule violation). Infrastructure errors extend `MarketException` with cause wrapping. This is a standard 3-level hierarchy — deep enough to distinguish error types, shallow enough to be manageable."
- **Completeness check:** Every error category has a type. The hierarchy is consistent with the language conventions.

### Section 3: Error Codes

- **What it captures:** Enumerated error codes with protocol mapping.
- **How to populate:** Derive from the API contracts' error code table. For each code, map to the error hierarchy type and the protocol-level representation. When the API uses an industry protocol, align with its conventions: "FIX uses OrdRejReason (tag 103) for order rejects. I recommend aligning our error codes with FIX values where applicable: UNKNOWN_INSTRUMENT maps to OrdRejReason=1, INSUFFICIENT_QUANTITY maps to a custom code in our project-specific range (100+)."
- **Completeness check:** Every error code from the API contracts has an entry. Every code maps to an error hierarchy type and a protocol response.

### Section 4: Propagation Rules

- **What it captures:** Which layer catches, translates, or propagates each error category.
- **How to populate:** For each layer/module, specify the error handling behavior. Common pattern: session layer catches validation errors and sends protocol rejects; matching engine returns error codes (never throws); application layer catches infrastructure errors, logs, and triggers shutdown. When propagation could go multiple ways, recommend based on layer responsibilities: "Business rejects could be thrown as exceptions from the matching engine or returned as result codes. Since the matching engine is on the hot path, I recommend result codes to avoid allocation. The session layer translates result codes into protocol reject messages."
- **Completeness check:** Every error category has a propagation path from origin to final handling. No error is silently swallowed.

### Section 5: Hot-Path Error Handling

- **What it captures:** Allocation-free error mechanisms for the critical path.
- **How to populate:** Derive from the quality requirements and concurrency document. The hot path must never throw exceptions or allocate error objects. Common mechanisms: return codes (enum result from matching methods), error fields in pre-allocated result objects, sentinel values. Recommend specifically: "I recommend a `MatchingResultCode` enum with values like SUCCESS, REJECT_NO_LIQUIDITY, REJECT_SELF_TRADE. The MatchingResult object is pre-allocated and reused — the code field is set on each operation. This is the pattern used by LMAX's Disruptor-based matching engines."
- **Completeness check:** Every hot-path operation has an error mechanism that does not allocate.

### Section 6: Error Reporting

- **What it captures:** Where errors are surfaced: protocol, logs, metrics.
- **How to populate:** For each reporting channel, specify what's reported and at what detail level. Common setup: protocol responses carry error codes and human-readable text; logs include full context and stack traces for programming errors; metrics track error counts by category and code. When reporting could include sensitive data, note restrictions: "Error log entries must not include client credentials. Order details are logged at DEBUG level only. See the security cross-cutting document for redaction rules."
- **Completeness check:** Every error category has at least one reporting channel. Protocol responses include actionable information for clients.

## 5. Quality Criteria

- [ ] Every error case from API contracts and domain model fits into a category
- [ ] Error hierarchy is shallow (2-3 levels) and consistent with language conventions
- [ ] Error codes align with the API contracts and any industry protocol conventions
- [ ] Propagation rules cover every layer with no silent swallowing
- [ ] Hot-path error handling is allocation-free with specific mechanisms
- [ ] Error reporting covers protocol, logging, and metrics channels
- [ ] Error hierarchy naming follows coding conventions

## 6. Common Pitfalls

- **Throwing on the hot path:** Exceptions allocate objects and unwind the stack — unacceptable on the critical path. Use return codes for hot-path errors.
- **Too-deep hierarchy:** A 5-level exception hierarchy is unwieldy. Keep it to 2-3 levels. If you need more specificity, use error codes within a flat hierarchy.
- **Silently swallowing errors:** Every catch block must either handle the error (translate, log, retry) or re-throw. Catch-and-ignore is a bug.
- **Inconsistent error codes:** If the API contract uses code 101 for UNKNOWN_INSTRUMENT and the tech uses a different code, client integrations will break. Use the exact API contract codes.
- **Missing protocol mapping:** Error codes without protocol-level representation mean clients can't programmatically handle errors. Every code needs a wire representation.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Module design agents | Error types for method signatures and return types | Sections 2, 5 |
| Serialization agent | Error codes for wire format encoding | Section 3 |
| Observability agent | Error categories and codes for metrics | Sections 1, 3, 6 |
| Test infrastructure agent | Error assertions and expected error codes | Sections 2, 3 |
| Session module design | Propagation rules for translating errors to protocol responses | Sections 3, 4 |
