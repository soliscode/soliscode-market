# market-sequencer Module Design

> Java design for the `market-sequencer` module -- the command sequencing and durable logging layer. Assigns monotonic sequence numbers, writes the durable command log, and provides the log as the sole input to the matching layer. Single-threaded per matching shard. No business logic -- purely ordering, durability, and log ownership.

**Package:** `com.soliscode.market.sequencer`

---

## 1. Module Constraints

| Constraint | Rationale |
|-----------|-----------|
| Annotation-free | No Spring, no QuickFIX/J annotations. All framework wiring happens in `market-app`. |
| Schema-agnostic | The sequencer never reads or interprets the command payload. Bytes are copied verbatim. Changes to the `MatchingCommand` schema require no change to the sequencer. |
| Single-threaded per shard | One `SequencerProcessor` thread per matching shard. No locking needed. |
| Depends on `market-api` and `market-transport` | Sole exception to the rule that modules depend only on `market-api`. The sequencer wraps Chronicle Queue directly (ADR 010). |
| No business logic | The sequencer assigns sequence numbers, appends to the log, and routes admin-command frames. No validation, no field inspection beyond frame-type discrimination, no routing of MatchingCommand payloads. |
| Not created in Topology A | In single-process mode, the sequencer is embedded as a trivial counter with no separate thread and no durable log. `InProcessTransport` passes command references directly. |

---

## 2. Package Structure

```
com.soliscode.market.sequencer/
    SequencerProcessor.java               -- Single-threaded event loop per shard
    SequencerAdminCommandHandler.java     -- Handles AdminCommand frames arriving at the sequencer
    SequencerLogWriter.java               -- Chronicle Queue appender; writes SequencedCommand frames
    SequenceNumberStore.java              -- Persists/reads last-assigned sequence number
    EmbeddedSequencer.java                -- Topology A: trivial in-process counter (no thread, no log)
    SequencerMetrics.java                 -- Agrona counter slot descriptors for sequencer metrics
```

Note: `SequencerLogTransport` lives in `com.soliscode.market.transport` (the `market-transport` module), not in this package. It is the read-side complement to `SequencerLogWriter` and is consumed by the matching layer.

---

## 3. Class Inventory

| Class | Type | Responsibility |
|-------|------|---------------|
| `SequencerProcessor` | Final class | Single-threaded event loop; drains inbound `MpscArrayQueue`; inspects 1-byte frame type prefix; assigns sequence numbers; delegates to `SequencerLogWriter`; routes admin-command frames to `SequencerAdminCommandHandler`; runs in Topology B/C only |
| `SequencerAdminCommandHandler` | Final class | Processes `AdminCommand` frames arriving at the sequencer; validates fencing token; delegates to the appropriate admin action (instrument state transition or kill switch) by invoking the response callback; runs on the sequencer thread |
| `SequencerLogWriter` | Final class | Wraps Chronicle Queue `ExcerptAppender`; writes `SequencedCommand` frames (8-byte sequence number header + original payload bytes verbatim); handles flush and close |
| `SequenceNumberStore` | Final class | Reads/writes last-assigned sequence number to a metadata file; read on restart to resume from the correct position |
| `EmbeddedSequencer` | Final class | Topology A: in-process counter that assigns sequence numbers without a separate thread and without durable logging; implements the same inbound interface as `SequencerProcessor` |
| `SequencerMetrics` | Final class | Static constants defining Agrona counter slot names; helper methods to claim slots from a `CountersManager` |

---

## 4. Interface Contracts

### 4.1 Inbound Contract

The sequencer consumes frames from one or more session threads (and from the `AdminCommandListener` in Topology B/C) via a shared `MpscArrayQueue<java.nio.ByteBuffer>`. Each buffer begins with a 1-byte frame type prefix:

| Frame type byte | Meaning |
|-----------------|---------|
| `0x01` | `MatchingCommand` (existing) — raw encoded bytes, 72 bytes SBE payload after the prefix |
| `0x02` | `AdminCommand` (new) — raw encoded admin command bytes after the prefix |

The sequencer inspects only the first byte to discriminate frame type. For `MatchingCommand` frames, the remaining bytes are copied verbatim into the log. For `AdminCommand` frames, the bytes are also appended to the log (for deterministic ordering and replay) and additionally dispatched to `SequencerAdminCommandHandler` for synchronous response.

```java
// Inbound queue -- provided by market-app wiring
// Session threads and AdminCommandListener call offer(); SequencerProcessor calls drain()
org.jctools.queues.MpscArrayQueue<java.nio.ByteBuffer> inboundQueue;
```

**Backpressure:** If the inbound queue is full, `offer()` returns `false`. The session thread handles this by sending `ExecutionReport(OrdStatus=Rejected, OrdRejReason=99, Text="Throttled -- internal queue full")` to the FIX client. The `AdminCommandListener` returns `AdminResponse(TIMEOUT)` to the admin process.

### 4.2 Admin Response Callback

Admin command frames carry a response callback alongside the frame bytes. The `AdminCommandListener` places a `java.util.function.Consumer<AdminResponse>` into a wrapper object enqueued on the MPSC queue. After `SequencerProcessor` appends the admin command frame to the log and assigns it a sequence number, it calls this callback with `AdminResponse(OK, seqNo=N, correlationId=C)`. The callback is called exclusively from the sequencer thread; no additional synchronization is needed.

