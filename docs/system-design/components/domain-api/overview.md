# Domain API (market-api) — Overview

> Responsibilities, boundaries, and interfaces for the Domain API.

---

## 1. Responsibility

Pure interface and data module. No business logic. No I/O. All other modules depend on this module; it depends on nothing else.

## 2. Interfaces

### Provided

| Interface | Description |
|-----------|-------------|
| `Transport<C,E>` | Interface that all inter-layer communication must use |
| `Codec<C,E>` | Interface for encoding/decoding commands and events |
| `MatchingEngine` | Interface implemented by the CLOB engine |
| `MatchingCommand` | Command message type for the matching layer |
| `MatchingEvent` | Event message type from the matching layer |
| `OrderContext` | Record holding session-layer order state |
| Domain enumerations | Shared enumerations used across all modules |

### Consumed

| Interface | Provider | Description |
|-----------|----------|-------------|
| (none) | — | This module has no dependencies |

## 3. Boundaries

- **Owns:** All shared domain types, interfaces (`Transport`, `Codec`, `MatchingEngine`), message types (`MatchingCommand`, `MatchingEvent`), `OrderContext` record, and domain enumerations
- **Does not own:** Any business logic, I/O operations, or framework annotations

## 4. Internal Structure

<!-- No sub-components; this module is a flat set of interfaces, records, and enumerations. -->

See [../../system/api-contracts.md](../../system/api-contracts.md) for the full field tables of `MatchingCommand`, `MatchingEvent`, `PriceReference`, and `BookChanged` events.

## 5. Key Invariants

- This module must remain annotation-free and dependency-free (no Spring, no QuickFIX/J, no SBE, no Agrona)
- Any addition to this module implicitly propagates to all seven other modules

## 6. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| (none) | — | This module is dependency-free by design |

---

**Key Classes:** See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-api) for class names.
