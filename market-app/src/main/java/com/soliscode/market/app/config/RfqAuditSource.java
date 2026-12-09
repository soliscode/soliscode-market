/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqClientIds;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.audit.AuditRecord;
import com.soliscode.market.audit.AuditSource;
import com.soliscode.market.audit.AuditStore;
import com.soliscode.market.audit.BestExecutionRecords;
import com.soliscode.market.audit.OutputPlace;
import com.soliscode.market.audit.TradeDateFunction;
import com.soliscode.market.audit.TradeRecord;
import com.soliscode.market.audit.TradeRecords;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.session.RfqIds;
import com.soliscode.market.session.RfqIdsClientIds;

/// T-0617 (ADR 067, section 4): audit's source of RFQ's trades and best-execution records on RFQ's cluster, read
/// from RFQ's recorded output ([RfqOutput]) and keyed by each record's identity.
///
/// - **What:** each `TRADE_EXECUTED` leg (a trade record, [TradeRecords#ofRfqOutput]) and each `BEST_EXECUTION`
///   record ([BestExecutionRecords#ofOutput]) after its place, the best-execution records with the clients' ids
///   the context records give (`PARTICIPANT`, `RFQ_CONTEXT`: ADR 065 section 4).
/// - **Its place** is RFQ's [OutputPlace], keyed `(15, first incarnation)`, written with its rows
///   ([AuditStore#writeOutput]): a new RFQ log starts at its first record.
/// - **Two passes with a saved place** (ADR 067, section 1): the log's first incarnation is read from the output's
///   first event, the place kept for that log looked up, the context records up to the place's record number read
///   ([RfqOutput#contextUpTo]), and then a reader from the place by ADR 063's rules (stop when behind, the listed
///   forks): a place on a restored log's lost end is met by the fork check. **With no place,** one pass from the
///   first record. The first two steps run on a thread of their own, so the recorder's other sources are read
///   meanwhile; the reader from the place is polled by the recorder's thread.
/// - **Where:** where audit records RFQ: gateway 1 of RFQ's cluster, or the one-host `audit` role. Nothing is read
///   until [#release] (gateway 1 on a matching cluster once it has read its state back; elsewhere at once).
///
/// Thread safety: the recorder's thread, but for [#release].
final class RfqAuditSource implements AuditSource {

    private static final Logger LOG = LoggerFactory.getLogger(RfqAuditSource.class);
    /// How often a place that moved with no record to write is written anyway.
    private static final long PLACE_ONLY_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long IDLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    /// A reader of RFQ's output from a place, polled by the recorder's thread.
    interface Reader extends AutoCloseable {

        /// Reads what is there, handing each event on.
        ///
        /// @return the work done
        int poll();

        /// Why the reader stopped, if it has.
        ///
        /// @return the reason, or `null`
        @Nullable String failure();

        @Override
        void close();
    }

    /// How the source reads RFQ's output: [RfqOutput] ([#readersOf]), or a test's.
    interface Readers {

        /// The first incarnation of RFQ's log, from its output's first event; blocks until it is read.
        ///
        /// @return the first incarnation, or 0 if the output holds no event yet
        /// @throws IllegalStateException if it cannot be read, or the thread is interrupted
        long firstIncarnation();

        /// The context pass: the context records at and before a record number, from the first record.
        ///
        /// @param recordNumber the saved place's record number
        /// @param handler receives them, on the calling thread
        /// @throws IllegalStateException if the output cannot be read so far, or the thread is interrupted
        void contextUpTo(long recordNumber, RfqOutput.Handler handler);

        /// A reader by the source's rules, started and polled.
        ///
        /// @param rules the start places (under RFQ's shard), stop when behind, the listed forks
        /// @param handler receives the events, on the polling thread
        /// @return the reader, started
        Reader open(OutputFollower.Rules rules, RfqOutput.Handler handler);
    }

    private final Readers readers;
    private final OutputFollower.ForkList forks;
    private final TradeDateFunction tradeDates;
    private volatile boolean released;
    private @Nullable AuditStore store;
    private @Nullable Pass<Long> probe;
    private @Nullable Pass<RfqIds> context;
    private @Nullable Reader reader;
    private RfqIds ids = new RfqIds(RfqIds.REMEMBERED_RFQS);
    private RfqClientIds clientIds = new RfqIdsClientIds(ids);
    private @Nullable List<AuditRecord> batch;
    private @Nullable OutputPlace reached;
    private int records;
    private long lastPlaceNanos;
    /// Whether the last poll gave the recorder something to write: its place is then written, and forgotten.
    private boolean lastGave;
    private @Nullable String reported;

    /// Creates the source. Nothing is read until [#release].
    ///
    /// @param readersArg how RFQ's output is read
    /// @param forksArg the forks the operator listed (`market.output.resume-after-fork`)
    /// @param tradeDatesArg the trading dates
    RfqAuditSource(final Readers readersArg, final OutputFollower.ForkList forksArg,
            final TradeDateFunction tradeDatesArg) {
        this.readers = readersArg;
        this.forks = forksArg;
        this.tradeDates = tradeDatesArg;
    }

