# HOWTO: Module Design

> Guide for the agent responsible for populating [module-design.md](module-design.md).

---

## 1. Purpose

Defines the implementation design for a single module — its responsibility, public API (classes, interfaces, methods), internal package structure, dependencies, configuration, threading model, and allocation profile. This is where system-level domain concepts become concrete classes.

**Consumers:** Code generation agents use this to create class skeletons. The interface catalog agent extracts cross-module interfaces. The test design agent derives test scenarios from the public API. The traceability agent maps system-level building blocks to concrete module implementations.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Component overview | `system/components/{component}-overview.md` | Responsibilities and boundaries to realize |
| Component domain model | `system/components/{component}-domain-model.md` | Entities and state machines to map to classes |
| Building block view | `system/building-block-view.md` | Interfaces and dependency rules |
| Tech stack | `tech/reference/tech-stack.md` | Available libraries and frameworks |
| Coding conventions | `tech/reference/coding-conventions.md` | Naming and style rules |
| Quality requirements | `system/quality-requirements.md` | NFRs that constrain the design (latency, allocation) |
| Cross-cutting concerns | `tech/cross-cutting/*.md` | Threading model, serialization, error handling patterns |
| Human designer | Conversation | Design trade-off decisions |

## 3. Process

1. **Start from the component overview.** The module's responsibility is a direct realization of the component's responsibility. Copy and refine it, adding implementation-specific detail.
2. **Map domain entities to classes.** Each entity from the component domain model becomes a class. Use coding conventions for naming. Interfaces come from the building block view's provided/consumed interfaces.
3. **Design the public API.** List the interfaces and classes that other modules will depend on. For each, define key methods with parameters, return types, and pre/post conditions. Keep the API minimal — only expose what consumers need.
4. **Organize internal packages.** Group related classes into packages. Use `internal` sub-packages for implementation details that shouldn't be accessed by other modules.
5. **Declare dependencies.** List compile-time, runtime, and test dependencies. Verify each against the building block dependency rules.
6. **Document threading and allocation.** Derive from the concurrency cross-cutting document. State which operations are thread-safe, which are single-threaded, and which allocate.

**When to involve the human designer:** Most module designs follow directly from the system design. Involve the human when:
- Multiple class decompositions are viable and the choice affects the public API shape
- Threading ownership could be assigned differently with meaningful trade-offs
- A dependency is needed that isn't in the building block dependency rules

Never present a blank "how should I design this?" question. Propose a specific class structure and ask for confirmation.

**How to present decisions:** "For the matching module's public API, I propose two interfaces: `MatchingEngine` (the entry point for submitting commands) and `MatchingResult` (returned from processing). Internally, the engine delegates to `OrderBook` instances per instrument. This is the standard decomposition used by most CLOB engines — LMAX, for example, separates the engine entry point from per-instrument order books. An alternative would be a single `OrderBook` interface with the engine being a implementation detail, but that conflates the routing concern with the matching concern. I recommend the two-interface approach. Does this structure work?"

## 4. Section-by-Section Guidance

### Section 1: Responsibility

- **What it captures:** What this module does and where it sits in the module graph.
- **How to populate:** Start from the component overview's responsibility. Add implementation-specific detail: what framework is used, how the module is initialized, what its lifecycle is. Keep it to 2-3 sentences.
- **Completeness check:** A reader can determine what belongs in this module and what doesn't.

### Section 2: Public API

- **What it captures:** Interfaces, classes, and key methods that other modules depend on.
- **How to populate:** Derive interfaces from the building block view's provided interfaces. Derive classes from the component domain model's entities. For each method, specify parameters (with types from the coding conventions), return type, and pre/post conditions. When the API shape could go multiple ways, propose one: "The `MatchingEngine.submit()` method could accept a generic `Command` or specific command types (`NewOrder`, `CancelOrder`). I recommend a generic `Command` parameter with the command type encoded in the object — this keeps the API stable as new command types are added. Most matching engines use this approach."
- **Completeness check:** Every interface from the building block view that this module provides is listed. Methods cover the full command vocabulary for this module.

### Section 3: Internal Structure

- **What it captures:** Package layout and key internal classes.
- **How to populate:** Group classes by concern within the module. Common patterns: one package for the public API, one for internal implementation, one for configuration. When the module has distinct subsystems, propose sub-packages: "The matching module has three internal concerns: order book management, stop list management, and result publishing. I recommend three sub-packages under `internal/`: `orderbook`, `stoplist`, and `publisher`."
- **Completeness check:** Every class from Section 2 has a package assignment. Internal classes that support the public API are listed.

