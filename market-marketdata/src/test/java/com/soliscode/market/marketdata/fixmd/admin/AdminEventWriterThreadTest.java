/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.admin;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Drives [AdminEventWriterThread]'s drain loop on its own thread: every queued event reaches the
/// sink, a sink failure does not stop the loop, and each event goes back to its plugin's pool.
@Tag("integration")
final class AdminEventWriterThreadTest {

    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);

    @Test
    void publishesEveryEventReturnsItToItsPoolAndSurvivesASinkFailure() throws InterruptedException {
        final AdminEventQueue queue = new AdminEventQueue(8);
        final List<String> published = new CopyOnWriteArrayList<>();
        final AdminEventSink sink = event -> {
            published.add(event.formatId() + ":" + event.errorCount());
            if ("fmt.boom".equals(event.formatId())) {
                throw new IllegalStateException("sink down");
            }
        };
        final AdminEventWriterThread writer = new AdminEventWriterThread(queue, sink);
        final AdminEventPool poolA = new AdminEventPool(1);
        final AdminEventPool poolBoom = new AdminEventPool(1);
        writer.registerPool("fmt.a", poolA);
        writer.registerPool("fmt.boom", poolBoom);

        writer.start();
        writer.start(); // idempotent: one worker
        try {
            // Let the worker find the queue empty first.
            pause(5);
            queue.offer(populated(poolBoom.acquire(), "fmt.boom", 1));
            queue.offer(populated(poolA.acquire(), "fmt.a", 2));
            // An event of a plugin with no registered pool is published and not returned anywhere.
            queue.offer(populated(new AdminEvent(), "fmt.unpooled", 3));

            assertThat(await(() -> published.size() == 3)).as("all three published").isTrue();
            assertThat(published).containsExactly("fmt.boom:1", "fmt.a:2", "fmt.unpooled:3");
            assertThat(await(() -> queue.size() == 0)).isTrue();
            final @Nullable AdminEvent backA = poolA.acquire();
            final @Nullable AdminEvent backBoom = poolBoom.acquire();
            assertThat(backA).as("returned to its pool after publishing").isNotNull();
            assertThat(backBoom).as("returned even though the sink threw").isNotNull();
            assertThat(Objects.requireNonNull(backA).formatId()).as("reset on release").isEmpty();
        } finally {
            writer.stop();
        }
        writer.stop(); // idempotent
        pause(20);
        queue.offer(populated(new AdminEvent(), "fmt.late", 4));
        pause(100);
        assertThat(published).as("nothing is drained once stopped").hasSize(3);
    }

    private static AdminEvent populated(final @Nullable AdminEvent acquired, final String formatId,
                                        final long errorCount) {
        final AdminEvent event = Objects.requireNonNull(acquired, "the pool had no event");
        final byte[] message = "boom".getBytes(StandardCharsets.UTF_8);
        event.populate(formatId, 1, errorCount, "java.lang.RuntimeException", message, message.length,
                "onBookChanged", 42, 0L);
        return event;
    }

    private static boolean await(final BooleanSupplier condition) throws InterruptedException {
        final long deadline = System.nanoTime() + TIMEOUT_NANOS;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            pause(1);
        }
        return condition.getAsBoolean();
    }

    /// Waits `millis` milliseconds (parks; a spurious wake-up parks again).
    private static void pause(final long millis) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (long left = deadline - System.nanoTime(); left > 0L; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }
}
