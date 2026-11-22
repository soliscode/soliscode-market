/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jctools.queues.SpscArrayQueue;

/// Per-instrument pool of pre-allocated `MutableBookDelta` instances.
///
/// Independent of `BookChangedBufferPool` so that pool exhaustion on one event
/// type cannot starve the other. Mirrors the `BookChangedBufferPool` protocol:
/// the matching thread claims a buffer via `claim()`, populates it, enqueues it
/// through the matching → market-data transport, and the consumer returns it
/// via `release()`.
///
/// Thread safety: `SpscArrayQueue` — single producer (market-data consumer
/// returning buffers), single consumer (matching thread claiming buffers).
public final class BookDeltaBufferPool {

    private final SpscArrayQueue<MutableBookDelta> freeQueue;

    /// Creates a pool of `MutableBookDelta` instances.
    ///
    /// @param poolSize number of buffers to pre-allocate
    /// @param maxDeltaEntries maximum level-change entries per buffer
    /// @param orderCountEnabled whether to reserve space for `NumberOfOrders` per entry
    public BookDeltaBufferPool(final int poolSize, final int maxDeltaEntries,
                               final boolean orderCountEnabled) {
        if (poolSize <= 0) {
            throw new IllegalArgumentException("poolSize must be positive: " + poolSize);
        }
        this.freeQueue = new SpscArrayQueue<>(poolSize + 1);
        for (int i = 0; i < poolSize; i++) {
            freeQueue.offer(new MutableBookDelta(maxDeltaEntries, orderCountEnabled));
        }
    }

    /// Claims a `MutableBookDelta` from the pool.
    ///
    /// @return a buffer, or `null` if none are available
    public MutableBookDelta claim() {
        MutableBookDelta delta = freeQueue.poll();
        if (delta != null) {
            delta.reset();
        }
        return delta;
    }

    /// Returns a buffer to the pool after the consumer has finished reading it.
    ///
    /// @param delta the buffer to return
    public void release(final MutableBookDelta delta) {
        freeQueue.offer(delta);
    }
}
