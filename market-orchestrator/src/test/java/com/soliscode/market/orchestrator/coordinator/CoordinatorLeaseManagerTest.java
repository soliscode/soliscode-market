/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.etcd.EtcdCoordinatorLease;
import com.soliscode.market.orchestrator.etcd.EtcdStoreException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Unit tests for [CoordinatorLeaseManager]: acquiring the coordinator lease, renewing it, losing
/// it, and releasing it on close. The etcd lease is a mock.
@Tag("unit")
class CoordinatorLeaseManagerTest {

    /// A TTL of 3 s: the lease is renewed every second and looked for every 300 ms.
    private static final long TTL_SECONDS = 3;

    private final EtcdCoordinatorLease lease = mock(EtcdCoordinatorLease.class);
    private final AtomicInteger acquired = new AtomicInteger();
    private final AtomicInteger lost = new AtomicInteger();
    private CoordinatorLeaseManager manager = manager(acquired::incrementAndGet, lost::incrementAndGet);

    @AfterEach
    void tearDown() {
        manager.close();
    }

    @Test
    @DisplayName("a coordinator not started does not contend, and closing it releases nothing")
    void notStarted() {
        when(lease.currentHolder()).thenReturn(Optional.of("other"));
        assertThat(manager.isContending()).isFalse();
        assertThat(manager.isActive()).isFalse();
        assertThat(manager.currentHolder()).contains("other");
        assertThat(manager.coordinatorId()).isEqualTo("c1");
        manager.close();
        verify(lease, never()).revoke(anyLong());
    }

    @Test
    @DisplayName("the lease is acquired once free, after a refusal and a failure, and released on close")
    void acquiresAndReleases() {
        when(lease.tryAcquire("c1"))
            .thenReturn(Optional.empty())
            .thenThrow(new EtcdStoreException("failed acquiring coordinator lease", new IllegalStateException()))
            .thenReturn(Optional.of(7L));
        when(lease.keepAliveOnce(7L)).thenReturn(true);
        manager.start();
        manager.start();
        assertThat(manager.isContending()).isTrue();
        awaitTrue(manager::isActive);
        assertThat(acquired).hasValue(1);

        manager.close();
        verify(lease).revoke(7L);
        assertThat(manager.isActive()).isFalse();
        assertThat(manager.isContending()).isFalse();
        assertThat(lost).hasValue(0);
    }

    @Test
    @DisplayName("a coordinator closed while the lease is held elsewhere stops contending and revokes nothing")
    void closedWhileTheLeaseIsHeldElsewhere() {
        when(lease.tryAcquire("c1")).thenReturn(Optional.empty());
        manager.start();
        awaitTrue(() -> mockingDetailsInvocations() >= 2);
        manager.close();
        assertThat(manager.isContending()).isFalse();
        assertThat(manager.isActive()).isFalse();
        assertThat(acquired).hasValue(0);
        verify(lease, never()).revoke(anyLong());
    }

    @Test
    @DisplayName("a renewal refused loses the lease, and the coordinator contends for it again")
    void aRefusedRenewalLosesTheLease() {
        when(lease.tryAcquire("c1")).thenReturn(Optional.of(7L), Optional.of(8L));
        when(lease.keepAliveOnce(7L)).thenReturn(false);
        when(lease.keepAliveOnce(8L)).thenReturn(true);
        manager.start();
        awaitTrue(() -> lost.get() == 1);
        awaitTrue(() -> acquired.get() == 2 && manager.isActive());
        verify(lease, atLeast(2)).tryAcquire("c1");
    }

    @Test
    @DisplayName("a renewal that fails loses the lease, and callbacks that throw are survived")
    void aFailedRenewalLosesTheLease() {
        manager = manager(() -> {
            acquired.incrementAndGet();
            throw new IllegalStateException("acquired callback");
        }, () -> {
            lost.incrementAndGet();
            throw new IllegalStateException("lost callback");
        });
        when(lease.tryAcquire("c1")).thenReturn(Optional.of(7L), Optional.empty());
        when(lease.keepAliveOnce(7L))
            .thenThrow(new EtcdStoreException("failed renewing coordinator lease", new IllegalStateException()));
        manager.start();
        awaitTrue(() -> lost.get() == 1);
        assertThat(acquired).hasValue(1);
        assertThat(manager.isActive()).isFalse();
        manager.close();
        verify(lease, never()).revoke(anyLong());
    }

    /// How many times the coordinator has asked for the lease.
    private long mockingDetailsInvocations() {
        return mockingDetails(lease).getInvocations().stream()
            .filter(i -> "tryAcquire".equals(i.getMethod().getName())).count();
    }

    private CoordinatorLeaseManager manager(final Runnable onAcquired, final Runnable onLost) {
        return new CoordinatorLeaseManager(lease, "c1", TTL_SECONDS, onAcquired, onLost);
    }

    private static void awaitTrue(final BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 10 s");
            }
            LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
    }
}