    /// The readers of RFQ's output over a cluster's settings, read when the first is opened.
    ///
    /// @param settings RFQ's cluster, as one source, and the reader's endpoints
    /// @return the readers
    static Readers readersOf(final Supplier<OutputFollower.Settings> settings) {
        return new Readers() {
            @Override
            public long firstIncarnation() {
                long[] first = new long[1];
                try (RfqOutput output = new RfqOutput(settings.get(), OutputFollower.Rules.FROM_THE_FIRST,
                        (place, event) -> {
                            if (first[0] == 0L) {
                                first[0] = place.firstIncarnation();
                            }
                        }, "audit-rfq-first")) {
                    output.startPolled();
                    readUntil(() -> first[0] != 0L || output.caughtUp(), output::poll, output::failure);
                }
                return first[0];
            }

            @Override
            public void contextUpTo(final long recordNumber, final RfqOutput.Handler handler) {
                RfqOutput.contextUpTo(settings.get(), recordNumber, handler, "audit-rfq-context");
            }

            @Override
            public Reader open(final OutputFollower.Rules rules, final RfqOutput.Handler handler) {
                RfqOutput output = new RfqOutput(settings.get(), rules, handler, "audit-rfq-output");
                output.startPolled();
                return new Reader() {
                    @Override
                    public int poll() {
                        return output.poll();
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
            }
        };
    }

    /// Polls until done, idling briefly when a poll did nothing.
    ///
    /// @param done whether it is done
    /// @param poll one poll; its work
    /// @param failure why the reader stopped, or `null`
    /// @throws IllegalStateException if the reader stops first, or the thread is interrupted
    static void readUntil(final java.util.function.BooleanSupplier done, final java.util.function.IntSupplier poll,
            final Supplier<@Nullable String> failure) {
        while (!done.getAsBoolean()) {
            String failed = failure.get();
            if (failed != null) {
                throw new IllegalStateException("RFQ's output could not be read: " + failed);
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("interrupted while reading RFQ's output");
            }
            if (poll.getAsInt() == 0) {
                LockSupport.parkNanos(IDLE_NANOS);
            }
        }
    }

    /// Whether reading may start.
    ///
    /// @return whether the source was released
    boolean released() {
        return released;
    }

    /// The process is the one that records: reading may start.
    void release() {
        released = true;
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
    public void begin(final AuditStore storeArg) {
        this.store = storeArg;
    }

    @Override
    public int poll(final List<AuditRecord> into, final int max) {
        AuditStore kept = store;
        if (!released || kept == null) {
            return 0;
        }
        Reader reading = reader;
        if (reading == null) {
            reading = start(kept);
            if (reading == null) {
                return 0;
            }
        }
        beginBatch(into);
        try {
            reading.poll();
        } finally {
            batch = null;
        }
        String failure = reading.failure();
        if (failure != null && !failure.equals(reported)) {
            reported = failure;
            LOG.error("Audit: RFQ's output is no longer recorded: {}. Clear its place (shard 15 in "
                    + "audit_output_places, or the audit directory's output-places), or list the fork in "
                    + "market.output.resume-after-fork, and start the process again", failure);
        }
        return endBatch(System.nanoTime());
    }

    /// One step of the start: the first incarnation, the place kept for its log, the context pass, the reader.
    ///
    /// @return the reader once the start is done, else `null`
    /// @throws IllegalStateException if a pass failed (the recorder tries again after its back-off)
    private @Nullable Reader start(final AuditStore kept) {
        Pass<Long> first = probe;
        if (first == null) {
            probe = Pass.run(readers::firstIncarnation, "audit-rfq-first");
            return null;
        }
        if (!first.done()) {
            return null;
        }
        long firstIncarnation = first.result(this::restart);
        Pass<RfqIds> taken = context;
        if (taken == null) {
            OutputPlace saved = firstIncarnation == 0L ? null : kept.outputPlace(RfqProtocol.SHARD, firstIncarnation);
            if (saved == null) {
                return open(kept, new RfqIds(RfqIds.REMEMBERED_RFQS));
            }
            LOG.info("Audit: RFQ's place in its log {} is record {}: its context records first, then what follows",
                    Long.toHexString(firstIncarnation), saved.recordNumber());
            context = Pass.run(() -> {
                RfqIds read = new RfqIds(RfqIds.REMEMBERED_RFQS);
                readers.contextUpTo(saved.recordNumber(), (place, event) -> read.onJournaled(event));
                return read;
            }, "audit-rfq-context");
            return null;
        }
        if (!taken.done()) {
            return null;
        }
        return open(kept, taken.result(this::restart));
    }

    /// A pass failed: the start begins again at the next poll after the back-off.
    private void restart() {
        probe = null;
        context = null;
    }

    private Reader open(final AuditStore kept, final RfqIds taken) {
        ids = taken;
        clientIds = new RfqIdsClientIds(taken);
        OutputFollower.Rules rules = new OutputFollower.Rules(
                (shard, firstIncarnation) -> ClusterAuditSource.place(kept.outputPlace(shard, firstIncarnation)),
                true, forks);
        Reader opened = readers.open(rules, new Handler());
        reader = opened;
        LOG.info("Audit: RFQ's trades and best-execution records from RFQ's output");
        return opened;
    }

    /// Starts a batch: the place of the last batch the recorder was given is written (it polls only after a
    /// write), so it is forgotten; a place not given yet is kept for the next write.
    void beginBatch(final List<AuditRecord> into) {
        if (lastGave) {
            reached = null;
        }
        lastGave = false;
        batch = into;
        records = 0;
    }

    /// One event read in the batch: its place, and its record, if any.
    void noteEvent(final OutputPlace at, final @Nullable AuditRecord record) {
        reached = at;
        List<AuditRecord> into = batch;
        if (record != null && into != null) {
            into.add(record);
            records++;
        }
    }

    /// Ends a batch: the records it read, or 1 now and then for the place alone, or 0 (the place is kept).
    int endBatch(final long nowNanos) {
        if (records > 0) {
            lastPlaceNanos = nowNanos;
            lastGave = true;
            return records;
        }
        if (reached != null && nowNanos - lastPlaceNanos > PLACE_ONLY_NANOS) {
            lastPlaceNanos = nowNanos;
            lastGave = true;
            return 1; // the place alone, now and then, so a restart does not read far again
        }
        return 0;
    }

    /// What audit records of an RFQ event read after its place.
    ///
    /// @param event the event
    /// @param at its record's place
    /// @return the record, or `null`
    @Nullable AuditRecord recordOf(final RfqEvent event, final OutputPlace at) {
        ids.onJournaled(event);
        if (event.eventType() == RfqEvent.TRADE_EXECUTED) {
            return TradeRecords.ofRfqOutput(event, at, tradeDates);
        }
        RfqBestExecutionView view = event.eventType() == RfqEvent.BEST_EXECUTION ? event.bestExecution() : null;
        return view == null ? null : BestExecutionRecords.ofOutput(view, clientIds, tradeDates, at);
    }

    @Override
    public @Nullable List<OutputPlace> outputPlaces() {
        OutputPlace at = reached;
        return at == null ? List.of() : List.of(at);
    }

    @Override
    public long position() {
        return 0L;
    }

    @Override
    public void close() {
        Pass<Long> first = probe;
        Pass<RfqIds> taken = context;
        restart();
        if (first != null) {
            first.cancel();
        }
        if (taken != null) {
            taken.cancel();
        }
        Reader reading = reader;
        reader = null;
        if (reading != null) {
            reading.close();
        }
    }

    /// The reader's events, on the recorder's thread.
    private final class Handler implements RfqOutput.Handler {

        @Override
        public void onEvent(final Place place, final RfqEvent event) {
            OutputPlace at = ClusterAuditSource.outputPlace(place);
            noteEvent(at, recordOf(event, at));
        }

        @Override
        public void startedAt(final long firstRecordNumber) {
            LOG.info("Audit: no place kept for RFQ in its log; recording from the first record kept, record {}",
                    firstRecordNumber);
        }

        @Override
        public void tookUpAtFork(final Place had, final Place fork, final long boundary) {
            LOG.warn("Audit: RFQ takes up at the fork to incarnation {} (record {}), as listed in "
                    + "market.output.resume-after-fork: its place, record {} of incarnation {} at log position {}, was "
                    + "past the restore boundary {}; what it recorded of the lost end of the log stays",
                    Long.toHexString(fork.incarnation()), fork.recordNumber(), had.recordNumber(),
                    Long.toHexString(had.incarnation()), had.logPosition(), boundary);
        }
    }

    /// A pass run once on a daemon thread of its own: its result, or why it failed.
    ///
    /// @param <T> the result
    static final class Pass<T> {
        private final Thread thread;
        private volatile @Nullable T result;
        private volatile @Nullable RuntimeException failure;
        private volatile boolean done;

        private Pass(final Callable<T> work, final String name) {
            this.thread = new Thread(() -> {
                try {
                    result = work.call();
                } catch (final Exception e) {
                    failure = e instanceof RuntimeException r ? r : new IllegalStateException(e);
                } finally {
                    done = true;
                }
            }, name);
            thread.setDaemon(true);
        }

        /// Starts a pass.
        ///
        /// @param work what it does
        /// @param name its thread's name
        /// @param <T> its result
        /// @return the pass, started
        static <T> Pass<T> run(final Callable<T> work, final String name) {
            Pass<T> pass = new Pass<>(work, name);
            pass.thread.start();
            return pass;
        }

        /// Whether it has ended.
        ///
        /// @return whether it has
        boolean done() {
            return done;
        }

        /// Its result, once done.
        ///
        /// @param onFailure called before the failure is thrown
        /// @return the result
        /// @throws IllegalStateException if it failed
        T result(final Runnable onFailure) {
            RuntimeException failed = failure;
            T value = result;
            if (failed != null || value == null) {
                onFailure.run();
                throw new IllegalStateException("Audit could not start reading RFQ's output", failed);
            }
            return value;
        }

        /// Stops it, if it still runs.
        void cancel() {
            thread.interrupt();
        }
    }
}
