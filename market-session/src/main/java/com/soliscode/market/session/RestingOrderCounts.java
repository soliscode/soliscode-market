/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/// T-0260 (Feature 004 Rule R-2): the venue's open orders counted in three layers, each with an
/// optional limit: per session, per firm, and for the whole venue.
///
/// An order is counted once, when it is accepted, and stops being counted when it ends (filled,
/// cancelled, expired, rejected by matching) or when it could not be forwarded. A cancel/replace
/// is the same order and is not counted again.
///
/// The venue-wide limit is what keeps the matching layer's pool of order states from running
/// out: it defaults to the pool's size.
///
/// Thread safety: thread-safe. Orders are counted on the thread that validates them and released
/// on the one that delivers their end; every method holds the counts' lock.
public final class RestingOrderCounts {

    /// Which limit refused an order.
    public enum Layer {
        /// The order's session has `max-resting-orders` open orders.
        SESSION("session"),
        /// The order's firm has `max-firm-resting-orders` open orders.
        FIRM("firm"),
        /// The venue has `max-venue-resting-orders` open orders.
        VENUE("venue");

        private final String label;

        Layer(final String labelArg) {
            this.label = labelArg;
        }

        /// The refusal's text for this layer (FIX tag 58).
        ///
        /// @return the text
        public String refusal() {
            return REFUSAL_PREFIX + label;
        }
    }

    /// The start of every refusal's text; the layer follows.
    public static final String REFUSAL_PREFIX = "Maximum resting order count exceeded: ";

    private final int maxPerSession;
    private final int maxPerFirm;
    private final int maxVenue;

    /// The session and firm each counted order belongs to.
    private final Map<Long, long[]> byOrderId = new HashMap<>();
    private final Map<Integer, Integer> bySession = new HashMap<>();
    private final Map<Integer, Integer> byFirm = new HashMap<>();
    private int total;

    /// Creates the counts.
    ///
    /// @param maxPerSessionArg the limit per session; 0 or less for none
    /// @param maxPerFirmArg the limit per firm; 0 or less for none
    /// @param maxVenueArg the limit for the venue; 0 or less for none
    public RestingOrderCounts(final int maxPerSessionArg, final int maxPerFirmArg, final int maxVenueArg) {
        this.maxPerSession = maxPerSessionArg;
        this.maxPerFirm = maxPerFirmArg;
        this.maxVenue = maxVenueArg;
    }

    /// Counts an accepted order, unless a limit would be exceeded. An order already counted (a
    /// cancel/replace of it) is not counted again and is never refused.
    ///
    /// @param orderId the order
    /// @param sessionId the order's session
    /// @param firmId the order's firm; 0 for none (not counted per firm)
    /// @return `null` if counted, otherwise the limit that refused it
    public @Nullable Layer tryAdd(final long orderId, final int sessionId, final int firmId) {
        return tryAdd(orderId, sessionId, firmId, 0L);
    }

    /// T-0584 (ADR 058, section 4): as [#tryAdd(long, int, int)], with the other gateways' resting
    /// orders of the firm added to its count for the firm limit's test only.
    ///
    /// @param orderId the order
    /// @param sessionId the order's session
    /// @param firmId the order's firm; 0 for none
    /// @param othersOfFirm the other gateways' resting orders of the firm, from the published totals
    /// @return `null` if counted, otherwise the limit that refused it
    public synchronized @Nullable Layer tryAdd(final long orderId, final int sessionId, final int firmId,
            final long othersOfFirm) {
        if (byOrderId.containsKey(orderId)) {
            return null;
        }
        if (maxPerSession > 0 && bySession.getOrDefault(sessionId, 0) >= maxPerSession) {
            return Layer.SESSION;
        }
        if (maxPerFirm > 0 && firmId != 0 && byFirm.getOrDefault(firmId, 0) + othersOfFirm >= maxPerFirm) {
            return Layer.FIRM;
        }
        if (maxVenue > 0 && total >= maxVenue) {
            return Layer.VENUE;
        }
        byOrderId.put(orderId, new long[] {sessionId, firmId});
        bySession.merge(sessionId, 1, Integer::sum);
        if (firmId != 0) {
            byFirm.merge(firmId, 1, Integer::sum);
        }
        total++;
        return null;
    }

    /// T-0513 (ADR 056, section 4): counts an open order that a gateway reads back. No limit
    /// applies: the order is open already. An order already counted is not counted again.
    ///
    /// @param orderId the order
    /// @param sessionId the order's session
    /// @param firmId the order's firm; 0 for none (not counted per firm)
    public synchronized void install(final long orderId, final int sessionId, final int firmId) {
        if (byOrderId.containsKey(orderId)) {
            return;
        }
        byOrderId.put(orderId, new long[] {sessionId, firmId});
        bySession.merge(sessionId, 1, Integer::sum);
        if (firmId != 0) {
            byFirm.merge(firmId, 1, Integer::sum);
        }
        total++;
    }

    /// T-0587 (ADR 059, section 2): the firm limit, which a firm's breach levels of resting orders
    /// are a percentage of.
    ///
    /// @return `max-firm-resting-orders`; 0 or less for none
    public int firmLimit() {
        return maxPerFirm;
    }

    /// T-0584 (ADR 058, section 5): whether a firm limit is set.
    ///
    /// @return `true` if `max-firm-resting-orders` is above 0
    public boolean limitsFirms() {
        return maxPerFirm > 0;
    }

    /// T-0584 (ADR 058, section 1): whether an order is counted under a firm.
    ///
    /// @param orderId the order
    /// @return `true` if it is counted, with a firm
    public synchronized boolean countedForFirm(final long orderId) {
        long[] owner = byOrderId.get(orderId);
        return owner != null && owner[1] != 0;
    }

    /// Stops counting an order. No effect for an order that is not counted.
    ///
    /// @param orderId the order
    public synchronized void remove(final long orderId) {
        long[] owner = byOrderId.remove(orderId);
        if (owner == null) {
            return;
        }
        decrement(bySession, (int) owner[0]);
        if (owner[1] != 0) {
            decrement(byFirm, (int) owner[1]);
        }
        total--;
    }

    /// How many open orders a session has.
    ///
    /// @param sessionId the session
    /// @return its count
    public synchronized int countOfSession(final int sessionId) {
        return bySession.getOrDefault(sessionId, 0);
    }

    /// How many open orders a firm has.
    ///
    /// @param firmId the firm
    /// @return its count
    public synchronized int countOfFirm(final int firmId) {
        return byFirm.getOrDefault(firmId, 0);
    }

    /// How many open orders the venue has.
    ///
    /// @return the count
    public synchronized int total() {
        return total;
    }

    /// Forgets every order. For the reset between system tests.
    public synchronized void reset() {
        byOrderId.clear();
        bySession.clear();
        byFirm.clear();
        total = 0;
    }

    private static void decrement(final Map<Integer, Integer> counts, final int key) {
        counts.computeIfPresent(key, (k, n) -> n > 1 ? n - 1 : null);
    }
}
