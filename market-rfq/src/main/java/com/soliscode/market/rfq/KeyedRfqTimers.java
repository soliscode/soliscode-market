/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;

/// ADR 066 (T-0614, section 2): the RFQ engine's timers on a cluster, each one a cluster timer whose event is an
/// entry in the log. **A timer is keyed by what it is for:** the RFQ and the kind (the window, the selection,
/// the negotiation, the risk check), and for a quote's expiry the RFQ and the dealer, whose one live quote it
/// is. **Each arming takes a fresh correlation id** from a counter; the key holds only its current id and that
/// arming's payload (the quote id, generation or check id, and the deadline). Arming a key again cancels its
/// previous id; when an RFQ ends its keys are cancelled and removed. A timer event whose correlation id is not
/// a key's current one ([#timerFired]) is passed over: an earlier arming's event can reach the log after the
/// entry that re-armed its key. So the timers held are bounded by the open RFQs and their dealers, one live id
/// for each key, and every id is scheduled once.
///
/// The counter and the keys are engine state: written in the engine's snapshot and read back from it
/// ([RfqSnapshots]), without calling the port. Pure Java: the cluster's service gives the [TimerPort].
///
/// Thread safety: the cluster's service thread only.
public final class KeyedRfqTimers implements RfqTimers {

    /// The cluster's timers, as the service gives them.
    public interface TimerPort {

        /// Schedules a cluster timer.
        ///
        /// @param correlationId the timer's correlation id, never used before
        /// @param deadlineMs its deadline, epoch ms (log time)
        void schedule(long correlationId, long deadlineMs);

        /// Cancels a cluster timer scheduled before.
        ///
        /// @param correlationId the timer's correlation id
        void cancel(long correlationId);
    }

    /// What a timer is for: the RFQ, the kind (one of the timer types of [RfqTimers]) and, for a quote's
    /// expiry, the dealer (0 for the other kinds). Ordered by RFQ, kind, dealer.
    ///
    /// @param rfqId the RFQ
    /// @param kind the timer type
    /// @param dealer the dealer of a quote's expiry, else 0
    record Key(long rfqId, int kind, int dealer) implements Comparable<Key> {
        @Override
        public int compareTo(final Key o) {
            int byRfq = Long.compare(rfqId, o.rfqId);
            if (byRfq != 0) {
                return byRfq;
            }
            int byKind = Integer.compare(kind, o.kind);
            return byKind != 0 ? byKind : Integer.compare(dealer, o.dealer);
        }
    }

    /// A key's current arming: its correlation id, payload and deadline.
    ///
    /// @param correlationId the cluster timer's correlation id
    /// @param payload the quote id, generation, countered quote or check id (0 for a window)
    /// @param deadlineMs the deadline, epoch ms
    record Arming(long correlationId, long payload, long deadlineMs) { }

    private final TimerPort port;
    private final TreeMap<Key, Arming> byKey = new TreeMap<>();
    private final TreeMap<Long, Key> byId = new TreeMap<>();
    private long lastCorrelationId;

    /// Creates the timers.
    ///
    /// @param portArg the cluster's timers
    public KeyedRfqTimers(final TimerPort portArg) {
        this.port = portArg;
    }

    @Override
    public void scheduleWindowExpiry(final long rfqId, final long deadlineEpochMs) {
        arm(new Key(rfqId, WINDOW, 0), 0L, deadlineEpochMs);
    }

    @Override
    public void scheduleQuoteExpiry(final long rfqId, final long quoteId, final int dealer,
                                    final long deadlineEpochMs) {
        arm(new Key(rfqId, QUOTE_EXPIRY, dealer), quoteId, deadlineEpochMs);
    }

    @Override
    public void scheduleSelectionTimeout(final long rfqId, final long deadlineEpochMs, final long generation) {
        arm(new Key(rfqId, SELECTION, 0), generation, deadlineEpochMs);
    }

    @Override
    public void scheduleNegotiationTimeout(final long rfqId, final long deadlineEpochMs, final long quoteId) {
        arm(new Key(rfqId, NEGOTIATION, 0), quoteId, deadlineEpochMs);
    }

