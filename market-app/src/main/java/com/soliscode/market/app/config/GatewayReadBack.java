/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.ReadBackProtocol.Answer;
import com.soliscode.market.aggregation.ReadBackProtocol.Heading;
import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.State;
import com.soliscode.market.aggregation.ReadBackProtocol.Status;
import com.soliscode.market.aggregation.ReadBackProtocol.TailReport;

/// T-0513 (ADR 056, section 4) — a gateway reads its state back, at every start and at a takeover.
/// A start and a takeover are the same steps: a gateway that starts on its own host takes over
/// from itself.
///
///   1. **Choose a replica.** Each replica is asked whether it is ready and complete, and the first
///      that is, is taken. With none, the gateway asks again every few seconds: nothing has been
///      fenced yet, and it never starts with nothing.
///   2. **Open an epoch in each shard,** which fences the gateway before, and keep every event of
///      each shard's output after its fence record, unapplied.
///   3. **Ask the replica for the state as of the fence,** naming each shard's fence record by its
///      identity. The replica answers once it has applied that very record in every shard.
///   4. **Build the state from the answer** ([Installer]).
///   5. **Release the kept events that are after the answer's place,** and go on with the stream.
///
/// If more events arrive in a shard than may be kept, or the leader cannot fill a hole in what is
/// kept, what was built is dropped and the steps start again from 3, with the same epoch: the
/// events are then kept from the shard's next record, and the replica is asked once it has
/// applied the one before.
///
/// The acceptor is bound only after [#run] has returned.
///
/// Thread safety: [#run] is called once, on the thread that starts the gateway or takes over. The
/// thread that polls the shards' transports (the outbound poller's) must be running.
public final class GatewayReadBack {

    /// One shard's output, as the read-back uses it ([com.soliscode.market.cluster.ClusterSessionTransport]).
    interface Shard {

        /// Opens this producer's epoch in the shard, which fences every earlier process of it.
        ///
        /// @param timeoutNanos how long to wait for the shard's answer
        void openEpoch(long timeoutNanos);

        /// {@return the number of this producer's fence record}
        long fenceRecord();

        /// {@return the log incarnation of this producer's fence record}
        long fenceIncarnation();

        /// Keeps every event after a record.
        ///
        /// @param afterRecord the record
        void holdFrom(long afterRecord);

        /// Keeps every event from the next record that arrives, dropping what was kept.
        void holdFromNextRecord();

        /// {@return the record after which every event is kept, or -1 while it is not known}
        long heldAfter();

        /// {@return whether what was kept is no longer whole}
        boolean heldLost();

        /// Gives the consumer the kept events after a place, and then the stream.
        ///
        /// @param place the last record that the state already holds
        void release(long place);

        /// {@return whether the shard's output is still held}
        boolean holding();
    }

    /// A replica, as the read-back asks it ([com.soliscode.market.aggregation.ReadBackClient]).
    interface Replica extends AutoCloseable {

        /// {@return the replica's heading}
        Answer<Heading> heading();

        /// The state of a producer as of its fence records.
        ///
        /// @param producerId the producer
        /// @param fences each shard's fence record
        /// @return the answer
        Answer<State> state(int producerId, List<RecordId> fences);

        /// A session's report tail, up to a place in each shard.
        ///
        /// @param senderCompId the session's `SenderCompID`
        /// @param places the asker's place in each shard
        /// @param timeoutNanos how long this one request may take
        /// @return the answer
        Answer<List<TailReport>> tail(String senderCompId, List<RecordId> places, long timeoutNanos);

        @Override
        void close();
    }

    /// Opens a connection to a replica's endpoint for gateways.
    @FunctionalInterface
    interface ReplicaConnector {

        /// Connects.
        ///
        /// @param endpoint the replica's endpoint (`host:port`)
        /// @return the replica
        Replica connect(String endpoint);
    }

    /// What builds the gateway's state from an answer, and drops it again.
    interface Installer {

        /// Drops everything that an earlier answer built.
        void reset();

        /// Builds the state from an answer.
        ///
        /// @param state the answer
        /// @param fences each shard's fence record
        void install(State state, List<RecordId> fences);

        /// The state is built and the shards' output is released: the gateway may serve.
        void done();
    }

    /// What a read-back did, for the log and for an operator.
    ///
    /// @param replica the endpoint of the replica that answered
    /// @param fences each shard's fence record
    /// @param places the place of the state in each shard
    /// @param orders the open orders built
    /// @param usedClOrdIds the used `ClOrdID`s in the answer
    /// @param attempts how often the state was asked for and built
    /// @param millis how long the read-back took, from its first step
    public record Result(String replica, List<RecordId> fences, List<RecordId> places, int orders, int usedClOrdIds,
            int attempts, long millis) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(GatewayReadBack.class);
    private static final long EPOCH_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long SAY_EVERY_NANOS = TimeUnit.SECONDS.toNanos(10);
    /// A replica reads a shard's recording a moment behind the shard: a tail that is asked as of
    /// the gateway's own place is asked again this soon while the replica is behind it.
    private static final long TAIL_PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(2);
    /// How often one replica is asked for a tail while it is behind, before another is asked.
    private static final int BEHIND_TRIES = 500;

