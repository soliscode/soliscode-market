/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.jspecify.annotations.Nullable;

/// Registry of in-flight mass-cancel requests (one entry per request)
/// awaiting per-order `ExecType=4` confirmations under `CONFIRMED`
/// semantics (T-0041).
///
/// Each pending entry is keyed by the inbound 35=q's `ClOrdID`. The
/// registry maps each cancelled `orderId` back to its parent
/// `ClOrdID` so the outbound-event path (`ArtioOutboundEventPoller` →
/// [ArtioMarketAcceptor]) can decrement the
/// expected count when a Cancel completion arrives. On hitting zero
/// (or the timeout fallback), the registry's `emitted` guard ensures
/// the 35=r summary is emitted exactly once.
///
/// Thread safety: invoked from the session thread (T1) for
/// register/decrement, and from the scheduler thread for the timeout
/// callback. Methods on individual entries are guarded by the
/// per-entry `AtomicBoolean emitted` flag plus synchronisation on the
/// registry instance for map mutation.
final class PendingMassCancelRegistry {

    /// Per-mass-cancel pending entry. Tracks how many per-order ER=4
    /// confirmations are still expected, the count that have
    /// confirmed so far, the request scope echoed onto the deferred
    /// 35=r, and the scheduled timeout future (cancellable when the
    /// last confirmation arrives first).
    static final class PendingEntry {
        final String clOrdId;
        final char massCancelResponse;
        final @Nullable String symbol;
        int expectedCount;
        int confirmedCount;
        @Nullable ScheduledFuture<?> timeoutFuture;
        final AtomicBoolean emitted = new AtomicBoolean(false);

        PendingEntry(final String clOrdIdArg, final char massCancelResponseArg,
                     final @Nullable String symbolArg, final int expectedCountArg) {
            this.clOrdId = clOrdIdArg;
            this.massCancelResponse = massCancelResponseArg;
            this.symbol = symbolArg;
            this.expectedCount = expectedCountArg;
        }
    }

    /// ClOrdID of the inbound 35=q -> per-mass-cancel pending entry.
    private final Map<String, PendingEntry> byClOrdId = new HashMap<>();

    /// orderId of an issued Cancel -> the parent 35=q's ClOrdID.
    private final Map<Long, String> orderIdToClOrdId = new HashMap<>();

    PendingMassCancelRegistry() {}

    /// Registers a new pending mass-cancel. Returns the entry for
    /// the caller to populate the timeout future once scheduled.
    synchronized PendingEntry register(final String clOrdId, final char massCancelResponse,
                                       final @Nullable String symbol,
                                       final Iterable<Long> dispatchedOrderIds,
                                       final int expectedCount) {
        PendingEntry entry = new PendingEntry(
                clOrdId, massCancelResponse, symbol, expectedCount);
        byClOrdId.put(clOrdId, entry);
        for (final Long oid : dispatchedOrderIds) {
            orderIdToClOrdId.put(oid, clOrdId);
        }
        return entry;
    }

    /// Records confirmation of one per-order Cancel (ER=4). Returns
    /// the parent entry when this orderId belonged to a pending
    /// mass-cancel; null otherwise.
    synchronized @Nullable PendingEntry recordConfirmation(final long orderId) {
        String clOrdId = orderIdToClOrdId.remove(orderId);
        if (clOrdId == null) {
            return null;
        }
        PendingEntry entry = byClOrdId.get(clOrdId);
        if (entry == null) {
            return null;
        }
        entry.confirmedCount++;
        return entry;
    }

    /// Removes the pending entry for `clOrdId` and any remaining
    /// orderId reverse-mappings owned by it. Called once the 35=r
    /// summary has been emitted (whether via confirmation or
    /// timeout).
    synchronized void clear(final String clOrdId) {
        PendingEntry entry = byClOrdId.remove(clOrdId);
        if (entry == null) {
            return;
        }
        orderIdToClOrdId.values().removeIf(clOrdId::equals);
    }

    /// Returns the pending entry for `clOrdId`, or null when none.
    /// For test inspection.
    synchronized @Nullable PendingEntry get(final String clOrdId) {
        return byClOrdId.get(clOrdId);
    }

    /// Returns the number of pending entries. For test inspection.
    synchronized int size() {
        return byClOrdId.size();
    }
}
