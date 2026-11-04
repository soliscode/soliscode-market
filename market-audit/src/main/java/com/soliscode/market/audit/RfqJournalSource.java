package com.soliscode.market.audit;

import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;

/// T-0307 (ADR 049): the RFQ engine's events, from its Chronicle event journal on disk.
public final class RfqJournalSource implements AuditSource {

    private final RfqEventJournal journal;
    private @Nullable RfqEventReader reader;
    private final TradeDateFunction tradeDates;
    private long position;

    /// Creates the source; it reads after the position the store keeps, or, on the first start (none
    /// kept), after the journal's end, recorded before anything is read ([#begin]).
    ///
    /// @param journalArg the RFQ event journal
    /// @param tradeDatesArg the trading dates
    public RfqJournalSource(final RfqEventJournal journalArg, final TradeDateFunction tradeDatesArg) {
        this.journal = journalArg;
        this.tradeDates = tradeDatesArg;
    }

    @Override
    public void begin(final AuditStore store) {
        if (reader != null) {
            return;
        }
        long kept = store.position(TradeRecord.SOURCE_RFQ);
        if (kept < 0) {
            kept = journal.lastPosition();
            store.write(List.of(), TradeRecord.SOURCE_RFQ, kept);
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
    public int poll(final List<TradeRecord> into, final int max) {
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
