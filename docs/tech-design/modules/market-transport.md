# market-transport Module Design

> Java design for the `market-transport` module -- concrete `Transport` and `Codec` implementations. This module owns all wire-level concerns: queue wrappers, socket I/O, Aeron IPC/UDP, Chronicle Queue persistence, SBE binary encoding, and human-readable text encoding. No business logic resides here. Topology selection and wiring are performed by `market-app`.

**Package root:** `com.soliscode.market.transport`

---

## 1. Package Structure

```
com.soliscode.market.transport
├── inprocess/              # InProcessTransport (JCTools queues, Topology A)
├── socket/                 # SocketTransport (NIO TCP, Topology B/C)
├── highperf/               # HighPerfTransport (Aeron IPC/UDP, Topology C)
├── durable/                # DurableTransport (Chronicle Queue wrapper, Topology B/C)
├── sequencer/              # SequencerLogTransport (Chronicle Queue tailer)
├── bookchanged/            # BookChangedLogTransport (Chronicle Queue tailer / Aeron sub)
├── codec/
│   ├── sbe/                # SbeCodec, SBE-generated flyweight wrappers
│   └── text/               # TextCodec (Jackson key=value)
└── frame/                  # FrameCodec (length-prefix framing utilities)
```

---

## 2. Class Inventory

| Class | Package | Thread Safety | Purpose |
|-------|---------|--------------|---------|
| `InProcessTransport<C, E>` | `inprocess` | MPSC send / SPSC poll (see details) | JCTools queue-based in-process transport; Topology A; no codec |
| `InProcessTransportFactory` | `inprocess` | Thread-safe (immutable after construction) | Creates `InProcessTransport` instances with configurable queue capacity |
| `SocketTransport<C, E>` | `socket` | Single-threaded per direction | NIO TCP transport; length-prefixed frames; delegates to `Codec` |
| `SocketTransportServer` | `socket` | Thread-safe (NIO selector loop) | Accepts inbound TCP connections; spawns per-connection `SocketTransport` |
| `SocketTransportClient` | `socket` | Thread-safe (connection lifecycle) | Establishes outbound TCP connection; wraps as `SocketTransport` |
| `HighPerfTransport<C, E>` | `highperf` | Single-threaded per direction | Aeron IPC/UDP publication+subscription; delegates to `Codec`; binary only |
| `HighPerfTransportFactory` | `highperf` | Thread-safe | Creates Aeron `Publication`/`Subscription` and wraps as `HighPerfTransport` |
| `DurableTransport<C, E>` | `durable` | Same contract as wrapped transport | Chronicle Queue persistence decorator; appends to log before delegating to inner transport |
| `SequencerLogTransport` | `sequencer` | Single reader thread | Chronicle Queue tailer for matching layer to read `SequencedCommand` frames |
| `BookChangedLogTransport` | `bookchanged` | Single reader thread | Chronicle Queue tailer (Topology B) or Aeron subscriber (Topology C) for `BookChanged` events |
| `SbeCodec<C, E>` | `codec.sbe` | NOT thread-safe (one instance per thread) | SBE-generated flyweight encoder/decoder; zero allocation; production default |
| `SbeMatchingCommandEncoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight encoder for `MatchingCommand` |
| `SbeMatchingCommandDecoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight decoder for `MatchingCommand` |
| `SbeMatchingEventEncoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight encoder for `MatchingEvent` |
| `SbeMatchingEventDecoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight decoder for `MatchingEvent` |
| `SbeBookChangedEncoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight encoder for `BookChanged` |
| `SbeBookChangedDecoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight decoder for `BookChanged` |
| `SbePriceReferenceEncoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight encoder for `PriceReference` |
| `SbePriceReferenceDecoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight decoder for `PriceReference` |
| `SbeRfqCommandEncoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight encoder for `RfqCommand` |
| `SbeRfqCommandDecoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight decoder for `RfqCommand` |
| `SbeRfqEventEncoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight encoder for `RfqEvent` |
| `SbeRfqEventDecoder` | `codec.sbe` (generated) | NOT thread-safe | SBE-generated flyweight decoder for `RfqEvent` |
| `FlyweightMatchingCommand` | `codec.sbe` | NOT thread-safe | `MatchingCommand` interface impl backed by `SbeMatchingCommandDecoder`; zero-allocation flyweight |
| `FlyweightMatchingEvent` | `codec.sbe` | NOT thread-safe | `MatchingEvent` interface impl backed by `SbeMatchingEventDecoder`; zero-allocation flyweight |
| `FlyweightBookChanged` | `codec.sbe` | NOT thread-safe | `BookChanged` interface impl backed by `SbeBookChangedDecoder`; zero-allocation flyweight |
| `FlyweightPriceReference` | `codec.sbe` | NOT thread-safe | `PriceReference` interface impl backed by `SbePriceReferenceDecoder`; zero-allocation flyweight |
| `FlyweightRfqCommand` | `codec.sbe` | NOT thread-safe | `RfqCommand` interface impl backed by `SbeRfqCommandDecoder`; zero-allocation flyweight |
| `FlyweightRfqEvent` | `codec.sbe` | NOT thread-safe | `RfqEvent` interface impl backed by `SbeRfqEventDecoder`; zero-allocation flyweight |
| `TextCodec<C, E>` | `codec.text` | NOT thread-safe (one instance per thread) | Jackson-based key=value encoder/decoder; human-readable; may allocate |
| `FrameCodec` | `frame` | Thread-safe (stateless) | Length-prefixed frame encoding/decoding for `SocketTransport` |
| `MutableMatchingCommand` | `inprocess` | NOT thread-safe | `MatchingCommand` POJO implementation for in-process use and testing |
| `MutableMatchingEvent` | `inprocess` | NOT thread-safe | `MatchingEvent` POJO implementation for in-process use and testing |
| `MutableBookChanged` | `inprocess` | NOT thread-safe | `BookChanged` POJO implementation for in-process use |
| `MutablePriceReference` | `inprocess` | NOT thread-safe | `PriceReference` POJO implementation for in-process use |

---

## 3. Interface Contracts

All transport and codec implementations fulfil the contracts defined in `market-api`. The key interfaces are reproduced here with implementation-specific notes.

### 3.1 Transport\<C, E\> (from market-api)

```java
public interface Transport<C, E> {
    boolean send(C command);
    E poll();
    int drain(java.util.function.Consumer<E> handler, int limit);
    void close();
}
```

Each concrete transport in this module implements `Transport<C, E>` for the relevant command/event pair:
- `Transport<MatchingCommand, MatchingEvent>` -- session-to-matching boundary
- `Transport<RfqCommand, RfqEvent>` -- session-to-RFQ boundary
- `Transport<BookChanged, Void>` -- matching-to-market-data boundary (send-only; poll returns null)

### 3.2 Codec\<C, E\> (from market-api)

```java
public interface Codec<C, E> {
    int encode(C command, java.nio.ByteBuffer buffer, int offset);
    E decode(java.nio.ByteBuffer buffer, int offset);
    int encodeEvent(E event, java.nio.ByteBuffer buffer, int offset);
    C decodeCommand(java.nio.ByteBuffer buffer, int offset);
}
```

### 3.3 SequencerLogTransport -- Read-Only Transport

Not a `Transport<C,E>` implementation. This is a specialised read-only tailer for the sequencer's Chronicle Queue log, used by the matching layer and standby.

```java
/**
 * Read-only tailer over the sequencer's Chronicle Queue log.
 *
 * <p>Used by the matching layer (primary and standby) to read
 * {@code SequencedCommand} frames. Each frame consists of an 8-byte
 * sequence number header followed by the original command payload.</p>
 *
 * <p>Thread safety: single reader thread. Each matching thread that
 * tails the log uses its own {@code SequencerLogTransport} instance.</p>
 */
