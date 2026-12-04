/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;

/// Generates the `ExecID`s (FIX tag 17) of the reports that the session layer makes itself: a
/// count that only grows, as a decimal string.
///
/// In Topology A the count starts at 1; in Topologies B and C it is restored from the persisted
/// value. T-0513 (ADR 056, section 1): a gateway on a matching cluster keeps no count across its
/// starts. Its `ExecID`s are the identity of its fence record ([#under]), a full stop, and a count
/// from 1: a fence record's identity never repeats, so neither do they, and the full stop sets
/// them apart from the `ExecID` of an output record's report, which has none.
///
/// Thread safety: thread-safe (an `AtomicLong`, and a volatile prefix that is set before the
/// gateway serves).
public final class ExecIdGenerator {

    private final AtomicLong counter;
    private volatile @Nullable String prefix;

    /// Constructs a generator starting at `initialValue + 1`.
    ///
    /// @param initialValue the last issued value; next call to `next()` returns `initialValue + 1`
    public ExecIdGenerator(final long initialValue) {
        this.counter = new AtomicLong(initialValue);
    }

    /// Returns the next ExecID as a decimal string.
    ///
    /// @return the next monotonically increasing ExecID
    public String next() {
        final String under = prefix;
        long count = counter.incrementAndGet();
        return under == null ? Long.toString(count) : under + "." + count;
    }

    /// T-0513: from now on each `ExecID` is `identity`, a full stop, and a count that starts
    /// again at 1.
    ///
    /// @param identity the identity of the gateway's fence record, as an output record's `ExecID`
    ///        is written
    public void under(final String identity) {
        if (identity.isEmpty() || identity.indexOf('.') >= 0) {
            throw new IllegalArgumentException("not a record's identity: " + identity);
        }
        counter.set(0L);
        prefix = identity;
    }

    /// Returns the current (last issued) counter value. Used for persistence on shutdown.
    ///
    /// @return the last issued counter value
    public long current() {
        return counter.get();
    }
}
