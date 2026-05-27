package com.soliscode.market.api;

import java.util.concurrent.locks.LockSupport;

/// Idle action for the hot-path polling loops (matching engine, outbound
/// event poller, book-change consumer). These loops busy-spin
/// ([Thread#onSpinWait]) by default — the correct choice for production
/// where each loop owns a dedicated core and microsecond wake latency
/// matters.
///
/// In multi-context test JVMs the opposite is true: dozens of idle
/// busy-spin loops (one set per cached Spring/Artio context) saturate the
/// finite test cores, starving the context actually under test and causing
/// timeout flakiness under `forkCount` parallelism. Setting
/// `-Dmarket.poll.idle.park=true` switches the idle action to a short
/// [LockSupport#parkNanos], which releases the core to other threads while
/// adding only a few tens of microseconds of wake latency — negligible for
/// system tests but unacceptable for the production hot path, hence the
/// default-off flag.
public final class PollIdle {

    private static final boolean PARK =
            Boolean.getBoolean("market.poll.idle.park");
    private static final long PARK_NANOS =
            Long.getLong("market.poll.idle.park.nanos", 50_000L);

    private PollIdle() {
    }

    /// Called by a polling loop when a drain returned no work. Busy-spins
    /// in production; parks briefly when `market.poll.idle.park=true`.
    public static void idle() {
        if (PARK) {
            LockSupport.parkNanos(PARK_NANOS);
        } else {
            Thread.onSpinWait();
        }
    }
}
