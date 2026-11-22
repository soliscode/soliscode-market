/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextCodec;
import com.soliscode.market.session.PendingRequestCodec;
import com.soliscode.market.session.SessionJournal;
import com.soliscode.market.session.SessionOutboundWriter;

import io.aeron.Publication;
import io.aeron.archive.codecs.SourceLocation;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.session.Session;

/// T-0269 (ADR 043) — the active order-entry session process's journal for its spare: each
/// record ([SessionJournalRecords]) is offered to a stream on the driver's IPC that the process's
/// archive records ([SessionReplicationArchive]); the spare replays the recording as it grows. Nothing
/// waits for the spare: an offer is retried briefly under back pressure from the archive, and a
/// record that cannot be offered is counted ([#dropped]).
///
/// Every [SessionReplicationSettings#sequenceIntervalMs] a thread records the sessions' sequence
/// numbers ([SessionJournalRecords#SEQUENCE]), each once the matching cluster has acknowledged
/// every request sent before it was read: a spare that resumes from it misses no request.
///
/// Thread safety: the journal's methods from any thread; [#start] and [#close] once.
public final class SessionJournalPublisher implements SessionJournal, AutoCloseable {

    /// A session's numbers, as read.
    private record Numbers(String localCompId, String remoteCompId, int intSessionId, int lastSent, int lastReceived,
            int sequenceIndex) {
    }

    /// The numbers read at one time, with each shard's last request then.
    private static final class Snapshot {
        private final List<Numbers> numbers;
        private final long[] requests;

        Snapshot(final List<Numbers> numbersArg, final long[] requestsArg) {
            this.numbers = numbersArg;
            this.requests = requestsArg;
        }

        List<Numbers> numbers() {
            return numbers;
        }

