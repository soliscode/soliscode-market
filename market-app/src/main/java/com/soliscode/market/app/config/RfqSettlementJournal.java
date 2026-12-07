/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;

/// T-0307 (ADR 049): the settlement records of the RFQ trades of a venue with persistence: each leg
/// of each RFQ trade in the RFQ event journal (`<event-log-path>-rfq/events`), and the RFQ engine's
/// `EOD_CUT` markers. Each leg carries its account, instrument and side; a record's position is its
/// index in the journal, and each read opens a reader of its own.
///
/// T-0599 (ADR 062, section 4): a leg read at a schema version below 10 is one 0.1.28 journaled, with no account
/// (ADR 049, section 3): it is left out, with a warning, in place of the floor that kept it out before.
///
/// Thread safety: thread-safe; each reader is used by the thread that opened it.
final class RfqSettlementJournal implements SettlementRecords {

    /// T-0599: the first schema version whose trade legs carry their account (ADR 049, section 3).
    static final int FIRST_VERSION_WITH_ACCOUNT = 10;

    /// An event before the first read.
    private static final RfqEvent NO_EVENT = new RfqEvent() {
        @Override public int eventType() { return 0; }
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public long rfqId() { return 0L; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return 0; }
        @Override public int side() { return 0; }
        @Override public long price() { return 0L; }
        @Override public long quantity() { return 0L; }
    };

    private static final Logger LOG = LoggerFactory.getLogger(RfqSettlementJournal.class);

    private final RfqEventJournal journal;
    /// Nothing at or before this position is read. Moved only by [#reset].
    private volatile long floor;

    /// Creates the records.
    ///
    /// @param journalArg the RFQ event journal (durable)
    RfqSettlementJournal(final RfqEventJournal journalArg) {
        this.journal = journalArg;
    }

    @Override
    public SettlementRecordReader openAfter(final long position) {
        return new Reader(journal.readerAfter(Math.max(position, floor)));
    }

    @Override
    public long lastPosition() {
        return journal.lastPosition();
    }

    @Override
    public boolean isDurable() {
        return true;
    }

    @Override
    public void reset() {
        // The journal is the venue's record: what it holds now is no longer read.
        floor = lastPosition();
    }

    /// T-0599: whether a leg was journaled by 0.1.28, with no account: read at a schema version below 10 (0 is an
    /// event that was never encoded, not an old one).
    ///
    /// @param schemaVersion the leg's schema version
    /// @return `true` if it has no account
    static boolean isWithoutAccount(final int schemaVersion) {
        return schemaVersion > 0 && schemaVersion < FIRST_VERSION_WITH_ACCOUNT;
    }

    /// Reads the journal forward.
    private static final class Reader implements SettlementRecordReader {
        private final RfqEventReader reader;
        private RfqEvent current = NO_EVENT;
        private int kind;
        private long position;

        Reader(final RfqEventReader readerArg) {
            this.reader = readerArg;
        }

        @Override
        public boolean next() {
            RfqEvent event;
            while ((event = reader.poll()) != null) {
                int type = event.eventType();
                if (type == RfqEvent.TRADE_EXECUTED && isWithoutAccount(event.schemaVersion())) {
                    LOG.warn("RFQ trade {} at journal position {} was journaled at schema version {}, with no "
                            + "account: it is not settled", event.tradeId(), reader.position(), event.schemaVersion());
                    continue;
                }
                if (type == RfqEvent.TRADE_EXECUTED || type == RfqEvent.EOD_CUT) {
                    current = event;
                    kind = type == RfqEvent.EOD_CUT ? CUT : FILL;
                    position = reader.position();
                    return true;
                }
            }
            return false;
        }

        @Override public long position() { return position; }
        @Override public int kind() { return kind; }
        @Override public long orderId() { return kind == CUT ? 0L : current.rfqId(); }
        @Override public long fillId() { return kind == CUT ? 0L : current.tradeId(); }
        @Override public int accountId() { return current.accountId(); }
        @Override public int instrumentId() { return current.instrumentId(); }
        @Override public int side() { return current.side(); }
        @Override public long price() { return current.price(); }
        @Override public long quantity() { return kind == CUT ? ANY_EARLIER : current.quantity(); }

        @Override
        public void close() {
            reader.close();
        }
    }

}
