/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqClientIds;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;

/// T-0307 (ADR 049): the RFQ engine's events, from its Chronicle event journal on disk: each trade
/// leg's record, and (T-0309, RQ-9) each RFQ's best-execution record, with the ids clients know it by.
public final class RfqJournalSource implements AuditSource {

    private static final Logger LOG = LoggerFactory.getLogger(RfqJournalSource.class);

    private final RfqEventJournal journal;
    private @Nullable RfqEventReader reader;
    private final TradeDateFunction tradeDates;
    private final RfqClientIds clientIds;
    private long position;

    /// Creates the source; it reads after the position the store keeps, or, on the first start (none
    /// kept), after the journal's end, recorded before anything is read ([#begin]).
    ///
    /// @param journalArg the RFQ event journal
    /// @param tradeDatesArg the trading dates
    public RfqJournalSource(final RfqEventJournal journalArg, final TradeDateFunction tradeDatesArg) {
        this(journalArg, tradeDatesArg, RfqClientIds.NONE);
    }

    /// As [#RfqJournalSource(RfqEventJournal, TradeDateFunction)], with the session layer's ids for the
    /// best-execution records (T-0309).
    ///
    /// @param journalArg the RFQ event journal
    /// @param tradeDatesArg the trading dates
    /// @param clientIdsArg the ids clients know RFQs and quotes by
    public RfqJournalSource(final RfqEventJournal journalArg, final TradeDateFunction tradeDatesArg,
                            final RfqClientIds clientIdsArg) {
        this.journal = journalArg;
        this.tradeDates = tradeDatesArg;
        this.clientIds = clientIdsArg;
    }

    @Override
    public void begin(final AuditStore store) {
        if (reader != null) {
            return;
        }
        long kept = store.position(TradeRecord.SOURCE_RFQ);
        if (kept < 0) {
            // T-0524 (ADR 063, section 7; #493's finding 2): with no position kept, from the first event kept.
            LOG.info("Audit: no position kept for the RFQ journal; recording from the first event kept");
            kept = 0L;
        }
        position = kept;
        reader = journal.readerAfter(kept);
    }

    @Override
    public int id() {
        return TradeRecord.SOURCE_RFQ;
    }

    @Override
    public boolean durable() {
        return true;
    }

    @Override
    public int poll(final List<AuditRecord> into, final int max) {
        RfqEventReader r = reader;
        if (r == null) {
            return 0;
        }
        int read = 0;
        while (read < max) {
            RfqEvent event = r.poll();
            if (event == null) {
                break;
            }
            read++;
            position = r.position();
            if (event.eventType() == RfqEvent.BEST_EXECUTION) {
                RfqBestExecutionView view = event.bestExecution();
                if (view != null) {
                    into.add(BestExecutionRecords.of(view, clientIds, tradeDates, TradeRecord.SOURCE_RFQ, position));
                }
                continue;
            }
            TradeRecord record = TradeRecords.ofRfq(event, TradeRecord.SOURCE_RFQ, position, tradeDates);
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
        RfqEventReader r = reader;
        reader = null;
        if (r != null) {
            r.close();
        }
    }
}