### 4.3 Outbound Contract

The sequencer produces a durable `SequencedCommand` log (Chronicle Queue). The matching layer (both primary and standby) tails this log via `SequencerLogTransport` (defined in `market-transport`).

**SequencedCommand frame layout:**

```
+------------------+------------------------------------+
| Sequence Number  | Original Payload (verbatim bytes)  |
| int64 (8 bytes)  | N bytes (72 for MatchingCommand,   |
|                  | 28 for AdminCommand)               |
+------------------+------------------------------------+
```

The sequence number is a monotonically increasing `long`, gap-free within a shard. The payload is not inspected, modified, or validated by the sequencer beyond reading the 1-byte frame type prefix (which is part of the prepended framing and not part of the SBE payload).

---

## 5. Class Details

### 5.1 SequencerProcessor

The core event loop. One instance per matching shard. Runs in its own dedicated thread (Topology B/C only).

```java
/**
 * Single-threaded sequencer event loop.
 *
 * <p>Drains the inbound MPSC queue, inspects the 1-byte frame type prefix,
 * assigns a monotonic sequence number to each frame, and appends it to the
 * durable log via {@code SequencerLogWriter}. For AdminCommand frames
 * (frame type {@code 0x02}), also invokes the response callback via
 * {@code SequencerAdminCommandHandler} after appending.</p>
 *
 * <p>Thread safety: NOT thread-safe. Runs on a single dedicated thread.
 * The inbound queue is MPSC-safe (multiple session and admin threads write).</p>
 */
public final class SequencerProcessor implements Runnable {

    private static final byte FRAME_TYPE_MATCHING_COMMAND = 0x01;
    private static final byte FRAME_TYPE_ADMIN_COMMAND    = 0x02;

    private final MpscArrayQueue<FrameEnvelope> inboundQueue;
    private final SequencerLogWriter logWriter;
    private final SequencerAdminCommandHandler adminHandler;
    private final SequenceNumberStore sequenceNumberStore;
    private final LeaseManager leaseManager;
    private final boolean leaseCheckOnWrite;
    private final int shardId;
    private long nextSequenceNumber;
    private volatile boolean running;

    // Pre-allocated Agrona buffer used to wrap inbound ByteBuffers before calling append().
    // Allocated once at construction; wrap() is a pointer assignment with no heap allocation.
    private final org.agrona.concurrent.UnsafeBuffer receiveBuffer =
            new org.agrona.concurrent.UnsafeBuffer();

    // Agrona counter slots (written by this thread, read by MetricsReporter)
    private final CountersManager countersManager;
    private final int commandsSequencedSlot;
    private final int drainBatchSizeSlot;

    /**
     * @param inboundQueue         MPSC queue from session threads and AdminCommandListener
     * @param logWriter            durable log appender
     * @param adminHandler         handles AdminCommand frames (frame type 0x02)
     * @param sequenceNumberStore  persists last sequence number for recovery
     * @param leaseManager         lease guard for fencing-on-write (Topology B/C)
     * @param leaseCheckOnWrite    when true, verifies lease before each append
     * @param shardId              logical shard identifier (for metrics tagging)
     * @param countersManager      Agrona counters for off-heap metrics
     */
    public SequencerProcessor(
            MpscArrayQueue<FrameEnvelope> inboundQueue,
            SequencerLogWriter logWriter,
            SequencerAdminCommandHandler adminHandler,
            SequenceNumberStore sequenceNumberStore,
            LeaseManager leaseManager,
            boolean leaseCheckOnWrite,
            int shardId,
            CountersManager countersManager) {
        this.inboundQueue = inboundQueue;
        this.logWriter = logWriter;
        this.adminHandler = adminHandler;
        this.sequenceNumberStore = sequenceNumberStore;
        this.leaseManager = leaseManager;
        this.leaseCheckOnWrite = leaseCheckOnWrite;
        this.shardId = shardId;
        this.countersManager = countersManager;
        this.nextSequenceNumber = sequenceNumberStore.read() + 1;
        this.running = true;
        this.commandsSequencedSlot = SequencerMetrics.claimCommandsSequenced(
                countersManager, shardId);
        this.drainBatchSizeSlot = SequencerMetrics.claimDrainBatchSize(
                countersManager, shardId);
    }

    @Override
    public void run() {
        while (running) {
            int drained = drainBatch();
            if (drained == 0) {
                Thread.onSpinWait();
            }
        }
        // Graceful shutdown: drain remaining commands
        drainBatch();
        logWriter.flush();
        sequenceNumberStore.write(nextSequenceNumber - 1);
    }

    private int drainBatch() {
        int count = inboundQueue.drain(this::processFrame, DRAIN_LIMIT);
        if (count > 0) {
            countersManager.setCounterValue(drainBatchSizeSlot, count);
        }
        return count;
    }

    private void processFrame(FrameEnvelope envelope) {
        if (leaseCheckOnWrite && !leaseManager.isHeld()) {
            logger.fatal("Sequencer lost lease before write at seqNo {}; terminating",
                    nextSequenceNumber);
            System.exit(1);
        }
        long seqNo = nextSequenceNumber++;
        receiveBuffer.wrap(envelope.payload());
        int payloadLength = envelope.payload().remaining();
        logWriter.append(seqNo, receiveBuffer, payloadLength);
        countersManager.setCounterValue(commandsSequencedSlot, seqNo);

        if (envelope.frameType() == FRAME_TYPE_ADMIN_COMMAND) {
            adminHandler.onSequenced(seqNo, envelope.adminCommand(), envelope.responseCallback());
        }
    }

    public void stop() {
        running = false;
    }

    /** Drain limit per spin iteration -- tunable. */
    private static final int DRAIN_LIMIT = 256;
}
```

