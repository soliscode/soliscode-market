package com.soliscode.market.test;

import java.io.IOException;
import java.net.BindException;
import java.net.ServerSocket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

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
                throw new RuntimeException("Failed to probe port " + candidate, e);
            }
        }
        throw new IllegalStateException(
                "Could not allocate a free port from this fork's sub-range "
                        + "(fork=" + FORK_NUMBER + ", range="
                        + FORK_RANGE_START + "–" + (FORK_RANGE_END - 1) + ")");
    }

    private static int readForkNumber() {
        // surefire injects `-Dsurefire.forkNumber=${surefire.forkNumber}`
        // via the system-tests pom's <argLine>; surefire substitutes the
        // placeholder per-fork at JVM launch (1, 2, ... up to forkCount).
        // Fall back to `forkNumber` (no prefix) for older surefire
        // configs, then to 1 when running outside surefire (IDE,
        // single-JVM `mvn test`, etc.).
        for (final String key : new String[]{"surefire.forkNumber", "forkNumber"}) {
            String prop = System.getProperty(key);
            if (prop == null || prop.isBlank()) {
                continue;
            }
            // Guard against an unsubstituted literal placeholder
            // (`${surefire.forkNumber}`) — surefire does not always
            // expand these in `<systemPropertyVariables>`. Skip
            // anything that doesn't parse as a positive int.
            try {
                int n = Integer.parseInt(prop.trim());
                if (n >= 1) {
                    return n;
                }
            } catch (final NumberFormatException e) {
                // not an integer — skip, try next key, fall through to 1
            }
        }
        return 1;
    }
}
