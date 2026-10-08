package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;

/// Tracks open order exposure per session for Rule R-2 (resting-order count) and Rule N-2
/// (open exposure running sum).
///
/// Per-session object; single-threaded access (session thread only). No synchronization needed.
public final class OpenOrderTracker {

    private final int maxRestingOrders;
    private final long maxOpenExposure;

    /// Maps orderId to resting notional value.
    private final Map<Long, Long> orderNotionals = new HashMap<>();
    private long totalExposure = 0;

    /// Creates a tracker with the given limits.
    ///
    /// @param maxRestingOrdersArg maximum resting order count; 0 = no limit
    /// @param maxOpenExposureArg maximum open notional exposure; -1 = no limit
    public OpenOrderTracker(final int maxRestingOrdersArg, final long maxOpenExposureArg) {
        this.maxRestingOrders = maxRestingOrdersArg;
        this.maxOpenExposure = maxOpenExposureArg;
    }

    /// Attempts to add a new order. Returns `false` if count or exposure limit exceeded.
    ///
    /// @param orderId the order identity
    /// @param notional the notional value (price * qty)
    ///
    /// @return `true` if the order was added; `false` if rejected
    public boolean tryAddOrder(final long orderId, final long notional) {
        if (maxRestingOrders > 0 && orderNotionals.size() >= maxRestingOrders) {
            return false;
        }
        if (maxOpenExposure > 0 && totalExposure + notional > maxOpenExposure) {
            return false;
        }
        orderNotionals.put(orderId, notional);
        totalExposure += notional;
        return true;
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
            totalExposure += priorNotional;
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
        if (maxOpenExposure > 0 && delta > 0 && totalExposure + delta > maxOpenExposure) {
            return false;
        }
        orderNotionals.put(orderId, newNotional);
        totalExposure += delta;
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
