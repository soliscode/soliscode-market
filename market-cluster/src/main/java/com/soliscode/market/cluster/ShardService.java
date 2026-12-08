/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;

import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.matching.SnapshotBuffer;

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

/// T-0616 (ADR 041, ADR 054) — one shard of the venue as an Aeron Cluster service, whatever it
/// runs: what every shard does alike, on every member, around its service's own commands. A
/// matching shard ([MatchingClusteredService]) and RFQ's (#614) extend it.
///
/// Each ingress message is one request ([ClusterProtocol]). A numbered request is checked against
/// its producer's marks ([ProducerMarks]); a new one gets the next command number, the shard's own
/// gap-free sequence (the log position is a byte offset), and is applied, by the shard for its
/// shared kinds ([ClusterProtocol#isShared]) and by the service for the others. What it writes goes
/// to the [OutputStream], which only the leader publishes, and the leader acknowledges the request to
/// the client that sent it.
///
/// The snapshot holds the command number, the event number, the market-data number (T-0266), the
/// position of the last entry that wrote output and the log's incarnations (T-0511), the
/// destinations added, the service's settings, the producer and venue marks, then the service's
/// state. Its version is the service's ([#snapshotVersion]).
///
/// **The log incarnation** (T-0511, ADR 054): a client proposes it ([ClusterProtocol#INCARNATION]),
/// and the first proposal applied is the shard's ([LogIncarnations]). Until then a numbered request
/// is refused and nothing writes output. Every entry that writes output takes a command number, so
/// each record's identity `(incarnation, shard, command number, count)` comes from the log alone. A
/// [ClusterProtocol#FORK] starts a new incarnation in a restored log.
///
/// **A request of another format version** is acknowledged [ClusterProtocol#WRONG_VERSION] and
/// changes nothing. It never stops the member: an entry in the log is replayed at every start.
///
/// Thread safety: Aeron calls every method on the service thread, and so are the hooks called, but
/// [#recordShape], a constant, which the recorder calls from its own thread.
/// [#stateDigest], the counters and [#serviceThreadId] may be read from any thread.
public abstract class ShardService implements ClusteredService {

    /// Ingress kind of a state digest request ([ClusterProtocol#DIGEST]).
    public static final int DIGEST = ClusterProtocol.DIGEST;

    /// The first int of a snapshot, and of its header: `MCSV`.
    static final int SNAPSHOT_MAGIC = 0x4D43_5356;

    private static final Logger LOG = LoggerFactory.getLogger(ShardService.class);
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final int SNAPSHOT_CHUNK = 64 * 1024;
    private static final long OFFER_TIMEOUT_NANOS = 1_000_000_000L;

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
    private final UnsafeBuffer ackBuffer = new UnsafeBuffer(new byte[ClusterProtocol.ACK_LENGTH]);
    private final LogIncarnations incarnations = new LogIncarnations();
    private final UnsafeBuffer replyBuffer = new UnsafeBuffer(new byte[ClusterProtocol.REPLY_LENGTH]);

    private @Nullable Cluster cluster;
    private @Nullable ExclusivePublication outputPublication;
    private long clockNanos;
    private volatile long commandNumber;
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
    private volatile Cluster.Role role = Cluster.Role.FOLLOWER;

    /// Creates the shard.
    ///
    /// @param outputChannelArg the output stream's channel (published by the leader)
    /// @param outputDestinationsArg the consumers' endpoints (`aeron:udp?endpoint=host:port`) of a
    ///        manual multi-destination channel; empty for a channel that names its one consumer
    /// @param outputStreamIdArg its stream id
    /// @param outputRingCapacity how many events each member keeps for replay; a power of two
    /// @param writer writes the service's events into their records
    protected ShardService(final String outputChannelArg, final List<String> outputDestinationsArg,
            final int outputStreamIdArg, final int outputRingCapacity, final EventWriter writer) {
        this.outputChannel = outputChannelArg;
        this.outputDestinations = List.copyOf(outputDestinationsArg);
        this.outputStreamId = outputStreamIdArg;
        this.ringCapacity = outputRingCapacity;
        this.output = new OutputStream(outputRingCapacity, writer);
        this.output.forks(incarnations::forkRecordAfter);
    }

    // ---- The service's hooks, each called on the service thread ----

    /// The service's name, for its log lines and refusals: "Matching service", for instance.
    ///
    /// @return the name, capitalised
    protected abstract String serviceName();