        long[] requests() {
            return requests;
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(SessionJournalPublisher.class);
    private static final long OFFER_PATIENCE_NANOS = TimeUnit.MILLISECONDS.toNanos(2);
    private static final int BUFFER = 64 * 1024;

    private final Publication publication;
    private final long recordingSubscription;
    private final SessionReplicationArchive archive;
    private final Object orderEntryPublication;
    private final FixLibrary library;
    private final Supplier<Map<Integer, Session>> sessions;
    private final List<ClusterSessionTransport> shards;
    private final long intervalNanos;
    private final ThreadLocal<UnsafeBuffer> scratch = ThreadLocal.withInitial(() -> new UnsafeBuffer(new byte[BUFFER]));
    private final AtomicLong records = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final ArrayDeque<Snapshot> pending = new ArrayDeque<>();
    private final Map<String, Numbers> published = new HashMap<>();
    private volatile boolean running = true;
    private @Nullable Thread sequenceThread;

    /// Opens the journal: its stream, and its recording in the process's archive.
    ///
    /// @param archiveArg the process's archive
    /// @param orderEntryLibrary the order-entry library (its sessions are the ones journaled)
    /// @param sessionsArg the order-entry sessions, by the venue's session id
    /// @param shardsArg each shard's transport
    /// @param epoch this process's producer epoch
    public SessionJournalPublisher(final SessionReplicationArchive archiveArg, final FixLibrary orderEntryLibrary,
            final Supplier<Map<Integer, Session>> sessionsArg, final List<ClusterSessionTransport> shardsArg,
            final int epoch) {
        this.archive = archiveArg;
        SessionReplicationSettings settings = archiveArg.settings();
        this.orderEntryPublication = SessionOutboundWriter.publicationLock(orderEntryLibrary);
        this.library = orderEntryLibrary;
        this.sessions = sessionsArg;
        this.shards = shardsArg;
        this.intervalNanos = TimeUnit.MILLISECONDS.toNanos(settings.sequenceIntervalMs());
        this.recordingSubscription = archiveArg.client().startRecording("aeron:ipc", settings.journalStreamId(),
                SourceLocation.LOCAL);
        this.publication = archiveArg.aeron().addPublication("aeron:ipc", settings.journalStreamId());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!publication.isConnected() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        UnsafeBuffer b = begin(SessionJournalRecords.START);
        b.putLong(SessionJournalRecords.BODY_OFFSET, RealTime.millis());
        b.putInt(SessionJournalRecords.BODY_OFFSET + 8, epoch);
        offer(b, SessionJournalRecords.BODY_OFFSET + 12);
        LOG.info("Session journal opened on stream {} (recorded in the session archive), epoch {}",
                settings.journalStreamId(), epoch);
    }

    /// Starts recording the sessions' sequence numbers.
    public void start() {
        Thread t = new Thread(this::recordSequences, "session-journal-sequences");
        t.setDaemon(true);
        sequenceThread = t;
        t.start();
    }

    /// Records every order context of a store, and how far each shard is reported: the first
    /// records of a journal opened by a spare that took over, for a spare of its own.
    ///
    /// @param contexts each context, given to the consumer
    /// @param reportedThrough the last record of each shard reported
    public void snapshot(final Consumer<Consumer<MutableOrderContext>> contexts, final long[] reportedThrough) {
        contexts.accept(ctx -> snapshotContext(this, ctx));
        for (int shard = 0; shard < reportedThrough.length; shard++) {
            if (reportedThrough[shard] > 0) {
                onRouted(((long) (shard + 1) << 48) | reportedThrough[shard]);
            }
        }
    }

    /// Records one order context of a snapshot: the context, then (T-0378) the request pending for
    /// it, if any.
    ///
    /// @param journal where to record it
    /// @param ctx the context
    static void snapshotContext(final SessionJournal journal, final MutableOrderContext ctx) {
        journal.onPut(ctx);
        MutableOrderContext.PendingRequest request = ctx.recordedRequest();
        if (request != null) {
            journal.onRequest(ctx.orderId(), request);
        }
    }

    /// Records written.
    ///
    /// @return the count
    public long records() {
        return records.get();
    }

    /// Records that could not be offered.
    ///
    /// @return the count
    public long dropped() {
        return dropped.get();
    }

    /// The journal's position in its stream.
    ///
    /// @return the position
    public long position() {
        return publication.position();
    }

    // A publication lock is an object compared by identity: the same lock is the same publication.
    @Override
    @SuppressWarnings("ReferenceEquality")
    public boolean covers(final Session session) {
        return SessionOutboundWriter.publicationLock(session) == orderEntryPublication;
    }

    @Override
    public void onSent(final Session session, final DirectBuffer buffer, final int offset, final int length,
            final int seqNum, final long messageType) {
        UnsafeBuffer b = begin(SessionJournalRecords.SENT);
        int at = SessionJournalRecords.BODY_OFFSET;
        b.putInt(at, seqNum);
        b.putInt(at + 4, session.sequenceIndex());
        b.putLong(at + 8, messageType);
        at = OrderContextCodec.putString(b, at + 16, session.compositeKey().localCompId());
        at = OrderContextCodec.putString(b, at, session.compositeKey().remoteCompId());
        b.putInt(at, length);
        b.putBytes(at + 4, buffer, offset, length);
        offer(b, at + 4 + length);
    }

    @Override
    public void onPut(final MutableOrderContext ctx) {
        UnsafeBuffer b = begin(SessionJournalRecords.PUT);
        int length = OrderContextCodec.encode(ctx, b, SessionJournalRecords.BODY_OFFSET);
        offer(b, SessionJournalRecords.BODY_OFFSET + length);
    }

    @Override
    public void onReplaced(final MutableOrderContext ctx) {
        UnsafeBuffer b = begin(SessionJournalRecords.REPLACED);
        int length = OrderContextCodec.encode(ctx, b, SessionJournalRecords.BODY_OFFSET);
        offer(b, SessionJournalRecords.BODY_OFFSET + length);
    }

    @Override
    public void onRemove(final long orderId) {
        UnsafeBuffer b = begin(SessionJournalRecords.REMOVE);
        b.putLong(SessionJournalRecords.BODY_OFFSET, orderId);
        offer(b, SessionJournalRecords.BODY_OFFSET + 8);
    }

    @Override
    public void onClOrdId(final long orderId, final String clOrdId) {
        UnsafeBuffer b = begin(SessionJournalRecords.CL_ORD_ID);
        b.putLong(SessionJournalRecords.BODY_OFFSET, orderId);
        int end = OrderContextCodec.putString(b, SessionJournalRecords.BODY_OFFSET + 8, clOrdId);
        offer(b, end);
    }

    @Override
    public void onRequest(final long orderId, final MutableOrderContext.PendingRequest request) {
        UnsafeBuffer b = begin(SessionJournalRecords.REQUEST);
        int length = PendingRequestCodec.encode(orderId, request, b, SessionJournalRecords.BODY_OFFSET);
        offer(b, SessionJournalRecords.BODY_OFFSET + length);
    }

    @Override
    public void onRequestEnded(final long orderId, final String requestClOrdId, final boolean refused) {
        UnsafeBuffer b = begin(SessionJournalRecords.REQUEST_END);
        int length = PendingRequestCodec.encodeEnd(orderId, requestClOrdId, refused, b,
                SessionJournalRecords.BODY_OFFSET);
        offer(b, SessionJournalRecords.BODY_OFFSET + length);
    }

    @Override
    public void onRouted(final long streamEventId) {
        UnsafeBuffer b = begin(SessionJournalRecords.ROUTED);
        b.putLong(SessionJournalRecords.BODY_OFFSET, streamEventId);
        offer(b, SessionJournalRecords.BODY_OFFSET + 8);
    }

    private UnsafeBuffer begin(final int type) {
        UnsafeBuffer b = scratch.get();
        b.putInt(SessionJournalRecords.TYPE_OFFSET, type);
        b.putLong(SessionJournalRecords.TIME_OFFSET, RealTime.millis());
        return b;
    }

    private void offer(final UnsafeBuffer b, final int length) {
        if (offer(publication, b, length, OFFER_PATIENCE_NANOS)) {
            records.incrementAndGet();
            return;
        }
        long count = dropped.incrementAndGet();
        if (warnsOfDrop(count)) {
            LOG.warn("Session journal: {} records could not be offered (the archive is not recording?)", count);
        }
    }

    /// Offers a record, retrying under back pressure for up to `patienceNanos`.
    ///
    /// @param publication the journal's stream
    /// @param b the record
    /// @param length its length
    /// @param patienceNanos how long back pressure is waited out
    /// @return whether the record was offered; `false` if the stream is closed or full, or stayed
    ///     back-pressured
    static boolean offer(final Publication publication, final DirectBuffer b, final int length,
            final long patienceNanos) {
        long deadline = 0L;
        while (true) {
            long result = publication.offer(b, 0, length);
            if (result > 0) {
                return true;
            }
            if (result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED) {
                return false;
            }
            long now = System.nanoTime();
            if (deadline == 0L) {
                deadline = now + patienceNanos;
            } else if (now > deadline) {
                return false;
            }
            Thread.onSpinWait();
        }
    }

    /// Whether a dropped record is logged: the first, and every thousandth.
    ///
    /// @param dropped the records dropped so far
    /// @return whether to log
    static boolean warnsOfDrop(final long dropped) {
        return dropped == 1L || dropped % 1000 == 0;
    }

    private void recordSequences() {
        while (running) {
            try {
                recordSequencesOnce();
            } catch (final RuntimeException e) {
                LOG.warn("Session journal: recording the sequence numbers failed", e);
            }
            LockSupport.parkNanos(intervalNanos);
        }
    }

    /// Reads the sessions' numbers, and records each reading the matching cluster has acknowledged
    /// every request of.
    private void recordSequencesOnce() {
        Snapshot snapshot = read();
        if (snapshot != null) {
            pending.addLast(snapshot);
        }
        while (!pending.isEmpty() && acknowledged(pending.peekFirst().requests())) {
            publish(pending.pollFirst().numbers());
        }
    }

    private @Nullable Snapshot read() {
        // The numbers first, then the requests.
        IdentityHashMap<Session, Integer> seen = new IdentityHashMap<>();
        for (final Map.Entry<Integer, Session> entry : sessions.get().entrySet()) {
            seen.putIfAbsent(entry.getValue(), entry.getKey());
        }
        if (seen.isEmpty()) {
            return null;
        }
        List<Numbers> numbers = new ArrayList<>(seen.size());
        // Under the library's send lock no inbound message is being handled: each one counted has
        // sent its requests (the dispatch to the cluster is synchronous).
        SessionOutboundWriter.locked(library, () -> {
            for (final Map.Entry<Session, Integer> entry : seen.entrySet()) {
                Session s = entry.getKey();
                numbers.add(new Numbers(s.compositeKey().localCompId(), s.compositeKey().remoteCompId(),
                        entry.getValue(), s.lastSentMsgSeqNum(), s.lastReceivedMsgSeqNum(), s.sequenceIndex()));
            }
            return 0;
        });
        long[] requests = new long[shards.size()];
        for (int i = 0; i < requests.length; i++) {
            requests[i] = shards.get(i).requestNumber();
        }
        return new Snapshot(numbers, requests);
    }

    private boolean acknowledged(final long[] requests) {
        for (int i = 0; i < requests.length; i++) {
            if (shards.get(i).acknowledgedThrough() < requests[i]) {
                return false;
            }
        }
        return true;
    }

    private void publish(final List<Numbers> numbers) {
        for (final Numbers n : numbers) {
            if (n.equals(published.get(n.remoteCompId()))) {
                continue;
            }
            published.put(n.remoteCompId(), n);
            UnsafeBuffer b = begin(SessionJournalRecords.SEQUENCE);
            int at = SessionJournalRecords.BODY_OFFSET;
            b.putInt(at, n.intSessionId());
            b.putInt(at + 4, n.lastSent());
            b.putInt(at + 8, n.lastReceived());
            b.putInt(at + 12, n.sequenceIndex());
            at = OrderContextCodec.putString(b, at + 16, n.localCompId());
            at = OrderContextCodec.putString(b, at, n.remoteCompId());
            offer(b, at);
        }
    }

    @Override
    public void close() {
        running = false;
        Thread t = sequenceThread;
        if (t != null) {
            t.interrupt();
        }
        publication.close();
        try {
            archive.client().stopRecording(recordingSubscription);
        } catch (final RuntimeException e) {
            LOG.debug("Session journal: stopping its recording failed", e);
        }
    }
}
