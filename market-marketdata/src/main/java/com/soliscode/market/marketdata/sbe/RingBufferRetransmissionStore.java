/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.concurrent.atomic.AtomicLongArray;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/// Lock-free single-producer-multi-consumer (SPSC for Phase 1 — one
/// retransmission service thread; trivially extends to SPMC since each
/// consumer's read is independent) ring buffer for retaining recently-
/// published market-data event bytes. Used by the F-037 TCP
/// retransmission service (N4) to answer gap-fill requests.
///
/// **Hot-path append (matching thread).** Each `append(seqNum, buffer,
/// length)` call:
///   1. Computes slot index = `seqNum mod slotCount`.
///   2. Copies bytes into a shared byte arena (large pre-allocated
///      buffer). If the bytes would cross the arena end, the writer
///      first jumps `arenaPosition` to 0 (small bounded waste; avoids
///      slicing messages across the wrap).
///   3. Writes the per-slot metadata: arena offset + length (plain
///      writes — protected by the seqNum's release-store happens-before).
///   4. Volatile-stores the slot's seqNum (release semantics).
///   5. Volatile-stores the global `writeHead` (advancement watermark
///      for readers; lets them distinguish "future" from "aged out").
///
/// No allocation on the hot path. The arena + slot arrays are sized at
/// construction; everything else is intrinsic types.
///
/// **Reader thread** (`read(seqNum, dst) -> ReadResult`):
///   1. Volatile-loads the slot's seqNum (acquire). If `seqNum`
///      doesn't match the request, return either `Future` (request is
///      ahead of `writeHead`) or `AgedOut`.
///   2. Loads slot metadata (offset + length) — these are guaranteed
///      visible by the acquire load.
///   3. Copies bytes from the arena to `dst`.
///   4. Re-loads the slot's seqNum to detect concurrent overwrite by
///      the writer (the sequence-lock pattern). If it changed, retry
///      up to a small budget before reporting `AgedOut`.
///
/// **Memory layout (defaults).** 100 000 slots × (8 + 4 + 8) = ~2 MB
/// for the slot arrays; 100 000 × 256 bytes = ~25 MB for the arena;
/// total ~27 MB. Configurable via the constructor.
///
/// **Limitations.**
///   - Max per-message size must be ≤ arena size; very large messages
///     can starve the wrap-jump path. We document the constraint and
///     fail-fast on `append` if `length > arena.capacity / 2`.
///   - Concurrent writers are NOT supported — the design assumes a
///     single matching dispatch thread emits in seqNum order.
///   - SeqNums must be appended in monotonically-increasing order.
///     The writer does not enforce this; out-of-order appends would
///     break the `writeHead` watermark + reader semantics.
public final class RingBufferRetransmissionStore {

    private static final int RETRY_LIMIT = 8;

    private final int slotCount;
    private final int arenaCapacity;
    private final AtomicLongArray slotSeqNums;
    private final long[] slotOffsets;
    private final int[] slotLengths;
    private final UnsafeBuffer arena;
    private volatile long writeHead;
    private int arenaPosition;

    /// Constructs a store with the supplied capacities.
    ///
    /// @param slotCountArg number of seqNum slots (default 100 000)
    /// @param arenaCapacityArg byte arena size (default slotCount × 256)
    public RingBufferRetransmissionStore(final int slotCountArg,
                                          final int arenaCapacityArg) {
        if (slotCountArg <= 0) {
            throw new IllegalArgumentException("slotCount must be > 0");
        }
        if (arenaCapacityArg <= 0) {
            throw new IllegalArgumentException("arenaCapacity must be > 0");
        }
        this.slotCount = slotCountArg;
        this.arenaCapacity = arenaCapacityArg;
        this.slotSeqNums = new AtomicLongArray(slotCount);
        this.slotOffsets = new long[slotCount];
        this.slotLengths = new int[slotCount];
        this.arena = new UnsafeBuffer(new byte[arenaCapacity]);
        this.writeHead = 0;
        this.arenaPosition = 0;
    }

    /// Convenience constructor with a sensible default arena size
    /// (slotCount × 256 bytes — fits a typical SBE message + headroom).
    ///
    /// @param slotCountArg number of seqNum slots
    public RingBufferRetransmissionStore(final int slotCountArg) {
        this(slotCountArg, slotCountArg * 256);
    }