**`FrameEnvelope` — inbound queue element:**

```java
/**
 * Wrapper placed on the inbound MPSC queue by the session layer or AdminCommandListener.
 *
 * <p>For MatchingCommand frames: {@code frameType=0x01}, {@code adminCommand=null},
 * {@code responseCallback=null}.</p>
 * <p>For AdminCommand frames: {@code frameType=0x02}, {@code adminCommand} is the
 * decoded {@code AdminCommand} record, {@code responseCallback} is the
 * {@code Consumer<AdminResponse>} that delivers the response to the waiting
 * {@code AdminCommandListener} or {@code InProcessAdminTransport}.</p>
 */
public record FrameEnvelope(
    byte frameType,
    java.nio.ByteBuffer payload,
    AdminCommand adminCommand,                        // null for MatchingCommand frames
    java.util.function.Consumer<AdminResponse> responseCallback  // null for MatchingCommand frames
) {}
```

**Key design decisions:**

- **Spin-wait idle strategy:** When the queue is empty, `Thread.onSpinWait()` is used. This yields to the CPU without a context switch, appropriate for a latency-sensitive dedicated thread. An alternative `IdleStrategy` (e.g., Agrona `BackoffIdleStrategy`) can be injected via configuration if CPU conservation is preferred over latency.
- **Batch drain:** Up to `DRAIN_LIMIT` (256) commands are drained per iteration. This amortizes the cost of checking the queue and allows the Chronicle Queue appender to batch writes within a single acquire-release cycle.
- **No periodic flush:** Chronicle Queue memory-maps the log. Data is visible to tailers (matching layer) as soon as the appender writes it. An explicit `flush()` is called only on shutdown.
- **Sequence number persistence:** The current sequence number is written to `SequenceNumberStore` only on shutdown (not per-command). On crash recovery, the sequence number is recovered from the Chronicle Queue log tail position, which is authoritative. The metadata file is an optimization to avoid scanning the entire log.
- **Lease check on write (Topology B/C):** Before each `logWriter.append()`, `SequencerProcessor` checks `leaseManager.isHeld()`. If the check fails, the process terminates via `System.exit(1)`. This fencing-on-write guard prevents a paused former-primary sequencer from appending duplicate sequence numbers after a new sequencer primary has acquired the lease (ADR 010).

### 5.2 SequencerAdminCommandHandler

Handles `AdminCommand` frames after `SequencerProcessor` has assigned them a sequence number and written them to the log. This class is called exclusively from the sequencer thread.

```java
/**
 * Processes AdminCommand frames that arrive at the sequencer.
 *
 * <p>AdminCommand messages (Feature 021) bypass normal MatchingCommand sequencing
 * in one sense: they originate outside the session layer and arrive directly on
 * the inbound MPSC queue via {@code AdminCommandListener}. However, they are
 * appended to the Chronicle Queue log in strict sequence order alongside
 * MatchingCommand frames so that the matching layer sees them in deterministic
 * order. {@code SequencerProcessor} calls {@link #onSequenced} after the
 * frame has been appended and the sequence number assigned.</p>
 *
 * <p>{@code SequencerAdminCommandHandler} does NOT apply admin business logic
 * (instrument state transitions, kill switch). It only:</p>
 * <ol>
 *   <li>Validates the fencing token on state-mutating commands (Rule AD-15).</li>
 *   <li>Constructs and delivers the synchronous {@code AdminResponse(OK, seqNo=N)}
 *       to the waiting admin process via the callback.</li>
 * </ol>
 * <p>The matching layer's {@code AdminCommandProcessor} applies the actual
 * business logic when it reads the frame from the sequencer log.</p>
 *
 * <p>Thread safety: NOT thread-safe. Called exclusively from the sequencer thread
 * (the same thread that runs {@code SequencerProcessor}).</p>
 */
public final class SequencerAdminCommandHandler {

    private final LeaseManager leaseManager;

    /**
     * @param leaseManager the sequencer's own lease manager; used to validate the
     *                     fencing token before issuing a sequencer-level acknowledgement
     *                     for state-mutating admin commands in Topology B/C
     */
    public SequencerAdminCommandHandler(LeaseManager leaseManager) {
        this.leaseManager = leaseManager;
    }

    /**
     * Called by {@code SequencerProcessor} after a frame has been successfully
     * appended to the Chronicle Queue log and assigned sequence number {@code seqNo}.
     *
     * <p>For state-mutating command types ({@code AdminCommandType.isSequenced()})
     * this method checks that the sequencer holds the lease before acknowledging.
     * If the lease is not held, {@code AdminResponse(NOT_LEADER)} is returned and
     * the frame that was already written is harmless -- the matching layer will
     * apply it idempotently, but the admin process knows not to rely on it.</p>
     *
     * <p>For read-only command types ({@code commandType >= 20}) this method returns
     * {@code AdminResponse(OK, seqNo)} without a lease check -- read-only queries
     * do not flow through the sequencer in the normal path and would not reach here,
     * but the guard is present for completeness.</p>
     *
     * @param seqNo            the sequence number assigned to this frame
     * @param command          the decoded {@code AdminCommand}
     * @param responseCallback callback to deliver {@code AdminResponse} to the
     *                         waiting {@code AdminCommandListener} or
     *                         {@code InProcessAdminTransport}
     */
    public void onSequenced(
            long seqNo,
            AdminCommand command,
            java.util.function.Consumer<AdminResponse> responseCallback) {

        if (command.commandType().isStateMutating() && !leaseManager.isHeld()) {
            responseCallback.accept(
                AdminResponse.notLeader(command.correlationId()));
            return;
        }
        responseCallback.accept(
            AdminResponse.ok(command.correlationId(), seqNo));
    }
}
```

