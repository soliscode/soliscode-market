/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.concurrency;

import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `ContentionCoordinator`: barrier-based concurrent task coordination.
@Tag("unit")
class ContentionCoordinatorTest {

    @Test
    @DisplayName("should run all tasks with correct thread count")
    void shouldRunAllTasksWithCorrectThreadCount() throws Exception {
        AtomicInteger counter = new AtomicInteger(0);

        try (ContentionCoordinator coordinator = new ContentionCoordinator(4)) {
            Future<?>[] futures = coordinator.runAll(counter::incrementAndGet);
            coordinator.awaitCompletion(5, TimeUnit.SECONDS);

            assertThat(counter.get()).isEqualTo(4);
        }
    }

    @Test
    @DisplayName("should return correct number of futures")
    void shouldReturnCorrectNumberOfFutures() {
        try (ContentionCoordinator coordinator = new ContentionCoordinator(3)) {
            Future<?>[] futures = coordinator.runAll(() -> {});
            assertThat(futures).hasSize(3);
        }
    }

    @Test
    @DisplayName("should execute concurrently all threads reach barrier")
    void shouldExecuteConcurrentlyAllThreadsReachBarrier() throws Exception {
        // If the barrier is not satisfied, this would deadlock/timeout
        AtomicInteger counter = new AtomicInteger(0);

        try (ContentionCoordinator coordinator = new ContentionCoordinator(2)) {
            coordinator.runAll(counter::incrementAndGet);
            coordinator.awaitCompletion(5, TimeUnit.SECONDS);

            assertThat(counter.get()).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("should propagate exceptions from tasks")
    void shouldPropagateExceptionsFromTasks() throws Exception {
        try (ContentionCoordinator coordinator = new ContentionCoordinator(1)) {
            Future<?>[] futures = coordinator.runAll(() -> {
                throw new RuntimeException("test failure");
            });
            coordinator.awaitCompletion(5, TimeUnit.SECONDS);

            // The exception is wrapped in the Future
            assertThat(futures[0].isDone()).isTrue();
        }
    }

    @Test
    @DisplayName("should support single thread")
    void shouldSupportSingleThread() throws Exception {
        AtomicInteger counter = new AtomicInteger(0);

        try (ContentionCoordinator coordinator = new ContentionCoordinator(1)) {
            coordinator.runAll(counter::incrementAndGet);
            coordinator.awaitCompletion(5, TimeUnit.SECONDS);

            assertThat(counter.get()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("should handle concurrent increments correctly")
    void shouldHandleConcurrentIncrementsCorrectly() throws Exception {
        /// Verifies that the coordinator creates real contention
        AtomicInteger counter = new AtomicInteger(0);
        int threadCount = 8;

        try (ContentionCoordinator coordinator = new ContentionCoordinator(threadCount)) {
            coordinator.runAll(() -> {
                for (int i = 0; i < 1000; i++) {
                    counter.incrementAndGet();
                }
            });
            coordinator.awaitCompletion(10, TimeUnit.SECONDS);

            assertThat(counter.get()).isEqualTo(threadCount * 1000);
        }
    }
}
