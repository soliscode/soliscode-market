/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.market.api.LeaseManager;

/// `LeaseManager` for Topology A (single-process deployment).
///
/// Always returns `true` from `.isHeld()` — there is no competing process.
/// The fencing token starts at 1 and never changes.
///
/// Thread safety: thread-safe (uses atomic fields, though contention is not expected
/// in Topology A).
public final class InMemoryLeaseManager implements LeaseManager {

    private final AtomicBoolean held = new AtomicBoolean(true);
    private final AtomicLong fencingToken = new AtomicLong(1L);

    /// Creates an in-memory lease manager (always held).
    public InMemoryLeaseManager() {}

    @Override
    public long tryAcquire() {
        held.set(true);
        return fencingToken.get();
    }

    @Override
    public void heartbeat(final long token) {
        // No-op in Topology A — there is no TTL
    }

    @Override
    public void release(final long token) {
        held.set(false);
    }

    @Override
    public boolean isHeld() {
        return held.get();
    }

    @Override
    public long currentFencingToken() {
        return fencingToken.get();
    }
}
