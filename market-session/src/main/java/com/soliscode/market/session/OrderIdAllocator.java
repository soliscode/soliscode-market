/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Venue-wide allocator for the lower-48-bit counter portion of an
/// `orderId` (a `long`, ADR 022).
///
/// The legacy per-`SessionHandler` `orderCounter` resets to zero on every
/// process restart, allowing two processes to issue identical `orderId`
/// values for the same recycled `sessionId`. This class moves the counter
/// to a venue-global, persistent allocator: every post-restart counter is
/// strictly greater than every pre-restart counter, so no two `orderId`s
/// collide across the venue's lifetime.
///
/// Persistence uses a forward-buffered watermark file (one little-endian
/// `int64` at offset `0`). The on-disk value `B` is a *forward commitment*,
/// not a high-water mark: "no allocation will ever exceed `B`." When the
/// in-memory counter approaches `B`, the allocator persists `B + N`
/// (default `N = 10 000`) before allowing the next allocation. A crash
/// mid-issue is harmless — the next process reads `B`, starts its counter
/// at `B`, and issues `B + 1, B + 2, ...`, none of which can collide with
/// anything the prior process issued (which was strictly less than `B`).
///
/// Hot-path cost: one CAS-loop atomic increment per allocation; one
/// `FileChannel.force(true)` per `N` allocations. Allocation-free under
/// the constitution's hot-path rule (N-03).
///
/// Thread safety: the lock-free fast path serves contended `allocateNext`
/// calls without a monitor; the slow path (forward-buffer extension) takes
/// a private monitor to serialise the disk write.
public final class OrderIdAllocator {

    /// Default forward-buffer width — one fsync per N allocations.
    public static final long DEFAULT_FORWARD_BUFFER = 10_000L;

    private static final Logger LOG = LoggerFactory.getLogger(OrderIdAllocator.class);
    private static final int RECORD_SIZE = Long.BYTES;

    private final Path filePath;
    private final long forwardBuffer;
    @Nullable private FileChannel channel;
    private final ByteBuffer buffer = ByteBuffer.allocate(RECORD_SIZE).order(ByteOrder.LITTLE_ENDIAN);

    private final AtomicLong counter = new AtomicLong(0L);
    private volatile long forwardBound = 0L;

    /// Creates an allocator backed by the given file path with the
    /// default forward-buffer width.
    ///
    /// @param filePathArg path to the watermark file
    public OrderIdAllocator(final String filePathArg) {
        this(filePathArg, DEFAULT_FORWARD_BUFFER);
    }

    /// Creates an allocator backed by the given file path with a custom
    /// forward-buffer width. Smaller widths produce more frequent fsyncs
    /// (less wasted-orderId gap on crash); larger widths amortise I/O at
    /// the cost of larger gaps.
    ///
    /// @param filePathArg path to the watermark file
    /// @param forwardBufferArg forward-buffer width (must be positive)
    public OrderIdAllocator(final String filePathArg, final long forwardBufferArg) {
        if (forwardBufferArg <= 0L) {
            throw new IllegalArgumentException("forwardBuffer must be positive: " + forwardBufferArg);
        }
        this.filePath = Paths.get(filePathArg);
        this.forwardBuffer = forwardBufferArg;
    }

    /// Opens the watermark file and resumes the counter at the persisted
    /// forward bound. Must be called before [#allocateNext]. A
    /// missing or short file is treated as a fresh first boot — the
    /// counter starts at `0` and the first `allocateNext()` call returns
    /// `1` after persisting the initial forward bound.
    ///
    /// @throws IOException if the file cannot be opened
    public void open() throws IOException {
        channel = FileChannel.open(filePath,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE);
        long persisted = readPersisted();
        forwardBound = persisted;
        counter.set(persisted);
    }

