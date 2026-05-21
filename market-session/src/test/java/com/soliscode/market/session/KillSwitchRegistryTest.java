package com.soliscode.market.session;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class KillSwitchRegistryTest {

    private KillSwitchRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new KillSwitchRegistry();
    }

    @Test
    void should_beEmptyAtInit() {
        assertThat(registry.isSessionBlocked(1)).isFalse();
        assertThat(registry.isFirmBlocked(1)).isFalse();
        assertThat(registry.isAccountBlocked(1)).isFalse();
    }

    @Test
    void should_blockSession_when_blockSessionCalled() {
        registry.blockSession(42);
        assertThat(registry.isSessionBlocked(42)).isTrue();
    }

    @Test
    void should_unblockSession_when_unblockSessionCalled() {
        registry.blockSession(42);
        registry.unblockSession(42);
        assertThat(registry.isSessionBlocked(42)).isFalse();
    }

    @Test
    void should_blockFirm_when_blockFirmCalled() {
        registry.blockFirm(7);
        assertThat(registry.isFirmBlocked(7)).isTrue();
    }

    @Test
    void should_unblockFirm_when_unblockFirmCalled() {
        registry.blockFirm(7);
        registry.unblockFirm(7);
        assertThat(registry.isFirmBlocked(7)).isFalse();
    }

    @Test
    void should_blockAccount_when_blockAccountCalled() {
        registry.blockAccount(99);
        assertThat(registry.isAccountBlocked(99)).isTrue();
    }

    @Test
    void should_unblockAccount_when_unblockAccountCalled() {
        registry.blockAccount(99);
        registry.unblockAccount(99);
        assertThat(registry.isAccountBlocked(99)).isFalse();
    }

    @Test
    void should_returnTrue_from_isBlocked_when_sessionBlocked() {
        registry.blockSession(1);
        assertThat(registry.isBlocked(1, 2, 3)).isTrue();
    }

    @Test
    void should_returnTrue_from_isBlocked_when_firmBlocked() {
        registry.blockFirm(2);
        assertThat(registry.isBlocked(1, 2, 3)).isTrue();
    }

    @Test
    void should_returnTrue_from_isBlocked_when_accountBlocked() {
        registry.blockAccount(3);
        assertThat(registry.isBlocked(1, 2, 3)).isTrue();
    }

    @Test
    void should_returnFalse_from_isBlocked_when_noneBlocked() {
        assertThat(registry.isBlocked(1, 2, 3)).isFalse();
    }

    @Test
    void should_beIdempotent_when_blockCalledTwice() {
        registry.blockSession(5);
        registry.blockSession(5);
        assertThat(registry.isSessionBlocked(5)).isTrue();
        registry.unblockSession(5);
        assertThat(registry.isSessionBlocked(5)).isFalse();
    }

    @Test
    void should_keepFirmAndSessionIndependent() {
        registry.blockSession(1);
        assertThat(registry.isFirmBlocked(1)).isFalse();
        assertThat(registry.isSessionBlocked(1)).isTrue();
    }

    @Test
    void should_clearAll_when_clearAllCalled() {
        registry.blockSession(1);
        registry.blockFirm(2);
        registry.blockAccount(3);
        registry.clearAll();
        assertThat(registry.isSessionBlocked(1)).isFalse();
        assertThat(registry.isFirmBlocked(2)).isFalse();
        assertThat(registry.isAccountBlocked(3)).isFalse();
    }

    @Test
    void should_beThreadSafe_underConcurrentAccess() throws InterruptedException {
        int threadCount = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicInteger errors = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            final int id = i + 1;
            executor.submit(() -> {
                try {
                    latch.await();
                    for (int j = 0; j < 1000; j++) {
                        registry.blockSession(id);
                        registry.isSessionBlocked(id);
                        registry.unblockSession(id);
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                }
            });
        }
        latch.countDown();
        executor.shutdown();
        executor.awaitTermination(10, TimeUnit.SECONDS);
        assertThat(errors.get()).isEqualTo(0);
    }
}
