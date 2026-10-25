# Feature {NNN} — {Feature Name}: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Rules

### Rule 1 — {Rule Name}

{Precise, testable statement of the rule. Use "must" or "shall" — not "should" or "may". Include examples where helpful.}

### Rule 2 — {Rule Name}

{Precise, testable statement of the rule.}

<!-- reviewer-prompt: Every rule must have a unique ID (R-01, P-01, etc.) and at least one AC below that verifies it. Rules stated with vague language ("should consider", "may want to") will be flagged as untestable. -->

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-1 | {Observable, testable condition — describe exact system output, not intent} | {Test type: unit / integration / E2E / manual} |
| AC-2 | {Observable, testable condition} | {Test type} |

<!-- reviewer-prompt: Each AC must be verifiable by the test type listed. "System handles correctly" is not testable. State the exact observable outcome (e.g., "execution report with ExecType=2 is sent", "order book contains no crossed levels"). Every rule above must trace to at least one AC here. -->

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| {config key, e.g. market.feature.enabled} | {allowed values, e.g. true/false} | {default, e.g. true} | {what it controls} |

<!-- reviewer-prompt: Every configurable parameter must have a key name (dot-notation), the full set of valid values, a concrete default, and a description. Omitting the default will be flagged as a blocking gap. If this feature has no configuration, replace the table with "None." -->

## Edge Cases

- {Edge case: describe the trigger condition AND the correct system response.}
- {Edge case: boundary condition, race condition, or error path.}

<!-- reviewer-prompt: Reviewers check for the following categories — flag any that apply to this feature and document them:
  - Idempotency: if the same command is submitted twice (duplicate ClOrdID, duplicate sequence number, network retry), what happens? Document the expected behaviour explicitly.
  - Boundary conditions: zero quantity, maximum price, empty book, single-level book.
  - Race conditions: simultaneous cancel and fill, expiry during matching, disconnect during submission.
  - Error paths: invalid instrument, suspended participant, rate limit exceeded.
  - State machine: every documented state transition must appear here if not covered in rules.
  Missing idempotency documentation is one of the most common blocking findings — always add it if the feature processes commands. -->

## Out of Scope (v1)

<!-- reviewer-prompt: Explicitly list what this feature does NOT do in v1. If a related capability is deferred to v2, name it here. This prevents reviewers from flagging missing behaviour as a gap when it is a deliberate deferral. Remove this section only if there are genuinely no deferred items. -->

- {Deferred capability: what it is, why deferred, target version (e.g. v2).}

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [{NNN — Name}]({relative path}) | {How this feature depends on or interacts with it} |
