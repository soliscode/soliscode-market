# Decision 001 — Layer Decoupling

> **Changed by [ADR 054](054-shard-log-only-truth.md), step 2 (T-0520, built).** On a matching cluster, a new order's log entry carries the order as the client sent it beside the matching command ([ADR 041](041-aeron-cluster-matching.md), "The client block in the log entry"). The command, and what the matching layer knows, are unchanged. Where session data lives changes with step 3 (T-0513): until then the session layer keeps its order-context store as described here.

## Decision

Every boundary between layers is crossed exclusively through a `Transport<Command, Event>` interface. No layer has a compile-time dependency on any other layer's internals.

## Consequences

- The session layer knows only domain commands and events; it has no knowledge of matching logic.
- The matching layer knows only domain objects and prices; it has no protocol or networking dependency.
- Market data and audit layers are consumers of events only; they cannot affect the matching hot path.
- A future risk layer would insert between session and matching as a `Transport` interceptor, requiring no changes to either existing layer.
- Matching commands contain only matching-critical fields (164 bytes SBE, with their audit enrichment); all session-level data (client order identity, session identifiers, text) is retained by the session layer in a local order-context store keyed on internal order identity. Account is encoded as an integer ID in the command; the string-to-integer mapping is maintained by the `AccountRegistry` in the session layer.
- **The client block (T-0520).** `Transport` also takes a new order's command with its client block, and a suspended order's block alone (`send(command, block)`, `sendSuspended`). The block is the order as the session layer accepted it: its numbers, and its `ClOrdID`, account, expiry date, sender and `ExecInst` as sent (`ClientBlock` in `market-api`). A matching cluster's transport puts it in the order's log entry; every other transport drops it, as its default does. The matching layer never sees it: the cluster's service copies and decodes the command alone.

## Rationale

Strict layer decoupling makes each layer independently testable and independently deployable. The minimal matching payload reduces wire bandwidth, serialisation cost, and matching-layer concerns. The session layer owns the identity mapping needed to reconstruct protocol responses without the matching layer ever knowing about the external protocol.

## Implementation

- Maven module structure enforces compile-time isolation: `market-session` and `market-matching` depend only on `market-api` and never reference each other or any transport/codec implementation.
- Transport and codec implementations are injected by `market-app` at startup via dependency injection.
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for module names and class locations.