public class SequencerLogTransport {

    /**
     * Constructs a tailer starting at the given sequence position.
     *
     * @param queuePath      path to the Chronicle Queue directory
     * @param startPosition  the log position to start tailing from (0 = beginning)
     */
    public SequencerLogTransport(String queuePath, long startPosition);

    /**
     * Polls for the next sequenced command.
     *
     * @return the next {@code SequencedCommand}, or {@code null} if no new entry
     */
    public SequencedCommand poll();

    /**
     * Drains up to {@code limit} sequenced commands.
     *
     * @param handler callback for each command
     * @param limit   max entries to drain
     * @return number of entries drained
     */
    public int drain(java.util.function.Consumer<SequencedCommand> handler, int limit);

    /**
     * Returns the current log position (for watermark persistence).
     */
    public long position();

    /**
     * Closes the tailer and releases Chronicle Queue resources.
     */
    public void close();
}
```

### 3.4 BookChangedLogTransport -- Read-Only Event Stream

```java
/**
 * Read-only consumer for BookChanged events from the matching layer.
 *
 * <p>In Topology B: Chronicle Queue tailer over the BookChanged log.
 * In Topology C: Aeron subscriber on the BookChanged multicast stream.
 * In Topology A: not used (in-memory queue instead).</p>
 *
 * <p>Thread safety: single reader thread (Market Data Consumer).</p>
 */
public class BookChangedLogTransport {

    /**
     * Polls for the next BookChanged event.
     *
     * @return the decoded {@code BookChanged}, or {@code null} if none available
     */
    public BookChanged poll();

    /**
     * Drains up to {@code limit} events.
     */
    public int drain(java.util.function.Consumer<BookChanged> handler, int limit);

    /**
     * Returns the current tailer position.
     */
    public long position();

    public void close();
}
```

---

## 4. Class Details

### 4.1 InProcessTransport\<C, E\>

**Purpose:** In-process transport using JCTools lock-free queues. Used exclusively in Topology A. No codec, no encoding -- objects are passed by reference through the queue.

**Thread safety:**
- `send(C)`: thread-safe for multiple producers (backed by `MpscArrayQueue`) or single producer (backed by `SpscArrayQueue`), determined at construction time by a `QueueMode` parameter.
- `poll()` / `drain()`: single consumer thread only.

**Dependencies:** JCTools (`MpscArrayQueue`, `SpscArrayQueue`)

**Lifecycle:**
1. Constructed by `InProcessTransportFactory` during `market-app` wiring
2. Queue capacity set from `market.transport.inbound-queue-capacity` (default 4096, must be power of two)
3. `close()` is idempotent; after close, `send()` returns false and `poll()` returns null

**Key implementation:**

```java
public class InProcessTransport<C, E> implements Transport<C, E> {

    public enum QueueMode { MPSC, SPSC }

    private final Queue<C> commandQueue;   // inbound: session → consumer
    private final Queue<E> eventQueue;     // outbound: consumer → session
    private volatile boolean closed;

    public InProcessTransport(int capacity, QueueMode commandMode) {
        this.commandQueue = commandMode == QueueMode.MPSC
            ? new MpscArrayQueue<>(capacity)
            : new SpscArrayQueue<>(capacity);
        this.eventQueue = new SpscArrayQueue<>(capacity);
    }

    @Override
    public boolean send(C command) {
        if (closed) return false;
        return commandQueue.offer(command);
    }

    @Override
    public E poll() {
        if (closed) return null;
        return eventQueue.poll();
    }

    @Override
    public int drain(Consumer<E> handler, int limit) {
        int count = 0;
        E event;
        while (count < limit && (event = eventQueue.poll()) != null) {
            handler.accept(event);
            count++;
        }
        return count;
    }

    /** Consumer-side method: poll for inbound commands. */
    public C pollCommand() {
        return commandQueue.poll();
    }

    /** Consumer-side method: send an event back to the producer. */
    public boolean sendEvent(E event) {
        if (closed) return false;
        return eventQueue.offer(event);
    }

    @Override
    public void close() { closed = true; }
}
```

**Data structures:**
- `MpscArrayQueue<C>` for MPSC command direction (multiple session threads to one sequencer/matching thread)
- `SpscArrayQueue<E>` for SPSC event direction (one matching thread to one session thread)
- Both pre-allocated with power-of-two capacity at construction; no runtime allocation

### 4.2 InProcessTransportFactory

**Purpose:** Factory for creating `InProcessTransport` instances with consistent configuration. Centralises queue capacity defaults and mode selection.

```java
public class InProcessTransportFactory {

    private final int queueCapacity;

    public InProcessTransportFactory(int queueCapacity) {
        if (Integer.bitCount(queueCapacity) != 1) {
            throw new IllegalArgumentException("Queue capacity must be power of 2");
        }
        this.queueCapacity = queueCapacity;
    }

    /** Creates an MPSC transport (multiple session threads → one consumer). */
    public <C, E> InProcessTransport<C, E> createMpsc() {
        return new InProcessTransport<>(queueCapacity, InProcessTransport.QueueMode.MPSC);
    }

