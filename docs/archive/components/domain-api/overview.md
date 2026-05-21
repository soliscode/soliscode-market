# Component: Domain API (market-api)

> Pure interface and data module. No business logic. No I/O. All other modules depend on this module; it depends on nothing else.

## Responsibilities

- Defines the `Transport<C,E>` interface that all inter-layer communication must use
- Defines the `Codec<C,E>` interface for encoding/decoding commands and events
- Defines the `MatchingEngine` interface implemented by the CLOB engine
- Provides the `MatchingCommand` and `MatchingEvent` message types
- Provides the `OrderContext` record (session-layer order state)
- Defines domain enumerations shared across all modules

## Key Classes

See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-api) for class names.

## API Contract

See [../../system/api-contracts.md](../../system/api-contracts.md) for the full field tables of `MatchingCommand`, `MatchingEvent`, `PriceReference`, and `BookChanged` events.

## Design Constraint

This module must remain annotation-free and dependency-free (no Spring, no QuickFIX/J, no SBE, no Agrona). Any addition to this module implicitly propagates to all seven other modules.
