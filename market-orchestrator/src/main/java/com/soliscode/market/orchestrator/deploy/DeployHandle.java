package com.soliscode.market.orchestrator.deploy;

import java.time.Duration;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

/// A handle returned from [DeployDriver#startDeploy] that lets the
/// caller poll status, block on completion, or abort.
///
/// The handle is **a view** over the [DeployDriver]'s persistent state
/// in etcd — not a long-lived in-process object holding state. That
/// means a handle survives coordinator restart: the new coordinator
/// (or a promoted standby) can mint a new handle for the same deployId
/// and continue to drive it.
public final class DeployHandle {

    private final String deployId;
    private final Function<String, DeployStatus> statusFn;
    private final Runnable abortFn;

    public DeployHandle(final String deployIdArg,
                          final Function<String, DeployStatus> statusFnArg,
                          final Runnable abortFnArg) {
        this.deployId = deployIdArg;
        this.statusFn = statusFnArg;
        this.abortFn = abortFnArg;
    }

    public String deployId() {
        return deployId;
    }

    public DeployStatus status() {
        return statusFn.apply(deployId);
    }

    /// Block until the deploy reaches a terminal state or `timeout`
    /// elapses. Returns the final status on either path; check
    /// `status.overall()` to discover the outcome.
    public DeployStatus await(final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        DeployStatus latest;
        do {
            latest = status();
            if (isTerminal(latest.overall())) {
                return latest;
            }
            LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
        } while (System.nanoTime() < deadline);
        return latest;
    }

    public void abort() {
        abortFn.run();
    }

    private static boolean isTerminal(final DeployStatus.Overall o) {
        return o == DeployStatus.Overall.COMPLETED
            || o == DeployStatus.Overall.FAILED
            || o == DeployStatus.Overall.ABORTED;
    }
}
