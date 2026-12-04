/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.ConcurrentHashMap;

/// T-0376 (Feature 027 Rule TX-6): the order requests released from the throttle's queue on a session
/// with the throttle extension, whose answer is still to be sent. The `ExecutionReport` that answers
/// one carries `ThrottleStatus (1609)` 1, and the request's `ThrottleInst (1685)` when it had one.
///
/// A request is marked as it is released, on the order-entry library's poller thread, and taken by the
/// first `ExecutionReport` or `OrderCancelReject` with its `ClOrdID` on its session, which may be sent
/// on another thread (the answer of the matching engine). A session's marks go at its disconnection.
/// Kept in memory only: after a gateway's loss its sessions start again (ADR 056), and a report sent
/// again then carries no `ThrottleResponse`.
///
/// The check an `ExecutionReport` makes costs one emptiness test while nothing is marked.
public final class ReleasedRequests {

    /// What [#take] returns when the report answers no released request.
    public static final int NOT_RELEASED = -2;

    private final ConcurrentHashMap<Key, Integer> marks = new ConcurrentHashMap<>();

    /// Marks a request released from the queue.
    ///
    /// @param sessionId the Artio session's id
    /// @param clOrdId the request's `ClOrdID`
    /// @param throttleInst its `ThrottleInst`, or [SessionRateLimitContext#NO_THROTTLE_INST]
    public void record(final long sessionId, final String clOrdId, final int throttleInst) {
        marks.put(new Key(sessionId, clOrdId), throttleInst);
    }

    /// Whether no request is marked.
    ///
    /// @return whether none is
    public boolean isEmpty() {
        return marks.isEmpty();
    }

    /// Takes the mark of the request a report answers.
    ///
    /// @param sessionId the Artio session's id
    /// @param clOrdId the report's `ClOrdID`
    /// @return the request's `ThrottleInst` ([SessionRateLimitContext#NO_THROTTLE_INST] for none), or
    ///         [#NOT_RELEASED]
    public int take(final long sessionId, final CharSequence clOrdId) {
        if (marks.isEmpty() || clOrdId.length() == 0) {
            return NOT_RELEASED;
        }
        Integer inst = marks.remove(new Key(sessionId, clOrdId.toString()));
        return inst != null ? inst : NOT_RELEASED;
    }

    /// Forgets a session's marks, at its disconnection.
    ///
    /// @param sessionId the Artio session's id
    public void forget(final long sessionId) {
        if (!marks.isEmpty()) {
            marks.keySet().removeIf(k -> k.sessionId() == sessionId);
        }
    }

    /// How many requests are marked.
    ///
    /// @return the count
    public int size() {
        return marks.size();
    }

    private record Key(long sessionId, String clOrdId) { }
}