    /// Whether a message of a kind that is not shared has a length its kind can have. A kind the
    /// service does not know is whole, so that it reaches [#applyServiceUnnumbered] and is ignored.
    ///
    /// @param kind the kind, without its format version
    /// @param buffer the message
    /// @param offset where it starts
    /// @param length its length, header included, at most [#maxRequestLength]
    /// @return whether the service may read its body
    protected abstract boolean wholeServiceEntry(int kind, DirectBuffer buffer, int offset, int length);

    /// Whether a kind of the service's is a numbered request: kept in its producer's outbox, and
    /// acknowledged.
    ///
    /// @param kind the kind
    /// @return whether numbered
    protected abstract boolean isServiceNumbered(int kind);

    /// Applies a numbered request of the service's, after the shard has taken its command number
    /// and started its output entry.
    ///
    /// @param kind the kind
    /// @param buffer the message
    /// @param body where its body starts
    /// @param bodyLength the body's length
    /// @return the outcome to acknowledge ([ClusterProtocol#APPLIED], ...)
    protected abstract int applyServiceRequest(int kind, DirectBuffer buffer, int body, int bodyLength);

    /// Applies a request of the service's that is not numbered. One that writes records starts its
    /// entry with [#beginUnnumberedEntry] first.
    ///
    /// @param kind the kind
    /// @param buffer the message
    /// @param offset where it starts, header included
    /// @param length its length
    /// @param position the log position at which its entry ends
    /// @return `false` for a kind the service does not know: the shard logs it and ignores it
    protected abstract boolean applyServiceUnnumbered(int kind, DirectBuffer buffer, int offset, int length,
            long position);

    /// Builds the service's state, empty, before a snapshot is restored into it.
    protected abstract void createService();

    /// Starts the service, after its state is built and restored; the output is muted during the
    /// call, since a member's start-up announcements are not in the log.
    protected abstract void startService();

    /// Writes the service's settings, between the destinations and the producer marks.
    ///
    /// @param out the snapshot
    protected abstract void writeServiceSettings(SnapshotBuffer out);

    /// Reads what [#writeServiceSettings] wrote.
    ///
    /// @param in the snapshot
    protected abstract void readServiceSettings(SnapshotBuffer in);

    /// Writes the service's state, after the venue marks: the snapshot's end.
    ///
    /// @param out the snapshot
    protected abstract void writeServiceState(SnapshotBuffer out);

    /// Reads what [#writeServiceState] wrote.
    ///
    /// @param in the snapshot, at the service's state
    /// @param bytes the whole snapshot
    protected abstract void readServiceState(SnapshotBuffer in, byte[] bytes);

    /// The version of the service's snapshot: a snapshot of another one is refused.
    ///
    /// @return the version
    protected abstract int snapshotVersion();

    /// The service's canonical state (clock-derived values as 0), for [#canonicalDigest]: comparable
    /// with a service that applied the same commands outside the cluster.
    ///
    /// @return its bytes
    protected abstract byte[] canonicalState();

    /// T-0533: a second service of the same shard with a state of its own and no cluster behind it,
    /// for the member's recorder, built as this one was and sharing nothing with it.
    ///
    /// @return the service, not started
    protected abstract ShardService detachedCopy();

    /// The lengths of the service's output records, for the readers of its output recording
    /// ([OutputRecording#isRecord]): the shortest body of its [ClusterProtocol#OUT_EVENT] record (T-0616)
    /// and its longest record (T-0614, ADR 066 section 3), which its event writer's `maxRecordLength` must
    /// equal. A constant: the recorder calls it from its own thread.
    ///
    /// @return the shape
    protected abstract RecordShape recordShape();

    /// T-0614 (ADR 066, section 3): the service's longest request, header included, which its clients'
    /// [CommandWriter#maxRequestLength] must equal. A constant.
    ///
    /// @return the length; matching's [ClusterProtocol#MAX_MESSAGE_LENGTH] by default
    protected int maxRequestLength() {
        return ClusterProtocol.MAX_MESSAGE_LENGTH;
    }

    /// Told each command number as it is taken, by any entry.
    ///
    /// @param number the number
    protected void onCommandNumber(final long number) {
        // A service with no range to watch does nothing.
    }

    // ---- What the shard gives its service ----

    /// The output stream, to which the service sends its events and records.
    ///
    /// @return the stream
    protected final OutputStream output() {
        return output;
    }

    /// The log time of the entry being applied, in nanoseconds: the service's clock.
    ///
    /// @return the time
    protected final long logTime() {
        return clockNanos;
    }

