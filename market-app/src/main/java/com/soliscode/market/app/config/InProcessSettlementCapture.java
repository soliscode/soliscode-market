package com.soliscode.market.app.config;

import java.util.Arrays;
import java.util.function.Consumer;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;

/// The settlement records of a venue with no event log to read (T-0246): the fills, busts and
/// corrections of the matching event stream, kept as the session layer receives them.
///
/// It is given every order event by the outbound-event poller, on the poller's thread, and keeps
/// the ones settlement counts in memory, each with the account, instrument and side of its
/// order. Nothing is written to disk: the records last as long as the process, like the orders
/// and fills of a venue without persistence. They are kept until the process stops (64 bytes a
/// record), which is what continuous settlement needs to mature a fill days later.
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
    private int count;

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
        MutableOrderContext context = contexts.get(event.orderId());
        if (context == null) {
            return;
        }
        synchronized (lock) {
            if (count * FIELDS == fields.length) {
                fields = Arrays.copyOf(fields, fields.length * 2);
            }
            int at = count * FIELDS;
            fields[at + KIND] = kind;
            fields[at + ORDER_ID] = event.orderId();
            fields[at + FILL_ID] = event.fillId();
            fields[at + ACCOUNT] = context.accountId();
            fields[at + INSTRUMENT] = context.instrumentId();
            fields[at + SIDE] = context.side();
            fields[at + PRICE] = event.fillPrice();
            fields[at + QUANTITY] = event.fillQuantity();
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

    @Override
    public boolean isDurable() {
        return false;
    }

    @Override
    public void reset() {
        synchronized (lock) {
            count = 0;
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
                if (read >= count) {
                    return false;
                }
                System.arraycopy(fields, read * FIELDS, current, 0, FIELDS);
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
