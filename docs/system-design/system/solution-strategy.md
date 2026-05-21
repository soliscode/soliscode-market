# Electronic Market — Solution Strategy

> High-level approach and key trade-offs. For Java class names and implementation details, see [../../tech-design/reference/java-conventions.md](../../tech-design/reference/java-conventions.md) and [../../tech-design/reference/framework-patterns.md](../../tech-design/reference/framework-patterns.md).

---

## 1. Strategy Overview

The system is an electronic market built around event-driven, single-writer architecture with strict layer isolation. Every boundary between layers is crossed exclusively through a `Transport` interface or the sequencer log — business logic has no direct dependency on the transport implementation. Deployment topology is selected entirely by configuration; no code changes are required to move between topologies. The matching layer's critical path is allocation-free, pre-allocating all hot-path state so that no per-order heap allocation occurs during order processing.

The sequencer is the sole writer of the durable command log and assigns monotonic sequence numbers. The matching layer (primary and standby) reads from it exclusively via `SequencerLogTransport`. This single-writer design eliminates locking on the critical path while providing strong ordering and durability guarantees. Each instrument's `OrderBook` and `StopList` are owned by one `InstrumentProcessor` on a single thread — no locking needed.

## 2. Key Decisions

| Decision | Choice | Trade-off |
|----------|--------|-----------|
| Event-driven, single-writer architecture | Sequencer assigns monotonic sequence numbers; sole writer of command log; single-threaded, one instance per matching shard; no business logic — ordering, durability, and log ownership only | Strong ordering guarantees and simplified durability at the cost of a single-writer bottleneck per shard |
| Allocation-free hot path | Execution path (inbound queue → matching → outbound queue) must not allocate heap objects per order; all hot-path state pre-allocated | Lower, more predictable latency at the cost of increased complexity in memory management and pool sizing |
| Minimal matching payload | `MatchingCommand` carries only matching-critical fields (~56 bytes SBE); session context stays in `OrderContextStore` | Minimises data crossing the transport boundary; requires session-side context store for round-trip translation |
| Single-threaded per instrument | Each instrument's `OrderBook` and `StopList` are owned by one `InstrumentProcessor`; no locking needed | Eliminates contention at the cost of throughput being bounded per-instrument by a single thread |
| Pluggable transport and codec | Encoding is a separate concern from transport, governed by a `Codec` interface; codec and transport are independently configurable | Topology-agnostic business logic; same code runs in-process (dev), multi-process (staging), and multi-machine (prod) |
| Active-passive standby with warm handoff | In Topology B/C an active-passive standby matching process continuously tails the sequencer log; handoff is coordinated by a lease and does not require sequencer participation | Near-zero downtime failover at the cost of running a continuously warm standby process |
| Separate sequencer for RFQ | The RFQ engine runs on a dedicated FIX 4.4 port with its own sequencer log, independent of the order-entry port and matching sequencer | Independent scaling and failure domains for RFQ and order-entry flows |

## 3. Technology Alignment

| Concern | Approach |
|---------|----------|
| Communication between layers | Pluggable `Transport` interface; three implementations: in-process ring buffer, TCP socket, and high-performance shared memory |
| Encoding / serialization | Pluggable `Codec` interface; two implementations: binary (zero-copy, allocation-free, production default) and human-readable text (for debugging and development) |
| Data persistence | Append-only durable command log with periodic snapshots; watermark-based catch-up for recovery |
| Ordering and consistency | Monotonic sequence numbers assigned by a single-writer sequencer; all downstream consumers process in sequence order |
| High availability | Lease-based primary/standby coordination (etcd in Topology B/C); warm standby processes continuously tail the sequencer log |
| Metrics and observability | Off-heap counters read by a background metrics reporter; bridges to Prometheus and StatsD; off-critical-path to avoid latency impact |
| Configuration | All `market.*` configuration loadable from either a file or a SQL database; topology selected by configuration; loaded once at startup |

## 4. Guiding Principles

- **Layer isolation**: `market-session` and `market-matching` must remain annotation-free; no Spring/framework imports outside `market-app`. All injection and wiring happens in `market-app`.
- **Transport transparency**: business logic has no direct dependency on the transport implementation; the same code runs across all topologies.
- **Single-writer per shard**: the sequencer is the sole writer of the command log; the matching layer processes commands in sequence order; no concurrent writes.
- **Pre-allocated hot path**: all hot-path data structures (order pools, queues, buffers) are sized and allocated at startup; per-order allocation is forbidden on the critical path.
- **Off-critical-path observability**: metrics, audit, and market data are processed on separate threads/queues that do not block the matching path.
- **Configuration-driven topology**: moving between single-process, multi-process, and multi-machine deployments requires only configuration changes.
- **Idempotent recovery**: crash recovery replays the sequencer log from a watermark position; idempotency guards skip already-applied commands.

## 5. Alternatives Considered

Not yet documented.
