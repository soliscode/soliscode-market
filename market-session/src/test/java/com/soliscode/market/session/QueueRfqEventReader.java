/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayDeque;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventReader;

/// A test reader of the RFQ event journal: events offered by the test, read in order, positions
/// counting from 1 (ADR 048).
final class QueueRfqEventReader implements RfqEventReader {

    private final ArrayDeque<RfqEvent> events = new ArrayDeque<>();
    private final ArrayDeque<Long> positions = new ArrayDeque<>();
    private long position;
    private long nextPosition = 1;

    /// Journals an event.
    ///
    /// @param event the event
    /// @return `true`
    boolean offer(final RfqEvent event) {
        positions.add(nextPosition++);
        return events.add(event);
    }

    /// Journals an event at a given position (a Chronicle index jumps at each daily roll).
    ///
    /// @param event the event
    /// @param at its position, above the last
    void offerAt(final RfqEvent event, final long at) {
        positions.add(at);
        nextPosition = at + 1;
        events.add(event);
    }

    /// Whether every event offered has been read.
    ///
    /// @return `true` when none is left
    boolean isEmpty() {
        return events.isEmpty();
    }

    @Override
    public @Nullable RfqEvent poll() {
        RfqEvent event = events.poll();
        if (event != null) {
            Long at = positions.poll();
            position = at != null ? at : position + 1;
        }
        return event;
    }

    @Override
    public long position() {
        return position;
    }

    @Override
    public void close() {
        events.clear();
    }
}
