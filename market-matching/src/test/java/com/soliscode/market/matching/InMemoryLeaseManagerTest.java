/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

/// Tests `InMemoryLeaseManager` — the Topology A lease manager that always reports held.
/// InMemoryLeaseManager is a simplified stub for Topology A where there is no competing process;
/// it does NOT implement the full distributed lease semantics (no -1 on second acquire,
/// no token increment on reacquisition). These tests document its actual behavior.
@Tag("unit")
class InMemoryLeaseManagerTest {

    @Test
    @DisplayName("should always be held after construction")
    void shouldAlwaysBeHeldAfterConstruction() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        assertThat(manager.isHeld()).isTrue();
    }

    @Test
    @DisplayName("should return positive token on acquire")
    void shouldReturnPositiveTokenOnAcquire() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token = manager.tryAcquire();
        assertThat(token).isGreaterThan(0L);
    }

    @Test
    @DisplayName("should return positive token on second acquire")
    void shouldReturnPositiveTokenOnSecondAcquire() {
        // InMemoryLeaseManager always returns the same token — no -1 because there is no contention
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token1 = manager.tryAcquire();
        long token2 = manager.tryAcquire();
        assertThat(token1).isGreaterThan(0L);
        assertThat(token2).isGreaterThan(0L);
    }

    @Test
    @DisplayName("should not become unheld after heartbeat")
    void shouldNotBecomeUnheldAfterHeartbeat() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token = manager.tryAcquire();
        manager.heartbeat(token);
        assertThat(manager.isHeld()).isTrue();
    }

    @Test
    @DisplayName("should become unheld after release")
    void shouldBecomeUnheldAfterRelease() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token = manager.tryAcquire();
        manager.release(token);
        assertThat(manager.isHeld()).isFalse();
    }

    @Test
    @DisplayName("should return current fencing token")
    void shouldReturnCurrentFencingToken() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token = manager.tryAcquire();
        assertThat(manager.currentFencingToken()).isEqualTo(token);
    }

    @Test
    @DisplayName("should not throw on heartbeat with stale token")
    void shouldNotThrowOnHeartbeatWithStaleToken() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token = manager.tryAcquire();
        assertThatNoException().isThrownBy(() -> manager.heartbeat(token - 1));
    }

    @Test
    @DisplayName("should not throw on release with stale token")
    void shouldNotThrowOnReleaseWithStaleToken() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        manager.tryAcquire();
        assertThatNoException().isThrownBy(() -> manager.release(0L));
    }

    @Test
    @DisplayName("should be thread safe for is held")
    void shouldBeThreadSafeForIsHeld() throws InterruptedException {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        manager.tryAcquire();
        int[] errors = {0};
        Thread[] threads = new Thread[10];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                try {
                    for (int j = 0; j < 1000; j++) {
                        manager.isHeld();
                        manager.currentFencingToken();
                    }
                } catch (final Exception e) {
                    errors[0]++;
                }
            });
        }
        for (final Thread t : threads) {
            t.start();
        }
        for (final Thread t : threads) {
            t.join(5000);
        }
        assertThat(errors[0]).isEqualTo(0);
    }
}