    /** Creates an SPSC transport (one matching thread → one session thread). */
    public <C, E> InProcessTransport<C, E> createSpsc() {
        return new InProcessTransport<>(queueCapacity, InProcessTransport.QueueMode.SPSC);
    }
}
```

### 4.3 SocketTransport\<C, E\>

**Purpose:** NIO TCP transport with length-prefixed binary frames. Delegates encoding/decoding to a configured `Codec<C, E>`. Supports both `SbeCodec` (production) and `TextCodec` (debugging).

**Thread safety:** Single-threaded per direction. The send path and receive path may run on different threads, but each direction is single-threaded. `SocketTransportServer` manages connection acceptance on a dedicated NIO selector thread.

**Dependencies:** JDK NIO (`SocketChannel`, `Selector`), `Codec<C, E>`, `FrameCodec`

**Lifecycle:**
1. Server side: `SocketTransportServer.bind(host, port)` starts the NIO acceptor loop
2. Client side: `SocketTransportClient.connect(host, port)` establishes connection (with Spring Retry for reconnection in `market-app`)
3. Each accepted or established connection is wrapped in a `SocketTransport<C, E>`
4. `close()` closes the underlying `SocketChannel`

**Wire frame format:**

```
+---------------------+--------------------------+
| 4-byte length (BE)  | payload (encoded bytes)  |
+---------------------+--------------------------+
```

- Length field: big-endian `int32` containing the byte count of the payload (excluding the 4-byte header itself).
- Maximum frame size: `market.transport.socket.max-frame-size` (default 8192 bytes).
- Frames exceeding the maximum are rejected with an `IllegalArgumentException` logged and the connection closed.

**Key methods:**

```java
public class SocketTransport<C, E> implements Transport<C, E> {

    private final SocketChannel channel;
    private final Codec<C, E> codec;
    private final ByteBuffer sendBuffer;   // pre-allocated; capacity = max-frame-size + 4
    private final ByteBuffer recvBuffer;   // pre-allocated; capacity = max-frame-size + 4

    @Override
    public boolean send(C command) {
        sendBuffer.clear();
        sendBuffer.position(4); // reserve length header
        int payloadBytes = codec.encode(command, sendBuffer, 4);
        sendBuffer.putInt(0, payloadBytes);
        sendBuffer.limit(4 + payloadBytes);
        sendBuffer.position(0);
        // Non-blocking write to channel; returns false if write buffer full
        return writeToChannel(sendBuffer);
    }

    @Override
    public E poll() {
        if (!readFrame(recvBuffer)) return null;
        return codec.decode(recvBuffer, 4);
    }
}
```

**Error handling:**
- Malformed frames: `codec.decode()` throws `IllegalArgumentException`; the transport logs the error, increments `transport.decode.errors` counter, discards the frame, and continues reading.
- Connection loss: `send()` returns `false`; `poll()` returns `null`; a `transport.connection.lost` counter is incremented. Reconnection is handled externally by `market-app` using Spring Retry.

### 4.4 SocketTransportServer

**Purpose:** NIO-based TCP server that accepts inbound connections and creates `SocketTransport` instances for each accepted connection.

```java
public class SocketTransportServer {

    public SocketTransportServer(String bindHost, int bindPort, Codec<C, E> codec,
                                  int maxFrameSize);

    /** Starts the NIO selector loop on a dedicated daemon thread. */
    public void start();

    /**
     * Registers a handler invoked when a new connection is accepted.
     * The handler receives the SocketTransport for the new connection.
     */
    public void onConnection(Consumer<SocketTransport<C, E>> handler);

    /** The port bound (the one chosen for port 0), -1 before start; throws once closed. */
    public int localPort() throws IOException;

    /** Stops accepting new connections and closes all active connections. */
    public void close();
}
```

### 4.5 SocketTransportClient

**Purpose:** Establishes an outbound TCP connection and wraps it as a `SocketTransport`.

```java
public class SocketTransportClient {

    /**
     * Connects to the remote endpoint and returns a SocketTransport.
     * Throws IOException on connection failure (caller retries via Spring Retry).
     */
    public static <C, E> SocketTransport<C, E> connect(
            String host, int port, Codec<C, E> codec, int maxFrameSize)
            throws IOException;
}
```

### 4.6 HighPerfTransport\<C, E\>

**Purpose:** High-performance transport using Aeron IPC (Topology B, same machine) or Aeron UDP (Topology C, cross-machine). Delegates encoding to `Codec<C, E>`. Text codec is not supported -- construction fails if `TextCodec` is supplied.

**Thread safety:** Single-threaded per direction. Aeron `Publication.offer()` is single-threaded; `Subscription.poll()` is single-threaded.

**Dependencies:** Aeron (`Publication`, `Subscription`, `MediaDriver`), Agrona (`UnsafeBuffer`, `DirectBuffer`), `Codec<C, E>`

**Lifecycle:**
1. `HighPerfTransportFactory` creates a shared Aeron `MediaDriver` (embedded or external, controlled by config)
2. Per-channel `Publication` and `Subscription` are created with configured stream IDs and channels
3. Each `HighPerfTransport` instance wraps one `Publication` (send) and one `Subscription` (poll)
4. `close()` closes publication and subscription; the `MediaDriver` is closed by the factory on shutdown

**Key implementation:**

```java
public class HighPerfTransport<C, E> implements Transport<C, E> {

    private final Publication publication;
    private final Subscription subscription;
    private final Codec<C, E> codec;
    private final UnsafeBuffer sendBuffer;   // pre-allocated
    private final FlyweightEvent flyweight;  // reusable decode target

    public HighPerfTransport(Publication publication, Subscription subscription,
                              Codec<C, E> codec, int maxFrameSize) {
        if (codec instanceof TextCodec) {
            throw new IllegalArgumentException(
                "TextCodec is not supported with HighPerfTransport");
        }
        this.publication = publication;
        this.subscription = subscription;
        this.codec = codec;
        this.sendBuffer = new UnsafeBuffer(new byte[maxFrameSize]);
        // ...
    }

    @Override
    public boolean send(C command) {
        int length = codec.encode(command, sendBuffer.byteBuffer(), 0);
        long result = publication.offer(sendBuffer, 0, length);
        return result >= 0; // negative = backpressure or not connected
    }

