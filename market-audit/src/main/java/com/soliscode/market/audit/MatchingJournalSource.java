/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.List;
import java.util.function.LongFunction;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.MatchingEvent;

/// T-0307 (ADR 049): matching's events, from a queue on disk: the event log (persistence), or the
/// matching transport's Chronicle events queue (orchestrated Topology B). The reader is opened on
/// the recorder's thread, at its first read (a Chronicle tailer belongs to one thread).
public final class MatchingJournalSource implements AuditSource {

    private final LongFunction<EventLogTailer> opener;
    private @Nullable EventLogTailer tailer;
    private final TradeDateFunction tradeDates;
    private long position;

    /// Creates the source; its position is the store's ([#begin]).
    ///
    /// @param openerArg opens a reader of the queue after a position
    /// @param tradeDatesArg the trading dates
    public MatchingJournalSource(final LongFunction<EventLogTailer> openerArg, final TradeDateFunction tradeDatesArg) {
        this(openerArg, -1L, tradeDatesArg);
    }

    /// Creates the source.
    ///
    /// @param openerArg opens a reader of the queue after a position
    /// @param startArg the position audit kept, which reading starts after; -1 on the first start: the
    ///        queue's end, found on the recorder's thread at the first read, from then on
    /// @param tradeDatesArg the trading dates
    public MatchingJournalSource(final LongFunction<EventLogTailer> openerArg, final long startArg,
                                 final TradeDateFunction tradeDatesArg) {
        this.opener = openerArg;
        this.position = startArg;
        this.tradeDates = tradeDatesArg;
    }

    @Override
    public void begin(final AuditStore store) {
        if (tailer == null) {
            position = store.position(TradeRecord.SOURCE_MATCHING);
        }
    }

    @Override
    public int id() {
        return TradeRecord.SOURCE_MATCHING;
    }

    @Override
    public boolean durable() {
        return true;
    }

    @Override
    public int poll(final List<AuditRecord> into, final int max) {
        EventLogTailer reader = tailer;
        if (reader == null) {
            boolean first = position < 0;
            reader = opener.apply(first ? 0L : position);
            if (first) {
                // The first start: nothing journaled before this release is recorded; the end reached
                // is the position the recorder keeps, with no records. A read that fails part-way leaves
                // the start undone, to be done again whole.
                long end = 0L;
                int skipped = 0;
                try {
                    while (reader.poll() != null) {
                        end = reader.currentPosition();
                        skipped++;
                    }
                } catch (final RuntimeException e) {
                    reader.close();
                    throw e;
                }
                tailer = reader;
                position = end;
                return Math.max(1, skipped);
            }
            tailer = reader;
        }
        int read = 0;
        while (read < max) {
            MatchingEvent event = reader.poll();
            if (event == null) {
                break;
            }
            read++;
            position = reader.currentPosition();
            TradeRecord record = TradeRecords.ofMatching(event, TradeRecord.SOURCE_MATCHING, position, tradeDates);
            if (record != null) {
                into.add(record);
            }
        }
        return read;
    }

    @Override
    public long position() {
        return position;
    }

    @Override
    public void close() {
        EventLogTailer reader = tailer;
        tailer = null;
        if (reader != null) {
            reader.close();
        }
    }
}
