/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.eod.DayEndIndex;
import com.soliscode.market.eod.DayEnds;

/// T-0617 (ADR 067, section 5): the settlement records of RFQ's trades on RFQ's cluster, read from RFQ's recorded
/// output ([RfqOutput]) from its first record, on a thread of its own, started with the matching shards' sources.
///
/// A record's position is its record number in RFQ's output. Of each output record only what settlement counts is
/// kept: a `TRADE_EXECUTED` leg (a fill: its RFQ, trade id, account, instrument, side, price and quantity), and an
/// `EOD_CUT` marker, whose date goes into the day-end index ([#dayEnds]). A leg of a schema version below 10 has no
/// account and is left out, with a warning (ADR 062, section 4).
///
/// **Letting go** (ADR 062, section 2): at each marker read, the records before the end of the latest settled date
/// are let go of ([#letGoWith]); after each run, what the run says ([#release]).
///
/// **Caught up:** once the reader has read RFQ's output to its end ([#caughtUp]); then [#latestMarkerDate] answers
/// (ADR 067, section 6). The test reset leaves it caught up.
///
/// Thread safety: thread-safe. Records are added on the reader's thread and read on the end-of-day thread.
final class RfqSettlementRecords implements SettlementRecords, AutoCloseable {

    /// T-0599: the first schema version whose trade legs carry their account (ADR 049, section 3).
    static final int FIRST_VERSION_WITH_ACCOUNT = 10;
    /// [#latestMarkerDate] before the source has caught up.
    static final long NOT_CAUGHT_UP = -1L;

    private static final Logger LOG = LoggerFactory.getLogger(RfqSettlementRecords.class);
    private static final int FIELDS = 8;
    private static final int POSITION = 0;
    private static final int ORDER_ID = 1;
    private static final int FILL_ID = 2;
    private static final int ACCOUNT = 3;
    private static final int INSTRUMENT = 4;
    private static final int SIDE = 5;
    private static final int PRICE = 6;
    private static final int QUANTITY = 7;
    private static final int INITIAL_RECORDS = 1024;
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
    private static final long WATCH_MILLIS = 100L;

    /// What the records need of the reader of RFQ's output ([RfqOutput]).
    interface Reading extends AutoCloseable {

        /// Starts reading, on a thread of its own.
        void start();

        /// Whether the output has once been read to its end.
        ///
        /// @return whether it has
        boolean caughtUp();

        /// Why the reader stopped.
        ///
        /// @return the error, or `null` while it reads
        @Nullable String failure();

        @Override
        void close();
    }

    private final Object lock = new Object();
    private final DayEndIndex index;
    private final Days days = new Days();
    private final Function<RfqOutput.Handler, Reading> reading;
    /// What may be let go of when a marker of a first date is read: a position, or 0.
    private volatile Function<LocalDate, Long> letGo = date -> 0L;
    /// `FIELDS` longs a record.
    private long[] fields = new long[INITIAL_RECORDS * FIELDS];
    private int count;
    private long released;
    private volatile long lastRead;
    private volatile long letGoTo;
    private long highestCut;
    private volatile boolean caughtUp;
    private volatile @Nullable String failure;
    private @Nullable Reading started;
    private volatile boolean closed;

    /// Creates the records over a reader of RFQ's output; nothing is read until [#start].
    ///
    /// @param readingArg makes the reader, handing its events to the records
    /// @param calendar the venue's business days
    RfqSettlementRecords(final Function<RfqOutput.Handler, Reading> readingArg, final BusinessCalendar calendar) {
        this.reading = readingArg;
        this.index = new DayEndIndex(calendar);
    }

    /// The records over RFQ's output, its settings read when they start.
    ///
    /// @param settings RFQ's cluster, as one source, and the reader's endpoints
    /// @param calendar the venue's business days
    /// @return the records
    static RfqSettlementRecords ofOutput(final Supplier<OutputFollower.Settings> settings,
            final BusinessCalendar calendar) {
        return new RfqSettlementRecords(handler -> {
            RfqOutput output = new RfqOutput(settings.get(), OutputFollower.Rules.FROM_THE_FIRST, handler,
                    "settlement-rfq-output");
            return new Reading() {
                @Override
                public void start() {
                    output.start();
                }

                @Override
                public boolean caughtUp() {
                    return output.caughtUp();
                }

                @Override
                public @Nullable String failure() {
                    return output.failure();
                }

                @Override
                public void close() {
                    output.close();
                }
            };
        }, calendar);
    }