**Constructor dependencies:**

| Parameter | Type | Source (wired by `market-app`) |
|-----------|------|-------------------------------|
| `leaseManager` | `LeaseManager` | Sequencer-namespaced `EtcdLeaseManager` (Topology B/C) or `InMemoryLeaseManager` (Topology A) |

**Thread safety:** Single-threaded. `onSequenced()` is called only from the `SequencerProcessor` event loop thread. No internal synchronization is required.

**Integration with `SequencerProcessor`:**

`SequencerAdminCommandHandler` is constructed by `market-app` and injected into `SequencerProcessor` at construction time. `SequencerProcessor` calls `adminHandler.onSequenced(seqNo, envelope.adminCommand(), envelope.responseCallback())` immediately after `logWriter.append()` returns for any frame with `frameType == 0x02`. The handler never reads the Chronicle Queue log directly.

**Topology A behaviour:**

In Topology A, `EmbeddedSequencer` handles all command types inline. `SequencerAdminCommandHandler` is not instantiated in Topology A. The `InProcessAdminTransport` calls `SequencerAdminCommandHandler.onSequenced()` directly (via the `EmbeddedSequencer` path) after `AtomicLong.incrementAndGet()` assigns the sequence number. The `market-app` `AdminConfiguration` wires this path when `transport.type=IN_PROCESS`.

### 5.3 SequencerLogWriter

Wraps Chronicle Queue's `ExcerptAppender` to write `SequencedCommand` frames.

```java
/**
 * Writes SequencedCommand frames to a Chronicle Queue log.
 *
 * <p>Each frame consists of an 8-byte sequence number header followed by
 * the original command payload bytes (copied verbatim). The writer never
 * reads or interprets the payload.</p>
 *
 * <p>Thread safety: NOT thread-safe. Called exclusively by {@code SequencerProcessor}.</p>
 */
public final class SequencerLogWriter implements AutoCloseable {

    private final ChronicleQueue queue;
    private final ExcerptAppender appender;

    /**
     * @param logPath filesystem path for the Chronicle Queue log directory
     */
    public SequencerLogWriter(String logPath) {
        this.queue = ChronicleQueue.singleBuilder(logPath)
                .rollCycle(RollCycles.HOURLY)
                .build();
        this.appender = queue.createAppender();
    }

    /**
     * Appends a SequencedCommand frame to the log.
     *
     * @param sequenceNumber the assigned monotonic sequence number
     * @param payload        the raw command bytes as an Agrona {@code DirectBuffer} (not interpreted)
     * @param payloadLength  number of bytes to copy from {@code payload} starting at offset 0
     */
    public void append(long sequenceNumber, org.agrona.DirectBuffer payload, int payloadLength) {
        try (net.openhft.chronicle.wire.DocumentContext dc = appender.writingDocument()) {
            net.openhft.chronicle.wire.Wire wire = dc.wire();
            wire.write().int64(sequenceNumber);
            wire.write().bytes(payload, 0, payloadLength);
        }
    }

    /**
     * Forces any buffered data to be written to the underlying storage.
     * Called on graceful shutdown.
     */
    public void flush() {
        // Chronicle Queue memory-maps; flush ensures OS page cache is written
        appender.pretouch();
    }

    @Override
    public void close() {
        flush();
        queue.close();
    }

    /**
     * Returns the Chronicle Queue index of the last appended entry.
     * Used by snapshot coordination to determine safe log-trim positions.
     */
    public long lastIndex() {
        return appender.lastIndexAppended();
    }
}
```

**Chronicle Queue configuration:**

| Setting | Value | Rationale |
|---------|-------|-----------|
| `rollCycle` | `HOURLY` | Limits individual log file size; enables log trimming by hour |
| Log path | `market.sequencer.log-path` (from config) | Co-located with the sequencer process |
| Wire format | Binary (Chronicle Wire) | Default Chronicle Queue wire format; minimal overhead |

### 5.4 SequenceNumberStore

