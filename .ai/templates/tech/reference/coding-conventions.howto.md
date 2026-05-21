# HOWTO: Coding Conventions

> Guide for the agent responsible for populating [coding-conventions.md](coding-conventions.md).

---

## 1. Purpose

Defines the language-specific patterns, naming rules, data structure choices, and style conventions that all code in the project must follow. This ensures consistency across modules and agents generating code.

**Consumers:** All code generation agents use this as the authoritative style guide. Module design agents reference it for class and method naming. The tech synthesis agent checks generated code against these conventions. Human reviewers use it to evaluate code quality.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Tech stack | `tech/reference/tech-stack.md` | Language and framework determine convention options |
| Domain model | `system/domain-model.md` | Entity and message names to map to class/method names |
| Glossary | `system/glossary.md` | Canonical term spelling for naming |
| Quality requirements | `system/quality-requirements.md` | NFRs that constrain conventions (e.g., allocation-free implies specific data structure choices) |
| Building block view | `system/building-block-view.md` | Module structure for class organization |
| Human designer | Conversation | Style preferences |

## 3. Process

1. **Start from the language ecosystem defaults.** Every language has community conventions (Java: Oracle conventions, Rust: rustfmt defaults, Go: gofmt). Use these as the baseline — deviations need justification.
2. **Derive naming from the domain model.** Map domain entities to class names, domain operations to method names. Use the glossary for canonical spelling.
3. **Propose data structure conventions.** For performance-critical paths, propose specific structures with rationale. For standard paths, use language defaults.
4. **Draft error handling conventions.** Derive from the quality requirements and the hot-path constraints.
5. **Present style choices to the human.** For conventions where the ecosystem has competing standards, present options with your recommendation.

**When to involve the human designer:** Most conventions follow from the language ecosystem — propose the standard and move on. Only involve the human for genuinely debatable style choices. Never ask "What naming convention should we use?" — propose the ecosystem default and ask if they want to deviate.

**How to present decisions:** "For Java, the standard naming conventions are PascalCase for classes, camelCase for methods, and UPPER_SNAKE for constants. These are universally accepted in the Java ecosystem. I recommend following these without modification. The only project-specific question is whether to use a base package of `com.soliscode.market` or `com.soliscode.exchange` — I recommend `com.soliscode.market` to match the project name. Any preferences?"

## 4. Section-by-Section Guidance

### Section 1: Naming Conventions

- **What it captures:** Naming rules for classes, methods, constants, packages/modules.
- **How to populate:** Start with the language ecosystem default. For each element type, state the convention and give a project-specific example from the domain model. When the domain model uses terms that don't map cleanly to the language convention, resolve it: "The domain model uses 'OrderBook' (two words). In Java PascalCase, this maps directly to `OrderBook`. The camelCase accessor would be `getOrderBook()`. No ambiguity here."
- **Completeness check:** Every code element type has a convention. Every convention has an example from the project domain.

### Section 2: Class Organization by Module

- **What it captures:** Mapping of logical components to concrete class names and module locations.
- **How to populate:** Derive from the building block view and domain model. For each module, list the key classes with their responsibilities. Use naming that reflects the domain: an Order entity in the matching module becomes `Order` in the `com.soliscode.market.matching` package. When multiple naming approaches exist, recommend one: "The matching engine class could be `MatchingEngine`, `ClobEngine`, or `OrderMatcher`. I recommend `MatchingEngine` because it matches the building block name and is immediately clear. Most exchange codebases use this name."
- **Completeness check:** Every module from the building block view has at least one class listed. Class names follow the naming conventions from Section 1.

### Section 3: Data Structure Conventions

- **What it captures:** Which data structures to use for common use cases, with rationale.
- **How to populate:** Focus on performance-critical choices. For each use case, state the structure and why it was chosen over alternatives. When allocation-free constraints apply, be specific: "Price-level map: Use a primitive-key sorted map (e.g., `Long2ObjectSortedMap` from Eclipse Collections) instead of `TreeMap<Long, ...>` to avoid boxing and entry allocation on the hot path." For non-critical paths, state "use standard library collections."
- **Completeness check:** Every data structure referenced in module designs has a convention entry. Hot-path structures have allocation justification.

### Section 4: Error Handling

- **What it captures:** Error handling conventions by context (hot path vs. cold path, internal vs. boundary).
- **How to populate:** Derive from the quality requirements. Common patterns: "Unchecked exceptions for programming errors, return codes on the hot path, checked exceptions at system boundaries." When the ecosystem offers multiple approaches, recommend: "Java offers checked exceptions, unchecked exceptions, and return codes. For a low-latency matching engine, I recommend return codes (enum results) on the hot path to avoid exception allocation, and unchecked exceptions for programming errors that should crash the process. This is the approach LMAX uses."
- **Completeness check:** Hot path and cold path handling are both specified. The convention is consistent with the error model cross-cutting document.

### Section 5: Code Style

- **What it captures:** Formatting rules, import conventions, line length, etc.
- **How to populate:** Use the language's standard formatter configuration (e.g., `google-java-format` for Java, `rustfmt` for Rust). Only document deviations. When style is enforced by a tool, name the tool: "Style enforced by google-java-format. No manual overrides allowed." For rules not covered by the formatter, propose the most common convention: "No wildcard imports — list each import explicitly. This is the default in IntelliJ and avoids ambiguity."
- **Completeness check:** A formatter or linter is identified. Any rules not enforceable by the tool are explicitly stated.

### Section 6: Documentation Standards

- **What it captures:** When and how to document code (Javadoc, comments, README).
- **How to populate:** Propose a standard based on the ecosystem. Common pattern: "Public API methods require documentation. Internal methods: document only when the logic is non-obvious. No comments that restate the code." When the project has specific documentation needs (e.g., performance contracts on hot-path methods), include them: "Hot-path methods must document their allocation behavior: '@implNote This method does not allocate.'"
- **Completeness check:** Rules cover public API, internal code, and comments. The standard is specific enough that two developers would make the same documentation decisions.

## 5. Quality Criteria

- [ ] Every code element type has a naming convention with a project-specific example
- [ ] Key classes for every module are listed with responsibilities
- [ ] Data structure choices are justified for performance-critical paths
- [ ] Error handling conventions distinguish hot path from cold path
- [ ] A formatter/linter is identified for style enforcement
- [ ] Documentation standards are specific and actionable
- [ ] All conventions are consistent with the tech stack

## 6. Common Pitfalls

- **Reinventing conventions:** Don't create novel naming or style rules when the language ecosystem has perfectly good defaults. Deviations confuse developers and make tooling harder.
- **Missing hot-path data structures:** Generic "use HashMap" advice ignores allocation constraints. Be specific about which structures are used where and why.
- **Inconsistent naming with the domain model:** If the domain model calls it "OrderBook" and the code calls it "Book" or "LOB", that's a consistency violation. Use glossary terms.
- **Over-documenting:** "Document every method" leads to noise. Focus documentation requirements on public APIs and non-obvious logic.
- **Forgetting generated code conventions:** If the project uses code generation (e.g., SBE), document how generated code interacts with hand-written code — naming patterns, package placement, import rules.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Module design agents | Class and method naming for their designs | Sections 1, 2 |
| Code generation agents | Exact naming and style rules for generated code | All sections |
| Tech synthesis agent | Conventions to check against for consistency | All sections |
| Test infrastructure agent | Test class naming and organization conventions | Sections 1, 5 |
| Human reviewers | Style guide for code review | All sections |
