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
///
/// ## Progressive backoff ([Idler])
///
/// A short fixed park is still expensive when ~10 cached-but-inactive Spring
/// contexts accumulate per fork under `reuseForks=true`: each context's
/// matching / book-change / outbound loops keep waking every
/// `market.poll.idle.park.nanos` (50µs) forever, even though no work will
/// ever arrive on an inactive context. That steady wake storm is the
/// CPU-contention tail behind the `Timed out` / `AssertionError` flakiness.
///
/// [Idler] fixes this without context-cache eviction (which churned and
/// *added* failures — T-0129): a main poll loop holds one [Idler] and calls
/// [Idler#idle(int)] every iteration with the work count. A non-zero count
/// resets the idle streak; a sustained zero-work streak — the signature of an
/// inactive cached context — escalates the park geometrically from
/// `park.nanos` up to `market.poll.idle.park.max.nanos`. The context actually
/// under test sees steady work, keeps resetting, and stays at the tight 50µs
/// park (responsive); idle contexts settle to multi-millisecond parks and stop
/// burning cores. The first event after a long lull costs at most one capped
/// park of wake latency — negligible against the system-test await windows.
///
/// Backoff is gated on `park.max.nanos > park.nanos`; it defaults off
/// (`max.nanos = 0`), so production — which also runs with `park=false` — is
/// completely unaffected.
public final class PollIdle {

    private static final boolean PARK =
            Boolean.getBoolean("market.poll.idle.park");
    private static final long PARK_NANOS =
            Long.getLong("market.poll.idle.park.nanos", 50_000L);
    /// Upper bound the per-loop park escalates to after a sustained idle
    /// streak. `0` (default) disables escalation — the fixed [#PARK_NANOS]
    /// behaviour is preserved. Test-only.
    private static final long PARK_MAX_NANOS =
            Long.getLong("market.poll.idle.park.max.nanos", 0L);
    /// Consecutive zero-work idle cycles a loop must accumulate before the
    /// park starts to escalate. Keeps a momentarily-idle but active loop
    /// responsive (≈ `threshold * park.nanos` of grace before backoff begins).
    private static final long BACKOFF_THRESHOLD =
            Long.getLong("market.poll.idle.backoff.threshold", 256L);

    private PollIdle() {
    }

    /// Fixed idle action for tight micro-spin loops — seq-lock read retries
    /// and the relay accept spin — that must stay responsive and never
    /// escalate. Busy-spins in production; parks [#PARK_NANOS] when
    /// `market.poll.idle.park=true`.
    public static void idle() {
        if (PARK) {
            LockSupport.parkNanos(PARK_NANOS);
        } else {
            Thread.onSpinWait();
        }
    }

    /// Creates a stateful idler for a single main poll loop. Construct one per
    /// loop (typically at the top of the thread's `run()`), then call
    /// [Idler#idle(int)] once per iteration with the work count.
    ///
    /// @return a fresh per-loop idler
    public static Idler newIdler() {
        return new Idler();
    }

    /// Per-loop idle strategy with progressive backoff. Not thread-safe — each
    /// poll loop owns its own instance. See the class Javadoc for the rationale.
    public static final class Idler {

        private long idleCount;

        private Idler() {
        }

        /// Called once per poll-loop iteration with the number of work items
        /// processed this iteration.
        ///
        /// `work > 0` resets the idle streak and returns immediately (the loop
        /// proceeds straight to its next drain). `work == 0` performs the idle
        /// action: busy-spin in production; otherwise a [LockSupport#parkNanos]
        /// that escalates from [#PARK_NANOS] toward [#PARK_MAX_NANOS] the longer
        /// the loop stays idle.
        ///
        /// @param work the number of work items processed this iteration
        public void idle(final int work) {
            if (work > 0) {
                idleCount = 0L;
                return;
            }
            if (!PARK) {
                Thread.onSpinWait();
                return;
            }
            idleCount++;
            LockSupport.parkNanos(
                    parkNanos(idleCount, PARK_NANOS, PARK_MAX_NANOS, BACKOFF_THRESHOLD));
        }
    }

    /// Per-loop idle strategy for non-hot-path loops that always park a fixed
    /// base duration in production (rather than busy-spin). In production
    /// (`market.poll.idle.park.max.nanos` unset / `0`) every idle parks exactly
    /// `baseNanos`, identical to the loop's prior fixed park. When test backoff
    /// is enabled the park escalates from `baseNanos` toward `park.max.nanos`
    /// over a sustained idle streak, so an inactive cached context's poller
    /// stops waking on its tight base cadence. Not thread-safe — one per loop.
    public static final class BackoffIdler {

        private final long baseNanos;
        private long idleCount;

        private BackoffIdler(final long baseNanosArg) {
            this.baseNanos = baseNanosArg;
        }

        /// Called once per poll-loop iteration with the work count. `work > 0`
        /// resets the idle streak; `work == 0` parks `baseNanos` (escalating
        /// toward `park.max.nanos` after a sustained streak when test backoff
        /// is enabled). A non-positive `baseNanos` busy-spins, preserving a
        /// loop whose production idle was a busy-spin.
        ///
        /// @param work the number of work items processed this iteration
        public void idle(final int work) {
            if (work > 0) {
                idleCount = 0L;
                return;
            }
            if (baseNanos <= 0L) {
                Thread.onSpinWait();
                return;
            }
            idleCount++;
            LockSupport.parkNanos(
                    parkNanos(idleCount, baseNanos, PARK_MAX_NANOS, BACKOFF_THRESHOLD));
        }
    }

    /// Pure park-duration computation for a given idle streak. Returns
    /// `parkNanos` until the streak exceeds `threshold`, then ramps linearly,
    /// capped at `maxNanos`. Escalation is gated on `maxNanos > parkNanos`
    /// (otherwise the fixed `parkNanos` is returned). Package-private and
    /// static so the ramp can be unit-tested without timing or system
    /// properties.
    static long parkNanos(final long idleCount, final long parkNanos,
                          final long maxNanos, final long threshold) {
        if (maxNanos <= parkNanos || idleCount <= threshold) {
            return parkNanos;
        }
        // Linear ramp, capped — overflow-safe (multiplier bounded by
        // maxNanos / parkNanos before scaling).
        long maxMult = maxNanos / parkNanos + 1L;
        long mult = Math.min(idleCount - threshold + 1L, maxMult);
        return Math.min(maxNanos, parkNanos * mult);
    }
}
