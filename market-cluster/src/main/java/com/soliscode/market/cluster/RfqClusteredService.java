/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.List;
import java.util.TreeSet;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.matching.SnapshotBuffer;
import com.soliscode.market.rfq.KeyedRfqTimers;
import com.soliscode.market.rfq.RfqEngine;
import com.soliscode.market.rfq.SessionsCleared;
import com.soliscode.market.transport.codec.sbe.RfqCommandCodec;

/// T-0614 (ADR 066): the RFQ engine of ADR 065 as a shard's service, RFQ's cluster of its own (ADR 054
/// decision 8). The shard numbers each `COMMAND` entry, and the engine applies its [RfqCommand] under that
/// number and the entry's log time; the engine's events are the output's records, with the identity of
/// #511; its deadlines are the cluster's timers, each an entry of the log ([KeyedRfqTimers]); a producer
/// given a new epoch has its sessions cleared ([SessionsCleared]); the snapshot is the engine's state.
///
/// Thread safety: the service thread, as every shard service.
public final class RfqClusteredService extends ShardService {

    /// The snapshot frame's version for the RFQ service; the engine's own state carries its version too.
    static final int SNAPSHOT_VERSION = 1;

    private static final Logger LOG = LoggerFactory.getLogger(RfqClusteredService.class);
    private static final long NANOS_PER_MILLI = 1_000_000L;
    /// The furthest cluster time a timer is armed at, in ms: a quarter of what nanoseconds since the epoch hold.
    static final long FAR_AHEAD_MS = Long.MAX_VALUE / 4 / NANOS_PER_MILLI;

    /// How the service builds its engine: given the journal its events go to (the output) and the
    /// timers its deadlines go to (the cluster's).
    @FunctionalInterface
    public interface EngineFactory {

        /// Builds an engine, not yet given any command.
        ///
        /// @param journal where its events go
        /// @param timers where its deadlines go
        /// @return the engine
        RfqEngine create(RfqEventJournal journal, KeyedRfqTimers timers);
    }

    private final EngineFactory factory;
    /// T-0614 (ADR 066, sections 1 and 5): the venue clock's mapping, from the last start command: its venue time
    /// (ms) at its anchor, the anchor's real time (ms), and its rate. Before any start command, the real time.
    private long venueAtAnchorMs;
    private long anchorRealMs;
    private double rate = 1.0d;
    /// The last venue time an entry was applied at: within one mapping the venue's time never goes back.
    private long lastVenueMs;
    /// The producers given a new epoch whose start command has not come yet: their sessions are cleared then, as
    /// that command's restart mode says, so that the mode is the log's.
    private final TreeSet<Integer> pendingClears = new TreeSet<>();
    private @Nullable RfqEngine engine;
    private @Nullable KeyedRfqTimers timers;
    /// While a snapshot is restored, the engine's timers are the consensus module's, restored from its own
    /// snapshot: nothing is scheduled or cancelled.
    private boolean restoring;
    private long refusedCommands;

    /// Creates the service.
    ///
    /// @param factoryArg builds the engine
    /// @param outputChannelArg the output stream's channel
    /// @param outputDestinationsArg the consumers' endpoints of a manual multi-destination channel
    /// @param outputStreamIdArg its stream id
    /// @param outputRingCapacity how many records each member keeps for replay; a power of two
    public RfqClusteredService(final EngineFactory factoryArg, final String outputChannelArg,
            final List<String> outputDestinationsArg, final int outputStreamIdArg, final int outputRingCapacity) {
        super(outputChannelArg, outputDestinationsArg, outputStreamIdArg, outputRingCapacity,
                new RfqEventWriter());
        this.factory = factoryArg;
        shard(RfqProtocol.SHARD);
    }

    /// The engine; for tests and the member's gauges.
    ///
    /// @return the engine
    public RfqEngine engine() {
        RfqEngine built = engine;
        if (built == null) {
            throw new IllegalStateException("The RFQ service has not started");
        }
        return built;
    }

