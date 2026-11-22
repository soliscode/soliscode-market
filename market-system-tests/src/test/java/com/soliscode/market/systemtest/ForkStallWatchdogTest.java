/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.ServiceLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.platform.launcher.LauncherSessionListener;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0295 — the stall decision of [ForkStallWatchdog], its limit, its thread dump and its
/// registration.
class ForkStallWatchdogTest {

    private static final long MINUTE = TimeUnit.MINUTES.toNanos(1);

    @Test
    @DisplayName("progress within the limit is not a stall")
    void progressWithinTheLimitIsNotAStall() {
        assertThat(ForkStallWatchdog.stalled(9 * MINUTE, 0L, 10 * MINUTE)).isFalse();
    }

    @Test
    @DisplayName("no progress for the limit is a stall")
    void noProgressForTheLimitIsAStall() {
        assertThat(ForkStallWatchdog.stalled(10 * MINUTE, 0L, 10 * MINUTE)).isTrue();
        // 2026-10-27: 80 minutes without a test starting or finishing.
        assertThat(ForkStallWatchdog.stalled(80 * MINUTE, 0L, 10 * MINUTE)).isTrue();
    }

    @Test
    @DisplayName("the stall decision survives the monotonic clock wrapping")
    void theStallDecisionSurvivesTheMonotonicClockWrapping() {
        long last = Long.MAX_VALUE - MINUTE;
        assertThat(ForkStallWatchdog.stalled(last + 2 * MINUTE, last, 10 * MINUTE)).isFalse();
        assertThat(ForkStallWatchdog.stalled(last + 11 * MINUTE, last, 10 * MINUTE)).isTrue();
    }

    @Test
    @DisplayName("the limit is the property when it is a positive number")
    void theLimitIsThePropertyWhenItIsAPositiveNumber() {
        assertThat(ForkStallWatchdog.stallLimitSeconds("120")).isEqualTo(120L);
        assertThat(ForkStallWatchdog.stallLimitSeconds(" 30 ")).isEqualTo(30L);
    }

    @Test
    @DisplayName("the limit is the default otherwise")
    void theLimitIsTheDefaultOtherwise() {
        assertThat(ForkStallWatchdog.stallLimitSeconds(null)).isEqualTo(ForkStallWatchdog.DEFAULT_STALL_LIMIT_SECONDS);
        assertThat(ForkStallWatchdog.stallLimitSeconds("")).isEqualTo(ForkStallWatchdog.DEFAULT_STALL_LIMIT_SECONDS);
        assertThat(ForkStallWatchdog.stallLimitSeconds("0")).isEqualTo(ForkStallWatchdog.DEFAULT_STALL_LIMIT_SECONDS);
        assertThat(ForkStallWatchdog.stallLimitSeconds("ten")).isEqualTo(ForkStallWatchdog.DEFAULT_STALL_LIMIT_SECONDS);
    }

    @Test
    @DisplayName("the thread dump shows a full stack and the lock a thread waits on")
    void theThreadDumpShowsAFullStackAndTheLockAThreadWaitsOn() throws Exception {
        Object lock = new Object();
        CountDownLatch holding = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (lock) {
                holding.countDown();
                LockSupport.park();
            }
        }, "stall-test-holder");
        Thread waiter = new Thread(() -> {
            synchronized (lock) {
                lock.notifyAll();
            }
        }, "stall-test-waiter");
        holder.setDaemon(true);
        waiter.setDaemon(true);
        holder.start();
        holding.await();
        waiter.start();
        while (waiter.getState() != Thread.State.BLOCKED) {
            Thread.onSpinWait();
        }

        String dump = ForkStallWatchdog.threadDump();

        assertThat(dump).contains("\"stall-test-holder\"", "\"stall-test-waiter\" ", "BLOCKED on ",
                "owned by \"stall-test-holder\"", "- locked ");
        assertThat(dump).contains("ForkStallWatchdogTest.theThreadDumpShowsAFullStackAndTheLockAThreadWaitsOn");
        LockSupport.unpark(holder);
    }

    @Test
    void theWatchdogIsRegisteredWithTheJUnitPlatform() {
        assertThat(ServiceLoader.load(LauncherSessionListener.class).stream()
                .map(ServiceLoader.Provider::type))
                .as("META-INF/services/org.junit.platform.launcher.LauncherSessionListener")
                .contains(ForkStallWatchdog.class);
    }
}