    @Override
    public E poll() {
        // Aeron FragmentHandler callback decodes the message
        int fragments = subscription.poll(fragmentHandler, 1);
        return fragments > 0 ? lastDecodedEvent : null;
    }
}
```

**Backpressure:** `Publication.offer()` returns `BACK_PRESSURED`, `NOT_CONNECTED`, or `ADMIN_ACTION` on failure. All negative return codes cause `send()` to return `false`. The caller (session layer) handles the rejection per the overflow policy in the runtime view.

### 4.7 DurableTransport\<C, E\>

**Purpose:** Decorator that appends every command/event to a Chronicle Queue log before delegating to an inner transport. Used in Topology B/C for crash recovery. Always uses `SbeCodec` for the persistence log (regardless of the inner transport's codec).

**Thread safety:** Same contract as the wrapped inner transport.

**Dependencies:** Chronicle Queue, `SbeCodec`

**Lifecycle:**
1. Constructed by `market-app` in Topology B/C configurations
2. Chronicle Queue directory path from `market.persistence.log-path`
3. On `close()`, flushes the Chronicle Queue appender and closes both the log and the inner transport

**Key implementation:**

```java
public class DurableTransport<C, E> implements Transport<C, E> {

    private final Transport<C, E> inner;
    private final ExcerptAppender appender;
    private final Codec<C, E> persistCodec; // always SbeCodec
    private final ByteBuffer persistBuffer; // pre-allocated

    @Override
    public boolean send(C command) {
        // 1. Encode to persist buffer
        int length = persistCodec.encode(command, persistBuffer, 0);
        // 2. Append to Chronicle Queue (durable, memory-mapped)
        try (DocumentContext dc = appender.writingDocument()) {
            dc.wire().bytes().write(persistBuffer.array(), 0, length);
        }
        // 3. Forward to inner transport
        return inner.send(command);
    }

    @Override
    public E poll() {
        return inner.poll();
    }
}
```

**Invariants:**
- Every command is durably persisted before being forwarded. A crash between persist and forward means the command will be replayed from the log on recovery.
- The persist codec is always `SbeCodec` -- the durable log uses binary encoding regardless of the inner transport's codec choice.

### 4.8 SequencerLogTransport

**Purpose:** Chronicle Queue tailer used by the matching layer (primary and standby) to read `SequencedCommand` frames from the sequencer's durable log. Each frame is an 8-byte sequence number header followed by the original command payload bytes verbatim.

**Thread safety:** Single reader thread per instance. Each matching thread or standby process creates its own tailer instance.

**Dependencies:** Chronicle Queue (`ExcerptTailer`), `SbeCodec` (for decoding the command payload)

**Key implementation:**

```java
public class SequencerLogTransport {

    private final ExcerptTailer tailer;
    private final Codec<MatchingCommand, MatchingEvent> codec;
    private final ByteBuffer readBuffer;
    private long lastSequenceNumber = -1;

    public SequencedCommand poll() {
        try (DocumentContext dc = tailer.readingDocument()) {
            if (!dc.isPresent()) return null;
            Bytes<?> bytes = dc.wire().bytes();
            long seqNo = bytes.readLong();
            int payloadLen = (int) bytes.readRemaining();
            bytes.read(readBuffer.array(), 0, payloadLen);
            lastSequenceNumber = seqNo;
            MatchingCommand cmd = codec.decodeCommand(readBuffer, 0);
            return new SequencedCommand(seqNo, cmd);
        }
    }

    public long position() {
        return tailer.index();
    }
}
```

**`SequencedCommand` record:**

```java
/**
 * A command with its assigned sequence number from the sequencer.
 *
 * @param sequenceNumber monotonically increasing sequence number
 * @param command        the decoded matching command
 */
public record SequencedCommand(long sequenceNumber, MatchingCommand command) {}
```

### 4.9 BookChangedLogTransport

**Purpose:** Read-only consumer for `BookChanged` events emitted by the matching layer. In Topology B, this is a Chronicle Queue tailer. In Topology C, this is an Aeron subscriber. In Topology A, this class is not used (in-memory `SpscArrayQueue` instead).

**Thread safety:** Single reader thread (Market Data Consumer thread).

**Dependencies:** Chronicle Queue or Aeron (selected by topology config), `SbeCodec`

**Key methods:**

```java
public class BookChangedLogTransport {

    private final ExcerptTailer tailer;        // Topology B
    // OR
    private final Subscription subscription;    // Topology C
    private final Codec<BookChanged, Void> codec;

    public BookChanged poll() {
        // Topology B: read from Chronicle Queue tailer
        // Topology C: poll Aeron subscription
        // Decode using SbeCodec and return FlyweightBookChanged
    }
}
```

### 4.10 SbeCodec\<C, E\>

**Purpose:** Zero-allocation binary codec using SBE-generated flyweight encoders/decoders. Production default. Wraps Agrona `UnsafeBuffer` internally while accepting `java.nio.ByteBuffer` at the `Codec` interface boundary (per the market-api contract).

**Thread safety:** NOT thread-safe. Each thread must own its own `SbeCodec` instance. Internal flyweight encoders/decoders and `UnsafeBuffer` wrappers are pre-allocated at construction time.

**Dependencies:** SBE-generated classes, Agrona (`UnsafeBuffer`, `DirectBuffer`)

**Lifecycle:**
1. Constructed once per thread (typically by `market-app` wiring)
2. Pre-allocates all internal buffers and flyweight instances
3. No runtime allocation after construction

**Key implementation (MatchingCommand specialisation):**

```java
public class SbeCodec implements Codec<MatchingCommand, MatchingEvent> {

    // Pre-allocated encoders/decoders -- no per-call allocation
    private final SbeMatchingCommandEncoder commandEncoder = new SbeMatchingCommandEncoder();
    private final SbeMatchingCommandDecoder commandDecoder = new SbeMatchingCommandDecoder();
    private final SbeMatchingEventEncoder eventEncoder = new SbeMatchingEventEncoder();
    private final SbeMatchingEventDecoder eventDecoder = new SbeMatchingEventDecoder();

    // Flyweight wrappers implementing market-api interfaces
    private final FlyweightMatchingCommand flyweightCommand = new FlyweightMatchingCommand();
    private final FlyweightMatchingEvent flyweightEvent = new FlyweightMatchingEvent();

    // Internal Agrona buffer wrapping the caller's ByteBuffer
    private final UnsafeBuffer wrapBuffer = new UnsafeBuffer();

    @Override
    public int encode(MatchingCommand command, ByteBuffer buffer, int offset) {
        wrapBuffer.wrap(buffer, offset, buffer.remaining() - offset);
        commandEncoder.wrap(wrapBuffer, 0);
        commandEncoder.commandType((short) command.commandType());
        commandEncoder.sessionId(command.sessionId());
        commandEncoder.instrumentId(command.instrumentId());
        commandEncoder.orderId(command.orderId());
        commandEncoder.side((short) command.side());
        commandEncoder.orderType((short) command.orderType());
        commandEncoder.accountId(command.accountId());
        commandEncoder.firmId(command.firmId());
        commandEncoder.price(command.price());
        commandEncoder.stopPrice(command.stopPrice());
        commandEncoder.quantity(command.quantity());
        commandEncoder.displayQuantity(command.displayQuantity());
        commandEncoder.minQuantity(command.minQuantity());
        return commandEncoder.encodedLength();
    }

