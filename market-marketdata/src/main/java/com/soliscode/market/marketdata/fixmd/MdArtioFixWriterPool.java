/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.Objects;

import com.soliscode.market.api.Session;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;

/// T-0121 — coordinates a fixed-size pool of [MdArtioFixWriter] threads.
///
/// Slot routing is by session affinity — every frame for a given session
/// lands on the same writer so the per-session FIX `MsgSeqNum` advances
/// on a single thread without coordination. The affinity hash is
/// `targetCompId().hashCode()` modulo pool size.
///
/// Parallels the legacy QFJ-backed `MdFixWriterPool`; the two pools
/// coexist on the T-0121 branch until Step 5 retires the QFJ side. Both
/// implement [FrameSlotWriterPool] so [MdFixEventDispatcher] is
/// transport-agnostic.
///
/// Test fixtures may inject their own writers via
/// [#withWriters(MdArtioFixWriter[])] to drain slots synchronously on
/// the test thread (skipping the daemon-loop machinery).
public final class MdArtioFixWriterPool implements FrameSlotWriterPool {

    private final MdArtioFixWriter[] writers;

    private MdArtioFixWriterPool(final MdArtioFixWriter[] writersArg) {
        this.writers = Objects.requireNonNull(writersArg, "writers").clone();
        if (this.writers.length == 0) {
            throw new IllegalArgumentException("writers must not be empty");
        }
    }

    /// Constructs a pool of `writerCount` writer threads (not yet started).
    ///
    /// @param writerCount         number of writer threads in the pool
    /// @param queueCapacity       per-writer SPSC queue capacity
    /// @param poolCapacity        per-writer [FrameSlotPool] capacity
    ///                            (>= queueCapacity is recommended so
    ///                            producers don't starve)
    /// @param sessionResolver     `SubscriberSnapshot → Artio Session`
    ///                            lookup the writers use on each send
    /// @param metrics             metrics holder providing per-pool
    ///                            missed-frames counter
    /// @param bodyBufferCapacity  per-writer pre-allocated framer-output
    ///                            buffer capacity, in bytes
    /// @param sender              sends each framed message, serialised with every other send
    ///                            on the session's publication (T-0259)
    /// @return a configured pool
    public static MdArtioFixWriterPool create(
            final int writerCount,
            final int queueCapacity,
            final int poolCapacity,
            final ArtioSessionResolver sessionResolver,
            final MdFixMetrics metrics,
            final int bodyBufferCapacity,
            final ArtioFrameSender sender) {
        if (writerCount <= 0) {
            throw new IllegalArgumentException("writerCount must be positive");
        }
        Objects.requireNonNull(sessionResolver, "sessionResolver");
        Objects.requireNonNull(metrics, "metrics");
        final MdArtioFixWriter[] arr = new MdArtioFixWriter[writerCount];
        for (int i = 0; i < writerCount; i++) {
            final FrameSlotPool slotPool = new FrameSlotPool(poolCapacity, bodyBufferCapacity);
            arr[i] = new MdArtioFixWriter(
                    i, queueCapacity, slotPool, sessionResolver,
                    metrics.missedFramesCounter("__pool__", 0),
                    bodyBufferCapacity, sender);
        }
        return new MdArtioFixWriterPool(arr);
    }

    /// Builds a pool around caller-provided writers. Used by tests to
    /// exercise [MdArtioFixWriter#processSlot] synchronously without
    /// starting threads.
    ///
    /// @param writersArg the writer instances; non-empty
    /// @return a configured pool
    public static MdArtioFixWriterPool withWriters(final MdArtioFixWriter[] writersArg) {
        return new MdArtioFixWriterPool(writersArg);
    }

    /// Returns the writer that will receive every slot for the given
    /// session. Affinity is `targetCompId().hashCode()` modulo pool
    /// size, taking absolute value to handle `Integer.MIN_VALUE`.
    ///
    /// @param session the session to route
    /// @return the bound writer
    @Override
    public MdArtioFixWriter writerFor(final Session session) {
        final int hash = session.targetCompId().hashCode();
        final int idx = Math.floorMod(hash, writers.length);
        return writers[idx];
    }

    /// Returns the writer at the given pool index.
    ///
    /// @param index pool ordinal
    /// @return the writer
    public MdArtioFixWriter writerAt(final int index) {
        return writers[index];
    }

    /// Returns the writer-pool size.
    ///
    /// @return number of writers in the pool
    public int size() {
        return writers.length;
    }

    /// Starts every writer thread.
    public void start() {
        for (final MdArtioFixWriter w : writers) {
            w.start();
        }
    }

    /// Stops every writer thread. Idempotent.
    public void stop() {
        for (final MdArtioFixWriter w : writers) {
            w.stop();
        }
    }
}
