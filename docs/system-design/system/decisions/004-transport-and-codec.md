# Decision 004 — Transport and Codec

## Decision

Transport (moves bytes) and codec (encodes objects) are independent axes, both pluggable via interfaces, both selected by configuration. Three transports and two codecs are provided.

## Consequences

- Transports: in-process ring buffer (single-process topology), TCP socket (multi-process), high-performance IPC/UDP (high-performance multi-process).
- Codecs: binary (zero-copy, zero allocation, production default) and human-readable key=value (debugging and development).
- In single-process topology, no codec is used at all — objects are passed by reference through the in-process transport with no encoding overhead.
- A durable transport wraps another transport and appends every command/event to a persistent log before forwarding; used in Topology B/C for crash recovery.
- Swapping from socket to high-performance transport, or from binary to text codec, requires only a config change — no code change.
- The high-performance transport requires fixed-size binary frames; the text codec is not compatible with it.

## Rationale

Decoupling topology from business logic allows the same codebase to run in development (single-process, no serialisation) and production (multi-process, binary-encoded, persistent). Binary codec (~144 bytes per command) is 5–10× smaller than text encoding and allocation-free; text codec makes wire traffic directly human-readable for debugging without changing any other configuration.

## Implementation

- `InProcessTransport`: JCTools ring buffers; no codec
- `SocketTransport`: NIO TCP; length-prefixed frames; delegates to configured codec
- `HighPerfTransport`: Aeron IPC or UDP; delegates to configured codec; text codec not supported
- `DurableTransport`: Chronicle Queue-backed; always uses binary codec; wraps another transport
- `SbeCodec`: SBE-generated flyweight encoders over pre-allocated DirectBuffers
- `TextCodec`: Jackson-based key=value encoding
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for class locations.
- See [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) for SBE schema and Aeron/Chronicle details.
