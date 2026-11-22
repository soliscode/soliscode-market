/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `MatchingThreadPool`: one thread per shard, stopped together, a thread that does not stop in
/// time interrupted, and a shutdown that is itself interrupted.
@Tag("unit")
class MatchingThreadPoolTest {

    @Test
    @DisplayName("shutdown stops every shard and each drains what is left before its thread ends")
    void shutdownStopsEveryShardAndEachDrainsWhatIsLeftBeforeItsThreadEnds() {
        Inbound first = new Inbound(0L);
        Inbound second = new Inbound(0L);
        MatchingThreadPool pool = new MatchingThreadPool(2, new MatchingShard[] {shard(first), shard(second)});
        pool.start();
        await(() -> first.drains.get() > 0 && second.drains.get() > 0);

        pool.shutdown(5_000L);

        for (final Inbound inbound : new Inbound[] {first, second}) {
            assertThat(inbound.lastLimit).as("the final drain takes everything").isEqualTo(Integer.MAX_VALUE);
            Thread thread = inbound.thread;
            assertThat(thread).isNotNull();
            assertThat(thread.isAlive()).isFalse();
            assertThat(thread.getName()).startsWith("matching-");
        }
    }

    @Test
    @DisplayName("a shard stopped before its thread starts only drains once")
    void aShardStoppedBeforeItsThreadStartsOnlyDrainsOnce() {
        Inbound inbound = new Inbound(0L);
        MatchingThreadPool pool = new MatchingThreadPool(1, new MatchingShard[] {shard(inbound)});

        pool.shutdown(1_000L); // nothing started: nothing to wait for
        pool.start();
        await(() -> inbound.drains.get() == 1 && !alive(inbound));

        assertThat(inbound.lastLimit).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    @DisplayName("a pool without a shard in a slot stops the others")
    void aPoolWithoutAShardInASlotStopsTheOthers() {
        Inbound inbound = new Inbound(0L);
        MatchingThreadPool pool = new MatchingThreadPool(2, new MatchingShard[] {null, shard(inbound)});

        pool.shutdown(1_000L);

        pool.start();
        await(() -> inbound.drains.get() == 1 && !alive(inbound));
    }

    @Test
    @DisplayName("a thread that does not stop in time is interrupted")
    void aThreadThatDoesNotStopInTimeIsInterrupted() {
        Inbound slow = new Inbound(60_000L);
        MatchingThreadPool pool = new MatchingThreadPool(1, new MatchingShard[] {shard(slow)});
        pool.start();
        await(() -> slow.drains.get() > 0);

        pool.shutdown(20L);

        await(() -> slow.interrupted);
        await(() -> !alive(slow));
    }

    @Test
    @DisplayName("a shutdown interrupted while it waits keeps the interrupt")
    void aShutdownInterruptedWhileItWaitsKeepsTheInterrupt() {
        Inbound slow = new Inbound(60_000L);
        MatchingThreadPool pool = new MatchingThreadPool(1, new MatchingShard[] {shard(slow)});
        pool.start();
        await(() -> slow.drains.get() > 0);
        try {
            Thread.currentThread().interrupt();
            pool.shutdown(60_000L);

            assertThat(Thread.interrupted()).as("the caller's interrupt is kept").isTrue();
            assertThat(alive(slow)).as("not waited for").isTrue();
        } finally {
            Thread.interrupted();
            pool.shutdown(20L); // this time it is interrupted out of its drain
            await(() -> !alive(slow));
        }
    }

    @Test
    @DisplayName("a pool needs one shard per thread")
    void aPoolNeedsOneShardPerThread() {
        assertThatThrownBy(() -> new MatchingThreadPool(0, new MatchingShard[0]))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive");
        assertThatThrownBy(() -> new MatchingThreadPool(2, new MatchingShard[1]))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must equal poolSize");
    }

    private static MatchingShard shard(final Inbound inbound) {
        return new MatchingShard(0, MatchingInstruments.of(), inbound, null);
    }

    private static boolean alive(final Inbound inbound) {
        Thread thread = inbound.thread;
        return thread != null && thread.isAlive();
    }

    private static void await(final BooleanSupplier condition) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met in 10 s").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    /// An inbound transport with nothing to drain; each drain may take `drainMillis` (waiting, so
    /// an interrupt ends it).
    private static final class Inbound implements Transport<MatchingCommand, MatchingEvent> {
        final AtomicInteger drains = new AtomicInteger();
        volatile int lastLimit;
        volatile boolean interrupted;
        volatile @Nullable Thread thread;
        private final long drainMillis;
        private final CountDownLatch never = new CountDownLatch(1);

        Inbound(final long drainMillisArg) {
            this.drainMillis = drainMillisArg;
        }

        @Override
        public int drain(final Consumer<MatchingEvent> handler, final int limit) {
            thread = Thread.currentThread();
            lastLimit = limit;
            drains.incrementAndGet();
            if (drainMillis > 0 && limit != Integer.MAX_VALUE) {
                try {
                    boolean released = never.await(drainMillis, TimeUnit.MILLISECONDS);
                    assertThat(released).isFalse();
                } catch (final InterruptedException e) {
                    interrupted = true;
                }
            }
            return 0;
        }

        @Override
        public boolean send(final MatchingCommand command) {
            return true;
        }

        @Override
        public @Nullable MatchingEvent poll() {
            return null;
        }

        @Override
        public void close() {
        }
    }
}
