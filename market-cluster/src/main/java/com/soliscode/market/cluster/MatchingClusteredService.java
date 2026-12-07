/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.zip.CRC32;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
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

import io.aeron.DirectBufferVector;
import io.aeron.ExclusivePublication;
import io.aeron.Image;
import io.aeron.Publication;
import io.aeron.cluster.codecs.CloseReason;
import io.aeron.cluster.service.ClientSession;
import io.aeron.cluster.service.Cluster;
import io.aeron.cluster.service.ClusteredService;
import io.aeron.logbuffer.BufferClaim;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;

/// ADR 041 — the matching engine of one shard as an Aeron Cluster service, run identically on
/// every member.
///
/// Each ingress message is one request ([ClusterProtocol]). A command is checked against the
/// producer's marks ([ProducerMarks]); a new one gets the next command number, the service's own
/// gap-free sequence (the log position is a byte offset), and is dispatched to the instruments with
/// the log timestamp as the [MatchingClock]'s time. Its events go to the [OutputStream], which only
/// the leader publishes, and the leader acknowledges the request to the client that sent it.
///
/// The snapshot holds the command number, the event number, the market-data number (T-0266), the
/// position of the last entry that wrote output and the log's incarnations (T-0511), the producer
/// marks, the collar configuration, the migrations in progress and the venue snapshot
/// ([VenueSnapshots]).
///
/// **The log incarnation** (T-0511, ADR 054): a client proposes it ([ClusterProtocol#INCARNATION]),
/// and the first proposal applied is the shard's ([LogIncarnations]). Until then a numbered request
/// is refused and nothing writes output. Every entry that writes output takes a command number, a
/// book refresh too, so each record's identity `(incarnation, shard, command number, count)` comes
/// from the log alone. A [ClusterProtocol#FORK] starts a new incarnation in a restored log.
///
/// **Past the fill id's range** ([ClusterProtocol#FILL_ID_COMMAND_LIMIT], T-0511) nothing reaches
/// the matching engine, so no fill id repeats: an order, a cancel or a replace is answered with a
/// reject or a refusal built here, any other command is acknowledged
/// [ClusterProtocol#EXHAUSTED], and a move into the shard goes on (its replay is muted).
///
/// **A request of another format version** is acknowledged [ClusterProtocol#WRONG_VERSION] and
/// changes nothing. It never stops the member: an entry in the log is replayed at every start.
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
public final class MatchingClusteredService implements ClusteredService {

    /// Ingress kind of a state digest request: every member computes a CRC of its state, so that a
    /// test, or an operator, can check the members agree. Changes no state.
    public static final int DIGEST = 4;

    /// The first int of a snapshot, and of its header: `MCSV`.
    static final int SNAPSHOT_MAGIC = 0x4D43_5356;

    private static final Logger LOG = LoggerFactory.getLogger(MatchingClusteredService.class);
    /// T-0522 (ADR 057): 7, with each book entry's and indexed fill's session (venue snapshot 4).
    /// T-0588 (ADR 060): 8, with each producer's highest lease token.
    /// T-0523 (ADR 061): 9 adds the venue marks after the producer marks (and the venue snapshot's day
    /// state, version 5).
    private static final int SNAPSHOT_VERSION = 10; // T-0606: an order state's ClOrdID and flags
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    /// T-0511: the command number at which the member warns that the fill id's range runs out.
    private static final long COMMAND_RANGE_WARNING = ClusterProtocol.FILL_ID_COMMAND_LIMIT / 10 * 9;
    private static final int SNAPSHOT_CHUNK = 64 * 1024;
    private static final long OFFER_TIMEOUT_NANOS = 1_000_000_000L;
    private static final int CLORDID_OFFSET = MatchingCommandEncoder.clOrdIdEncodingOffset();
    /// The longest payload of a migration record after its two numbers: a copy's chunk and its two
    /// ints, or a tapped command.
    private static final int MIGRATION_SCRATCH = Math.max(ClusterProtocol.MIG_CHUNK + 8,
            ClusterProtocol.COMMAND_LENGTH);

    private final MatchingVenue.Factory venueFactory;
    private final String outputChannel;
    private final int outputStreamId;
    private final List<String> outputDestinations;
    /// T-0266: the destinations consumers added through the log, in the order they were added.
    private final LinkedHashSet<String> addedDestinations = new LinkedHashSet<>();
    private final OutputStream output;
    private final int ringCapacity;
    private final ProducerMarks marks = new ProducerMarks();
    /// T-0523 (ADR 061, section 1): each producer's highest venue command id applied.
    private final VenueMarks venueMarks = new VenueMarks();
    /// T-0523: the echo of a venue-wide state change, reused.
    private final MutableMatchingEvent stateAck = new MutableMatchingEvent();
    private final SbeCodec codec = new SbeCodec();
    /// The command of the entry being applied. T-0520: the command alone, never a client block.
    private final ByteBuffer commandBuffer = BufferUtil.allocateDirectAligned(256, 64);
    private final UnsafeBuffer commandView = new UnsafeBuffer(commandBuffer);
    private final UnsafeBuffer ackBuffer = new UnsafeBuffer(new byte[ClusterProtocol.ACK_LENGTH]);
    private final MatchingClock clock = () -> this.clockNanos;
    private final LogIncarnations incarnations = new LogIncarnations();
    private final UnsafeBuffer replyBuffer = new UnsafeBuffer(new byte[ClusterProtocol.REPLY_LENGTH]);
    /// T-0511: the answer to an order, a cancel or a replace past the fill id's range.
    private final MutableMatchingEvent exhaustedEvent = new MutableMatchingEvent();
    /// T-0587: the acknowledgement of a kill switch, release or breach level, reused.
    private final ControlAck controlAck = new ControlAck();

