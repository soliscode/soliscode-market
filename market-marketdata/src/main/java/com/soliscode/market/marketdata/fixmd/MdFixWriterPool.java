package com.soliscode.market.marketdata.fixmd;

import java.util.Objects;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;

/// Coordinates a fixed-size pool of [MdFixWriter] threads.
///
/// Slot routing is by session affinity — every frame for a given session lands on
/// the same writer so the per-session FIX `MsgSeqNum` advances on a single thread
/// without coordination. The affinity hash is `targetCompId().hashCode()` modulo
/// pool size.
///
/// Test fixtures may inject their own writers via [#withWriters(MdFixWriter[])] to
/// drain slots synchronously on the test thread (skipping the daemon-loop
/// machinery).
public final class MdFixWriterPool implements FrameSlotWriterPool {

    private final MdFixWriter[] writers;

    private MdFixWriterPool(final MdFixWriter[] writersArg) {
        this.writers = Objects.requireNonNull(writersArg, "writers").clone();
        if (this.writers.length == 0) {
            throw new IllegalArgumentException("writers must not be empty");
        }
    }

    /// Constructs a pool of `writerCount` writer threads (not yet started).
    ///
    /// @param writerCount         number of writer threads in the pool
    /// @param queueCapacity       per-writer SPSC queue capacity
    /// @param poolCapacity        per-writer [FrameSlotPool] capacity (>= queueCapacity
    ///                             is recommended so producers don't starve)
    /// @param registry            the plugin registry the writers dispatch through
    /// @param sink                message sink (production: QFJ; test: capturing)
    /// @param metrics             metrics holder providing per-plugin counters
    /// @param bodyBufferCapacity  per-writer pre-allocated body-assembler buffer
    ///                             capacity, in chars (sized for the largest expected
    ///                             FIX body — 4096 matches `PreEncodedDeltaMessage`'s
    ///                             production default)
    /// @return a configured pool
    public static MdFixWriterPool create(
            final int writerCount,
            final int queueCapacity,
            final int poolCapacity,
            final MdFixPluginRegistry registry,
            final MdFixMessageSink sink,
            final MdFixMetrics metrics,
            final int bodyBufferCapacity) {
        if (writerCount <= 0) {
            throw new IllegalArgumentException("writerCount must be positive");
        }
        final MdFixWriter[] arr = new MdFixWriter[writerCount];
        for (int i = 0; i < writerCount; i++) {
            final FrameSlotPool slotPool = new FrameSlotPool(poolCapacity, bodyBufferCapacity);
            arr[i] = new MdFixWriter(
                    i, queueCapacity, slotPool, registry, sink,
                    metrics.missedFramesCounter("__pool__", 0),
                    bodyBufferCapacity);
        }
        return new MdFixWriterPool(arr);
    }

    /// Builds a pool around caller-provided writers. Used by tests to exercise
    /// [MdFixWriter#processSlot] synchronously without starting threads.
    ///
    /// @param writersArg the writer instances; non-empty
    /// @return a configured pool
    public static MdFixWriterPool withWriters(final MdFixWriter[] writersArg) {
        return new MdFixWriterPool(writersArg);
    }

    /// Returns the writer that will receive every slot for the given session.
    /// Affinity is `targetCompId().hashCode()` modulo pool size, taking absolute
    /// value to handle `Integer.MIN_VALUE`.
    ///
    /// @param session the session to route
    /// @return the bound writer
    public MdFixWriter writerFor(final Session session) {
        final int hash = session.targetCompId().hashCode();
        final int idx = Math.floorMod(hash, writers.length);
        return writers[idx];
    }

    public MdFixWriter writerAt(final int index) {
        return writers[index];
    }

    public int size() {
        return writers.length;
    }

    /// Starts every writer thread.
    public void start() {
        for (final MdFixWriter w : writers) {
            w.start();
        }
    }

    /// Stops every writer thread. Idempotent.
    public void stop() {
        for (final MdFixWriter w : writers) {
            w.stop();
        }
    }

    /// Pre-allocates a writer-pool-wide [FrameSlotPool] sizing reference for tests
    /// that need to bound producer rate to writer capacity. Production wiring
    /// reads `market.md-fix.frame-queue.capacity` from configuration instead.
    ///
    /// @param manifests the loaded plugin manifests (sizing diagnostic; unused at
    ///                  runtime but kept on the API for forward compatibility with
    ///                  per-plugin sizing)
    public void prewarm(final Iterable<PluginManifest> manifests) {
        Objects.requireNonNull(manifests, "manifests");
        // No-op for P4 — per-plugin sizing lands when the dispatcher fan-out wires
        // through this pool in P6.
    }
}
