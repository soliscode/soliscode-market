# Decision 001 — Layer Decoupling

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the matching payload and where session data lives (step 2, T-0520). Until that merges, this ADR describes the venue as it is.

## Decision

Every boundary between layers is crossed exclusively through a `Transport<Command, Event>` interface. No layer has a compile-time dependency on any other layer's internals.

## Consequences

- The session layer knows only domain commands and events; it has no knowledge of matching logic.
- The matching layer knows only domain objects and prices; it has no protocol or networking dependency.
- Market data and audit layers are consumers of events only; they cannot affect the matching hot path.
- A future risk layer would insert between session and matching as a `Transport` interceptor, requiring no changes to either existing layer.
- Matching commands contain only matching-critical fields (~144 bytes SBE (~72 bytes matching-critical fields + ~72 bytes audit enrichment)); all session-level data (client order identity, session identifiers, text) is retained by the session layer in a local order-context store keyed on internal order identity. Account is encoded as an integer ID in the command; the string-to-integer mapping is maintained by the `AccountRegistry` in the session layer.

## Rationale

Strict layer decoupling makes each layer independently testable and independently deployable. The minimal matching payload reduces wire bandwidth, serialisation cost, and matching-layer concerns. The session layer owns the identity mapping needed to reconstruct protocol responses without the matching layer ever knowing about the external protocol.

## Implementation

- Maven module structure enforces compile-time isolation: `market-session` and `market-matching` depend only on `market-api` and never reference each other or any transport/codec implementation.
- Transport and codec implementations are injected by `market-app` at startup via dependency injection.
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for module names and class locations.
