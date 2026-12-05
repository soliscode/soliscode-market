/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Notional;

/// Rule N-2F: per-firm aggregate open exposure tracker.
///
/// Holds, for each firm, the sum of the notional of its open orders across all of the firm's
/// sessions, and, for each order, the notional counted for it. Because the tracker knows what
/// it counted for an order, a cancel/replace changes the firm's sum by the **difference**, and
/// an order's end removes exactly what is counted for it, whatever happened to the order in
/// between (T-0221; the sum used to gain the replacement's full notional on every replace and
/// lose only the original notional at the end).
///
/// Thread safety: safe across sessions. A firm's sum and its orders' entries change together
/// under the lock of the firm's record.
public final class FirmOpenOrderTracker {

    private final Map<Integer, FirmExposureRecord> byFirmId = new ConcurrentHashMap<>();
    private final Map<Long, OrderEntry> byOrderId = new ConcurrentHashMap<>();
    private final Map<Integer, Long> firmExposureLimits;

    /// Creates a tracker with the given per-firm exposure limits.
    ///
    /// @param firmExposureLimitsArg map of firmId to maximum open exposure; empty = no limits configured
    public FirmOpenOrderTracker(final @Nullable Map<Integer, Long> firmExposureLimitsArg) {
        this.firmExposureLimits = firmExposureLimitsArg != null ? firmExposureLimitsArg : Map.of();
    }

    /// Counts a new order against its firm. Returns `false`, changing nothing, if the firm's
    /// limit would be breached. An order that is already counted is re-counted at the new
    /// notional, as [#tryReplaceOrder] does.
    ///
    /// @param firmId the firm identifier; `0` (no firm) is not tracked and always passes
    /// @param orderId the order
    /// @param notional the order's notional (price * quantity)
    /// @return `true` if within the limit and counted; `false` if breached
    public boolean tryAddOrder(final int firmId, final long orderId, final long notional) {
        return tryReplaceOrder(firmId, orderId, notional);
    }

    /// Re-counts an order at a new notional: the firm's sum changes by the difference from
    /// what is counted for the order now (nothing, if the order is not counted yet). Returns
    /// `false`, changing nothing, if the firm's limit would be breached. A change that lowers
    /// the sum is never refused.
    ///
    /// @param firmId the firm identifier; `0` (no firm) is not tracked and always passes
    /// @param orderId the order
    /// @param newNotional the order's notional after the change
    /// @return `true` if within the limit and counted; `false` if breached
    public boolean tryReplaceOrder(final int firmId, final long orderId, final long newNotional) {
        return tryReplaceOrder(firmId, orderId, newNotional, 0L);
    }

    /// T-0584 (ADR 058, section 4): as [#tryReplaceOrder(int, long, long)], with the other gateways'
    /// open exposure of the firm added to its sum for the limit's test only; it is not counted here.
    ///
    /// @param firmId the firm identifier
    /// @param orderId the order identifier
    /// @param newNotional the order's new notional
    /// @param others the other gateways' open exposure of the firm, from the published totals
    /// @return `true` if counted, `false` if the limit would be exceeded
    public boolean tryReplaceOrder(final int firmId, final long orderId, final long newNotional,
            final long others) {
        return tryReplaceOrder(firmId, orderId, newNotional, others, firmExposureLimits.getOrDefault(firmId, -1L));
    }

    /// T-0584: as [#tryReplaceOrder(int, long, long, long)], against a limit that the caller resolved
    /// (Rule N-2F's `MAX_FIRM_OPEN_EXPOSURE`) in place of the limits this tracker was made with, which
    /// are known only for the firms registered when it was made.
    ///
    /// @param firmId the firm identifier
    /// @param orderId the order identifier
    /// @param newNotional the order's new notional
    /// @param others the other gateways' open exposure of the firm, from the published totals
    /// @param limit the firm's limit; 0 or less for none
    /// @return `true` if counted, `false` if the limit would be exceeded
    public boolean tryReplaceOrder(final int firmId, final long orderId, final long newNotional,
            final long others, final long limit) {
        if (firmId == 0) {
            return true;
        }
        FirmExposureRecord record = getOrCreate(firmId);
        synchronized (record) {
            OrderEntry current = byOrderId.get(orderId);
            long delta = newNotional - (current != null ? current.notional : 0L);
            if (limit > 0 && delta > 0 && Notional.add(Notional.add(record.runningSum, others), delta) > limit) {
                return false;
            }
            record.runningSum = Notional.add(record.runningSum, delta);
            byOrderId.put(orderId, new OrderEntry(firmId, newNotional));
        }
        return true;
    }

