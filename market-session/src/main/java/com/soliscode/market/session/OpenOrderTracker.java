/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;

import com.soliscode.market.api.Notional;

/// Tracks one session's open order exposure for Rule N-2 (open exposure running sum).
///
/// One per session, held by [OpenOrderTrackers], which serialises access to it (T-0260: there
/// used to be one for the whole venue, used from two threads). The resting-order count of Rule
/// R-2 is [RestingOrderCounts]'.
///
/// Thread safety: not thread-safe; reached only through [OpenOrderTrackers].
public final class OpenOrderTracker {

    private final long maxOpenExposure;

    /// Maps orderId to resting notional value.
    private final Map<Long, Long> orderNotionals = new HashMap<>();
    private long totalExposure = 0;

    /// Creates a tracker with the given limit.
    ///
    /// @param maxOpenExposureArg maximum open notional exposure; 0 or less for no limit
    public OpenOrderTracker(final long maxOpenExposureArg) {
        this.maxOpenExposure = maxOpenExposureArg;
    }

    /// Attempts to add a new order. Returns `false` if the exposure limit would be exceeded.
    ///
    /// @param orderId the order identity
    /// @param notional the notional value ([Notional], currency × 10,000)
    ///
    /// @return `true` if the order was added; `false` if rejected
    public boolean tryAddOrder(final long orderId, final long notional) {
        if (maxOpenExposure > 0 && Notional.add(totalExposure, notional) > maxOpenExposure) {
            return false;
        }
        orderNotionals.put(orderId, notional);
        totalExposure = Notional.add(totalExposure, notional);
        return true;
    }

    /// T-0513 (ADR 056, section 4): tracks an order that a gateway reads back, at what was counted
    /// for it when it was accepted. No limit applies: the order is open already.
    ///
    /// @param orderId the order identity
    /// @param notional what was counted for it
    public void installOrder(final long orderId, final long notional) {
        Long before = orderNotionals.put(orderId, notional);
        totalExposure = Notional.add(totalExposure, notional - (before != null ? before : 0L));
    }

    /// Returns the notional tracked for an order (T-0219).
    ///
    /// @param orderId the order
    /// @return its tracked notional, or -1 if the order is not tracked
    public long notionalOf(final long orderId) {
        Long notional = orderNotionals.get(orderId);
        return notional != null ? notional : -1L;
    }

    /// Puts an order back to what was tracked for it before a request that is being undone
    /// (T-0219, T-0221): `priorNotional`, or not tracked at all when that is negative. The
    /// total changes by the difference from what is tracked now. No limit applies.
    ///
    /// @param orderId the order identity
    /// @param priorNotional what was tracked for the order before, or a negative value for none
    public void restoreOrder(final long orderId, final long priorNotional) {
        Long current = orderNotionals.get(orderId);
        if (current != null) {
            totalExposure -= current;
        }
        if (priorNotional >= 0) {
            orderNotionals.put(orderId, priorNotional);
            totalExposure = Notional.add(totalExposure, priorNotional);
        } else {
            orderNotionals.remove(orderId);
        }
    }

    /// Removes an order (on fill, cancel, or expire event).
    ///
    /// @param orderId the order to remove
    public void removeOrder(final long orderId) {
        Long notional = orderNotionals.remove(orderId);
        if (notional != null) {
            totalExposure -= notional;
        }
    }

    /// Attempts a replace: checks the delta exposure. Returns `false` if the new
    /// exposure would breach the limit.
    ///
    /// @param orderId the order identity
    /// @param newNotional the new notional value after replacement
    ///
    /// @return `true` if the replace is allowed; `false` if rejected
    public boolean tryReplaceOrder(final long orderId, final long newNotional) {
        Long oldNotional = orderNotionals.get(orderId);
        if (oldNotional == null) {
            return tryAddOrder(orderId, newNotional);
        }
        long delta = newNotional - oldNotional;
        // A change that lowers the total is never refused (T-0221).
        if (maxOpenExposure > 0 && delta > 0 && Notional.add(totalExposure, delta) > maxOpenExposure) {
            return false;
        }
        orderNotionals.put(orderId, newNotional);
        totalExposure = Notional.add(totalExposure, delta);
        return true;
    }

    /// Returns current open notional exposure.
    /// @return the total open notional exposure
    public long getExposure() {
        return totalExposure;
    }

    /// Returns current count of resting orders.
    /// @return the number of resting orders
    public int getRestingCount() {
        return orderNotionals.size();
    }
}
