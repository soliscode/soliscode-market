# Transport (market-transport) — Overview

> Responsibilities, boundaries, and interfaces for Transport.

---

## 1. Responsibility

Transport and codec implementations. Selected by deployment topology. No business logic.

## 2. Interfaces

### Provided

| Interface | Description |
|-----------|-------------|
| `InProcessTransport` | Wraps a JCTools `MpscArrayQueue` (inbound) and per-session `SpscArrayQueue` (outbound); no codec; no encoding overhead; Topology A only |
| `SocketTransport` | NIO TCP client/server; reads/writes length-prefixed byte frames; delegates encode/decode to a configured `Codec` |
| `HighPerfTransport` | Aeron IPC or UDP publication/subscription; delegates encode/decode to a configured `Codec`; text codec not supported |
| `DurableTransport` | Chronicle Queue-backed `Transport`; appends every command/event to a memory-mapped file before forwarding; used in Topology B/C; not instantiated in Topology A |
| `SbeCodec` | SBE-generated flyweight encoders/decoders over pre-allocated `DirectBuffer`s; zero allocation; production default |
| `TextCodec` | Jackson-based key=value encoder; human-readable wire format; for development and debugging |

### Consumed

| Interface | Provider | Description |
|-----------|----------|-------------|
| `Transport<C,E>` | `market-api` | Interface contract that all transport implementations fulfil |
| `Codec<C,E>` | `market-api` | Interface contract that all codec implementations fulfil |

## 3. Boundaries

- **Owns:** All concrete `Transport` and `Codec` implementations, wire frame formatting, encoding/decoding logic
- **Does not own:** Business logic, domain types (owned by `market-api`), topology selection (done by `market-app`)

## 4. Internal Structure

| Component | Responsibility |
|-----------|---------------|
| `InProcessTransport` | JCTools queue-based in-process transport; Topology A only |
| `SocketTransport` | NIO TCP transport with length-prefixed frames |
| `HighPerfTransport` | Aeron IPC/UDP transport |
| `DurableTransport` | Chronicle Queue persistence wrapper; Topology B/C |
| `SbeCodec` | Zero-allocation SBE binary codec |
| `TextCodec` | Human-readable key=value codec for development |

## 5. Key Invariants

- `InProcessTransport` passes object references directly — no serialisation, no copying, no encoding; suitable only when all layers share one process
- `SbeCodec` is zero-allocation; `TextCodec` may allocate (development/debugging only)
- `DurableTransport` appends every command/event to Chronicle Queue before forwarding; provides replay semantics on crash recovery

## 6. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| `market-api` | Compile | `Transport` and `Codec` interfaces |
| JCTools | Compile | `MpscArrayQueue`, `SpscArrayQueue` for `InProcessTransport` |
| Aeron | Compile | IPC/UDP publication/subscription for `HighPerfTransport` |
| Chronicle Queue | Compile | Memory-mapped file persistence for `DurableTransport` |
| SBE | Compile | Code generation for `SbeCodec` flyweight encoders/decoders |
| Jackson | Compile | Key=value encoding for `TextCodec` |

---

**Key Classes:** See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-transport).

**Transport x Codec Compatibility:** See [../../system/architecture.md](../../system/architecture.md) §6 for the compatibility matrix.

**SBE Codec Details:** See [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) §2 for SBE schema details, code generation, and zero-copy usage patterns.