    /// Appends the bytes for a published message. Single-writer; called
    /// from the matching dispatch thread.
    ///
    /// @param seqNum monotonically increasing per-channel seqNum
    /// @param src source buffer
    /// @param offset start offset within src
    /// @param length number of bytes (must be ≤ arenaCapacity / 2)
    /// @throws IllegalArgumentException if length is invalid
    public void append(final long seqNum,
                        final DirectBuffer src, final int offset, final int length) {
        if (length <= 0) {
            throw new IllegalArgumentException("length must be > 0");
        }
        if (length > arenaCapacity / 2) {
            throw new IllegalArgumentException(
                    "message length " + length + " exceeds arena half-capacity "
                    + (arenaCapacity / 2)
                    + "; increase market.md-sbe.default-plugin.retransmission.arena-bytes");
        }
        // Jump arena head forward (potentially wrapping) so the message
        // fits contiguously. The wasted bytes at the end are bounded by
        // the largest message size.
        if (arenaPosition + length > arenaCapacity) {
            arenaPosition = 0;
        }
        int writeOffset = arenaPosition;
        arena.putBytes(writeOffset, src, offset, length);
        arenaPosition += length;

        int slotIdx = (int) Math.floorMod(seqNum, (long) slotCount);
        // Write metadata FIRST (plain stores); slot.seqNum's release
        // store at the end publishes them with acquire-load visibility
        // on the reader side.
        slotOffsets[slotIdx] = writeOffset;
        slotLengths[slotIdx] = length;
        slotSeqNums.lazySet(slotIdx, seqNum);    // release-style store

        // Publish the writeHead watermark. Volatile store so readers
        // distinguish "future" from "aged out".
        if (seqNum > writeHead) {
            writeHead = seqNum;
        }
    }

    /// Reads the bytes for the supplied seqNum into `dst`. Called from
    /// the retransmission service thread.
    ///
    /// @param seqNum the requested seqNum
    /// @param dst destination buffer; must be ≥ message length
    /// @return result indicating success / future / aged-out
    public ReadResult read(final long seqNum, final MutableDirectBuffer dst) {
        if (seqNum > writeHead) {
            return new Future();
        }
        int slotIdx = (int) Math.floorMod(seqNum, (long) slotCount);
        // Sequence-lock retry loop: under SPSC the writer can overwrite
        // the slot while we're reading the arena bytes. Bounded retry;
        // if we lose enough times in a row, the seqNum is presumably
        // about to age out and we report AgedOut.
        for (int attempt = 0; attempt < RETRY_LIMIT; attempt++) {
            long seqBefore = slotSeqNums.get(slotIdx);    // acquire-style load
            if (seqBefore != seqNum) {
                // Slot holds a different seqNum: either it was never
                // populated with this seqNum (the slot's current
                // seqNum is older — store hasn't wrapped to this
                // seqNum yet, but writeHead already passed → aged out),
                // or it was overwritten by a later wrap.
                return new AgedOut();
            }
            int len = slotLengths[slotIdx];
            long offset = slotOffsets[slotIdx];
            arena.getBytes((int) offset, dst, 0, len);
            long seqAfter = slotSeqNums.get(slotIdx);
            if (seqAfter == seqBefore) {
                return new Ok(len);
            }
            // Concurrent overwrite during the read; retry.
        }
        return new AgedOut();
    }

    /// Returns the current write-head seqNum (latest seqNum appended,
    /// or 0 if empty).
    ///
    /// @return the latest appended seqNum, or 0 if the buffer is empty
    public long writeHead() {
        return writeHead;
    }

    /// Returns the slot count.
    ///
    /// @return the number of ring-buffer slots
    public int slotCount() {
        return slotCount;
    }

    /// Returns the arena capacity in bytes.
    ///
    /// @return the backing arena capacity in bytes
    public int arenaCapacity() {
        return arenaCapacity;
    }

    /// Result of a {@link #read} call. Sealed so callers must handle
    /// each outcome explicitly.
    public sealed interface ReadResult permits Ok, Future, AgedOut { }

    /// Successful read; `length` bytes have been copied to the caller's
    /// destination buffer.
    ///
    /// @param length the number of bytes copied to the destination buffer
    public record Ok(int length) implements ReadResult { }

    /// The requested seqNum has not been appended yet (subscriber is
    /// ahead of the writer's current position).
    public record Future() implements ReadResult { }

    /// The requested seqNum was appended once but has since aged out
    /// of the ring (overwritten by a later wrap). Subscriber must
    /// fall back to the snapshot refresh feed.
    public record AgedOut() implements ReadResult { }
}
