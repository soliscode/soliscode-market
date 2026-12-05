/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.agrona.ErrorHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.exceptions.AeronException;
import io.aeron.exceptions.ConductorServiceTimeoutException;
import io.aeron.exceptions.DriverTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0225 — an Aeron client that terminates stops the process in an orderly way: the cause is
/// logged, the normal shutdown is started with a known exit code, and the client's conductor is
/// held until the shutdown closes the client, so nothing reads memory the client has unmapped.
@Tag("unit")
class AeronClientTerminationGuardTest {

    private static final long DRIVER_TIMEOUT_MS = 60_000L;
    private static final long SHUTDOWN_TIMEOUT_MS = 300L;

    private final List<Integer> exits = new CopyOnWriteArrayList<>();
    private final List<Integer> halts = new CopyOnWriteArrayList<>();
    private final AeronClientTerminationGuard guard = new AeronClientTerminationGuard(
            DRIVER_TIMEOUT_MS, SHUTDOWN_TIMEOUT_MS, exits::add, halts::add);

    @Test
    @DisplayName("fatal errors are the driver and conductor timeouts and aeron fatal category")
    void fatalErrorsAreTheDriverAndConductorTimeoutsAndAeronFatalCategory() {
        assertThat(AeronClientTerminationGuard.isFatal(new DriverTimeoutException("driver gone"))).isTrue();
        assertThat(AeronClientTerminationGuard.isFatal(new ConductorServiceTimeoutException("late"))).isTrue();
        assertThat(AeronClientTerminationGuard.isFatal(
                new AeronException("fatal", AeronException.Category.FATAL))).isTrue();
        assertThat(AeronClientTerminationGuard.isFatal(new AeronException("an error"))).isFalse();
        assertThat(AeronClientTerminationGuard.isFatal(new IllegalStateException("not Aeron"))).isFalse();
    }

    @Test
    @DisplayName("an ordinary error goes to the delegate only")
    void anOrdinaryErrorGoesToTheDelegateOnly() {
        List<Throwable> seen = new ArrayList<>();
        ErrorHandler handler = guard.wrap("oe-engine", seen::add);

        handler.onError(new AeronException("an error"));

        assertThat(seen).hasSize(1);
        assertThat(guard.isTerminating()).isFalse();
        assertThat(exits).isEmpty();
    }

