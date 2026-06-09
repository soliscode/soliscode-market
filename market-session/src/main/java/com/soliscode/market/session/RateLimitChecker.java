package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

/// Orchestrates all rate-limit logic at `PreTradeValidator` step 11 (Feature 027).
///
/// Flow: `weightFor(msgType)` → session `tryConsume(weight)` → firm
/// `tryConsume(weight)` (with session refund on rejection) → warning threshold check →
/// OTR check. Returns `null` on pass or a rejection reason string on failure.
///
/// Thread safety: session thread (T1) only — no shared mutable state beyond the injected
/// `FirmTokenBucketRegistry` (which is thread-safe).
public final class RateLimitChecker {

    private final MessageWeightTable weightTable;
    private final FirmTokenBucketRegistry firmBucketRegistry;
    private final boolean firmBucketEnabled;
    private final RateLimitSettings settings;

    /// Creates a rate limit checker. The warning threshold and OTR
    /// threshold/action are read live from the shared [RateLimitSettings]
    /// holder (T-0161), so a runtime reconfiguration takes effect on the
    /// next check without rebuilding the checker.
    ///
    /// @param weightTableArg message weight lookup table
    /// @param firmBucketRegistryArg per-firm bucket registry
    /// @param firmBucketEnabledArg true if firm-level rate limiting
    ///        is active
    /// @param settingsArg shared live rate-limit settings (warning + OTR)
    public RateLimitChecker(
            final MessageWeightTable weightTableArg,
            final FirmTokenBucketRegistry firmBucketRegistryArg,
            final boolean firmBucketEnabledArg,
            final RateLimitSettings settingsArg) {
        this.weightTable = weightTableArg;
        this.firmBucketRegistry = firmBucketRegistryArg;
        this.firmBucketEnabled = firmBucketEnabledArg;
        this.settings = settingsArg;
    }

    /// Fixed-config convenience constructor: wraps the given warning / OTR
    /// values into a private [RateLimitSettings] that never changes. Used by
    /// the many unit tests that exercise the check logic with static
    /// thresholds (the caps in the holder are unused — the checker reads
    /// only the warning + OTR fields).
    ///
    /// @param weightTableArg message weight lookup table
    /// @param firmBucketRegistryArg per-firm bucket registry
    /// @param firmBucketEnabledArg true if firm-level rate limiting is active
    /// @param warningThresholdPctArg utilization % below which a warning
    ///        fires; `null` or `0` = disabled
    /// @param otrMaxRatioArg max order-to-trade ratio before action;
    ///        `null` = effectively never breaches
    /// @param otrActionArg action on OTR breach; `null` = MONITOR
    public RateLimitChecker(
            final MessageWeightTable weightTableArg,
            final FirmTokenBucketRegistry firmBucketRegistryArg,
            final boolean firmBucketEnabledArg,
            final @Nullable Double warningThresholdPctArg,
            final @Nullable Double otrMaxRatioArg,
            final @Nullable OtrAction otrActionArg) {
        this(weightTableArg, firmBucketRegistryArg, firmBucketEnabledArg,
                new RateLimitSettings(0.0, 0.0, 0.0, 0.0,
                        otrMaxRatioArg != null ? otrMaxRatioArg : Double.MAX_VALUE,
                        otrActionArg != null ? otrActionArg : OtrAction.MONITOR,
                        warningThresholdPctArg != null ? warningThresholdPctArg : 0.0));
    }

    /// Performs all rate-limit checks for an inbound order message.
    ///
    /// @param msgType FIX MsgType string (e.g. "D", "F", "G")
    /// @param sessionCtx per-session rate-limit state; `null` = rate limiting disabled
    /// @param firmId integer firmId; 0 = no firm
    ///
    /// @return `null` if all checks pass; a rejection reason string (for FIX tag 58) if
    ///         rejected
    public @Nullable String check(final String msgType, final @Nullable SessionRateLimitContext sessionCtx,
                                  final int firmId) {
        if (sessionCtx == null) {
            // rate limiting disabled for this session
            return null;
        }

        double weight = weightTable.weightFor(msgType);

        // --- Session token bucket check ---
        WeightedTokenBucket sessionBucket = sessionCtx.tokenBucket();
        if (sessionBucket != null && !sessionBucket.tryConsume(weight)) {
            return "Rate limit exceeded: session message rate";
        }

        // --- Firm token bucket check (refund session on failure) ---
        if (firmBucketEnabled && firmId > 0) {
            FirmTokenBucket firmBucket = firmBucketRegistry.bucketFor(firmId);
            if (firmBucket != null && !firmBucket.tryConsume(weight)) {
                if (sessionBucket != null) {
                    sessionBucket.refund(weight);
                }
                return "Rate limit exceeded: firm message rate";
            }
        }

        // --- Warning threshold notification ---
        double warningThresholdPct = settings.warningThresholdPct();
        if (warningThresholdPct > 0.0 && sessionBucket != null) {
            // Warning firing is handled externally (SessionHandler reads shouldFireWarning())
            sessionBucket.shouldFireWarning(warningThresholdPct);
        }

        // --- OTR check ---
        // OTR enablement is gated by the presence of a per-session monitor
        // (created at boot); the threshold/action are read live so they are
        // runtime-adjustable (T-0161).
        OrderToTradeMonitor otrMonitor = sessionCtx.otrMonitor();
        if (otrMonitor != null) {
            double ratio = otrMonitor.currentRatio();
            if (ratio > settings.otrMaxRatio() && settings.otrAction() == OtrAction.REJECT) {
                return "Rate limit exceeded: order-to-trade ratio " + ratio;
            }
            // MONITOR mode (or under threshold): no rejection
        }

        return null;
    }

    /// Action to take when the OTR threshold is breached.
    public enum OtrAction {
        /// Log and emit metric; do not reject the order.
        MONITOR,
        /// Reject the order with a rate limit reason.
        REJECT
    }
}