    @Override
    public MatchingEvent decode(ByteBuffer buffer, int offset) {
        wrapBuffer.wrap(buffer, offset, buffer.remaining() - offset);
        eventDecoder.wrap(wrapBuffer, 0);
        flyweightEvent.wrap(eventDecoder);
        return flyweightEvent; // valid until next decode() call
    }

    @Override
    public int encodeEvent(MatchingEvent event, ByteBuffer buffer, int offset) {
        wrapBuffer.wrap(buffer, offset, buffer.remaining() - offset);
        eventEncoder.wrap(wrapBuffer, 0);
        eventEncoder.eventType((short) event.eventType());
        eventEncoder.orderId(event.orderId());
        eventEncoder.execType((short) event.execType());
        eventEncoder.fillPrice(event.fillPrice());
        eventEncoder.fillQuantity(event.fillQuantity());
        eventEncoder.leavesQuantity(event.leavesQuantity());
        eventEncoder.cumulativeQuantity(event.cumulativeQuantity());
        return eventEncoder.encodedLength();
    }

    @Override
    public MatchingCommand decodeCommand(ByteBuffer buffer, int offset) {
        wrapBuffer.wrap(buffer, offset, buffer.remaining() - offset);
        commandDecoder.wrap(wrapBuffer, 0);
        flyweightCommand.wrap(commandDecoder);
        return flyweightCommand; // valid until next decodeCommand() call
    }
}
```

**Zero-copy contract:** The returned `FlyweightMatchingCommand` and `FlyweightMatchingEvent` are backed by the underlying buffer. They are valid only until the next `encode`/`decode` call on the same `SbeCodec` instance, or until the buffer is reused. Callers that need to retain data must copy it before the next call.

### 4.11 FlyweightMatchingCommand

**Purpose:** Implements the `MatchingCommand` interface (from `market-api`) by delegating all accessor methods to the SBE-generated decoder. Zero allocation -- no field copies.

```java
public class FlyweightMatchingCommand implements MatchingCommand {

    private SbeMatchingCommandDecoder decoder;

    void wrap(SbeMatchingCommandDecoder decoder) {
        this.decoder = decoder;
    }

    @Override public int commandType()     { return decoder.commandType(); }
    @Override public int sessionId()       { return decoder.sessionId(); }
    @Override public int instrumentId()    { return decoder.instrumentId(); }
    @Override public long orderId()        { return decoder.orderId(); }
    @Override public int side()            { return decoder.side(); }
    @Override public int orderType()       { return decoder.orderType(); }
    @Override public int accountId()       { return decoder.accountId(); }
    @Override public int firmId()          { return decoder.firmId(); }
    @Override public long price()          { return decoder.price(); }
    @Override public long stopPrice()      { return decoder.stopPrice(); }
    @Override public long quantity()       { return decoder.quantity(); }
    @Override public long displayQuantity() { return decoder.displayQuantity(); }
    @Override public long minQuantity()    { return decoder.minQuantity(); }
}
```

### 4.12 FlyweightMatchingEvent

**Purpose:** Implements the `MatchingEvent` interface by delegating to the SBE-generated decoder.

```java
public class FlyweightMatchingEvent implements MatchingEvent {

    private SbeMatchingEventDecoder decoder;

    void wrap(SbeMatchingEventDecoder decoder) {
        this.decoder = decoder;
    }

    @Override public int eventType()            { return decoder.eventType(); }
    @Override public long orderId()             { return decoder.orderId(); }
    @Override public int execType()             { return decoder.execType(); }
    @Override public long fillPrice()           { return decoder.fillPrice(); }
    @Override public long fillQuantity()        { return decoder.fillQuantity(); }
    @Override public long leavesQuantity()      { return decoder.leavesQuantity(); }
    @Override public long cumulativeQuantity()  { return decoder.cumulativeQuantity(); }
}
```

### 4.13 TextCodec\<C, E\>

**Purpose:** Human-readable key=value encoder/decoder for development and debugging. Uses Jackson for serialization. May allocate heap memory per encode/decode call -- not suitable for production hot-path use.

**Thread safety:** NOT thread-safe. One instance per thread.

**Dependencies:** Jackson Databind (transitive via Spring Boot)

**Key implementation:**

```java
public class TextCodec implements Codec<MatchingCommand, MatchingEvent> {

    private final ObjectMapper mapper;
    private final MutableMatchingCommand mutableCommand; // reusable decode target
    private final MutableMatchingEvent mutableEvent;     // reusable decode target

    public TextCodec() {
        this.mapper = new ObjectMapper();
        this.mutableCommand = new MutableMatchingCommand();
        this.mutableEvent = new MutableMatchingEvent();
    }

    @Override
    public int encode(MatchingCommand command, ByteBuffer buffer, int offset) {
        // Encode as: "commandType=1|sessionId=42|instrumentId=1|..."
        StringBuilder sb = new StringBuilder();
        sb.append("commandType=").append(command.commandType());
        sb.append("|sessionId=").append(command.sessionId());
        sb.append("|instrumentId=").append(command.instrumentId());
        sb.append("|orderId=").append(command.orderId());
        sb.append("|side=").append(command.side());
        sb.append("|orderType=").append(command.orderType());
        sb.append("|accountId=").append(command.accountId());
        sb.append("|firmId=").append(command.firmId());
        sb.append("|price=").append(command.price());
        sb.append("|stopPrice=").append(command.stopPrice());
        sb.append("|quantity=").append(command.quantity());
        sb.append("|displayQuantity=").append(command.displayQuantity());
        sb.append("|minQuantity=").append(command.minQuantity());
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        buffer.position(offset);
        buffer.put(bytes);
        return bytes.length;
    }

    @Override
    public MatchingCommand decodeCommand(ByteBuffer buffer, int offset) {
        // Parse key=value pairs separated by '|'
        // Populate mutableCommand fields
        return mutableCommand;
    }
}
```

**Wire format example:**

```
commandType=1|sessionId=42|instrumentId=1|orderId=2814749767106560|side=0|orderType=0|accountId=100|firmId=1|price=15000000|stopPrice=0|quantity=100|displayQuantity=0|minQuantity=0
```

### 4.14 MutableMatchingCommand

**Purpose:** Mutable POJO implementation of the `MatchingCommand` interface. Used by `InProcessTransport` (Topology A) and `TextCodec`. Also serves as the primary test implementation.

```java
public class MutableMatchingCommand implements MatchingCommand {

