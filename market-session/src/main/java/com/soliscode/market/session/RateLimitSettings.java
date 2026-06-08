package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicLong;

/// Mutable, thread-safe holder for the runtime-adjustable rate-limit caps
/// (Feature 027 + Feature 039 runtime reconfig).
///
/// Before T-0159 the per-session [WeightedTokenBucket] and per-firm
/// [FirmTokenBucket] captured their `capacity` / `refillPerSecond` as
/// `final` fields at construction, so the only way to change a cap was to
/// reboot the venue with new YAML. This holder makes the session- and
/// firm-level caps a single shared, mutable source of truth that the
/// buckets read live on every `tryConsume`. A
/// [RateLimitConfigReloader] writes new values here when the operator
/// pushes a typed-config admin command through `SystemConfigService`; in
/// Topology B/C the same command is applied on every process via the
/// broadcast tailer, so each process's holder converges.
///
/// ### Generation / epoch
///
/// Every cap mutation bumps a monotonic [#generation]. A bucket records
/// the generation it last observed and, when it sees a newer one, refills
/// itself to the (new) capacity before applying the normal time-based
/// refill. This gives two properties the bucket alone cannot:
///
///  - **Immediate enforcement** for already-connected sessions: lowering a
///    cap takes effect on the very next message rather than only for
///    sessions that log on afterwards.
///  - **Deterministic post-reconfig state**: a bucket is always full at the
///    new capacity right after a reconfig, which is what
///    `TestResetService.resetAll()` relies on to give each system test a
///    pristine bucket without enumerating live sessions.
///
/// ### Thread safety
///
/// Caps are `volatile`; the generation is an [AtomicLong]. Writes come
/// from the admin command thread (REST thread in Topology A, broadcast
/// tailer thread in B/C); reads come from the session thread (T1) on the
/// rate-limit hot path. Reading a `volatile double` and an `AtomicLong`
/// is allocation-free and lock-free, so the hot path stays clean.
public final class RateLimitSettings {

    private volatile double sessionCapacity;
    private volatile double sessionRefillPerSecond;
    private volatile double firmCapacity;
    private volatile double firmRefillPerSecond;
    private final AtomicLong generation = new AtomicLong();

    /// Creates a settings holder seeded with the boot-time caps.
    ///
    /// @param sessionCapacityArg per-session bucket capacity at boot
    /// @param sessionRefillPerSecondArg per-session refill rate at boot
    /// @param firmCapacityArg per-firm bucket capacity at boot
    /// @param firmRefillPerSecondArg per-firm refill rate at boot
    public RateLimitSettings(final double sessionCapacityArg,
                             final double sessionRefillPerSecondArg,
                             final double firmCapacityArg,
                             final double firmRefillPerSecondArg) {
        this.sessionCapacity = sessionCapacityArg;
        this.sessionRefillPerSecond = sessionRefillPerSecondArg;
        this.firmCapacity = firmCapacityArg;
        this.firmRefillPerSecond = firmRefillPerSecondArg;
    }

    /// @return the current per-session bucket capacity
    public double sessionCapacity() {
        return sessionCapacity;
    }

    /// @return the current per-session refill rate (tokens/second)
    public double sessionRefillPerSecond() {
        return sessionRefillPerSecond;
    }

    /// @return the current per-firm bucket capacity
    public double firmCapacity() {
        return firmCapacity;
    }

    /// @return the current per-firm refill rate (tokens/second)
    public double firmRefillPerSecond() {
        return firmRefillPerSecond;
    }

    /// @return the current generation; bumped on every cap mutation
    public long generation() {
        return generation.get();
    }

    /// Sets the per-session capacity and bumps the generation.
    ///
    /// @param value the new capacity
    public void setSessionCapacity(final double value) {
        this.sessionCapacity = value;
        generation.incrementAndGet();
    }

    /// Sets the per-session refill rate and bumps the generation.
    ///
    /// @param value the new refill rate
    public void setSessionRefillPerSecond(final double value) {
        this.sessionRefillPerSecond = value;
        generation.incrementAndGet();
    }

    /// Sets the per-firm capacity and bumps the generation.
    ///
    /// @param value the new capacity
    public void setFirmCapacity(final double value) {
        this.firmCapacity = value;
        generation.incrementAndGet();
    }

    /// Sets the per-firm refill rate and bumps the generation.
    ///
    /// @param value the new refill rate
    public void setFirmRefillPerSecond(final double value) {
        this.firmRefillPerSecond = value;
        generation.incrementAndGet();
    }

    /// Bumps the generation without changing any cap, forcing every bucket
    /// to refill to its current capacity on next access. Used by
    /// `TestResetService.resetAll()` to hand each test a pristine bucket.
    public void bumpGeneration() {
        generation.incrementAndGet();
    }
}
