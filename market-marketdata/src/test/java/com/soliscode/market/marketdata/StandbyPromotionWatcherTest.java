/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.LeaseManager;

import static org.assertj.core.api.Assertions.assertThat;

/// Drives [StandbyPromotionWatcher]'s poll loop on its thread: a standby is promoted once, when
/// it acquires the market-data lease or finds it already held, and not on a token it does not
/// end up holding; a failed poll is retried.
@Tag("integration")
final class StandbyPromotionWatcherTest {

    private static final long POLL_MS = 1L;

    @Test
    void promotesOnceWhenTheLeaseIsAcquiredAfterSomeAttempts() throws InterruptedException {
        final ScriptedLease lease = new ScriptedLease(/*failuresBeforeGrant=*/ 3, /*throwFirst=*/ false);
        final AtomicInteger promotions = new AtomicInteger();
        final StandbyPromotionWatcher watcher = new StandbyPromotionWatcher(
                lease, new MarketDataLeaseHolder(lease), promotions::incrementAndGet, POLL_MS);

        watcher.start();
        try {
            assertThat(await(() -> promotions.get() == 1)).isTrue();
            assertThat(lease.attempts.get()).isEqualTo(4);
            pause(20);
            assertThat(promotions.get()).as("the loop ends once promoted").isEqualTo(1);
            assertThat(lease.attempts.get()).isEqualTo(4);
            watcher.notifyAcquired();
            assertThat(promotions.get()).as("notifyAcquired after promotion is a no-op").isEqualTo(1);
        } finally {
            watcher.stop();
        }
    }

    @Test
    void aLeaseAlreadyHeldCompletesThePromotionWithoutAcquiring() throws InterruptedException {
        final ScriptedLease lease = new ScriptedLease(0, false);
        lease.held = true;
        final AtomicInteger promotions = new AtomicInteger();
        final StandbyPromotionWatcher watcher = new StandbyPromotionWatcher(
                lease, new MarketDataLeaseHolder(lease), promotions::incrementAndGet, POLL_MS);

        watcher.start();
        try {
            assertThat(await(() -> promotions.get() == 1)).isTrue();
            assertThat(lease.attempts.get()).isZero();
        } finally {
            watcher.stop();
        }
    }

    @Test
    void aTokenNotFollowedByHoldingTheLeaseDoesNotPromote() throws InterruptedException {
        final ScriptedLease lease = new ScriptedLease(0, false);
        lease.grantWithoutHolding = true;
        final AtomicInteger promotions = new AtomicInteger();
        final StandbyPromotionWatcher watcher = new StandbyPromotionWatcher(
                lease, new MarketDataLeaseHolder(lease), promotions::incrementAndGet, POLL_MS);

        watcher.start();
        try {
            assertThat(await(() -> lease.attempts.get() >= 3)).isTrue();
        } finally {
            watcher.stop();
        }
        final int attemptsAtStop = lease.attempts.get();
        pause(30);
        assertThat(promotions.get()).isZero();
        assertThat(lease.attempts.get()).as("the loop ends on stop").isLessThanOrEqualTo(attemptsAtStop + 1);
    }

    @Test
    void aFailedPollIsRetried() throws InterruptedException {
        final ScriptedLease lease = new ScriptedLease(0, /*throwFirst=*/ true);
        final AtomicInteger promotions = new AtomicInteger();
        final StandbyPromotionWatcher watcher = new StandbyPromotionWatcher(
                lease, new MarketDataLeaseHolder(lease), promotions::incrementAndGet, POLL_MS);

        watcher.start();
        try {
            assertThat(await(() -> promotions.get() == 1)).isTrue();
            assertThat(lease.attempts.get()).as("one failed attempt, then the grant").isEqualTo(2);
        } finally {
            watcher.stop();
        }
    }

    @Test
    void notifyAcquiredPromotesOnceAndTheWatcherThenDoesNotPoll() throws InterruptedException {
        final ScriptedLease lease = new ScriptedLease(0, false);
        final AtomicInteger promotions = new AtomicInteger();
        final StandbyPromotionWatcher watcher = new StandbyPromotionWatcher(
                lease, new MarketDataLeaseHolder(lease), promotions::incrementAndGet, /*ttlSeconds=*/ 3);

        watcher.notifyAcquired();
        watcher.notifyAcquired();
        watcher.start();
        pause(20);
        watcher.stop();

        assertThat(promotions.get()).isEqualTo(1);
        assertThat(lease.attempts.get()).isZero();
    }

    private static boolean await(final BooleanSupplier condition) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            pause(1);
        }
        return condition.getAsBoolean();
    }

    /// A lease that refuses `failuresBeforeGrant` acquisitions, then grants token 5 and is held.
    private static final class ScriptedLease implements LeaseManager {
        final AtomicInteger attempts = new AtomicInteger();
        volatile boolean held;
        volatile boolean grantWithoutHolding;
        private final int failuresBeforeGrant;
        private final boolean throwFirst;

        ScriptedLease(final int failuresBeforeGrantArg, final boolean throwFirstArg) {
            this.failuresBeforeGrant = failuresBeforeGrantArg;
            this.throwFirst = throwFirstArg;
        }

        @Override
        public long tryAcquire() {
            final int n = attempts.incrementAndGet();
            if (throwFirst && n == 1) {
                throw new IllegalStateException("lease store unreachable");
            }
            if (grantWithoutHolding) {
                return 5L;
            }
            if (n > failuresBeforeGrant + (throwFirst ? 1 : 0)) {
                held = true;
                return 5L;
            }
            return -1L;
        }

        @Override public void heartbeat(final long fencingToken) { }
        @Override public void release(final long fencingToken) { held = false; }
        @Override public boolean isHeld() { return held; }
        @Override public long currentFencingToken() { return held ? 5L : -1L; }
    }

    /// Waits `millis` milliseconds (parks; a spurious wake-up parks again).
    private static void pause(final long millis) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (long left = deadline - System.nanoTime(); left > 0L; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }
}
