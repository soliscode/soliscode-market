/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.lease.LeaseKeepAliveResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.PutOption;

/// T-0588 (ADR 060, section 1) — the deciding replica's lease in the orchestrator's etcd: the key
/// `<prefix><region>/breach-decider`, created only if absent, under an etcd lease of
/// `lease-ttl` that the holder renews every third of it. Its token is the key's create revision
/// (the revision of the transaction that created it), which etcd raises at every creation.
///
/// etcd out of reach is never taken as "no holder": [#take] answers [#NOT_TAKEN], and a holder that
/// cannot renew has lost the lease once its time to live has passed since its last renewal.
///
/// Thread safety: the decider's thread only.
final class EtcdDeciderLease implements DeciderLease {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdDeciderLease.class);
    private static final long ASK_SECONDS = 5L;

    private final Client client;
    private final ByteSequence key;
    private final String holder;
    private final long ttlNanos;
    private final long ttlSeconds;
    private long leaseId;
    private long renewedAt;
    private long askedAt;
    private boolean warned;

    /// Connects to etcd.
    ///
    /// @param endpoints etcd's endpoints, separated by commas
    /// @param keyPrefix the key's prefix
    /// @param region the venue's region
    /// @param holderArg this replica's name, in the key's value
    /// @param ttl the lease's time to live, at least 2 s
    EtcdDeciderLease(final String endpoints, final String keyPrefix, final String region, final String holderArg,
            final Duration ttl) {
        this(Client.builder().endpoints(endpoints.split(",")).build(), keyPrefix, region, holderArg, ttl);
    }

    /// Uses a client (tests).
    ///
    /// @param clientArg the etcd client
    /// @param keyPrefix the key's prefix
    /// @param region the venue's region
    /// @param holderArg this replica's name, in the key's value
    /// @param ttl the lease's time to live, at least 2 s
    EtcdDeciderLease(final Client clientArg, final String keyPrefix, final String region, final String holderArg,
            final Duration ttl) {
        this.client = clientArg;
        this.key = ByteSequence.from(key(keyPrefix, region), StandardCharsets.UTF_8);
        this.holder = holderArg;
        this.ttlSeconds = Math.max(2L, ttl.toSeconds());
        this.ttlNanos = TimeUnit.SECONDS.toNanos(ttlSeconds);
    }

    /// The lease's key.
    ///
    /// @param keyPrefix the prefix
    /// @param region the region
    /// @return the key
    static String key(final String keyPrefix, final String region) {
        return keyPrefix + region + "/breach-decider";
    }

    @Override
    public long take() {
        long started = System.nanoTime();
        long granted = 0L;
        try {
            granted = client.getLeaseClient().grant(ttlSeconds).get(ASK_SECONDS, TimeUnit.SECONDS).getID();
            String value = "{\"holder\":\"" + holder + "\",\"takenAtEpochMillis\":" + RealTime.millis() + "}";
            TxnResponse txn = client.getKVClient().txn()
                    .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.createRevision(0)))
                    .Then(Op.put(key, ByteSequence.from(value, StandardCharsets.UTF_8),
                            PutOption.builder().withLeaseId(granted).build()))
                    .commit().get(ASK_SECONDS, TimeUnit.SECONDS);
            warned = false;
            if (!txn.isSucceeded()) {
                revokeUnused(granted);
                return NOT_TAKEN;
            }
            leaseId = granted;
            renewedAt = started;
            askedAt = started;
            long token = txn.getHeader().getRevision();
            LOG.warn("Breach levels: this replica ({}) took the deciding lease {} (token {}, lease {} s)", holder, key,
                    token, ttlSeconds);
            return token;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return NOT_TAKEN;
        } catch (final ExecutionException | TimeoutException | RuntimeException e) {
            if (granted != 0L) {
                revokeUnused(granted);
            }
            if (!warned) {
                warned = true; // once until etcd answers again
                LOG.warn("Breach levels: the deciding lease {} could not be asked for ({}); trying again", key,
                        e.toString());
            }
            return NOT_TAKEN;
        }
    }

    /// Revokes a lease that this replica did not take the key with (it would end at its TTL anyway).
    private void revokeUnused(final long lease) {
        try {
            client.getLeaseClient().revoke(lease).get(ASK_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException | RuntimeException e) {
            LOG.debug("Breach levels: revoking an unused lease {} failed; it ends at its TTL", lease, e);
        }
    }

    @Override
    public boolean keep(final long nowNanos) {
        if (leaseId == 0L) {
            return false;
        }
        if (nowNanos - askedAt >= ttlNanos / 3) {
            askedAt = nowNanos;
            try {
                LeaseKeepAliveResponse answer = client.getLeaseClient().keepAliveOnce(leaseId)
                        .get(ASK_SECONDS, TimeUnit.SECONDS);
                if (answer.getTTL() > 0) {
                    renewedAt = nowNanos;
                } else {
                    LOG.warn("Breach levels: the deciding lease {} has ended (lease {})", key, leaseId);
                    leaseId = 0L;
                    return false;
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (final ExecutionException | TimeoutException | RuntimeException e) {
                LOG.warn("Breach levels: the deciding lease {} could not be renewed ({})", key, e.toString());
            }
        }
        // Judged at the time after the renewal, which can wait up to ASK_SECONDS (Codex's branch review).
        boolean held = Math.max(nowNanos, System.nanoTime()) - renewedAt < ttlNanos;
        if (!held) {
            LOG.warn("Breach levels: the deciding lease {} was not renewed for its {} s: it is lost", key, ttlSeconds);
            leaseId = 0L;
        }
        return held;
    }

    @Override
    public void give() {
        long held = leaseId;
        leaseId = 0L;
        if (held == 0L) {
            return;
        }
        try {
            client.getLeaseClient().revoke(held).get(ASK_SECONDS, TimeUnit.SECONDS);
            LOG.warn("Breach levels: this replica ({}) gave up the deciding lease {}", holder, key);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException | RuntimeException e) {
            LOG.warn("Breach levels: giving up the deciding lease {} failed ({}); it ends at its TTL", key,
                    e.toString());
        }
    }

    @Override
    public void close() {
        give();
        client.close();
    }
}
