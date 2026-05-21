# Decision 002 — Matching Concurrency

## Decision

A fixed pool of matching threads processes orders. Each instrument is statically assigned to exactly one thread at startup. Lock-free queues connect the session layer to the matching layer.

## Consequences

- Each instrument's order book and stop list are single-threaded (no internal locking required).
- Multiple instruments may share one matching thread (static assignment), avoiding over-provisioning.
- The pool size is configurable; tuning it is a deployment concern, not a code change.
- The inbound path uses a multiple-producer, single-consumer (MPSC) queue — multiple session threads post commands to one matching thread.
- The outbound path uses per-session single-producer, single-consumer (SPSC) queues — one matching thread sends results to each session thread independently.
- Cancel/replace time-priority behaviour on modification is configurable (`RESET_ON_ANY_CHANGE` default; `PRESERVE_ON_DECREASE_ONLY` for exchange-convention behaviour).

## Rationale

Pinning instruments to single threads eliminates lock contention on the order book without requiring lock-free data structures for the book itself. Multiple instruments per thread avoids creating more threads than cores for markets with many instruments. Lock-free ring buffers at the queue boundaries eliminate synchronisation overhead between session and matching threads.

## Implementation

- Inbound queue: `JCTools MpscArrayQueue`
- Outbound queue: `JCTools SpscArrayQueue` (one per session)
- Assignment: `instrumentId % poolSize`
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for class names.
- See [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) for JCTools usage patterns.
