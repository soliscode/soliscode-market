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

    public MigrationHandle(final int instrumentIdArg,
                             final IntFunction<MigrationStatus> statusFnArg,
                             final Consumer<Integer> cancelFnArg) {
        this.instrumentId = instrumentIdArg;
        this.statusFn = statusFnArg;
        this.cancelFn = cancelFnArg;
    }

    public int instrumentId() {
        return instrumentId;
    }

    public MigrationStatus status() {
        return statusFn.apply(instrumentId);
    }

    /// Blocks until the migration reaches a terminal state or `timeout`
    /// elapses. Returns the final status either way.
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
