/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.MatchingEvent;

/// T-0269 (ADR 043) — how the outbound event poller of an order-entry session process routes the
/// matching cluster's events, by the process's part in the session replication:
///
/// - **Active** (and a process without a spare): every event as it comes, reported to its session.
/// - **Following** (the spare): an event only once the active has reported it, as the active's
///   record says ([#admit]); routing then only updates the order contexts, and nothing is sent: the
///   spare's order contexts stay as the active's are.
/// - **Taken over** (the spare, once named active): every event again, reported. An event the old
///   active may have reported before it was lost ([#uncertain]) is reported marked
///   `PossResend=Y`, with the `ExecID` it had.
///
/// Thread safety: [#admit], [#following] and [#uncertain] are called on the poller thread.
public interface ReplicaRouting {

    /// Every event, reported: the active's routing.
    ReplicaRouting ACTIVE = new ReplicaRouting() {
        @Override
        public boolean admit(final MatchingEvent event) {
            return true;
        }

        @Override
        public boolean following() {
            return false;
        }

        @Override
        public boolean uncertain(final MatchingEvent event) {
            return false;
        }
    };

    /// Whether the event may be routed now. An event refused is offered again, before any later
    /// one.
    ///
    /// @param event the next event
    /// @return whether to route it
    boolean admit(MatchingEvent event);

    /// Whether routing only updates the order contexts and sends nothing.
    ///
    /// @return whether following
    boolean following();

    /// Whether the event's report may already have been sent by the replaced process.
    ///
    /// @param event the event
    /// @return whether to mark its report `PossResend=Y`
    boolean uncertain(MatchingEvent event);

    /// Called on the poller thread after each event routed, and when none is waiting.
    default void onPolled() {
        // nothing to do
    }
}
