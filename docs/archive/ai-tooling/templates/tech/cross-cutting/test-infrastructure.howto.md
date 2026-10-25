# HOWTO: Test Infrastructure

> Guide for the agent responsible for populating [test-infrastructure.md](test-infrastructure.md).

---

## 1. Purpose

Defines the shared test utilities, fixtures, base classes, mock implementations, and conventions used across all modules. This ensures test code is consistent, reusable, and maintainable — preventing each module from reinventing test helpers.

**Consumers:** Module test design agents use these shared utilities in their test designs. Code generation agents create test classes following these conventions. The tech synthesis agent verifies test consistency across modules.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Module designs | `tech/modules/*/module-design.md` | Interfaces to create mock implementations for |
| Domain model | `system/domain-model.md` | Entities to create builders for |
| Tech stack | `tech/reference/tech-stack.md` | Test frameworks and assertion libraries |
| Coding conventions | `tech/reference/coding-conventions.md` | Test naming and style rules |
| Project layout | `tech/reference/project-layout.md` | Where shared test code lives |
| Concurrency | `tech/cross-cutting/concurrency.md` | Threading concerns for concurrency test helpers |
| Human designer | Conversation | Test philosophy, coverage expectations |

## 3. Process

1. **Define test module organization.** Determine where shared test code lives — a dedicated test-support module, or test scope in the API module.
2. **Design base test classes.** For common test patterns (e.g., setting up an order book with known state), create base classes that handle setup and teardown.
3. **Create builders and factories.** For every domain entity, create a test builder with sensible defaults. Builders should produce valid domain objects with one call.
4. **Design mock/stub implementations.** For every cross-module interface, create a test implementation that records interactions for assertion.
5. **Define test configuration.** Create a test profile/configuration that replaces production dependencies with test-friendly alternatives.
6. **Create assertion helpers.** For domain-specific assertions that appear in multiple tests, create fluent assertion helpers.
7. **Document conventions.** Test naming, tagging, and execution rules.

**When to involve the human designer:** Test infrastructure is largely derivable from module designs. Involve the human only for test philosophy decisions (e.g., how much property-based testing, whether to use a mocking framework or hand-written stubs).

**How to present decisions:** "For mock implementations, the options are: (1) Use a mocking framework (Mockito) — flexible, less code, but mocks can become over-specified and brittle. (2) Hand-written recording stubs — more code upfront, but simpler tests and easier debugging. (3) Hybrid — Mockito for simple interactions, hand-written stubs for complex interfaces. Most low-latency Java systems prefer hand-written stubs for core interfaces because they're more predictable and don't allocate in unexpected ways. Mockito is fine for cold-path tests. I recommend the hybrid approach."

## 4. Section-by-Section Guidance

### Section 1: Test Module Organization

- **What it captures:** Where shared test code lives in the module structure.
- **How to populate:** Common approaches: (1) shared test code in the API module's test scope — available to all modules since they all depend on API; (2) a dedicated `test-support` module — keeps test utilities out of production code. Recommend based on project size: "For a multi-module project with 9 modules, I recommend a dedicated `market-test-support` module. This keeps shared builders, stubs, and helpers in one place. The API module's test scope is too limited — it can only hold builders for API types, not for module-specific test utilities."
- **Completeness check:** The test module is in the module graph. Consumer modules are listed.

### Section 2: Base Test Classes

- **What it captures:** Reusable test base classes that handle common setup.
- **How to populate:** Identify test patterns that repeat across tests in a module. For each pattern, create a base class: `AbstractMatchingTest` sets up an order book with known instruments and submits orders via helper methods. Keep base classes focused — one concern per class. When multiple base classes exist, ensure they can compose: "I recommend small, focused base classes that tests can combine rather than a deep hierarchy. `OrderBookTestSupport` provides order book setup. `FIXMessageTestSupport` provides FIX message construction. A test that needs both extends one and delegates to the other."
- **Completeness check:** Every module with complex test setup has a base class. Base classes don't form deep inheritance hierarchies.

### Section 3: Builders and Factories

- **What it captures:** Test data builders for domain objects.
- **How to populate:** For each entity in the domain model, create a builder with sensible defaults that produces a valid instance. The defaults should represent the most common test case (e.g., a standard BUY limit order). Each builder should support method chaining for readable test setup. Derive defaults from the domain model: "OrderBuilder defaults: BUY side, 100 quantity, 10.00 price, DAY TimeInForce, auto-generated OrderId. These represent the simplest valid order. Tests override only the fields relevant to their scenario."
- **Completeness check:** Every entity and message type has a builder. Defaults produce valid instances. Builders support method chaining.