### Section 4: Dependencies

- **What it captures:** Compile-time, runtime, and test dependencies with justification.
- **How to populate:** Derive from the building block dependency rules and the tech stack. For each dependency, state the scope (compile/runtime/test) and why it's needed. Flag any dependency that isn't in the building block rules — it may indicate a design issue. When a dependency seems necessary but violates isolation rules, propose an alternative: "The matching module needs to publish results, which requires a Transport abstraction. Rather than depending on the transport module directly, I recommend depending on a `Transport` interface defined in the API module, with the concrete transport injected by the app module. This preserves layer isolation."
- **Completeness check:** Dependencies are consistent with the building block dependency rules. Every dependency has a justification. No forbidden dependencies exist.

### Section 5: Configuration

- **What it captures:** Configuration properties this module reads, with types, defaults, and descriptions.
- **How to populate:** Derive from the component overview's configuration needs and the assembly-and-config cross-cutting document. For each property, use a hierarchical key format (e.g., `market.matching.threads`). Propose sensible defaults based on comparable systems: "The number of matching threads defaults to the number of available processors. Most matching engines use 1 thread per instrument shard. I recommend defaulting to `Runtime.availableProcessors()` with a configurable override."
- **Completeness check:** Every configurable aspect of the module has a property. Every property has a default.

### Section 6: Threading Model

- **What it captures:** How this module interacts with threads.
- **How to populate:** Derive from the concurrency cross-cutting document. State which operations are thread-safe, which require single-thread access, and what thread ownership model applies. Be specific: "Each `OrderBook` instance is owned by a single `InstrumentProcessor` thread. No locking is used. The `MatchingEngine` dispatches commands to the correct thread via an SPSC queue." When the threading model could be designed differently, explain the choice: "Single-threaded-per-instrument is chosen over a global lock approach because it eliminates contention on the hot path. LMAX uses single-threaded processing for the same reason."
- **Completeness check:** Every public API method has its threading contract documented. Thread ownership boundaries are clear.

### Section 7: Allocation Profile

- **What it captures:** Which operations allocate and which don't, for performance-critical modules.
- **How to populate:** Only needed for modules on the hot path. For each key operation, state whether it allocates and how. Derive from the quality requirements (allocation-free hot path) and the concurrency cross-cutting document. When an operation must be allocation-free, document the technique: "Order submission: No allocation. The `MatchingCommand` is read from a pre-allocated ring buffer entry. The `OrderBook` uses object pools for `Order` instances." For cold-path modules, a simple "Normal allocation — no hot-path constraints" suffices.
- **Completeness check:** Every operation in performance-critical modules has an allocation entry. Allocation-free claims specify the mechanism.

## 5. Quality Criteria

- [ ] Responsibility clearly distinguishes this module's scope from other modules
- [ ] Every interface from the building block view that this module provides is in the public API
- [ ] Key methods have parameters, return types, and pre/post conditions
- [ ] Internal structure groups classes logically with clear package boundaries
- [ ] Dependencies are consistent with building block isolation rules
- [ ] Configuration properties have sensible defaults
- [ ] Threading model is explicit for every public API method
- [ ] Allocation profile is documented for hot-path modules
- [ ] Class names follow coding conventions

## 6. Common Pitfalls

- **Exposing too much in the public API:** Only expose what other modules need. Internal helpers, utility classes, and implementation details belong in `internal` packages.
- **Forbidden dependencies:** If the module design requires a dependency not allowed by the building block rules, redesign rather than add the dependency. Use interfaces and injection to invert the dependency.
- **Missing threading contracts:** "This class is thread-safe" without specifying which methods are safe and under what conditions is insufficient. Be specific.
- **Allocation claims without mechanisms:** Saying "no allocation" without explaining how (object pools, flyweights, pre-allocated buffers) is not verifiable. Name the technique.
- **Over-designing internal structure:** This is an tech design document, not code. Describe packages and key classes — don't specify every private method. Leave room for implementation flexibility.
- **Ignoring cross-cutting concerns:** The module's error handling, observability, and persistence approaches should be consistent with the cross-cutting documents. Reference them.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Code generation agents | Class skeletons with method signatures | Sections 2, 3 |
| Interface catalog agent | Cross-module interfaces and their contracts | Section 2 |
| Module test design agent | Public API and invariants to test | Sections 2, 6, 7 |
| Traceability agent | Module-to-building-block mapping | Sections 1, 2, 4 |
| Feature implementation agents | Module capabilities for feature design | Sections 2, 5, 6 |
