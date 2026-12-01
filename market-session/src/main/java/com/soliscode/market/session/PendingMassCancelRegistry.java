/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.jspecify.annotations.Nullable;

/// Registry of in-flight mass-cancel requests (one entry per request)
/// awaiting per-order `ExecType=4` confirmations under `CONFIRMED`
/// semantics (T-0041).
///
/// The registry maps each order's id to the entry that waits for it, and
/// keeps nothing by `ClOrdID`, which two requests may share (T-0487,
/// Feature 040 §6.3). The outbound-event path
/// (`ArtioOutboundEventPoller` → [ArtioMarketAcceptor] →
/// [MassCancelFlow]) records each order's confirmation. The last one,
/// the timer, or a failure before the first dispatch claims the entry
/// ([PendingEntry#claim]) before it answers, so there is at most one
/// answer. An entry that ends removes only the order ids still its own.
///
/// Thread safety: entries are registered, and removed on a failure, on
/// the order-entry library poller's thread; confirmations come on the
/// outbound poller's, and the timeout on its scheduler's. The map and
/// the counts are guarded by the registry, and each claim is atomic.
final class PendingMassCancelRegistry {

    /// One `CONFIRMED` mass cancel whose report waits. It is known by itself, never by its ClOrdID,
    /// which another request may share. Whoever answers it claims it first.
    static final class PendingEntry {
        private final String clOrdId;
        private final char type;
        private final @Nullable String symbol;
        private final long[] orderIds;
        private final int sessionId;
        private final OrderEntrySink sink;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private volatile @Nullable ScheduledFuture<?> timeout;
        private int confirmedCount; // guarded by the registry

        /// Creates an entry.
        ///
        /// @param clOrdIdArg the request's ClOrdID
        /// @param typeArg the request's type, which its report repeats
        /// @param symbolArg the symbol its report has, or `null`
        /// @param orders the instrument id and order id of each order it cancels
        /// @param sessionIdArg the session id it was asked under
        /// @param sinkArg the sink it was asked through
        PendingEntry(final String clOrdIdArg, final char typeArg, final @Nullable String symbolArg,
                final List<long[]> orders, final int sessionIdArg, final OrderEntrySink sinkArg) {
            this.clOrdId = clOrdIdArg;
            this.type = typeArg;
            this.symbol = symbolArg;
            this.orderIds = orders.stream().mapToLong(order -> order[1]).toArray();
            this.sessionId = sessionIdArg;
            this.sink = sinkArg;
        }

        /// Claims the one answer.
        ///
        /// @return whether nothing had claimed it
        boolean claim() {
            return claimed.compareAndSet(false, true);
        }

        /// Sets the timer.
        ///
        /// @param future the timer
        void timeout(final ScheduledFuture<?> future) {
            this.timeout = future;
        }

        /// Cancels the timer, if there is one. One that has started finds the entry claimed.
        void cancelTimeout() {
            ScheduledFuture<?> future = timeout;
            if (future != null) {
                future.cancel(false);
            }
        }

        String clOrdId() {
            return clOrdId;
        }

        char type() {
            return type;
        }

        @Nullable String symbol() {
            return symbol;
        }

        int sessionId() {
            return sessionId;
        }

        OrderEntrySink sink() {
            return sink;
        }
    }

    /// Each order's pending mass cancel. If two cover one order, it is the later one's.
    private final Map<Long, PendingEntry> byOrderId = new HashMap<>();

    PendingMassCancelRegistry() {}

    /// Registers a mass cancel.
    ///
    /// @param entry the mass cancel
    synchronized void register(final PendingEntry entry) {
        for (final long orderId : entry.orderIds) {
            byOrderId.put(orderId, entry);
        }
    }

    /// Records that an order is cancelled.
    ///
    /// @param orderId the order
    /// @return its mass cancel when that was the last of its orders, else `null`
    synchronized @Nullable PendingEntry recordConfirmation(final long orderId) {
        PendingEntry entry = byOrderId.remove(orderId);
        if (entry == null) {
            return null;
        }
        entry.confirmedCount++;
        return entry.confirmedCount >= entry.orderIds.length ? entry : null;
    }

    /// Returns how many of a mass cancel's orders are confirmed.
    ///
    /// @param entry the mass cancel
    /// @return the count
    synchronized int confirmedCount(final PendingEntry entry) {
        return entry.confirmedCount;
    }

    /// Lets a mass cancel go: the orders that are still its own, and no other's.
    ///
    /// @param entry the mass cancel
    synchronized void remove(final PendingEntry entry) {
        for (final long orderId : entry.orderIds) {
            byOrderId.remove(orderId, entry);
        }
    }

    /// Returns the number of orders that wait. For tests.
    ///
    /// @return the number
    synchronized int size() {
        return byOrderId.size();
    }
}
