package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/// Rule N-2F: per-firm aggregate open exposure tracker.
///
/// Holds a running sum of notional across all sessions in the firm. Cross-session writes
/// require synchronization: `synchronized (record)` on the per-firm record.
///
/// Thread safety: cross-session access via per-record synchronization.
public final class FirmOpenOrderTracker {

    private final Map<Integer, FirmExposureRecord> byFirmId = new HashMap<>();
    private final Map<Integer, Long> firmExposureLimits;

    /// Creates a tracker with the given per-firm exposure limits.
    ///
    /// @param firmExposureLimitsArg map of firmId to maximum open exposure; empty = no limits configured
    public FirmOpenOrderTracker(final @Nullable Map<Integer, Long> firmExposureLimitsArg) {
        this.firmExposureLimits = firmExposureLimitsArg != null ? firmExposureLimitsArg : Map.of();
    }

    /// Attempts to add notional exposure for the firm. Returns `false` if the firm exposure
    /// limit would be breached.
    ///
    /// @param firmId the firm identifier
    /// @param notional the notional value to add
    /// @return `true` if within limits and added; `false` if breached
    public boolean tryAddOrder(final int firmId, final long notional) {
        if (firmId == 0) {
            return true;
        }
        FirmExposureRecord record = getOrCreate(firmId);
        long limit = firmExposureLimits.getOrDefault(firmId, -1L);
        synchronized (record) {
            if (limit > 0 && record.runningSum + notional > limit) {
                return false;
            }
            record.runningSum += notional;
        }
        return true;
    }

    /// Removes notional exposure for the firm (on fill, cancel, or expire).
    ///
    /// @param firmId the firm identifier
    /// @param notional the notional value to release
    public void removeOrder(final int firmId, final long notional) {
        if (firmId == 0) {
            return;
        }
        FirmExposureRecord record = byFirmId.get(firmId);
        if (record != null) {
            synchronized (record) {
                record.runningSum = Math.max(0, record.runningSum - notional);
            }
        }
    }

    /// Attempts a replace: checks the delta exposure.
    ///
    /// @param firmId the firm identifier
    /// @param oldNotional the notional value of the original order
    /// @param newNotional the notional value of the replacement order
    /// @return `true` if within limits after the delta; `false` if breached
    public boolean tryReplaceOrder(final int firmId, final long oldNotional, final long newNotional) {
        if (firmId == 0) {
            return true;
        }
        FirmExposureRecord record = getOrCreate(firmId);
        long limit = firmExposureLimits.getOrDefault(firmId, -1L);
        long delta = newNotional - oldNotional;
        synchronized (record) {
            if (limit > 0 && record.runningSum + delta > limit) {
                return false;
            }
            record.runningSum += delta;
        }
        return true;
    }

    private FirmExposureRecord getOrCreate(final int firmId) {
        return byFirmId.computeIfAbsent(firmId, k -> new FirmExposureRecord());
    }

    static final class FirmExposureRecord {
        private long runningSum;
    }
}
