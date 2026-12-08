/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.collections.Long2ObjectHashMap;

import com.soliscode.market.api.Notional;

/// T-0308 (Feature 011 Rule RK-1, design "Risk for both sides", trades in flight): the RFQ trades the
/// gateway has passed and not yet counted in positions and daily volume, per account and instrument, keyed
/// by the risk check's id (ADR 065, section 6).
///
/// The protocol that makes a trade count once or twice in a check, never not at all:
///
/// 1. [#add] when the gateway passes the engine's risk check, before it answers;
/// 2. [#settle] on the check's `RISK_RESOLVED`, which follows both legs in the journal, by when the poller
///    has put them in the stores (both on the RFQ response poller's thread);
/// 3. a check reads [#read] before it reads the stores.
///
/// Thread safety: every method holds the tally's lock. Allocates per trade added, not per order.
public final class RfqTradesInFlight {

    private final Long2ObjectHashMap<Trade> trades = new Long2ObjectHashMap<>();
    private final Long2ObjectHashMap<Sums> sums = new Long2ObjectHashMap<>();

    /// Creates an empty tally.
    public RfqTradesInFlight() {}

    /// Records a trade executed and not yet counted. A check id already held is ignored.
    ///
    /// @param tradeId the risk check's id
    /// @param instrumentId the instrument
    /// @param requesterAccountId the requester's account
    /// @param requesterSide the side the requester takes (0 buy, 1 sell)
    /// @param dealerAccountId the dealer's account
    /// @param quantity the quantity
    /// @param notional the notional, on the instrument's basis
    public synchronized void add(final long tradeId, final int instrumentId, final int requesterAccountId,
                                 final int requesterSide, final int dealerAccountId, final long quantity,
                                 final long notional) {
        if (trades.containsKey(tradeId)) {
            return;
        }
        Trade trade = new Trade(instrumentId, requesterAccountId, requesterSide, dealerAccountId, quantity,
                notional);
        trades.put(tradeId, trade);
        apply(trade, 1);
    }

    /// The trade has been counted in the stores. An id not held (a check refused, or of an earlier run) is ignored.
    ///
    /// @param tradeId the risk check's id
    public synchronized void settle(final long tradeId) {
        Trade trade = trades.remove(tradeId);
        if (trade != null) {
            apply(trade, -1);
            recountIfTooLarge(trade.requesterAccountId, trade.instrumentId);
            recountIfTooLarge(trade.dealerAccountId, trade.instrumentId);
        }
    }

    /// Reads what is in flight for an account and instrument.
    ///
    /// @param accountId the account
    /// @param instrumentId the instrument
    /// @param out receives the sums (zeros when nothing is in flight)
    public synchronized void read(final int accountId, final int instrumentId, final Sums out) {
        Sums s = sums.get(PositionStore.compositeKey(accountId, instrumentId));
        if (s == null) {
            out.clear();
        } else {
            out.copyFrom(s);
        }
    }

    /// How many trades are in flight.
    ///
    /// @return the count
    public synchronized int size() {
        return trades.size();
    }

    private void apply(final Trade trade, final int sign) {
        leg(trade.requesterAccountId, trade.instrumentId, trade.requesterSide, trade.quantity, trade.notional, sign);
        leg(trade.dealerAccountId, trade.instrumentId, trade.requesterSide == 0 ? 1 : 0, trade.quantity,
                trade.notional, sign);
    }

    private void leg(final int accountId, final int instrumentId, final int side, final long quantity,
                     final long notional, final int sign) {
        long key = PositionStore.compositeKey(accountId, instrumentId);
        Sums s = sums.get(key);
        if (s == null) {
            s = new Sums();
            sums.put(key, s);
        }
        long q = sign * quantity;
        if (side == 0) {
            s.longQty += q;
        } else {
            s.shortQty += q;
        }
        // A sum too large to hold stays so (every check on it fails) until settle sums it again.
        s.notional = sign > 0 ? Notional.add(s.notional, notional)
                : s.notional == Notional.TOO_LARGE ? Notional.TOO_LARGE : s.notional - notional;
        if (s.longQty == 0 && s.shortQty == 0) {
            sums.remove(key);
        }
    }

    private void recountIfTooLarge(final int accountId, final int instrumentId) {
        long key = PositionStore.compositeKey(accountId, instrumentId);
        Sums s = sums.get(key);
        if (s != null && s.notional == Notional.TOO_LARGE) {
            s.notional = recount(key);
        }
    }

    /// The notional in flight for a key, summed again after a too-large sum loses a trade.
    private long recount(final long key) {
        long total = 0L;
        for (final Trade t : trades.values()) {
            if (PositionStore.compositeKey(t.requesterAccountId, t.instrumentId) == key) {
                total = Notional.add(total, t.notional);
            }
            if (PositionStore.compositeKey(t.dealerAccountId, t.instrumentId) == key) {
                total = Notional.add(total, t.notional);
            }
        }
        return total;
    }

    /// What is in flight for an account and instrument. Mutable, to be reused by the reader.
    public static final class Sums {
        private long longQty;
        private long shortQty;
        private long notional;

        /// Creates zero sums.
        public Sums() {}

        /// The quantity bought in flight.
        ///
        /// @return the quantity
        public long longQty() {
            return longQty;
        }

        /// The quantity sold in flight.
        ///
        /// @return the quantity
        public long shortQty() {
            return shortQty;
        }

        /// The quantity traded in flight, both sides.
        ///
        /// @return the quantity
        public long quantity() {
            return longQty + shortQty;
        }

        /// The notional traded in flight.
        ///
        /// @return the notional, or [Notional#TOO_LARGE]
        public long notional() {
            return notional;
        }

        void clear() {
            longQty = 0L;
            shortQty = 0L;
            notional = 0L;
        }

        void copyFrom(final Sums other) {
            longQty = other.longQty;
            shortQty = other.shortQty;
            notional = other.notional;
        }
    }

    private record Trade(int instrumentId, int requesterAccountId, int requesterSide, int dealerAccountId,
                         long quantity, long notional) {
    }
}