Persists the last-assigned sequence number for fast recovery.

```java
/**
 * Reads/writes the last-assigned sequence number to a small metadata file.
 *
 * <p>The file contains a single 8-byte long value. Read on startup to determine
 * the starting sequence number. Written on graceful shutdown.</p>
 *
 * <p>On crash recovery, the authoritative sequence number is derived from the
 * Chronicle Queue log tail. This file is an optimization to avoid scanning the
 * entire log on a clean restart.</p>
 *
 * <p>Thread safety: NOT thread-safe. Accessed only during startup and shutdown
 * by the sequencer thread.</p>
 */
public final class SequenceNumberStore {

    private final Path metadataPath;

    /**
     * @param metadataPath path to the sequence number metadata file
     */
    public SequenceNumberStore(Path metadataPath) {
        this.metadataPath = metadataPath;
    }

    /**
     * Reads the last-assigned sequence number.
     *
     * @return the last sequence number, or 0 if the file does not exist
     *         (fresh start)
     */
    public long read() {
        if (!Files.exists(metadataPath)) {
            return 0;
        }
        try {
            byte[] bytes = Files.readAllBytes(metadataPath);
            return java.nio.ByteBuffer.wrap(bytes).getLong();
        } catch (IOException e) {
            // File corrupted -- fall back to log tail scan
            return recoverFromLogTail();
        }
    }

    /**
     * Writes the last-assigned sequence number atomically.
     *
     * <p>Uses write-to-temp + atomic rename for crash safety.</p>
     *
     * @param sequenceNumber the last-assigned sequence number
     */
    public void write(long sequenceNumber) {
        try {
            Path temp = metadataPath.resolveSibling(
                    metadataPath.getFileName() + ".tmp");
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(Long.BYTES);
            buf.putLong(sequenceNumber);
            Files.write(temp, buf.array());
            Files.move(temp, metadataPath,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(
                    "Failed to persist sequence number", e);
        }
    }

    private long recoverFromLogTail() {
        // Delegate to SequencerLogWriter.lastIndex() or scan log
        // Implementation deferred to startup recovery logic
        return 0;
    }
}
```

### 5.5 EmbeddedSequencer

Topology A only: a lightweight in-process sequencer that assigns sequence numbers without a separate thread and without durable logging.

```java
/**
 * Topology A embedded sequencer: assigns monotonic sequence numbers
 * to commands without a separate thread or durable log.
 *
 * <p>In single-process mode, the session thread calls {@code sequence()}
 * directly before passing the command to the matching layer via
 * {@code InProcessTransport}. The sequence number is embedded in
 * the command object or wrapper.</p>
 *
 * <p>For AdminCommand frames, {@code market-app} wires
 * {@code InProcessAdminTransport} to call {@code sequenceAdmin()} and
 * then invoke {@code SequencerAdminCommandHandler.onSequenced()} directly
 * on the calling thread.</p>
 *
 * <p>Thread safety: {@code sequence()} is called from multiple session
 * threads. Uses an {@code AtomicLong} for thread-safe sequence assignment.</p>
 */
public final class EmbeddedSequencer {

    private final java.util.concurrent.atomic.AtomicLong counter =
            new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * Assigns the next sequence number.
     *
     * @return a monotonically increasing sequence number
     */
    public long sequence() {
        return counter.incrementAndGet();
    }

    /**
     * Returns the last-assigned sequence number.
     * Used for metrics and diagnostics.
     */
    public long lastAssigned() {
        return counter.get();
    }
}
```

**Key difference from `SequencerProcessor`:** `EmbeddedSequencer` is called inline by session threads (multi-threaded access via `AtomicLong`), not from a dedicated thread. There is no MPSC queue, no Chronicle Queue, and no metadata file. This is a trivial counter used only in Topology A.

**AdminCommand handling in Topology A:** `InProcessAdminTransport` calls `counter.incrementAndGet()` to assign a sequence number, then calls `AdminCommandProcessor.process(command)` directly (there is no Chronicle Queue log). Because all of this happens on the calling thread within a single-process topology, there is no ordering concern. `SequencerAdminCommandHandler` is still instantiated in Topology A and called inline to maintain a consistent response path.

### 5.6 SequencerMetrics

Defines Agrona counter slot names for sequencer-specific metrics.

```java
/**
 * Agrona counter slot descriptors for sequencer metrics.
 *
 * <p>All counters are claimed at startup (no runtime allocation).
 * The sequencer thread writes; the MetricsReporter thread reads.</p>
 */
public final class SequencerMetrics {

    private SequencerMetrics() {} // utility class

    /**
     * Total commands sequenced by this shard (monotonically increasing).
     * Equal to the last-assigned sequence number.
     */
    public static int claimCommandsSequenced(
            CountersManager mgr, int shardId) {
        return mgr.allocate(
                "sequencer.commands.sequenced.shard-" + shardId);
    }

    /**
     * Last drain batch size (number of commands drained in the most
     * recent iteration). Indicates load on the sequencer.
     */
    public static int claimDrainBatchSize(
            CountersManager mgr, int shardId) {
        return mgr.allocate(
                "sequencer.drain.batch-size.shard-" + shardId);
    }

    /**
     * Inbound queue depth at last check. Written by the sequencer
     * thread after each drain. Useful for capacity monitoring.
     */
    public static int claimQueueDepth(
            CountersManager mgr, int shardId) {
        return mgr.allocate(
                "sequencer.queue.depth.shard-" + shardId);
    }

    /**
     * Sequencer-to-log append latency in nanoseconds (single sample,
     * overwritten each batch). For trending, not precise percentiles.
     */
    public static int claimAppendLatencyNanos(
            CountersManager mgr, int shardId) {
        return mgr.allocate(
                "sequencer.append.latency.ns.shard-" + shardId);
    }
}
```

