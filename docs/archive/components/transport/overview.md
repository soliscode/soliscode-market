# Component: Transport (market-transport)

> Transport and codec implementations. Selected by deployment topology. No business logic.

## Responsibilities

- Provide concrete implementations of the `Transport<C,E>` interface for all three deployment topologies
- Provide concrete implementations of the `Codec<C,E>` interface for production (binary) and debugging (text) scenarios
- Provide the durable transport wrapper that adds persistence and replay semantics

## Component Breakdown

| Component | Responsibility |
|-----------|---------------|
| `InProcessTransport` | Wraps a JCTools `MpscArrayQueue` (inbound) and per-session `SpscArrayQueue` (outbound); no codec; no encoding overhead; Topology A only |
| `SocketTransport` | NIO TCP client/server; reads/writes length-prefixed byte frames; delegates encode/decode to a configured `Codec` |
| `HighPerfTransport` | Aeron IPC or UDP publication/subscription; delegates encode/decode to a configured `Codec`; text codec not supported |
| `DurableTransport` | Chronicle Queue-backed `Transport`; appends every command/event to a memory-mapped file before forwarding; used in Topology B/C; not instantiated in Topology A |
| `SbeCodec` | SBE-generated flyweight encoders/decoders over pre-allocated `DirectBuffer`s; zero allocation; production default |
| `TextCodec` | Jackson-based key=value encoder; human-readable wire format; for development and debugging |

## Key Classes

See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-transport).

## Transport × Codec Compatibility

See [../../system/architecture.md](../../system/architecture.md) §6 for the compatibility matrix.

## SBE Codec Details

See [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) §2 for SBE schema details, code generation, and zero-copy usage patterns.