    /// Sets what may be let go of when a marker is read (the processor's rule, ADR 062 section 2).
    ///
    /// @param letGoArg from a marker's first date, the position before which records may go
    void letGoWith(final Function<LocalDate, Long> letGoArg) {
        this.letGo = letGoArg;
    }

    /// RFQ's day ends, from its markers.
    ///
    /// @return the day ends
    DayEnds dayEnds() {
        return days;
    }

    /// Starts reading RFQ's output, once; `caughtUp` is called once, on a thread of its own, when it has been read
    /// to its end.
    ///
    /// @param caughtUpArg called once caught up
    synchronized void start(final Runnable caughtUpArg) {
        if (started != null || closed) {
            return;
        }
        Reading opened = reading.apply(new RfqOutput.Handler() {
            @Override
            public void onEvent(final Place place, final RfqEvent event) {
                RfqSettlementRecords.this.onEvent(place.recordNumber(), event);
            }
        });
        started = opened;
        opened.start();
        Thread watch = new Thread(() -> watch(opened, caughtUpArg), "settlement-rfq-watch");
        watch.setDaemon(true);
        watch.start();
        LOG.info("Settlement reads RFQ's output from its first record");
    }

    private void watch(final Reading opened, final Runnable caughtUpArg) {
        while (!closed) {
            if (watchOnce(opened)) {
                LOG.info("Settlement has read RFQ's output to its end");
                caughtUpArg.run();
                return;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(WATCH_MILLIS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /// One look at the reader: its failure kept, and whether it has caught up (kept too).
    ///
    /// @param opened the reader
    /// @return whether it caught up now
    boolean watchOnce(final Reading opened) {
        String failed = opened.failure();
        if (failed != null) {
            failure = failed;
        }
        if (!caughtUp && opened.caughtUp()) {
            caughtUp = true;
            return true;
        }
        return false;
    }

    /// Whether RFQ's output has once been read to its end.
    ///
    /// @return whether it has
    boolean caughtUp() {
        return caughtUp;
    }

    /// T-0523 (ADR 061, section 3; T-0617, ADR 067 section 6): the highest date of any RFQ marker read, once RFQ's
    /// output has been read to its end.
    ///
    /// @return the date, `yyyymmdd`, 0 if there is none, or [#NOT_CAUGHT_UP]
    long latestMarkerDate() {
        if (!caughtUp) {
            return NOT_CAUGHT_UP;
        }
        synchronized (lock) {
            return highestCut;
        }
    }

    /// Keeps what settlement counts of one RFQ event. Called on the reader's thread.
    ///
    /// @param position the event's record number
    /// @param event the event
    void onEvent(final long position, final RfqEvent event) {
        lastRead = Math.max(lastRead, position);
        if (event.eventType() == RfqEvent.EOD_CUT) {
            long date = event.price();
            synchronized (lock) {
                highestCut = Math.max(highestCut, date);
            }
            index.addMarker(position, date);
            Map.Entry<LocalDate, Long> first = index.firstDates().lastEntry();
            if (first != null && first.getValue() == position) {
                long before = letGo.apply(first.getKey());
                if (before > 0L) {
                    release(before);
                }
            }
            return;
        }
        if (event.eventType() != RfqEvent.TRADE_EXECUTED) {
            return;
        }
        if (isWithoutAccount(event.schemaVersion())) {
            LOG.warn("RFQ trade {} at record {} was written at schema version {}, with no account: it is not settled",
                    event.tradeId(), position, event.schemaVersion());
            return;
        }
        synchronized (lock) {
            if (count * FIELDS == fields.length) {
                fields = Arrays.copyOf(fields, fields.length * 2);
            }
            int at = count * FIELDS;
            fields[at + POSITION] = position;
            fields[at + ORDER_ID] = event.rfqId();
            fields[at + FILL_ID] = event.tradeId();
            fields[at + ACCOUNT] = event.accountId();
            fields[at + INSTRUMENT] = event.instrumentId();
            fields[at + SIDE] = event.side();
            fields[at + PRICE] = event.price();
            fields[at + QUANTITY] = event.quantity();
            count++;
        }
    }

    /// T-0599: whether a leg was written at a schema version below 10, with no account (0 is an event that was
    /// never encoded, not an old one).
    ///
    /// @param schemaVersion the leg's schema version
    /// @return `true` if it has no account
    static boolean isWithoutAccount(final int schemaVersion) {
        return schemaVersion > 0 && schemaVersion < FIRST_VERSION_WITH_ACCOUNT;
    }

    /// Lets go of the records at and before `position`.
    ///
    /// @param position the position
    void release(final long position) {
        synchronized (lock) {
            letGoTo = Math.max(letGoTo, position);
            if (position <= released) {
                return;
            }
            released = position;
            int drop = 0;
            while (drop < count && fields[drop * FIELDS + POSITION] <= position) {
                drop++;
            }
            if (drop == 0) {
                return;
            }
            int live = count - drop;
            System.arraycopy(fields, drop * FIELDS, fields, 0, live * FIELDS);
            count = live;
            int capacity = fields.length / FIELDS;
            if (capacity > INITIAL_RECORDS && live * 4 < capacity) {
                fields = Arrays.copyOf(fields, Math.max(INITIAL_RECORDS, live * 2) * FIELDS);
            }
        }
    }

    /// Records held.
    ///
    /// @return the count
    int held() {
        synchronized (lock) {
            return count;
        }
    }

    @Override
    public SettlementRecordReader openAfter(final long position) {
        return new Reader(position);
    }

    @Override
    public long lastPosition() {
        return lastRead;
    }

    @Override
    public boolean isDurable() {
        return false;
    }

    /// The test reset: the records and markers held now are no longer read; the source stays caught up.
    @Override
    public void reset() {
        synchronized (lock) {
            count = 0;
            released = lastRead;
            letGoTo = 0L;
            highestCut = 0L;
        }
        index.reset();
    }

    @Override
    public synchronized void close() {
        closed = true;
        Reading opened = started;
        if (opened != null) {
            opened.close();
        }
    }

    /// RFQ's day ends: its index, waited on while the reader reads.
    private final class Days implements DayEnds {

        @Override
        public long end(final LocalDate date) {
            return index.end(date);
        }

        @Override
        public long start(final LocalDate date, final LocalDate firstSettled, final @Nullable LocalDate latestFiled) {
            return index.start(date, firstSettled, latestFiled);
        }

        @Override
        public long awaitEnd(final LocalDate date, final Duration timeout) {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (true) {
                String stopped = failure;
                if (stopped != null) {
                    throw new IllegalStateException("RFQ's output is no longer read: " + stopped);
                }
                long end = index.end(date);
                if (end >= 0L || System.nanoTime() - deadline >= 0) {
                    return end;
                }
                LockSupport.parkNanos(POLL_NANOS);
            }
        }

        @Override
        public NavigableMap<LocalDate, Long> firstDates() {
            return index.firstDates();
        }

        @Override
        public long heldFrom() {
            return letGoTo;
        }
    }

    /// Reads the records after a position, copying each out under the lock.
    private final class Reader implements SettlementRecordReader {

        private final long[] current = new long[FIELDS];
        private long after;

        Reader(final long afterArg) {
            this.after = afterArg;
        }

        @Override
        public boolean next() {
            synchronized (lock) {
                int low = 0;
                int high = count;
                while (low < high) {
                    int mid = (low + high) >>> 1;
                    if (fields[mid * FIELDS + POSITION] <= after) {
                        low = mid + 1;
                    } else {
                        high = mid;
                    }
                }
                if (low >= count) {
                    return false;
                }
                System.arraycopy(fields, low * FIELDS, current, 0, FIELDS);
                after = current[POSITION];
                return true;
            }
        }

        @Override public long position() { return current[POSITION]; }
        @Override public int kind() { return FILL; }
        @Override public long orderId() { return current[ORDER_ID]; }
        @Override public long fillId() { return current[FILL_ID]; }
        @Override public int accountId() { return (int) current[ACCOUNT]; }
        @Override public int instrumentId() { return (int) current[INSTRUMENT]; }
        @Override public int side() { return (int) current[SIDE]; }
        @Override public long price() { return current[PRICE]; }
        @Override public long quantity() { return current[QUANTITY]; }

        @Override
        public void close() {
            // nothing held
        }
    }
}
