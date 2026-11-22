/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jctools.queues.SpscArrayQueue;

/// Per-instrument pool of pre-allocated `BookChangedBuffer` instances.
///
/// The matching thread claims a buffer, calls `BookChangedBuffer.populate`, and
/// enqueues it to the market-data consumer via the pool's internal queue. The consumer
/// returns the buffer after reading, completing the allocation-free round-trip.
///
/// Thread safety: uses a `SpscArrayQueue` — single producer (matching thread),
/// single consumer (market-data thread).
public final class BookChangedBufferPool {

    private final SpscArrayQueue<BookChangedBuffer> freeQueue;

    /// Creates a pool of `BookChangedBuffer` instances.
    ///
    /// @param poolSize number of buffers to pre-allocate
    /// @param maxDepth maximum price levels per side (passed to each buffer)
    public BookChangedBufferPool(final int poolSize, final int maxDepth) {
        if (poolSize <= 0) {
            throw new IllegalArgumentException("poolSize must be positive: " + poolSize);
        }
        this.freeQueue = new SpscArrayQueue<>(poolSize + 1);
        for (int i = 0; i < poolSize; i++) {
            freeQueue.offer(new BookChangedBuffer(maxDepth));
        }
    }

    /// Claims a `BookChangedBuffer` from the pool.
    ///
    /// @return a buffer, or `null` if none are available
    public BookChangedBuffer claim() {
        return freeQueue.poll();
    }

    /// Returns a `BookChangedBuffer` to the pool after the consumer has finished reading it.
    ///
    /// @param buffer the buffer to return
    public void release(final BookChangedBuffer buffer) {
        freeQueue.offer(buffer);
    }
}
