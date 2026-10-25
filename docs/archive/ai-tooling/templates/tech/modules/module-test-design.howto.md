# HOWTO: Module Test Design

> Guide for the agent responsible for populating [module-test-design.md](module-test-design.md).

---

## 1. Purpose

Defines the test strategy for a single module — test categories, key scenarios, fixtures, mocking approach, and performance tests. This ensures every module has comprehensive, well-organized test coverage derived from its responsibilities and invariants.

**Consumers:** Code generation agents use this to create test class skeletons. The test infrastructure agent extracts shared fixtures and helpers. The traceability agent verifies that every public API method and invariant has test coverage.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Module design | `tech/modules/{module}/module-design.md` | Public API, invariants, and threading model to test |
| Component domain model | `system/components/{component}-domain-model.md` | State machines and business rules to verify |
| Feature requirements | `system/features/*/requirements.md` | Acceptance criteria that involve this module |
| Quality requirements | `system/quality-requirements.md` | Performance targets to benchmark |
| Test infrastructure | `tech/cross-cutting/test-infrastructure.md` | Available test frameworks, fixtures, and conventions |
| Coding conventions | `tech/reference/coding-conventions.md` | Test naming and organization conventions |
| Human designer | Conversation | Test coverage priorities, performance targets |

## 3. Process

1. **Identify test categories.** For each module, determine which test types apply: unit tests (isolated class behavior), integration tests (module interactions), property-based tests (invariant verification), and performance tests (latency/throughput benchmarks).
2. **Derive test scenarios from the module design.** For each public API method, identify happy-path, edge-case, and error-path scenarios. For each state machine, test every transition and every guard condition.
3. **Design fixtures and helpers.** Identify test data that multiple tests need and extract it into builders or factories. Reference shared infrastructure from the test-infrastructure document.
4. **Define the mocking strategy.** For each dependency, decide: mock (verify interactions), stub (provide canned responses), or real (use the actual implementation). Base the choice on isolation needs and test speed.
5. **Identify performance tests.** For hot-path modules, define latency and throughput benchmarks with specific targets from the quality requirements.

**When to involve the human designer:** Test design is largely derivable from the module design and requirements. Involve the human only for coverage priority decisions when the test budget is constrained. Never ask "What should we test?" — propose comprehensive coverage and ask if any areas should be prioritized or deprioritized.

**How to present decisions:** "For the matching module, I recommend three test categories: (1) Unit tests for OrderBook — testing price-time priority, fill generation, and self-trade prevention with ~40 scenarios; (2) Integration tests for MatchingEngine — testing command dispatch, result publishing, and error propagation with ~15 scenarios; (3) Performance tests with JMH — benchmarking order-to-fill latency targeting <10μs p99 per Q-3. Property-based tests (jqwik) would add value for invariant testing — the order book's price-time ordering invariant is a natural candidate. I recommend adding property-based tests for the order book. Does this coverage plan match your priorities?"

## 4. Section-by-Section Guidance

### Section 1: Test Categories

- **What it captures:** Which test types apply, their scope, framework, and estimated count.
- **How to populate:** Derive from the module's complexity and quality requirements. Every module needs unit tests. Modules with external dependencies need integration tests. Performance-critical modules need benchmarks. Property-based tests are valuable for modules with strong invariants. Estimate counts based on the number of public methods and state transitions. When deciding between test types, cite the standard approach: "Most matching engine test suites are 80% unit tests (testing individual order book operations), 15% integration tests (testing end-to-end flows), and 5% performance benchmarks. I recommend this ratio."
- **Completeness check:** At least unit tests are listed. Performance-critical modules have benchmark tests. Framework is specified for each category.

### Section 2: Key Test Scenarios

- **What it captures:** Grouped test scenarios with descriptions and types.
- **How to populate:** Organize scenarios into groups (happy path, edge cases, error paths, concurrency). For each scenario, name the test method (following coding conventions), describe what it verifies, and classify the test type. Derive scenarios systematically:
  - **From public API methods:** Each method needs at least a happy-path and an error-path test
  - **From state machines:** Each transition needs a test; each guard condition needs a positive and negative test
  - **From invariants:** Each invariant from the module design needs a test that verifies it holds after operations
  - **From edge cases in feature requirements:** Each edge case relevant to this module needs a test
  When scenarios overlap with feature test designs, reference them: "This scenario is also covered in the Feature 001 test design — the module-level test validates the matching logic in isolation; the feature test validates end-to-end."
