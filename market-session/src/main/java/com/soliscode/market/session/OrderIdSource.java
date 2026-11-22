/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;

/// T-0149 / ADR-022 — the lower-48-bit order-id counter source for the
/// Artio new-order path.
///
/// With persistence enabled, every counter comes from the venue-wide
/// [OrderIdAllocator] (forward-buffered watermark file): counters are
/// globally unique across session-layer restarts **by construction**,
/// with no dependence on `OrderContextStore.maxOrderIdCounter()`
/// reseeding (which requires a complete context-store replay and was
/// the pre-T-0149 convention-only enforcement of ADR-022).
///
/// Without persistence (Topology A — no restart scenario), falls back
/// to a process-local counter; [#seed] raises that fallback counter's
/// floor and is a no-op concern when the allocator is present.
public final class OrderIdSource {

    private final @Nullable OrderIdAllocator allocator;
    private final AtomicLong fallbackCounter = new AtomicLong(1);

    /// Creates the source.
    ///
    /// @param allocatorArg the venue-wide allocator; null only when
    ///        persistence is intentionally disabled (Topology A)
    public OrderIdSource(final @Nullable OrderIdAllocator allocatorArg) {
        this.allocator = allocatorArg;
    }

    /// Returns the next lower-48-bit order-id counter value.
    ///
    /// @return the counter value
    public long next() {
        OrderIdAllocator a = allocator;
        return a != null ? a.allocateNext() : fallbackCounter.getAndIncrement();
    }

    /// Raises the FALLBACK counter's floor (legacy recovery reseed).
    /// Meaningful only when no allocator is wired; with the allocator
    /// present (persistence enabled), restart uniqueness comes from the
    /// watermark file and this call is ignored.
    ///
    /// @param minNextCounter the minimum next counter value
    public void seed(final long minNextCounter) {
        if (allocator == null) {
            fallbackCounter.updateAndGet(current -> Math.max(current, minNextCounter));
        }
    }

    /// ADR 041 (T-0092): raises the counter, allocator-backed or not, so that the next value is
    /// above `floor` (see [OrderIdAllocator#raiseFloor]).
    ///
    /// @param floor the lowest counter value already reserved
    public void raiseFloor(final long floor) {
        OrderIdAllocator a = allocator;
        if (a != null) {
            a.raiseFloor(floor);
        } else {
            fallbackCounter.updateAndGet(current -> Math.max(current, floor + 1L));
        }
    }

    /// Whether the venue-wide allocator backs this source.
    ///
    /// @return true when ADR-022 allocation is active
    public boolean allocatorBacked() {
        return allocator != null;
    }
}