    private int commandType;
    private int sessionId;
    private int instrumentId;
    private long orderId;
    private int side;
    private int orderType;
    private int accountId;
    private int firmId;
    private long price;
    private long stopPrice;
    private long quantity;
    private long displayQuantity;
    private long minQuantity;

    // Accessor methods (interface implementations)
    @Override public int commandType() { return commandType; }
    @Override public int sessionId() { return sessionId; }
    // ... all other accessors

    // Mutator methods (for population)
    public MutableMatchingCommand commandType(int v) { this.commandType = v; return this; }
    public MutableMatchingCommand sessionId(int v) { this.sessionId = v; return this; }
    // ... all other mutators (fluent builder pattern)

    /** Resets all fields to zero for object reuse. */
    public void reset() { /* zero all fields */ }
}
```

### 4.15 MutableMatchingEvent

**Purpose:** Mutable POJO implementation of `MatchingEvent`. Same pattern as `MutableMatchingCommand`.

```java
public class MutableMatchingEvent implements MatchingEvent {

    private int eventType;
    private long orderId;
    private int execType;
    private long fillPrice;
    private long fillQuantity;
    private long leavesQuantity;
    private long cumulativeQuantity;

    // Accessor methods (interface implementations)
    @Override public int eventType() { return eventType; }
    @Override public long orderId() { return orderId; }
    // ... all other accessors

    // Mutator methods (fluent builder)
    public MutableMatchingEvent eventType(int v) { this.eventType = v; return this; }
    // ... all other mutators

    public void reset() { /* zero all fields */ }
}
```

### 4.16 MutableBookChanged

**Purpose:** Mutable POJO implementation of `BookChanged`. Pre-allocates bid/ask price and quantity arrays at construction time based on configured depth.

```java
public class MutableBookChanged implements BookChanged {

    private int instrumentId;
    private int bidLevelCount;
    private int askLevelCount;
    private final long[] bidPrices;
    private final long[] bidQuantities;
    private final long[] askPrices;
    private final long[] askQuantities;

    public MutableBookChanged(int maxDepth) {
        this.bidPrices = new long[maxDepth];
        this.bidQuantities = new long[maxDepth];
        this.askPrices = new long[maxDepth];
        this.askQuantities = new long[maxDepth];
    }

    // Accessors from BookChanged interface
    @Override public int instrumentId() { return instrumentId; }
    @Override public long bidPrice(int level) { return bidPrices[level]; }
    // ...

    // Mutators
    public void instrumentId(int id) { this.instrumentId = id; }
    public void setBidLevel(int level, long price, long quantity) { ... }
    public void setAskLevel(int level, long price, long quantity) { ... }

    public void reset() { bidLevelCount = 0; askLevelCount = 0; }
}
```

### 4.17 FrameCodec

**Purpose:** Stateless utility for reading and writing length-prefixed frames over NIO byte buffers. Used by `SocketTransport`.

```java
public final class FrameCodec {

    /** Header size: 4-byte big-endian length prefix. */
    public static final int HEADER_SIZE = 4;

    /**
     * Writes the length header at the start of the buffer.
     *
     * @param buffer      the buffer to write to
     * @param payloadSize the size of the payload in bytes
     */
    public static void writeHeader(ByteBuffer buffer, int payloadSize) {
        buffer.putInt(0, payloadSize);
    }

    /**
     * Reads the length header from the buffer.
     *
     * @param buffer the buffer to read from
     * @return the payload size, or -1 if insufficient data
     */
    public static int readHeader(ByteBuffer buffer) {
        if (buffer.remaining() < HEADER_SIZE) return -1;
        return buffer.getInt();
    }
}
```

---

## 5. Configuration

| Config Key | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.transport.type` | Enum | `IN_PROCESS` | Transport implementation: `IN_PROCESS`, `SOCKET`, `HIGH_PERF` |
| `market.codec.type` | Enum | `SBE` | Codec implementation: `SBE`, `TEXT`; ignored when transport is `IN_PROCESS` |
| `market.transport.inbound-queue-capacity` | int | `4096` | JCTools queue capacity (must be power of 2); applies to both command and event queues |
| `market.transport.socket.host` | String | `localhost` | Remote host for socket transport (client mode) |
| `market.transport.socket.port` | int | `7001` | Remote port for socket transport |
| `market.transport.socket.bind-host` | String | `0.0.0.0` | Bind address for socket transport (server mode) |
| `market.transport.socket.bind-port` | int | `7001` | Bind port for socket transport (server mode) |
| `market.transport.socket.max-frame-size` | int | `8192` | Maximum wire frame size in bytes (including length header) |
| `market.transport.socket.send-buffer-size` | int | `65536` | TCP send buffer size (SO_SNDBUF) |
| `market.transport.socket.recv-buffer-size` | int | `65536` | TCP receive buffer size (SO_RCVBUF) |
| `market.transport.socket.tcp-no-delay` | boolean | `true` | Disable Nagle's algorithm (TCP_NODELAY) |
| `market.transport.high-perf.channel` | String | `aeron:ipc` | Aeron channel URI; `aeron:ipc` for IPC, `aeron:udp?endpoint=host:port` for UDP |
| `market.transport.high-perf.stream-id` | int | `1001` | Aeron stream ID for command channel |
| `market.transport.high-perf.event-stream-id` | int | `1002` | Aeron stream ID for event channel |
| `market.transport.high-perf.embedded-driver` | boolean | `true` | Whether to start an embedded Aeron MediaDriver |
| `market.transport.high-perf.driver-dir` | String | `/dev/shm/aeron` | Aeron MediaDriver directory |
| `market.persistence.log-path` | String | `./data/log` | Chronicle Queue directory for DurableTransport |
| `market.persistence.sequencer-log-path` | String | `./data/sequencer-log` | Chronicle Queue directory for sequencer command log |
| `market.persistence.book-changed-log-path` | String | `./data/book-changed-log` | Chronicle Queue directory for BookChanged event log |

---

## 6. Metrics

