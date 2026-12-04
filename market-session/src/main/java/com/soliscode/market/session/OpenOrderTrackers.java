/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;

/// T-0260 (Feature 004 Rule N-2): each session's open exposure, in an [OpenOrderTracker] of its
/// own. There used to be one tracker for the whole venue, so the "per-session" limit was reached by
/// every session's orders together.
///
/// Thread safety: thread-safe. Orders are counted on the thread that validates them and released
/// on the one that delivers their end; every method holds the trackers' lock.
public final class OpenOrderTrackers {

    private final long maxOpenExposurePerSession;
    private final Map<Integer, OpenOrderTracker> bySession = new HashMap<>();
    private final Map<Long, Integer> sessionOfOrder = new HashMap<>();

    /// Creates the trackers.
    ///
    /// @param maxOpenExposurePerSessionArg each session's limit; 0 or less for none
    public OpenOrderTrackers(final long maxOpenExposurePerSessionArg) {
        this.maxOpenExposurePerSession = maxOpenExposurePerSessionArg;
    }

    /// Counts a new order against its session, unless the session's limit would be exceeded.
    ///
    /// @param sessionId the order's session
    /// @param orderId the order
    /// @param notional its notional (price * quantity)
    /// @return `true` if counted
    public synchronized boolean tryAddOrder(final int sessionId, final long orderId, final long notional) {
        if (!trackerOf(sessionId).tryAddOrder(orderId, notional)) {
            return false;
        }
        sessionOfOrder.put(orderId, sessionId);
        return true;
    }

    /// T-0513 (ADR 056, section 4): counts an order that a gateway reads back against its session,
    /// at what was counted for it when it was accepted. No limit applies: the order is open already.
    ///
    /// @param sessionId the order's session
    /// @param orderId the order
    /// @param notional what was counted for it
    public synchronized void installOrder(final int sessionId, final long orderId, final long notional) {
        trackerOf(sessionId).installOrder(orderId, notional);
        sessionOfOrder.put(orderId, sessionId);
    }

    /// Re-counts an order at a new notional (a cancel/replace): its session's sum changes by the
    /// difference. A change that lowers the sum is never refused.
    ///
    /// @param sessionId the order's session
    /// @param orderId the order
    /// @param newNotional its notional after the change
    /// @return `true` if counted
    public synchronized boolean tryReplaceOrder(final int sessionId, final long orderId, final long newNotional) {
        Integer owner = sessionOfOrder.get(orderId);
        if (!trackerOf(owner != null ? owner : sessionId).tryReplaceOrder(orderId, newNotional)) {
            return false;
        }
        sessionOfOrder.put(orderId, owner != null ? owner : sessionId);
        return true;
    }

    /// What is counted for an order.
    ///
    /// @param orderId the order
    /// @return its notional, or -1 if it is not counted
    public synchronized long notionalOf(final long orderId) {
        Integer owner = sessionOfOrder.get(orderId);
        return owner == null ? -1L : trackerOf(owner).notionalOf(orderId);
    }

    /// Puts an order back to what was counted for it before a request that is being undone:
    /// `priorNotional`, or not counted at all when that is negative. No limit applies. An order
    /// no longer counted (it has ended meanwhile) is left alone.
    ///
    /// @param orderId the order
    /// @param priorNotional what was counted before, or a negative value for none
    public synchronized void restoreOrder(final long orderId, final long priorNotional) {
        Integer owner = sessionOfOrder.get(orderId);
        if (owner == null) {
            return;
        }
        trackerOf(owner).restoreOrder(orderId, priorNotional);
        if (priorNotional < 0) {
            sessionOfOrder.remove(orderId);
        }
    }

    /// Stops counting an order. No effect for an order that is not counted.
    ///
    /// @param orderId the order
    public synchronized void removeOrder(final long orderId) {
        Integer owner = sessionOfOrder.remove(orderId);
        if (owner != null) {
            trackerOf(owner).removeOrder(orderId);
        }
    }

    /// A session's open exposure.
    ///
    /// @param sessionId the session
    /// @return the sum of what is counted for its orders
    public synchronized long exposureOf(final int sessionId) {
        OpenOrderTracker tracker = bySession.get(sessionId);
        return tracker == null ? 0L : tracker.getExposure();
    }

    /// The open exposure of every session together.
    ///
    /// @return the sum over the sessions
    public synchronized long totalExposure() {
        long total = 0L;
        for (final OpenOrderTracker tracker : bySession.values()) {
            total += tracker.getExposure();
        }
        return total;
    }

    /// How many orders are counted, across every session.
    ///
    /// @return the number of orders
    public synchronized int ordersTracked() {
        return sessionOfOrder.size();
    }

    /// Forgets every order. For the reset between system tests.
    public synchronized void reset() {
        bySession.clear();
        sessionOfOrder.clear();
    }

    private OpenOrderTracker trackerOf(final int sessionId) {
        return bySession.computeIfAbsent(sessionId, id -> new OpenOrderTracker(maxOpenExposurePerSession));
    }
}
