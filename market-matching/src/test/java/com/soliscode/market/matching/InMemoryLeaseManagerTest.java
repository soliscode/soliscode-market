package com.soliscode.market.matching;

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
    void should_alwaysBeHeld_after_construction() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        assertThat(manager.isHeld()).isTrue();
    }

    @Test
    void should_returnPositiveToken_on_acquire() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token = manager.tryAcquire();
        assertThat(token).isGreaterThan(0L);
    }

    @Test
    void should_returnPositiveToken_on_secondAcquire() {
        // InMemoryLeaseManager always returns the same token — no -1 because there is no contention
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token1 = manager.tryAcquire();
        long token2 = manager.tryAcquire();
        assertThat(token1).isGreaterThan(0L);
        assertThat(token2).isGreaterThan(0L);
    }

    @Test
    void should_notBecomeUnheld_after_heartbeat() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token = manager.tryAcquire();
        manager.heartbeat(token);
        assertThat(manager.isHeld()).isTrue();
    }

    @Test
    void should_becomeUnheld_after_release() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token = manager.tryAcquire();
        manager.release(token);
        assertThat(manager.isHeld()).isFalse();
    }

    @Test
    void should_returnCurrentFencingToken() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token = manager.tryAcquire();
        assertThat(manager.currentFencingToken()).isEqualTo(token);
    }

    @Test
    void should_notThrow_on_heartbeat_with_staleToken() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        long token = manager.tryAcquire();
        assertThatNoException().isThrownBy(() -> manager.heartbeat(token - 1));
    }

    @Test
    void should_notThrow_on_release_with_staleToken() {
        InMemoryLeaseManager manager = new InMemoryLeaseManager();
        manager.tryAcquire();
        assertThatNoException().isThrownBy(() -> manager.release(0L));
    }

    @Test
    void should_beThreadSafe_for_isHeld() throws InterruptedException {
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
                } catch (Exception e) {
                    errors[0]++;
                }
            });
        }
        for (Thread t : threads) {
            t.start();
        }
        for (Thread t : threads) {
            t.join(5000);
        }
        assertThat(errors[0]).isEqualTo(0);
    }
}
