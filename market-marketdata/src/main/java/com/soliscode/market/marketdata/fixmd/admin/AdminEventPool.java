/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.admin;

import java.util.concurrent.atomic.AtomicReferenceArray;

import org.jspecify.annotations.Nullable;

/// Lock-free, allocation-free pool of [AdminEvent] records owned by a single
/// [com.soliscode.market.marketdata.fixmd.SafePluginProxy].
///
/// Backed by a fixed-size `AtomicReferenceArray` slot ring. `acquire()` and
/// `release()` advance the head / tail with CAS; on contention the caller
/// observes a `null` (pool empty) or a transient retry. Pool exhaustion is the
/// expected back-pressure signal — the producer drops the admin event rather than
/// allocating.
public final class AdminEventPool {

    private final AtomicReferenceArray<AdminEvent> slots;
    private final int capacity;

    /// Creates a pool pre-populated with [AdminEvent] instances.
    ///
    /// @param capacityArg number of pooled events; must be positive
    public AdminEventPool(final int capacityArg) {
        if (capacityArg <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacityArg);
        }
        this.capacity = capacityArg;
        this.slots = new AtomicReferenceArray<>(capacityArg);
        for (int i = 0; i < capacityArg; i++) {
            this.slots.set(i, new AdminEvent());
        }
    }

    /// Removes and returns one event from the pool, or `null` if the pool is empty.
    /// Callers MUST call [#release(AdminEvent)] after consumption.
    ///
    /// @return a pooled event, or `null` on exhaustion
    public @Nullable AdminEvent acquire() {
        for (int i = 0; i < capacity; i++) {
            final AdminEvent ev = slots.getAndSet(i, null);
            if (ev != null) {
                return ev;
            }
        }
        return null;
    }

    /// Returns an event to the pool. Resets its state first.
    ///
    /// @param event the event to return; non-null
    public void release(final AdminEvent event) {
        event.reset();
        for (int i = 0; i < capacity; i++) {
            if (slots.compareAndSet(i, null, event)) {
                return;
            }
        }
    }

    /// Returns the fixed pool capacity.
    ///
    /// @return the number of slots in the pool
    public int capacity() { return capacity; }
}
