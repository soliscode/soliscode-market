/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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

    /// Creates a handle over a deploy's persistent state.
    ///
    /// @param deployIdArg the deploy this handle views
    /// @param statusFnArg function returning the deploy's current status
    /// @param abortFnArg action that aborts the deploy
    public DeployHandle(final String deployIdArg,
                          final Function<String, DeployStatus> statusFnArg,
                          final Runnable abortFnArg) {
        this.deployId = deployIdArg;
        this.statusFn = statusFnArg;
        this.abortFn = abortFnArg;
    }

    /// Returns the id of the deploy this handle views.
    ///
    /// @return the deploy id
    public String deployId() {
        return deployId;
    }

    /// Returns the deploy's current status.
    ///
    /// @return the deploy's current status
    public DeployStatus status() {
        return statusFn.apply(deployId);
    }

    /// Block until the deploy reaches a terminal state or `timeout`
    /// elapses. Returns the final status on either path; check
    /// `status.overall()` to discover the outcome.
    ///
    /// @param timeout the maximum time to wait for a terminal state
    /// @return the latest status, terminal if reached within the timeout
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

    /// Aborts the deploy.
    public void abort() {
        abortFn.run();
    }

    private static boolean isTerminal(final DeployStatus.Overall o) {
        return o == DeployStatus.Overall.COMPLETED
            || o == DeployStatus.Overall.FAILED
            || o == DeployStatus.Overall.ABORTED;
    }
}
