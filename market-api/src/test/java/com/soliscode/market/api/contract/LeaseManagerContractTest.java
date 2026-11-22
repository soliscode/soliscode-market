/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.contract;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.LeaseManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

/// Abstract contract test for `LeaseManager` implementations.
/// Concrete subclasses in market-matching extend this.
public abstract class LeaseManagerContractTest {

    protected LeaseManager leaseManager;

    protected abstract LeaseManager createLeaseManager();

    @BeforeEach
    void setUp() {
        leaseManager = createLeaseManager();
    }

    @Test
    @DisplayName("should return positive token when lease acquired")
    void shouldReturnPositiveTokenWhenLeaseAcquired() {
        long token = leaseManager.tryAcquire();
        assertThat(token).isGreaterThan(0);
    }

    @Test
    @DisplayName("should indicate held when acquired")
    void shouldIndicateHeldWhenAcquired() {
        leaseManager.tryAcquire();
        assertThat(leaseManager.isHeld()).isTrue();
    }

    @Test
    @DisplayName("should return current token when lease held")
    void shouldReturnCurrentTokenWhenLeaseHeld() {
        long token = leaseManager.tryAcquire();
        assertThat(leaseManager.currentFencingToken()).isEqualTo(token);
    }

    @Test
    @DisplayName("should return negative one when already held")
    void shouldReturnNegativeOneWhenAlreadyHeld() {
        leaseManager.tryAcquire();
        long second = leaseManager.tryAcquire();
        assertThat(second).isEqualTo(-1L);
    }

    @Test
    @DisplayName("should indicate not held after release")
    void shouldIndicateNotHeldAfterRelease() {
        long token = leaseManager.tryAcquire();
        leaseManager.release(token);
        assertThat(leaseManager.isHeld()).isFalse();
    }

    @Test
    @DisplayName("should permit reacquisition after release")
    void shouldPermitReacquisitionAfterRelease() {
        long token = leaseManager.tryAcquire();
        leaseManager.release(token);
        long token2 = leaseManager.tryAcquire();
        assertThat(token2).isGreaterThan(0);
    }

    @Test
    @DisplayName("should increment token on reacquisition")
    void shouldIncrementTokenOnReacquisition() {
        long token1 = leaseManager.tryAcquire();
        leaseManager.release(token1);
        long token2 = leaseManager.tryAcquire();
        assertThat(token2).isGreaterThan(token1);
    }

    @Test
    @DisplayName("should no op on heartbeat with stale token")
    void shouldNoOpOnHeartbeatWithStaleToken() {
        long token = leaseManager.tryAcquire();
        assertThatNoException().isThrownBy(() -> leaseManager.heartbeat(token - 1));
        assertThat(leaseManager.isHeld()).isTrue();
    }

    @Test
    @DisplayName("should no op on release with stale token")
    void shouldNoOpOnReleaseWithStaleToken() {
        long token = leaseManager.tryAcquire();
        // Release with wrong token - should not throw
        assertThatNoException().isThrownBy(() -> leaseManager.release(token - 1));
    }

    @Test
    @DisplayName("should be thread safe for is held and current fencing token")
    void shouldBeThreadSafeForIsHeldAndCurrentFencingToken() throws InterruptedException {
        leaseManager.tryAcquire();

        int threadCount = 10;
        Thread[] threads = new Thread[threadCount];
        int[] errors = {0};

        for (int i = 0; i < threadCount; i++) {
            threads[i] = new Thread(() -> {
                try {
                    for (int j = 0; j < 1000; j++) {
                        leaseManager.isHeld();
                        leaseManager.currentFencingToken();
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
