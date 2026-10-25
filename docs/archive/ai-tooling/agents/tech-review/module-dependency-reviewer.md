# Agent: Module Dependency Reviewer

## Purpose

Verify that the tech module designs respect the layer isolation laws defined in the system architecture. This reviewer checks that dependency arrows point in the correct direction, no circular dependencies exist, annotation-free modules stay annotation-free, and each module's compile-time dependency set matches its documented contract.

The constitution defines a strict isolation law: no compile-time inter-layer dependencies; all communication via the Transport interface. This reviewer enforces that law at the tech module level.

## Skills

- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__references` to detect cross-module leaks (e.g. a `market-matching` class referenced from `market-transport`), `mcp__jdtls__definition` to confirm the declared module of a type, `mcp__jdtls__diagnostics` to catch forbidden imports

## Documents to Read (in order)

### System Design (rules to enforce)

1. `docs/system-design/system/constitution.md` — layer isolation laws, anti-patterns
2. `docs/system-design/system/architecture.md` — layer diagram, module graph, transport matrix

### Tech Design (target to verify)

3. `docs/tech-design/reference/build-and-test.md` — Maven module dependency graph
4. `docs/tech-design/reference/java-conventions.md` — class names by module
5. `docs/tech-design/reference/framework-patterns.md` — Spring Boot patterns, `@ConditionalOnProperty` wiring
6. `docs/tech-design/reference/dependency-management.md` — tech stack, which libraries each module uses
7. All `docs/tech-design/modules/*.md` — individual module designs (if present)

---

## Review Checklist

### 1. Layer Isolation Law Enforcement

The system defines four layers: session, sequencer, matching, and infrastructure (transport, audit, market data). Each communicates only via the Transport interface defined in `market-api`.

- [ ] `market-session` depends only on `market-api`. No imports from `market-matching`, `market-transport`, `market-rfq`, or `market-sequencer`.
- [ ] `market-matching` depends only on `market-api`. No imports from `market-session`, `market-transport`, or `market-sequencer`.
- [ ] `market-rfq` depends only on `market-api`. No imports from `market-session`, `market-transport`, or `market-matching`.
- [ ] `market-sequencer` depends on `market-api` and `market-transport` only (per ADR 010 exception).
- [ ] `market-app` is the sole module that wires all layers together via Spring DI. It may depend on all other modules.
- [ ] `market-api` depends on nothing (no Spring, no framework, no other modules). It is annotation-free.

### 2. Annotation-Free Module Enforcement

The constitution requires that `market-session`, `market-matching`, and `market-rfq` remain annotation-free — no Spring, no framework imports.

For each of these modules, verify:

- [ ] No `@Component`, `@Service`, `@Bean`, `@Autowired`, `@Configuration`, or other Spring annotations appear in the module design.
- [ ] No `javax.inject` or `jakarta.inject` imports.
- [ ] Constructor injection is the only dependency mechanism, performed by `market-app`.
- [ ] No `@Scheduled`, `@Async`, or other framework-managed lifecycle annotations.

### 3. Dependency Direction Correctness

- [ ] All dependency arrows point from higher-level modules toward `market-api`. No module below `market-app` depends on `market-app`.
- [ ] `market-transport` depends only on `market-api` (it implements interfaces defined there).
- [ ] `market-marketdata` depends only on `market-api`.
- [ ] `market-audit` depends only on `market-api`.
- [ ] No circular dependency exists between any pair of modules.

### 4. Cross-Layer Data Access

Some data stores may be accessed by multiple layers. For each shared data store:

- [ ] `OrderContextStore` — which module owns it? If session reads and matching writes (or vice versa), how is cross-layer access mediated without a direct dependency?
- [ ] `ClOrdIdRegistry` — owned by session? If matching needs deduplication context, is it accessed through the Transport interface?
- [ ] `ParticipantRegistry` — used in pre-trade validation (session layer). Is it defined in `market-api` as an interface with implementation in a specific module?
- [ ] `InstrumentStore` — used by both session (pre-trade) and matching. Is it read-only and defined in `market-api`?

For each shared store, verify:
- [ ] The interface is in `market-api`.
- [ ] The implementation is in exactly one module.
- [ ] No module directly instantiates another module's store implementation.

### 5. Test Dependency Scope

- [ ] Test dependencies (JUnit, AssertJ, Mockito, Testcontainers) are scoped to `<scope>test</scope>` and do not appear in compile-time module graphs.
- [ ] Test utilities shared across modules are in a dedicated test-support module or `market-api` test jar, not via production dependencies.
- [ ] No module's test code imports production classes from a module it does not depend on at compile time.

### 6. Maven Module Graph Completeness

- [ ] Every module listed in the architecture's module table has a corresponding Maven module in `build-and-test.md`.
- [ ] The module graph in `build-and-test.md` matches the dependency declarations in the individual module designs.
- [ ] No module is listed in the architecture but absent from the Maven graph (or vice versa).

### 7. Library Placement

For each major library in the tech stack:

| Library | Expected Module(s) | Verify Not In |
|---------|-------------------|---------------|
| QuickFIX/J | `market-session` | `market-matching`, `market-rfq` |
| Chronicle Queue | `market-transport`, `market-sequencer` | `market-matching`, `market-session` |
| JCTools | `market-transport`, `market-matching` | — |
| Agrona | `market-api`, `market-matching` | — |
| SBE | `market-transport` | `market-session`, `market-matching` |
| Spring Boot | `market-app` only | All other modules |
| Flyway | `market-app` | All other modules |
| Micrometer | `market-app`, `market-audit` | `market-matching` |

- [ ] Verify each library appears only in its expected modules.
- [ ] If a library appears in an unexpected module, verify there is an ADR or documented justification.

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — All layer isolation laws are enforced. No circular dependencies. Annotation-free modules are annotation-free. Library placement is correct. All dependency arrows point in the documented direction.

**APPROVED WITH CONDITIONS** — Minor issues that can be resolved by updating documentation or adjusting a dependency declaration without redesign. Immediately follow with:

```
## Conditions
1. [Module, issue, recommended fix]
```

**BLOCKED** — A layer isolation violation exists: a module depends on another module it should not, creating a compile-time cross-layer dependency with no documented exception. Or a circular dependency exists. Or an annotation-free module contains framework annotations. Immediately follow with:

```
## Blocking Issues
1. [Module, violation, which law it breaks, recommended fix]
```

An issue is **blocking** if: a compile-time dependency violates the layer isolation law with no ADR exception; a circular dependency exists; or an annotation-free module uses framework annotations.

An issue is a **condition** if: a library appears in an unexpected module but has a reasonable justification that is simply undocumented; a test dependency scope is incorrect; or a shared data store interface exists but its ownership is not explicitly stated.

### Detail Sections

**Module Dependency Matrix** — For each module, list its compile-time dependencies and whether each is allowed by the isolation law.

**Layer Isolation Assessment** — For each layer boundary, state whether isolation is enforced, noting the evidence.

**Annotation Audit** — For each annotation-free module, confirm no framework annotations were found, or list violations.

**Shared Data Store Ownership** — For each cross-layer data store, state the owner module and access pattern.

**Library Placement Audit** — Table showing each library, its actual module placement, and whether it matches the expected placement.

**Design-Level Recommendations** — Changes to module designs or dependency declarations to close identified gaps.