    private final List<Shard> shards;
    private final List<String> endpoints;
    private final ReplicaConnector connector;
    private final Installer installer;
    private final int producerId;
    private final boolean allowIncomplete;
    private final long pauseNanos;
    private final long changeReplicaNanos;
    private final BooleanSupplier stopping;
    private final LongSupplier nanoTime;
    private volatile @Nullable Result result;
    private volatile BooleanSupplier beforeEpochs = () -> true;
    private volatile @Nullable Replica chosen;
    private volatile String chosenEndpoint = "";
    private volatile List<RecordId> fences = List.of();
    private final List<Runnable> closing = new ArrayList<>();
    /// The connection to a replica of each thread that fetches tails.
    private final Map<Thread, Replica> tailReplicas = new ConcurrentHashMap<>();
    /// Which endpoint each of those connections is to, and which one tails are asked of now.
    private final Map<Thread, Integer> tailEndpoints = new ConcurrentHashMap<>();
    private final AtomicInteger tailEndpoint = new AtomicInteger();
    private int next;

    /// Creates the read-back.
    ///
    /// @param shardsArg each shard's output, by shard index
    /// @param endpointsArg every replica's endpoint for gateways (`market.session.read-back.replicas`)
    /// @param connectorArg connects to a replica
    /// @param installerArg builds the gateway's state
    /// @param producerIdArg this gateway's producer id
    /// @param allowIncompleteArg whether an incomplete replica may be read
    ///        (`market.session.read-back.allow-incomplete`)
    /// @param pause how long to wait before a replica is asked again
    /// @param changeReplica how long one replica is asked for a state before another is chosen
    /// @param stoppingArg whether the process is stopping: the read-back then gives up
    public GatewayReadBack(final List<Shard> shardsArg, final List<String> endpointsArg,
            final ReplicaConnector connectorArg, final Installer installerArg, final int producerIdArg,
            final boolean allowIncompleteArg, final Duration pause, final Duration changeReplica,
            final BooleanSupplier stoppingArg) {
        this(shardsArg, endpointsArg, connectorArg, installerArg, producerIdArg, allowIncompleteArg, pause,
                changeReplica, stoppingArg, System::nanoTime);
    }

    GatewayReadBack(final List<Shard> shardsArg, final List<String> endpointsArg,
            final ReplicaConnector connectorArg, final Installer installerArg, final int producerIdArg,
            final boolean allowIncompleteArg, final Duration pause, final Duration changeReplica,
            final BooleanSupplier stoppingArg, final LongSupplier nanoTimeArg) {
        if (endpointsArg.isEmpty()) {
            throw new IllegalStateException("a gateway on a matching cluster reads its state back from an "
                    + "aggregation replica: market.session.read-back.replicas names none");
        }
        this.shards = List.copyOf(shardsArg);
        this.endpoints = List.copyOf(endpointsArg);
        this.connector = connectorArg;
        this.installer = installerArg;
        this.producerId = producerIdArg;
        this.allowIncomplete = allowIncompleteArg;
        this.pauseNanos = pause.toNanos();
        this.changeReplicaNanos = changeReplica.toNanos();
        this.stopping = stoppingArg;
        this.nanoTime = nanoTimeArg;
    }

    /// Reads the state back, once: a second call returns the first one's result.
    ///
    /// @return what was read
    /// @throws IllegalStateException if the process is stopping, if a shard gives no epoch, or if
    ///         the output of one shard was lost after another's was released
    public synchronized Result run() {
        Result done = result;
        if (done != null) {
            return done;
        }
        long started = nanoTime.getAsLong();
        choose();
        // T-0522 (ADR 057, section 6): the binding is read again, from etcd, before any epoch is
        // opened. Nothing is opened or bound yet, so a process that is no longer named waits again.
        if (!beforeEpochs.getAsBoolean()) {
            throw new NotNamed("the session binding no longer names this host: no epoch opened");
        }
        List<RecordId> opened = new ArrayList<>();
        for (int shard = 0; shard < shards.size(); shard++) {
            Shard output = shards.get(shard);
            output.openEpoch(EPOCH_TIMEOUT_NANOS);
            output.holdFrom(output.fenceRecord());
            opened.add(new RecordId(output.fenceIncarnation(), output.fenceRecord()));
            LOG.info("Read-back: shard {} gave its epoch; this gateway's fence record is {} of incarnation {}", shard,
                    output.fenceRecord(), Long.toHexString(output.fenceIncarnation()));
        }
        fences = List.copyOf(opened);
        int attempts = 0;
        while (true) {
            attempts++;
            holdAgainWhereLost();
            State state = stateFrom();
            installer.reset();
            installer.install(state, fences);
            if (release(state.heading().places())) {
                installer.done();
                done = new Result(chosenEndpoint, fences, state.heading().places(), state.orders().size(),
                        state.used().size(), attempts, (nanoTime.getAsLong() - started) / 1_000_000L);
                result = done;
                LOG.info("Read-back done: {}", done);
                return done;
            }
            LOG.warn("Read-back: a shard's kept output was lost while the state was built; reading back again");
        }
    }

