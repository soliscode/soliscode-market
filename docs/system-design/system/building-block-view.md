# Electronic Market — Building Block View

> Static decomposition: layers, modules, and boundaries. For Java class names and implementation details, see [../../tech-design/reference/java-conventions.md](../../tech-design/reference/java-conventions.md) and [../../tech-design/reference/framework-patterns.md](../../tech-design/reference/framework-patterns.md).

---

## 1. Top-Level Decomposition

The system is composed of five independent layers. Every boundary between layers is crossed exclusively through a `Transport` interface or the sequencer log.

```mermaid
graph TD
    session["Session Layer\nOne thread per FIX session\nTranslates FIX messages ↔ domain Commands/Events"]
    sequencer["Sequencer\nAssigns monotonic sequence numbers, sole writer of command log\nSingle-threaded, one instance per matching shard\nNo business logic — ordering, durability, and log ownership only"]
    matching["Matching Layer (primary)\nTails sequencer log, applies commands in sequence order\nOrder Manager + MatchingEngine (pluggable)\nFixed thread pool, each instrument pinned to one thread\nAll hot-path state pre-allocated, no per-order allocation"]
    standby["Matching Layer (standby)\nTails same sequencer log\nStays warm for handoff"]
    marketdata["Market Data Layer\nDepth cache + snapshot publisher, port B"]
    audit["Audit / Reporting Layer\nTrade records, async logging\n(off critical path)"]

    session -->|"Transport&lt;MatchingCommand&gt;"| sequencer
    sequencer -->|"SequencerLog (tailed independently by primary and standby via SequencerLogTransport)"| matching
    sequencer -->|"SequencerLog"| standby
    matching -->|"Transport&lt;Event&gt;"| marketdata
    matching -->|"Transport&lt;Event&gt;"| audit
```

## 2. Building Blocks

### Session Layer

| Attribute | Value |
|-----------|-------|
| **Responsibility** | One thread per FIX session. Translates FIX messages ↔ domain Commands/Events. Runs pre-trade checks, assigns orderId, stores order context, encodes command, enqueues. Also drains per-session outbound queue to send FIX responses. The session layer is responsible for the full round-trip translation: protocol message → minimal command (outbound) and event → full execution report (inbound), using a local order-context store keyed on internal order identity (T-13). |
| **Interfaces provided** | FIX 4.4 order-entry acceptor (port A), FIX 4.4 RFQ acceptor (dedicated port), FIX 4.4 market-data acceptor (port B) |
| **Interfaces consumed** | `Transport<MatchingCommand>` (outbound to sequencer), `Transport<Event>` (inbound from matching via SPSC queues) |
| **Isolation rule** | Must remain annotation-free; no Spring/framework imports. All injection happens in `market-app`. |

### Sequencer

| Attribute | Value |
|-----------|-------|
| **Responsibility** | Assigns monotonic sequence numbers, sole writer of command log. Single-threaded, one instance per matching shard. No business logic — ordering, durability, and log ownership only (T-14). Not created in Topology A (embedded counter, no separate thread). |
| **Interfaces provided** | Durable command log (Chronicle Queue, tailed by matching layer via `SequencerLogTransport`) |
| **Interfaces consumed** | MPSC queue from session threads |
| **Isolation rule** | Depends on both `market-api` and `market-transport` because it wraps Chronicle Queue directly (see [ADR 010](decisions/010-sequencer.md)). |

### Matching Layer

| Attribute | Value |
|-----------|-------|
| **Responsibility** | Tails sequencer log, applies commands in sequence order. Order Manager + MatchingEngine (pluggable). Fixed thread pool, each instrument pinned to one thread. All hot-path state pre-allocated, no per-order allocation. Each thread owns a set of instruments (`instrumentId % poolSize`). Tails `SequencerLogTransport` → `MdSbeInstrumentRouter` → `InstrumentProcessor` → `OrderManager` → `MatchingEngine` → enqueues events. No locking on any instrument state. |
| **Interfaces provided** | `Transport<Event>` (outbound to session, market data, audit via SPSC/off-path queues) |
| **Interfaces consumed** | `SequencerLogTransport` (inbound from sequencer log) |
| **Isolation rule** | Must remain annotation-free; no Spring/framework imports. Depends only on `market-api` — never on Transport or Codec implementations. |

### Market Data Layer

| Attribute | Value |
|-----------|-------|
| **Responsibility** | Depth cache + snapshot publisher. In Topology B/C: tails Chronicle Queue BookChanged log (Topology B) or Aeron stream (Topology C) via `BookChangedLogTransport`. In Topology A: drains in-memory off-critical-path queue. Updates `DepthCache`, triggers `SnapshotPublisher` if lease is held. Separate from order-entry threads. Handles `MarketDataRequest` and sends snapshots. |
| **Interfaces provided** | FIX 4.4 market data snapshots to subscribers (port B) |
| **Interfaces consumed** | `BookChanged` events from matching layer (off-path queue or Chronicle Queue log or Aeron multicast) |
| **Isolation rule** | Depends only on `market-api`. |

### Audit / Reporting Layer