- **Completeness check:** Every public API method has at least one test. Every state transition has a test. Every invariant has a test. Edge cases from feature requirements are covered.

### Section 3: Test Fixtures and Helpers

- **What it captures:** Reusable test data and setup utilities.
- **How to populate:** Identify data that multiple tests need (e.g., a standard order book with known state, a set of orders for matching). Create builders using the test infrastructure patterns. For each fixture, describe what it sets up and its default state. When the test infrastructure document defines shared builders, reference them: "Uses `OrderBuilder` from the shared test infrastructure module. Default: BUY 100 shares @ 10.00, DAY order."
- **Completeness check:** No test creates complex test data inline — all use fixtures or builders. Fixtures are documented with their default state.

### Section 4: Mocking Strategy

- **What it captures:** How each dependency is handled in tests.
- **How to populate:** For each dependency from the module design, decide the test approach. Common guidelines:
  - **Mock** when you need to verify interaction behavior (e.g., "verify that a fill event was published")
  - **Stub** when you need controlled responses but don't care about interactions (e.g., "return a fixed instrument for any ID")
  - **Real** when the dependency is fast, deterministic, and doesn't have side effects (e.g., "use the real Price value object")
  When choosing, recommend the simplest approach: "For the Transport dependency, I recommend a recording stub (`RecordingTransport`) rather than a mock framework. It captures sent messages for assertion without the complexity of mock setup. Most matching engine test suites use this pattern — LMAX's Disruptor tests use recording consumers."
- **Completeness check:** Every dependency in the module design has a test approach. The approach is consistent with the test infrastructure patterns.

### Section 5: Performance Tests

- **What it captures:** Benchmarks with specific metrics, targets, and tooling.
- **How to populate:** Only for performance-critical modules. Derive targets from quality requirements. For each benchmark, specify: what is measured (latency, throughput), the target value (p99 < 10μs), and the tool (JMH, custom harness). When targets are missing from quality requirements, propose based on comparable systems: "Most equity matching engines target sub-10μs order-to-fill latency at p99. I recommend this as the benchmark target. The JMH `@Benchmark` annotation with `@BenchmarkMode(Mode.SampleTime)` is the standard approach for latency measurement in Java."
- **Completeness check:** Every quality requirement that applies to this module has a corresponding benchmark. Targets are specific and measurable.

## 5. Quality Criteria

- [ ] Every public API method has at least one test scenario
- [ ] Every state machine transition has a test
- [ ] Every module invariant has a verification test
- [ ] Edge cases from feature requirements are covered
- [ ] Mocking strategy is defined for every dependency
- [ ] Performance-critical modules have benchmarks with specific targets
- [ ] Test naming follows coding conventions
- [ ] Fixtures are reusable and documented

## 6. Common Pitfalls

- **Testing implementation, not behavior:** Tests should verify observable behavior (return values, published events, state changes), not internal implementation details. If a test breaks when you refactor internals without changing behavior, it's testing implementation.
- **Missing edge cases:** Happy-path tests are easy. Systematically probe boundaries: empty collections, maximum values, concurrent access, null/absent inputs.
- **Over-mocking:** Mocking every dependency creates brittle tests that break on refactoring. Use real implementations when they're fast and deterministic. Only mock at module boundaries.
- **Untargeted performance tests:** A benchmark without a specific target ("it should be fast") is useless. Tie every benchmark to a quality requirement with a numeric threshold.
- **Duplicating feature tests:** Module tests verify isolated module behavior. Feature tests verify end-to-end flows. Don't duplicate — reference the feature test design and note what each test level covers.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Code generation agents | Test class skeletons with method names | Sections 1, 2 |
| Test infrastructure agent | Shared fixtures and helpers to extract | Section 3 |
| Traceability agent | Test coverage mapping for completeness verification | Sections 1, 2 |
| Feature test design agents | Module-level test coverage to avoid duplication | Section 2 |
| CI pipeline | Performance benchmark targets for pass/fail gates | Section 5 |
