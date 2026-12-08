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
    /// Where the test's views ([#all], [#poll]) start; a reader ([#readerAfter]) still reads from the start.
    private int from;
    /// ADR 065 (T-0310): the engine's ids back to the test's, for what [#all] and [#poll] return; none when
    /// no [TestRfqEngine] writes here.
    private @Nullable TestIds ids;
    private java.util.function.Consumer<RfqEvent> listener = e -> { };

    /// ADR 065: reads the events back with the test's ids ([TestRfqEngine]).
    /// ADR 065: told of each event appended, as the engine wrote it (the test's "gateway" reads the risk checks).
    void onAppend(final java.util.function.Consumer<RfqEvent> listenerArg) {
        this.listener = listenerArg;
    }

    void ids(final TestIds idsArg) {
        this.ids = idsArg;
    }

    @Override
    public long append(final RfqEvent event) {
        RfqBestExecutionView record = event.bestExecution();
        events.add(event.eventType() == RfqEvent.BEST_EXECUTION && record != null
            ? new RfqBestExecutionEvent(RfqBestExecution.copyOf(record)) : event);
        listener.accept(event);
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

    /// The test's views ([#all], [#poll]) start after every event appended so far; the journal keeps them, so
    /// that a replay can still be checked against it.
    void skipSeen() {
        from = events.size();
        read = Math.max(read, from);
    }

    /// The next event not yet read through this cursor.
    ///
    /// @return the event, or `null`
    @Nullable RfqEvent poll() {
        return read < events.size() ? mapped(events.get(read++)) : null;
    }

    /// Every event appended.
    ///
    /// @return the events
    List<RfqEvent> all() {
        TestIds map = ids;
        List<RfqEvent> seen = events.subList(from, events.size());
        if (map == null) {
            return seen;
        }
        List<RfqEvent> view = new ArrayList<>(seen.size());
        for (final RfqEvent e : seen) {
            view.add(new Mapped(e, map));
        }
        return java.util.Collections.unmodifiableList(view);
    }

    /// ADR 065: every event appended, as the engine wrote it, to change in place.
    ///
    /// @return the events
    List<RfqEvent> raw() {
        return events;
    }

    private RfqEvent mapped(final RfqEvent e) {
        TestIds map = ids;
        return map == null ? e : new Mapped(e, map);
    }

    /// An event with the test's ids in place of the engine's: the RFQ, the quote, the reference, and the
    /// participants as the test named them (0 for a session it named by session only).
    ///
    /// @param e the event as written
    /// @param ids the ids
    record Mapped(RfqEvent e, TestIds ids) implements RfqEvent {
        @Override public int eventType() { return e.eventType(); }
        @Override public int targetSessionId() { return e.targetSessionId(); }
        @Override public int status() { return e.status(); }
        @Override public long rfqId() { return ids.testRfq(e.rfqId()); }
        @Override public long quoteId() { return ids.testQuote(e.quoteId()); }
        @Override public int instrumentId() { return e.instrumentId(); }
        @Override public int side() { return e.side(); }
        @Override public long price() { return e.price(); }
        @Override public long quantity() { return e.quantity(); }
        @Override public long offerPrice() { return e.offerPrice(); }
        @Override public long bidSize() { return e.bidSize(); }
        @Override public long offerSize() { return e.offerSize(); }
        @Override public long expireTimeMs() { return e.expireTimeMs(); }
        @Override public int quoteType() { return e.quoteType(); }
        @Override public String text() { return e.text(); }
        @Override public long requestRef() { return ids.testRef(e.requestRef()); }
        @Override public int participantId() { return ids.testParticipant(e.participantId()); }
        @Override public long tradeId() { return e.tradeId(); }
        @Override public int accountId() { return e.accountId(); }
        @Override public long transactTimeMs() { return e.transactTimeMs(); }
        @Override public @Nullable RfqBestExecutionView bestExecution() {
            RfqBestExecutionView view = e.bestExecution();
            return view != null ? ids.map(RfqBestExecution.copyOf(view)) : null;
        }
        @Override public int groupIndex() { return e.groupIndex(); }
        @Override public int groupSize() { return e.groupSize(); }
        @Override public int counterpartyId() { return ids.testParticipant(e.counterpartyId()); }
        @Override public long counterPrice() { return e.counterPrice(); }
        @Override public long venueId() { return e.venueId(); }
        @Override public long commandSeqNo() { return e.commandSeqNo(); }
        @Override public int clientIdKind() { return e.clientIdKind(); }
    }
}