---

## 6. Startup and Recovery

### 6.1 Clean Startup (Fresh)

1. `SequenceNumberStore.read()` returns 0 (no metadata file).
2. `SequencerLogWriter` creates a new Chronicle Queue log directory.
3. `SequencerProcessor` starts with `nextSequenceNumber = 1`.

### 6.2 Clean Restart (Graceful Shutdown)

1. `SequenceNumberStore.read()` returns the last-assigned sequence number N (written on shutdown).
2. `SequencerLogWriter` opens the existing Chronicle Queue log.
3. `SequencerProcessor` starts with `nextSequenceNumber = N + 1`.
4. Matching layer tailers resume from their last confirmed position.

### 6.3 Crash Recovery

1. `SequenceNumberStore.read()` may return a stale value (written only on graceful shutdown).
2. Recovery scans the Chronicle Queue log tail to find the actual last-appended sequence number N.
3. `SequencerProcessor` starts with `nextSequenceNumber = N + 1`.
4. Matching layer tailers resume from their `WatermarkStore` position, replaying any commands that arrived after their last checkpoint.

**Invariant:** Sequence numbers are never reused. Even if the metadata file is stale, the log tail is authoritative. The metadata file is a startup optimization, not a correctness requirement.

### 6.4 Sequencer HA Failover

The sequencer itself may have an active-passive standby in Topology B/C:

1. Standby detects primary failure (e.g., process exit, missed heartbeat).
2. Standby reads `SequenceNumberStore` or scans the log tail to find last-assigned sequence number N.
3. Standby resumes appending from N + 1.
4. Matching layer tailers continue tailing from their current position -- the log is shared storage (or replicated).

Because the sequencer has no order-book state, failover is fast and straightforward.

---

## 7. Graceful Shutdown

The sequencer follows the system-wide drain sequence (Runtime View, Scenario 12):

1. Session layer stops sending new commands (MPSC queue drained).
2. `SequencerProcessor.stop()` is called.
3. The processor drains any remaining commands from the queue.
4. `SequencerLogWriter.flush()` ensures all appended data is durable.
5. `SequenceNumberStore.write(lastSeqNo)` persists the final sequence number.
6. `SequencerLogWriter.close()` releases the Chronicle Queue resources.

---

## 8. Configuration

All configuration is provided by `market-app` via constructor injection. The sequencer module itself defines no `@ConfigurationProperties` or Spring annotations.

| Config Key | Type | Default | Description |
|------------|------|---------|-------------|
| `market.sequencer.log-path` | String | `./data/sequencer/shard-{N}` | Filesystem path for the Chronicle Queue command log |
| `market.sequencer.metadata-path` | String | `./data/sequencer/shard-{N}/seq.meta` | Path for the `SequenceNumberStore` metadata file |
| `market.transport.inbound-queue-capacity` | int | `4096` | Capacity of the `MpscArrayQueue` inbound to this sequencer (must be power of two); configured under `market.transport.*` because both inbound and outbound queues are transport-layer resources |
| `market.sequencer.drain-limit` | int | `256` | Maximum commands drained per spin iteration |
| `market.sequencer.roll-cycle` | String | `HOURLY` | Chronicle Queue roll cycle (`HOURLY`, `DAILY`, `MINUTELY`) |
| `market.sequencer.idle-strategy` | String | `SPIN_WAIT` | Idle strategy when queue is empty (`SPIN_WAIT`, `BACKOFF`, `YIELD`) |
| `market.sequencer.lease-check-on-write` | boolean | `true` | Enable fencing-on-write guard; set `false` only in non-production single-node environments |
| `market.sequencer.lease.etcd.lease-key-prefix` | String | `market/sequencer/lease/shard-` | etcd key prefix for the sequencer's own lease (distinct from matching-layer lease) |

**Topology-dependent activation:**

| Topology | Sequencer Component | Notes |
|----------|-------------------|-------|
| A (single process) | `EmbeddedSequencer` | No thread, no log, `AtomicLong` counter only |
| B (multi-process local) | `SequencerProcessor` + `SequencerLogWriter` + `SequencerAdminCommandHandler` | Dedicated thread, Chronicle Queue log on local disk |
| C (multi-machine) | `SequencerProcessor` + `SequencerLogWriter` + `SequencerAdminCommandHandler` | Same as B; log on shared/replicated storage |

---

## 9. Metrics

All metrics use Agrona off-heap counters (zero allocation on the hot path). The `MetricsReporter` in `market-app` bridges these to Micrometer.