    /// The commands refused because the codec could not read them, or a client sent a kind only the
    /// service makes.
    ///
    /// @return the count
    public long refusedCommands() {
        return refusedCommands;
    }

    @Override
    protected String serviceName() {
        return "RFQ service";
    }

    @Override
    protected boolean wholeServiceEntry(final int kind, final DirectBuffer buffer, final int offset,
            final int length) {
        // A command's body is read by the codec, which checks it; a kind the service does not know is
        // whole, and is passed over by applyServiceUnnumbered, as matching's.
        return kind != ClusterProtocol.COMMAND
                || length > ClusterProtocol.HEADER_LENGTH + RfqCommandCodec.PREFIX_LENGTH;
    }

    @Override
    protected boolean isServiceNumbered(final int kind) {
        return kind == ClusterProtocol.COMMAND;
    }

    @Override
    protected int applyServiceRequest(final int kind, final DirectBuffer buffer, final int body,
            final int bodyLength) {
        RfqCommand command;
        try {
            command = new RfqCommandCodec().decode(buffer, body, bodyLength);
        } catch (final RuntimeException e) {
            return refuse("its body could not be read: " + e.getMessage());
        }
        if (command.commandType() == RfqCommandType.SESSIONS_CLEARED.wireValue()) {
            return refuse("a client may not send SESSIONS_CLEARED");
        }
        if (command.commandType() == RfqCommandType.VENUE_RESTARTED.wireValue()) {
            return start(command);
        }
        if (command.commandType() == RfqCommandType.EOD_CUT.wireValue() && !takeVenueCommand(command.rfqId())) {
            return ClusterProtocol.APPLIED;
        }
        engine().applyLogged(commandNumber(), venueMs(logTime()), command);
        return ClusterProtocol.APPLIED;
    }

    /// ADR 067 (T-0617, section 6): a day cut is a venue command with an id (its `rfqId`), admitted by its
    /// producer's mark (ADR 061): a repeat, at or below the mark, is passed over and writes nothing; one admitted
    /// is reported by a journal-only [RfqEvent#VENUE_COMMAND_TAKEN] record under the command's number, before the
    /// engine applies it. Id 0 (none: Topology A, the admin process) is never passed over, and reports nothing.
    ///
    /// @param venueCommandId the command's venue id, 0 for none
    /// @return `false` if the command is passed over
    private boolean takeVenueCommand(final long venueCommandId) {
        if (!admitVenueCommand(venueCommandId)) {
            LOG.debug("RFQ venue command {} passed over at command {}: at or below its producer's mark",
                    venueCommandId, commandNumber());
            return false;
        }
        if (venueCommandId != 0L) {
            output().send(new VenueCommandTaken(venueCommandId));
        }
        return true;
    }

    /// A gateway's start command (ADR 066, sections 1 and 5): it carries the venue clock's mapping (the venue time at
    /// the mapping's anchor in [RfqCommand#bidPrice], the anchor's real time in [RfqCommand#askPrice], both epoch
    /// ms, and the rate's raw double bits in [RfqCommand#quantity]), which the log's time is read through from
    /// now on (the timers held are armed again for it); and if its producer was given a new epoch, that producer's
    /// sessions are cleared first, as its restart mode says. Then the engine applies the run's settings.
    private int start(final RfqCommand command) {
        long venueAt = command.bidPrice();
        long anchor = command.askPrice();
        double newRate = Double.longBitsToDouble(command.quantity());
        if (isMapping(anchor, newRate)) {
            venueAtAnchorMs = venueAt;
            anchorRealMs = anchor;
            rate = newRate;
            // A new mapping may take the venue's time back (a clock moved back, or a run on an earlier date, as a
            // venue's restart could on master): from it on, time is the new mapping's, never going back within it,
            // and the timers held fall at the cluster times their deadlines map to now.
            lastVenueMs = Long.MIN_VALUE;
            timers().rearmAll();
        }
        long at = venueMs(logTime());
        int producer = producerOf(command.sessionId());
        if (pendingClears.remove(producer)) {
            engine().applyLogged(commandNumber(), at, SessionsCleared.of(producer, clearMode(command.runSettings())));
        }
        engine().applyLogged(commandNumber(), at, command);
        return ClusterProtocol.APPLIED;
    }