| Metric Name | Type | Description |
|------------|------|-------------|
| `transport.commands.sent` | Counter | Total commands sent through the transport |
| `transport.commands.rejected` | Counter | Commands rejected due to backpressure (send returned false) |
| `transport.events.received` | Counter | Total events received (polled) from the transport |
| `transport.decode.errors` | Counter | Malformed frames that failed codec decode |
| `transport.connection.lost` | Counter | Socket/Aeron connection losses detected |
| `transport.connection.established` | Counter | Socket/Aeron connections successfully established |
| `transport.frame.bytes.sent` | Counter | Total bytes sent over wire (socket/Aeron only) |
| `transport.frame.bytes.received` | Counter | Total bytes received from wire (socket/Aeron only) |
| `transport.durable.appends` | Counter | Total commands appended to durable log |
| `transport.durable.append.latency.ns` | Gauge | Last observed Chronicle Queue append latency in nanoseconds |
| `queue.inbound.size` | Gauge | Current depth of the inbound command queue (InProcessTransport) |
| `queue.outbound.size` | Gauge | Current depth of the per-session outbound event queue |
| `queue.inbound.overflow` | Counter | Command queue overflow count (per overflow policy) |
| `queue.outbound.overflow` | Counter | Event queue overflow count |

All hot-path counters use Agrona `CountersManager` off-heap slots. The `MetricsReporter` in `market-app` bridges these values to the Micrometer registry on a background thread. No allocation occurs on the transport thread when incrementing counters.

---

## 7. Module Dependencies

| Dependency | Scope | Justification |
|-----------|-------|---------------|
| `market-api` | Compile | `Transport<C,E>`, `Codec<C,E>` interfaces, `MatchingCommand`, `MatchingEvent`, `BookChanged`, `PriceReference`, `RfqCommand`, `RfqEvent` accessor interfaces, domain enums |
| JCTools | Compile | `MpscArrayQueue`, `SpscArrayQueue` for `InProcessTransport` |
| Real Logic SBE (sbe-tool) | Maven plugin | Generates flyweight encoder/decoder Java sources from XML schema at `generate-sources` phase |
| Agrona | Compile (transitive via SBE) | `UnsafeBuffer`, `DirectBuffer` for zero-copy SBE encoding; `CountersManager` for off-heap metrics counters |
| Aeron | Compile (optional) | `Publication`, `Subscription`, `MediaDriver` for `HighPerfTransport`; not required in Topology A/B |
| Chronicle Queue | Compile (optional) | `ExcerptAppender`, `ExcerptTailer` for `DurableTransport`, `SequencerLogTransport`, `BookChangedLogTransport`; not required in Topology A |
| Jackson Databind | Compile (transitive via Spring Boot) | Key=value serialization in `TextCodec`; not used on the hot path |
| JUnit 5 | Test | Unit testing |
| AssertJ | Test | Test assertions |
| Mockito | Test | Mocking transport consumers and codecs |

**Note:** Aeron and Chronicle Queue are declared as optional Maven dependencies. They are present at runtime only when the corresponding transport type is configured. In Topology A (single-process), neither is required.

**No dependency on:** `market-session`, `market-matching`, `market-rfq`, `market-app`, Spring Boot, QuickFIX/J, or any other business-logic module. This module is purely infrastructure.

---

## 8. SBE Schema and Code Generation

The SBE XML schema lives at `market-transport/src/main/resources/sbe/market.xml`. The `sbe-tool` Maven plugin generates Java flyweight classes during the `generate-sources` phase. Generated sources are written to `market-transport/target/generated-sources/java/`.

**RFQ messages at schema version 12 (T-0355).** `RfqCommand` (template 5) carries an RFQ list's lines as a `lines` group after `namedDealers` (each line its RFQ id, quantity, expiry, instrument, account, side, QuoteType, its place in the request, `lineNumber` at offset 34 (T-0379; 0 reads as index + 1), and its named firms as a nested `lineDealers` group), written only for a list or a pass of several lines; `RfqCommandCodec.decode` reads it only when the entry goes on past the named dealers, so a version 10 or 11 entry reads as no lines. `RfqEvent` (template 6) carries `groupIndex` and `groupSize` in its former padding (offsets 100 and 102); `RfqEventCodec` reads them as 0 for an entry of version 11 or before.