    /// T-0584 (ADR 058, section 4): counts an open order that a gateway reads back, at what its block
    /// says the gateway counted. No limit applies: the order is open already.
    ///
    /// @param firmId the order's firm; `0` is not tracked
    /// @param orderId the order
    /// @param notional what was counted for it
    public void installOrder(final int firmId, final long orderId, final long notional) {
        if (firmId == 0 || notional <= 0L) {
            return;
        }
        FirmExposureRecord record = getOrCreate(firmId);
        synchronized (record) {
            OrderEntry current = byOrderId.get(orderId);
            record.runningSum = Notional.add(record.runningSum, notional - (current != null ? current.notional : 0L));
            byOrderId.put(orderId, new OrderEntry(firmId, notional));
        }
    }

    /// T-0584: forgets every order: a read-back that starts again builds the counts again.
    public void reset() {
        byOrderId.clear();
        byFirmId.clear();
    }

    /// Stops counting an order: what is counted for it leaves its firm's sum. No effect for an
    /// order that is not counted.
    ///
    /// @param orderId the order
    public void removeOrder(final long orderId) {
        OrderEntry entry = byOrderId.get(orderId);
        if (entry == null) {
            return;
        }
        FirmExposureRecord record = getOrCreate(entry.firmId);
        synchronized (record) {
            OrderEntry current = byOrderId.remove(orderId);
            if (current != null) {
                record.runningSum = Math.max(0L, record.runningSum - current.notional);
            }
        }
    }

    /// Puts an order back to what was counted for it before a request that is being undone:
    /// `priorNotional`, or not counted at all when that is negative. No limit applies.
    ///
    /// @param firmId the firm identifier; `0` is not tracked
    /// @param orderId the order
    /// @param priorNotional what was counted for the order before, or a negative value for none
    public void restoreOrder(final int firmId, final long orderId, final long priorNotional) {
        if (firmId == 0) {
            return;
        }
        if (priorNotional < 0) {
            removeOrder(orderId);
            return;
        }
        FirmExposureRecord record = getOrCreate(firmId);
        synchronized (record) {
            OrderEntry current = byOrderId.get(orderId);
            record.runningSum = Math.max(0L,
                    Notional.add(record.runningSum, priorNotional) - (current != null ? current.notional : 0L));
            byOrderId.put(orderId, new OrderEntry(firmId, priorNotional));
        }
    }

    /// What is counted for an order.
    ///
    /// @param orderId the order
    /// @return the order's counted notional, or -1 if it is not counted
    public long notionalOf(final long orderId) {
        OrderEntry entry = byOrderId.get(orderId);
        return entry != null ? entry.notional : -1L;
    }

    /// A firm's open exposure: the sum of what is counted for its orders.
    ///
    /// @param firmId the firm identifier
    /// @return the firm's sum; `0` for a firm with no counted orders
    public long exposureOf(final int firmId) {
        FirmExposureRecord record = byFirmId.get(firmId);
        if (record == null) {
            return 0L;
        }
        synchronized (record) {
            return record.runningSum;
        }
    }

    private FirmExposureRecord getOrCreate(final int firmId) {
        return byFirmId.computeIfAbsent(firmId, k -> new FirmExposureRecord());
    }

    /// Per-firm mutable exposure record. Guarded by `synchronized (this)`.
    static final class FirmExposureRecord {
        private long runningSum;
    }

    /// What is counted for one order, and for which firm.
    private record OrderEntry(int firmId, long notional) { }
}
