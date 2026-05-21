package com.soliscode.market.session;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class QuiescenceMonitorTest {

    @Test
    void isQuiescent_returnsFalse_initially() {
        QuiescenceMonitor monitor = new QuiescenceMonitor(
                60, 0, QuiescenceMonitor.TimeoutAction.ALERT,
                () -> 0L, () -> 0L, () -> {});
        assertThat(monitor.isQuiescent()).isFalse();
    }

    @Test
    void recordCommandSubmitted_doesNotThrow() {
        QuiescenceMonitor monitor = new QuiescenceMonitor(
                60, 0, QuiescenceMonitor.TimeoutAction.ALERT,
                () -> 0L, () -> 0L, () -> {});
        monitor.recordCommandSubmitted();
        monitor.recordCommandSubmitted();
        // No assertion needed — just verifies no exception
    }

    @Test
    void stop_causesRunToTerminate() throws InterruptedException {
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
    void run_achievesQuiescence_whenAllConditionsMet() throws InterruptedException {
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
    void run_forcesCallback_whenMaxWaitExceededInForceMode() throws InterruptedException {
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
    void run_continuesAfterMaxWait_inAlertMode() throws InterruptedException {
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
