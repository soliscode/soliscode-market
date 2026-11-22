/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.ServerSocket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

/// JVM-wide port reservation helper used by every `SharedPorts` holder
/// across the test topology base classes.
///
/// **Per-fork port range (T-0063)**: surefire runs tests in parallel JVM
/// forks (`forkCount=2 reuseForks=true`). Each fork's `SharedPortAllocator`
/// is independent, but the OS-wide ephemeral port pool is shared. When two
/// forks each call `new ServerSocket(0)` in close succession, the kernel
/// can hand the same port to both: each fork's allocator records the port
/// in its own `ALLOCATED` set without conflict, then closes the socket;
/// later the FIX acceptors in both forks attempt to `bind()` and one
/// fails with `BindException: Address already in use`. This manifested
/// as intermittent `DropCopyFIXAcceptor startup failed` errors in 1 of
/// every 5 batched runs.
///
/// The fix partitions the ephemeral port space into per-fork sub-ranges
/// (driven by surefire's `surefire.forkNumber` system property). Within
/// its sub-range the allocator iterates sequentially, opening
/// `ServerSocket` bound to each candidate port; the OS rejects any port
/// already bound by another process or in `TIME_WAIT` and the allocator
/// advances. Two parallel forks operate in disjoint sub-ranges and
/// therefore can never pick the same port.
///
/// **Within-fork hygiene**: the existing `ALLOCATED` set still prevents
/// the same port from being handed out twice within one JVM (two
/// `SharedPorts` static-init blocks calling `allocate()` in succession).
public final class SharedPortAllocator {

    /// Per-fork sub-range size — 1000 ports per fork. Surefire forkCount
    /// values up to 16 fit comfortably within macOS's default ephemeral
    /// port range (49152–65535 → 16 384 ports).
    private static final int RANGE_SIZE = 1000;

    /// Per-fork sub-range base — start at 50000 (above well-known and
    /// most registered service ports; below the macOS ephemeral-pool
    /// upper bound).
    private static final int RANGE_BASE = 50_000;

    private static final int FORK_NUMBER = readForkNumber();
    private static final int FORK_RANGE_START = RANGE_BASE + (FORK_NUMBER - 1) * RANGE_SIZE;
    private static final int FORK_RANGE_END = FORK_RANGE_START + RANGE_SIZE;
    private static final AtomicInteger NEXT_PORT = new AtomicInteger(FORK_RANGE_START);

    private static final Set<Integer> ALLOCATED = ConcurrentHashMap.newKeySet();

    private SharedPortAllocator() {
    }

    /// Returns a port from this fork's exclusive sub-range that is
    /// currently free at the OS level and has not been previously
    /// returned by this allocator in the current JVM.
    ///
    /// @return a unique free port number
    public static int allocate() {
        for (int attempt = 0; attempt < RANGE_SIZE; attempt++) {
            int candidate = NEXT_PORT.getAndIncrement();
            if (candidate >= FORK_RANGE_END) {
                throw new IllegalStateException(
                        "Per-fork port sub-range exhausted (fork=" + FORK_NUMBER
                                + ", range=" + FORK_RANGE_START + "–" + (FORK_RANGE_END - 1) + ")");
            }
            if (!ALLOCATED.add(candidate)) {
                continue;
            }
            // Probe the OS to confirm the port is currently free.
            // Non-test processes (or `TIME_WAIT` sockets from earlier
            // tests) may have grabbed something in our range; advance
            // past those.
            try (ServerSocket probe = new ServerSocket(candidate)) {
                probe.setReuseAddress(true);
                return candidate;
            } catch (final BindException e) {
                // In use; advance.
            } catch (final IOException e) {
                throw new UncheckedIOException("Failed to probe port " + candidate, e);
            }
        }
        throw new IllegalStateException(
                "Could not allocate a free port from this fork's sub-range "
                        + "(fork=" + FORK_NUMBER + ", range="
                        + FORK_RANGE_START + "–" + (FORK_RANGE_END - 1) + ")");
    }

    private static int readForkNumber() {
        return forkNumber(System::getProperty);
    }

    /// This fork's number, from the system properties: surefire injects
    /// `-Dsurefire.forkNumber=${surefire.forkNumber}` via the system-tests pom's <argLine>, and
    /// substitutes the placeholder per fork at JVM launch (1, 2, ... up to forkCount). `forkNumber`
    /// (no prefix) is read next for older surefire configs, and 1 is the number outside surefire
    /// (IDE, single-JVM `mvn test`, etc.). A value that is not a positive integer (such as an
    /// unsubstituted `${surefire.forkNumber}`, which surefire does not always expand in
    /// `<systemPropertyVariables>`) is skipped.
    ///
    /// @param properties the system properties
    /// @return the fork number, at least 1
    static int forkNumber(final Function<String, @Nullable String> properties) {
        for (final String key : new String[]{"surefire.forkNumber", "forkNumber"}) {
            int n = positiveInt(properties.apply(key));
            if (n >= 1) {
                return n;
            }
        }
        return 1;
    }

    private static int positiveInt(final @Nullable String value) {
        if (value == null || value.isBlank()) {
            return -1;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (final NumberFormatException e) {
            return -1;
        }
    }
}
