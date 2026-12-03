/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntPredicate;

import org.jspecify.annotations.Nullable;

/// JVM-wide port reservation helper used by every `SharedPorts` holder
/// across the test topology base classes.
///
/// **Per-fork port range (T-0063)**: surefire runs tests in parallel JVM
/// forks (`reuseForks=true`). Each fork's `SharedPortAllocator`
/// is independent, but the OS-wide ephemeral port pool is shared. When two
/// forks each call `new ServerSocket(0)` in close succession, the kernel
/// can hand the same port to both: each fork's allocator records the port
/// in its own `ALLOCATED` set without conflict, then closes the socket;
/// later the FIX acceptors in both forks attempt to `bind()` and one
/// fails with `BindException: Address already in use`. This manifested
/// as intermittent `DropCopyFIXAcceptor startup failed` errors in 1 of
/// every 5 batched runs.
///
/// The fix partitions a block of ports into per-fork sub-ranges
/// (driven by surefire's `surefire.forkNumber` system property). Within
/// its sub-range the allocator iterates sequentially, opening
/// `ServerSocket` bound to each candidate port; the OS rejects any port
/// already bound by another process or in `TIME_WAIT` and the allocator
/// advances. Two parallel forks operate in disjoint sub-ranges and
/// therefore can never pick the same port.
///
/// **Outside the ephemeral range (T-0384)**: the sub-ranges lie below every
/// operating system's ephemeral port range (Linux 32768–60999, macOS and the
/// IANA range 49152–65535). A port handed out here is bound later, by the
/// venue under test, and until then nothing holds it. While the sub-ranges
/// were at 50000 and up, inside macOS's ephemeral range, a listener that
/// asked the kernel for any free port (port 0) in that gap could be given
/// the reserved port: macOS hands ephemeral ports out in sequence, from one
/// counter for the whole machine. A topology C primary does exactly that
/// between its own reserved binds (its market-data FIX engine and its event
/// log relay bind port 0), and so took its own admin HTTP port:
/// `PortInUseException` at boot. The kernel never picks a port below its
/// ephemeral range, so a port-0 bind, in this JVM or any other process, can
/// no longer land on a reserved port.
///
/// **Within-fork hygiene**: the existing `ALLOCATED` set still prevents
/// the same port from being handed out twice within one JVM (two
/// `SharedPorts` static-init blocks calling `allocate()` in succession).
public final class SharedPortAllocator {

    /// Per-fork sub-range size: 1000 ports per fork.
    static final int RANGE_SIZE = 1000;

    /// The first port of fork 1's sub-range: above the well-known ports.
    static final int RANGE_BASE = 10_000;

    /// One past the last port a sub-range may hold. The ports from 21000 to
    /// 29999 are `OrderEntrySessionKeysIT`'s (market-app), which picks its
    /// own and may run in another build at the same time, and the ephemeral
    /// ports start at 32768 (Linux), so the block ends below both.
    static final int RANGE_LIMIT = 20_000;

    /// The highest fork number whose sub-range fits below [#RANGE_LIMIT].
    static final int MAX_FORK_NUMBER = (RANGE_LIMIT - RANGE_BASE) / RANGE_SIZE;

    private static final int FORK_NUMBER = readForkNumber();
    private static final int FORK_RANGE_START = rangeStart(FORK_NUMBER);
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
        return allocate(NEXT_PORT, FORK_RANGE_END, ALLOCATED, SharedPortAllocator::isFree);
    }

    /// The next port of a sub-range that was not handed out before and is free now. A port that
    /// is not free is passed over for good.
    ///
    /// @param next      the next candidate port, advanced past each port tried
    /// @param end       one past the sub-range's last port
    /// @param allocated the ports handed out or passed over so far
    /// @param free      whether a port is free now
    /// @return the port
    /// @throws IllegalStateException if the sub-range has no port left
    static int allocate(final AtomicInteger next, final int end, final Set<Integer> allocated,
                        final IntPredicate free) {
        while (true) {
            int candidate = next.getAndIncrement();
            if (candidate >= end) {
                throw new IllegalStateException(
                        "Per-fork port sub-range exhausted (fork=" + FORK_NUMBER
                                + ", range=" + FORK_RANGE_START + "–" + (FORK_RANGE_END - 1) + ")");
            }
            if (allocated.add(candidate) && free.test(candidate)) {
                return candidate;
            }
        }
    }

    /// The first port of a fork's sub-range.
    ///
    /// @param forkNumber the fork's number, from 1
    /// @return the first port of its sub-range
    /// @throws IllegalStateException if the sub-range would pass [#RANGE_LIMIT]
    static int rangeStart(final int forkNumber) {
        if (forkNumber > MAX_FORK_NUMBER) {
            throw new IllegalStateException(
                    "Fork " + forkNumber + " has no port sub-range: " + MAX_FORK_NUMBER
                            + " forks of " + RANGE_SIZE + " ports fit between " + RANGE_BASE
                            + " and " + RANGE_LIMIT);
        }
        return RANGE_BASE + (forkNumber - 1) * RANGE_SIZE;
    }

    /// Whether no listener holds a port now, on every address or on the loopback address alone.
    /// The two are probed apart: a bind to every address succeeds over a listener bound to the
    /// loopback address only, and a test client that connects to `localhost` would then reach
    /// that listener, not the venue under test.
    ///
    /// @param port the port
    /// @return true if a listener can bind it on every address and on the loopback address
    static boolean isFree(final int port) {
        return canBind(port, null) && canBind(port, InetAddress.getLoopbackAddress());
    }

    private static boolean canBind(final int port, final @Nullable InetAddress address) {
        try (ServerSocket probe = new ServerSocket(port, 1, address)) {
            return probe.isBound();
        } catch (final BindException e) {
            return false;
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to probe port " + port, e);
        }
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
