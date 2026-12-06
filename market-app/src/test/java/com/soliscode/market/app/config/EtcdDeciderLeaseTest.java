/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.Lease;
import io.etcd.jetcd.Response;
import io.etcd.jetcd.Txn;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.lease.LeaseGrantResponse;
import io.etcd.jetcd.lease.LeaseKeepAliveResponse;
import io.etcd.jetcd.lease.LeaseRevokeResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.Op;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0588 (ADR 060, section 1) — the deciding replica's etcd lease, over a mocked client: the key is
/// created only if absent, its create revision is the token, a lost race gives the granted lease
/// back, renewals keep it, and a lease not renewed for its time to live is lost.
@Tag("unit")
class EtcdDeciderLeaseTest {

    private static final long LEASE = 42L;
    private static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(6);

    private final Client client = mock(Client.class);
    private final KV kv = mock(KV.class);
    private final Lease leases = mock(Lease.class);
    private final Txn txn = mock(Txn.class);
    private EtcdDeciderLease lease;

    @BeforeEach
    void setUp() {
        when(client.getKVClient()).thenReturn(kv);
        when(client.getLeaseClient()).thenReturn(leases);
        when(kv.txn()).thenReturn(txn);
        when(txn.If(any(Cmp.class))).thenReturn(txn);
        when(txn.Then(any(Op.class))).thenReturn(txn);
        LeaseGrantResponse grant = mock(LeaseGrantResponse.class);
        when(grant.getID()).thenReturn(LEASE);
        when(leases.grant(anyLong())).thenReturn(CompletableFuture.completedFuture(grant));
        when(leases.revoke(anyLong())).thenReturn(CompletableFuture.completedFuture(mock(LeaseRevokeResponse.class)));
        lease = new EtcdDeciderLease(client, "/market/orchestrator/", "r1", "host-2", Duration.ofSeconds(6));
    }

    @Test
    @DisplayName("the key is the region's; taken, the token is the creating transaction's revision")
    void takenTheTokenIsTheCreateRevision() {
        committed(true, 1_234L);

        assertThat(EtcdDeciderLease.key("/p/", "r1")).isEqualTo("/p/r1/breach-decider");
        assertThat(lease.take()).isEqualTo(1_234L);
        verify(leases).grant(6L);
        verify(leases, never()).revoke(anyLong());
    }

    @Test
    @DisplayName("held by another: not taken, and the lease granted for the try is given back")
    void heldByAnotherNotTaken() {
        committed(false, 9L);

        assertThat(lease.take()).isEqualTo(DeciderLease.NOT_TAKEN);
        verify(leases).revoke(LEASE);
        assertThat(lease.keep(System.nanoTime())).as("nothing held").isFalse();
    }

    @Test
    @DisplayName("etcd out of reach is never taken as no holder")
    void etcdOutOfReachIsNotTaken() {
        when(txn.commit()).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("no etcd")));

        assertThat(lease.take()).isEqualTo(DeciderLease.NOT_TAKEN);
        assertThat(lease.take()).as("again, logged once").isEqualTo(DeciderLease.NOT_TAKEN);
        verify(leases, org.mockito.Mockito.times(2)).revoke(LEASE);
    }

    @Test
    @DisplayName("a holder renews every third of the time to live; an ended lease, or none renewed for it, is lost")
    void aHolderRenewsAndLosesIt() {
        committed(true, 5L);
        long start = System.nanoTime();
        lease.take();
        LeaseKeepAliveResponse alive = mock(LeaseKeepAliveResponse.class);
        when(alive.getTTL()).thenReturn(6L);
        when(leases.keepAliveOnce(LEASE)).thenReturn(CompletableFuture.completedFuture(alive));

        assertThat(lease.keep(start + TTL_NANOS / 2)).isTrue();
        verify(leases).keepAliveOnce(LEASE);
        when(leases.keepAliveOnce(LEASE)).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("x")));
        assertThat(lease.keep(start + TTL_NANOS)).as("renewed half a time to live ago").isTrue();
        assertThat(lease.keep(start + TTL_NANOS * 2)).as("not renewed for its time to live").isFalse();

        committed(true, 6L);
        lease.take();
        LeaseKeepAliveResponse ended = mock(LeaseKeepAliveResponse.class);
        when(ended.getTTL()).thenReturn(0L);
        when(leases.keepAliveOnce(LEASE)).thenReturn(CompletableFuture.completedFuture(ended));
        assertThat(lease.keep(System.nanoTime() + TTL_NANOS / 2)).as("etcd says it ended").isFalse();
    }

    @Test
    @DisplayName("a renewal that fails after the time to live has passed loses the lease (judged after the call)")
    void aLateRenewalLosesTheLease() {
        EtcdDeciderLease shortLease = new EtcdDeciderLease(client, "/p/", "r1", "host-2", Duration.ofSeconds(2));
        committed(true, 5L);
        long start = System.nanoTime();
        shortLease.take();
        when(leases.keepAliveOnce(LEASE)).thenReturn(CompletableFuture.supplyAsync(() -> {
            throw new IllegalStateException("no answer from etcd");
        }, CompletableFuture.delayedExecutor(2_100L, TimeUnit.MILLISECONDS)));

        assertThat(shortLease.keep(start + TimeUnit.MILLISECONDS.toNanos(700))).isFalse();
    }

    @Test
    @DisplayName("giving it up revokes it once; closing gives it up and closes the client")
    void givingItUpRevokesIt() {
        committed(true, 5L);
        lease.take();

        lease.give();
        lease.give();
        verify(leases).revoke(LEASE);

        lease.close();
        verify(client).close();
    }

    private void committed(final boolean succeeded, final long revision) {
        TxnResponse response = mock(TxnResponse.class);
        when(response.isSucceeded()).thenReturn(succeeded);
        Response.Header header = mock(Response.Header.class);
        when(header.getRevision()).thenReturn(revision);
        when(response.getHeader()).thenReturn(header);
        when(txn.commit()).thenReturn(CompletableFuture.completedFuture(response));
    }
}
