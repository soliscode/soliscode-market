# HOWTO: Feature Test Design

> Guide for the agent responsible for populating [test-design.md](test-design.md).

---

## 1. Purpose

Defines the test strategy for a single feature across all affected modules — test scope, scenarios, fixtures, and acceptance test mapping. This ensures every feature requirement has test coverage and every acceptance criterion traces to a specific test.

**Consumers:** Code generation agents use this to create test classes. The traceability agent verifies every acceptance criterion has a corresponding test. The implementation planning agent uses test tasks for work scheduling.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Feature requirements | `system/features/{NNN}/requirements.md` | Acceptance criteria to map to tests |
| Feature implementation | `tech/features/{NNN}/implementation.md` | Module impact and implementation details to test |
| Module test designs | `tech/modules/*/module-test-design.md` | Existing test patterns and fixtures |
| Test infrastructure | `tech/cross-cutting/test-infrastructure.md` | Available builders, stubs, and conventions |
| Coding conventions | `tech/reference/coding-conventions.md` | Test naming conventions |
| Human designer | Conversation | Test coverage priorities |

## 3. Process

1. **Define test scope per module.** For each affected module (from the implementation design), identify what test types apply: unit tests for isolated logic, integration tests for cross-module flows.
2. **Design test scenarios.** Organize into groups: happy path, edge cases, error paths. For each scenario, specify the test name, module, type, and what it verifies. Derive scenarios from feature requirements (each rule and edge case) and implementation details (each branch and algorithm).
3. **Identify test fixtures.** Determine what test data is needed and whether existing fixtures from the test infrastructure suffice or new ones are needed.
4. **Map acceptance criteria to tests.** For every acceptance criterion in the feature requirements, identify the test(s) that verify it. Every criterion must map to at least one test.

**When to involve the human designer:** Test design is largely derivable from requirements and implementation. Involve the human only for coverage priority decisions. Never ask "What should we test?" — propose comprehensive coverage and confirm.

**How to present decisions:** "For Feature 001 (basic order entry), I propose 35 test scenarios: 12 happy-path unit tests (one per order type/side combination), 15 edge-case tests (boundary quantities, price limits, empty book), and 8 error-path tests (invalid instruments, rejected orders). Integration tests cover end-to-end order entry through session → sequencer → matching with 5 scenarios. This covers all 8 acceptance criteria. Does this coverage seem appropriate, or should I add scenarios for any specific concern?"

## 4. Section-by-Section Guidance

### Section 1: Test Scope

- **What it captures:** Per-module test types and focus areas.
- **How to populate:** For each module from the feature implementation's Module Impact section, identify the test type (unit, integration) and what aspect of the feature is tested in that module. Unit tests focus on isolated logic within one module. Integration tests verify cross-module interactions. When scope is unclear, recommend based on the testing pyramid: "The matching logic is best tested with unit tests — fast, isolated, covering all matching rules. The full order-entry flow (session → sequencer → matching) is an integration test — it verifies the modules work together correctly. I recommend 80% unit / 20% integration."
- **Completeness check:** Every module from the implementation design has a test scope entry. At least one integration test covers the end-to-end flow.

### Section 2: Test Scenarios

- **What it captures:** Grouped test scenarios with test names, modules, types, and descriptions.
- **How to populate:** Organize into three groups at minimum: happy path, edge cases, error paths. Derive scenarios systematically:
  - **From rules:** Each rule in feature requirements needs at least one test.
  - **From edge cases:** Each edge case in feature requirements needs a test.
  - **From acceptance criteria:** Each criterion needs at least one test.
  - **From implementation branches:** Each branch or algorithm in the implementation needs coverage.
  Name tests descriptively: `shouldMatchLimitBuyAgainstRestingSell` not `testMatch1`. When a scenario is complex, describe the setup and expected outcome: "Setup: Order book has a resting SELL @ 10.00 qty 100. Action: Submit BUY @ 10.00 qty 50. Expected: Fill produced at 10.00 qty 50, resting order reduced to qty 50."
- **Completeness check:** Every rule has a test. Every edge case has a test. Every acceptance criterion maps to a test. Scenario groups cover happy, edge, and error paths.

### Section 3: Test Fixtures

- **What it captures:** Test data and setup utilities for this feature's tests.
- **How to populate:** Check the test infrastructure document for existing builders and fixtures. If this feature needs new fixtures, define them here with purpose and default state. Mark shared fixtures that should be added to the test infrastructure. When a fixture could be feature-specific or shared, recommend based on reuse potential: "An order book pre-loaded with resting orders at multiple price levels is useful across features 001, 002, and 003. I recommend adding it to the shared test infrastructure as `PreloadedOrderBookFixture`."
- **Completeness check:** Every test scenario can be set up with the listed fixtures. New shared fixtures are flagged for addition to test infrastructure.

### Section 4: Acceptance Test Mapping

- **What it captures:** Explicit mapping from acceptance criteria to test names.
- **How to populate:** For each AC-N from the feature requirements, list the test(s) that verify it and the current status (Pending, Written, Passing). This is the traceability link between requirements and tests. If an acceptance criterion cannot be mapped to a test, flag it: "AC-5 requires manual verification (visual inspection of market data feed). No automated test possible. Recommend adding to the manual test checklist."
- **Completeness check:** Every acceptance criterion has at least one test. No criterion is unmapped.

## 5. Quality Criteria

- [ ] Every module in the feature implementation has test scope defined
- [ ] Every rule from feature requirements has at least one test scenario
- [ ] Every edge case from feature requirements has a test scenario
- [ ] Every acceptance criterion maps to at least one test
- [ ] Test names are descriptive and follow coding conventions
- [ ] Fixtures are identified — existing ones referenced, new ones defined
- [ ] At least one integration test covers the end-to-end feature flow

## 6. Common Pitfalls

- **Testing only the happy path:** Edge cases and error paths are where bugs hide. Ensure at minimum equal coverage for edge cases as for happy paths.
- **Duplicating module-level tests:** Module test designs cover generic module behavior. Feature test designs cover feature-specific scenarios. Don't duplicate — reference the module tests and add only feature-specific scenarios.
- **Unmapped acceptance criteria:** If an acceptance criterion doesn't map to a test, it's either untestable (document why) or the test is missing (add it).
- **Vague test descriptions:** "Test matching" is not a scenario. "Submit a BUY market order against a book with three resting SELL limit orders at different prices — verify fills are produced at each resting price in price-time order" is.
- **Missing integration tests:** Unit tests verify components in isolation. Without integration tests, you don't know they work together. Every feature needs at least one integration test.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Code generation agents | Test class and method definitions | Section 2 |
| Traceability agent | Acceptance criterion to test mapping | Section 4 |
| Implementation planning agent | Test tasks for scheduling | Sections 1, 2 |
| Test infrastructure agent | New shared fixtures to add | Section 3 |
| CI pipeline | Test categories for stage separation | Section 1 |
