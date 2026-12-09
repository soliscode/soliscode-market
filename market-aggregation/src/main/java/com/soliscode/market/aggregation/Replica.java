/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.cluster.OutputRecordingScan.Place;

import io.aeron.Aeron;

/// T-0539 (ADR 055) — one replica of the aggregation cluster: it reads every shard's output from a
/// follower, keeps each client order's record, and writes checkpoints, which are a store.
///
/// **Start:** the newest checkpoint of its directory, if there is one; a refused one stops the
/// start, and is never passed over. With none, the newest checkpoint of a peer, tried before it is
/// kept. With none anywhere, the recordings' first records, and the replica is then marked
/// incomplete from a shard whose recording does not start at the log's first record.
///
/// **RFQ** (T-0617, ADR 067 section 10): given RFQ's output ([ReplicaSettings#rfqOutput]), the replica reads it
/// beside the shards, on the same thread, from its place in the checkpoint (from the first record with none for
/// RFQ's log), and counts each trade leg into the totals under RFQ's producer slot ([OrderRecords#rfqApplied]). RFQ
/// is not part of the readiness, and its reader's error stops that reader only ([#rfqFailure]): the gateways'
/// totals and read-backs do not carry RFQ's rows.
///
/// **Stop:** a reader's error stops the reading of every shard and the checkpoints; the process
/// stays up with the reason ([#stoppedBecause]). A replica that went on with one shard missing
/// would hold records that no set of positions describes.
///
/// Thread safety: [#start] and [#close] from one thread; the getters from any thread. The records
/// themselves belong to the applying thread: [#inspect] runs a reader of them there.
public final class Replica implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Replica.class);
    private static final long IDLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final ReplicaSettings settings;
    private final CheckpointStore store;
    private final List<ShardReader> readers = new ArrayList<>();
    /// T-0617: the reader of RFQ's output, or `null` while there is none.
    private volatile @Nullable RfqOutput rfq;
    private final Thread thread;
    private volatile @Nullable OrderRecords records;
    private volatile @Nullable Aeron aeron;
    private volatile @Nullable LeaderWatch watch;
    private volatile @Nullable CheckpointServer server;
    private volatile @Nullable ReadBackServer readBackServer;
    private volatile @Nullable TotalsPublisher totalsPublisher;
    /// T-0588 (ADR 060, section 3): what runs on the applying thread after each turn: the deciding
    /// replica's evaluation.
    private volatile @Nullable Step step;
    private long nextTotals;
    private volatile boolean stopping;
    private volatile @Nullable String stoppedBecause;
    private volatile boolean ready;
    private volatile @Nullable String waitingFor;
    private volatile long checkpoints;
    private volatile long lastCheckpointNanos;
    private volatile long lastCheckpointBytes;
    private final AtomicReference<@Nullable Inspection> inspection = new AtomicReference<>();
    private volatile boolean checkpointAsked;
    private final AtomicLongArray entryTimes;
    private final AtomicLongArray passedBy;
    private final AtomicLongArray clashes;
    private volatile int openRecords;
    private volatile int movedInstruments;
    private volatile int usedClOrdIds;
    private volatile int sessions;
    private volatile boolean incomplete;
    private final AtomicLongArray members;
    private final AtomicLongArray moves;
    private final AtomicLongArray held;
    private boolean dirty;

    /// Creates the replica and loads its newest checkpoint.
    ///
    /// @param settingsArg the replica's settings
    /// @throws AggregationException if the newest checkpoint is refused, or has more shards than
    ///         the replica is set to read: the replica does not start
    public Replica(final ReplicaSettings settingsArg) {
        this.settings = settingsArg;
        removeReadiness(); // before anything can refuse the start: a file of an earlier run says nothing
        this.store = new CheckpointStore(settingsArg.directory(), settingsArg.checkpointHistory());
        this.records = sameValues(store.load(settingsArg.shards().size()));
        this.entryTimes = new AtomicLongArray(settingsArg.shards().size());
        this.passedBy = new AtomicLongArray(settingsArg.shards().size());
        this.clashes = new AtomicLongArray(settingsArg.shards().size());
        this.members = new AtomicLongArray(settingsArg.shards().size());
        this.moves = new AtomicLongArray(settingsArg.shards().size());
        this.held = new AtomicLongArray(settingsArg.shards().size());
        for (int shard = 0; shard < settingsArg.shards().size(); shard++) {
            members.set(shard, -1L);
        }
        this.thread = new Thread(this::run, "aggregation-replica");
    }

    /// Starts the replica's threads.
    public void start() {
        Aeron client = Aeron.connect(new Aeron.Context().aeronDirectoryName(settings.aeronDirectory())
                .errorHandler(error -> LOG.error("The replica's Aeron client reports an error", error)));
        this.aeron = client;
        this.watch = new LeaderWatch(settings.shards(), settings.aeronDirectory(), settings.egressEndpoint());
        String endpoint = settings.checkpointEndpoint();
        if (endpoint != null) {
            this.server = new CheckpointServer(client, endpoint, store);
        }
        String gateways = settings.readBack().gatewayEndpoint();
        if (gateways != null) {
            // T-0543: an answer is assembled on the applying thread, and sent from the server's.
            this.readBackServer = new ReadBackServer(client, gateways, this::inspect, this::ready);
            this.totalsPublisher = new TotalsPublisher(client, gateways); // T-0584
        }
        thread.start();
    }

    /// T-0543: a state made with this replica's retention of used `ClOrdID`s and hold of reports.
    private OrderRecords emptyState() {
        return new OrderRecords(settings.shards().size(), settings.readBack().clOrdIdRetention().toNanos(),
                settings.readBack().reportHold().toNanos());
    }

    /// T-0543: the retention and the hold are part of the state. A checkpoint that was made with
    /// other values holds other used `ClOrdID`s and other tails than this replica would: it is
    /// refused, and the replica does not go on from it.
    private @Nullable OrderRecords sameValues(final @Nullable OrderRecords state) {
        if (state == null) {
            return null;
        }
        ReadBackState kept = state.readBack();
        long retention = settings.readBack().clOrdIdRetention().toNanos();
        long hold = settings.readBack().reportHold().toNanos();
        if (kept.clOrdIdRetentionNanos() != retention || kept.reportHoldNanos() != hold) {
            throw new AggregationException(AggregationException.Reason.CHECKPOINT_MISFIT, "the checkpoint was made "
                    + "with a ClOrdID retention of " + kept.clOrdIdRetentionNanos() + " ns and a report hold of "
                    + kept.reportHoldNanos() + " ns, and the replica is set to " + retention + " ns and " + hold
                    + " ns. Every replica is given the same values; to change them, start every replica without "
                    + "its checkpoints");
        }
        return state;
    }

    private void run() {
        try {
            OrderRecords state = records;
            if (state == null) {
                state = startWithoutCheckpoint();
                records = state;
            }
            if (state != null) {
                read(state);
            }
        } catch (final RuntimeException e) {
            stoppedBecause = String.valueOf(e.getMessage());
            LOG.error("The replica stops reading every shard, and writes no more checkpoints: {}", e.getMessage(), e);
        } finally {
            ready = false;
            removeReadiness();
            readers.forEach(CloseHelper::quietClose);
            CloseHelper.quietClose(rfq);
        }
    }

    /// With no checkpoint of its own: a peer's, tried before it is kept, or an empty state.
    ///
    /// @return the state to read on from, or `null` if the replica was stopped while it waited
    private @Nullable OrderRecords startWithoutCheckpoint() {
        Aeron client = aeron;
        if (settings.peers().isEmpty() || client == null) {
            LOG.info("The replica has no checkpoint and no peer: it starts at each recording's first record");
            return emptyState();
        }
        CheckpointClient copier = new CheckpointClient(client, settings, store, shard -> watchedLeader(shard),
            reason -> waitingFor = reason, () -> stopping);
        OrderRecords copied = copier.copyNewest();
        waitingFor = null;
        if (copied != null || stopping) {
            return sameValues(copied);
        }
        LOG.info("The replica has no checkpoint and no peer has one that can be used: it starts at each "
                + "recording's first record");
        return emptyState();
    }

    private int watchedLeader(final int shard) {
        LeaderWatch watching = watch;
        return watching == null ? LeaderWatch.UNKNOWN : watching.leader(shard);
    }

    private void read(final OrderRecords state) {
        Aeron client = aeron;
        if (client == null) {
            return;
        }
        RecordApplier applier = new RecordApplier(state);
        for (int shard = 0; shard < settings.shards().size(); shard++) {
            int number = shard;
            readers.add(new ShardReader(shard, settings.shards().get(shard), client, settings,
                () -> watchedLeader(number), () -> state.place(number),
                (place, buffer, offset, length, entry) -> {
                    applier.apply(number, place, buffer, offset, length, entry);
                    entryTimes.lazySet(number, entry.timestamp());
                    dirty = true;
                }, (startedShard, firstRecordNumber) -> {
                    if (firstRecordNumber > 1L) {
                        state.incompleteFrom(startedShard, firstRecordNumber);
                        dirty = true;
                        LOG.warn("Shard {}: the replica has no checkpoint and the recording starts at record {}: "
                                + "orders whose entries are before it have no record. The replica is incomplete.",
                                startedShard, firstRecordNumber);
                    }
                }));
        }
        rfq = rfqReader(state);
        long checkpointInterval = settings.checkpointInterval().toNanos();
        long nextCheckpoint = System.nanoTime() + checkpointInterval;
        while (!stopping) {
            long now = System.nanoTime();
            int work = turn(state, now);
            if (checkpointAsked || now - nextCheckpoint > 0) {
                nextCheckpoint = now + checkpointInterval;
                checkpoint(state, checkpointAsked);
                checkpointAsked = false;
            }
            if (work == 0) {
                LockSupport.parkNanos(IDLE_NANOS);
            }
        }
        checkpoint(state, false); // a clean stop
    }

    /// T-0617 (ADR 067, section 10): the reader of RFQ's output, polled by the applying thread; `null` when the
    /// replica reads no RFQ. It starts after RFQ's place in the state when that place is of the log it finds, and
    /// at the log's first record otherwise; it waits when behind, and takes up at no fork (the replica's rules).
    private @Nullable RfqOutput rfqReader(final OrderRecords state) {
        OutputFollower.Settings output = settings.rfqOutput();
        if (output == null) {
            return null;
        }
        RfqOutput reader = new RfqOutput(output, new OutputFollower.Rules(
                (shard, firstIncarnation) -> ofLog(state.rfqPlace(), firstIncarnation), false,
                (shard, incarnation) -> false), (place, event) -> {
                    state.rfqApplied(place, event);
                    dirty = true;
                }, "aggregation-rfq");
        reader.startPolled();
        LOG.info("The replica reads RFQ's output after {}", state.rfqPlace() == null ? "nothing (its first record)"
                : "record " + state.rfqPlace().recordNumber() + ", if that is of RFQ's log");
        return reader;
    }

    /// T-0617: a saved place, if it is of the log with the given first incarnation.
    ///
    /// @param place the saved place, or `null`
    /// @param firstIncarnation the log's first incarnation
    /// @return the place, or `null` to start at the log's first record
    static @Nullable Place ofLog(final @Nullable Place place, final long firstIncarnation) {
        return place != null && place.firstIncarnation() == firstIncarnation ? place : null;
    }

    /// One turn of the applying thread: every shard's reader, the readiness, the figures for the
    /// gauges, and a reader of the records that was asked for.
    private int turn(final OrderRecords state, final long now) {
        int work = 0;
        for (int shard = 0; shard < readers.size(); shard++) {
            ShardReader reader = readers.get(shard);
            work += reader.doWork(now);
            members.lazySet(shard, reader.member());
            moves.lazySet(shard, reader.moves());
            held.lazySet(shard, reader.held());
        }
        RfqOutput reading = rfq;
        if (reading != null) {
            work += reading.poll(); // T-0617: an error stops this reader alone, and says so in its failure
        }
        readiness();
        // Every turn: a record that waited for its entry is applied on a poll that reads nothing new.
        publish(state);
        publishTotals(state, now);
        runStep(state, now);
        Inspection asked = inspection.getAndSet(null);
        if (asked != null) {
            try {
                asked.reader.accept(state);
            } catch (final RuntimeException e) {
                // A reader's fault is the reader's: the replica reads on.
                asked.failed.set(true);
                LOG.warn("A reader of the records failed", e);
            } finally {
                asked.done.countDown();
            }
        }
        return work;
    }

    /// T-0588: the step, if any; its fault is logged, and the replica reads on.
    private void runStep(final OrderRecords state, final long now) {
        Step s = step;
        if (s == null) {
            return;
        }
        try {
            s.step(state, now, ready);
        } catch (final RuntimeException e) {
            LOG.warn("A step on the applying thread failed; the replica reads on", e);
        }
    }

    /// T-0588 (ADR 060, section 3): sets what runs on the applying thread after each turn (once every
    /// shard's reader has applied what it read, and the totals are published): the deciding replica's
    /// evaluation, which reads the records' tables there, where no lock is needed. Set before
    /// [#start]; a step's fault is logged and the replica reads on.
    ///
    /// @param stepArg the step, or `null` for none
    public void onStep(final @Nullable Step stepArg) {
        this.step = stepArg;
    }

    /// T-0588: what runs on the applying thread after each turn.
    @FunctionalInterface
    public interface Step {
        /// One turn's step.
        ///
        /// @param state the records, read on the applying thread only
        /// @param now the turn's time, from `System.nanoTime()`
        /// @param ready whether the replica is ready (it has read every shard up to a recent place)
        void step(OrderRecords state, long now, boolean ready);
    }

    /// T-0584 (ADR 058, section 3): each interval, the totals' changes (and a whole snapshot when a
    /// subscription waits for one) go to the publisher. A replica that is not ready publishes nothing,
    /// and keeps its changes for later; with no subscriber, the changes are forgotten.
    private void publishTotals(final OrderRecords state, final long now) {
        TotalsPublisher publisher = totalsPublisher;
        if (publisher == null || now - nextTotals < 0) {
            return;
        }
        nextTotals = now + settings.readBack().totalsInterval().toNanos();
        if (!publisher.anySubscriber()) {
            state.totals().clearChanges();
            return;
        }
        if (!ready) {
            return;
        }
        TotalsProtocol.Snapshot changes = TotalsProtocol.changes(state);
        state.totals().clearChanges();
        publisher.hand(new TotalsPublisher.Turn(changes, publisher.wholeWanted() ? TotalsProtocol.whole(state)
                : null));
    }

    /// Publishes what the gauges read: the applying thread alone reads the records themselves.
    private void publish(final OrderRecords state) {
        openRecords = state.size();
        movedInstruments = state.moved().size();
        usedClOrdIds = state.readBack().used().size();
        sessions = state.readBack().sessions().size();
        incomplete = !state.incomplete().isEmpty();
        for (int shard = 0; shard < state.shardCount(); shard++) {
            passedBy.lazySet(shard, state.reportsPassedBy(shard));
            clashes.lazySet(shard, state.clashes(shard));
        }
    }

    private void checkpoint(final OrderRecords state, final boolean always) {
        if (!dirty && !always) {
            return;
        }
        long start = System.nanoTime();
        Path file = store.write(state);
        dirty = false;
        lastCheckpointNanos = System.nanoTime() - start;
        try {
            lastCheckpointBytes = Files.size(file);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        checkpoints++;
    }

    /// Ready once every shard has been caught up with, and only while none waits (section 10).
    private void readiness() {
        boolean all = true;
        String waits = null;
        for (final ShardReader reader : readers) {
            all &= reader.caughtUp();
            if (reader.waiting() != ShardReader.Waiting.NO) {
                waits = reader.waitingFor();
            }
        }
        waitingFor = waits;
        boolean now = all && waits == null;
        if (now != ready) {
            ready = now;
            if (now) {
                writeReadiness();
            } else {
                removeReadiness();
            }
        }
    }

    private void writeReadiness() {
        Path file = settings.readinessFile();
        OrderRecords state = records;
        if (file == null || state == null) {
            return;
        }
        StringBuilder text = new StringBuilder("READY");
        for (final Map.Entry<Integer, Long> from : state.incomplete().entrySet()) {
            text.append(" incomplete-from-shard-").append(from.getKey()).append("-record-").append(from.getValue());
        }
        try {
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temporary, text.append('\n'), StandardCharsets.US_ASCII);
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException e) {
            LOG.warn("Cannot write the readiness file {}", file, e);
        }
    }

    private void removeReadiness() {
        Path file = settings.readinessFile();
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (final IOException e) {
                LOG.warn("Cannot remove the readiness file {}", file, e);
            }
        }
    }

    /// Runs a reader of the records on the applying thread, between two records, and waits for it.
    ///
    /// @param reader reads the records; it must not keep them
    /// @param timeoutNanos how long to wait for the applying thread
    /// @return whether the reader ran, and did not throw
    public boolean inspect(final Consumer<OrderRecords> reader, final long timeoutNanos) {
        Inspection request = new Inspection(reader, new CountDownLatch(1), new AtomicBoolean());
        if (!thread.isAlive() || !inspection.compareAndSet(null, request)) {
            return false; // the replica does not run, or another reader waits for the applying thread
        }
        try {
            return ran(request, timeoutNanos) && !request.failed.get();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /// Waits for a request to be run. One that the applying thread has not taken in time is taken
    /// back and never runs; one that it has taken is waited for to its end.
    private boolean ran(final Inspection request, final long timeoutNanos) throws InterruptedException {
        return request.done.await(timeoutNanos, TimeUnit.NANOSECONDS)
                || (!inspection.compareAndSet(request, null)
                        && request.done.await(timeoutNanos, TimeUnit.NANOSECONDS));
    }

    /// A reader of the records that waits for the applying thread, and its completion.
    private record Inspection(Consumer<OrderRecords> reader, CountDownLatch done, AtomicBoolean failed) {
    }

    /// T-0543: how many used `ClOrdID`s the replica keeps: those of open orders, and of orders that
    /// closed within the retention.
    ///
    /// @return the count
    public int usedClOrdIds() {
        return usedClOrdIds;
    }

    /// T-0543: how many sessions the replica keeps a state for, counted once for each shard.
    ///
    /// @return the count
    public int sessions() {
        return sessions;
    }

    /// T-0543: the gateways' requests that the replica has answered, whatever the answer.
    ///
    /// @return the count, 0 if the replica answers no gateway
    public long gatewayRequests() {
        ReadBackServer answering = readBackServer;
        return answering == null ? 0L : answering.answered();
    }

    /// Asks for a checkpoint now, whether or not anything was applied since the last one.
    public void checkpointNow() {
        checkpointAsked = true;
    }

    /// T-0584: how many gateways subscribe to the totals.
    ///
    /// @return the count, 0 with no gateway endpoint
    public int totalsSubscribers() {
        TotalsPublisher publisher = totalsPublisher;
        return publisher == null ? 0 : publisher.subscribers();
    }

    /// T-0584: the totals' publications offered since the start.
    ///
    /// @return the count
    public long totalsPublications() {
        TotalsPublisher publisher = totalsPublisher;
        return publisher == null ? 0L : publisher.publications();
    }

    /// Whether the replica is ready: every shard caught up with once, and none waiting.
    ///
    /// @return whether it is ready
    public boolean ready() {
        return ready;
    }

    /// Why the replica stopped reading.
    ///
    /// @return the reason, or `null` while it has not stopped
    public @Nullable String stoppedBecause() {
        return stoppedBecause;
    }

    /// What the replica waits for: a follower that can serve it, or a peer.
    ///
    /// @return the reason, or `null` while it does not wait
    public @Nullable String waitingFor() {
        return waitingFor;
    }

    /// How many checkpoints the replica has written since it started.
    ///
    /// @return the count
    public long checkpoints() {
        return checkpoints;
    }

    /// How long the last checkpoint took to write.
    ///
    /// @return the time in nanoseconds
    public long lastCheckpointNanos() {
        return lastCheckpointNanos;
    }

    /// The size of the last checkpoint.
    ///
    /// @return the size in bytes
    public long lastCheckpointBytes() {
        return lastCheckpointBytes;
    }

    /// How many records are open.
    ///
    /// @return the count, as the applying thread last published it
    public int openRecords() {
        return openRecords;
    }

    /// How many instruments are marked as moved (ADR 055, section 6).
    ///
    /// @return the count
    public int movedInstruments() {
        return movedInstruments;
    }

    /// Whether the replica is incomplete: it started with no checkpoint at a recording that does
    /// not start at its log's first record.
    ///
    /// @return whether it is incomplete
    public boolean incomplete() {
        return incomplete;
    }

    /// How many reports of a shard named an order without a record.
    ///
    /// @param shard the shard
    /// @return the count since the replica started
    public long reportsPassedBy(final int shard) {
        return passedBy.get(shard);
    }

    /// How many orders of a shard had the key or the order id of an open record.
    ///
    /// @param shard the shard
    /// @return the count since the replica started
    public long clashes(final int shard) {
        return clashes.get(shard);
    }

    /// The time, in the shard's log, of the last entry whose record was applied.
    ///
    /// @param shard the shard
    /// @return the entry's timestamp as the matching service saw it, 0 before any
    public long lastEntryTime(final int shard) {
        return entryTimes.get(shard);
    }

    /// T-0617 (ADR 067, section 10): the place of the last record of RFQ's output applied: for gauges.
    ///
    /// @return the place, or `null` before any (or when the replica reads no RFQ)
    public @Nullable Place rfqPlace() {
        OrderRecords state = records;
        return state == null ? null : state.rfqPlace();
    }

    /// T-0617: why the reader of RFQ's output stopped.
    ///
    /// @return the reason, or `null` while it reads (or the replica reads no RFQ)
    public @Nullable String rfqFailure() {
        RfqOutput reading = rfq;
        return reading == null ? null : reading.failure();
    }

    /// The replica's checkpoints.
    ///
    /// @return the store
    public CheckpointStore store() {
        return store;
    }

    /// The member that a shard is read from.
    ///
    /// @param shard the shard
    /// @return the member's id, or -1 while the shard is not read
    public int member(final int shard) {
        return (int) members.get(shard);
    }

    /// How many times the reader of a shard moved to another member.
    ///
    /// @param shard the shard
    /// @return the count
    public long moves(final int shard) {
        return moves.get(shard);
    }

    /// How many of a shard's records wait for their entries.
    ///
    /// @param shard the shard
    /// @return the count
    public int held(final int shard) {
        return (int) held.get(shard);
    }

    /// The place of the last record applied in a shard: for gauges; the applying thread writes it.
    ///
    /// @param shard the shard
    /// @return the place, or `null`
    public @Nullable Place place(final int shard) {
        OrderRecords state = records;
        return state == null ? null : state.place(shard);
    }

    /// Stops the replica: a last checkpoint if anything was applied, then its threads and clients.
    @Override
    public void close() {
        stopping = true;
        try {
            thread.join(TimeUnit.SECONDS.toMillis(30));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        CloseHelper.quietClose(readBackServer);
        CloseHelper.quietClose(totalsPublisher);
        CloseHelper.quietClose(server);
        CloseHelper.quietClose(watch);
        CloseHelper.quietClose(aeron);
        LOG.info("The replica is closed");
    }
}
