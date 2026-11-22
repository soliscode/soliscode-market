/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

/// T-0169 — per-instrument bounded ring retaining recently-published
/// `MarketDataIncrementalRefresh (35=X)` body bytes keyed by `RptSeq`, backing
/// `MarketDataProfile.RecoveryMode.REPLAY`. A subscriber that detects a sequence
/// gap requests a replay of a `[fromSeq, toSeq]` range; the venue streams the
/// retained deltas in `RptSeq` order, or falls back to a fresh snapshot when any
/// of the range has aged out of the ring.
///
/// **Threading.** Single-thread: both `append` (capture, on every dispatched
/// incremental) and the read accessors (replay drain) run on the single MD
/// dispatch thread — the same invariant the dispatcher and its per-plugin
/// buffers rely on. There is therefore no synchronization and no allocation on
/// either path.
///
/// **Retention.** Drop-oldest by ring wrap: slot index is `rptSeq mod slotCount`,
/// so the ring retains the most recent `slotCount` sequence numbers (assuming
/// dense, monotonically increasing `RptSeq`). A slot reports the `RptSeq` it
/// currently holds; a read for a `RptSeq` whose slot has since been overwritten
/// by a later wrap returns "not held" (aged out).
///
/// **Stored form.** Each slot retains the encoded `35=X` body **pre-MDReqID
/// splice** plus the body-relative splice offset and the encoding plugin index —
/// exactly the shape [FrameSlot] consumes — so a replay reuses the existing
/// frame-slot / writer splice path (the requesting subscriber's `MDReqID` is
/// spliced at send time). A body larger than the per-slot capacity is not
/// retained (the range then falls back to a snapshot), which is safe because
/// `35=X` incremental bodies are small.
public final class MdIncrementalReplayRing {

    private final int slotCount;
    private final int bodyCapacity;
    private final long[] seqNums;
    private final byte[][] bodies;
    private final int[] lengths;
    private final int[] spliceOffsets;
    private final int[] pluginIndexes;
    private long writeHead;

    /// Creates a ring.
    ///
    /// @param slotCountArg    number of `RptSeq` slots (retains the most recent
    ///                        `slotCount` sequence numbers); must be positive
    /// @param bodyCapacityArg per-slot body-buffer capacity in bytes; a body
    ///                        exceeding this is not retained
    public MdIncrementalReplayRing(final int slotCountArg, final int bodyCapacityArg) {
        if (slotCountArg <= 0) {
            throw new IllegalArgumentException("slotCount must be positive: " + slotCountArg);
        }
        if (bodyCapacityArg <= 0) {
            throw new IllegalArgumentException("bodyCapacity must be positive: " + bodyCapacityArg);
        }
        this.slotCount = slotCountArg;
        this.bodyCapacity = bodyCapacityArg;
        this.seqNums = new long[slotCountArg];
        this.bodies = new byte[slotCountArg][];
        this.lengths = new int[slotCountArg];
        this.spliceOffsets = new int[slotCountArg];
        this.pluginIndexes = new int[slotCountArg];
        for (int i = 0; i < slotCountArg; i++) {
            this.bodies[i] = new byte[bodyCapacityArg];
        }
        this.writeHead = 0L;
    }

    /// Retains the encoded `35=X` body for a published incremental. Single-writer
    /// (MD dispatch thread); allocation-free (copies into the pre-allocated slot
    /// buffer). A non-positive `rptSeq`, or a body exceeding the per-slot
    /// capacity, is ignored (the sequence is simply not replayable and the range
    /// falls back to a snapshot).
    ///
    /// @param rptSeq          the incremental's `RptSeq` (tag 83); monotonic per instrument
    /// @param pluginIndexArg  index of the plugin that encoded the body
    /// @param src             source body bytes (the dispatcher's per-plugin buffer)
    /// @param offset          start offset within `src`
    /// @param length          number of body bytes
    /// @param spliceOffsetArg body-relative `262=<mdReqId>` splice offset, or `-1`
    public void append(final long rptSeq, final int pluginIndexArg,
                       final byte[] src, final int offset, final int length,
                       final int spliceOffsetArg) {
        if (rptSeq <= 0L || length <= 0 || length > bodyCapacity) {
            return;
        }
        final int idx = (int) Math.floorMod(rptSeq, (long) slotCount);
        System.arraycopy(src, offset, bodies[idx], 0, length);
        seqNums[idx] = rptSeq;
        lengths[idx] = length;
        spliceOffsets[idx] = spliceOffsetArg;
        pluginIndexes[idx] = pluginIndexArg;
        if (rptSeq > writeHead) {
            writeHead = rptSeq;
        }
    }

    /// Returns the slot index currently holding `rptSeq`, or `-1` if the ring
    /// does not currently retain it (never captured, or aged out by a later wrap).
    ///
    /// @param rptSeq the requested `RptSeq`
    /// @return the slot index, or `-1`
    public int indexFor(final long rptSeq) {
        if (rptSeq <= 0L) {
            return -1;
        }
        final int idx = (int) Math.floorMod(rptSeq, (long) slotCount);
        return seqNums[idx] == rptSeq ? idx : -1;
    }

    /// Returns the slot's owned body buffer. Bytes `[0, lengthAt(idx))` are valid.
    ///
    /// @param idx a slot index returned by [#indexFor(long)]
    /// @return the slot's body buffer
    public byte[] bodyAt(final int idx) { return bodies[idx]; }

    /// Returns the valid body length for the slot.
    ///
    /// @param idx a slot index returned by [#indexFor(long)]
    /// @return the body length in bytes
    public int lengthAt(final int idx) { return lengths[idx]; }

    /// Returns the body-relative `262=<mdReqId>` splice offset for the slot, or `-1`.
    ///
    /// @param idx a slot index returned by [#indexFor(long)]
    /// @return the splice offset, or `-1`
    public int spliceAt(final int idx) { return spliceOffsets[idx]; }

    /// Returns the plugin index that encoded the slot's body.
    ///
    /// @param idx a slot index returned by [#indexFor(long)]
    /// @return the plugin index
    public int pluginAt(final int idx) { return pluginIndexes[idx]; }

    /// Returns the highest `RptSeq` appended so far, or `0` if the ring is empty.
    ///
    /// @return the write-head `RptSeq`
    public long writeHead() { return writeHead; }

    /// Returns the fixed slot count.
    ///
    /// @return the number of `RptSeq` slots
    public int slotCount() { return slotCount; }
}
