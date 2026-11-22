/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.concurrency;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/// Concurrency test utility for coordinating multiple threads to hit
/// a shared resource simultaneously.
///
/// Uses a `CyclicBarrier` to synchronize thread starts, ensuring
/// that all threads begin their work at (approximately) the same instant.
/// This maximizes the chance of exposing race conditions in concurrent
/// data structures.
///
/// Usage:
/// ```
/// ContentionCoordinator coordinator = new ContentionCoordinator(4);
/// List<Future<?>> futures = coordinator.runAll(() -> {
///     // concurrent work here
/// });
/// coordinator.awaitCompletion(5, TimeUnit.SECONDS);
/// ```
public final class ContentionCoordinator implements AutoCloseable {

    private final int threadCount;
    private final CyclicBarrier barrier;
    private final ExecutorService executor;

    /// Creates a coordinator for the given number of concurrent threads.
    ///
    /// @param threadCountArg number of concurrent threads to coordinate
    public ContentionCoordinator(final int threadCountArg) {
        this.threadCount = threadCountArg;
        this.barrier = new CyclicBarrier(threadCountArg);
        this.executor = Executors.newFixedThreadPool(threadCountArg);
    }

    /// Submits the given task to all threads. Each thread waits at the barrier
    /// before executing the task, ensuring simultaneous start.
    ///
    /// @param task the work to perform concurrently
    /// @return array of futures for each submitted task
    @SuppressWarnings("unchecked")
    public Future<?>[] runAll(final Runnable task) {
        Future<?>[] futures = new Future[threadCount];
        for (int i = 0; i < threadCount; i++) {
            futures[i] = executor.submit(() -> {
                try {
                    barrier.await();
                    task.run();
                } catch (final Exception e) {
                    throw new IllegalStateException("Contention task failed", e);
                }
            });
        }
        return futures;
    }

    /// Waits for all submitted tasks to complete.
    ///
    /// @param timeout maximum wait time
    /// @param unit time unit
    /// @throws InterruptedException if interrupted while waiting
    public void awaitCompletion(final long timeout, final TimeUnit unit) throws InterruptedException {
        executor.shutdown();
        if (!executor.awaitTermination(timeout, unit)) {
            throw new AssertionError("Contention tasks did not complete within " + timeout + " " + unit);
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
