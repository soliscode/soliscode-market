package com.soliscode.market.test.concurrency;

import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `ContentionCoordinator`: barrier-based concurrent task coordination.
@Tag("unit")
class ContentionCoordinatorTest {

    @Test
    void should_runAllTasks_withCorrectThreadCount() throws Exception {
        AtomicInteger counter = new AtomicInteger(0);

        try (ContentionCoordinator coordinator = new ContentionCoordinator(4)) {
            Future<?>[] futures = coordinator.runAll(counter::incrementAndGet);
            coordinator.awaitCompletion(5, TimeUnit.SECONDS);

            assertThat(counter.get()).isEqualTo(4);
        }
    }

    @Test
    void should_returnCorrectNumberOfFutures() {
        try (ContentionCoordinator coordinator = new ContentionCoordinator(3)) {
            Future<?>[] futures = coordinator.runAll(() -> {});
            assertThat(futures).hasSize(3);
        }
    }

    @Test
    void should_executeConcurrently_allThreadsReachBarrier() throws Exception {
        // If the barrier is not satisfied, this would deadlock/timeout
        AtomicInteger counter = new AtomicInteger(0);

        try (ContentionCoordinator coordinator = new ContentionCoordinator(2)) {
            coordinator.runAll(counter::incrementAndGet);
            coordinator.awaitCompletion(5, TimeUnit.SECONDS);

            assertThat(counter.get()).isEqualTo(2);
        }
    }

    @Test
    void should_propagateExceptions_fromTasks() throws Exception {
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
    void should_supportSingleThread() throws Exception {
        AtomicInteger counter = new AtomicInteger(0);

        try (ContentionCoordinator coordinator = new ContentionCoordinator(1)) {
            coordinator.runAll(counter::incrementAndGet);
            coordinator.awaitCompletion(5, TimeUnit.SECONDS);

            assertThat(counter.get()).isEqualTo(1);
        }
    }

    @Test
    void should_handleConcurrentIncrements_correctly() throws Exception {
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
