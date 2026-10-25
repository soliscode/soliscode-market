# HOWTO: Interface Catalog

> Guide for the agent responsible for populating [interface-catalog.md](interface-catalog.md).

---

## 1. Purpose

Provides the single source of truth for all interfaces shared between modules — their methods, contracts, threading requirements, and shared data types. This ensures independently designed modules integrate correctly at compile time and runtime.

**Consumers:** Module design agents reference this when designing their public APIs and consumed interfaces. Code generation agents create interface source files from this catalog. The traceability agent verifies every building block interface has a concrete realization. The tech synthesis agent checks for contract consistency across modules.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Building block view | `system/building-block-view.md` | Inter-block interfaces to realize |
| Component overviews | `system/components/*/component-overview.md` | Provided/consumed interface descriptions |
| Module designs | `tech/modules/*/module-design.md` | Public API classes and methods |
| Coding conventions | `tech/reference/coding-conventions.md` | Interface naming and method signature conventions |
| Concurrency | `tech/cross-cutting/concurrency.md` | Threading contracts for interface methods |
| Error model | `tech/cross-cutting/error-model.md` | Exception types for method signatures |
| Human designer | Conversation | Interface design trade-offs |

## 3. Process

1. **Inventory all cross-module interfaces.** Scan the building block view for every interface between components. Each becomes an entry in the catalog.
2. **Define method signatures.** For each interface, derive methods from the component overview's interface descriptions and the module design's public API. Include parameters, return types, exceptions, and descriptions.
3. **Specify contract rules.** For each interface, document threading requirements, allocation constraints, and behavioral contracts (e.g., "must not block for more than N microseconds").
4. **Catalog callback/listener interfaces.** Interfaces where the consumer provides the implementation and the provider invokes it (observer pattern). These have inverted ownership.
5. **List shared data types.** Types that cross module boundaries — DTOs, enums, value objects. These must be defined in a shared module (typically the API module).
6. **Build the dependency matrix.** For each module, list which interfaces it provides and which it consumes.

**When to involve the human designer:** Interface design decisions with significant trade-offs (e.g., synchronous vs. asynchronous callbacks, pull vs. push result delivery) need human confirmation. Always propose a specific design.

**How to present decisions:** "For the matching result delivery interface, the options are: (1) synchronous return — the caller submits a command and receives the result immediately. Simplest API, but couples the caller's thread to the matching thread. (2) Asynchronous callback — the caller submits a command and provides a listener; the matching engine invokes the listener on the matching thread. Decouples threads, but the listener must be thread-safe and non-blocking. (3) Result queue — the caller polls or subscribes to a result queue. Maximum decoupling, but adds queue management complexity. Most matching engines use option 2 (async callback) because it naturally fits the event-driven architecture and avoids queue polling. I recommend a `MatchingResultListener` callback interface invoked on the matching thread."

## 4. Section-by-Section Guidance

### Section 1: Interface Summary

- **What it captures:** Index table of all cross-module interfaces.
- **How to populate:** One row per interface: name, providing module, consuming module(s), one-line description. Derive from the building block view's interface list and module designs. This is a summary — detailed definitions follow in Section 2.
- **Completeness check:** Every interface from the building block view has an entry. No interface references a module not in the module graph.

### Section 2: Interface Definitions

- **What it captures:** Full definition of each interface — attributes, methods, and contract rules.
- **How to populate:** For each interface:
  - **Attributes:** Providing module, consuming module(s), package, threading contract.
  - **Methods:** Full method signature with parameter types, return type, exceptions, and description including pre/post conditions. Derive from the module design's public API.
  - **Contract rules:** Threading requirements, allocation constraints, blocking limits. Derive from the concurrency document. When a contract rule could go multiple ways, recommend: "The Transport.send() method could be non-blocking (return immediately, buffer internally) or blocking (wait until the message is sent). For the hot path, I recommend non-blocking with internal buffering — this keeps the matching thread from waiting on I/O. Most high-performance transports use non-blocking sends."
- **Completeness check:** Every interface has complete method signatures. Contract rules cover threading and allocation.

### Section 3: Callback / Listener Interfaces

- **What it captures:** Interfaces with inverted ownership — the consumer provides the implementation.
- **How to populate:** Common examples: result listeners, event handlers, lifecycle callbacks. For each, specify who defines it, who implements it, who invokes it, and on which thread. Threading is critical here — the invoker's thread determines what the implementation can do. When callback constraints are unclear, recommend based on the threading model: "The MatchingResultListener.onResult() is invoked on the matching thread. The implementation must not block, must not allocate, and must not throw. These constraints follow from the matching thread's allocation-free requirement. Most matching engines impose identical constraints on their result callbacks."
- **Completeness check:** Every observer/callback pattern in the architecture has an entry. Threading constraints are specified.

### Section 4: Shared Data Types

- **What it captures:** Types that cross module boundaries.
- **How to populate:** Identify enums, records, value objects, and DTOs that appear in interface method signatures. Each must be defined in a shared module (typically the API module). For each, specify kind (enum, record, value object), defining module, and consuming modules. When a type could be defined in multiple places, recommend the shared module: "The Side enum (BUY/SELL) is used by session, matching, and market data modules. It must be defined in the API module to avoid circular dependencies."
- **Completeness check:** Every type used in an interface method signature has an entry. All shared types are defined in a module that all consumers depend on.

### Section 5: Dependency Matrix

- **What it captures:** Which module provides/consumes which interfaces.
- **How to populate:** Derive from the interface summary. For each module, list the interfaces it provides and the interfaces it consumes. Verify consistency: if module A consumes interface X, the providing module for X must appear in module A's dependency list.
- **Completeness check:** Matrix is consistent with module design dependency sections. No module consumes an interface from a module it doesn't depend on.

## 5. Quality Criteria

- [ ] Every interface from the building block view has a catalog entry
- [ ] Method signatures include parameter types, return types, and exceptions
- [ ] Contract rules cover threading and allocation for every interface
- [ ] Callback interfaces specify which thread invokes them
- [ ] All shared data types are defined in a module that all consumers depend on
- [ ] Dependency matrix is consistent with module designs
- [ ] Interface naming follows coding conventions

## 6. Common Pitfalls

- **Missing contract rules:** An interface without threading and allocation contracts is underspecified. Every interface needs explicit behavioral rules.
- **Shared types in the wrong module:** If a shared type is defined in a module that not all consumers depend on, it creates a forbidden dependency. Always define shared types in the API module.
- **Callback interfaces without threading constraints:** If a callback is invoked on a hot-path thread, the implementation must know it can't block or allocate. Document this.
- **Inconsistent method signatures:** If the interface catalog says `submit(Command)` but the module design says `submit(MatchingCommand)`, downstream agents will be confused. Keep them synchronized.
- **Over-broad interfaces:** An interface with 20 methods is probably too broad. Split into focused interfaces (Interface Segregation Principle).

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Code generation agents | Interface source files | Sections 2, 3, 4 |
| Module design agents | Consumed interface contracts | Sections 2, 3 |
| Traceability agent | Building block to interface mapping | Sections 1, 5 |
| Tech synthesis agent | Consistency check across modules | Sections 2, 5 |
| Test infrastructure agent | Interfaces to create mock/stub implementations for | Sections 2, 3 |