    /// Whether a start command carries a venue clock's mapping: an anchor, and a rate of 0 or more that is a number.
    ///
    /// @param anchorRealMs the anchor's real time, 0 for none
    /// @param rate the rate
    /// @return whether it is a mapping
    static boolean isMapping(final long anchorRealMs, final double rate) {
        return anchorRealMs > 0L && rate >= 0d && rate < Double.POSITIVE_INFINITY;
    }

    /// How a producer's sessions are cleared at its start command: `REBUILD` as its run's settings say, else `END`.
    ///
    /// @param settings the start command's run settings, or `null`
    /// @return [SessionsCleared#END] or [SessionsCleared#REBUILD]
    static int clearMode(final @Nullable RfqRunSettings settings) {
        return settings != null && settings.restartMode() == RfqRunSettings.RESTART_REBUILD
                ? SessionsCleared.REBUILD : SessionsCleared.END;
    }

    /// The venue time of a log time (nanoseconds), never before the last one applied.
    private long venueMs(final long logNanos) {
        long realMs = logNanos / NANOS_PER_MILLI;
        long mapped = anchorRealMs == 0L ? realMs
                : venueAtAnchorMs + (long) ((realMs - anchorRealMs) * rate);
        lastVenueMs = Math.max(lastVenueMs, mapped);
        return lastVenueMs;
    }

    /// The cluster time (nanoseconds) at which the venue clock reaches a venue time; far ahead while it is stopped.
    private long clusterNanos(final long venueMs) {
        return clusterNanos(venueMs, venueAtAnchorMs, anchorRealMs, rate);
    }

    /// The cluster time (nanoseconds) at which a mapping's venue clock reaches a venue time: the venue time itself
    /// with no mapping; [#FAR_AHEAD_MS] for a stopped clock or a deadline past what the cluster's time holds.
    ///
    /// @param venueMs the venue time, epoch ms
    /// @param venueAtAnchorMs the mapping's venue time at its anchor
    /// @param anchorRealMs the anchor's real time, 0 for no mapping
    /// @param rate the mapping's rate
    /// @return the cluster time, epoch nanoseconds
    static long clusterNanos(final long venueMs, final long venueAtAnchorMs, final long anchorRealMs,
            final double rate) {
        if (anchorRealMs == 0L) {
            return venueMs * NANOS_PER_MILLI;
        }
        double realMs = anchorRealMs + Math.ceil((venueMs - venueAtAnchorMs) / rate);
        if (rate <= 0d || realMs >= FAR_AHEAD_MS) {
            return FAR_AHEAD_MS * NANOS_PER_MILLI;
        }
        return ((long) Math.max(0d, realMs)) * NANOS_PER_MILLI;
    }

    /// A session's producer: `(producer << 16) | local` on a matching cluster; off one, a session has none and
    /// is gateway 1's.
    private static int producerOf(final int session) {
        int producer = session >>> 16;
        return producer == 0 ? 1 : producer;
    }

    private int refuse(final String why) {
        refusedCommands++;
        LOG.warn("RFQ service: command {} refused: {}", commandNumber(), why);
        return ClusterProtocol.REFUSED;
    }

    @Override
    protected boolean applyServiceUnnumbered(final int kind, final DirectBuffer buffer, final int offset,
            final int length, final long position) {
        return false;
    }

    @Override
    protected void applyServiceTimer(final long correlationId, final long number, final long timestamp) {
        RfqCommand expiry = timers().timerFired(correlationId);
        if (expiry != null) {
            engine().applyLogged(number, venueMs(timestamp), expiry);
        }
    }

