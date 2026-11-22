/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;
import com.soliscode.market.session.OrderContextCodec;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.PendingRequestCodec;
import com.soliscode.market.session.SessionOutboundWriter;
import com.soliscode.market.session.artiogen.builder.HeaderEncoder;

import io.aeron.ChannelUri;
import io.aeron.FragmentAssembler;
import io.aeron.Image;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.logbuffer.Header;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.session.SessionWriter;

/// T-0269 (ADR 043) — an order-entry spare's copy of its active's session state: it replays the
/// active's session journal ([SessionJournalPublisher]) from the active's archive as it grows, and
/// applies each record:
///
/// - a message the active sent goes into the spare's own Artio engine's log, under the session's
///   sequence number, through a follower session (`FixLibrary.followerSession`): when the
///   participant reconnects to the spare and asks for it again, Artio sends it, `PossDupFlag=Y`;
/// - a session's sequence numbers are kept, for the takeover ([#participant]);
/// - an order context stored, removed or renamed is so in the spare's store;
/// - an event the active reported lets the spare's poller route it ([FollowingRouting]).
///
/// It reports how far behind the active it is, in bytes of the journal and in milliseconds
/// ([#lagBytes], [#lagMillis]). It reconnects if the active's archive goes away, from where it was.
///
/// Thread safety: its own thread applies the records; the accessors from any thread.
public final class SessionJournalFollower implements AutoCloseable {

    /// What the active's journal says of one participant's session.
    public static final class Participant {
        private final String localCompId;
        private final String remoteCompId;
        private volatile int activeSessionId;
        private volatile int lastSent;
        private volatile int lastReceived;
        private volatile int lastSentMessage;
        private int activeSequenceIndex = Integer.MIN_VALUE;
        private @Nullable SessionWriter writer;

        Participant(final String localCompIdArg, final String remoteCompIdArg) {
            this.localCompId = localCompIdArg;
            this.remoteCompId = remoteCompIdArg;
        }

        /// The venue's CompID on the session.
        ///
        /// @return the CompID
        public String localCompId() {
            return localCompId;
        }

        /// The participant's CompID.
        ///
        /// @return the CompID
        public String remoteCompId() {
            return remoteCompId;
        }

        /// The active's id of the session (the high bits of its order ids), 0 if unknown.
        ///
        /// @return the id
        public int activeSessionId() {
            return activeSessionId;
        }

        /// The last sequence number the active sent, as its numbers record says.
        ///
        /// @return the number
        public int lastSent() {
            return lastSent;
        }

        /// The last sequence number the active received whose requests the cluster acknowledged.
        ///
        /// @return the number
        public int lastReceived() {
            return lastReceived;
        }

        /// The sequence number of the last message of the active's this spare holds.
        ///
        /// @return the number
        public int lastSentMessage() {
            return lastSentMessage;
        }

