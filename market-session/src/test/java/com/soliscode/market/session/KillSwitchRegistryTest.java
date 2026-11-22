/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("should be empty at init")
    void shouldBeEmptyAtInit() {
        assertThat(registry.isSessionBlocked(1)).isFalse();
        assertThat(registry.isFirmBlocked(1)).isFalse();
        assertThat(registry.isAccountBlocked(1)).isFalse();
    }

    @Test
    @DisplayName("should block session when block session called")
    void shouldBlockSessionWhenBlockSessionCalled() {
        registry.blockSession(42);
        assertThat(registry.isSessionBlocked(42)).isTrue();
    }

    @Test
    @DisplayName("should unblock session when unblock session called")
    void shouldUnblockSessionWhenUnblockSessionCalled() {
        registry.blockSession(42);
        registry.unblockSession(42);
        assertThat(registry.isSessionBlocked(42)).isFalse();
    }

    @Test
    @DisplayName("should block firm when block firm called")
    void shouldBlockFirmWhenBlockFirmCalled() {
        registry.blockFirm(7);
        assertThat(registry.isFirmBlocked(7)).isTrue();
    }

    @Test
    @DisplayName("should unblock firm when unblock firm called")
    void shouldUnblockFirmWhenUnblockFirmCalled() {
        registry.blockFirm(7);
        registry.unblockFirm(7);
        assertThat(registry.isFirmBlocked(7)).isFalse();
    }

    @Test
    @DisplayName("should block account when block account called")
    void shouldBlockAccountWhenBlockAccountCalled() {
        registry.blockAccount(99);
        assertThat(registry.isAccountBlocked(99)).isTrue();
    }

    @Test
    @DisplayName("should unblock account when unblock account called")
    void shouldUnblockAccountWhenUnblockAccountCalled() {
        registry.blockAccount(99);
        registry.unblockAccount(99);
        assertThat(registry.isAccountBlocked(99)).isFalse();
    }

    @Test
    @DisplayName("should return true from is blocked when session blocked")
    void shouldReturnTrueFromIsBlockedWhenSessionBlocked() {
        registry.blockSession(1);
        assertThat(registry.isBlocked(1, 2, 3)).isTrue();
    }

    @Test
    @DisplayName("should return true from is blocked when firm blocked")
    void shouldReturnTrueFromIsBlockedWhenFirmBlocked() {
        registry.blockFirm(2);
        assertThat(registry.isBlocked(1, 2, 3)).isTrue();
    }

    @Test
    @DisplayName("should return true from is blocked when account blocked")
    void shouldReturnTrueFromIsBlockedWhenAccountBlocked() {
        registry.blockAccount(3);
        assertThat(registry.isBlocked(1, 2, 3)).isTrue();
    }

    @Test
    @DisplayName("should return false from is blocked when none blocked")
    void shouldReturnFalseFromIsBlockedWhenNoneBlocked() {
        assertThat(registry.isBlocked(1, 2, 3)).isFalse();
    }

    @Test
    @DisplayName("should be idempotent when block called twice")
    void shouldBeIdempotentWhenBlockCalledTwice() {
        registry.blockSession(5);
        registry.blockSession(5);
        assertThat(registry.isSessionBlocked(5)).isTrue();
        registry.unblockSession(5);
        assertThat(registry.isSessionBlocked(5)).isFalse();
    }

    @Test
    @DisplayName("should keep firm and session independent")
    void shouldKeepFirmAndSessionIndependent() {
        registry.blockSession(1);
        assertThat(registry.isFirmBlocked(1)).isFalse();
        assertThat(registry.isSessionBlocked(1)).isTrue();
    }

    @Test
    @DisplayName("should clear all when clear all called")
    void shouldClearAllWhenClearAllCalled() {
        registry.blockSession(1);
        registry.blockFirm(2);
        registry.blockAccount(3);
        registry.clearAll();
        assertThat(registry.isSessionBlocked(1)).isFalse();
        assertThat(registry.isFirmBlocked(2)).isFalse();
        assertThat(registry.isAccountBlocked(3)).isFalse();
    }

    @Test
    @DisplayName("should be thread safe under concurrent access")
    void shouldBeThreadSafeUnderConcurrentAccess() throws InterruptedException {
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
                } catch (final Exception e) {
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