| Attribute | Value |
|-----------|-------|
| **Responsibility** | Trade records, async logging (off critical path). In Topology B/C: tails Chronicle Queue event log per shard from last watermark position. In Topology A: drains in-memory off-critical-path queue. Writes trade records, bridges to async logger, advances `AuditEventLogWatermark` after each commit. |
| **Interfaces provided** | Durable trade records |
| **Interfaces consumed** | Matching-layer event log (Chronicle Queue tailer per shard) |
| **Isolation rule** | Depends only on `market-api`. |

### RFQ Engine

| Attribute | Value |
|-----------|-------|
| **Responsibility** | RFQ lifecycle engine — quote collection, selection, anonymization, execution. Runs on a dedicated FIX 4.4 port with its own sequencer log, independent of the order-entry port and matching sequencer. Single-threaded access to all `RfqProcessor` instances. |
| **Interfaces provided** | `RfqEvent` (outbound to session layer via SPSC queues), `MatchingCommand` (cross-trade commands to matching sequencer) |
| **Interfaces consumed** | `RfqCommand` MPSC queue from RFQ session threads, RFQ sequencer log via `SequencerLogTransport` |
| **Isolation rule** | Depends only on `market-api`. |

## 3. Dependency Rules

- `market-session`, `market-matching`, and `market-rfq` depend only on `market-api` — never on Transport or Codec implementations.
- All injection and wiring happens in `market-app`.
- `market-sequencer` is the sole exception: it depends on both `market-api` and `market-transport` because it wraps Chronicle Queue directly (see [ADR 010](decisions/010-sequencer.md)).
- Commands sent to the matching layer carry only the fields required for matching; all session-level data is retained by the session layer (T-09).
- Encoding is a separate concern from transport, governed by a `Codec` interface; codec and transport are independently configurable (T-10).

## 4. Cross-Cutting Concerns

### Transport × Codec Matrix

| Transport | Binary codec | Text codec | Notes |
|-----------|-------------|------------|-------|
| In-Process | N/A | N/A | No encoding; objects passed by reference; no persistence |
| Socket | ✓ | ✓ | Text codec recommended for debugging |
| High-Perf (IPC/UDP) | ✓ | ✗ | Requires fixed-size binary frames |
| Durable (persisted) | ✓ | ✗ | Memory-mapped log; always binary; Topology B/C only |

### Deployment & Transport Requirements

| ID | Requirement |
|----|-------------|
| T-01 | Every boundary between layers (session↔sequencer, sequencer↔matching via SequencerLog, matching↔market-data, matching↔audit) is crossed via a `Transport` interface or the sequencer log; business logic has no direct dependency on the transport implementation |
| T-02 | Three transport implementations are provided: in-process ring buffer, TCP socket, and high-performance shared memory |
| T-03 | Deployment topology is selected entirely by configuration; no code changes are required to move between topologies |
| T-04 | In the single-process topology (Topology A) all layers share one process; N-03 (allocation-free critical path) does not apply because the critical path inherits the allocation profile of the weakest component; allocation-free optimizations in the matching engine are retained on a best-effort basis; Topology A is intended for development, testing, and simulation |
| T-05 | In the multi-process single-machine topology each layer runs in its own process; socket or high-performance transport connects them |
| T-06 | In the multi-machine topology session, matching, and market-data processes may run on different hosts |
| T-07 | Multiple session-layer instances may run in parallel and route orders to the correct matching process based on instrument-to-process mapping in config |
| T-08 | Multiple matching-engine processes may run in parallel, each owning a disjoint set of instruments; instrument-to-process (and instrument-to-sequencer) assignment is static |
| T-14 | The sequencer is the sole writer of the durable command log; the matching layer (primary and standby) reads from it exclusively via `SequencerLogTransport` |
| T-15 | In Topology B/C an active-passive standby matching process continuously tails the sequencer log; handoff is coordinated by a lease and does not require sequencer participation |
| T-09 | Commands sent to the matching layer carry only the fields required for matching; all session-level data is retained by the session layer |
| T-10 | Encoding is a separate concern from transport, governed by a `Codec` interface; codec and transport are independently configurable |
| T-11 | Two codec implementations: binary (zero-copy, allocation-free, production default) and human-readable (for debugging and development) |
| T-12 | In the single-process topology no codec is used; in-process transport passes object references directly |
| T-13 | The session layer is responsible for the full round-trip translation: protocol message → minimal command (outbound) and event → full execution report (inbound), using a local order-context store keyed on internal order identity |

### Configuration Requirements

| ID | Requirement |
|----|-------------|
| C-01 | All `market.*` configuration is loadable from either a file or a SQL database; the source is selected by `market.config.source`; all runtime behaviour is identical regardless of source |
| C-02 | When the JDBC source is selected, scalar properties are read from a key-value table, instruments from a dedicated table, and per-session configuration from session tables; the schema is managed by migrations applied at startup |
| C-03 | Each FIX session has individual configuration for: heartbeat interval, cancel-on-disconnect behaviour, and an optional allowlist of permitted instruments |
| C-04 | Configuration is loaded once at startup; live reload of running config is out of scope for v1 |

### Instrument Partitioning

Multiple matching processes may run in parallel, each owning a disjoint set of instruments. The instrument-to-process assignment is static and defined in config. Adding a second matching process for additional instruments requires only a config change — no code changes.
