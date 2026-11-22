/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import org.jspecify.annotations.Nullable;

/// Single-thread-acquire pool of [FrameSlot] records owned by one `MdFixWriter`.
///
/// The owning writer thread calls [#acquire()] and [#release(FrameSlot)]; no other
/// thread touches the pool. The implementation is a primitive ring with a free-mask
/// scan — there is no concurrent reclaim path because the matching dispatch thread
/// reaches the writer only through the writer's bounded SPSC frame queue, never
/// through the pool directly.
///
/// **Allocation.** All slots are pre-allocated in the constructor; both acquire and
/// release are allocation-free.
public final class FrameSlotPool {

    private final FrameSlot[] slots;
    private final boolean[] inUse;
    private final int capacity;
    private int nextHint;

    /// Creates a pool of pre-allocated [FrameSlot] records.
    ///
    /// @param capacityArg number of slots to pre-allocate; must be positive
    /// @param bodyBufferCapacity per-slot body-buffer capacity in bytes
    public FrameSlotPool(final int capacityArg, final int bodyBufferCapacity) {
        if (capacityArg <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacityArg);
        }
        this.capacity = capacityArg;
        this.slots = new FrameSlot[capacityArg];
        this.inUse = new boolean[capacityArg];
        for (int i = 0; i < capacityArg; i++) {
            this.slots[i] = new FrameSlot(bodyBufferCapacity);
        }
        this.nextHint = 0;
    }

    /// Removes one slot from the pool. Returns `null` on exhaustion — the caller
    /// is responsible for back-pressure (e.g., dropping the event and incrementing
    /// `md.fix.plugin.missed-frames.total`).
    ///
    /// @return a free slot, or `null` if the pool is empty
    public @Nullable FrameSlot acquire() {
        for (int i = 0; i < capacity; i++) {
            final int idx = (nextHint + i) % capacity;
            if (!inUse[idx]) {
                inUse[idx] = true;
                nextHint = (idx + 1) % capacity;
                return slots[idx];
            }
        }
        return null;
    }

    /// Returns a slot to the pool after resetting it.
    ///
    /// @param slot the slot to return; non-null and previously acquired
    public void release(final FrameSlot slot) {
        slot.reset();
        for (int i = 0; i < capacity; i++) {
            if (slots[i] == slot) {
                inUse[i] = false;
                return;
            }
        }
        throw new IllegalArgumentException("slot is not a member of this pool");
    }

    /// Returns the fixed slot capacity of this pool.
    ///
    /// @return the number of slots the pool was sized for
    public int capacity() {
        return capacity;
    }

    /// Returns the number of slots currently checked out. Test-only.
    ///
    /// @return the in-use slot count
    public int inUseCount() {
        int count = 0;
        for (int i = 0; i < capacity; i++) {
            if (inUse[i]) {
                count++;
            }
        }
        return count;
    }
}
