/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Arrays;
import java.util.function.Consumer;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;

/// The settlement records of a venue with no event log to read (T-0246): the fills, busts and
/// corrections of the matching event stream, kept as the session layer receives them.
///
/// It is given every order event by the outbound-event poller, on the poller's thread, and keeps
/// the ones settlement counts in memory, each with the account, instrument and side of its
/// order. Nothing is written to disk: the records last as long as the process, like the orders
/// and fills of a venue without persistence. T-0271: a record is kept (64 bytes) until the
/// end-of-day runs will not read it again ([#release]): continuous settlement keeps a fill until it
/// has matured, days later; the rest go after the run of their date. A venue that never runs its
/// end of day keeps them all.
///
/// Thread safety: thread-safe. Recording does not allocate except when the store grows.
final class InProcessSettlementCapture implements SettlementRecords, Consumer<MatchingEvent> {

    private static final int FIELDS = 8;
    private static final int KIND = 0;
    private static final int ORDER_ID = 1;
    private static final int FILL_ID = 2;
    private static final int ACCOUNT = 3;
    private static final int INSTRUMENT = 4;
    private static final int SIDE = 5;
    private static final int PRICE = 6;
    private static final int QUANTITY = 7;
    private static final int INITIAL_RECORDS = 1024;

    private final OrderContextStore contexts;
    private final Object lock = new Object();
    /// `FIELDS` longs a record.
    private long[] fields = new long[INITIAL_RECORDS * FIELDS];
    /// Records ever kept: the position of the last one.
    private int count;
    /// T-0271: records released from the front (their positions are at or below it).
    private int base;
    /// T-0523: the highest cut date kept ([#highestCut]).
    private long highestCut;

    /// Creates an empty capture.
    ///
    /// @param contextsArg the session layer's order contexts
    InProcessSettlementCapture(final OrderContextStore contextsArg) {
        this.contexts = contextsArg;
    }

    /// Keeps the event if settlement counts it. Called on the outbound-event poller's thread.
    ///
    /// @param event an order event; valid only during the call
    @Override
    public void accept(final MatchingEvent event) {
        int kind = SettlementRecordReader.kindOf(event);
        if (kind == SettlementRecordReader.NONE) {
            return;
        }
        int accountId = event.accountId();
        int instrumentId = event.instrumentId();
        int side = event.side();
        long fillId = event.fillId();
        if (kind == SettlementRecordReader.CUT) {
            // T-0247: the end of a business day, kept in its place among the records.
            fillId = event.eventSeqNo();
        } else if (instrumentId == 0) {
            // T-0271: an execution that carries no attribution: its order's context.
            MutableOrderContext context = contexts.get(event.orderId());
            if (context == null) {
                return;
            }
            accountId = context.accountId();
            instrumentId = context.instrumentId();
            side = context.side();
        }
        // T-0523: a cut's quantity is the date before the first it ends (the shard's previous date)
        long quantity = kind == SettlementRecordReader.CUT ? event.cumulativeQuantity() : event.fillQuantity();
        record(kind, event.orderId(), fillId, accountId, instrumentId, side, event.fillPrice(), quantity);
    }

    /// T-0307 (ADR 049): keeps an RFQ event settlement counts: a trade leg (a fill of the leg's
    /// account, its trade id the fill id, its RFQ the order) or the RFQ engine's `EOD_CUT`. Called
    /// on the RFQ response poller's thread, for the capture of the RFQ source (a capture of its own,
    /// beside matching's).
    ///
    /// @param event the RFQ event
    void acceptRfq(final RfqEvent event) {
        if (event.eventType() == RfqEvent.TRADE_EXECUTED) {
            record(SettlementRecordReader.FILL, event.rfqId(), event.tradeId(), event.accountId(),
                    event.instrumentId(), event.side(), event.price(), event.quantity());
        } else if (event.eventType() == RfqEvent.EOD_CUT) {
            record(SettlementRecordReader.CUT, 0L, 0L, 0, 0, 0, event.price(), SettlementRecordReader.ANY_EARLIER);
            synchronized (lock) {
                highestCut = Math.max(highestCut, event.price());
            }
        }
    }

