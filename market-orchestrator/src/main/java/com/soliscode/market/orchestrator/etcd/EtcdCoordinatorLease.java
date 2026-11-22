/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.etcd;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.lease.LeaseGrantResponse;
import io.etcd.jetcd.lease.LeaseKeepAliveResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.PutOption;

/// Low-level etcd primitive for the coordinator lease.
///
/// One key — by default `/market/orchestrator/coordinator-lease` — holds
/// the identity of the currently authoritative coordinator. The key is
/// bound to an etcd lease with a TTL; if the lease holder fails to renew
/// (process crash, partition, GC pause longer than the TTL), etcd
/// auto-deletes the key and standby coordinators can acquire via CAS.
///
/// Acquisition uses an etcd transaction with `version == 0` predicate
/// (the key doesn't exist) so two coordinators racing the same etcd
/// cluster cannot both succeed; only the first transaction lands.
///
/// This class is the **primitive**; the lifecycle (acquire-loop +
/// keep-alive thread + handing the active state out to the rest of the
/// coordinator) lives in
/// [com.soliscode.market.orchestrator.coordinator.CoordinatorLeaseManager].
public final class EtcdCoordinatorLease {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdCoordinatorLease.class);

    private final Client client;
    private final ByteSequence key;
    private final long ttlSeconds;

    /// Creates a coordinator lease backed by an etcd key.
    ///
    /// @param clientArg the jetcd client
    /// @param keyPath the etcd key used to hold the lease
    /// @param ttlSecondsArg the lease TTL in seconds (must be positive)
    public EtcdCoordinatorLease(final Client clientArg, final String keyPath, final long ttlSecondsArg) {
        if (ttlSecondsArg <= 0) {
            throw new IllegalArgumentException("ttlSeconds must be positive");
        }
        this.client = clientArg;
        this.key = ByteSequence.from(keyPath, StandardCharsets.UTF_8);
        this.ttlSeconds = ttlSecondsArg;
    }

    // Revoking a lease that lost the race is best effort, not awaited: an unrevoked one expires at its TTL.
    /// Tries to acquire the lease for `coordinatorId`. Returns the etcd
    /// lease id on success, or empty if another coordinator is already
    /// authoritative.
    ///
    /// @param coordinatorId the coordinator attempting to acquire the lease
    /// @return the etcd lease id on success, or empty if another coordinator holds it
    @SuppressWarnings("FutureReturnValueIgnored")
    public Optional<Long> tryAcquire(final String coordinatorId) {
        try {
            LeaseGrantResponse grant = client.getLeaseClient()
                .grant(ttlSeconds).get(5, TimeUnit.SECONDS);
            long leaseId = grant.getID();

            ByteSequence value = ByteSequence.from(coordinatorId, StandardCharsets.UTF_8);
            PutOption put = PutOption.builder().withLeaseId(leaseId).build();

            TxnResponse txn = client.getKVClient().txn()
                .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.version(0)))
                .Then(Op.put(key, value, put))
                .commit().get(5, TimeUnit.SECONDS);

            if (txn.isSucceeded()) {
                LOG.info("CoordinatorLease acquired: coordinator={} leaseId={} ttl={}s",
                    coordinatorId, leaseId, ttlSeconds);
                return Optional.of(leaseId);
            } else {
                // Another coordinator holds the key — revoke the lease we just granted
                client.getLeaseClient().revoke(leaseId);
                return Optional.empty();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted acquiring coordinator lease", e);
        } catch (final ExecutionException | TimeoutException e) {
            throw new EtcdStoreException("failed acquiring coordinator lease", e);
        }
    }

    /// Sends a one-shot lease keep-alive. Returns false if the lease has
    /// already expired or been revoked.
    ///
    /// @param leaseId the etcd lease id to keep alive
    /// @return `true` if the lease is still alive after the keep-alive
    public boolean keepAliveOnce(final long leaseId) {
        try {
            LeaseKeepAliveResponse resp = client.getLeaseClient()
                .keepAliveOnce(leaseId).get(5, TimeUnit.SECONDS);
            return resp.getTTL() > 0;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("Lease keepAlive failed for leaseId={}: {}", leaseId, e.getMessage());
            return false;
        }
    }

    /// Releases the lease (and therefore the key). Called on graceful
    /// coordinator shutdown so the next standby acquires immediately
    /// rather than waiting for TTL expiry.
    ///
    /// @param leaseId the etcd lease id to revoke
    public void revoke(final long leaseId) {
        try {
            client.getLeaseClient().revoke(leaseId).get(5, TimeUnit.SECONDS);
            LOG.info("CoordinatorLease revoked: leaseId={}", leaseId);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("Lease revoke failed for leaseId={}: {}", leaseId, e.getMessage());
        }
    }

    /// Reads the current lease holder (if any). Used by standby
    /// coordinators to display who they are waiting on.
    ///
    /// @return the current lease holder's coordinator id, or empty if unheld
    public Optional<String> currentHolder() {
        try {
            GetResponse resp = client.getKVClient().get(key).get(5, TimeUnit.SECONDS);
            if (resp.getKvs().isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(resp.getKvs().get(0).getValue().toString(StandardCharsets.UTF_8));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading lease holder", e);
        } catch (final ExecutionException | TimeoutException e) {
            throw new EtcdStoreException("failed reading lease holder", e);
        }
    }

    /// Test-only: deletes the lease key so the next acquirer starts
    /// clean. Production paths should always go through revoke().
    public void deleteForTest() {
        try {
            client.getKVClient().delete(key).get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("delete for test failed: {}", e.getMessage());
        }
    }
}