| Metric Name | Type | Writer Thread | Description |
|-------------|------|--------------|-------------|
| `sequencer.commands.sequenced.shard-{N}` | Counter (monotonic) | Sequencer | Total commands sequenced; equal to last-assigned sequence number |
| `sequencer.drain.batch-size.shard-{N}` | Gauge (last value) | Sequencer | Commands drained in the most recent iteration |
| `sequencer.queue.depth.shard-{N}` | Gauge (last value) | Sequencer | Inbound MPSC queue depth at last drain |
| `sequencer.append.latency.ns.shard-{N}` | Gauge (last value) | Sequencer | Nanoseconds to append a batch to Chronicle Queue |
| `queue.inbound.overflow` | Counter (monotonic) | Session threads | Rejections due to full inbound queue (defined in session layer; counted here for context) |

---

## 10. Module Dependencies

```
market-sequencer
    ├── market-api          (compile)   -- Transport<C,E>, MatchingCommand interface, AdminCommand record, LeaseManager interface
    └── market-transport    (compile)   -- Chronicle Queue, SequencerLogTransport
```

**Maven dependencies:**

| Dependency | Scope | Rationale |
|-----------|-------|-----------|
| `market-api` | compile | `Transport`, `MatchingCommand` interface, `AdminCommand` record, `AdminCommandType` enum, `AdminResponse` record, `LeaseManager` interface, domain enums |
| `market-transport` | compile | Chronicle Queue access; `SequencerLogTransport` is the read-side counterpart |
| JCTools | compile (transitive via `market-transport`) | `MpscArrayQueue` for inbound queue |
| Chronicle Queue | compile (transitive via `market-transport`) | Durable command log |
| Agrona | compile (transitive via `market-transport`) | `CountersManager` for off-heap metrics, `DirectBuffer` |
| JUnit 5, AssertJ, Mockito | test | Unit testing |

**What this module does NOT depend on:**

- `market-session` -- no knowledge of FIX protocol or session context
- `market-matching` -- no knowledge of order books or matching logic
- Spring Boot / Spring Framework -- annotation-free; all wiring in `market-app`
- SBE codecs -- the sequencer copies payload bytes verbatim; it does not encode or decode

---

## 11. Interaction with SequencerLogTransport (market-transport)

`SequencerLogTransport` is the read-side counterpart to `SequencerLogWriter`. It lives in `market-transport` and implements `Transport<MatchingCommand, Void>` (or a specialized read-only variant). The matching layer (both primary and standby) each instantiate their own `SequencerLogTransport` that tails the same Chronicle Queue log.

**Contract between writer and reader:**

| Concern | Writer (`SequencerLogWriter`) | Reader (`SequencerLogTransport`) |
|---------|-------------------------------|----------------------------------|
| Module | `market-sequencer` | `market-transport` |
| Thread | Sequencer thread (single writer) | Matching thread (independent tailer per consumer) |
| Frame format | Writes: `int64 seqNo` + `byte[] payload` | Reads: strips `int64 seqNo`, delivers payload to matching layer |
| Visibility | Data visible to tailers immediately after appender write (memory-mapped) | Tailer polls for new entries; non-blocking |
| Position tracking | `lastIndex()` for snapshot coordination | Each tailer maintains its own independent position; matching layer persists via `WatermarkStore` |

---

## 12. Design Notes

### 12.1 Why the Sequencer is Schema-Agnostic

The sequencer treats every command as an opaque byte blob beyond the single frame-type prefix byte. It prepends an 8-byte sequence number and copies the payload verbatim. This means:

- Adding, removing, or reordering fields in `MatchingCommand` requires no change to the sequencer.
- The sequencer can sequence RFQ commands, admin commands, or any future command type without modification.
- Testing the sequencer does not require constructing valid `MatchingCommand` payloads -- any byte array works.

### 12.2 Shard Routing is Not the Sequencer's Concern

The session layer's `SessionDispatcher` maps each `instrumentId` to the correct sequencer shard at startup from configuration. By the time a command reaches a sequencer, it is already on the correct shard. The sequencer has no routing table and no knowledge of instrument-to-shard mapping.

### 12.3 Handoff Protocol

The sequencer is not involved in matching-layer handoff. Both the active and standby matching processes tail the same sequencer log. The lease (managed by `LeaseManager` in `market-matching`) determines which process produces events. The sequencer continues appending during the entire handoff with no pause.

### 12.4 Log Trimming

After the matching layer takes a snapshot at sequencer log position P, all log segments ending before P are safe to delete. The snapshot scheduler in `market-app` notifies a log-trimming job with the safe-delete position. The sequencer module provides `SequencerLogWriter.lastIndex()` for the snapshot scheduler to query the current log position.

### 12.5 Allocation Profile

| Operation | Allocates? | Notes |
|-----------|-----------|-------|
| Queue drain (`MpscArrayQueue.drain()`) | No | Lock-free; no allocation |
| Sequence number assignment | No | Primitive `long` increment |
| Chronicle Queue append | No (steady state) | Memory-mapped; may allocate on roll cycle boundary (new segment file) |
| Admin response callback invocation | No (steady state) | Callback is a pre-allocated `Consumer` lambda captured at `AdminCommandListener` construction; the `AdminResponse.ok()` factory is a value-record constructor; allocated once per admin command — admin commands are rare operator-driven events, not on the hot path |
| `SequenceNumberStore.write()` | Yes | Shutdown only; not on hot path |