    @Override
    protected void onEpochOpened(final int producer, final long number, final long timestamp) {
        // ADR 066, section 5: cleared when the producer's start command comes, under its restart mode.
        pendingClears.add(producer);
    }

    @Override
    protected void createService() {
        KeyedRfqTimers built = new KeyedRfqTimers(new KeyedRfqTimers.TimerPort() {
            @Override
            public void schedule(final long correlationId, final long deadlineMs) {
                if (!restoring) {
                    scheduleTimer(correlationId, clusterNanos(deadlineMs));
                }
            }

            @Override
            public void cancel(final long correlationId) {
                if (!restoring) {
                    cancelTimer(correlationId);
                }
            }
        });
        this.timers = built;
        this.engine = factory.create(new OutputJournal(), built);
    }

    @Override
    protected void startService() {
        // Nothing to start: the engine has no threads on a cluster.
    }

    @Override
    protected void writeServiceSettings(final SnapshotBuffer out) {
        // The run's settings are the engine's state; the clock's mapping and the pending clears are the service's.
        out.putLong(venueAtAnchorMs).putLong(anchorRealMs).putLong(Double.doubleToRawLongBits(rate))
                .putLong(lastVenueMs).putInt(pendingClears.size());
        for (final int producer : pendingClears) {
            out.putInt(producer);
        }
    }

    @Override
    protected void readServiceSettings(final SnapshotBuffer in) {
        venueAtAnchorMs = in.getLong();
        anchorRealMs = in.getLong();
        rate = Double.longBitsToDouble(in.getLong());
        lastVenueMs = in.getLong();
        pendingClears.clear();
        int n = in.getInt();
        for (int i = 0; i < n; i++) {
            pendingClears.add(in.getInt());
        }
    }

    @Override
    protected void writeServiceState(final SnapshotBuffer out) {
        byte[] state = engine().snapshot();
        out.putInt(state.length);
        out.putBytes(state);
    }

    @Override
    protected void readServiceState(final SnapshotBuffer in, final byte[] bytes) {
        byte[] state = new byte[in.getInt()];
        in.getBytes(state);
        restoring = true;
        try {
            engine().restore(state);
        } finally {
            restoring = false;
        }
    }

    @Override
    protected int snapshotVersion() {
        return SNAPSHOT_VERSION;
    }

    @Override
    protected byte[] canonicalState() {
        return engine().stateDigest();
    }

    @Override
    protected RfqClusteredService detachedCopy() {
        return new RfqClusteredService(factory, outputChannel(), outputDestinations(), outputStreamId(),
                ringCapacity());
    }

    @Override
    protected RecordShape recordShape() {
        return RfqProtocol.SHAPE;
    }

    @Override
    protected int maxRequestLength() {
        return RfqProtocol.MAX_REQUEST_LENGTH;
    }

    private KeyedRfqTimers timers() {
        KeyedRfqTimers built = timers;
        if (built == null) {
            throw new IllegalStateException("The RFQ service has not started");
        }
        return built;
    }

    /// ADR 067 (T-0617, section 6): the journal-only record of a venue command admitted, its id in [#tradeId];
    /// never sent to a client (target and participant 0).
    ///
    /// @param tradeId the venue command's id
    record VenueCommandTaken(long tradeId) implements RfqEvent {
        @Override public int eventType() { return RfqEvent.VENUE_COMMAND_TAKEN; }
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public long rfqId() { return 0L; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return 0; }
        @Override public int side() { return 0; }
        @Override public long price() { return 0L; }
        @Override public long quantity() { return 0L; }
    }

    /// The engine's journal on a cluster: its events are the output's records. Nothing reads it back here:
    /// a gateway reads the output's recording.
    private final class OutputJournal implements RfqEventJournal {

        @Override
        public long append(final RfqEvent event) {
            output().send(event);
            return output().eventNumber();
        }

        @Override
        public RfqEventReader readerAfter(final long position) {
            throw new UnsupportedOperationException("The RFQ service's journal is its output: read its recording");
        }
    }
}
