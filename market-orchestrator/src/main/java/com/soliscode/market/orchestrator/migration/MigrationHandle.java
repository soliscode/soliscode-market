/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.migration;

import java.time.Duration;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/// Handle returned by [InstrumentMigrator#migrate]. Lets the caller
/// poll, await, or cancel the migration. Mirrors `DeployHandle` from
/// Phase 3.
///
/// Persistent state lives in etcd — the handle is a view, not state
/// itself. On coordinator restart a new handle can be minted for the
/// same instrumentId; both views observe the same record.
public final class MigrationHandle {

    private final int instrumentId;
    private final IntFunction<MigrationStatus> statusFn;
    private final Consumer<Integer> cancelFn;

    /// Creates a handle over a migration's persistent state.
    ///
    /// @param instrumentIdArg the instrument this handle views
    /// @param statusFnArg function returning the migration's current status
    /// @param cancelFnArg action that cancels the migration
    public MigrationHandle(final int instrumentIdArg,
                             final IntFunction<MigrationStatus> statusFnArg,
                             final Consumer<Integer> cancelFnArg) {
        this.instrumentId = instrumentIdArg;
        this.statusFn = statusFnArg;
        this.cancelFn = cancelFnArg;
    }

    /// Returns the id of the instrument this handle views.
    ///
    /// @return the instrument id
    public int instrumentId() {
        return instrumentId;
    }

    /// Returns the migration's current status.
    ///
    /// @return the migration's current status
    public MigrationStatus status() {
        return statusFn.apply(instrumentId);
    }

    /// Blocks until the migration reaches a terminal state or `timeout`
    /// elapses. Returns the final status either way.
    ///
    /// @param timeout the maximum time to wait for a terminal state
    /// @return the latest status, terminal if reached within the timeout
    public MigrationStatus await(final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        MigrationStatus latest;
        do {
            latest = status();
            if (isTerminal(latest.overall())) {
                return latest;
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        } while (System.nanoTime() < deadline);
        return latest;
    }

    /// Cancels the migration.
    public void cancel() {
        cancelFn.accept(instrumentId);
    }

    private static boolean isTerminal(final MigrationStatus.Overall o) {
        return o == MigrationStatus.Overall.COMPLETED
            || o == MigrationStatus.Overall.FAILED
            || o == MigrationStatus.Overall.CANCELLED
            || o == MigrationStatus.Overall.NOT_FOUND;
    }
}