### Section 4: Mock / Stub Implementations

- **What it captures:** Test implementations of cross-module interfaces.
- **How to populate:** For each interface in the interface catalog that crosses module boundaries, create a test implementation. Common patterns: `RecordingTransport` captures sent messages for assertion, `FixedClock` returns a controllable timestamp, `StubInstrumentStore` returns pre-configured instruments. Name pattern: `Recording*` for stubs that capture interactions, `Fixed*` for stubs that return controllable values, `Stub*` for stubs that return canned data. When choosing between mock framework and hand-written: "For the Transport interface, a hand-written RecordingTransport is better than a Mockito mock because tests need to assert on the content of sent messages, not just that send() was called. RecordingTransport stores messages in a list, and tests assert on the list contents."
- **Completeness check:** Every cross-module interface has a test implementation. Recording stubs capture enough data for meaningful assertions.

### Section 5: Test Configuration

- **What it captures:** Test profiles and configuration that differ from production.
- **How to populate:** Define a test profile that replaces production dependencies with test-friendly alternatives. Common replacements: in-memory transport instead of network, in-memory storage instead of disk, fast timeouts instead of production timeouts. Derive from the assembly-and-config document's profile structure: "The `test` profile uses: InProcessTransport (no network), InMemoryCommandLog (no disk), FixedClock (no real time), 1ms timeouts (fast). This makes tests deterministic and fast."
- **Completeness check:** The test profile is defined. Every production dependency that affects test determinism or speed has a test-friendly replacement.

### Section 6: Assertion Helpers

- **What it captures:** Domain-specific assertion utilities.
- **How to populate:** Identify assertions that appear in multiple tests. Common candidates: asserting order book state (bid/ask prices, depth), asserting fill details (price, quantity, sides), asserting FIX message content (tag values). Create fluent assertion helpers: `OrderBookAssert.assertThat(book).hasBestBid(10.00).hasBestAsk(11.00).hasDepth(Side.BUY, 3)`. When the assertion library supports custom assertions, use it: "AssertJ supports custom assertion classes. I recommend AssertJ-style fluent assertions for domain objects."
- **Completeness check:** Assertions that appear in 3+ tests have a helper. Helpers are fluent and readable.

### Section 7: Conventions

- **What it captures:** Test naming, tagging, and execution rules.
- **How to populate:** Derive from coding conventions. Standard rules: test class suffix (`Test`), test method naming (descriptive, no `test` prefix with JUnit 5), integration test tagging (`@Tag("integration")`), no test-order dependency, no sleeping (use controllable clocks and latches). Present as settled: "These are standard JUnit 5 conventions. The only project-specific addition is the `@Tag` for test categorization, which allows running unit tests and integration tests separately in CI."
- **Completeness check:** Rules cover naming, tagging, ordering, and determinism. Rules are enforceable.

## 5. Quality Criteria

- [ ] Shared test code has a dedicated module or well-defined location
- [ ] Every domain entity has a test builder with sensible defaults
- [ ] Every cross-module interface has a test implementation
- [ ] Test profile replaces all non-deterministic production dependencies
- [ ] Assertion helpers exist for frequently-asserted domain concepts
- [ ] Conventions cover naming, tagging, and determinism requirements
- [ ] No test infrastructure duplicates production code

## 6. Common Pitfalls

- **Test utilities scattered across modules:** If each module has its own `OrderBuilder` with different defaults, tests become inconsistent. Centralize shared utilities.
- **Builders that produce invalid objects:** A builder with no defaults that requires every field to be set is not useful. Defaults should produce a valid instance.
- **Over-mocking:** Mocking everything makes tests brittle and tightly coupled to implementation. Use real objects when they're fast and deterministic.
- **Non-deterministic tests:** Tests that depend on real time, random data, or execution order are flaky. Use controllable clocks, deterministic data, and no ordering assumptions.
- **Missing assertion messages:** When an assertion fails, the error message should explain what was expected and what was found. Custom assertions should include descriptive messages.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Module test design agents | Available builders, stubs, and helpers | All sections |
| Code generation agents | Test class templates and conventions | Sections 2, 7 |
| Tech synthesis agent | Consistency verification for test patterns | Section 7 |
| CI pipeline | Test configuration and tagging for stage separation | Sections 5, 7 |