The sequencer's per-command hot path is allocation-free in steady state. The only allocation-inducing event is a Chronicle Queue roll cycle boundary (e.g., hourly), which creates a new memory-mapped segment file. This is infrequent and does not affect per-order latency. Admin command processing allocates per command but admin commands are rare and not on the trading critical path.

### 12.6 Topology A Embedded Counter Semantics

In Topology A, `EmbeddedSequencer` replaces the full sequencer stack. The sequence number is assigned inline by the session thread using `AtomicLong.incrementAndGet()`. There is no MPSC queue, no Chronicle Queue, and no `SequencerLogWriter`. The matching layer receives commands directly via `InProcessTransport` with the sequence number attached. This avoids the overhead of a dedicated thread and durable log in development/testing scenarios.

### 12.7 AdminCommand Frame Handling

`AdminCommand` frames flow through the sequencer to guarantee deterministic ordering relative to `MatchingCommand` frames. If an operator halts instrument AAPL at sequence N, the matching layer applies the halt at exactly position N in the command stream — after all commands that arrived before N and before all commands that arrive after N. This ordering guarantee is provided for free by the sequencer log without any special handling in the sequencer beyond reading the 1-byte frame type prefix.

The response to the admin process is optimistic: `AdminResponse(OK, seqNo=N)` is returned as soon as the frame is written to the log. The matching layer applies the command asynchronously. Operators must query instrument state (via `QUERY_INSTRUMENT_STATE`) if they need to confirm the command was applied.

**NOT_LEADER guard:** `SequencerAdminCommandHandler.onSequenced()` checks `leaseManager.isHeld()` before returning `OK` for state-mutating commands. If the sequencer does not hold its lease (e.g., it is a passive standby), it returns `AdminResponse(NOT_LEADER)`. The matching-layer `MdSbeInstrumentRouter` also checks its own lease before applying sequenced admin commands.

---

## Change Log

| Date | Section | Change | Reason |
|------|---------|--------|--------|
| 2026-03-18 | §5.2 `SequencerLogWriter.append()` | Changed signature from `append(long sequenceNumber, java.nio.ByteBuffer payload)` to `append(long sequenceNumber, org.agrona.DirectBuffer payload, int payloadLength)` | CM-03: reconcile with `docs/tech-design/serialization.md` §5.2, which is the authoritative definition. The `market-sequencer` module depends on `market-transport`, which uses Agrona; `DirectBuffer` is the consistent Agrona-native type. |
| 2026-03-18 | §5.2 `SequencerLogWriter.append()` body | Updated implementation to use Chronicle Wire's `DocumentContext`/`Wire` API (`appender.writingDocument()`) consistent with `serialization.md` §5.2 pattern, replacing the previous `appender.writeDocument(w -> ...)` lambda form | Consistency with authoritative serialization design; also removes potential closure capture. |
| 2026-03-18 | §5.1 `SequencerProcessor` — `sequenceAndAppend()` | Updated call-site from `logWriter.append(seqNo, payload)` to wrapping the `ByteBuffer` into a pre-allocated `UnsafeBuffer` (`receiveBuffer`) and calling `logWriter.append(seqNo, receiveBuffer, payload.remaining())` | Required by the updated `SequencerLogWriter.append()` signature; `UnsafeBuffer.wrap(ByteBuffer)` is allocation-free. |
| 2026-03-18 | §5.1 `SequencerProcessor` — field declarations | Added `private final org.agrona.concurrent.UnsafeBuffer receiveBuffer` pre-allocated at construction | Supports the allocation-free `wrap(ByteBuffer)` pattern used in the updated `sequenceAndAppend()` without introducing per-command allocation. |
| 2026-03-18 | §2, §3, §4, §5.1, §5.2 (new), §8, §10, §12.7 (new) | Added `SequencerAdminCommandHandler` class; extended `SequencerProcessor` with 1-byte frame type discrimination, `FrameEnvelope` inbound wrapper, admin response callback mechanism, `leaseManager`/`leaseCheckOnWrite` fields (from Feature 012), and `adminHandler` field; updated package structure, class inventory, interface contracts, configuration table, module dependencies, and design notes | CM-22: Feature 021 (Operator Admin API) requires the sequencer to handle `AdminCommand` frames arriving on the MPSC inbound queue. `SequencerAdminCommandHandler` validates the fencing token and delivers the synchronous `AdminResponse(OK, seqNo=N)` after the frame is appended to the log. Admin business logic (instrument state transitions, kill switch) is applied by the matching layer's `AdminCommandProcessor` when it reads the frame from the sequencer log. |
| 2026-03-18 | §5.1 `SequencerProcessor` — lease fields | Formally incorporated `leaseManager` and `leaseCheckOnWrite` fields into the `SequencerProcessor` constructor and class body (previously described in Feature 012 design but not reflected in the module design document) | Alignment with Feature 012 (`docs/tech-design/features/012-matching-ha.md`) which specifies these fields as `market-sequencer` changes; the previous module design omitted them from the class detail. |
