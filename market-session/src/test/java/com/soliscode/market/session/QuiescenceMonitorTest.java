/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class QuiescenceMonitorTest {

    @Test
    @DisplayName("is quiescent returns false initially")
    void isQuiescentReturnsFalseInitially() {
        QuiescenceMonitor monitor = new QuiescenceMonitor(
                60, 0, QuiescenceMonitor.TimeoutAction.ALERT,
                () -> 0L, () -> 0L, () -> {});
        assertThat(monitor.isQuiescent()).isFalse();
    }

    @Test
    @DisplayName("record command submitted does not throw")
    void recordCommandSubmittedDoesNotThrow() {
        QuiescenceMonitor monitor = new QuiescenceMonitor(
                60, 0, QuiescenceMonitor.TimeoutAction.ALERT,
                () -> 0L, () -> 0L, () -> {});
        monitor.recordCommandSubmitted();
        monitor.recordCommandSubmitted();
        // No assertion needed — just verifies no exception
    }

    @Test
    @DisplayName("stop causes run to terminate")
    void stopCausesRunToTerminate() throws InterruptedException {
        QuiescenceMonitor monitor = new QuiescenceMonitor(
                60, 0, QuiescenceMonitor.TimeoutAction.ALERT,
                () -> 1L, () -> 1L, () -> {}); // never quiescent

        Thread t = new Thread(monitor);
        t.setDaemon(true);
        t.start();

        monitor.stop();
        t.join(2_000);

        assertThat(t.isAlive()).isFalse();
    }

    @Test
    @DisplayName("run achieves quiescence when all conditions met")
    void runAchievesQuiescenceWhenAllConditionsMet() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        QuiescenceMonitor monitor = new QuiescenceMonitor(
                0, 0, QuiescenceMonitor.TimeoutAction.ALERT,
                () -> 0L, () -> 0L,
                latch::countDown);

        Thread t = new Thread(monitor);
        t.setDaemon(true);
        t.start();

        boolean achieved = latch.await(5, TimeUnit.SECONDS);
        monitor.stop();
        t.join(2_000);

        assertThat(achieved).isTrue();
        assertThat(monitor.isQuiescent()).isTrue();
    }

    @Test
    @DisplayName("an outbound queue, an active RFQ or a new command each restart the quiet period")
    void eachActivityRestartsTheQuietPeriod() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicInteger checks = new AtomicInteger();
        AtomicInteger checksAtQuiescence = new AtomicInteger();
        QuiescenceMonitor[] holder = new QuiescenceMonitor[1];
        // Check 1: the outbound queue is busy; check 2: an RFQ is active and a command arrives; check 3:
        // the command is seen. Quiet from check 4, for a second: quiescent at check 6.
        holder[0] = new QuiescenceMonitor(
                1, 0, QuiescenceMonitor.TimeoutAction.ALERT,
                () -> {
                    int check = checks.incrementAndGet();
                    if (check == 2) {
                        holder[0].recordCommandSubmitted();
                        return 1L;
                    }
                    return 0L;
                },
                () -> checks.get() == 1 ? 1L : 0L,
                () -> {
                    checksAtQuiescence.set(checks.get());
                    latch.countDown();
                });

        Thread t = new Thread(holder[0]);
        t.setDaemon(true);
        t.start();

        boolean achieved = latch.await(10, TimeUnit.SECONDS);
        holder[0].stop();
        t.join(2_000);

        assertThat(achieved).isTrue();
        assertThat(checksAtQuiescence.get()).as("not before a full quiet second after check 3")
                .isGreaterThanOrEqualTo(6);
    }

    @Test
    @DisplayName("run forces callback when max wait exceeded in force mode")
    void runForcesCallbackWhenMaxWaitExceededInForceMode() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        // Never quiescent (active RFQ count always 1); FORCE fires after 1 second
        QuiescenceMonitor monitor = new QuiescenceMonitor(
                60, 1, QuiescenceMonitor.TimeoutAction.FORCE,
                () -> 1L, () -> 0L,
                latch::countDown);

        Thread t = new Thread(monitor);
        t.setDaemon(true);
        t.start();

        boolean forceFired = latch.await(5, TimeUnit.SECONDS);
        t.join(2_000);

        assertThat(forceFired).isTrue();
    }

    @Test
    @DisplayName("run continues after max wait in alert mode")
    void runContinuesAfterMaxWaitInAlertMode() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        // ALERT mode: timeout logs a warning but continues; quiescence still fires
        QuiescenceMonitor monitor = new QuiescenceMonitor(
                0, 1, QuiescenceMonitor.TimeoutAction.ALERT,
                () -> 0L, () -> 0L,
                latch::countDown);

        Thread t = new Thread(monitor);
        t.setDaemon(true);
        t.start();

        boolean quiescent = latch.await(6, TimeUnit.SECONDS);
        monitor.stop();
        t.join(2_000);

        assertThat(quiescent).isTrue();
    }
}
