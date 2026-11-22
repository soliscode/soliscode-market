/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.matching.EtcdLeaseManager;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.lease.LeaseKeepAliveResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.PutOption;

/// T-0092 — the matching lease across processes (Topology C and D: a matching primary and its
/// standby, on different hosts), in etcd: [EtcdLeaseManager]'s operations, with jetcd.
///
/// Whoever creates the lease key holds the lease; the key is bound to an etcd lease of
/// `market.lease.ttl-seconds`, kept alive by the matching process's `LeaseHolder`. A process that
/// stops releases it (the standby takes over at once); one that dies loses it when the TTL runs
/// out. The fencing token is the etcd revision at which the key was created.
///
/// Before, every role-driven matching process used an in-memory lease and so held it: a primary
/// and a standby that both received the commands both emitted their events.
public final class EtcdMatchingLease implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdMatchingLease.class);
    private static final long TIMEOUT_SECONDS = 5;

    private final Client client;
    private final ByteSequence key;
    private final ByteSequence holder;
    private final long ttlSeconds;
    private final EtcdLeaseManager manager;
    private volatile long leaseId;

    /// Connects to etcd.
    ///
    /// @param endpoints etcd endpoints
    /// @param keyPath the lease key, e.g. `/market/lease/matching/shard-0`
    /// @param holderId who holds it, written as the key's value (for operators)
    /// @param ttlSecondsArg the lease's TTL
    public EtcdMatchingLease(final List<String> endpoints, final String keyPath, final String holderId,
            final long ttlSecondsArg) {
        this.client = Client.builder().endpoints(endpoints.toArray(String[]::new)).build();
        this.key = ByteSequence.from(keyPath, StandardCharsets.UTF_8);
        this.holder = ByteSequence.from(holderId, StandardCharsets.UTF_8);
        this.ttlSeconds = ttlSecondsArg;
        this.manager = new EtcdLeaseManager(this::acquire, this::keepAlive, this::release);
    }

    /// The lease manager the matching engine uses.
    ///
    /// @return the manager
    public EtcdLeaseManager manager() {
        return manager;
    }

    // Revoking the unused lease is best effort, not waited for: a lease nobody revokes ends at its TTL.
    @SuppressWarnings("FutureReturnValueIgnored")
    private long acquire() {
        try {
            long lease = client.getLeaseClient().grant(ttlSeconds).get(TIMEOUT_SECONDS, TimeUnit.SECONDS).getID();
            TxnResponse txn = client.getKVClient().txn()
                    .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.createRevision(0)))
                    .Then(Op.put(key, holder, PutOption.builder().withLeaseId(lease).build()))
                    .commit().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!txn.isSucceeded()) {
                client.getLeaseClient().revoke(lease);
                return -1L;
            }
            leaseId = lease;
            return txn.getHeader().getRevision();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1L;
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("Matching lease: could not try {} ({})", key, e.toString());
            return -1L;
        }
    }

    private void keepAlive(final long fencingToken) {
        try {
            LeaseKeepAliveResponse response = client.getLeaseClient().keepAliveOnce(leaseId)
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (response.getTTL() <= 0) {
                manager.onLeaseExpired();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("Matching lease: keep-alive of {} failed ({}); the lease is lost", key, e.toString());
            manager.onLeaseExpired();
        }
    }

    private void release(final long fencingToken) {
        try {
            client.getLeaseClient().revoke(leaseId).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("Matching lease: release of {} failed ({}); it expires with its TTL", key, e.toString());
        }
    }

    @Override
    public void close() {
        client.close();
    }
}