    /// Sets the log time for a while (a move's commands are applied at the source's time).
    ///
    /// @param nanos the time
    protected final void logTime(final long nanos) {
        this.clockNanos = nanos;
    }

    /// The shard, as [#shard(int)] set it.
    ///
    /// @return the shard
    protected final int shardNumber() {
        return shard;
    }

    /// T-0523 (ADR 061, section 1): admits a venue command by its id, raising its producer's mark;
    /// called by the service where it reads the command.
    ///
    /// @param venueCommandId the command's venue id, 0 for none
    /// @return `false` if the command is at or below its producer's mark, and is to be passed over
    protected final boolean admitVenueCommand(final long venueCommandId) {
        return venueMarks.admit(venueCommandId);
    }

    /// Starts the output entry of a request that is not numbered but writes records (T-0511: a
    /// book refresh). With no incarnation it changes nothing: nothing is written before one.
    ///
    /// @param position the log position at which the entry ends
    /// @return whether the entry was started, with a command number of its own
    protected final boolean beginUnnumberedEntry(final long position) {
        if (incarnations.isEmpty()) {
            return false;
        }
        output.beginEntry(nextCommandNumber(), position);
        return true;
    }

    // ---- The recorder's view (T-0533) ----

    /// T-0533: starts a detached service as a member's start does, without a cluster: builds the
    /// service's state, restores the snapshot if there is one, and starts the service with its
    /// announcements muted.
    ///
    /// @param snapshot a snapshot's state ([#snapshotState]), or `null` to start from an empty log
    final void startDetached(final byte @Nullable [] snapshot) {
        createService();
        if (snapshot != null) {
            restoreState(snapshot);
        }
        output.muted(true);
        startService();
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
    final void applyLogged(final long timestamp, final DirectBuffer buffer, final int offset, final int length,
            final Header header) {
        onSessionMessage(NoSession.INSTANCE, timestamp, buffer, offset, length, header);
    }

    /// T-0533: the handover of the output recording's publication, for the member's recorder.
    ///
    /// @return the handover
    final RecordingHandover recordingHandover() {
        return output.handover();
    }

    /// T-0533: the log's first incarnation, which names the log and its output recording.
    ///
    /// @return the incarnation, 0 until the log has one
    public final long rootIncarnation() {
        return rootIncarnation;
    }

    /// T-0533: the log position of the last entry that the service has started to apply. It is
    /// committed: the service is given nothing else.
    ///
    /// @return the position
    public final long appliedPosition() {
        return logPosition;
    }

    // ---- The cluster's calls ----

    @Override
    public final void onStart(final Cluster clusterArg, final @Nullable Image snapshotImage) {
        this.cluster = clusterArg;
        this.serviceThreadId = Thread.currentThread().threadId();
        // T-0533: the snapshot's position, or 0: what the member has applied before any client message.
        // The recorder's filler applies the log up to here.
        this.logPosition = clusterArg.logPosition();
        createService();
        if (snapshotImage != null) {
            loadSnapshot(snapshotImage);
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
        startService();
        output.muted(false);
        LOG.info("{} started: member {}, role {}, shard {}, incarnation {}, command {}, event {}", serviceName(),
                clusterArg.memberId(), clusterArg.role(), shard, Long.toHexString(incarnation), commandNumber,
                output.eventNumber());
    }

    /// The destinations the output publication starts with: those configured, then those consumers
    /// added through the log ([ClusterProtocol#ADD_OUTPUT_DESTINATION]) that are not configured.
    ///
    /// @return the destinations, in order
    final List<String> startDestinations() {
        List<String> destinations = new ArrayList<>(outputDestinations);
        for (final String destination : addedDestinations) {
            if (!outputDestinations.contains(destination)) {
                destinations.add(destination);
            }
        }
        return destinations;
    }

    @Override
    public final void onSessionOpen(final ClientSession session, final long timestamp) {
        // Clients are the session and admin processes; nothing to do.
    }

    @Override
    public final void onSessionClose(final ClientSession session, final long timestamp,
            final CloseReason closeReason) {
        // Their marks stay: a producer that reconnects resends under the same epoch.
    }

    @Override
    public final void onSessionMessage(final ClientSession session, final long timestamp, final DirectBuffer buffer,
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
        boolean whole = ClusterProtocol.isShared(kind) ? ClusterProtocol.wholeEntry(kind, buffer, offset, length)
                : length <= maxRequestLength() && wholeServiceEntry(kind, buffer, offset, length);
        boolean numbered = isNumbered(kind);
        if (!whole && !numbered) {
            dropMalformed(kind, length);
            return;
        }
        if (numbered) {
            onLoggedRequest(session, kind, buffer, offset, whole ? length : -length, position);
            return;
        }
        onUnnumbered(session, kind, buffer, offset, length, timestamp, position);
    }

    /// A request that is not numbered: the shard's own kinds, then the service's.
    private void onUnnumbered(final ClientSession session, final int kind, final DirectBuffer buffer,
            final int offset, final int length, final long timestamp, final long position) {
        int body = offset + ClusterProtocol.HEADER_LENGTH;
        switch (kind) {
            case ClusterProtocol.INCARNATION -> propose(session, buffer, offset, position);
            case ClusterProtocol.FORK -> onFork(session, buffer, offset, position);
            case ClusterProtocol.OPEN_EPOCH -> openEpoch(session, buffer, offset, timestamp, position);
            case ClusterProtocol.REPLAY -> replay(session, buffer, offset);
            case ClusterProtocol.ADD_OUTPUT_DESTINATION -> addDestination(buffer.getStringAscii(body));
            case ClusterProtocol.DIGEST -> digest();
            default -> {
                if (!applyServiceUnnumbered(kind, buffer, offset, length, position)) {
                    LOG.warn("Unknown ingress kind {} from producer {}; ignored", kind,
                            buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET));
                }
            }
        }
    }

    /// Whether a kind is a numbered request: kept in its producer's outbox, and acknowledged.
    private boolean isNumbered(final int kind) {
        return switch (kind) {
            case ClusterProtocol.SESSION_LOGON, ClusterProtocol.SESSION_LOGOFF, ClusterProtocol.ALIVE -> true;
            default -> !ClusterProtocol.isShared(kind) && isServiceNumbered(kind);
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

    /// Takes the next command number, for an entry that is applied or writes output, and tells the
    /// service ([#onCommandNumber]).
    ///
    /// @return the entry's command number
    private long nextCommandNumber() {
        long number = commandNumber + 1; // one writer, the service thread
        commandNumber = number;
        onCommandNumber(number);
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
        onEpochOpened(producer, number, timestamp);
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
            case ClusterProtocol.SESSION_LOGON, ClusterProtocol.SESSION_LOGOFF ->
                    output.headerOnly(ClusterProtocol.OUT_SESSION);
            case ClusterProtocol.ALIVE -> output.headerOnly(ClusterProtocol.OUT_ALIVE);
            default -> {
                return applyServiceRequest(kind, buffer, body, bodyLength);
            }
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
        CRC32 canonicalCrc = new CRC32();
        canonicalCrc.update(canonicalState());
        canonicalDigest = canonicalCrc.getValue();
        stateDigest = crc.getValue();
        digestCommandNumber = commandNumber;
        LOG.info("State digest at command {}: {} ({} bytes)", commandNumber, Long.toHexString(crc.getValue()),
                bytes.length);
    }

    @Override
    public final int doBackgroundWork(final long nowNs) {
        return output.doWork();
    }

    /// T-0614 (ADR 066, section 2): a cluster timer's event is an entry of the log that writes records:
    /// it takes a command number of its own and is given to the service. Matching schedules none (its
    /// boundaries are commands, ADR-040).
    @Override
    public final void onTimerEvent(final long correlationId, final long timestamp) {
        Cluster c = cluster;
        applyTimer(correlationId, timestamp, c == null ? logPosition : c.logPosition());
    }

    /// T-0614 (ADR 066, section 2): applies a timer event of the log to a detached service, as the cluster
    /// gives it to a member's service.
    ///
    /// @param correlationId the timer's correlation id
    /// @param timestamp the entry's log timestamp
    /// @param position the log position at which the entry ends
    final void applyLoggedTimer(final long correlationId, final long timestamp, final long position) {
        applyTimer(correlationId, timestamp, position);
    }

    private void applyTimer(final long correlationId, final long timestamp, final long position) {
        clockNanos = timestamp;
        logPosition = position;
        if (beginUnnumberedEntry(position)) {
            applyServiceTimer(correlationId, commandNumber, timestamp);
        }
    }

    /// T-0614 (ADR 066, section 2): a timer the service scheduled is due. Its entry has its command number;
    /// the records it writes are that entry's. A service that schedules no timers is never called.
    ///
    /// @param correlationId the timer's correlation id
    /// @param number the entry's command number
    /// @param timestamp the entry's log timestamp, nanoseconds
    protected void applyServiceTimer(final long correlationId, final long number, final long timestamp) {
        LOG.warn("Shard {}: a timer event ({}) for a service that schedules none: passed over", shard, correlationId);
    }

    /// T-0614 (ADR 066, section 2): schedules a cluster timer, or reschedules the one of the same
    /// correlation id, retrying while Aeron refuses it for back pressure, so that every member's
    /// consensus module holds it. Nothing on a detached service: its timer events come from the log.
    ///
    /// @param correlationId the timer's correlation id
    /// @param deadlineNanos when it is due, in the cluster's time (nanoseconds)
    protected final void scheduleTimer(final long correlationId, final long deadlineNanos) {
        Cluster c = cluster;
        if (c == null) {
            return;
        }
        while (!c.scheduleTimer(correlationId, deadlineNanos)) {
            c.idleStrategy().idle();
        }
    }

    /// T-0614 (ADR 066, section 2): cancels a cluster timer, retrying as [#scheduleTimer] does.
    ///
    /// @param correlationId the timer's correlation id
    protected final void cancelTimer(final long correlationId) {
        Cluster c = cluster;
        if (c == null) {
            return;
        }
        while (!c.cancelTimer(correlationId)) {
            c.idleStrategy().idle();
        }
    }

    /// T-0614 (ADR 066, section 5): a producer was given a new epoch, in the entry being applied (after
    /// its fence record): its process started again, or its spare took over. Nothing by default.
    ///
    /// @param producer the producer
    /// @param number the entry's command number
    /// @param timestamp the entry's log timestamp, nanoseconds
    protected void onEpochOpened(final int producer, final long number, final long timestamp) {
        // A service with no state by producer does nothing.
    }

    @Override
    public final void onTakeSnapshot(final ExclusivePublication snapshotPublication) {
        long started = System.nanoTime();
        byte[] bytes = snapshotState();
        writeSnapshot(snapshotPublication::offer, bytes);
        LOG.info("Snapshot at command {}: {} bytes in {} µs", commandNumber, bytes.length,
                (System.nanoTime() - started) / 1_000);
    }

    /// The member's state, as its snapshot holds it.
    ///
    /// @return the state's bytes
    final byte[] snapshotState() {
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(false);
        out.putInt(SNAPSHOT_MAGIC).putInt(snapshotVersion()).putLong(commandNumber).putLong(output.eventNumber());
        out.putLong(output.marketDataNumber());
        out.putLong(output.lastOutputPosition());
        incarnations.write(out);
        out.putInt(addedDestinations.size());
        for (final String destination : addedDestinations) {
            byte[] bytes = destination.getBytes(StandardCharsets.US_ASCII);
            out.putInt(bytes.length).putBytes(bytes);
        }
        writeServiceSettings(out);
        marks.write(out);
        venueMarks.write(out);
        writeServiceState(out);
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

    private void loadSnapshot(final Image image) {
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
        restoreState(assembler.bytes());
    }

    /// Restores the member's state from a snapshot's bytes ([#snapshotState]), into a service whose
    /// state [#createService] has just built.
    ///
    /// @param bytes the state
    /// @throws IllegalStateException if the bytes are not a snapshot of the service's version, or
    ///         the service refuses its part
    final void restoreState(final byte[] bytes) {
        SnapshotBuffer in = SnapshotBuffer.forReading(bytes, 0, bytes.length);
        int magic = in.getInt();
        int version = in.getInt();
        if (magic != SNAPSHOT_MAGIC) {
            throw new IllegalStateException("Not a " + serviceName().toLowerCase(Locale.ROOT) + " snapshot");
        }
        // T-0511: an earlier version has no log incarnation, and is refused, never read.
        if (version != snapshotVersion()) {
            throw new IllegalStateException(serviceName() + " snapshot of version " + version + ": this release "
                    + "reads version " + snapshotVersion() + " only. The cluster directory is of another release; "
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
        readServiceSettings(in);
        marks.read(in);
        venueMarks.read(in);
        readServiceState(in, bytes);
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
                    throw new IllegalStateException("Not a shard service snapshot");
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
    public final void onRoleChange(final Cluster.Role newRole) {
        role = newRole;
        output.leader(newRole == Cluster.Role.LEADER);
        recordRole(newRole);
        LOG.info("{} role: {}", serviceName(), newRole);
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
    public final void onTerminate(final Cluster clusterArg) {
        ExclusivePublication publication = outputPublication;
        if (publication != null) {
            publication.close();
        }
    }

    /// The CRC of this member's state at the last [#DIGEST] request.
    ///
    /// @return the digest, 0 before any
    public final long stateDigest() {
        return stateDigest;
    }

    /// The CRC of the service's canonical state ([#canonicalState]) at the last [#DIGEST] request.
    ///
    /// @return the digest, 0 before any
    public final long canonicalDigest() {
        return canonicalDigest;
    }

    /// The log position of the last message applied: the bytes of log so far.
    ///
    /// @return the position
    public final long logPosition() {
        return logPosition;
    }

    /// The command number of the last [#DIGEST] request.
    ///
    /// @return the command number
    public final long digestCommandNumber() {
        return digestCommandNumber;
    }

    /// This member's role, as the service last saw it.
    ///
    /// @return the role
    public final Cluster.Role role() {
        return role;
    }

    /// T-0511: sets the shard whose log this is, before the service starts. Its records carry it.
    ///
    /// @param shardArg the shard
    public final void shard(final int shardArg) {
        this.shard = shardArg;
        output.shard(shardArg);
    }

    /// T-0511: copies an output record that the member's ring still holds, in a test.
    ///
    /// @param number the record's number
    /// @param target where to copy it, from offset 0
    /// @return the record's length
    final int outputRecord(final long number, final org.agrona.MutableDirectBuffer target) {
        return output.read(number, target);
    }

    /// T-0511: the log's incarnation. The same on every member, after a restart from the log and
    /// after a restart from a snapshot. May be read from any thread.
    ///
    /// @return the incarnation, 0 until a client's proposal was applied
    public final long incarnation() {
        return incarnation;
    }

    /// T-0511: how many incarnations the log has had: 1, and one more for each fork of a restored
    /// log. May be read from any thread.
    ///
    /// @return the count, 0 until a client's proposal was applied
    public final int incarnationCount() {
        return incarnationCount;
    }

    /// T-0511: how many requests of another format version this member has refused. May be read
    /// from any thread.
    ///
    /// @return the count
    public final long otherVersionRequests() {
        return otherVersionRequests;
    }

    /// T-0520: the requests that were not read because their length is not one their kind can have.
    ///
    /// @return the count since the member started
    public final long malformedRequests() {
        return malformedRequests;
    }

    /// T-0543: replay requests that this member refused as the leader, because its ring no longer
    /// held their first record. May be read from any thread.
    ///
    /// @return the count
    public final long replayRefusals() {
        return replayRefusals;
    }

    /// T-0511: gives the log an incarnation without a proposal, in a unit test of something else:
    /// no command number is taken and no record written.
    ///
    /// @param incarnationArg the incarnation
    final void incarnationForTest(final long incarnationArg) {
        incarnations.add(incarnationArg, 0L, 0L, 0L, output.eventNumber() + 1);
        rootIncarnation = incarnations.first();
        incarnation = incarnationArg;
        incarnationCount = incarnations.size();
        output.incarnation(incarnationArg);
    }

    /// T-0511: starts the shard's command numbers at a later one, in a test of the fill id's range.
    ///
    /// @param commandNumberArg the last command number taken
    final void commandNumberForTest(final long commandNumberArg) {
        this.commandNumber = commandNumberArg;
    }

    /// The command number of the last command applied.
    ///
    /// @return the command number; read from another thread it may be a moment old
    public final long commandNumber() {
        return commandNumber;
    }

    /// The service thread's id, for allocation measurement.
    ///
    /// @return the id, -1 before start
    public final long serviceThreadId() {
        return serviceThreadId;
    }

    /// The number of the last event of the output stream.
    ///
    /// @return the event number; read from another thread it may be a moment old
    public final long eventNumber() {
        return output.eventNumber();
    }

    /// How many output offers the leader gave up on since start.
    ///
    /// @return the count
    public final long outputOfferFailures() {
        return output.offerFailures();
    }

    /// The output's channel, stream, destinations and ring, for a [#detachedCopy] built as this one.
    ///
    /// @return the channel
    protected final String outputChannel() {
        return outputChannel;
    }

    /// The output's stream id.
    ///
    /// @return the id
    protected final int outputStreamId() {
        return outputStreamId;
    }

    /// The output's configured destinations.
    ///
    /// @return the destinations
    protected final List<String> outputDestinations() {
        return outputDestinations;
    }

    /// How many events each member keeps for replay.
    ///
    /// @return the capacity
    protected final int ringCapacity() {
        return ringCapacity;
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
}