    private long readPersisted() {
        FileChannel ch = channel;
        if (ch == null) {
            return 0L;
        }
        try {
            buffer.clear();
            ch.position(0);
            int bytesRead = ch.read(buffer);
            if (bytesRead < RECORD_SIZE) {
                if (bytesRead > 0) {
                    LOG.warn("OrderIdAllocator file too short ({} bytes) — starting from 0",
                            bytesRead);
                }
                return 0L;
            }
            buffer.flip();
            return buffer.getLong();
        } catch (final IOException e) {
            LOG.warn("OrderIdAllocator read failed — starting from 0", e);
            return 0L;
        }
    }

    /// Returns the next venue-globally-unique counter value. The value is
    /// strictly greater than every counter ever returned by this or any
    /// prior process that opened the same file.
    ///
    /// @return the next counter value
    /// @throws OrderIdAllocatorFsyncException if a forward-buffer
    ///         persist fails (the venue must terminate to avoid issuing
    ///         a non-durable counter)
    public long allocateNext() {
        while (true) {
            long c = counter.get();
            long fb = forwardBound;
            long next = c + 1L;
            if (next < fb) {
                if (counter.compareAndSet(c, next)) {
                    return next;
                }
                // CAS lost — retry
            } else {
                extendForwardBound();
                // Fall through and retry the fast path with the new bound
            }
        }
    }

    /// ADR 041 (T-0092): raises the counter to at least `floor`, so that the next allocation is
    /// above it. A session process that replaces another on a different host (a cold spare) does
    /// not share its watermark file; raising each process's counter to a floor derived from its
    /// producer epoch, which a replacement always has newer, keeps their counters apart.
    ///
    /// @param floor the lowest counter the next allocation may return, less one
    public synchronized void raiseFloor(final long floor) {
        long raised = counter.updateAndGet(current -> Math.max(current, floor));
        if (raised + 1L >= forwardBound) {
            // One persist that jumps the bound past the floor, not one per forward buffer.
            long newBound = raised + 1L + forwardBuffer;
            persistToDisk(newBound);
            forwardBound = newBound;
        }
    }

    private synchronized void extendForwardBound() {
        // Re-check under the monitor; another thread may have already
        // advanced the bound.
        if (counter.get() + 1L < forwardBound) {
            return;
        }
        long newBound = forwardBound + forwardBuffer;
        persistToDisk(newBound);
        forwardBound = newBound;
    }

    private void persistToDisk(final long newBound) {
        FileChannel ch = channel;
        if (ch == null) {
            throw new OrderIdAllocatorFsyncException(
                    "OrderIdAllocator not open", null);
        }
        try {
            buffer.clear();
            buffer.putLong(newBound);
            buffer.flip();
            ch.position(0);
            ch.write(buffer);
            ch.force(true);
        } catch (final IOException e) {
            throw new OrderIdAllocatorFsyncException(
                    "Failed to persist orderId watermark " + newBound, e);
        }
    }

    /// Closes the underlying file channel. Subsequent calls to
    /// [#allocateNext] that need to extend the forward bound will
    /// throw.
    public void close() {
        FileChannel ch = channel;
        channel = null;
        if (ch != null) {
            try {
                ch.close();
            } catch (final IOException e) {
                LOG.warn("Failed to close OrderIdAllocator file channel", e);
            }
        }
    }

    /// Thrown when persisting the forward bound fails. The session
    /// process must terminate to avoid issuing a counter value that has
    /// not been durably reserved — which would allow the same value to
    /// be re-issued after a crash and reintroduce the cross-process
    /// `orderId` collision this allocator exists to prevent.
    public static final class OrderIdAllocatorFsyncException extends RuntimeException {
        /// Creates an exception with the given message and cause.
        ///
        /// @param message the detail message
        /// @param cause the underlying I/O failure (or `null` when
        ///              raised before the channel was opened)
        public OrderIdAllocatorFsyncException(final String message, final @Nullable Throwable cause) {
            super(message, cause);
        }
    }
}