    private @Nullable Cluster cluster;
    private @Nullable MatchingVenue venue;
    private @Nullable ExclusivePublication outputPublication;
    private long clockNanos;
    private volatile long commandNumber;
    private boolean collarSet;
    private int collarProtection;
    private int collarWidthBps;
    private int collarReference;
    private volatile long stateDigest;
    private volatile long canonicalDigest;
    private volatile long logPosition;
    private volatile long digestCommandNumber;
    private volatile long serviceThreadId = -1;
    private long lastRefusal;
    private int shard;
    private volatile long incarnation;
    private volatile long otherVersionRequests;
    /// T-0520: the requests whose length their kind cannot have, which were not read.
    private volatile long malformedRequests;
    /// T-0543: replay requests refused because the ring no longer held their first record.
    private volatile long replayRefusals;
    /// The kinds whose first malformed request has been logged, one bit each; not in the snapshot.
    private long malformedKindsLogged;
    private volatile int incarnationCount;
    /// T-0533: the log's first incarnation, which names the log and its output recording.
    private volatile long rootIncarnation;
    private boolean exhaustedLogged;
    private boolean rangeWarned;
    /// Source: the instruments being copied out, and the last command tapped for each (`[0]`).
    private final Int2ObjectHashMap<long[]> tapped = new Int2ObjectHashMap<>();
    /// Target: the instruments arriving.
    private final Int2ObjectHashMap<Arrival> arrivals = new Int2ObjectHashMap<>();
    private final UnsafeBuffer migrationScratch = new UnsafeBuffer(new byte[16 + MIGRATION_SCRATCH]);
    private @Nullable InstrumentBookSnapshots bookSnapshots;
    private volatile Cluster.Role role = Cluster.Role.FOLLOWER;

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
        this.venueFactory = venueFactoryArg;
        this.outputChannel = outputChannelArg;
        this.outputDestinations = List.copyOf(outputDestinationsArg);
        this.outputStreamId = outputStreamIdArg;
        this.ringCapacity = outputRingCapacity;
        this.output = new OutputStream(outputRingCapacity);
        this.output.forks(incarnations::forkRecordAfter);
    }

    /// T-0533: a second service of the same shard with a venue of its own and no cluster behind it,
    /// for the member's recorder: it applies the member's log again, outside the service, to make
    /// the records that the recording lacks ([#startDetached], [#applyLogged]).
    ///
    /// @param replicaFactory builds a venue as this service's own was built, sharing nothing with it
    /// @return the service, not started
    MatchingClusteredService detachedCopy(final MatchingVenue.Factory replicaFactory) {
        MatchingClusteredService copy = new MatchingClusteredService(replicaFactory, outputChannel,
                outputDestinations, outputStreamId, ringCapacity);
        copy.shard(shard);
        return copy;
    }

    /// T-0533: starts a detached service as a member's start does, without a cluster: builds the
    /// venue, restores the snapshot if there is one, and starts the instruments with their
    /// announcements muted.
    ///
    /// @param snapshot a snapshot's state ([#snapshotState]), or `null` to start from an empty log
    void startDetached(final byte @Nullable [] snapshot) {
        MatchingVenue built = createVenue();
        if (snapshot != null) {
            restoreState(snapshot, built);
        }
        output.muted(true);
        built.instruments().start();
        output.muted(false);
    }

    /// T-0533: applies one client message of the log to a detached service, as the cluster gives
    /// it to a member's service. Nothing is acknowledged.
    ///
    /// @param timestamp the entry's log timestamp
    /// @param buffer the message
    /// @param offset where it starts
    /// @param length its length
    /// @param header the log's header of the entry (its position)
    void applyLogged(final long timestamp, final DirectBuffer buffer, final int offset, final int length,
            final Header header) {
        onSessionMessage(NoSession.INSTANCE, timestamp, buffer, offset, length, header);
    }

    /// T-0533: the member's output stream, for its recorder.
    ///
    /// @return the stream
    OutputStream output() {
        return output;
    }

    /// T-0533: the handover of the output recording's publication, for the member's recorder.
    ///
    /// @return the handover
    RecordingHandover recordingHandover() {
        return output.handover();
    }

    /// T-0533: the log's first incarnation, which names the log and its output recording.
    ///
    /// @return the incarnation, 0 until the log has one
    public long rootIncarnation() {
        return rootIncarnation;
    }

    /// T-0533: the log position of the last entry that the service has started to apply. It is
    /// committed: the service is given nothing else.
    ///
    /// @return the position
    public long appliedPosition() {
        return logPosition;
    }

    @Override
    public void onStart(final Cluster clusterArg, final @Nullable Image snapshotImage) {
        this.cluster = clusterArg;
        this.serviceThreadId = Thread.currentThread().threadId();
        // T-0533: the snapshot's position, or 0: what the member has applied before any client message.
        // The recorder's filler applies the log up to here.
        this.logPosition = clusterArg.logPosition();
        MatchingVenue built = createVenue();
        if (snapshotImage != null) {
            loadSnapshot(snapshotImage, built);
        }
        ExclusivePublication publication = clusterArg.aeron().addExclusivePublication(outputChannel, outputStreamId);
        for (final String destination : startDestinations()) {
            publication.addDestination(destination);
        }
        this.outputPublication = publication;
        output.publication(publication);
        role = clusterArg.role();
        output.leader(role == Cluster.Role.LEADER);
        recordRole(role);
        // A member's start-up announcements are not in the log; another member would not emit them.
        output.muted(true);
        built.instruments().start();
        output.muted(false);
        LOG.info("Matching service started: member {}, role {}, shard {}, incarnation {}, command {}, event {}",
                clusterArg.memberId(), clusterArg.role(), shard, Long.toHexString(incarnation), commandNumber,
                output.eventNumber());
    }

    /// Builds the member's venue, on the service's clock; its instruments are not started yet.
    ///
    /// @return the venue
    MatchingVenue createVenue() {
        MatchingVenue built = venueFactory.create(output, output);
        built.instruments().setClock(clock);
        built.instruments().setDayClosedSink(output::send); // T-0523: every shard answers, with session 0
        this.venue = built;
        this.bookSnapshots = new InstrumentBookSnapshots(built.instruments());
        return built;
    }

    /// The destinations the output publication starts with: those configured, then those consumers
    /// added through the log ([ClusterProtocol#ADD_OUTPUT_DESTINATION]) that are not configured.
    ///
    /// @return the destinations, in order
    List<String> startDestinations() {
        List<String> destinations = new ArrayList<>(outputDestinations);
        for (final String destination : addedDestinations) {
            if (!outputDestinations.contains(destination)) {
                destinations.add(destination);
            }
        }
        return destinations;
    }

    @Override
    public void onSessionOpen(final ClientSession session, final long timestamp) {
        // Clients are the session and admin processes; nothing to do.
    }

    @Override
    public void onSessionClose(final ClientSession session, final long timestamp, final CloseReason closeReason) {
        // Their marks stay: a producer that reconnects resends under the same epoch.
    }

    @Override
    public void onSessionMessage(final ClientSession session, final long timestamp, final DirectBuffer buffer,
            final int offset, final int length, final Header header) {
        clockNanos = timestamp;
        long position = header.position();
        logPosition = position;
        if (length < ClusterProtocol.HEADER_LENGTH) {
            dropMalformed(-1, length); // T-0520: before the kind and its version are read
            return;
        }
        int kindField = buffer.getInt(offset + ClusterProtocol.KIND_OFFSET);
        if (ClusterProtocol.versionOf(kindField) != ClusterProtocol.FORMAT_VERSION) {
            refuseVersion(session, buffer, offset, kindField);
            return;
        }
        int kind = ClusterProtocol.kindOf(kindField);
        int body = offset + ClusterProtocol.HEADER_LENGTH;
        boolean whole = ClusterProtocol.wholeEntry(kind, buffer, offset, length);
        if (!whole && !isNumbered(kind)) {
            dropMalformed(kind, length);
            return;
        }
        switch (kind) {
            case ClusterProtocol.COMMAND, ClusterProtocol.COLLAR,
                    ClusterProtocol.SUSPENDED, ClusterProtocol.SUSPENDED_END, ClusterProtocol.SESSION_LOGON,
                    ClusterProtocol.SESSION_LOGOFF, ClusterProtocol.ALIVE, ClusterProtocol.MIGRATE_BEGIN,
                    ClusterProtocol.MIGRATE_LOAD, ClusterProtocol.MIGRATE_APPLY,
                    ClusterProtocol.MIGRATE_FENCE, ClusterProtocol.MIGRATE_ACTIVATE, ClusterProtocol.MIGRATE_CANCEL ->
                    onLoggedRequest(session, kind, buffer, offset, whole ? length : -length, position);
            case ClusterProtocol.INCARNATION -> propose(session, buffer, offset, position);
            case ClusterProtocol.FORK -> onFork(session, buffer, offset, position);
            case ClusterProtocol.OPEN_EPOCH -> openEpoch(session, buffer, offset, timestamp, position);
            case ClusterProtocol.REPLAY -> replay(session, buffer, offset);
            case ClusterProtocol.BOOK_REFRESH -> refreshMarketData(buffer.getLong(body), position);
            case ClusterProtocol.ADD_OUTPUT_DESTINATION -> addDestination(buffer.getStringAscii(body));
            case DIGEST -> digest();
            default -> LOG.warn("Unknown ingress kind {} from producer {}; ignored", kind,
                    buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET));
        }
    }

    /// Whether a kind is a numbered request: kept in its producer's outbox, and acknowledged.
    private static boolean isNumbered(final int kind) {
        return switch (kind) {
            case ClusterProtocol.COMMAND, ClusterProtocol.COLLAR,
                    ClusterProtocol.SUSPENDED, ClusterProtocol.SUSPENDED_END, ClusterProtocol.SESSION_LOGON,
                    ClusterProtocol.SESSION_LOGOFF, ClusterProtocol.ALIVE, ClusterProtocol.MIGRATE_BEGIN,
                    ClusterProtocol.MIGRATE_LOAD, ClusterProtocol.MIGRATE_APPLY, ClusterProtocol.MIGRATE_FENCE,
                    ClusterProtocol.MIGRATE_ACTIVATE, ClusterProtocol.MIGRATE_CANCEL -> true;
            default -> false;
        };
    }

    /// T-0520: a message whose length is not one its kind can have is not read. It is in the log, so
    /// every member drops it alike; it is counted, and the first is logged.
    private void dropMalformed(final int kind, final int length) {
        long dropped = malformedRequests + 1; // one writer, the service thread
        malformedRequests = dropped;
        // The first of each kind is logged: kinds are small numbers, and -1 (no kind read) is bit 63.
        long bit = 1L << (kind & 63);
        if ((malformedKindsLogged & bit) == 0L) {
            malformedKindsLogged |= bit;
            LOG.error("Shard {}: a request of kind {} and {} bytes is not of a length its kind can have, and was "
                    + "not applied (-1: shorter than a header). No client of this release sends one.", shard, kind,
                    length);
        }
    }

    /// Takes the next command number, for an entry that is applied or writes output. T-0511: the first
    /// one at or past 90% of the fill id's range is warned of, whatever kind of entry takes it.
    ///
    /// @return the entry's command number
    private long nextCommandNumber() {
        long number = commandNumber + 1; // one writer, the service thread
        commandNumber = number;
        if (number >= COMMAND_RANGE_WARNING && !rangeWarned) {
            rangeWarned = true;
            LOG.warn("Shard {} has used 90% of the command numbers a fill id holds ({} of {}). Past the last one "
                    + "it takes no more orders; plan new directories for it.", shard, number,
                    ClusterProtocol.FILL_ID_COMMAND_LIMIT);
        }
        return number;
    }

    /// T-0511: a request of another format version (a client of another release) changes nothing,
    /// on every member, and is told so. The header's first fields are where they always were.
    private void refuseVersion(final ClientSession session, final DirectBuffer buffer, final int offset,
            final int kindField) {
        long refused = otherVersionRequests + 1; // one writer, the service thread
        otherVersionRequests = refused;
        int producer = buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET);
        if (refused == 1L) {
            LOG.error("Request of format version {} from producer {} refused: this release reads version {} only. "
                    + "A client of another release is connected; stop it.", ClusterProtocol.versionOf(kindField),
                    producer, ClusterProtocol.FORMAT_VERSION);
        }
        ack(session, producer, buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET),
                buffer.getLong(offset + ClusterProtocol.REQUEST_OFFSET), ClusterProtocol.WRONG_VERSION, 0L);
    }

    /// T-0511: a client's proposal of the log's incarnation. The first one applied is the shard's,
    /// and takes a command number, since it writes a record; a later one changes nothing. Each is
    /// answered with the shard's incarnation and the restore boundary as it was before this entry.
    private void propose(final ClientSession session, final DirectBuffer buffer, final int offset,
            final long position) {
        long boundary = output.lastOutputPosition();
        long proposed = buffer.getLong(offset + ClusterProtocol.HEADER_LENGTH);
        if (incarnations.isEmpty() && LogIncarnations.isValid(proposed)) {
            long number = nextCommandNumber();
            output.beginEntry(number, position);
            incarnations.add(proposed, number, 0L, 0L, output.eventNumber() + 1);
            rootIncarnation = proposed;
            incarnation = proposed;
            incarnationCount = incarnations.size();
            output.incarnation(proposed);
            output.incarnationChanged(0L, number, 0L, 0L);
            LOG.info("Log incarnation {} set at command {} (shard {})", Long.toHexString(proposed), number, shard);
        }
        incarnationReply(buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET),
                buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET), boundary);
        offerReply(session, ClusterProtocol.REPLY_LENGTH);
    }

    private void incarnationReply(final int producer, final int epoch, final long boundary) {
        replyBuffer.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.INCARNATION_REPLY));
        replyBuffer.putInt(ClusterProtocol.PRODUCER_OFFSET, producer);
        replyBuffer.putInt(ClusterProtocol.EPOCH_OFFSET, epoch);
        replyBuffer.putLong(ClusterProtocol.REQUEST_OFFSET, 0L);
        replyBuffer.putLong(ClusterProtocol.REPLY_INCARNATION_OFFSET, incarnation);
        replyBuffer.putLong(ClusterProtocol.REPLY_BOUNDARY_OFFSET, boundary);
    }

    /// T-0511: the operator's fork of a restored log. T-0543: it is not a numbered request, and its
    /// sender opens no epoch: a fence record of the fork's own sender, written after the restore's
    /// boundary and before the fork's record, would be a record of the old incarnation that a reader
    /// at the boundary cannot read past. A fork to the incarnation that the log is already in is a
    /// repeat of one that was applied, and changes nothing. Every connected client is then told the
    /// new incarnation, so that a gateway that was not stopped for the restore stops itself (ADR
    /// 056, section 1), and any other producer opens its epoch again.
    private void onFork(final ClientSession session, final DirectBuffer buffer, final int offset,
            final long position) {
        int producer = buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET);
        long proposed = buffer.getLong(offset + ClusterProtocol.HEADER_LENGTH);
        int outcome;
        long applied = 0L;
        if (incarnations.isEmpty()) {
            outcome = ClusterProtocol.NO_INCARNATION;
        } else if (proposed == incarnation) {
            outcome = ClusterProtocol.DUPLICATE;
        } else {
            applied = nextCommandNumber();
            output.beginEntry(applied, position);
            outcome = fork(proposed, buffer.getLong(offset + ClusterProtocol.HEADER_LENGTH + Long.BYTES), position);
            Cluster running = cluster;
            if (outcome == ClusterProtocol.APPLIED && running != null) {
                incarnationReply(0, 0, output.lastOutputPosition());
                running.forEachClientSession(client -> offerReply(client, ClusterProtocol.REPLY_LENGTH));
            }
        }
        ack(session, producer, 0, 0L, outcome, applied);
    }

    /// T-0543 (ADR 056, section 1): a producer asks for its epoch. The shard gives one that this log
    /// has never given the producer, in log order, so every member gives the same; the producer's
    /// request mark starts again at 0. The entry takes a command number and writes the fence
    /// record: every request of the producer that was applied in an earlier epoch has its records
    /// before that one, and none is applied after it. A shard with no incarnation writes no record,
    /// and so gives no epoch: the producer asks again once the incarnation is set.
    ///
    /// T-0588 (ADR 060, section 2): the open carries a lease token (0 from a producer that holds no
    /// lease). One lower than the producer was last given an epoch under is refused, alike on every
    /// member: no command number, no record, and an answer with epoch 0, which fences the asker.
    private void openEpoch(final ClientSession session, final DirectBuffer buffer, final int offset,
            final long timestamp, final long position) {
        if (incarnations.isEmpty()) {
            return;
        }
        int producer = buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET);
        if (!marks.canOpen(producer)) {
            // Every member refuses it alike, before a command number is taken: nothing is written.
            LOG.error("Shard {}: producer {} has used every epoch, and is given no other. Give the process "
                    + "another producer id.", shard, producer);
            return;
        }
        long leaseToken = buffer.getLong(offset + ClusterProtocol.HEADER_LENGTH + Long.BYTES);
        if (marks.refuses(producer, leaseToken)) {
            LOG.warn("Shard {}: producer {} asked for an epoch under lease token {}, below the one it was last "
                    + "given an epoch under ({}): refused; a later holder of its lease has opened", shard, producer,
                    leaseToken, marks.leaseToken(producer));
            replyGrant(session, producer, 0, buffer.getLong(offset + ClusterProtocol.HEADER_LENGTH), 0L);
            return;
        }
        long number = nextCommandNumber();
        output.beginEntry(number, position);
        int epoch = marks.open(producer, timestamp / NANOS_PER_SECOND - ClusterProtocol.EPOCH_ORIGIN_SECONDS,
                leaseToken);
        output.fence(producer, epoch);
        LOG.info("Shard {}: producer {} was given epoch {} at command {} (fence record {})", shard, producer, epoch,
                number, output.eventNumber());
        replyGrant(session, producer, epoch, buffer.getLong(offset + ClusterProtocol.HEADER_LENGTH),
                output.eventNumber());
    }

    private void replyGrant(final ClientSession session, final int producer, final int epoch, final long token,
            final long fenceRecord) {
        replyBuffer.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.EPOCH_GRANT));
        replyBuffer.putInt(ClusterProtocol.PRODUCER_OFFSET, producer);
        replyBuffer.putInt(ClusterProtocol.EPOCH_OFFSET, epoch);
        replyBuffer.putLong(ClusterProtocol.REQUEST_OFFSET, token);
        replyBuffer.putLong(ClusterProtocol.GRANT_RECORD_OFFSET, fenceRecord);
        replyBuffer.putLong(ClusterProtocol.GRANT_INCARNATION_OFFSET, incarnation);
        offerReply(session, ClusterProtocol.GRANT_LENGTH);
    }

    /// A consumer asks the leader to publish part of the output again. T-0543: a request whose
    /// first record the leader's ring no longer holds is refused, and the consumer is told.
    private void replay(final ClientSession session, final DirectBuffer buffer, final int offset) {
        long from = buffer.getLong(offset + ClusterProtocol.HEADER_LENGTH);
        long oldest = output.replay(from, buffer.getLong(offset + ClusterProtocol.HEADER_LENGTH + Long.BYTES));
        if (oldest == 0L) {
            return;
        }
        long refusals = replayRefusals + 1; // one writer, the service thread
        replayRefusals = refusals;
        replyBuffer.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.REPLAY_REFUSED));
        replyBuffer.putInt(ClusterProtocol.PRODUCER_OFFSET, buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET));
        replyBuffer.putInt(ClusterProtocol.EPOCH_OFFSET, buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET));
        replyBuffer.putLong(ClusterProtocol.REQUEST_OFFSET, 0L);
        replyBuffer.putLong(ClusterProtocol.REFUSED_FROM_OFFSET, from);
        replyBuffer.putLong(ClusterProtocol.REFUSED_OLDEST_OFFSET, oldest);
        offerReply(session, ClusterProtocol.REFUSED_LENGTH);
    }

    /// Offers a reply to a session; on a follower the offer does nothing, and a reply that the
    /// leader cannot send is asked for again by its client.
    private void offerReply(final ClientSession session, final int length) {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (session.offer(replyBuffer, 0, length) > 0) {
                return;
            }
        }
    }

    /// A request kept in its producer's outbox: applied, and acknowledged, if it is the producer's
    /// next; acknowledged with the reason it was refused if not. T-0520: a negative `length` is that
    /// of a request whose length its kind cannot have: it takes its number and is refused unread.
    private void onLoggedRequest(final ClientSession session, final int kind, final DirectBuffer buffer,
            final int offset, final int length, final long position) {
        int producer = buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET);
        int epoch = buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET);
        long request = buffer.getLong(offset + ClusterProtocol.REQUEST_OFFSET);
        if (incarnations.isEmpty()) {
            // T-0511: no record is written without an incarnation. The producer's mark does not
            // move: it proposes one and sends the request again.
            ack(session, producer, epoch, request, ClusterProtocol.NO_INCARNATION, 0L);
            return;
        }
        ProducerMarks.Verdict verdict = marks.admit(producer, epoch, request);
        if (verdict != ProducerMarks.Verdict.NEW) {
            warnRefused(producer, epoch, request, verdict);
            ack(session, producer, epoch, request, refusalOutcome(verdict), 0L);
            return;
        }
        long number = nextCommandNumber();
        output.beginEntry(number, position);
        int outcome;
        if (length < 0) {
            dropMalformed(kind, -length);
            outcome = ClusterProtocol.REFUSED;
        } else {
            outcome = applyRequest(kind, buffer, offset + ClusterProtocol.HEADER_LENGTH,
                    length - ClusterProtocol.HEADER_LENGTH);
        }
        ack(session, producer, epoch, request, outcome, commandNumber);
    }

    private static int refusalOutcome(final ProducerMarks.Verdict verdict) {
        return switch (verdict) {
            case DUPLICATE -> ClusterProtocol.DUPLICATE;
            case STALE_EPOCH -> ClusterProtocol.STALE_EPOCH;
            default -> ClusterProtocol.GAP;
        };
    }

    private int applyRequest(final int kind, final DirectBuffer buffer, final int body, final int bodyLength) {
        switch (kind) {
            case ClusterProtocol.COMMAND -> {
                if (commandNumber > ClusterProtocol.FILL_ID_COMMAND_LIMIT) {
                    return refuseExhausted(buffer, body);
                }
                applyCommand(buffer, body);
            }
            case ClusterProtocol.SUSPENDED -> {
                // T-0520: an order that entered suspended. The engine never sees it, and the block is
                // not read: the record's kind says what the entry is, past the fill id's range too.
                output.suspended();
            }
            case ClusterProtocol.COLLAR -> {
                collarSet = true;
                collarProtection = buffer.getInt(body);
                collarWidthBps = buffer.getInt(body + 4);
                collarReference = buffer.getInt(body + 8);
                applyCollar(venue().instruments());
            }
            case ClusterProtocol.SUSPENDED_END -> output.headerOnly(ClusterProtocol.OUT_SUSPENDED_END);
            case ClusterProtocol.SESSION_LOGON, ClusterProtocol.SESSION_LOGOFF ->
                    output.headerOnly(ClusterProtocol.OUT_SESSION);
            case ClusterProtocol.ALIVE -> output.headerOnly(ClusterProtocol.OUT_ALIVE);
            default -> migrate(kind, buffer, body, bodyLength);
        }
        return ClusterProtocol.APPLIED;
    }

    /// T-0511: a fork starts a new incarnation in this log, at this command. Refused, changing
    /// nothing, if its number is 0 or has the low bits of an incarnation the log has had (an
    /// `ExecID` holds only those).
    private int fork(final long proposed, final long boundary, final long position) {
        if (!LogIncarnations.isValid(proposed) || incarnations.clashes(proposed)) {
            LOG.warn("Fork to incarnation {} refused: 0 or -1, or its low 60 bits are those of an incarnation of this "
                    + "log", Long.toHexString(proposed));
            return ClusterProtocol.REFUSED;
        }
        long parent = incarnations.current();
        incarnations.add(proposed, commandNumber, position, boundary, output.eventNumber() + 1);
        incarnation = proposed;
        incarnationCount = incarnations.size();
        output.incarnation(proposed);
        output.incarnationChanged(parent, commandNumber, position, boundary);
        LOG.info("Log forked at command {}: incarnation {} -> {}, restore boundary {} (shard {})", commandNumber,
                Long.toHexString(parent), Long.toHexString(proposed), boundary, shard);
        return ClusterProtocol.APPLIED;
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
                    shard, ClusterProtocol.FILL_ID_COMMAND_LIMIT);
        }
        commandView.putBytes(0, buffer, body, ClusterProtocol.COMMAND_LENGTH);
        MatchingCommand command = codec.decodeCommand(commandBuffer, 0);
        int type = command.commandType();
        boolean order = type == CommandType.NEW_ORDER.wireValue();
        if (!order && type != CommandType.CANCEL.wireValue() && type != CommandType.CANCEL_REPLACE.wireValue()) {
            LOG.error("Command {} of type {} not applied: shard {} is past the last command a fill id holds",
                    commandNumber, type, shard);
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
        output.echoClOrdId(command.orderId(), commandView, CLORDID_OFFSET);
        try {
            output.send(exhaustedEvent);
        } finally {
            output.echoClOrdId(0L, commandView, CLORDID_OFFSET);
        }
        return ClusterProtocol.APPLIED;
    }

    // The verdict's ordinal is only part of an in-memory key, compared with the previous one;
    // it is never stored or sent.
    /// Logs a refused request (a stale epoch, a gap) once for each producer, epoch and verdict in a
    /// row, not once per resend. Duplicates are routine resends and are not logged.
    @SuppressWarnings("EnumOrdinal")
    private void warnRefused(final int producer, final int epoch, final long request,
            final ProducerMarks.Verdict verdict) {
        if (verdict == ProducerMarks.Verdict.DUPLICATE) {
            return;
        }
        long key = ((long) producer << 40) ^ ((long) epoch << 8) ^ verdict.ordinal();
        if (key != lastRefusal) {
            lastRefusal = key;
            LOG.warn("Refused request {} of producer {} epoch {}: {} (last applied epoch {})", request, producer,
                    epoch, verdict, marks.epoch(producer));
        }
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
        commandView.putBytes(0, buffer, body, ClusterProtocol.COMMAND_LENGTH);
        MatchingCommand command = codec.decodeCommand(commandBuffer, 0);
        // T-0523 (ADR 061, section 1): a venue command at or below its producer's mark is passed over.
        if (!venueMarks.admit(command)) {
            LOG.debug("Venue command {} of type {} passed over at command {}: at or below its producer's mark",
                    command.orderId(), command.commandType(), commandNumber);
            return;
        }
        DayState day = venue().instruments().day();
        long closedBefore = day.closedDate();
        // T-0269: the order's events carry the command's ClOrdID (the matching engine leaves it out).
        output.echoClOrdId(command.orderId(), commandView, CLORDID_OFFSET);
        try {
            venue().instruments().dispatch(commandNumber, command);
        } finally {
            output.echoClOrdId(0L, commandView, CLORDID_OFFSET);
        }
        if (controlAck.set(command, commandNumber, clockNanos)) {
            output.send(controlAck);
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
                .leavesQuantity(commandNumber)
                .executionTimestampNs(clockNanos)
                .clOrdId("");
        output.send(stateAck);
    }

    /// Source: a tap record for each instrument being copied out that the command changes. T-0520:
    /// the record holds the command alone; a new order's client block stays in this shard's log.
    private void tap(final MatchingCommand command, final DirectBuffer buffer, final int body) {
        for (Int2ObjectHashMap<long[]>.EntryIterator it = tapped.entrySet().iterator(); it.hasNext();) {
            it.next();
            int instrumentId = it.getIntKey();
            if (MatchingInstruments.affects(command, instrumentId)) {
                migrationScratch.putLong(0, commandNumber);
                migrationScratch.putLong(8, clockNanos);
                migrationScratch.putBytes(16, buffer, body, ClusterProtocol.COMMAND_LENGTH);
                output.migration(ClusterProtocol.MIG_TAP, instrumentId, migrationScratch, 0,
                        16 + ClusterProtocol.COMMAND_LENGTH);
                it.getValue()[0] = commandNumber;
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
            migrationScratch.putLong(0, commandNumber);
            migrationScratch.putInt(8, copy.length);
            migrationScratch.putInt(12, offset);
            migrationScratch.putBytes(16, copy, offset, chunk);
            output.migration(ClusterProtocol.MIG_COPY, instrumentId, migrationScratch, 0, 16 + chunk);
        }
        tapped.put(instrumentId, new long[] {commandNumber});
        LOG.info("Migration of instrument {}: copied at command {} ({} bytes); tapping its commands", instrumentId,
                commandNumber, copy.length);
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
        output.migration(ClusterProtocol.MIG_FENCED, instrumentId, migrationScratch, 0, 8);
        instruments.retire(instrumentId);
        LOG.info("Migration of instrument {}: fenced at command {}, last tapped {}", instrumentId, commandNumber,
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
            instruments.restoreInstrument(instrumentId, arrival.copy, commandNumber);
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
                instrumentId, commandNumber, copiedAt, total);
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
        commandView.putBytes(0, buffer, at + 16, ClusterProtocol.COMMAND_LENGTH);
        MatchingCommand command = codec.decodeCommand(commandBuffer, 0);
        AdminCommandProcessor admin = venue().admin();
        long ownTime = clockNanos;
        clockNanos = sourceTime;
        output.muted(true);
        if (admin != null) {
            admin.recordingFills(false);
        }
        try {
            instruments.dispatchTo(instrumentId, commandNumber, command);
        } finally {
            if (admin != null) {
                admin.recordingFills(true);
            }
            output.muted(false);
            clockNanos = ownTime;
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
        LOG.info("Migration of instrument {}: trades on this shard from command {}", instrumentId, commandNumber);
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
        LOG.warn("Migration of instrument {} refused at command {}: {}", instrumentId, commandNumber, why);
        record(ClusterProtocol.MIG_REFUSED, instrumentId);
    }

    private void record(final int subtype, final int instrumentId) {
        migrationScratch.putLong(0, commandNumber);
        output.migration(subtype, instrumentId, migrationScratch, 0, 8);
    }

    /// T-0266: a consumer the members were not started with joins the output stream.
    private void addDestination(final String destination) {
        if (!outputChannel.contains("control-mode=manual")) {
            return; // a channel that names its one consumer: there is nothing to add to
        }
        if (outputDestinations.contains(destination) || !addedDestinations.add(destination)) {
            return;
        }
        ExclusivePublication publication = outputPublication;
        if (publication != null) {
            publication.addDestination(destination);
        }
        LOG.info("Output stream: destination {} added", destination);
    }

    /// T-0266: a market-data record of every book and trading state of the shard, in instrument order,
    /// then the end of the refresh with the requester's token.
    ///
    /// T-0511: the refresh writes records, so it takes a command number of its own, on every member.
    /// With no incarnation yet it writes nothing, and the consumer asks again.
    private void refreshMarketData(final long token, final long position) {
        if (incarnations.isEmpty()) {
            return;
        }
        long number = nextCommandNumber();
        output.beginEntry(number, position);
        venue().instruments().refreshMarketData();
        output.refreshed(token);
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

    private void ack(final ClientSession session, final int producer, final int epoch, final long request,
            final int outcome, final long applied) {
        ackBuffer.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.ACK));
        ackBuffer.putInt(ClusterProtocol.PRODUCER_OFFSET, producer);
        ackBuffer.putInt(ClusterProtocol.EPOCH_OFFSET, epoch);
        ackBuffer.putLong(ClusterProtocol.REQUEST_OFFSET, request);
        ackBuffer.putInt(ClusterProtocol.ACK_OUTCOME_OFFSET, outcome);
        ackBuffer.putLong(ClusterProtocol.ACK_COMMAND_OFFSET, applied);
        ackBuffer.putLong(ClusterProtocol.ACK_EVENT_OFFSET, output.eventNumber());
        // On a follower the session's offer does nothing. If the leader cannot send it, the client
        // resends and is told DUPLICATE.
        for (int attempt = 0; attempt < 3; attempt++) {
            if (session.offer(ackBuffer, 0, ClusterProtocol.ACK_LENGTH) > 0) {
                return;
            }
        }
    }

    private void digest() {
        byte[] bytes = snapshotState();
        CRC32 crc = new CRC32();
        crc.update(bytes);
        SnapshotBuffer canonical = SnapshotBuffer.forWriting().reset(true);
        VenueSnapshots.write(canonical, commandNumber, venue().instruments(), venue().admin());
        CRC32 canonicalCrc = new CRC32();
        canonicalCrc.update(canonical.toByteArray());
        canonicalDigest = canonicalCrc.getValue();
        stateDigest = crc.getValue();
        digestCommandNumber = commandNumber;
        LOG.info("State digest at command {}: {} ({} bytes)", commandNumber, Long.toHexString(crc.getValue()),
                bytes.length);
    }

    @Override
    public int doBackgroundWork(final long nowNs) {
        return output.doWork();
    }

    @Override
    public void onTimerEvent(final long correlationId, final long timestamp) {
        // The engine schedules no cluster timers: the market's boundaries are commands (ADR-040).
    }

    @Override
    public void onTakeSnapshot(final ExclusivePublication snapshotPublication) {
        long started = System.nanoTime();
        byte[] bytes = snapshotState();
        writeSnapshot(snapshotPublication::offer, bytes);
        LOG.info("Snapshot at command {}: {} bytes in {} µs", commandNumber, bytes.length,
                (System.nanoTime() - started) / 1_000);
    }

    /// The member's state, as its snapshot holds it.
    ///
    /// @return the state's bytes
    byte[] snapshotState() {
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(false);
        writeState(out);
        return out.toByteArray();
    }

    /// Writes a snapshot: a header with [#SNAPSHOT_MAGIC] and the state's length, then the state in
    /// chunks of [#SNAPSHOT_CHUNK] bytes.
    ///
    /// @param publication where the snapshot goes
    /// @param bytes the state ([#snapshotState])
    static void writeSnapshot(final SnapshotPublication publication, final byte[] bytes) {
        UnsafeBuffer header = new UnsafeBuffer(new byte[8]);
        header.putInt(0, SNAPSHOT_MAGIC);
        header.putInt(4, bytes.length);
        offerFully(publication, header, 0, 8);
        UnsafeBuffer data = new UnsafeBuffer(bytes);
        for (int position = 0; position < bytes.length; position += SNAPSHOT_CHUNK) {
            offerFully(publication, data, position, Math.min(SNAPSHOT_CHUNK, bytes.length - position));
        }
    }

    private void writeState(final SnapshotBuffer out) {
        MatchingVenue current = venue();
        out.putInt(SNAPSHOT_MAGIC).putInt(SNAPSHOT_VERSION).putLong(commandNumber).putLong(output.eventNumber());
        out.putLong(output.marketDataNumber());
        out.putLong(output.lastOutputPosition());
        incarnations.write(out);
        out.putInt(addedDestinations.size());
        for (final String destination : addedDestinations) {
            byte[] bytes = destination.getBytes(StandardCharsets.US_ASCII);
            out.putInt(bytes.length).putBytes(bytes);
        }
        out.putBoolean(collarSet).putInt(collarProtection).putInt(collarWidthBps).putInt(collarReference);
        marks.write(out);
        venueMarks.write(out);
        writeMigrations(out, current.instruments());
        VenueSnapshots.write(out, commandNumber, current.instruments(), current.admin());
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

    private void loadSnapshot(final Image image, final MatchingVenue built) {
        SnapshotAssembler assembler = new SnapshotAssembler();
        while (!assembler.complete()) {
            if (image.poll(assembler, 16) == 0) {
                if (image.isEndOfStream() || image.isClosed()) {
                    throw new IllegalStateException("Snapshot ended after " + assembler.filled + " of "
                            + assembler.expected + " bytes");
                }
                Thread.onSpinWait();
            }
        }
        restoreState(assembler.bytes(), built);
    }

    /// Restores the member's state from a snapshot's bytes ([#snapshotState]), into a venue just
    /// built.
    ///
    /// @param bytes the state
    /// @param built the venue
    /// @throws IllegalStateException if the bytes are not a snapshot of a supported version, or its
    ///         venue is at another command than the service
    void restoreState(final byte[] bytes, final MatchingVenue built) {
        SnapshotBuffer in = SnapshotBuffer.forReading(bytes, 0, bytes.length);
        int magic = in.getInt();
        int version = in.getInt();
        if (magic != SNAPSHOT_MAGIC) {
            throw new IllegalStateException("Not a matching service snapshot");
        }
        // T-0511: an earlier version has no log incarnation, and is refused, never read.
        if (version != SNAPSHOT_VERSION) {
            throw new IllegalStateException("Matching service snapshot of version " + version + ": this release "
                    + "reads version " + SNAPSHOT_VERSION + " only. The cluster directory is of another release; "
                    + "the upgrade needs new directories (RELEASES.md).");
        }
        commandNumber = in.getLong();
        output.restoreEventNumber(in.getLong());
        output.restoreMarketDataNumber(in.getLong());
        output.restoreLastOutputPosition(in.getLong());
        incarnations.read(in);
        incarnation = incarnations.current();
        incarnationCount = incarnations.size();
        rootIncarnation = incarnations.first();
        output.incarnation(incarnation);
        output.snapshotRestored();
        readDestinations(in, in.getInt());
        collarSet = in.getBoolean();
        collarProtection = in.getInt();
        collarWidthBps = in.getInt();
        collarReference = in.getInt();
        marks.read(in);
        venueMarks.read(in);
        readMigrations(in);
        int[] retired = readIds(in);
        int[] shadows = readIds(in);
        int venueOffset = in.position();
        byte[] venueBytes = new byte[bytes.length - venueOffset];
        System.arraycopy(bytes, venueOffset, venueBytes, 0, venueBytes.length);
        long restored = VenueSnapshots.restore(venueBytes, built.instruments(), built.admin());
        if (restored != commandNumber) {
            throw new IllegalStateException("Snapshot venue at command " + restored + ", service at " + commandNumber);
        }
        built.instruments().restoreMigrationState(retired, shadows);
        applyCollar(built.instruments());
        LOG.info("Restored snapshot at command {} ({} bytes)", commandNumber, bytes.length);
    }

    private void readDestinations(final SnapshotBuffer in, final int added) {
        addedDestinations.clear();
        for (int i = 0; i < added; i++) {
            byte[] destination = new byte[in.getInt()];
            in.getBytes(destination);
            addedDestinations.add(new String(destination, StandardCharsets.US_ASCII));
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

    /// Where a snapshot is written: the snapshot publication's offer.
    @FunctionalInterface
    interface SnapshotPublication {

        /// Offers part of the snapshot.
        ///
        /// @param buffer the bytes
        /// @param offset where they start
        /// @param length how many
        /// @return the new position, or a negative [Publication] code
        long offer(DirectBuffer buffer, int offset, int length);
    }

    /// Collects a snapshot's fragments ([#writeSnapshot]): its header, then the state.
    static final class SnapshotAssembler implements FragmentHandler {
        private final ExpandableArrayBuffer received = new ExpandableArrayBuffer(SNAPSHOT_CHUNK);
        private int expected = -1;
        private int filled;

        @Override
        public void onFragment(final DirectBuffer buffer, final int offset, final int length, final Header header) {
            if (expected < 0) {
                if (buffer.getInt(offset) != SNAPSHOT_MAGIC) {
                    throw new IllegalStateException("Not a matching service snapshot");
                }
                expected = buffer.getInt(offset + 4);
            } else {
                received.putBytes(filled, buffer, offset, length);
                filled += length;
            }
        }

        /// How many bytes of the state have arrived.
        ///
        /// @return the count
        int filled() {
            return filled;
        }

        /// Whether the header and every byte of the state have arrived.
        ///
        /// @return whether complete
        boolean complete() {
            return expected >= 0 && filled >= expected;
        }

        /// The state received.
        ///
        /// @return its bytes
        byte[] bytes() {
            byte[] bytes = new byte[filled];
            received.getBytes(0, bytes);
            return bytes;
        }
    }

    /// Offers a part of a snapshot until the publication takes it.
    ///
    /// @param publication the snapshot publication
    /// @param buffer the bytes
    /// @param offset where they start
    /// @param length how many
    /// @throws IllegalStateException if the publication is closed, full, or refuses it for a second
    static void offerFully(final SnapshotPublication publication, final DirectBuffer buffer,
            final int offset, final int length) {
        long deadline = System.nanoTime() + OFFER_TIMEOUT_NANOS;
        while (true) {
            long result = publication.offer(buffer, offset, length);
            if (result > 0) {
                return;
            }
            if (result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED
                    || System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("Snapshot publication refused: " + result);
            }
            Thread.onSpinWait();
        }
    }

    @Override
    public void onRoleChange(final Cluster.Role newRole) {
        role = newRole;
        output.leader(newRole == Cluster.Role.LEADER);
        recordRole(newRole);
        LOG.info("Matching service role: {}", newRole);
    }

    /// Writes this member's role to `role`, beside its cluster directory, for the orchestrator and
    /// operators: the cluster, not the orchestrator, chooses the leader (ADR 041), which they observe.
    /// Only on a role change, so off the per-command path.
    private void recordRole(final Cluster.Role newRole) {
        Cluster current = cluster;
        if (current == null) {
            return;
        }
        Path file = roleFile(current.context().clusterDir());
        try {
            Path temporary = file.resolveSibling("role.tmp");
            Files.writeString(temporary, newRole.name());
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException e) {
            LOG.warn("Could not record the role {} in {}: {}", newRole, file, e.toString());
        }
    }

    /// Where a member records its role: `role`, beside its cluster directory.
    ///
    /// @param clusterDir the member's cluster directory
    /// @return the file
    public static Path roleFile(final File clusterDir) {
        File parent = clusterDir.getAbsoluteFile().getParentFile();
        return (parent != null ? parent : clusterDir).toPath().resolve("role");
    }

    @Override
    public void onTerminate(final Cluster clusterArg) {
        ExclusivePublication publication = outputPublication;
        if (publication != null) {
            publication.close();
        }
    }

    /// The CRC of this member's state at the last [#DIGEST] request.
    ///
    /// @return the digest, 0 before any
    public long stateDigest() {
        return stateDigest;
    }

    /// The CRC of the venue's canonical snapshot (clock-derived values as 0) at the last [#DIGEST]
    /// request: comparable with a venue that applied the same commands outside the cluster.
    ///
    /// @return the digest, 0 before any
    public long canonicalDigest() {
        return canonicalDigest;
    }

    /// The log position of the last message applied: the bytes of log so far.
    ///
    /// @return the position
    public long logPosition() {
        return logPosition;
    }

    /// The command number of the last [#DIGEST] request.
    ///
    /// @return the command number
    public long digestCommandNumber() {
        return digestCommandNumber;
    }

    /// This member's role, as the service last saw it.
    ///
    /// @return the role
    public Cluster.Role role() {
        return role;
    }

    /// T-0511: sets the shard whose log this is, before the service starts. Its records carry it.
    ///
    /// @param shardArg the shard
    public void shard(final int shardArg) {
        this.shard = shardArg;
        output.shard(shardArg);
    }

    /// T-0511: copies an output record that the member's ring still holds, in a test.
    ///
    /// @param number the record's number
    /// @param target where to copy it, from offset 0
    /// @return the record's length
    int outputRecord(final long number, final org.agrona.MutableDirectBuffer target) {
        return output.read(number, target);
    }

    /// T-0511: the log's incarnation. The same on every member, after a restart from the log and
    /// after a restart from a snapshot. May be read from any thread.
    ///
    /// @return the incarnation, 0 until a client's proposal was applied
    public long incarnation() {
        return incarnation;
    }

    /// T-0511: how many incarnations the log has had: 1, and one more for each fork of a restored
    /// log. May be read from any thread.
    ///
    /// @return the count, 0 until a client's proposal was applied
    public int incarnationCount() {
        return incarnationCount;
    }

    /// T-0511: how many requests of another format version this member has refused. May be read
    /// from any thread.
    ///
    /// @return the count
    public long otherVersionRequests() {
        return otherVersionRequests;
    }

    /// T-0520: the requests that were not read because their length is not one their kind can have.
    ///
    /// @return the count since the member started
    public long malformedRequests() {
        return malformedRequests;
    }

    /// T-0543: replay requests that this member refused as the leader, because its ring no longer
    /// held their first record. May be read from any thread.
    ///
    /// @return the count
    public long replayRefusals() {
        return replayRefusals;
    }

    /// T-0511: the share of the fill id's command numbers that the shard has used, 0 to 1, and 1
    /// past it: nothing reaches the matching engine then. May be read from any thread.
    ///
    /// @return the share used
    public double commandRangeUsed() {
        return Math.min(1.0, (double) commandNumber / (double) ClusterProtocol.FILL_ID_COMMAND_LIMIT);
    }

    /// T-0511: gives the log an incarnation without a proposal, in a unit test of something else:
    /// no command number is taken and no record written.
    ///
    /// @param incarnationArg the incarnation
    void incarnationForTest(final long incarnationArg) {
        incarnations.add(incarnationArg, 0L, 0L, 0L, output.eventNumber() + 1);
        rootIncarnation = incarnations.first();
        incarnation = incarnationArg;
        incarnationCount = incarnations.size();
        output.incarnation(incarnationArg);
    }

    /// T-0511: starts the shard's command numbers at a later one, in a test of the fill id's range.
    ///
    /// @param commandNumberArg the last command number taken
    void commandNumberForTest(final long commandNumberArg) {
        this.commandNumber = commandNumberArg;
    }

    /// The command number of the last command applied.
    ///
    /// @return the command number; read from another thread it may be a moment old
    public long commandNumber() {
        return commandNumber;
    }

    /// The service thread's id, for allocation measurement.
    ///
    /// @return the id, -1 before start
    public long serviceThreadId() {
        return serviceThreadId;
    }

    /// The number of the last event of the output stream.
    ///
    /// @return the event number; read from another thread it may be a moment old
    public long eventNumber() {
        return output.eventNumber();
    }

    /// How many output offers the leader gave up on since start.
    ///
    /// @return the count
    public long outputOfferFailures() {
        return output.offerFailures();
    }

    /// T-0533: the session of a detached service's entries: nothing is sent to anyone.
    private static final class NoSession implements ClientSession {
        private static final NoSession INSTANCE = new NoSession();

        @Override
        public long id() {
            return 0L;
        }

        @Override
        public int responseStreamId() {
            return 0;
        }

        @Override
        public String responseChannel() {
            return "";
        }

        @Override
        public byte[] encodedPrincipal() {
            return new byte[0];
        }

        @Override
        public void close() {
            // Nothing to close.
        }

        @Override
        public boolean isClosing() {
            return false;
        }

        @Override
        public long offer(final DirectBuffer buffer, final int offset, final int length) {
            return 1L;
        }

        @Override
        public long offer(final DirectBufferVector[] vectors) {
            return 1L;
        }

        @Override
        public long tryClaim(final int length, final BufferClaim bufferClaim) {
            return Publication.CLOSED;
        }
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
