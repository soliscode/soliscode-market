/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.collections.Int2ObjectHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;

import static org.assertj.core.api.Assertions.assertThat;

final class MdFixSubscriptionRegistryTest {

    private MdFixSubscriptionRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new MdFixSubscriptionRegistry();
    }

    @Test
    void subscribeReturnsArrayWithOneEntry() {
        final SubscriberSnapshot s = newSnapshot("CLIENT-A", 0, null);
        registry.subscribe(42, s);

        final SubscriberSnapshot[] arr = registry.subscribersFor(42);
        assertThat(arr).hasSize(1);
        assertThat(arr[0]).isSameAs(s);
    }

    @Test
    void subscribersForUnknownInstrumentReturnsEmptyArray() {
        assertThat(registry.subscribersFor(999)).isEmpty();
    }

    @Test
    void subscribeForSameSessionReplacesInPlace() {
        final SubscriberSnapshot first = newSnapshot("CLIENT-A", 0, "v1");
        final SubscriberSnapshot second = newSnapshot("CLIENT-A", 0, "v2");
        registry.subscribe(42, first);
        registry.subscribe(42, second);

        final SubscriberSnapshot[] arr = registry.subscribersFor(42);
        assertThat(arr).hasSize(1);
        assertThat(arr[0].pluginLocalState()).isEqualTo("v2");
    }

    @Test
    void subscribeForDifferentSessionAppends() {
        registry.subscribe(42, newSnapshot("CLIENT-A", 0, null));
        registry.subscribe(42, newSnapshot("CLIENT-B", 1, null));

        final SubscriberSnapshot[] arr = registry.subscribersFor(42);
        assertThat(arr).hasSize(2);
        assertThat(arr[0].session().targetCompId()).isEqualTo("CLIENT-A");
        assertThat(arr[1].session().targetCompId()).isEqualTo("CLIENT-B");
    }

    @Test
    void unsubscribeRemovesEntryAndCollapsesEmptyBucket() {
        final Session sessionA = newSession("CLIENT-A");
        registry.subscribe(42, snapshotForSession(sessionA, 0, null));
        registry.unsubscribe(42, sessionA);

        assertThat(registry.subscribersFor(42)).isEmpty();
        assertThat(registry.snapshot().containsKey(42)).isFalse();
    }

    @Test
    void unsubscribeKeepsOtherSubscribersInBucket() {
        registry.subscribe(42, newSnapshot("CLIENT-A", 0, null));
        registry.subscribe(42, newSnapshot("CLIENT-B", 1, null));
        registry.unsubscribe(42, newSession("CLIENT-A"));

        final SubscriberSnapshot[] arr = registry.subscribersFor(42);
        assertThat(arr).hasSize(1);
        assertThat(arr[0].session().targetCompId()).isEqualTo("CLIENT-B");
    }

    @Test
    void unsubscribeFromAnInstrumentWithNoSubscribersChangesNothing() {
        registry.subscribe(42, newSnapshot("CLIENT-A", 0, null));
        final Int2ObjectHashMap<SubscriberSnapshot[]> before = registry.snapshot();

        registry.unsubscribe(7, newSession("CLIENT-A"));

        assertThat(registry.snapshot()).isSameAs(before);
        assertThat(registry.subscribersFor(42)).hasSize(1);
    }

    @Test
    void unsubscribeOfASessionNotSubscribedToTheInstrumentChangesNothing() {
        registry.subscribe(42, newSnapshot("CLIENT-A", 0, null));
        final Int2ObjectHashMap<SubscriberSnapshot[]> before = registry.snapshot();

        registry.unsubscribe(42, newSession("CLIENT-B"));

        assertThat(registry.snapshot()).isSameAs(before);
        assertThat(registry.subscribersFor(42)[0].session().targetCompId()).isEqualTo("CLIENT-A");
    }

    @Test
    void aSessionStillSubscribedElsewhereStaysInTheUniqueSessionView() {
        final Session sessionA = newSession("CLIENT-A");
        registry.subscribe(1, snapshotForSession(sessionA, 0, null));
        registry.subscribe(2, snapshotForSession(sessionA, 0, null));

        registry.unsubscribe(1, sessionA);

        assertThat(registry.subscribersFor(1)).isEmpty();
        assertThat(registry.uniqueSessionSubscribers())
                .extracting(s -> s.session().targetCompId())
                .containsExactly("CLIENT-A");

        registry.unsubscribe(2, sessionA);

        assertThat(registry.uniqueSessionSubscribers()).isEmpty();
    }

    @Test
    void removeSessionSweepsAllInstruments() {
        final Session sessionA = newSession("CLIENT-A");
        registry.subscribe(1, snapshotForSession(sessionA, 0, null));
        registry.subscribe(2, snapshotForSession(sessionA, 0, null));
        registry.subscribe(2, newSnapshot("CLIENT-B", 1, null));

        registry.removeSession(sessionA);

        assertThat(registry.subscribersFor(1)).isEmpty();
        assertThat(registry.subscribersFor(2)).hasSize(1);
        assertThat(registry.subscribersFor(2)[0].session().targetCompId()).isEqualTo("CLIENT-B");
    }

    @Test
    void replacePluginLocalStateUpdatesInPlace() {
        final Session sessionA = newSession("CLIENT-A");
        registry.subscribe(42, snapshotForSession(sessionA, 0, "original"));

        final boolean replaced = registry.replacePluginLocalState(42, sessionA, "updated");

        assertThat(replaced).isTrue();
        assertThat(registry.subscribersFor(42)[0].pluginLocalState()).isEqualTo("updated");
    }

    @Test
    void replacePluginLocalStateReturnsFalseWhenNotFound() {
        final boolean replaced = registry.replacePluginLocalState(42, newSession("X"), "v");
        assertThat(replaced).isFalse();
    }

    @Test
    void readerSeesConsistentSnapshotUnderConcurrentWrites() throws Exception {
        final int writers = 4;
        final int writesPerWriter = 250;
        final ExecutorService pool = Executors.newFixedThreadPool(writers + 1);
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicInteger inconsistencies = new AtomicInteger();

        for (int w = 0; w < writers; w++) {
            final int writerId = w;
            pool.submit(() -> {
                start.await();
                for (int i = 0; i < writesPerWriter; i++) {
                    final String comp = "WR-" + writerId + "-" + i;
                    registry.subscribe(7, newSnapshot(comp, 0, null));
                    if ((i & 0xF) == 0) {
                        registry.unsubscribe(7, newSession(comp));
                    }
                }
                return null;
            });
        }
        pool.submit(() -> {
            start.await();
            for (int i = 0; i < 10_000; i++) {
                final Int2ObjectHashMap<SubscriberSnapshot[]> snap = registry.snapshot();
                final SubscriberSnapshot[] arr = snap.get(7);
                if (arr != null) {
                    final Set<String> seen = ConcurrentHashMap.newKeySet();
                    for (final SubscriberSnapshot s : arr) {
                        if (!seen.add(s.session().targetCompId())) {
                            inconsistencies.incrementAndGet();
                        }
                    }
                }
            }
            return null;
        });
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        assertThat(inconsistencies.get()).isZero();
    }

    @Test
    void stateHolderTransitionDoesNotRebuildSnapshot() {
        final SubscriberSnapshot s = newSnapshot("CLIENT-A", 0, null);
        registry.subscribe(42, s);
        final Int2ObjectHashMap<SubscriberSnapshot[]> before = registry.snapshot();

        s.stateHolder().setState(SessionState.ACTIVE);

        assertThat(registry.snapshot()).isSameAs(before);
        assertThat(registry.subscribersFor(42)[0].stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    void epochIsMonotonic() {
        final long a = registry.nextEpoch();
        final long b = registry.nextEpoch();
        assertThat(b).isGreaterThan(a);
    }

    @AfterEach
    void tearDown() {
        registry = null;
    }

    private SubscriberSnapshot newSnapshot(
            final String targetCompId, final int pluginIndex, final Object pluginLocalState) {
        return snapshotForSession(newSession(targetCompId), pluginIndex, pluginLocalState);
    }

    private SubscriberSnapshot snapshotForSession(
            final Session session, final int pluginIndex, final Object pluginLocalState) {
        return new SubscriberSnapshot(
                session,
                pluginIndex,
                new SessionStateHolder(SessionState.PENDING_SNAPSHOT),
                pluginLocalState,
                new byte[] { 'M', 'D', '-', '1' },
                registry.nextEpoch());
    }

    private static Session newSession(final String targetCompId) {
        return new Session(targetCompId, "MARKET", 1, SessionType.MARKET_DATA, Set.of(),
                false, false, 0L, 0L);
    }
}
