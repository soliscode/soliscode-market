# Agent: Test Coverage Reviewer

## Purpose

Verify that the tech test designs provide adequate coverage of system requirements. This reviewer checks that every acceptance criterion from system feature requirements has a corresponding test, that edge cases identified in the system design are covered, and that the test infrastructure supports the test designs.

This reviewer reads system requirements as the coverage target and tech test designs as the coverage source. It does not assess test correctness — it assesses whether the right tests are planned.

## Skills

- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__references` to find all callers of a production class and confirm each has test coverage, `mcp__jdtls__definition` to jump from test to the production code under test

## Documents to Read (in order)

### System Design (coverage targets)

1. `docs/system-design/system/constitution.md` — success criteria (these must all be testable)
2. All `docs/system-design/features/*/requirements.md` — acceptance criteria, edge cases, rules
3. All `docs/system-design/features/*/design.md` — error handling, data flow (testable paths)

### Tech Design (coverage sources)

4. All `docs/tech-design/modules/*-tests.md` — module test designs (if present)
5. All `docs/tech-design/features/*-tests.md` — feature test designs (if present)
6. `docs/tech-design/reference/build-and-test.md` — test infrastructure, test categories
7. `docs/tech-design/reference/framework-patterns.md` — test utilities, builders, harnesses

---

## Review Checklist

### 1. Acceptance Criteria Coverage

For each feature's `requirements.md`, extract every numbered acceptance criterion. For each:

- [ ] Is there a corresponding test case in the tech test design?
- [ ] Does the test verify the criterion's specific condition (not just the happy path)?
- [ ] If the criterion has multiple sub-conditions (e.g., "fills at resting price AND updates LeavesQty AND sends ExecutionReport"), are all sub-conditions verified?

Compile a coverage matrix:

| Feature | Total ACs | Covered | Partial | Missing |
|---------|----------|---------|---------|---------|
| 001 | | | | |
| 002 | | | | |
| ... | | | | |

### 2. Edge Case Coverage

For each feature's `requirements.md` and `design.md`, identify documented edge cases. Common categories:

- [ ] **Boundary conditions:** zero quantity, maximum price, empty book, single-level book
- [ ] **Race conditions:** simultaneous cancel and fill, GTD expiry during matching, CoD during order submission
- [ ] **Error paths:** invalid instrument, suspended participant, duplicate ClOrdID, rate limit exceeded
- [ ] **State machine transitions:** every documented state transition has a test
- [ ] **Overflow conditions:** queue full, pool exhausted, maximum resting orders reached

For each edge case, verify a test exists or document it as a gap.

### 3. Success Criteria Testability

For each success criterion in `constitution.md`:

| SC | Description | Test Type | Covered? |
|----|-------------|-----------|----------|
| SC-1 | FIX logon/logout | Integration | |
| SC-3 | Partial fill priority after cancel/replace | Unit/Integration | |
| SC-7 | Market order fill-or-reject | Unit | |
| SC-8 | Cancel-on-Disconnect | Integration | |
| SC-9 | No crossed books | Unit + invariant | |
| SC-10 | Pluggable matching | Unit (interface) | |
| SC-11 | Throughput ≥10K/s | Performance/benchmark | |
| SC-12 | Crash recovery | Integration | |
| SC-13 | Duplicate deduplication | Unit | |
| SC-14 | Snapshots | Integration | |
| SC-15 | Market depth broadcast | Integration | |
| SC-16 | Multi-dealer RFQ | Integration | |
| SC-17 | Matching strategy swappable | Unit (interface) | |

- [ ] Is there a test (of any type) planned for each success criterion?
- [ ] For performance criteria (SC-11), is there a benchmark test design?
- [ ] For recovery criteria (SC-12), is there an integration test that simulates crash and replay?

### 4. Test Category Completeness

The test infrastructure should support multiple test categories:

- [ ] **Unit tests:** isolated component tests with mocked dependencies. Are there unit tests for each matching engine component, each pre-trade validator, each codec?
- [ ] **Integration tests:** multi-component tests with real transports. Are there integration tests for each data flow documented in the architecture?
- [ ] **End-to-end tests:** FIX client → session → matching → response. Is there at least one E2E test per feature?
- [ ] **Performance/benchmark tests:** latency and throughput measurement. Is there a benchmark test design for the critical path?

### 5. Test Infrastructure Adequacy

- [ ] Are test builders/fixtures defined for creating test orders, instruments, participants?
- [ ] Is there a test harness for the matching engine that supports submit-and-verify without FIX?
- [ ] Is there a FIX test client for integration/E2E tests?
- [ ] Are test utilities for Chronicle Queue replay available (for persistence tests)?
- [ ] Is there a mechanism for testing each module in isolation (as required by NFR N-06)?

### 6. Negative Test Coverage

- [ ] For each rejection reason in the error model, is there a test that triggers it?
- [ ] For each pre-trade validation rule (25 steps), is there a test that exercises the rejection path?
- [ ] For each invalid FIX message scenario (wrong tag, missing required field, invalid value), is there a test?

### 8. Topology Coverage Strategy

NFR N-11 requires each topology's differentiating characteristics to be validated by an automated test suite. The test infrastructure should document and enforce the topology coverage policy.

#### 8a. Topology A as the CI/CD Fast Path

- [ ] Is it explicitly documented that all unit tests and integration tests run in Topology A (single process, `InProcessTransport`, no persistence)? If this is the implicit assumption, it should be stated — otherwise tests that unintentionally depend on socket transport or Chronicle Queue will fail in CI without a clear reason.
- [ ] Does `build-and-test.md` or `framework-patterns.md` document the standard test Spring profile or config that selects Topology A (e.g., `market.topology=SINGLE_PROCESS`, `market.persistence.enabled=false`)?
- [ ] Are there any integration tests that currently require real Chronicle Queue files, real sockets, or real PostgreSQL that would fail if run in Topology A mode? If so, are they tagged or categorised to be excluded from the standard CI run?

#### 8b. Topology B Multi-Process Integration Tests

- [ ] Is there a documented test suite or test category for Topology B (multi-process, single machine)? This suite must start at least three separate processes (sequencer, matching, session) as part of the test setup.
- [ ] Is the multi-process test infrastructure specified? Candidates: (a) Testcontainers with one container per process, (b) Docker Compose file used as a test fixture, (c) in-JVM process spawning via `ProcessBuilder`. Is the chosen mechanism documented?
- [ ] Does the Topology B test suite cover the three differentiating characteristics listed in SC-18 and SC-19?
  - Crash recovery from real Chronicle Queue snapshot and replay (not mocked)
  - Standby replication: standby continuously tails sequencer log and reaches the same state as primary
  - Sequenced admin command applied at the same position by primary and standby
- [ ] Is there a documented trigger for when the Topology B test suite runs? (Every commit? Every PR merge to main? Every release branch?) Topology B tests are likely too slow for every commit but must not be skipped entirely before release.
- [ ] If Topology B tests require persistent storage (Chronicle Queue directory, snapshot directory), is the test fixture responsible for creating and cleaning up these directories? Is there a documented teardown procedure to prevent test pollution between runs?

#### 8c. Topology C Multi-Host Smoke Test

- [ ] Is there a documented topology C smoke test that places the session process and matching process on separate hosts (or separate Docker networks with simulated WAN latency)? If Topology C is not currently testable in CI/CD, is this gap documented as an accepted v1 limitation?
- [ ] If Topology C testing is deferred, what is the documented alternative validation? (Manual test procedure, staging environment, vendor-certified network testing?)
- [ ] Does any test verify that sequencer ordering is preserved end-to-end when session and matching communicate over a real network socket rather than loopback?

#### 8d. Topology Switching Validation

- [ ] Is there a topology-switching smoke test (SC-20) that verifies the same codebase, with only a config change, starts correctly in both Topology A and Topology B? This test validates that topology selection is purely configuration-driven and no code path is hardwired to a specific topology.
- [ ] Does the topology-switching test verify that no Topology B-specific bean is active when `market.topology=SINGLE_PROCESS`, and vice versa? This is the wiring reviewer's responsibility for individual beans, but the topology-switching test exercises the full assembled application.
- [ ] Is there a documented procedure for operators to validate a topology change before applying it in production (e.g., "run the topology-switching smoke test against the new config before deploying")?

#### 8e. Test Topology Tag/Category Scheme

- [ ] Are tests annotated or categorised by the topology they require? Suggested categories: `@TopologyA` (runs in CI on every commit), `@TopologyB` (runs in multi-process integration test gate), `@TopologyC` (manual or staging only). Without this, slow multi-process tests can accidentally be included in the CI fast path.
- [ ] Is there a Maven Surefire/Failsafe configuration that separates topology-categorised tests into distinct build phases or profiles?

### 7. Cross-Feature Interaction Tests

Some features interact in non-obvious ways:

- [ ] IOC/FOK + stop triggers: does an IOC fill trigger a stop, and is the stop's market order also IOC-aware?
- [ ] Cancel/replace + partial fill: does a replace of a partially-filled order preserve fill history?
- [ ] Cancel-on-Disconnect + RFQ: if a dealer disconnects during an active RFQ, are their quotes cancelled?
- [ ] GTD expiry + persistence: after crash recovery, are GTD timers re-established?

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — Every acceptance criterion has a corresponding test. Edge cases are covered. Success criteria are testable. Test infrastructure supports all test categories.

**APPROVED WITH CONDITIONS** — Coverage is above 90% with documented gaps for non-critical edge cases. Immediately follow with:

```
## Conditions
1. [Feature/criterion, gap description, recommended test]
```

**BLOCKED** — A success criterion has no planned test; a feature's acceptance criteria are less than 80% covered; or the test infrastructure is missing a capability required by the test designs. Immediately follow with:

```
## Blocking Issues
1. [Feature/criterion, gap, impact, recommended fix]
```

An issue is **blocking** if: a success criterion has no test; a feature has more than 20% of its acceptance criteria uncovered; or the test infrastructure cannot support a required test type (e.g., no FIX test client but E2E tests are planned).

An issue is a **condition** if: an edge case test is missing but the happy path is covered; a performance benchmark target is defined but the test design is incomplete; or a cross-feature interaction test is missing for a low-probability scenario.

### Detail Sections

**Acceptance Criteria Coverage Matrix** — Per-feature table showing each AC and its test status.

**Edge Case Inventory** — Documented edge cases and their test coverage.

**Success Criteria Test Map** — Each success criterion mapped to its test(s).

**Test Infrastructure Assessment** — Available test utilities, builders, harnesses, and any gaps.

**Missing Tests** — Prioritized list of tests that should be added, with recommended test type (unit/integration/E2E).

**Design-Level Recommendations** — Test design additions to close coverage gaps.
