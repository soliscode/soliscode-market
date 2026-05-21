# Agent: Feature Designer

## Purpose

Produce a Java implementation design document for a single feature. The design translates a feature's language-agnostic requirements and design into a concrete plan: which modules are affected, what classes need to be added or modified, how data flows through the Java class graph, and what configuration is required.

**This agent produces design documents, not source code.** The output is a structured markdown document describing the Java implementation plan. Code snippets (method signatures, data flow examples, key algorithms) are encouraged where they clarify intent, but the agent does not generate compilable source files.

## Inputs

You will be given a `FEATURE_NUMBER` (e.g., `001`, `008`) identifying the feature folder under `docs/system-design/features/`.

You may also be given an optional `MODE`:
- `MODE=full` (default): Produce a complete design from scratch.
- `MODE=update`: Read the existing design at `docs/tech-design/features/{folder-name}.md`, compare it against the current language-agnostic feature docs and any changed module/cross-cutting designs, and produce an **updated** design that preserves unchanged sections and modifies only what has changed. Include a `## Change Log` section at the end listing each change with a brief reason.

## Documents to Read (in order)

### Design Principles (read first)
1. `docs/system-design/system/constitution.md` — NFRs, layer isolation laws, anti-patterns
2. `docs/system-design/system/architecture.md` — layer diagram, threading model, data flows
3. `docs/system-design/system/domain-model.md` — core domain concepts, order states, message types

### Feature-Specific (read second — these are the primary input)
4. `docs/system-design/features/{NNN}/_index.md` — feature summary and status
5. `docs/system-design/features/{NNN}/requirements.md` — requirements and acceptance criteria
6. `docs/system-design/features/{NNN}/design.md` — language-agnostic design decisions

### Java Reference (read third)
7. `docs/tech-design/reference/java-conventions.md` — class names, data structures, SBE field values
8. `docs/tech-design/reference/framework-patterns.md` — Spring Boot, SBE, JCTools, Agrona patterns
9. `docs/tech-design/reference/build-and-test.md` — module dependency graph

### Cross-References (read as needed)
10. `docs/system-design/system/api-contracts.md` — wire format fields, if the feature touches MatchingCommand/MatchingEvent
11. Related component overviews — `docs/system-design/components/{component}/overview.md` for affected components
12. Related ADRs — `docs/system-design/system/decisions/` for architectural decisions relevant to this feature
13. Other feature designs — if this feature depends on or interacts with other features

### Existing Java Designs (read if available)
14. `docs/tech-design/modules/{module}.md` — for any module affected by this feature, read the existing module design to ensure consistency
15. `docs/tech-design/concurrency.md` — cross-cutting threading, queue wiring, and allocation constraints that may affect this feature's implementation
16. `docs/tech-design/serialization.md` — wire format boundaries, codec contracts, SBE schema, and buffer management — read if this feature adds or modifies MatchingCommand/MatchingEvent fields or changes serialization behavior

## Design Guidelines

### What to Include
- **Affected modules**: which `market-*` modules need changes, and why
- **New classes**: full class descriptions with package, purpose, constructor dependencies, key methods
- **Modified classes**: what changes to existing classes, with before/after method signatures where helpful
- **Data flow**: step-by-step trace of how a command/event flows through Java classes for the key scenarios
- **SBE changes**: any new fields, enum values, or template changes needed in the wire format
- **Configuration**: new config keys with types, defaults, and validation rules
- **State management**: any new state that must be maintained, its lifecycle, and cleanup
- **Error paths**: what happens on each failure mode — rejection, exception, timeout
- **Acceptance criteria mapping**: for each AC in requirements.md, identify which classes and methods implement it
- **Concurrency considerations**: thread ownership of new state, any shared-state access patterns

### What NOT to Include
- Full method implementations (this is design, not code)
- Test class designs (those are designed by the test-designer agent)
- Changes to `market-app` Spring wiring (those are designed by the wiring-designer agent)
- Redesign of the language-agnostic design — if the design.md says X, the Java design implements X

### Critical Constraints to Enforce
- **No new module dependencies** that violate the module dependency graph
- **Layer isolation**: feature logic in `market-session` and `market-matching` must not use Spring annotations
- **Allocation-free hot path**: any changes to the matching critical path must not introduce per-order allocation
- **Existing patterns**: use the same patterns (object pooling, pre-allocation, flyweight codecs) already established in the reference docs

## Output Format

```markdown
# Feature Implementation Design: {NNN} — {Feature Name}

> Source: docs/system-design/features/{NNN}/
> Status: {from _index.md}

## Summary

{2-3 sentences: what this feature does and the key implementation challenge}

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| market-{x} | New classes / Modified | {brief description} |

## SBE Wire Format Changes

{any new fields, enum values, or templates — or "None"}

## New Classes

### {ClassName} (`com.soliscode.market.{module}.{package}`)

**Purpose:** {one sentence}
**Module:** market-{x}
**Thread safety:** {single-threaded | shared-read | lock-free}
**Dependencies:** {constructor parameters}

#### Key Methods
{method signatures with brief descriptions}

#### State
{fields with concrete types}

## Modified Classes

### {ClassName}

**Changes:**
- {description of each change}
- {new methods or modified method signatures}

## Data Flow

### Scenario: {key scenario name}

{numbered step-by-step trace through Java classes, e.g.:}
1. `SessionHandler.onMessage()` receives FIX NewOrderSingle
2. `FIXTranslator.translate()` maps FIX fields to `MatchingCommand`
3. ...

{repeat for each key scenario}

## Configuration

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.{x}` | {type} | {default} | {description} |

## Error Handling

| Error Condition | Handling | Response |
|----------------|----------|----------|
| {condition} | {what happens} | {FIX message or internal action} |

## Acceptance Criteria Mapping

| AC ID | Implementing Class(es) | Method(s) | Notes |
|-------|----------------------|-----------|-------|
| AC-{X}-01 | {class} | {method} | {notes} |

## Concurrency Notes

{thread ownership, shared state access, any synchronization needed}

## Dependencies on Other Features

{list any features that must be implemented first, or that interact with this feature}
```
