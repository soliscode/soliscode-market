/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0378 — the send locks are one per publication, by identity, and do not keep a publication
/// that is no longer used (a closed venue's library stayed in memory whole).
@Tag("unit")
class PublicationLocksTest {

    private final PublicationLocks locksUnderTest = new PublicationLocks();

    /// A key equal to another but not the same object.
    private record Named(String name) { }

    @Test
    @DisplayName("one publication has one fair lock")
    void onePublicationHasOneFairLock() {
        Object publication = new Object();

        ReentrantLock lock = locksUnderTest.lockFor(publication);

        assertThat(locksUnderTest.lockFor(publication)).isSameAs(lock);
        assertThat(lock.isFair()).isTrue();
        assertThat(locksUnderTest.size()).isEqualTo(1);
        Reference.reachabilityFence(publication);
    }

    @Test
    @DisplayName("publications are told apart by identity, not equality")
    void publicationsAreToldApartByIdentity() {
        Named first = new Named("pub");
        Named second = new Named("pub");

        assertThat(locksUnderTest.lockFor(first)).isNotSameAs(locksUnderTest.lockFor(second));
        assertThat(locksUnderTest.size()).isEqualTo(2);
        Reference.reachabilityFence(first);
        Reference.reachabilityFence(second);
    }

    @Test
    @DisplayName("a publication no longer used is not kept, and its lock is removed")
    void aPublicationNoLongerUsedIsNotKept() {
        Object kept = new Object();
        ReentrantLock keptLock = locksUnderTest.lockFor(kept);
        WeakReference<Object> gone = lockAndDrop();
        assertThat(locksUnderTest.size()).isEqualTo(2);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline && (gone.get() != null || locksUnderTest.size() != 1)) {
            System.gc();
            Thread.onSpinWait();
        }

        assertThat(gone.get()).as("the publication is collected").isNull();
        assertThat(locksUnderTest.size()).as("its lock is removed").isEqualTo(1);
        assertThat(locksUnderTest.lockFor(kept)).as("a publication in use keeps its lock").isSameAs(keptLock);
    }

    /// T-0469: a lock records its gate and the thread that polled its library; both reach the
    /// publication (the gate through its library, an ended thread through its task), and neither may
    /// keep it from being collected.
    @Test
    @DisplayName("a publication whose lock has a gate and a poll thread is still collected")
    void aPublicationWithAGateAndAPollThreadIsStillCollected() throws InterruptedException {
        WeakReference<Object> gone = gateAndPollThenDrop();
        assertThat(locksUnderTest.size()).isEqualTo(1);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline && (gone.get() != null || locksUnderTest.size() != 0)) {
            System.gc();
            Thread.onSpinWait();
        }

        assertThat(gone.get()).as("the publication is collected").isNull();
        assertThat(locksUnderTest.size()).as("its lock is removed").isZero();
    }

    private WeakReference<Object> gateAndPollThenDrop() throws InterruptedException {
        Object publication = new Object();
        PublicationLocks.PublicationLock lock = locksUnderTest.lockFor(publication);
        lock.gate(session -> {
            Reference.reachabilityFence(publication);
            return session;
        });
        Thread poller = new Thread(() -> {
            lock.poller(Thread.currentThread());
            Reference.reachabilityFence(publication);
        });
        poller.start();
        poller.join();
        assertThat(lock.polledBy(poller)).isTrue();
        assertThat(lock.polledBy(Thread.currentThread())).isFalse();
        return new WeakReference<>(publication);
    }

    @Test
    @DisplayName("a key equals itself and a key for the same live publication, and nothing else")
    void aKeyEqualsItselfAndAKeyForTheSamePublication() {
        Object publication = new Object();
        PublicationLocks.WeakKey key = new PublicationLocks.WeakKey(publication, new ReferenceQueue<>());
        PublicationLocks.Probe probe = new PublicationLocks.Probe();
        probe.set(publication);

        assertThat(equal(key, key)).isTrue();
        assertThat(equal(key, probe)).isTrue();
        assertThat(equal(probe, key)).isTrue();
        assertThat(key.hashCode()).isEqualTo(probe.hashCode());
        assertThat(equal(key, publication)).as("not a key").isFalse();
        probe.set(new Object());
        assertThat(equal(key, probe)).as("another publication").isFalse();
        probe.set(publication);
        key.clear();
        assertThat(equal(key, probe)).as("a collected publication equals only its own key").isFalse();
        assertThat(equal(key, key)).isTrue();
        Reference.reachabilityFence(publication);
    }

    /// `a.equals(b)`, called as the map calls it.
    private static boolean equal(final Object a, final Object b) {
        return a.equals(b);
    }

    private WeakReference<Object> lockAndDrop() {
        Object publication = new Object();
        locksUnderTest.lockFor(publication);
        return new WeakReference<>(publication);
    }
}
