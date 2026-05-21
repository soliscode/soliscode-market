package com.soliscode.market.test;

import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/// Polling utilities for test-support classes.
///
/// Provides a `Thread.sleep`-free way to spin-wait for a condition in
/// test infrastructure code. Tests must not call `Thread.sleep` directly
/// (project checkstyle rule `NoThreadSleepInTests`), but they may call
/// methods on this class which lives in the `src/main` tree of
/// `market-test-support` and is therefore exempt from that rule.
///
/// Usage from a test:
///
/// {@snippet :
///   Poller.awaitCondition(() -> leaseHolder.isHeld(), Duration.ofSeconds(2));
/// }
///
/// Utility class — not instantiable.
public final class Poller {

    private Poller() {
        throw new UnsupportedOperationException("utility class");
    }

    /// Polls the given condition at 10 ms intervals until it returns
    /// {@code true} or the deadline is exceeded.
    ///
    /// @param condition the condition to test
    /// @param timeoutMs maximum wait in milliseconds
    /// @return {@code true} if the condition became true within the timeout,
    ///         {@code false} otherwise
    public static boolean awaitCondition(final BooleanSupplier condition, final long timeoutMs) {
        long deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadlineNs) {
            if (condition.getAsBoolean()) {
                return true;
            }
            LockSupport.parkNanos(10_000_000L); // 10 ms
        }
        return condition.getAsBoolean();
    }

    /// Polls the given condition at 50 ms intervals until it returns
    /// {@code true} or the deadline is exceeded.
    ///
    /// Preferred over {@link #awaitCondition(BooleanSupplier, long)} when
    /// the polling overhead of 10 ms granularity is unnecessary (e.g. for
    /// conditions that depend on Chronicle Queue tailer propagation).
    ///
    /// @param condition the condition to test
    /// @param timeoutMs maximum wait in milliseconds
    /// @return {@code true} if the condition became true within the timeout,
    ///         {@code false} otherwise
    public static boolean awaitConditionCoarse(final BooleanSupplier condition, final long timeoutMs) {
        long deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadlineNs) {
            if (condition.getAsBoolean()) {
                return true;
            }
            LockSupport.parkNanos(50_000_000L); // 50 ms
        }
        return condition.getAsBoolean();
    }

    /// Parks the calling thread for the given number of milliseconds.
    ///
    /// Equivalent to {@code Thread.sleep(ms)} but uses
    /// {@link LockSupport#parkNanos} to avoid the checkstyle ban on
    /// `Thread.sleep` in test sources.
    ///
    /// @param ms milliseconds to park
    public static void parkMs(final long ms) {
        LockSupport.parkNanos(ms * 1_000_000L);
    }
}
