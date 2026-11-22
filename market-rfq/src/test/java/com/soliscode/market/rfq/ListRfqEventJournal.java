/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;

/// A test RFQ event journal: every event kept in a list, positions from 1, with a cursor
/// ([#poll]) for tests that read the events in order. T-0309: a best-execution record is kept as a copy,
/// as the in-memory journal keeps it, never the engine's reused event.
final class ListRfqEventJournal implements RfqEventJournal {

    private final List<RfqEvent> events = new ArrayList<>();
    private int read;

    @Override
    public long append(final RfqEvent event) {
        RfqBestExecutionView record = event.bestExecution();
        events.add(event.eventType() == RfqEvent.BEST_EXECUTION && record != null
            ? new RfqBestExecutionEvent(RfqBestExecution.copyOf(record)) : event);
        return events.size();
    }

    @Override
    public RfqEventReader readerAfter(final long position) {
        return new RfqEventReader() {
            private long at = position;

            @Override
            public @Nullable RfqEvent poll() {
                if (at >= events.size()) {
                    return null;
                }
                return events.get((int) at++);
            }

            @Override
            public long position() {
                return at;
            }

            @Override
            public void close() {
                // nothing held
            }
        };
    }

    /// The next event not yet read through this cursor.
    ///
    /// @return the event, or `null`
    @Nullable RfqEvent poll() {
        return read < events.size() ? events.get(read++) : null;
    }

    /// Every event appended.
    ///
    /// @return the events
    List<RfqEvent> all() {
        return events;
    }
}
