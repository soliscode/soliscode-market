/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// ADR 048 (T-0306): where the RFQ engine writes its events. The engine only writes, and never
/// waits for the session layer, which reads the journal from its own position ([RfqEventReader]).
/// Each event's position is its identity: the ExecID of an RFQ ExecutionReport derives from it.
///
/// Topology B/C keep it in a Chronicle queue, the same positions in every run; Topology A in an
/// in-memory ring.
public interface RfqEventJournal {

    /// Appends an event.
    ///
    /// @param event the event
    /// @return its position, greater than every earlier event's
    long append(RfqEvent event);

    /// Opens a reader of the events after a position.
    ///
    /// @param position the position of the last event already read, or 0 for the first event kept
    /// @return the reader
    RfqEventReader readerAfter(long position);

    /// T-0307: the position of the last event written, 0 when there is none: a position a reader
    /// may be opened after.
    ///
    /// @return the position
    default long lastPosition() {
        long last = 0L;
        try (RfqEventReader reader = readerAfter(0L)) {
            while (reader.poll() != null) {
                last = reader.position();
            }
        }
        return last;
    }
}
