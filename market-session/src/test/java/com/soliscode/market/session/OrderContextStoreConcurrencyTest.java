/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0151 — exercises the documented `OrderContextStore` threading
/// contract: one map-mutator thread (the inbound poller's role) against
/// concurrent reader threads (outbound-poller routing, admin snapshots,
/// CoD-style enumeration). Pre-T-0155 this pattern corrupted the plain
/// `HashMap`s (missed reads, potential CME/resize loops); the test pins
/// the `ConcurrentHashMap` model: no exceptions, no torn enumerations,
/// and a consistent end state.
@Tag("unit")
class OrderContextStoreConcurrencyTest {

    private static final int ORDERS = 5_000;
    private static final int READER_THREADS = 3;
    private static final Duration BUDGET = Duration.ofSeconds(30);

    @Test
    void singleMutatorWithConcurrentReadersAndSnapshots() throws Exception {
        OrderContextStore store = new OrderContextStore();
        AtomicBoolean mutatorDone = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();

        // Mutator: put -> replace ClOrdID -> remove every other order,
        // mirroring the inbound poller's lifecycle traffic.
        Thread mutator = new Thread(() -> {
            try {
                start.await();
                for (long id = 1; id <= ORDERS; id++) {
                    store.put(newContext(id, "C-" + id));
                    if (id % 3 == 0) {
                        store.updateClOrdId(id, "R-" + id);
                    }
                    if (id % 2 == 0) {
                        store.remove(id);
                    }
                }
            } catch (final Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                mutatorDone.set(true);
            }
        }, "t0151-mutator");
        threads.add(mutator);

        // Readers: point lookups + ClOrdID index lookups, continuously.
        for (int r = 0; r < READER_THREADS; r++) {
            Thread reader = new Thread(() -> {
                try {
                    start.await();
                    long probes = 0;
                    while (!mutatorDone.get()) {
                        long id = 1 + (probes % ORDERS);
                        MutableOrderContext ctx = store.get(id);
                        if (ctx != null) {
                            // Touch volatile fields the outbound path reads.
                            assertThat(ctx.clOrdId()).isNotNull();
                            ctx.leavesQty();
                        }
                        store.lookupByClOrdId("C-" + id);
                        store.isClOrdIdUsed("R-" + id);
                        probes++;
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }, "t0151-reader");
            threads.add(reader);
        }

        // Snapshot/enumeration thread: the admin + CoD access pattern.
        Thread snapshotter = new Thread(() -> {
            try {
                start.await();
                while (!mutatorDone.get()) {
                    store.countNonTerminal(7, null);
                    store.countNonTerminal(7, null);
                    AtomicLong seen = new AtomicLong();
                    store.enumerateOpenOrders(7, null, ctx -> seen.incrementAndGet());
                    store.orderIdsByTimeInForce(1);
                    store.maxOrderIdCounter();
                }
            } catch (final Throwable t) {
                failure.compareAndSet(null, t);
            }
        }, "t0151-snapshotter");
        threads.add(snapshotter);

        threads.forEach(Thread::start);
        start.countDown();
        for (final Thread t : threads) {
            t.join(BUDGET.toMillis());
            assertThat(t.isAlive()).as("thread %s finished in budget", t.getName()).isFalse();
        }

        assertThat(failure.get())
                .as("no thread observed an exception (CME, NPE, corruption)")
                .isNull();
        // End state: odd-numbered orders remain.
        assertThat(store.size()).isEqualTo(ORDERS / 2);
        assertThat(store.get(1L)).isNotNull();
        assertThat(store.get(2L)).isNull();
        // Replaced odd multiples of 3 are reachable under the NEW ClOrdID.
        assertThat(store.lookupByClOrdId("R-9")).isEqualTo(9L);
    }

    /// Cross-thread visibility of post-publication context mutation: a
    /// writer applies fills (the outbound-path pattern); a reader must
    /// observe monotonically non-decreasing cumQty (volatile fields).
    @Test
    void contextFieldMutationIsVisibleAcrossThreads() throws Exception {
        OrderContextStore store = new OrderContextStore();
        MutableOrderContext ctx = newContext(42L, "VIS-1");
        store.put(ctx);

        final int fills = 200_000;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean writerDone = new AtomicBoolean(false);

        Thread writer = new Thread(() -> {
            for (int i = 0; i < fills; i++) {
                ctx.addFill(1, 10_000);
            }
            writerDone.set(true);
        }, "t0151-fill-writer");

        Thread reader = new Thread(() -> {
            try {
                long last = 0;
                MutableOrderContext seen = store.get(42L);
                assertThat(seen).isNotNull();
                while (!writerDone.get()) {
                    long now = seen.cumQty();
                    assertThat(now)
                            .as("cumQty reads monotonically non-decreasing")
                            .isGreaterThanOrEqualTo(last);
                    last = now;
                }
                assertThat(seen.cumQty()).isEqualTo(fills);
            } catch (final Throwable t) {
                failure.compareAndSet(null, t);
            }
        }, "t0151-fill-reader");

        writer.start();
        reader.start();
        writer.join(TimeUnit.SECONDS.toMillis(30));
        reader.join(TimeUnit.SECONDS.toMillis(30));
        assertThat(failure.get()).isNull();
    }

    private static MutableOrderContext newContext(final long orderId, final String clOrdId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, /*instrumentId*/ 1, /*sessionId*/ 7,
                /*side*/ 1, /*orderType*/ 2, /*timeInForce*/ 1,
                /*price*/ 100_0000L, /*quantity*/ 100L,
                /*displayQuantity*/ 0L, /*minQuantity*/ 0L,
                /*accountId*/ 1, /*firmId*/ 1, /*gtdExpireAt*/ 0L,
                /*receiptTimestampNs*/ 0L, /*expireDate*/ null,
                /*stopPx*/ 0L, /*pegType*/ (byte) 0, /*pegOffset*/ 0,
                /*pegLimitPrice*/ 0L, /*execInst*/ 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC", null);
    }
}