    private void record(final int kind, final long orderId, final long fillId, final int accountId,
                        final int instrumentId, final int side, final long price, final long quantity) {
        synchronized (lock) {
            if ((count - base) * FIELDS == fields.length) {
                fields = Arrays.copyOf(fields, fields.length * 2);
            }
            int at = (count - base) * FIELDS;
            fields[at + KIND] = kind;
            fields[at + ORDER_ID] = orderId;
            fields[at + FILL_ID] = fillId;
            fields[at + ACCOUNT] = accountId;
            fields[at + INSTRUMENT] = instrumentId;
            fields[at + SIDE] = side;
            fields[at + PRICE] = price;
            fields[at + QUANTITY] = quantity;
            count++;
        }
    }

    @Override
    public SettlementRecordReader openAfter(final long position) {
        return new Reader((int) Math.max(0L, Math.min(position, Integer.MAX_VALUE)));
    }

    @Override
    public long lastPosition() {
        synchronized (lock) {
            return count;
        }
    }

    /// T-0271: lets go of the records at and before `position`: no end-of-day run reads them again.
    ///
    /// @param position the position
    void release(final long position) {
        synchronized (lock) {
            int upTo = (int) Math.min(position, count);
            int drop = upTo - base;
            if (drop <= 0) {
                return;
            }
            int live = count - upTo;
            System.arraycopy(fields, drop * FIELDS, fields, 0, live * FIELDS);
            base = upTo;
            int capacity = fields.length / FIELDS;
            if (capacity > INITIAL_RECORDS && live * 4 < capacity) {
                fields = Arrays.copyOf(fields, Math.max(INITIAL_RECORDS, live * 2) * FIELDS);
            }
        }
    }

    /// T-0271: records held.
    ///
    /// @return the count
    int held() {
        synchronized (lock) {
            return count - base;
        }
    }

    @Override
    public boolean isDurable() {
        return false;
    }

    /// T-0523 (ADR 061, section 3): the highest date of any cut kept, released or not (a release lets go of
    /// the records a settled date read, not of what they said).
    ///
    /// @return the date, `yyyymmdd`, or 0 if none
    long highestCut() {
        synchronized (lock) {
            return highestCut;
        }
    }

    @Override
    public void reset() {
        synchronized (lock) {
            highestCut = 0L;
            count = 0;
            base = 0;
        }
    }

    /// Reads the records one at a time, copying each out under the lock. A record's position is
    /// its ordinal, from 1.
    private final class Reader implements SettlementRecordReader {

        private final long[] current = new long[FIELDS];
        private int read;

        Reader(final int after) {
            this.read = after;
        }

        @Override
        public boolean next() {
            synchronized (lock) {
                if (read < base) {
                    read = base; // released: no run reads them again
                }
                if (read >= count) {
                    return false;
                }
                System.arraycopy(fields, (read - base) * FIELDS, current, 0, FIELDS);
                read++;
                return true;
            }
        }

        @Override
        public long position() {
            return read;
        }

        @Override
        public int kind() {
            return (int) current[KIND];
        }

        @Override
        public long orderId() {
            return current[ORDER_ID];
        }

        @Override
        public long fillId() {
            return current[FILL_ID];
        }

        @Override
        public int accountId() {
            return (int) current[ACCOUNT];
        }

        @Override
        public int instrumentId() {
            return (int) current[INSTRUMENT];
        }

        @Override
        public int side() {
            return (int) current[SIDE];
        }

        @Override
        public long price() {
            return current[PRICE];
        }

        @Override
        public long quantity() {
            return current[QUANTITY];
        }

        @Override
        public void close() {
            // nothing held
        }
    }
}
