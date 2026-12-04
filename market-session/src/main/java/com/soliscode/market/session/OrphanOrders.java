/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.IntFunction;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RealTime;

/// T-0269 (ADR 043) — the orders an order-entry spare finds in the matching cluster's output
/// streams with no order context: orders the replaced active process sent to the matching cluster
/// whose contexts did not reach the spare before the active was lost. Their events are kept here,
/// copied, and not reported, until the participant sends the order again: its resend
/// (`PossDupFlag=Y`), with the same `ClOrdID` (the order's first event carries the command's), is
/// the order's context. The spare then takes the order as the active had it, without sending it to
/// the matching cluster again ([#claim]), and the kept events are reported ([#takeReleased]).
///
/// Thread safety: [#offer] and [#takeReleased] on the outbound event poller thread; [#find] and
/// [#claim] on the order-entry library's thread. An event offered before a claim is released with
/// the order's others; one offered after it is not kept.
public final class OrphanOrders {

    /// T-0271: how long after a takeover its orphans and applied requests are kept.
    public static final long RETENTION_MILLIS = 600_000L;

    private static final Logger LOG = LoggerFactory.getLogger(OrphanOrders.class);

    private final Map<Long, Orphan> byOrderId = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<KeptEvent> released = new ConcurrentLinkedQueue<>();
    private final IntFunction<@Nullable String> participantOfSession;
    private final Set<String> applied = ConcurrentHashMap.newKeySet();
    /// T-0271: when the takeover began; all of this is let go [#RETENTION_MILLIS] after it.
    private final long createdMillis = RealTime.millis();


    /// One order's kept events.
    private static final class Orphan {
        private final List<KeptEvent> events = new ArrayList<>();
        private volatile String clOrdId = "";
    }

    /// Creates an empty set.
    ///
    /// @param participantOfSessionArg the participant (CompID) of one of the replaced process's
    ///        session ids (the high 16 bits of its order ids), or `null` if unknown
    public OrphanOrders(final IntFunction<@Nullable String> participantOfSessionArg) {
        this.participantOfSession = participantOfSessionArg;
    }

    /// Offers an event: kept if its order is kept here already, or if it has no context and is
    /// one of the replaced process's orders.
    ///
    /// @param event the event (copied if kept)
    /// @param hasContext whether the order has a context
    /// @param predecessorOrder whether the order is one the replaced process issued
    /// @return whether the event was kept (and must not be reported now)
    public synchronized boolean offer(final MatchingEvent event, final boolean hasContext,
            final boolean predecessorOrder) {
        Orphan orphan = byOrderId.get(event.orderId());
        if (orphan == null) {
            if (hasContext || !predecessorOrder) {
                return false;
            }
            orphan = new Orphan();
            byOrderId.put(event.orderId(), orphan);
        }
        orphan.events.add(copy(event));
        // T-0543: a cancel's command carries the cancel's own ClOrdID now, and so do its reports: the
        // order's ClOrdID is never taken from a cancel's confirmation or from a refusal.
        if (orphan.clOrdId.isEmpty() && !event.clOrdId().isEmpty() && event.refusedCommandType() == 0
                && event.execType() != ExecType.CANCELLED.wireValue()) {
            orphan.clOrdId = event.clOrdId();
        }
        LOG.info("Order {} has no context: event kept (execType={}) until its ClOrdID {} is sent again",
                event.orderId(), event.execType(), orphan.clOrdId);
        return true;
    }

    /// The order a participant's resent order is, if it is one of these.
    ///
    /// @param participantCompId the participant
    /// @param clOrdId the resent order's `ClOrdID`
    /// @return the order id, or -1 if no kept order has that `ClOrdID`
    public long find(final String participantCompId, final String clOrdId) {
        for (final Map.Entry<Long, Orphan> entry : byOrderId.entrySet()) {
            if (!clOrdId.equals(entry.getValue().clOrdId)) {
                continue;
            }
            String owner = participantOfSession.apply((int) (entry.getKey() >>> 48));
            if (owner == null || owner.equals(participantCompId)) {
                return entry.getKey();
            }
        }
        return -1L;
    }

    /// The order now has a context: its kept events are released, to be reported in order.
    ///
    /// @param orderId the order
    public synchronized void claim(final long orderId) {
        Orphan orphan = byOrderId.remove(orderId);
        if (orphan == null) {
            return;
        }
        released.addAll(orphan.events);
        LOG.info("Order {} (ClOrdID {}) taken over from its resend: {} events to report", orderId, orphan.clOrdId,
                orphan.events.size());
    }

    /// Notes the `ClOrdID` of a request the matching cluster applied, as an event the replaced
    /// process may have reported shows it: a resend of the request is not applied again.
    ///
    /// @param clOrdId the request's `ClOrdID`
    public void applied(final String clOrdId) {
        if (!clOrdId.isEmpty()) {
            applied.add(clOrdId);
        }
    }

    /// Whether a request with this `ClOrdID` was applied ([#applied]).
    ///
    /// @param clOrdId the `ClOrdID`
    /// @return whether applied
    public boolean wasApplied(final String clOrdId) {
        return applied.contains(clOrdId);
    }

    /// Whether the order's events are kept here.
    ///
    /// @param orderId the order
    /// @return whether kept
    public boolean contains(final long orderId) {
        return byOrderId.containsKey(orderId);
    }

    /// The released events, in the order they were kept, removed from here.
    ///
    /// @return the events
    public List<MatchingEvent> takeReleased() {
        if (released.isEmpty()) {
            return List.of();
        }
        List<MatchingEvent> events = new ArrayList<>();
        for (Iterator<KeptEvent> it = released.iterator(); it.hasNext();) {
            events.add(it.next());
            it.remove();
        }
        return events;
    }

    /// T-0271: lets everything go once [#RETENTION_MILLIS] have passed since the takeover: a
    /// participant that has not sent its orders again by then will not.
    ///
    /// @param nowMillis the time
    /// @return whether it has all been let go
    public synchronized boolean expire(final long nowMillis) {
        if (nowMillis - createdMillis < RETENTION_MILLIS) {
            return false;
        }
        if (!byOrderId.isEmpty()) {
            LOG.warn("{} orders of the replaced process were never sent again by their participants: their "
                    + "events are not reported", byOrderId.size());
        }
        byOrderId.clear();
        applied.clear();
        released.clear();
        return true;
    }

    /// How many orders are kept.
    ///
    /// @return the count
    public int size() {
        return byOrderId.size();
    }

    private static KeptEvent copy(final MatchingEvent e) {
        return new KeptEvent(e.eventType(), e.orderId(), e.execType(), e.fillPrice(), e.fillQuantity(),
                e.leavesQuantity(), e.cumulativeQuantity(), e.eventSeqNo(), e.receiptTimestampNs(),
                e.executionTimestampNs(), e.clOrdId(), e.fillId(), e.refusedCommandType(), e.refusalReason(),
                e.streamEventId(), e.logIncarnation(), e.instrumentId(), e.side(), e.accountId(),
                e.isReplaceFill());
    }

    /// A copy of a kept event.
    private record KeptEvent(int eventType, long orderId, int execType, long fillPrice, long fillQuantity,
            long leavesQuantity, long cumulativeQuantity, long eventSeqNo, long receiptTimestampNs,
            long executionTimestampNs, String clOrdId, long fillId, int refusedCommandType, int refusalReason,
            long streamEventId, long logIncarnation, int instrumentId, int side, int accountId,
            boolean replaceFill)
            implements MatchingEvent {
        @Override
        public boolean isReplaceFill() {
            return replaceFill;
        }
    }
}
