/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;
import java.util.List;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.ControlAck;
import com.soliscode.market.matching.DayState;
import com.soliscode.market.matching.InstrumentBookSnapshots;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.matching.MatchingClock;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.matching.SnapshotBuffer;
import com.soliscode.market.matching.VenueSnapshots;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.sbe.generated.MatchingCommandEncoder;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// ADR 041 — the matching engine of one shard as an Aeron Cluster service, run identically on
/// every member. T-0616: the shard's protocol (producers and epochs, command numbers, the log
/// incarnation, the output stream, the snapshot's frame) is [ShardService]'s; this class is what is
/// matching's own.
///
/// A new [ClusterProtocol#COMMAND] is dispatched to the instruments with the log timestamp as the
/// [MatchingClock]'s time. Its events go to the shard's [OutputStream], SBE-encoded with the
/// command's ClOrdID echoed ([MatchingEventWriter]).
///
/// The snapshot (version [#SNAPSHOT_VERSION]) holds, beside the shard's frame, the collar
/// configuration (the service's settings), the migrations in progress and the venue snapshot
/// ([VenueSnapshots]).
///
/// **Past the fill id's range** ([MatchingProtocol#FILL_ID_COMMAND_LIMIT], T-0511) nothing reaches
/// the matching engine, so no fill id repeats: an order, a cancel or a replace is answered with a
/// reject or a refusal built here, any other command is acknowledged
/// [ClusterProtocol#EXHAUSTED], and a move into the shard goes on (its replay is muted).
///
/// **Market data** (T-0266): the processors write their market data to the output stream too
/// ([MarketDataOutput]), and a [ClusterProtocol#BOOK_REFRESH] writes every book and trading state of
/// the shard, for a market-data process that has just started.
///
/// **Migration** (ADR 041, "Migration"): as the source of a move, the service copies the
/// instrument at `MIGRATE_BEGIN` ([InstrumentBookSnapshots]) onto its output stream, then writes a
/// tap record for every command that changes the instrument, until `MIGRATE_FENCE` retires it. As
/// the target, it restores the copy as a shadow, applies the source's tapped commands to it alone,
/// with the source's log timestamps and its output muted, and makes it its own at
/// `MIGRATE_ACTIVATE`. Every step is a command in the shard's log, so every member takes it at the
/// same point.
///
/// Thread safety: Aeron calls every method on the service thread. [#stateDigest] and
/// [#serviceThreadId] may be read from any thread.
public final class MatchingClusteredService extends ShardService {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingClusteredService.class);
    /// T-0522 (ADR 057): 7, with each book entry's and indexed fill's session (venue snapshot 4).
    /// T-0588 (ADR 060): 8, with each producer's highest lease token.
    /// T-0523 (ADR 061): 9 adds the venue marks after the producer marks (and the venue snapshot's day
    /// state, version 5).
    private static final int SNAPSHOT_VERSION = 10; // T-0606: an order state's ClOrdID and flags
    /// T-0511: the command number at which the member warns that the fill id's range runs out.
    private static final long COMMAND_RANGE_WARNING = MatchingProtocol.FILL_ID_COMMAND_LIMIT / 10 * 9;
    private static final int CLORDID_OFFSET = MatchingCommandEncoder.clOrdIdEncodingOffset();
    /// The longest payload of a migration record after its two numbers: a copy's chunk and its two
    /// ints, or a tapped command.
    private static final int MIGRATION_SCRATCH = Math.max(ClusterProtocol.MIG_CHUNK + 8,
            MatchingProtocol.COMMAND_LENGTH);

    private final MatchingVenue.Factory venueFactory;
    /// T-0616: the factory of the detached copy's venue, for the recorder's gap filler; `null` for none.
    private MatchingVenue.@Nullable Factory replicaFactory;
    private final MatchingEventWriter events;
    /// T-0523: the echo of a venue-wide state change, reused.
    private final MutableMatchingEvent stateAck = new MutableMatchingEvent();
    private final SbeCodec codec = new SbeCodec();
    /// The command of the entry being applied. T-0520: the command alone, never a client block.
    private final ByteBuffer commandBuffer = BufferUtil.allocateDirectAligned(256, 64);
    private final UnsafeBuffer commandView = new UnsafeBuffer(commandBuffer);
    private final MatchingClock clock = this::logTime;
    /// T-0511: the answer to an order, a cancel or a replace past the fill id's range.
    private final MutableMatchingEvent exhaustedEvent = new MutableMatchingEvent();
    /// T-0587: the acknowledgement of a kill switch, release or breach level, reused.
    private final ControlAck controlAck = new ControlAck();

    private @Nullable MatchingVenue venue;
    private boolean collarSet;
    private int collarProtection;
    private int collarWidthBps;
    private int collarReference;
    private boolean exhaustedLogged;
    private boolean rangeWarned;
    /// Source: the instruments being copied out, and the last command tapped for each (`[0]`).
    private final Int2ObjectHashMap<long[]> tapped = new Int2ObjectHashMap<>();
    /// Target: the instruments arriving.
    private final Int2ObjectHashMap<Arrival> arrivals = new Int2ObjectHashMap<>();
    private final UnsafeBuffer migrationScratch = new UnsafeBuffer(new byte[16 + MIGRATION_SCRATCH]);
    private @Nullable InstrumentBookSnapshots bookSnapshots;

    /// Creates the service.
    ///
    /// @param venueFactoryArg builds the member's venue
    /// @param outputChannelArg the output stream's channel (published by the leader)
    /// @param outputStreamIdArg its stream id
    /// @param outputRingCapacity how many events each member keeps for replay; a power of two
    public MatchingClusteredService(final MatchingVenue.Factory venueFactoryArg, final String outputChannelArg,
            final int outputStreamIdArg, final int outputRingCapacity) {
        this(venueFactoryArg, outputChannelArg, List.of(), outputStreamIdArg, outputRingCapacity);
    }

    /// Creates a service whose output stream reaches several consumers: its channel is a manual
    /// multi-destination one (`aeron:udp?control-mode=manual`) with each consumer's endpoint.
    ///
    /// @param venueFactoryArg builds the member's venue
    /// @param outputChannelArg the output stream's channel
    /// @param outputDestinationsArg the consumers' endpoints (`aeron:udp?endpoint=host:port`); empty
    ///        for a channel that names its one consumer
    /// @param outputStreamIdArg its stream id
    /// @param outputRingCapacity how many events each member keeps for replay; a power of two
    public MatchingClusteredService(final MatchingVenue.Factory venueFactoryArg, final String outputChannelArg,
            final List<String> outputDestinationsArg, final int outputStreamIdArg, final int outputRingCapacity) {
        this(venueFactoryArg, outputChannelArg, outputDestinationsArg, outputStreamIdArg, outputRingCapacity,
                new MatchingEventWriter());
    }

    private MatchingClusteredService(final MatchingVenue.Factory venueFactoryArg, final String outputChannelArg,
            final List<String> outputDestinationsArg, final int outputStreamIdArg, final int outputRingCapacity,
            final MatchingEventWriter eventsArg) {
        super(outputChannelArg, outputDestinationsArg, outputStreamIdArg, outputRingCapacity, eventsArg);
        this.venueFactory = venueFactoryArg;
        this.events = eventsArg;
    }

    /// T-0616: the factory of the venue of the second service that fills a gap in the output
    /// recording, as the member's own was built; set before the member starts.
    ///
    /// @param factory builds the venue, sharing nothing with this service's, or `null` for none
    void replicaFactory(final MatchingVenue.@Nullable Factory factory) {
        this.replicaFactory = factory;
    }

    /// T-0533: a second service of the same shard with a venue of its own and no cluster behind it,
    /// for the member's recorder: it applies the member's log again, outside the service, to make
    /// the records that the recording lacks.
    ///
    /// @return the service, not started
    /// @throws IllegalStateException if no replica factory was given
    @Override
    protected MatchingClusteredService detachedCopy() {
        MatchingVenue.Factory factory = replicaFactory;
        if (factory == null) {
            throw new IllegalStateException("No replica factory: the member's recorder cannot fill a gap");
        }
        MatchingClusteredService copy = new MatchingClusteredService(factory, outputChannel(),
                outputDestinations(), outputStreamId(), ringCapacity());
        copy.shard(shardNumber());
        return copy;
    }

    @Override
    protected String serviceName() {
        return "Matching service";
    }

    @Override
    protected int snapshotVersion() {
        return SNAPSHOT_VERSION;
    }

    @Override
    protected int shortestEventBody() {
        return MatchingEventReader.SHORTEST_BODY;
    }

    @Override
    protected boolean wholeServiceEntry(final int kind, final DirectBuffer buffer, final int offset,
            final int length) {
        return MatchingProtocol.wholeEntry(kind, buffer, offset, length);
    }

    @Override
    protected boolean isServiceNumbered(final int kind) {
        return switch (kind) {
            case ClusterProtocol.COMMAND, ClusterProtocol.COLLAR, ClusterProtocol.SUSPENDED,
                    ClusterProtocol.SUSPENDED_END, ClusterProtocol.MIGRATE_BEGIN, ClusterProtocol.MIGRATE_LOAD,
                    ClusterProtocol.MIGRATE_APPLY, ClusterProtocol.MIGRATE_FENCE, ClusterProtocol.MIGRATE_ACTIVATE,
                    ClusterProtocol.MIGRATE_CANCEL -> true;
            default -> false;
        };
    }

    @Override
    protected void onCommandNumber(final long number) {
        // T-0511: the first number at or past 90% of the fill id's range is warned of, whatever kind of
        // entry takes it.
        if (number >= COMMAND_RANGE_WARNING && !rangeWarned) {
            rangeWarned = true;
            LOG.warn("Shard {} has used 90% of the command numbers a fill id holds ({} of {}). Past the last one "
                    + "it takes no more orders; plan new directories for it.", shardNumber(), number,
                    MatchingProtocol.FILL_ID_COMMAND_LIMIT);
        }
    }

    @Override
    protected void createService() {
        createVenue();
    }

    /// Builds the member's venue, on the service's clock; its instruments are not started yet.
    ///
    /// @return the venue
    MatchingVenue createVenue() {
        MatchingVenue built = venueFactory.create(output(), output());
        built.instruments().setClock(clock);
        built.instruments().setDayClosedSink(output()::send); // T-0523: every shard answers, with session 0
        this.venue = built;
        this.bookSnapshots = new InstrumentBookSnapshots(built.instruments());
        return built;
    }

    @Override
    protected void startService() {
        venue().instruments().start();
    }

    @Override
    protected int applyServiceRequest(final int kind, final DirectBuffer buffer, final int body,
            final int bodyLength) {
        switch (kind) {
            case ClusterProtocol.COMMAND -> {
                if (commandNumber() > MatchingProtocol.FILL_ID_COMMAND_LIMIT) {
                    return refuseExhausted(buffer, body);
                }
                applyCommand(buffer, body);
            }
            case ClusterProtocol.SUSPENDED -> {
                // T-0520: an order that entered suspended. The engine never sees it, and the block is
                // not read: the record's kind says what the entry is, past the fill id's range too.
                output().suspended();
            }
            case ClusterProtocol.COLLAR -> {
                collarSet = true;
                collarProtection = buffer.getInt(body);
                collarWidthBps = buffer.getInt(body + 4);
                collarReference = buffer.getInt(body + 8);
                applyCollar(venue().instruments());
            }
            case ClusterProtocol.SUSPENDED_END -> output().headerOnly(ClusterProtocol.OUT_SUSPENDED_END);
            default -> migrate(kind, buffer, body, bodyLength);
        }
        return ClusterProtocol.APPLIED;
    }

    @Override
    protected boolean applyServiceUnnumbered(final int kind, final DirectBuffer buffer, final int offset,
            final int length, final long position) {
        if (kind != ClusterProtocol.BOOK_REFRESH) {
            return false;
        }
        refreshMarketData(buffer.getLong(offset + ClusterProtocol.HEADER_LENGTH), position);
        return true;
    }

    /// T-0511: past the fill id's range a command does not reach the matching engine. An order, a
    /// cancel or a replace is answered as an instrument's processor answers one it turns away: a
    /// reject, or the refusal of the request, with [RefusalReason#COMMAND_RANGE]. Any other command
    /// (a phase change, a kill switch, the end-of-day cut) has no such answer, and is acknowledged
    /// [ClusterProtocol#EXHAUSTED].
    private int refuseExhausted(final DirectBuffer buffer, final int body) {
        if (!exhaustedLogged) {
            exhaustedLogged = true;
            LOG.error("Shard {} is past command {}, the last a fill id holds: nothing reaches the matching engine "
                    + "any more, and every order, cancel and replace is refused. The shard needs new directories.",
                    shardNumber(), MatchingProtocol.FILL_ID_COMMAND_LIMIT);
        }
        commandView.putBytes(0, buffer, body, MatchingProtocol.COMMAND_LENGTH);
        MatchingCommand command = codec.decodeCommand(commandBuffer, 0);
        int type = command.commandType();
        boolean order = type == CommandType.NEW_ORDER.wireValue();
        if (!order && type != CommandType.CANCEL.wireValue() && type != CommandType.CANCEL_REPLACE.wireValue()) {
            LOG.error("Command {} of type {} not applied: shard {} is past the last command a fill id holds",
                    commandNumber(), type, shardNumber());
            return ClusterProtocol.EXHAUSTED;
        }
        exhaustedEvent.reset();
        exhaustedEvent.eventType(1)
                .orderId(command.orderId())
                .sessionId(command.sessionId())
                .execType(ExecType.REJECTED.wireValue())
                .leavesQuantity(order ? command.quantity() : 0L)
                .refusal(order ? 0 : type, RefusalReason.COMMAND_RANGE.wireValue());
        // The command's ClOrdID is copied into the record from the command's own bytes, as for an
        // applied command: this path is taken for every request once the range is used up, and it
        // allocates nothing.
        events.echoClOrdId(command.orderId(), commandView, CLORDID_OFFSET);
        try {
            output().send(exhaustedEvent);
        } finally {
            events.echoClOrdId(0L, commandView, CLORDID_OFFSET);
        }
        return ClusterProtocol.APPLIED;
    }

    /// Applies a command. T-0520: a new order's entry holds its client block behind the command;
    /// only the command's bytes are copied and decoded here.
    ///
    /// T-0587 (ADR 059, section 3): after a kill switch, a release or a breach level has been
    /// applied, the service writes its acknowledgement to the output, once, as an event
    /// (`KILL_SWITCH_ACK` or `BREACH_LEVEL_ACK`, laid out as [ControlAck] says, with session 0 so that every
    /// gateway keeps it): the engine writes these to the event log only, which a member has not.
    /// It is an echo of the command; the service keeps nothing of it.
    private void applyCommand(final DirectBuffer buffer, final int body) {
        commandView.putBytes(0, buffer, body, MatchingProtocol.COMMAND_LENGTH);
        MatchingCommand command = codec.decodeCommand(commandBuffer, 0);
        // T-0523 (ADR 061, section 1): a venue command at or below its producer's mark is passed over.
        if (VenueCommandIds.isVenueCommand(command.commandType(), command.instrumentId())
                && !admitVenueCommand(command.orderId())) {
            LOG.debug("Venue command {} of type {} passed over at command {}: at or below its producer's mark",
                    command.orderId(), command.commandType(), commandNumber());
            return;
        }
        DayState day = venue().instruments().day();
        long closedBefore = day.closedDate();
        // T-0269: the order's events carry the command's ClOrdID (the matching engine leaves it out).
        events.echoClOrdId(command.orderId(), commandView, CLORDID_OFFSET);
        try {
            venue().instruments().dispatch(commandNumber(), command);
        } finally {
            events.echoClOrdId(0L, commandView, CLORDID_OFFSET);
        }
        if (controlAck.set(command, commandNumber(), logTime())) {
            output().send(controlAck);
        } else if (command.commandType() == CommandType.STATE_TRANSITION.wireValue() && command.instrumentId() == -1) {
            sendStateAck(command); // T-0523: a venue-wide state change is reported once per shard
        }
        if (!tapped.isEmpty()) {
            // T-0523 (ADR 061, section 2): a close reaches a moving instrument's shadow only when this
            // shard closed, as the close's effect on it (the shadow takes it as its Day-order cancel).
            boolean closed = day.closedDate() > closedBefore && !day.atStart();
            if (command.commandType() != CommandType.CLOSE_DAY.wireValue() || closed) {
                tap(command, buffer, body);
            }
        }
    }

    /// T-0523 (ADR 061, section 1): the echo of a venue-wide `STATE_TRANSITION`, laid out as
    /// [EventType#STATE_ACK] says, with session 0 so that every gateway keeps it.
    private void sendStateAck(final MatchingCommand command) {
        stateAck.reset();
        stateAck.eventType(EventType.STATE_ACK.wireValue())
                .orderId(0L)
                .execType((int) command.quantity())
                .fillQuantity(command.displayQuantity())
                .fillPrice(command.minQuantity())
                .fillId(command.orderId())
                .leavesQuantity(commandNumber())
                .executionTimestampNs(logTime())
                .clOrdId("");
        output().send(stateAck);
    }

    /// Source: a tap record for each instrument being copied out that the command changes. T-0520:
    /// the record holds the command alone; a new order's client block stays in this shard's log.
    private void tap(final MatchingCommand command, final DirectBuffer buffer, final int body) {
        for (Int2ObjectHashMap<long[]>.EntryIterator it = tapped.entrySet().iterator(); it.hasNext();) {
            it.next();
            int instrumentId = it.getIntKey();
            if (MatchingInstruments.affects(command, instrumentId)) {
                migrationScratch.putLong(0, commandNumber());
                migrationScratch.putLong(8, logTime());
                migrationScratch.putBytes(16, buffer, body, MatchingProtocol.COMMAND_LENGTH);
                output().migration(ClusterProtocol.MIG_TAP, instrumentId, migrationScratch, 0,
                        16 + MatchingProtocol.COMMAND_LENGTH);
                it.getValue()[0] = commandNumber();
            }
        }
    }

    private void migrate(final int kind, final DirectBuffer buffer, final int body, final int bodyLength) {
        int instrumentId = buffer.getInt(body);
        MatchingInstruments instruments = venue().instruments();
        switch (kind) {
            case ClusterProtocol.MIGRATE_BEGIN -> beginCopy(instrumentId, instruments);
            case ClusterProtocol.MIGRATE_FENCE -> fence(instrumentId, instruments);
            case ClusterProtocol.MIGRATE_LOAD -> load(instrumentId, buffer, body + 4, bodyLength - 4, instruments);
            case ClusterProtocol.MIGRATE_APPLY -> applyArriving(instrumentId, buffer, body + 4, instruments);
            case ClusterProtocol.MIGRATE_ACTIVATE -> activate(instrumentId, buffer.getLong(body + 4), instruments);
            default -> cancel(instrumentId, instruments);
        }
    }

    /// Source: copies the instrument onto the output stream, in chunks, and taps it from now on.
    private void beginCopy(final int instrumentId, final MatchingInstruments instruments) {
        InstrumentBookSnapshots snapshots = bookSnapshots;
        if (tapped.containsKey(instrumentId) || snapshots == null || instruments.processor(instrumentId) == null
                || instruments.isShadow(instrumentId)) {
            refuse(instrumentId, "MIGRATE_BEGIN: not this shard's instrument, or already moving");
            return;
        }
        byte[] copy = snapshots.snapshot(instrumentId).body();
        for (int offset = 0; offset == 0 || offset < copy.length; offset += ClusterProtocol.MIG_CHUNK) {
            int chunk = Math.min(ClusterProtocol.MIG_CHUNK, copy.length - offset);
            migrationScratch.putLong(0, commandNumber());
            migrationScratch.putInt(8, copy.length);
            migrationScratch.putInt(12, offset);
            migrationScratch.putBytes(16, copy, offset, chunk);
            output().migration(ClusterProtocol.MIG_COPY, instrumentId, migrationScratch, 0, 16 + chunk);
        }
        tapped.put(instrumentId, new long[] {commandNumber()});
        LOG.info("Migration of instrument {}: copied at command {} ({} bytes); tapping its commands", instrumentId,
                commandNumber(), copy.length);
    }

    /// Source: stops taking the instrument and gives the last command tapped.
    private void fence(final int instrumentId, final MatchingInstruments instruments) {
        long[] tap = tapped.remove(instrumentId);
        if (tap == null) {
            refuse(instrumentId, "MIGRATE_FENCE: the instrument is not being copied");
            return;
        }
        long last = tap[0];
        migrationScratch.putLong(0, last);
        output().migration(ClusterProtocol.MIG_FENCED, instrumentId, migrationScratch, 0, 8);
        instruments.retire(instrumentId);
        LOG.info("Migration of instrument {}: fenced at command {}, last tapped {}", instrumentId, commandNumber(),
                last);
    }

    /// Target: one chunk of the copy; the last one restores the instrument as a shadow.
    private void load(final int instrumentId, final DirectBuffer buffer, final int at, final int length,
            final MatchingInstruments instruments) {
        long copiedAt = buffer.getLong(at);
        int total = buffer.getInt(at + 8);
        int offset = buffer.getInt(at + 12);
        int chunk = length - 16;
        Arrival arrival = arrivals.get(instrumentId);
        if (offset == 0) {
            if (arrival != null && arrival.loaded) {
                refuse(instrumentId, "MIGRATE_LOAD: the instrument has already arrived");
                return;
            }
            arrival = new Arrival(copiedAt, total);
            arrivals.put(instrumentId, arrival);
        }
        if (arrival == null || arrival.loaded || arrival.copiedAt != copiedAt || offset != arrival.filled
                || offset + chunk > total) {
            refuse(instrumentId, "MIGRATE_LOAD: a chunk out of order");
            return;
        }
        buffer.getBytes(at + 16, arrival.copy, offset, chunk);
        arrival.filled += chunk;
        if (arrival.filled < total) {
            return;
        }
        try {
            instruments.restoreInstrument(instrumentId, arrival.copy, commandNumber());
        } catch (final IllegalStateException e) {
            arrivals.remove(instrumentId);
            refuse(instrumentId, "MIGRATE_LOAD: " + e.getMessage());
            return;
        }
        arrival.loaded = true;
        arrival.lastApplied = copiedAt;
        arrival.copy = new byte[0];
        record(ClusterProtocol.MIG_LOADED, instrumentId);
        LOG.info("Migration of instrument {}: restored at command {} from the source's command {} ({} bytes)",
                instrumentId, commandNumber(), copiedAt, total);
    }

    /// Target: one of the source's commands for the shadow, applied once, muted, at the source's time.
    private void applyArriving(final int instrumentId, final DirectBuffer buffer, final int at,
            final MatchingInstruments instruments) {
        Arrival arrival = arrivals.get(instrumentId);
        long sourceCommand = buffer.getLong(at);
        if (arrival == null || !arrival.loaded) {
            refuse(instrumentId, "MIGRATE_APPLY: the instrument has not arrived");
            return;
        }
        if (sourceCommand <= arrival.lastApplied) {
            return; // a resend from a new epoch of the agent
        }
        long sourceTime = buffer.getLong(at + 8);
        commandView.putBytes(0, buffer, at + 16, MatchingProtocol.COMMAND_LENGTH);
        MatchingCommand command = codec.decodeCommand(commandBuffer, 0);
        AdminCommandProcessor admin = venue().admin();
        long ownTime = logTime();
        logTime(sourceTime);
        output().muted(true);
        if (admin != null) {
            admin.recordingFills(false);
        }
        try {
            instruments.dispatchTo(instrumentId, commandNumber(), command);
        } finally {
            if (admin != null) {
                admin.recordingFills(true);
            }
            output().muted(false);
            logTime(ownTime);
        }
        arrival.lastApplied = sourceCommand;
    }

    /// Target: the shadow becomes this shard's, if it has every command the source tapped.
    private void activate(final int instrumentId, final long lastSourceCommand,
            final MatchingInstruments instruments) {
        Arrival arrival = arrivals.get(instrumentId);
        if (arrival == null || !arrival.loaded || arrival.lastApplied != lastSourceCommand) {
            refuse(instrumentId, "MIGRATE_ACTIVATE: applied through " + (arrival == null ? -1 : arrival.lastApplied)
                    + ", the source tapped through " + lastSourceCommand);
            return;
        }
        arrivals.remove(instrumentId);
        instruments.activate(instrumentId);
        record(ClusterProtocol.MIG_ACTIVATED, instrumentId);
        LOG.info("Migration of instrument {}: trades on this shard from command {}", instrumentId, commandNumber());
    }

    /// Either side: a move abandoned before its fence.
    private void cancel(final int instrumentId, final MatchingInstruments instruments) {
        if (tapped.remove(instrumentId) != null) {
            LOG.info("Migration of instrument {}: cancelled; no longer tapped", instrumentId);
        }
        if (arrivals.remove(instrumentId) != null) {
            instruments.retire(instrumentId);
            LOG.info("Migration of instrument {}: cancelled; its copy dropped", instrumentId);
        }
    }

    private void refuse(final int instrumentId, final String why) {
        LOG.warn("Migration of instrument {} refused at command {}: {}", instrumentId, commandNumber(), why);
        record(ClusterProtocol.MIG_REFUSED, instrumentId);
    }

    private void record(final int subtype, final int instrumentId) {
        migrationScratch.putLong(0, commandNumber());
        output().migration(subtype, instrumentId, migrationScratch, 0, 8);
    }

    /// T-0266: a market-data record of every book and trading state of the shard, in instrument order,
    /// then the end of the refresh with the requester's token.
    ///
    /// T-0511: the refresh writes records, so it takes a command number of its own, on every member.
    /// With no incarnation yet it writes nothing, and the consumer asks again.
    private void refreshMarketData(final long token, final long position) {
        if (!beginUnnumberedEntry(position)) {
            return;
        }
        venue().instruments().refreshMarketData();
        output().refreshed(token);
    }

    // The collar's two enums arrive as their ordinals: the codes the cluster's own COLLAR ingress
    // (ClusterProtocol, sent by ClusterCommandClient) and this service's snapshot carry.
    @SuppressWarnings("EnumOrdinal")
    private void applyCollar(final MatchingInstruments instruments) {
        if (collarSet) {
            instruments.updateCollar(MarketOrderPriceProtection.values()[collarProtection], collarWidthBps,
                    CollarReference.values()[collarReference]);
        }
    }

    @Override
    protected void writeServiceSettings(final SnapshotBuffer out) {
        out.putBoolean(collarSet).putInt(collarProtection).putInt(collarWidthBps).putInt(collarReference);
    }

    @Override
    protected void readServiceSettings(final SnapshotBuffer in) {
        collarSet = in.getBoolean();
        collarProtection = in.getInt();
        collarWidthBps = in.getInt();
        collarReference = in.getInt();
    }

    @Override
    protected void writeServiceState(final SnapshotBuffer out) {
        MatchingVenue current = venue();
        writeMigrations(out, current.instruments());
        VenueSnapshots.write(out, commandNumber(), current.instruments(), current.admin());
    }

    @Override
    protected void readServiceState(final SnapshotBuffer in, final byte[] bytes) {
        MatchingVenue built = venue();
        readMigrations(in);
        int[] retired = readIds(in);
        int[] shadows = readIds(in);
        int venueOffset = in.position();
        byte[] venueBytes = new byte[bytes.length - venueOffset];
        System.arraycopy(bytes, venueOffset, venueBytes, 0, venueBytes.length);
        long restored = VenueSnapshots.restore(venueBytes, built.instruments(), built.admin());
        if (restored != commandNumber()) {
            throw new IllegalStateException("Snapshot venue at command " + restored + ", service at "
                    + commandNumber());
        }
        built.instruments().restoreMigrationState(retired, shadows);
        applyCollar(built.instruments());
    }

    @Override
    protected byte[] canonicalState() {
        SnapshotBuffer canonical = SnapshotBuffer.forWriting().reset(true);
        VenueSnapshots.write(canonical, commandNumber(), venue().instruments(), venue().admin());
        return canonical.toByteArray();
    }

    private void writeMigrations(final SnapshotBuffer out, final MatchingInstruments instruments) {
        int[] sources = tapped.keySet().stream().mapToInt(Integer::intValue).sorted().toArray();
        out.putInt(sources.length);
        for (final int id : sources) {
            out.putInt(id).putLong(tapped.get(id)[0]);
        }
        int[] targets = arrivals.keySet().stream().mapToInt(Integer::intValue).sorted().toArray();
        out.putInt(targets.length);
        for (final int id : targets) {
            Arrival arrival = arrivals.get(id);
            out.putInt(id).putLong(arrival.copiedAt).putBoolean(arrival.loaded).putLong(arrival.lastApplied)
                    .putInt(arrival.filled).putInt(arrival.copy.length);
            out.putBytes(arrival.copy);
        }
        int[] retired = instruments.retiredInstruments();
        out.putInt(retired.length);
        for (final int id : retired) {
            out.putInt(id);
        }
        int[] shadows = instruments.shadowInstruments();
        out.putInt(shadows.length);
        for (final int id : shadows) {
            out.putInt(id);
        }
    }

    private void readMigrations(final SnapshotBuffer in) {
        tapped.clear();
        int sources = in.getInt();
        for (int i = 0; i < sources; i++) {
            int id = in.getInt();
            tapped.put(id, new long[] {in.getLong()});
        }
        arrivals.clear();
        int targets = in.getInt();
        for (int i = 0; i < targets; i++) {
            int id = in.getInt();
            Arrival arrival = new Arrival(in.getLong(), 0);
            arrival.loaded = in.getBoolean();
            arrival.lastApplied = in.getLong();
            arrival.filled = in.getInt();
            arrival.copy = new byte[in.getInt()];
            in.getBytes(arrival.copy);
            arrivals.put(id, arrival);
        }
    }

    private static int[] readIds(final SnapshotBuffer in) {
        int[] ids = new int[in.getInt()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = in.getInt();
        }
        return ids;
    }

    /// T-0511: the share of the fill id's command numbers that the shard has used, 0 to 1, and 1
    /// past it: nothing reaches the matching engine then. May be read from any thread.
    ///
    /// @return the share used
    public double commandRangeUsed() {
        return Math.min(1.0, (double) commandNumber() / (double) MatchingProtocol.FILL_ID_COMMAND_LIMIT);
    }

    /// Target: an instrument arriving from another shard.
    private static final class Arrival {
        private final long copiedAt;
        private byte[] copy;
        private int filled;
        private boolean loaded;
        private long lastApplied;

        Arrival(final long copiedAtArg, final int total) {
            this.copiedAt = copiedAtArg;
            this.copy = new byte[total];
        }
    }

    private MatchingVenue venue() {
        MatchingVenue current = venue;
        if (current == null) {
            throw new IllegalStateException("Matching service not started");
        }
        return current;
    }
}
