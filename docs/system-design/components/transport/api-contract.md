# Transport — API Contract

> Logical operations, semantics, and field definitions for the Transport and Codec interfaces. Language-agnostic.

---

## 1. Wire Format Overview

The transport layer provides two encoding strategies: binary (SBE) for production with zero allocation, and text (key=value via Jackson) for development and debugging. The transport interface itself is encoding-agnostic; codec selection is orthogonal to transport selection.

## 2. Message Definitions

### Transport<C, E> Interface

```
Transport<C, E>
  send(command: C) → void
    Sends a command to the downstream consumer.
    Must be non-blocking on the hot path (in-process and high-perf implementations).
    May block briefly for socket transport under back-pressure.

  receive() → E | null
    Non-blocking poll for the next event.
    Returns null if no event is available.
    Callers spin or yield on null.
```

**Semantics:**
- **Single-producer, multi-consumer:** The MPSC inbound transport is written by multiple session threads and read by one matching thread. The per-session SPSC outbound transport is written by one matching thread and read by one session thread.
- **In-process topology:** `InProcessTransport` passes object references directly — no serialisation, no copying, no encoding. Suitable only when all layers share one process.
- **Multi-process topologies:** `SocketTransport` and `HighPerfTransport` require a `Codec` to encode/decode the command and event objects.

### Codec<C, E> Interface

```
Codec<C, E>
  encode(command: C, buffer: Buffer) → void
    Encodes the command into the provided pre-allocated buffer.
    Must be allocation-free (SbeCodec) or acceptable to allocate (TextCodec, dev only).

  decode(buffer: Buffer) → E
    Decodes the buffer into an event object.
    SbeCodec returns a flyweight over the buffer (no allocation).
    TextCodec parses key=value pairs (allocation acceptable).
```

**Semantics:**
- `SbeCodec` is zero-allocation; suitable for production hot path
- `TextCodec` may allocate; suitable for development and debugging only

## 3. Protocol Interactions

### DurableTransport Contract

`DurableTransport` wraps another `Transport` and adds:

1. **Before `send(command)`:** append the command (with sequence number) to the Chronicle Queue command log
2. **Delegate:** forward to the wrapped transport
3. **After event production:** append the event to the Chronicle Queue event log

- **Request:** `send(command)` via wrapped transport
- **Response:** Event delivered via `receive()` on the wrapped transport
- **Error:** Not applicable (append failures are fatal)
- **Idempotency:** On startup (crash recovery), the durable transport replays the command log from the last confirmed position before the wrapped transport begins accepting new commands

## 4. Error Codes

Not yet documented.

## 5. Versioning Strategy

Not yet documented.
