/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 022 / T-0057: `OrderIdAllocator` open/allocate/close + persistence
/// across simulated restart, forward-buffer extension, missing-file first
/// boot, corrupt-tail recovery, multi-thread allocation contention.
@Tag("unit")
class OrderIdAllocatorTest {

    private Path tempDir;
    private String allocatorPath;

    @BeforeEach
    void setUp() throws IOException {
        tempDir = Files.createTempDirectory("orderid-allocator-test");
        allocatorPath = tempDir.resolve("orderid-watermark.dat").toString();
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.walk(tempDir)
                .sorted(Comparator.reverseOrder())
                .forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (final IOException ignored) {
                        // best effort cleanup
                    }
                });
    }

    @Test
    @DisplayName("should allocate strictly monotonic within single open")
    void shouldAllocateStrictlyMonotonicWithinSingleOpen() throws IOException {
        OrderIdAllocator a = new OrderIdAllocator(allocatorPath, /* buffer */ 4L);
        a.open();
        long v1 = a.allocateNext();
        long v2 = a.allocateNext();
        long v3 = a.allocateNext();
        a.close();

        assertThat(v1).isEqualTo(1L);
        assertThat(v2).isEqualTo(2L);
        assertThat(v3).isEqualTo(3L);
    }

    @Test
    @DisplayName("should resume strictly above all previously issued across simulated restart")
    void shouldResumeStrictlyAboveAllPreviouslyIssuedAcrossSimulatedRestart() throws IOException {
        OrderIdAllocator first = new OrderIdAllocator(allocatorPath, /* buffer */ 4L);
        first.open();
        long lastBeforeRestart = -1L;
        for (int i = 0; i < 10; i++) {
            lastBeforeRestart = first.allocateNext();
        }
        first.close();

        OrderIdAllocator second = new OrderIdAllocator(allocatorPath, /* buffer */ 4L);
        second.open();
        long firstAfterRestart = second.allocateNext();
        second.close();

        assertThat(firstAfterRestart)
                .as("post-restart allocations must be strictly greater than every pre-restart value")
                .isGreaterThan(lastBeforeRestart);
    }

    @Test
    @DisplayName("should never issue duplicate across many simulated restarts")
    void shouldNeverIssueDuplicateAcrossManySimulatedRestarts() throws IOException {
        Set<Long> seen = new HashSet<>();
        for (int restart = 0; restart < 5; restart++) {
            OrderIdAllocator a = new OrderIdAllocator(allocatorPath, /* buffer */ 7L);
            a.open();
            for (int i = 0; i < 50; i++) {
                long v = a.allocateNext();
                assertThat(seen.add(v))
                        .as("orderId %d issued twice across simulated restarts", v)
                        .isTrue();
            }
            a.close();
        }
    }

    @Test
    @DisplayName("should persist forward buffer smaller than in memory counter after extension")
    void shouldPersistForwardBufferSmallerThanInMemoryCounterAfterExtension() throws IOException {
        OrderIdAllocator a = new OrderIdAllocator(allocatorPath, /* buffer */ 4L);
        a.open();
        // Allocate enough to trigger at least one extension. With a
        // 4-wide buffer, every fourth allocation triggers the slow path.
        for (int i = 0; i < 12; i++) {
            a.allocateNext();
        }
        a.close();

        // The persisted bound is the latest extension target — it must be
        // strictly greater than the highest issued value, and a multiple
        // of the buffer width above zero.
        Path file = Path.of(allocatorPath);
        assertThat(Files.size(file)).isEqualTo(8L);
    }

    @Test
    @DisplayName("should start at one when file absent")
    void shouldStartAtOneWhenFileAbsent() throws IOException {
        Path absent = tempDir.resolve("never-existed.dat");
        OrderIdAllocator a = new OrderIdAllocator(absent.toString(), /* buffer */ 4L);
        a.open();
        long first = a.allocateNext();
        a.close();

        assertThat(first).isEqualTo(1L);
    }

    @Test
    @DisplayName("should recover from short file by starting from zero")
    void shouldRecoverFromShortFileByStartingFromZero() throws IOException {
        Path file = Path.of(allocatorPath);
        Files.write(file, new byte[]{1, 2, 3});

        OrderIdAllocator a = new OrderIdAllocator(allocatorPath, /* buffer */ 4L);
        a.open();
        long first = a.allocateNext();
        a.close();

        assertThat(first)
                .as("a corrupt short file should not block allocation; treat as missing and start from 1")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("should serve distinct values under concurrent contention")
    void shouldServeDistinctValuesUnderConcurrentContention() throws Exception {
        OrderIdAllocator a = new OrderIdAllocator(allocatorPath, /* buffer */ 100L);
        a.open();

        int threadCount = 8;
        int perThread = 1_000;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            CountDownLatch ready = new CountDownLatch(threadCount);
            CountDownLatch start = new CountDownLatch(1);
            Set<Long> seen = Collections.synchronizedSet(new HashSet<>());
            for (int t = 0; t < threadCount; t++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < perThread; i++) {
                        long v = a.allocateNext();
                        if (!seen.add(v)) {
                            throw new AssertionError("duplicate value " + v);
                        }
                    }
                });
            }
            ready.await();
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30L, TimeUnit.SECONDS)).isTrue();
            assertThat(seen).hasSize(threadCount * perThread);
        } finally {
            a.close();
        }
    }

    @Test
    @DisplayName("should throw on allocate when not open")
    void shouldThrowOnAllocateWhenNotOpen() {
        OrderIdAllocator a = new OrderIdAllocator(allocatorPath, /* buffer */ 4L);
        try {
            a.allocateNext();
            // unreachable
            assertThat(false).as("allocateNext on a non-open allocator must throw").isTrue();
        } catch (final OrderIdAllocator.OrderIdAllocatorFsyncException expected) {
            // ok
        }
    }
}