    /// T-0522 (ADR 057, section 6): sets what is checked after a replica is chosen and before any
    /// epoch is opened: that the gateway's binding still names this host (read from etcd itself).
    ///
    /// @param check returns whether the read-back may go on
    public void checkBeforeEpochs(final BooleanSupplier check) {
        this.beforeEpochs = check;
    }

    /// T-0522: the read-back stopped before it opened any epoch, because the binding no longer names
    /// this host. It may run again.
    public static final class NotNamed extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        /// Creates the exception.
        ///
        /// @param message why
        public NotNamed(final String message) {
            super(message);
        }
    }

    /// What the read-back did, once it is done.
    ///
    /// @return the result, or `null` before
    public @Nullable Result result() {
        return result;
    }

    /// A session's report tail from a replica (section 5): asked for at a Logon, on a thread of the
    /// caller's. Several threads may ask at once: each has a connection of its own, to the replica
    /// that the read-back chose first, and to the next one when that does not answer.
    ///
    /// @param senderCompId the session's `SenderCompID`
    /// @param places the gateway's place in each shard
    /// @param deadlineNanos when to give up, as a value of this read-back's clock
    /// @return the tail's reports, or `null` if no replica answered in time
    public @Nullable List<TailReport> tail(final String senderCompId, final List<RecordId> places,
            final long deadlineNanos) {
        int asked = 0;
        while (nanoTime.getAsLong() - deadlineNanos < 0 && !stopping.getAsBoolean()) {
            Thread thread = Thread.currentThread();
            Replica replica = tailReplicas.get(thread);
            int endpoint = tailEndpoint.get();
            if (replica == null || tailEndpoints.getOrDefault(thread, -1) != endpoint) {
                if (replica != null) {
                    replica.close(); // another thread found that replica silent
                }
                replica = connector.connect(endpoints.get(Math.floorMod(endpoint, endpoints.size())));
                tailReplicas.put(thread, replica);
                tailEndpoints.put(thread, endpoint);
            }
            // With another replica to ask, one request gets half of what is left: a replica that
            // is silent does not use up the Logon's time before the next one is asked.
            long left = deadlineNanos - nanoTime.getAsLong();
            long request = Math.max(TAIL_PAUSE_NANOS, endpoints.size() > 1 ? left / 2 : left);
            Answer<List<TailReport>> answer = replica.tail(senderCompId, places, request);
            if (answer.status() == Status.OK && answer.value() != null) {
                return answer.value();
            }
            if (answer.status() != Status.BEHIND || ++asked % BEHIND_TRIES == 0) {
                // Another replica may answer: this one is gone, or stays behind. Every thread asks
                // the next one from here on, the Logons that come after too.
                tailEndpoint.compareAndSet(endpoint, endpoint + 1);
            }
            LockSupport.parkNanos(Math.min(pauseNanos, TAIL_PAUSE_NANOS));
        }
        return null;
    }

    /// Whether a state with this heading may be installed: its replica is ready, and complete
    /// unless an incomplete one is allowed.
    private boolean usable(final Heading heading) {
        return heading.ready() && (!heading.incomplete() || allowIncomplete);
    }

    /// Each shard's fence record of this gateway, once the epochs are open.
    ///
    /// @return the fence records, by shard index; empty before
    public List<RecordId> fences() {
        return fences;
    }

    /// Adds what is run when the read-back is closed.
    ///
    /// @param action the action
    public synchronized void onClose(final Runnable action) {
        closing.add(action);
    }

    /// Closes the connection to the replica, and runs what [#onClose] added.
    public synchronized void close() {
        Replica replica = chosen;
        if (replica != null) {
            replica.close();
            chosen = null;
        }
        for (final Runnable action : closing) {
            action.run();
        }
        closing.clear();
        tailReplicas.values().forEach(Replica::close);
        tailReplicas.clear();
    }

    /// Step 1: the first replica that is ready, and complete unless an incomplete one is allowed.
    private void choose() {
        long said = nanoTime.getAsLong() - SAY_EVERY_NANOS;
        while (true) {
            for (int i = 0; i < endpoints.size(); i++) {
                String endpoint = endpoints.get(Math.floorMod(next++, endpoints.size()));
                requireRunning();
                Replica replica = connector.connect(endpoint);
                Answer<Heading> answer = replica.heading();
                Heading heading = answer.value();
                if (answer.status() == Status.OK && heading != null && heading.ready()
                        && (!heading.incomplete() || allowIncomplete)) {
                    if (heading.incomplete()) {
                        LOG.warn("Read-back: replica {} is incomplete, and is read because "
                                + "market.session.read-back.allow-incomplete is set: orders from before its first "
                                + "record are not read back", endpoint);
                    }
                    chosen = replica;
                    chosenEndpoint = endpoint;
                    tailEndpoint.set(Math.max(0, endpoints.indexOf(endpoint))); // tails are asked of it first
                    LOG.info("Read-back: replica {} is chosen", endpoint);
                    return;
                }
                replica.close();
                if (nanoTime.getAsLong() - said >= SAY_EVERY_NANOS) {
                    LOG.warn("Read-back: replica {} cannot be read ({}{}); this gateway does not start with "
                            + "nothing, and asks again", endpoint, answer.status(), heading == null ? ""
                                    : heading.ready() ? ", incomplete" : ", not ready");
                }
            }
            if (nanoTime.getAsLong() - said >= SAY_EVERY_NANOS) {
                said = nanoTime.getAsLong();
            }
            LockSupport.parkNanos(pauseNanos);
        }
    }

    /// Step 3: the state as of the fence, from a replica that has applied everything up to where
    /// each shard's kept events start.
    private State stateFrom() {
        long since = nanoTime.getAsLong();
        while (true) {
            requireRunning();
            Replica replica = chosen;
            if (replica == null) {
                choose();
                since = nanoTime.getAsLong();
                continue;
            }
            holdAgainWhereLost();
            Answer<State> answer = heldKnown() ? replica.state(producerId, fences)
                    : new Answer<>(Status.BEHIND, null);
            State state = answer.value();
            // The replica may have become unready or incomplete since it was chosen: the state's
            // own heading says what the state is.
            boolean usable = state == null || usable(state.heading());
            if (answer.status() == Status.OK && state != null && usable && covers(state.heading().places())) {
                return state;
            }
            boolean waits = usable && (answer.status() == Status.OK || answer.status() == Status.NOT_AT_FENCE
                    || answer.status() == Status.BEHIND);
            if (!waits || nanoTime.getAsLong() - since > changeReplicaNanos) {
                LOG.warn("Read-back: replica {} gave no state as of the fence ({}); another is chosen",
                        chosenEndpoint, answer.status());
                replica.close();
                chosen = null;
                continue;
            }
            LockSupport.parkNanos(pauseNanos);
        }
    }

    /// Whether each shard's kept events start at or before the state's place there.
    private boolean covers(final List<RecordId> places) {
        if (places.size() != shards.size()) {
            return false;
        }
        for (int shard = 0; shard < shards.size(); shard++) {
            Shard output = shards.get(shard);
            long after = output.heldAfter();
            if (output.heldLost() || after < 0 || places.get(shard).recordNumber() < after) {
                return false;
            }
        }
        return true;
    }

    private boolean heldKnown() {
        for (final Shard output : shards) {
            if (output.heldAfter() < 0) {
                return false;
            }
        }
        return true;
    }

    private void holdAgainWhereLost() {
        for (int shard = 0; shard < shards.size(); shard++) {
            Shard output = shards.get(shard);
            if (output.holding() && output.heldLost()) {
                LOG.warn("Read-back: shard {}'s kept output is lost (more events than may be kept, or a hole that "
                        + "the leader cannot fill); it is kept again from the shard's next record", shard);
                output.holdFromNextRecord();
                while (output.heldLost()) {
                    requireRunning();
                    LockSupport.parkNanos(pauseNanos);
                }
            }
        }
    }

    /// Step 5. Returns `false`, with nothing released, if a shard's kept output was lost meanwhile.
    private boolean release(final List<RecordId> places) {
        for (int shard = 0; shard < shards.size(); shard++) {
            Shard output = shards.get(shard);
            output.release(places.get(shard).recordNumber());
            while (output.holding() && !output.heldLost()) {
                requireRunning();
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100));
            }
            if (output.holding()) {
                if (shard > 0) {
                    throw new IllegalStateException("read-back: shard " + shard + "'s kept output was lost after "
                            + "another shard's was released: this gateway cannot serve, and must start again");
                }
                return false;
            }
        }
        return true;
    }

    private void requireRunning() {
        if (stopping.getAsBoolean()) {
            throw new IllegalStateException("read-back: the process is stopping");
        }
    }
}
