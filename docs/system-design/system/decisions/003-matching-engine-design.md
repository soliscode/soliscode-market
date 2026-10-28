# Decision 003 — Matching Engine Design

## Decision

Four matching-specific design choices:

1. **Price representation:** Prices are stored as 64-bit signed integers scaled by 10,000 (e.g. $1.23 = 12300). ADR 046 changed the scale to 10⁹ ($1.23 = 1,230,000,000). No floating-point arithmetic is used in the matching layer.
2. **Stop activation:** Last trade price crosses the stop trigger price.
3. **GC avoidance:** Object pools and pre-allocated data structures on the hot path; non-critical work offloaded to separate threads.
4. **Crossed-book guard:** An invariant check runs after every `submit()` call and throws immediately if a crossed state is detected.

## Consequences

- All price arithmetic uses integer operations; there is no floating-point rounding error.
- The price-level data structures use the scaled integer directly as the sort key (bid side uses key inversion: `Long.MAX_VALUE - price` for descending order; ask side uses raw price for ascending order).
- Stop orders are re-submitted as market or limit orders when the last trade price crosses their trigger, potentially cascading into further fills (handled on the same thread, direct call — no queue hop).
- The hot path (inbound queue → matching → outbound queue) does not allocate per-order heap objects. Lists, queues, and maps used by the engine are pre-populated from pools at startup.
- A crossed-book invariant violation is a programming error; the system fails fast rather than producing incorrect fills.

## Rationale

Fixed-point arithmetic eliminates the class of bugs caused by floating-point accumulation errors in financial calculations. Last-trade activation is the conventional stop trigger definition used by all major exchanges. GC pause elimination is a primary requirement (N-03, N-04); pre-allocation is the most reliable technique. Fail-fast on invariant violation makes bugs visible immediately in testing.

## Implementation

- Bid side: `SortedLongKeyMap<ArrayDeque<OrderEntry>>` with key = `Long.MAX_VALUE - price`
- Ask side: `SortedLongKeyMap<ArrayDeque<OrderEntry>>` with key = price
- Stop list: indexed by trigger price, checked after every fill
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for class names and data structure choices.