    @Override
    public void scheduleRiskTimeout(final long rfqId, final long deadlineEpochMs, final long checkId) {
        arm(new Key(rfqId, RISK, 0), checkId, deadlineEpochMs);
    }

    /// The RFQ has ended: each of its keys is cancelled and removed.
    ///
    /// @param rfqId the RFQ
    @Override
    public void rfqEnded(final long rfqId) {
        NavigableMap<Key, Arming> keys = byKey.subMap(new Key(rfqId, Integer.MIN_VALUE, Integer.MIN_VALUE), true,
            new Key(rfqId, Integer.MAX_VALUE, Integer.MAX_VALUE), true);
        for (final Arming arming : keys.values()) {
            byId.remove(arming.correlationId());
            port.cancel(arming.correlationId());
        }
        keys.clear();
    }

    private void arm(final Key key, final long payload, final long deadlineMs) {
        long id = ++lastCorrelationId;
        Arming previous = byKey.put(key, new Arming(id, payload, deadlineMs));
        if (previous != null) {
            byId.remove(previous.correlationId());
            port.cancel(previous.correlationId());
        }
        byId.put(id, key);
        port.schedule(id, deadlineMs);
    }

    /// T-0614 (ADR 066, section 1): every key armed again under a fresh id, its payload and deadline kept, the
    /// previous id cancelled: the venue clock's mapping to the cluster's time changed (a gateway's start command), so
    /// each deadline falls at another cluster time. In key order, so every member takes the same ids.
    public void rearmAll() {
        for (final Map.Entry<Key, Arming> e : new TreeMap<>(byKey).entrySet()) {
            arm(e.getKey(), e.getValue().payload(), e.getValue().deadlineMs());
        }
    }

    /// A cluster timer fired: the `TIMER_EXPIRY` command of its key's payload when the correlation id is a key's
    /// current one (the key is removed), else `null` (an earlier arming's event, or an ended RFQ's).
    ///
    /// @param correlationId the timer's correlation id
    /// @return the command to apply, or `null` to pass the event over
    public @Nullable RfqCommand timerFired(final long correlationId) {
        Key key = byId.remove(correlationId);
        if (key == null) {
            return null;
        }
        Arming arming = byKey.remove(key);
        if (arming == null) {
            return null;
        }
        return new TimerExpiryCommand(key.rfqId(), arming.payload(), key.kind(), arming.deadlineMs());
    }

    /// The timers held; for tests and the digest.
    ///
    /// @return how many keys hold an arming
    public int size() {
        return byKey.size();
    }

    /// The last correlation id taken.
    ///
    /// @return the id, 0 before any arming
    public long lastCorrelationId() {
        return lastCorrelationId;
    }

    /// Writes the counter and the keys, in key order.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        out.putLong(lastCorrelationId);
        out.putInt(byKey.size());
        for (final Map.Entry<Key, Arming> e : byKey.entrySet()) {
            out.putLong(e.getKey().rfqId());
            out.putInt(e.getKey().kind());
            out.putInt(e.getKey().dealer());
            out.putLong(e.getValue().correlationId());
            out.putLong(e.getValue().payload());
            out.putLong(e.getValue().deadlineMs());
        }
    }

    /// Reads what [#write] wrote, calling nothing on the port.
    ///
    /// @param in the snapshot
    void read(final SnapshotIn in) {
        byKey.clear();
        byId.clear();
        lastCorrelationId = in.getLong();
        int n = in.getInt();
        for (int i = 0; i < n; i++) {
            Key key = new Key(in.getLong(), in.getInt(), in.getInt());
            Arming arming = new Arming(in.getLong(), in.getLong(), in.getLong());
            byKey.put(key, arming);
            byId.put(arming.correlationId(), key);
        }
    }

    /// The counter and every key with its arming; the state digest's.
    @Override
    public String toString() {
        return "timers=" + lastCorrelationId + ' ' + byKey;
    }
}
