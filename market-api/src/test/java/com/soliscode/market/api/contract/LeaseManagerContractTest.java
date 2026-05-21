package com.soliscode.market.api.contract;

import org.junit.jupiter.api.BeforeEach;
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
    void should_returnPositiveToken_when_leaseAcquired() {
        long token = leaseManager.tryAcquire();
        assertThat(token).isGreaterThan(0);
    }

    @Test
    void should_indicateHeld_when_acquired() {
        leaseManager.tryAcquire();
        assertThat(leaseManager.isHeld()).isTrue();
    }

    @Test
    void should_returnCurrentToken_when_leaseHeld() {
        long token = leaseManager.tryAcquire();
        assertThat(leaseManager.currentFencingToken()).isEqualTo(token);
    }

    @Test
    void should_returnNegativeOne_when_alreadyHeld() {
        leaseManager.tryAcquire();
        long second = leaseManager.tryAcquire();
        assertThat(second).isEqualTo(-1L);
    }

    @Test
    void should_indicateNotHeld_after_release() {
        long token = leaseManager.tryAcquire();
        leaseManager.release(token);
        assertThat(leaseManager.isHeld()).isFalse();
    }

    @Test
    void should_permitReacquisition_after_release() {
        long token = leaseManager.tryAcquire();
        leaseManager.release(token);
        long token2 = leaseManager.tryAcquire();
        assertThat(token2).isGreaterThan(0);
    }

    @Test
    void should_incrementToken_on_reacquisition() {
        long token1 = leaseManager.tryAcquire();
        leaseManager.release(token1);
        long token2 = leaseManager.tryAcquire();
        assertThat(token2).isGreaterThan(token1);
    }

    @Test
    void should_noOp_on_heartbeat_with_staleToken() {
        long token = leaseManager.tryAcquire();
        assertThatNoException().isThrownBy(() -> leaseManager.heartbeat(token - 1));
        assertThat(leaseManager.isHeld()).isTrue();
    }

    @Test
    void should_noOp_on_release_with_staleToken() {
        long token = leaseManager.tryAcquire();
        // Release with wrong token - should not throw
        assertThatNoException().isThrownBy(() -> leaseManager.release(token - 1));
    }

    @Test
    void should_beThreadSafe_for_isHeld_and_currentFencingToken() throws InterruptedException {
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
