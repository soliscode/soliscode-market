/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

/// Tests for `EtcdLeaseManager`: acquire/release/renew via functional callbacks.
/// Covers AC-MHA-1 (lease acquisition), AC-MHA-2 (heartbeat), AC-MHA-4 (release),
/// AC-MHA-5 (fencing token), AC-MHA-6 (lease expiry detection).
@Tag("unit")
class EtcdLeaseManagerTest {

    // AC-MHA-1: successful acquisition sets held=true and returns token
    @Test
    @DisplayName("should become held when acquire succeeds")
    void shouldBecomeHeldWhenAcquireSucceeds() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 42L, token -> {}, token -> {});

        long token = manager.tryAcquire();

        assertThat(token).isEqualTo(42L);
        assertThat(manager.isHeld()).isTrue();
        assertThat(manager.currentFencingToken()).isEqualTo(42L);
    }

    // AC-MHA-1: failed acquisition (returns -1) does not change state
    @Test
    @DisplayName("should remain not held when acquire fails")
    void shouldRemainNotHeldWhenAcquireFails() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> -1L, token -> {}, token -> {});

        long token = manager.tryAcquire();

        assertThat(token).isEqualTo(-1L);
        assertThat(manager.isHeld()).isFalse();
    }

    // AC-MHA-5: fencing token from acquire is preserved
    @Test
    @DisplayName("should return fencing token after acquire")
    void shouldReturnFencingTokenAfterAcquire() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 99L, token -> {}, token -> {});

        manager.tryAcquire();

        assertThat(manager.currentFencingToken()).isEqualTo(99L);
    }

    // AC-MHA-2: heartbeat with current token delegates to callback
    @Test
    @DisplayName("should call heartbeat function when token is current")
    void shouldCallHeartbeatFunctionWhenTokenIsCurrent() {
        AtomicLong heartbeatToken = new AtomicLong(-1L);
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 10L, heartbeatToken::set, token -> {});

        manager.tryAcquire();
        manager.heartbeat(10L);

        assertThat(heartbeatToken.get()).isEqualTo(10L);
    }

    // AC-MHA-2: heartbeat with stale token is ignored
    @Test
    @DisplayName("should ignore heartbeat when token is stale")
    void shouldIgnoreHeartbeatWhenTokenIsStale() {
        AtomicLong heartbeatToken = new AtomicLong(-1L);
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 10L, heartbeatToken::set, token -> {});

        manager.tryAcquire();
        manager.heartbeat(5L); // stale token

        // heartbeat function should not have been called
        assertThat(heartbeatToken.get()).isEqualTo(-1L);
    }

    // AC-MHA-4: release with current token transitions to not-held
    @Test
    @DisplayName("should become not held when released")
    void shouldBecomeNotHeldWhenReleased() {
        AtomicLong releasedToken = new AtomicLong(-1L);
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 10L, token -> {}, releasedToken::set);

        manager.tryAcquire();
        assertThat(manager.isHeld()).isTrue();

        manager.release(10L);

        assertThat(manager.isHeld()).isFalse();
        assertThat(releasedToken.get()).isEqualTo(10L);
    }

    // AC-MHA-4: release with stale token is ignored
    @Test
    @DisplayName("should ignore release when token is stale")
    void shouldIgnoreReleaseWhenTokenIsStale() {
        AtomicLong releasedToken = new AtomicLong(-1L);
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 10L, token -> {}, releasedToken::set);

        manager.tryAcquire();
        manager.release(5L); // stale token

        assertThat(manager.isHeld()).isTrue();
        assertThat(releasedToken.get()).isEqualTo(-1L);
    }

    // AC-MHA-6: onLeaseExpired transitions to not-held
    @Test
    @DisplayName("should become not held when lease expires")
    void shouldBecomeNotHeldWhenLeaseExpires() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 10L, token -> {}, token -> {});

        manager.tryAcquire();
        assertThat(manager.isHeld()).isTrue();

        manager.onLeaseExpired();

        assertThat(manager.isHeld()).isFalse();
    }

    @Test
    @DisplayName("should not be held initially")
    void shouldNotBeHeldInitially() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 1L, token -> {}, token -> {});

        assertThat(manager.isHeld()).isFalse();
        assertThat(manager.currentFencingToken()).isEqualTo(-1L);
    }

    @Test
    @DisplayName("should not throw when heartbeat callback fails")
    void shouldNotThrowWhenHeartbeatCallbackFails() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 10L,
                token -> { throw new RuntimeException("etcd unavailable"); },
                token -> {});

        manager.tryAcquire();

        assertThatNoException().isThrownBy(() -> manager.heartbeat(10L));
        // Manager remains held even if heartbeat fails (until lease expires)
        assertThat(manager.isHeld()).isTrue();
    }

    @Test
    @DisplayName("should not throw when release callback fails")
    void shouldNotThrowWhenReleaseCallbackFails() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 10L,
                token -> {},
                token -> { throw new RuntimeException("etcd unavailable"); });

        manager.tryAcquire();

        assertThatNoException().isThrownBy(() -> manager.release(10L));
        // Release still transitions held to false even on callback failure
        assertThat(manager.isHeld()).isFalse();
    }

    // AC-MHA-5: reacquire gets new fencing token
    @Test
    @DisplayName("should update fencing token on reacquire")
    void shouldUpdateFencingTokenOnReacquire() {
        AtomicLong tokenSequence = new AtomicLong(10L);
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> tokenSequence.getAndAdd(10L), token -> {}, token -> {});

        manager.tryAcquire();
        assertThat(manager.currentFencingToken()).isEqualTo(10L);

        manager.release(10L);
        manager.tryAcquire();
        assertThat(manager.currentFencingToken()).isEqualTo(20L);
        assertThat(manager.isHeld()).isTrue();
    }
}
