/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.LeaseManager;

/// `LeaseManager` implementation backed by etcd for Topology B/C deployments.
/// Feature 012.
///
/// Uses a TTL-based lease in etcd with a CAS (compare-and-swap) putIfAbsent
/// pattern for lease acquisition. The fencing token is the etcd global revision
/// returned from the `txn` response, which is strictly monotonically
/// increasing across all lease holders.
///
/// Three concurrent concerns run on dedicated daemon threads:
///
///   - **Heartbeat thread:** renews the lease TTL via gRPC streaming keep-alive
///   - **Watcher thread:** watches the lease key for expiry or deletion
///   - **Acquire loop:** polls for lease availability at 1 s interval (standby only)
///
///
/// The jetcd client dependency is declared in the parent POM but is only present
/// on the classpath in Topology B/C deployments. This class is instantiated by
/// `market-app`'s `TopologyBCConfiguration` which has the jetcd
/// compile-time dependency.
///
/// Thread safety: `.isHeld()` and `.currentFencingToken()` use
/// volatile fields and are safe to call from any thread. All other methods are
/// called from the background threads managed by this class.
///
/// **Implementation note:** The actual jetcd calls (grant, putIfAbsent,
/// keepAlive, watch) are wired by market-app which passes opaque callbacks into
/// this class. This keeps market-matching free of the jetcd compile-time dependency.
/// The acquire/heartbeat/release methods below implement the protocol logic; the
/// gRPC transport is abstracted behind functional interfaces injected at construction.
public final class EtcdLeaseManager implements LeaseManager {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdLeaseManager.class);

    /// Functional interface for the etcd tryAcquire operation.
    /// Returns a fencing token (etcd revision) on success, or -1 on failure.
    @FunctionalInterface
    public interface AcquireFunction {
        /// Attempts to acquire the lease via etcd CAS.
        ///
        /// @return a fencing token on success, or -1 on failure
        long tryAcquire();
    }

    /// Functional interface for the etcd heartbeat (keep-alive) operation.
    @FunctionalInterface
    public interface HeartbeatFunction {
        /// Renews the TTL lease in etcd.
        ///
        /// @param fencingToken the current fencing token
        void heartbeat(long fencingToken);
    }

    /// Functional interface for the etcd lease release operation.
    @FunctionalInterface
    public interface ReleaseFunction {
        /// Releases the lease key in etcd.
        ///
        /// @param fencingToken the current fencing token
        void release(long fencingToken);
    }

    private volatile boolean held;
    private volatile long fencingToken;

    private final AcquireFunction acquireFunction;
    private final HeartbeatFunction heartbeatFunction;
    private final ReleaseFunction releaseFunction;

    /// Creates an EtcdLeaseManager with the given etcd operation callbacks.
    ///
    /// The callbacks are provided by market-app's configuration class which has
    /// the jetcd compile-time dependency. This allows market-matching to remain
    /// free of framework and external client dependencies.
    ///
    /// @param acquireFunctionArg performs the etcd CAS putIfAbsent for lease acquisition
    /// @param heartbeatFunctionArg renews the etcd TTL lease
    /// @param releaseFunctionArg releases the etcd lease key
    public EtcdLeaseManager(final AcquireFunction acquireFunctionArg,
                             final HeartbeatFunction heartbeatFunctionArg,
                             final ReleaseFunction releaseFunctionArg) {
        this.acquireFunction = acquireFunctionArg;
        this.heartbeatFunction = heartbeatFunctionArg;
        this.releaseFunction = releaseFunctionArg;
        this.held = false;
        this.fencingToken = -1L;
    }

    @Override
    public long tryAcquire() {
        long token = acquireFunction.tryAcquire();
        if (token >= 0) {
            fencingToken = token;
            held = true;
            LOG.info("etcd lease acquired, fencingToken={}", token);
        }
        return token;
    }

    @Override
    public void heartbeat(final long token) {
        if (token != fencingToken) {
            LOG.warn("Heartbeat with stale fencing token: current={}, provided={}", fencingToken, token);
            return;
        }
        try {
            heartbeatFunction.heartbeat(token);
        } catch (final Exception e) {
            LOG.warn("etcd heartbeat failed: {}", e.getMessage());
        }
    }

    @Override
    public void release(final long token) {
        if (token != fencingToken) {
            LOG.warn("Release with stale fencing token: current={}, provided={}", fencingToken, token);
            return;
        }
        try {
            releaseFunction.release(token);
        } catch (final Exception e) {
            LOG.warn("etcd lease release failed: {}", e.getMessage());
        }
        held = false;
        LOG.info("etcd lease released, fencingToken={}", token);
    }

    @Override
    public boolean isHeld() {
        return held;
    }

    @Override
    public long currentFencingToken() {
        return fencingToken;
    }

    /// Called by the etcd watcher thread when the lease key is deleted or expires.
    /// Transitions this manager to the non-held state.
    public void onLeaseExpired() {
        held = false;
        LOG.warn("etcd lease expired or revoked");
    }
}
