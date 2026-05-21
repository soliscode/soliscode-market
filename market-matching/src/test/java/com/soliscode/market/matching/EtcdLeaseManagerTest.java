package com.soliscode.market.matching;

import java.util.concurrent.atomic.AtomicLong;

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
    void should_becomeHeld_when_acquireSucceeds() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 42L, token -> {}, token -> {});

        long token = manager.tryAcquire();

        assertThat(token).isEqualTo(42L);
        assertThat(manager.isHeld()).isTrue();
        assertThat(manager.currentFencingToken()).isEqualTo(42L);
    }

    // AC-MHA-1: failed acquisition (returns -1) does not change state
    @Test
    void should_remainNotHeld_when_acquireFails() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> -1L, token -> {}, token -> {});

        long token = manager.tryAcquire();

        assertThat(token).isEqualTo(-1L);
        assertThat(manager.isHeld()).isFalse();
    }

    // AC-MHA-5: fencing token from acquire is preserved
    @Test
    void should_returnFencingToken_afterAcquire() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 99L, token -> {}, token -> {});

        manager.tryAcquire();

        assertThat(manager.currentFencingToken()).isEqualTo(99L);
    }

    // AC-MHA-2: heartbeat with current token delegates to callback
    @Test
    void should_callHeartbeatFunction_when_tokenIsCurrent() {
        AtomicLong heartbeatToken = new AtomicLong(-1L);
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 10L, heartbeatToken::set, token -> {});

        manager.tryAcquire();
        manager.heartbeat(10L);

        assertThat(heartbeatToken.get()).isEqualTo(10L);
    }

    // AC-MHA-2: heartbeat with stale token is ignored
    @Test
    void should_ignoreHeartbeat_when_tokenIsStale() {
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
    void should_becomeNotHeld_when_released() {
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
    void should_ignoreRelease_when_tokenIsStale() {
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
    void should_becomeNotHeld_when_leaseExpires() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 10L, token -> {}, token -> {});

        manager.tryAcquire();
        assertThat(manager.isHeld()).isTrue();

        manager.onLeaseExpired();

        assertThat(manager.isHeld()).isFalse();
    }

    @Test
    void should_notBeHeld_initially() {
        EtcdLeaseManager manager = new EtcdLeaseManager(
                () -> 1L, token -> {}, token -> {});

        assertThat(manager.isHeld()).isFalse();
        assertThat(manager.currentFencingToken()).isEqualTo(-1L);
    }

    @Test
    void should_notThrow_when_heartbeatCallbackFails() {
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
    void should_notThrow_when_releaseCallbackFails() {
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
    void should_updateFencingToken_on_reacquire() {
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