**MatchingEvent at schema version 16 (T-0387).** `MatchingEvent` (template 2) gains `replaceFill` (uint8, offset 149, id 18, in the block's padding; block length 152, `sinceVersion="16"`): 1 on a fill a cancel/replace makes against the book as it is applied, on the replaced order's side, else 0. `SbeCodec` writes it and `FlyweightMatchingEvent.isReplaceFill()` reads it as true only for 1. The event log carries it as a trailing byte after the side (`EventLogWriter`, `EventLogRecordCodec`), read as 0 from an older entry; an older reader ignores it. `MutableMatchingEvent` and the cluster's copy carry it. RFQ journal entries are now written as version 16 with unchanged blocks, so a reader older than schema 16 refuses them (`RfqEventCodec`), and the event feed is upgraded with the venue.

**The event log's command stamp (T-0404).** Each event-log entry ends, after the replace-fill byte, with the sequence number of the command that wrote it (`long`) and the entry's index within the command (`int`): 0 and -1 for an entry no command counts, and on the recovery fence (now in the full layout) the last command recovery applied. Only matching's recovery reads them (`EventLogWriter.scanTail`); `EventLogRecordCodec` stops at the replace-fill byte, so every reader here is unchanged, and the SBE `MatchingEvent` does not carry them.

**RfqCommand and RfqBestExecution at schema version 15 (T-0312).** `RfqCommand` gains `responseSide` (uint8, offset 116, in the block's padding; block length 120, `sinceVersion="15"`): the side a requester's hit or counter names, 1 buy, 2 sell, 0 none. A command-log entry has no version; an older entry reads its zeroed padding as 0, a version 9 entry the null value, read as 0 (`RfqCommandCodec.Logged.responseSide`). `RfqBestExecution` (template 11) gains `tradeSide` (int8, offset 150, id 62, `sinceVersion="15"`): 0 none, 1 buy, 2 sell; `RfqBestExecutionCodec.decode` reads it from a version 15 entry only (the journal's encode buffer is shared, so older padding may hold anything) and maps any other value to 0. `RfqEvent` is unchanged but written as version 15 (block 128), so a reader older than schema 15 can't read it and the event feed is upgraded with the venue.

**RfqEvent at schema version 14 (T-0357).** `RfqEvent` gains `counterPrice` (int64, offset 120; block length 128): a counter's price on a dealer's status answer about its countered quote, else 0. `RfqEventCodec.decode` reads version 13 by its 120-byte block and 10 to 12 by 112, `counterPrice` 0 for each. A reader older than schema 14 can't read a schema 14 entry, so the event feed is upgraded with the venue.

**RfqEvent at schema version 13 (T-0313).** `RfqEvent` gains `counterpartyId` (int32, offset 112; block length 120): the other side's participant id when the RFQ's disclosure model names it, else 0. Entries carry no SBE header, so `RfqEventCodec.decode` reads each by its own version's block length: 112 for versions 10 to 12, 120 for 13. An entry of version 12 or before reads `counterpartyId` as 0. The codec refuses an entry of a version above its own with an exception naming the version, so a rollback over a newer journal fails loudly. A reader older than schema 13 can't read a schema 13 entry, so the event feed is upgraded with the venue.

### SBE Schema Structure

```xml
<sbe:messageSchema package="com.soliscode.market.transport.codec.sbe.generated"
                    id="1" version="1" semanticVersion="1.0"
                    byteOrder="littleEndian">

  <!-- MatchingCommand: 72 bytes -->
  <sbe:message name="MatchingCommand" id="1">
    <field name="commandType"     id="1"  type="uint8"/>
    <field name="sessionId"       id="2"  type="uint16"/>
    <field name="instrumentId"    id="3"  type="int32"/>
    <field name="orderId"         id="4"  type="int64"/>
    <field name="side"            id="5"  type="uint8"/>
    <field name="orderType"       id="6"  type="uint8"/>
    <field name="accountId"       id="7"  type="int32"/>
    <field name="firmId"          id="12" type="int32"/>
    <field name="price"           id="8"  type="int64"/>
    <field name="stopPrice"       id="9"  type="int64"/>
    <field name="quantity"        id="10" type="int64"/>
    <field name="displayQuantity" id="13" type="int64"/>
    <field name="minQuantity"     id="11" type="int64"/>
  </sbe:message>

  <!-- MatchingEvent: 44 bytes -->
  <sbe:message name="MatchingEvent" id="2">
    <field name="eventType"           id="1" type="uint8"/>
    <field name="orderId"             id="2" type="int64"/>
    <field name="execType"            id="3" type="uint8"/>
    <field name="fillPrice"           id="4" type="int64"/>
    <field name="fillQuantity"        id="5" type="int64"/>
    <field name="leavesQuantity"      id="6" type="int64"/>
    <field name="cumulativeQuantity"  id="7" type="int64"/>
  </sbe:message>

  <!-- BookChanged: variable length (8 + levels * 16 per side) -->
  <sbe:message name="BookChanged" id="3">
    <field name="instrumentId"  id="1" type="int32"/>
    <field name="bidLevelCount" id="2" type="uint8"/>
    <field name="askLevelCount" id="3" type="uint8"/>
    <group name="bidLevels" id="4" dimensionType="groupSizeEncoding">
      <field name="price"    id="5" type="int64"/>
      <field name="quantity" id="6" type="int64"/>
    </group>
    <group name="askLevels" id="7" dimensionType="groupSizeEncoding">
      <field name="price"    id="8" type="int64"/>
      <field name="quantity" id="9" type="int64"/>
    </group>
  </sbe:message>

  <!-- PriceReference: 24 bytes -->
  <sbe:message name="PriceReference" id="4">
    <field name="instrumentId"  id="1" type="int32"/>
    <field name="bestBidPrice"  id="2" type="int64"/>
    <field name="bestAskPrice"  id="3" type="int64"/>
  </sbe:message>

</sbe:messageSchema>
```

**Generated output:** For each `<sbe:message>`, the SBE compiler generates an `Encoder` and `Decoder` class pair (e.g., `MatchingCommandEncoder`, `MatchingCommandDecoder`). These are internal to `market-transport` and not exported to other modules. Other modules interact with `MatchingCommand`, `MatchingEvent`, etc. only through the accessor interfaces defined in `market-api`.

---

## 9. Design Notes

### Transport x Codec Compatibility Matrix

| Transport | SbeCodec | TextCodec | No Codec |
|-----------|----------|-----------|----------|
| `InProcessTransport` | N/A | N/A | Objects by reference |
| `SocketTransport` | Supported | Supported | -- |
| `HighPerfTransport` | Supported | Rejected at construction | -- |
| `DurableTransport` | Internal (always SBE) | Inner transport may use TextCodec | -- |

### Allocation Profile by Transport

| Transport | Hot-path allocations | Notes |
|-----------|---------------------|-------|
| `InProcessTransport` | Zero (object reuse via pools in calling layers) | No encoding; reference passing |
| `SocketTransport` + `SbeCodec` | Zero (pre-allocated buffers) | Flyweight encode/decode |
| `SocketTransport` + `TextCodec` | Per-call String/byte[] allocation | Development only |
| `HighPerfTransport` + `SbeCodec` | Zero (pre-allocated buffers) | Aeron IPC/UDP + flyweight |
| `DurableTransport` | Zero (SBE encode into pre-allocated buffer) | Chronicle Queue append is zero-alloc |

### SequencedCommand Frame Format

The sequencer writes frames to Chronicle Queue with the following layout:

```
+---------------------------+------------------------------+
| 8-byte sequence number    | N-byte command payload       |
| (long, little-endian)     | (original SBE bytes verbatim)|
+---------------------------+------------------------------+
```

`SequencerLogTransport` reads these frames, extracts the sequence number, and decodes the command payload using `SbeCodec.decodeCommand()`.

### Flyweight Lifecycle and Validity

All flyweight implementations (`FlyweightMatchingCommand`, `FlyweightMatchingEvent`, etc.) are backed by the underlying buffer. The validity rules are:

1. A flyweight is valid from the time it is returned by a `decode`/`decodeCommand` call until the next `decode`/`decodeCommand` call on the same `SbeCodec` instance.
2. Callers that need to retain data across decode boundaries must copy fields into a `MutableMatchingCommand` or `MutableMatchingEvent`.
3. The `InProcessTransport` does not use flyweights -- it passes `MutableMatchingCommand`/`MutableMatchingEvent` POJOs by reference.

### Mutable POJOs and Object Pooling

The `MutableMatchingCommand`, `MutableMatchingEvent`, `MutableBookChanged`, and `MutablePriceReference` classes support the `reset()` method for object reuse. In Topology A, the session layer pre-allocates a pool of mutable command/event objects and recycles them after the consumer has processed each message. This eliminates per-order heap allocation on the critical path even without SBE encoding.

### Connection Management

Transport connection establishment and reconnection are not handled within `market-transport` itself. The `market-app` module uses Spring Retry (`@Retryable` with exponential backoff) to manage connection lifecycle. `SocketTransport` and `HighPerfTransport` expose `close()` and report connection loss via return codes; they do not autonomously reconnect.

### Chronicle Queue Roll Policy

`DurableTransport` and `SequencerLogTransport` use Chronicle Queue's daily roll policy by default. The sequencer's snapshot mechanism records the current log position, enabling log trimming of segments that predate the latest snapshot. Roll configuration is controlled by Chronicle Queue's standard settings and is transparent to the transport layer.