    @Test
    @DisplayName("a fatal error starts the shutdown once and holds the calling thread until interrupted")
    void aFatalErrorStartsTheShutdownOnceAndHoldsTheCallingThreadUntilInterrupted() throws Exception {
        List<Throwable> seen = new CopyOnWriteArrayList<>();
        ErrorHandler handler = guard.wrap("oe-engine", seen::add);
        CountDownLatch returned = new CountDownLatch(1);
        Thread conductor = new Thread(() -> {
            handler.onError(new DriverTimeoutException("keepalive: age=402184ms > timeout=10000ms"));
            returned.countDown();
        }, "fake-conductor");
        conductor.start();

        awaitUntil(Duration.ofSeconds(5), () -> exits.size() == 1);
        assertThat(exits).containsExactly(AeronClientTerminationGuard.EXIT_CODE);
        assertThat(seen).as("the delegate recorded the error first").hasSize(1);
        assertThat(guard.isTerminating()).isTrue();
        assertThat(returned.getCount()).as("the conductor is held: it must not go on to unmap").isEqualTo(1);

        // A second client dying does not start a second shutdown.
        guard.onPollFailure("oe-library", new DriverTimeoutException("again"));
        assertThat(exits).hasSize(1);

        // The shutdown closes the client, which interrupts its conductor: the guard lets go.
        conductor.interrupt();
        assertThat(returned.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @DisplayName("if the shutdown does not finish the watchdog halts and releases the held thread")
    void ifTheShutdownDoesNotFinishTheWatchdogHaltsAndReleasesTheHeldThread() throws Exception {
        ErrorHandler handler = guard.wrap("md-relay", error -> { });
        CountDownLatch returned = new CountDownLatch(1);
        Thread conductor = new Thread(() -> {
            handler.onError(new ConductorServiceTimeoutException("not serviced"));
            returned.countDown();
        }, "fake-conductor");
        conductor.start();

        awaitUntil(Duration.ofSeconds(5), () -> halts.size() == 1);
        assertThat(halts).containsExactly(AeronClientTerminationGuard.EXIT_CODE);
        assertThat(returned.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @DisplayName("a fenced producer stops the process once, in an orderly way, with a status of its own, and the "
            + "watchdog halts with the same status if the shutdown does not finish")
    void aFencedProducerStopsTheProcessWithItsOwnStatus() {
        guard.stopFenced("matching-cluster-session-active, shard 0: another process has a newer epoch");
        guard.stopFenced("shard 1 too");

        awaitUntil(Duration.ofSeconds(5), () -> exits.size() == 1 && halts.size() == 1);
        assertThat(exits).as("one orderly exit, however many shards say so")
                .containsExactly(AeronClientTerminationGuard.FENCED_EXIT_CODE);
        assertThat(halts).containsExactly(AeronClientTerminationGuard.FENCED_EXIT_CODE);
        assertThat(AeronClientTerminationGuard.FENCED_EXIT_CODE).isEqualTo(71)
                .isNotEqualTo(AeronClientTerminationGuard.EXIT_CODE);
    }

    @Test
    @DisplayName("T-0522: a stop to read back is as orderly as a fenced one, with status 72, and the first stop wins")
    void aStopToReadBackHasItsOwnStatus() {
        guard.stopToReadBack("shard 0: the shard's log was restored under this process");
        guard.stopFenced("shard 1: a newer epoch");

        awaitUntil(Duration.ofSeconds(5), () -> exits.size() == 1 && halts.size() == 1);
        assertThat(exits).containsExactly(AeronClientTerminationGuard.READ_BACK_EXIT_CODE);
        assertThat(halts).containsExactly(AeronClientTerminationGuard.READ_BACK_EXIT_CODE);
        assertThat(AeronClientTerminationGuard.READ_BACK_EXIT_CODE).isEqualTo(72);
    }

    @Test
    @DisplayName("a fenced stop closes the FIX engine and its library in the ordinary way: no Aeron client has "
            + "died, and the sessions are logged out")
    void aFencedStopClosesTheEngineNormally() {
        guard.stopFenced("fenced");
        List<String> closed = new ArrayList<>();

        guard.closeUnlessTerminating("artioOeEngine", () -> closed.add("engine"));

        assertThat(closed).containsExactly("engine");
    }

    @Test
    @DisplayName("a fence during a normal shutdown starts nothing: the process is stopping already")
    void aFenceDuringANormalShutdownStartsNothing() throws Exception {
        guard.shuttingDown();

        guard.stopFenced("fenced while it stops");

        TimeUnit.MILLISECONDS.sleep(2 * SHUTDOWN_TIMEOUT_MS);
        assertThat(exits).isEmpty();
        assertThat(halts).isEmpty();
    }

    @Test
    @DisplayName("during a normal shutdown a dying client is left alone")
    void duringANormalShutdownADyingClientIsLeftAlone() {
        guard.shuttingDown();
        List<Throwable> seen = new ArrayList<>();

        guard.wrap("oe-engine", seen::add).onError(new DriverTimeoutException("driver closed first"));

        assertThat(seen).hasSize(1);
        assertThat(guard.isTerminating()).isFalse();
        assertThat(exits).isEmpty();
        assertThat(guard.onPollFailure("oe-library", new DriverTimeoutException("x")))
                .as("the poller should still stop").isTrue();
    }

    @Test
    @DisplayName("a poll failure stops the process only when fatal")
    void aPollFailureStopsTheProcessOnlyWhenFatal() {
        assertThat(guard.onPollFailure("oe-library", new IllegalStateException("a bug"))).isFalse();
        assertThat(exits).isEmpty();

        assertThat(guard.onPollFailure("oe-library", new DriverTimeoutException("driver gone"))).isTrue();
        awaitUntil(Duration.ofSeconds(5), () -> exits.size() == 1);
    }

    @Test
    @DisplayName("engine and library are closed normally but left alone once a client has terminated")
    void engineAndLibraryAreClosedNormallyButLeftAloneOnceAClientHasTerminated() {
        List<String> closed = new ArrayList<>();
        guard.closeUnlessTerminating("artioOeEngine", () -> closed.add("engine"));
        assertThat(closed).containsExactly("engine");

        // A failing close is logged, not propagated: the rest of the shutdown must go on.
        guard.closeUnlessTerminating("artioOeLibrary", () -> {
            throw new IllegalStateException("close failed");
        });

        guard.onPollFailure("oe-library", new DriverTimeoutException("driver gone"));
        guard.closeUnlessTerminating("artioOeEngine", () -> closed.add("engine again"));
        assertThat(closed).as("a graceful close cannot work without the Aeron client").containsExactly("engine");
    }

    @Test
    void timeoutsMustBePositive() {
        assertThatThrownBy(() -> new AeronClientTerminationGuard(0L, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AeronClientTerminationGuard(1L, 0L)).isInstanceOf(IllegalArgumentException.class);
    }

    /// With a real media driver and a real Aeron client: when the driver dies, the guard is
    /// called on the client's conductor thread and holds it, so the client stays open (its
    /// buffers mapped) while a thread that uses it carries on; closing the client releases it.
    @Test
    @DisplayName("real client whose driver dies is held open until it is closed deliberately")
    void realClientWhoseDriverDiesIsHeldOpenUntilItIsClosedDeliberately(@TempDir final Path tmp) throws Exception {
        Path aeronDir = Files.createDirectory(tmp.resolve("aeron"));
        MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(aeronDir.toString())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true));
        AeronClientTerminationGuard realTimeoutGuard = new AeronClientTerminationGuard(
                1_000L, 30_000L, exits::add, halts::add);
        AtomicReference<Thread> conductorThread = new AtomicReference<>();
        Aeron.Context context = new Aeron.Context().aeronDirectoryName(aeronDir.toString());
        realTimeoutGuard.protect(context, "test-client", 0L);
        ErrorHandler guarding = context.errorHandler();
        context.errorHandler(error -> {
            conductorThread.set(Thread.currentThread());
            guarding.onError(error);
        });
        assertThat(context.driverTimeoutMs()).isEqualTo(1_000L);

        Aeron aeron = Aeron.connect(context);
        try {
            ExclusivePublication publication = aeron.addExclusivePublication("aeron:ipc", 4711);
            driver.close();

            awaitUntil(Duration.ofSeconds(15), () -> exits.size() == 1);
            assertThat(exits).containsExactly(AeronClientTerminationGuard.EXIT_CODE);
            assertThat(conductorThread.get().getName()).as("called on the client's conductor thread")
                    .startsWith("aeron-client");
            // Held: the client has not closed, so what it mapped is still mapped. A thread
            // that uses the client reads its memory without faulting.
            assertThat(aeron.isClosed()).isFalse();
            assertThat(publication.position()).isLessThanOrEqualTo(0L);
        } finally {
            // The orderly shutdown closes the client; that interrupts the held conductor.
            aeron.close();
            driver.close();
        }
        assertThat(aeron.isClosed()).isTrue();
        assertThat(halts).isEmpty();
    }

    private static void awaitUntil(final Duration timeout, final BooleanSupplier condition) {
        final long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + timeout);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }
}
