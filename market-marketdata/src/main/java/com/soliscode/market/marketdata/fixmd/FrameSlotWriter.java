/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

/// T-0121 — minimal surface on which [MdFixEventDispatcher] depends to
/// hand a populated [FrameSlot] to a writer.
///
/// Both the QFJ-backed `MdFixWriter` and the Artio-backed
/// [MdArtioFixWriter] implement this; the dispatcher is therefore
/// transport-agnostic. Once the QFJ path retires in Step 5 of the T-0121
/// migration the interface remains, with `MdArtioFixWriter` as the sole
/// implementation.
public interface FrameSlotWriter {

    /// Returns the writer's pre-allocated [FrameSlotPool]. Producers
    /// (the matching-dispatch thread) acquire a slot from this pool
    /// before populating and offering it.
    ///
    /// @return the slot pool
    FrameSlotPool slotPool();

    /// Offers a populated slot to the writer's SPSC queue. Implementations
    /// release the slot back to the pool on overflow and increment the
    /// per-pool missed-frames counter.
    ///
    /// @param slot the populated slot
    /// @return `true` if accepted; `false` on overflow
    boolean offer(FrameSlot slot);
}