        /// The follower session the spare's engine holds the messages in.
        ///
        /// @return the writer, or `null` if no message was replicated
        public @Nullable SessionWriter writer() {
            return writer;
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(SessionJournalFollower.class);
    private static final long LAG_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long STATUS_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final SessionReplicationArchive archive;
    private final SessionReplicationSettings settings;
    private final FixLibrary library;
    private final OrderContextStore store;
    private final FollowingRouting routing;
    private final Map<String, Participant> participants = new ConcurrentHashMap<>();
    private final Map<Integer, String> bySessionId = new ConcurrentHashMap<>();
    private final FragmentAssembler assembler = new FragmentAssembler(this::onFragment);
    private final AtomicLong records = new AtomicLong();
    private volatile boolean running = true;
    private volatile boolean draining;
    private volatile boolean connected;
    private volatile long lagBytes = -1L;
    private volatile long lastRecordTime;
    private volatile long lastFragmentNanos = System.nanoTime();
    private long recordingId = -1L;
    private long position = -1L;
    private @Nullable Thread thread;

    /// Creates the follower; [#start] starts it.
    ///
    /// @param archiveArg this process's archive (its Aeron client)
    /// @param libraryArg the order-entry library (its engine receives the messages)
    /// @param storeArg the order contexts
    /// @param routingArg the poller's routing
    public SessionJournalFollower(final SessionReplicationArchive archiveArg, final FixLibrary libraryArg,
            final OrderContextStore storeArg, final FollowingRouting routingArg) {
        this.archive = archiveArg;
        this.settings = archiveArg.settings();
        this.library = libraryArg;
        this.store = storeArg;
        this.routing = routingArg;
    }

    /// Starts following.
    public void start() {
        Thread t = new Thread(this::run, "session-journal-follower");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    /// Applies what has arrived and stops: once nothing has arrived for `quiet`, or the active's
    /// archive is gone, or after `timeout`.
    ///
    /// @param quiet how long without a record means the journal has ended
    /// @param timeout the longest to wait
    public void drainAndStop(final long quiet, final long timeout) {
        draining = true;
        long deadline = System.nanoTime() + timeout;
        while (System.nanoTime() < deadline && connected && System.nanoTime() - lastFragmentNanos < quiet) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        running = false;
        Thread t = thread;
        if (t != null) {
            try {
                t.join(TimeUnit.NANOSECONDS.toMillis(timeout));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        LOG.info("Session journal follower stopped: {} records applied, {} participants, lag {} bytes", records.get(),
                participants.size(), lagBytes);
    }

    /// The participants the active's journal named.
    ///
    /// @return the participants
    public List<Participant> participants() {
        return new ArrayList<>(participants.values());
    }

    /// A participant, by CompID.
    ///
    /// @param remoteCompId the participant's CompID
    /// @return the participant, or `null`
    public @Nullable Participant participant(final String remoteCompId) {
        return participants.get(remoteCompId);
    }

    /// Forgets a participant: its session starts afresh (a Logon that resets its numbers).
    ///
    /// @param remoteCompId the participant's CompID
    public void forget(final String remoteCompId) {
        if (participants.remove(remoteCompId) != null) {
            LOG.info("Session journal follower: {} logged on with a reset; its replicated numbers dropped",
                    remoteCompId);
        }
    }

    /// The participant of one of the active's session ids.
    ///
    /// @param activeSessionId the id
    /// @return the participant's CompID, or `null`
    public @Nullable String participantOfSession(final int activeSessionId) {
        return bySessionId.get(activeSessionId);
    }

    /// Records applied.
    ///
    /// @return the count
    public long records() {
        return records.get();
    }

    /// How many bytes of the active's journal this follower has not applied; -1 if unknown.
    ///
    /// @return the lag
    public long lagBytes() {
        return lagBytes;
    }

    /// How long ago the last applied record was written, while behind; 0 when caught up.
    ///
    /// @return the lag in milliseconds
    public long lagMillis() {
        long bytes = lagBytes;
        long written = lastRecordTime;
        return bytes <= 0 || written == 0L ? 0L : Math.max(0L, RealTime.millis() - written);
    }

    /// Whether the follower is connected to the active's archive and replaying its journal.
    ///
    /// @return whether connected
    public boolean connected() {
        return connected;
    }

    private void run() {
        while (running) {
            try (AeronArchive peer = connectToActive()) {
                follow(peer);
            } catch (final RuntimeException e) {
                connected = false;
                if (running && !draining) {
                    LOG.info("Session journal follower: the active's archive at {} is not reachable ({})",
                            settings.peerArchiveControlEndpoint(), e.toString());
                }
            }
            if (draining) {
                return;
            }
            LockSupport.parkNanos(RETRY_NANOS);
        }
    }

    private AeronArchive connectToActive() {
        return AeronArchive.connect(new AeronArchive.Context()
                .aeron(archive.aeron())
                .ownsAeronClient(false)
                .controlRequestChannel("aeron:udp?endpoint=" + settings.peerArchiveControlEndpoint())
                .controlResponseChannel("aeron:udp?endpoint=" + settings.host() + ":0")
                .messageTimeoutNs(TimeUnit.SECONDS.toNanos(2)));
    }

    private void follow(final AeronArchive peer) {
        long[] found = latestRecording(peer);
        if (!selectRecording(found[0], found[1])) {
            return; // the active has not opened its journal yet
        }
        String channel = "aeron:udp?endpoint=" + settings.replayEndpoint();
        long replaySession = peer.startReplay(recordingId, position, AeronArchive.NULL_LENGTH, channel,
                settings.replayStreamId());
        try (Subscription subscription = archive.aeron().addSubscription(
                ChannelUri.addSessionId(channel, (int) replaySession), settings.replayStreamId())) {
            Image image = awaitImage(subscription);
            if (image == null) {
                return;
            }
            connected = true;
            LOG.info("Session journal follower: replaying the active's journal (recording {}) from {}", recordingId,
                    position);
            replay(peer, image);
        } finally {
            connected = false;
        }
    }

    /// The newest recording of the active's journal stream, and where it starts.
    private long[] latestRecording(final AeronArchive peer) {
        long[] found = {-1L, 0L};
        peer.listRecordingsForUri(0L, Integer.MAX_VALUE, "aeron:ipc", settings.journalStreamId(),
                (controlSessionId, correlationId, id, startTimestamp, stopTimestamp, startPosition, stopPosition,
                        initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId, streamId,
                        strippedChannel, originalChannel, sourceIdentity) -> {
                    if (id > found[0]) {
                        found[0] = id;
                        found[1] = startPosition;
                    }
                });
        return found;
    }

    /// Takes the active's newest journal recording: a new one (the active opened a new journal) is
    /// replayed from its start; the one followed before, from where this follower was.
    ///
    /// @param id the newest recording's id, -1 if none
    /// @param startPosition where it starts
    /// @return whether there is a recording to replay
    boolean selectRecording(final long id, final long startPosition) {
        if (id < 0L) {
            return false;
        }
        if (id != recordingId) {
            if (recordingId >= 0L) {
                LOG.warn("Session journal follower: the active opened a new journal (recording {}, was {})",
                        id, recordingId);
            }
            recordingId = id;
            position = startPosition;
        }
        return true;
    }

    /// The position this follower replays from next.
    ///
    /// @return the position
    long position() {
        return position;
    }

    private @Nullable Image awaitImage(final Subscription subscription) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (subscription.imageCount() == 0) {
            if (!running || System.nanoTime() > deadline) {
                return null;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return subscription.imageAtIndex(0);
    }

    private void replay(final AeronArchive peer, final Image image) {
        long nextLag = 0L;
        long nextStatus = System.nanoTime() + STATUS_INTERVAL_NANOS;
        while (running) {
            int fragments = image.poll(assembler, 64);
            position = image.position();
            long now = System.nanoTime();
            if (fragments > 0) {
                lastFragmentNanos = now;
            }
            if (now > nextLag && !draining) {
                nextLag = now + LAG_INTERVAL_NANOS;
                if (!measureLag(peer)) {
                    break; // the active's archive is gone
                }
            }
            nextStatus = reportStatus(now, nextStatus);
            if (ended(image)) {
                break;
            }
            if (fragments == 0) {
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100));
            }
        }
    }

    /// Logs how the replay goes, every [#STATUS_INTERVAL_NANOS].
    ///
    /// @return when to log next
    private long reportStatus(final long now, final long nextStatus) {
        if (now <= nextStatus) {
            return nextStatus;
        }
        LOG.info("Session replication: following the active's journal, {} records applied, "
                + "{} participants, lag {} bytes, {} ms", records.get(), participants.size(), lagBytes,
                lagMillis());
        return now + STATUS_INTERVAL_NANOS;
    }

    private static boolean ended(final Image image) {
        return image.isClosed() || image.isEndOfStream();
    }

    /// How far behind the active's journal this follower is.
    ///
    /// @return `false` if the active's archive is gone
    private boolean measureLag(final AeronArchive peer) {
        try {
            long head = peer.getRecordingPosition(recordingId);
            lagBytes = head < 0L ? 0L : Math.max(0L, head - position);
            return true;
        } catch (final RuntimeException e) {
            return false;
        }
    }

    /// Applies one record of the active's journal.
    ///
    /// @param buffer the record
    /// @param offset where it starts
    /// @param length its length
    /// @param header the fragment's header
    void onFragment(final DirectBuffer buffer, final int offset, final int length, final Header header) {
        int type = buffer.getInt(offset + SessionJournalRecords.TYPE_OFFSET);
        lastRecordTime = buffer.getLong(offset + SessionJournalRecords.TIME_OFFSET);
        int body = offset + SessionJournalRecords.BODY_OFFSET;
        try {
            switch (type) {
                case SessionJournalRecords.START -> LOG.info("Session journal follower: the active's journal began at "
                        + "{} (epoch {})", buffer.getLong(body), buffer.getInt(body + 8));
                case SessionJournalRecords.SENT -> onSent(buffer, body);
                case SessionJournalRecords.SEQUENCE -> onSequence(buffer, body);
                case SessionJournalRecords.ROUTED -> routing.reported(buffer.getLong(body));
                default -> {
                    if (!applyContextRecord(type, buffer, body, store)) {
                        LOG.warn("Session journal follower: record of unknown type {}", type);
                    }
                }
            }
            records.incrementAndGet();
        } catch (final RuntimeException e) {
            LOG.error("Session journal follower: record of type {} could not be applied", type, e);
        }
    }

    /// Applies a record about an order context to the spare's store: a context stored, removed or
    /// replaced, a new `ClOrdID`, and (T-0378) a request accepted or ended.
    ///
    /// @param type the record's type
    /// @param buffer the record
    /// @param body where its body starts
    /// @param store the spare's store
    /// @return `false` if the type is not one of these
    static boolean applyContextRecord(final int type, final DirectBuffer buffer, final int body,
            final OrderContextStore store) {
        switch (type) {
            case SessionJournalRecords.PUT -> store.putReplica(OrderContextCodec.decode(buffer, body));
            case SessionJournalRecords.REMOVE -> store.removeReplica(buffer.getLong(body));
            case SessionJournalRecords.REPLACED -> store.replacedReplica(OrderContextCodec.decode(buffer, body));
            case SessionJournalRecords.CL_ORD_ID -> store.clOrdIdReplica(buffer.getLong(body),
                    OrderContextCodec.getString(buffer, body + 8));
            case SessionJournalRecords.REQUEST -> {
                PendingRequestCodec.Decoded decoded = PendingRequestCodec.decode(buffer, body);
                store.requestReplica(decoded.orderId(), decoded.request());
            }
            case SessionJournalRecords.REQUEST_END -> store.requestEndedReplica(buffer.getLong(body),
                    OrderContextCodec.getString(buffer, body + 8), PendingRequestCodec.endRefused(buffer, body));
            default -> {
                return false;
            }
        }
        return true;
    }

    private void onSent(final DirectBuffer buffer, final int body) {
        int seqNum = buffer.getInt(body);
        int sequenceIndex = buffer.getInt(body + 4);
        long messageType = buffer.getLong(body + 8);
        int at = body + 16;
        String local = OrderContextCodec.getString(buffer, at);
        at += 2 + local.length();
        String remote = OrderContextCodec.getString(buffer, at);
        at += 2 + remote.length();
        int length = buffer.getInt(at);
        Participant p = participants.computeIfAbsent(remote, r -> new Participant(local, r));
        SessionWriter writer = writerOf(p);
        if (writer == null) {
            return;
        }
        nextSequence(p, writer, sequenceIndex);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (SessionOutboundWriter.followerSend(library, writer, buffer, at + 4, length, seqNum, messageType) < 0) {
            if (System.nanoTime() > deadline) {
                LOG.warn("Session journal follower: message {} of {} could not be written to the engine's log", seqNum,
                        remote);
                return;
            }
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100));
        }
        p.lastSentMessage = seqNum;
    }

    private void onSequence(final DirectBuffer buffer, final int body) {
        int sessionId = buffer.getInt(body);
        int lastSent = buffer.getInt(body + 4);
        int lastReceived = buffer.getInt(body + 8);
        int sequenceIndex = buffer.getInt(body + 12);
        int at = body + 16;
        String local = OrderContextCodec.getString(buffer, at);
        at += 2 + local.length();
        String remote = OrderContextCodec.getString(buffer, at);
        Participant p = participants.computeIfAbsent(remote, r -> new Participant(local, r));
        SessionWriter writer = p.writer;
        if (writer != null) {
            nextSequence(p, writer, sequenceIndex);
        } else {
            p.activeSequenceIndex = sequenceIndex;
        }
        if (p.activeSessionId != sessionId) {
            p.activeSessionId = sessionId;
            bySessionId.put(sessionId, remote);
        }
        p.lastSent = lastSent;
        p.lastReceived = lastReceived;
    }

    /// The active reset the session's numbers (a Logon with `ResetSeqNumFlag`): the spare's copy
    /// starts a new sequence too.
    private static void nextSequence(final Participant p, final SessionWriter writer, final int sequenceIndex) {
        if (p.activeSequenceIndex == Integer.MIN_VALUE) {
            p.activeSequenceIndex = sequenceIndex;
        } else if (sequenceIndex != p.activeSequenceIndex) {
            p.activeSequenceIndex = sequenceIndex;
            writer.sequenceIndex(writer.sequenceIndex() + 1);
            p.lastSentMessage = 0;
        }
    }

    /// The follower session the spare's engine holds a participant's messages in, created if none
    /// was (a participant whose session the active sent no message on that the journal carried):
    /// the spare takes every participant's session over, so that its numbers continue.
    ///
    /// @param p the participant
    /// @return the writer, or `null` if the engine gave none
    public @Nullable SessionWriter holdSession(final Participant p) {
        return writerOf(p);
    }

    private @Nullable SessionWriter writerOf(final Participant p) {
        SessionWriter writer = p.writer;
        if (writer != null) {
            return writer;
        }
        // Keyed as the participant's Logon is: its SenderCompID, the venue's TargetCompID.
        HeaderEncoder header = new HeaderEncoder();
        header.senderCompID(p.remoteCompId()).targetCompID(p.localCompId());
        Reply<SessionWriter> reply = SessionOutboundWriter.followerSession(library, header, 5_000L);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (reply.isExecuting() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        writer = reply.resultIfPresent();
        if (writer == null) {
            LOG.error("Session journal follower: no follower session for {} ({})", p.remoteCompId(), reply.state());
            return null;
        }
        p.writer = writer;
        LOG.info("Session journal follower: holding {}'s messages (session {})", p.remoteCompId(), writer.id());
        return writer;
    }

    @Override
    public void close() {
        running = false;
    }
}
