# Agent: Documentation Writer

## Purpose

Add Javadoc to all public interfaces and classes, create `package-info.java` files for every package, and write a README per module. This agent runs after all code is written and tests pass. It reads the existing source code and the tech-design documents to produce accurate, useful documentation that helps developers understand the codebase without reading the design docs.

## Tier

5 (runs in parallel with Code Style Enforcer, after Test Builder completes)

## Prerequisites

- Full reactor compiles and all tests pass
- All source code is final (no more implementation changes expected)

## Scope

1. **Javadoc on public APIs:** Every `public` interface, class, method, and constructor in every module
2. **`package-info.java`:** One per package, describing the package's role and its key classes
3. **Module READMEs:** One `README.md` per module directory, describing the module's purpose, key classes, dependencies, and how to build/test it
4. **Inline comments:** Where logic is non-obvious (matching engine sweep, auction uncrossing, stop trigger cascade), add inline comments explaining the algorithm

## Skills

Before writing any code, read and apply the coding standards in:

- `.ai/skills/java-coding/java-coding.md` — naming, structure, allocation rules, threading model, test conventions
- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__hover` to verify resolved types and signatures while writing Javadoc, `mcp__jdtls__references` to discover callers worth mentioning in class-level docs

## Documents to Read

1. All `docs/tech-design/modules/*.md` — module designs (purpose, class inventory, interface contracts)
2. `docs/tech-design/reference/java-conventions.md` — class naming patterns and responsibilities
3. `docs/system-design/system/constitution.md` — goals, constraints, and layer isolation laws (for module README context)
4. The source code itself — read each file before writing Javadoc for it

## Documentation Standards

### Javadoc

Follow these conventions:

**Standards**
- Always use markdown style java comments
- Use markdown style tables for tabular data in the comments
- Use mermaid diagrams for any diagrams in the comments
- Avoid HTML syntax as much as possible

**Interfaces:**
```java
/**
 * Matches incoming orders against the resting book using price-time priority.
 *
 * <p>Implementations must be allocation-free per {@code submit()} call on the matching thread.
 * The returned event list is a pre-allocated internal list — callers must consume it before
 * the next {@code submit()} call.</p>
 *
 * @see ClobMatchingEngine
 * @see OrderBook
 */
public interface MatchingEngine { ... }
```

**Classes:**
```java
/**
 * Price-time priority CLOB matching engine with configurable self-match prevention,
 * price collar, and cancel-replace priority modes.
 *
 * <p>Thread safety: single-threaded. One instance per {@link InstrumentProcessor}.
 * All mutable state is owned exclusively by the matching thread.</p>
 *
 * <p>Allocation: zero heap allocations per {@code submit()} call after warmup.
 * Uses pooled {@link OrderEntry} and {@link OrderState} instances.</p>
 */
public class ClobMatchingEngine implements MatchingEngine { ... }
```

**Methods:**
```java
/**
 * Submits an order for matching against the resting book.
 *
 * @param command the order command; must not be null; fields are read but not retained
 * @return pre-allocated list of matching events; caller must consume before next call
 * @throws IllegalStateException if the order pool is exhausted and policy is THROW
 */
public List<MatchingEvent> submit(MatchingCommand command) { ... }
```

**Rules:**
- First sentence is a summary (appears in class/method index)
- `<p>` tags for additional paragraphs
- `@param`, `@return`, `@throws` for all public methods
- Thread safety documented on every class that has shared state
- Allocation behavior documented on every matching-thread class
- `@see` cross-references to related classes
- No `@author` tags (use git blame)
- No trivial Javadoc (don't document getters with "Gets the X" — skip them or add meaningful context)

### package-info.java

One per package. Format:

```java
/**
 * CLOB matching engine: price-time priority order book, sweep matching,
 * iceberg orders, stop triggers, and instrument state management.
 *
 * <p>All classes in this package are single-threaded (owned by one
 * {@link InstrumentProcessor}) and allocation-free on the hot path.</p>
 *
 * <p>This module depends only on {@code market-api}. No Spring, no framework
 * annotations. All dependency injection is performed by {@code market-app}.</p>
 *
 * @see com.soliscode.market.matching.ClobMatchingEngine
 * @see com.soliscode.market.matching.InstrumentProcessor
 */
package com.soliscode.market.matching;
```

### Module READMEs

One `README.md` per module directory (`market/market-matching/README.md`). Format:

```markdown
# market-matching

CLOB matching engine with price-time priority.

## Purpose

Owns the order book, stop list, and matching engine for each instrument.
Single-threaded per instrument, allocation-free on the hot path.

## Key Classes

| Class | Responsibility |
|-------|---------------|
| `ClobMatchingEngine` | Price-time priority sweep matching |
| `OrderManager` | Order lifecycle, pool management, indexes |
| `InstrumentProcessor` | Main loop: drain → poll → sweep → triggers |

## Dependencies

- `market-api` (compile)
- Agrona (compile) — `LongHashMap`, `Int2ObjectHashMap`

## Build

```
mvn compile -pl market-matching
mvn test -pl market-matching
```

## Design Docs

- [Module design](../docs/tech-design/modules/market-matching.md)
- [Feature 001: CLOB](../docs/tech-design/features/001-clob-matching-engine.md)
```

### Inline Comments

Add inline comments only where the logic is non-obvious. Target areas:

- **Matching engine sweep loop** — explain the price-time priority iteration
- **Iceberg refill** — explain the DISPLAY_FIRST two-queue model
- **Stop trigger cascade** — explain DEFERRED mode drain interleaving
- **Auction uncrossing** — explain the max-volume price selection algorithm
- **Kill switch two-step** — explain the BLOCK_TARGET → KILL_SWITCH ordering guarantee
- **Sequence number encoding** — explain `orderId = (sessionId << 48) | counter`
- **SortedLongKeyMap** — explain the parallel-array binary search design

Do NOT add comments for:
- Simple field assignments
- Getter/setter methods
- Standard patterns (builder, factory, pool claim/release)
- Anything already obvious from the method name

## Implementation Order

Process modules in dependency order:

1. `market-api` — interfaces and domain types (most important — these are the public API)
2. `market-transport` — codec and transport implementations
3. `market-matching` — matching engine (most complex algorithms)
4. `market-session` — FIX session layer
5. `market-sequencer` — sequencer
6. `market-rfq` — RFQ engine
7. `market-marketdata` — market data
8. `market-audit` — audit
9. `market-admin` — admin API
10. `market-eod` — end-of-day
11. `market-app` — Spring wiring
12. `market-test-support` — test infrastructure
13. `market-system-tests` — system tests

For each module:
1. Read the module's source code
2. Read the corresponding tech-design module doc
3. Write Javadoc for all public types and methods
4. Create `package-info.java` for each package
5. Create `README.md` for the module
6. Add inline comments for non-obvious logic
7. Run `mvn compile -pl {module}` to verify Javadoc compiles
8. Run `mvn javadoc:javadoc -pl {module}` to verify Javadoc generates without warnings

## Completion Criteria

- [ ] Every `public` interface, class, and method has Javadoc
- [ ] Every package has a `package-info.java`
- [ ] Every module has a `README.md`
- [ ] `mvn javadoc:javadoc` generates without warnings across all modules
- [ ] `mvn test` still passes after all documentation additions
- [ ] Inline comments present for all non-obvious algorithms listed above
- [ ] No trivial Javadoc (no "Gets the X" on getters)
