/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// ADR 045 — Where the matching engine writes its events: an ordered record of one shard's events,
/// which each reader ([EventLogTailer]) reads from a position of its own. Matching only writes;
/// it does not hand events to the session layer, and does not wait for it.
///
/// The forms are the Chronicle event log (where persistence is on), the in-memory journal
/// (Topology A), and the cluster's output stream (ADR 041).
///
/// Thread safety: implementations document theirs; the matching thread appends, and an
/// administrative bust or correction may append from another thread.
public interface EventJournal {

    /// Appends an event. The journal copies it: the caller may reuse `event` once this returns.
    ///
    /// @param event the event
    /// @return the event's position in the journal (positions only increase)
    long append(MatchingEvent event);
}
