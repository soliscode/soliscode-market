/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

/// T-0588 (ADR 060, section 1) — the deciding replica's lease: which replica decides the venue's
/// breach levels. Its token (the etcd key's create revision) rises with each new holder; a shard
/// refuses an epoch opened under a lower token than one it has granted.
///
/// Thread safety: one thread, the decider's ([DeciderWorker]); its calls may wait for etcd.
interface DeciderLease extends AutoCloseable {

    /// Not taken: another holds it, or etcd could not be asked.
    long NOT_TAKEN = -1L;

    /// Tries to take the lease.
    ///
    /// @return the token if taken (0 or more), or [#NOT_TAKEN]
    long take();

    /// Renews the lease when due, and says whether it is still held: a holder that has not renewed it
    /// for its time to live has lost it.
    ///
    /// @param nowNanos the time, from `System.nanoTime()`
    /// @return `false` once lost
    boolean keep(long nowNanos);

    /// Gives the lease up, so that another replica can take it at once (best effort: a lease not given
    /// up ends at its time to live).
    void give();

    @Override
    void close();

    /// Whether a lease given up can be taken again: `false` for [#always], which is taken once.
    ///
    /// @return `true` by default
    default boolean takenAgain() {
        return true;
    }

    /// A lease with no etcd, for a replica told to decide always (`mode=always`): taken at once, with
    /// token 0, and never again once given up, so that a fenced replica stops deciding until it is
    /// restarted.
    ///
    /// @return the lease
    static DeciderLease always() {
        return new DeciderLease() {
            private boolean given;

            @Override
            public long take() {
                return given ? NOT_TAKEN : 0L;
            }

            @Override
            public boolean keep(final long nowNanos) {
                return !given;
            }

            @Override
            public void give() {
                given = true;
            }

            @Override
            public void close() {
                given = true;
            }

            @Override
            public boolean takenAgain() {
                return false;
            }
        };
    }
}
