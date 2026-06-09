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
    private volatile double otrMaxRatio;
    private volatile RateLimitChecker.OtrAction otrAction;
    private volatile double warningThresholdPct;
    private final AtomicLong generation = new AtomicLong();

    /// Creates a settings holder seeded with the boot-time caps and OTR /
    /// warning thresholds.
    ///
    /// OTR "enablement" is not carried here: the per-session OTR monitor is
    /// created (or not) at boot, and the checker only consults `otrMaxRatio`
    /// when a monitor exists. So a disabled-OTR deployment simply never
    /// reaches these fields. Likewise `warningThresholdPct` of `0` means no
    /// warning (utilisation can never fall below 0%).
    ///
    /// @param sessionCapacityArg per-session bucket capacity at boot
    /// @param sessionRefillPerSecondArg per-session refill rate at boot
    /// @param firmCapacityArg per-firm bucket capacity at boot
    /// @param firmRefillPerSecondArg per-firm refill rate at boot
    /// @param otrMaxRatioArg OTR breach threshold at boot
    /// @param otrActionArg OTR breach action at boot
    /// @param warningThresholdPctArg bucket-utilisation warning point at boot
    ///        (0 = disabled)
    public RateLimitSettings(final double sessionCapacityArg,
                             final double sessionRefillPerSecondArg,
                             final double firmCapacityArg,
                             final double firmRefillPerSecondArg,
                             final double otrMaxRatioArg,
                             final RateLimitChecker.OtrAction otrActionArg,
                             final double warningThresholdPctArg) {
        this.sessionCapacity = sessionCapacityArg;
        this.sessionRefillPerSecond = sessionRefillPerSecondArg;
        this.firmCapacity = firmCapacityArg;
        this.firmRefillPerSecond = firmRefillPerSecondArg;
        this.otrMaxRatio = otrMaxRatioArg;
        this.otrAction = otrActionArg;
        this.warningThresholdPct = warningThresholdPctArg;
    }

    /// Returns the current per-session token-bucket capacity.
    ///
    /// @return the current per-session bucket capacity
    public double sessionCapacity() {
        return sessionCapacity;
    }

    /// Returns the current per-session token-bucket refill rate.
    ///
    /// @return the current per-session refill rate (tokens/second)
    public double sessionRefillPerSecond() {
        return sessionRefillPerSecond;
    }

    /// Returns the current per-firm token-bucket capacity.
    ///
    /// @return the current per-firm bucket capacity
    public double firmCapacity() {
        return firmCapacity;
    }

    /// Returns the current per-firm token-bucket refill rate.
    ///
    /// @return the current per-firm refill rate (tokens/second)
    public double firmRefillPerSecond() {
        return firmRefillPerSecond;
    }

    /// Returns the current order-to-trade-ratio breach threshold.
    ///
    /// @return the current OTR breach threshold
    public double otrMaxRatio() {
        return otrMaxRatio;
    }

    /// Returns the current order-to-trade-ratio breach action.
    ///
    /// @return the current OTR breach action
    public RateLimitChecker.OtrAction otrAction() {
        return otrAction;
    }

    /// Returns the current warning-threshold percentage of capacity.
    ///
    /// @return the current warning-threshold percentage (0 = disabled)
    public double warningThresholdPct() {
        return warningThresholdPct;
    }

    /// Returns the current settings generation counter.
    ///
    /// @return the current generation; bumped on every reconfiguration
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

    /// Sets the OTR breach threshold and bumps the generation.
    ///
    /// @param value the new threshold
    public void setOtrMaxRatio(final double value) {
        this.otrMaxRatio = value;
        generation.incrementAndGet();
    }

    /// Sets the OTR breach action and bumps the generation.
    ///
    /// @param value the new action
    public void setOtrAction(final RateLimitChecker.OtrAction value) {
        this.otrAction = value;
        generation.incrementAndGet();
    }

    /// Sets the warning-threshold percentage and bumps the generation.
    ///
    /// @param value the new threshold (0 disables the warning)
    public void setWarningThresholdPct(final double value) {
        this.warningThresholdPct = value;
        generation.incrementAndGet();
    }

    /// Bumps the generation without changing any value, forcing every bucket
    /// to refill to its current capacity and the OTR monitor to clear its
    /// window on next access. Used by `TestResetService.resetAll()` to hand
    /// each test a pristine rate-limit slate.
    public void bumpGeneration() {
        generation.incrementAndGet();
    }
}
