/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.OrphanOrders;
import com.soliscode.market.session.SessionOutboundWriter;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.session.SessionWriter;

/// T-0269 (ADR 043) — an order-entry spare takes its lost active's sessions over, before it binds
/// its acceptor:
///
/// 1. **The journal.** What has arrived of the active's journal is applied ([SessionJournalFollower]);
///    the process opens a producer epoch newer than the active's, and issues order ids and `ExecID`s
///    above it.
/// 2. **The sessions.** Each participant the journal named is taken over offline: its session, with
///    the messages the spare holds, numbered on from the active's (the last number held, or the
///    active's last recorded, whichever is higher, plus a margin over what the active may have sent
///    since). Reports for the participant from now on are kept by Artio for its resend request; when
///    the participant logs on again, without a reset, its numbers continue ([#resume]).
/// 3. **The events.** The poller reports every event again ([FollowingRouting#takeOver]); those past
///    where the active's journal ended are marked `PossResend=Y`, with the `ExecID` they had. An
///    order of the active's the spare has no context for is kept until its participant sends it again
///    ([OrphanOrders]).
/// 4. **The fence.** A request on each shard opens this process's producer epoch: no request of the
///    active's can be applied after it, and the poller routes every event up to it before the
///    acceptor is bound, so a request the participant sends again is known for what it is.
/// 5. **Good-till-date orders** are registered for expiry, as after a restart.
/// 6. **Its own journal** opens, with every context, for a spare of its own.
///
/// Thread safety: [#run] once, from the cold-spare controller's thread; [#resume] on the
/// order-entry library's thread.
public final class SessionTakeover {

    private static final Logger LOG = LoggerFactory.getLogger(SessionTakeover.class);
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(15);

    private final SessionJournalFollower follower;
    private final FollowingRouting routing;
    private final List<ClusterSessionTransport> shards;
    private final FixLibrary library;
    private final ArtioMarketAcceptor acceptor;
    private final ArtioOutboundEventPoller poller;
    private final OrderContextStore store;
    private final @Nullable GtdExpiryMonitor gtdExpiryMonitor;
    private final ExecIdGenerator execIdGenerator;
    private final int bootEpoch;
    private final int outboundMargin;
    private final Supplier<SessionJournalPublisher> journal;
    private volatile boolean takenOver;
    private final Set<String> fresh = ConcurrentHashMap.newKeySet();
    /// The sessions taken over offline, until their participants log on, by participant.
    private final Map<String, Session> offlineSessions = new ConcurrentHashMap<>();
    /// The numbers [#resume] set, by participant.
    private final Map<String, int[]> raised = new ConcurrentHashMap<>();

    /// Creates the takeover.
    ///
    /// @param followerArg the copy of the active's state
    /// @param routingArg the poller's routing
    /// @param shardsArg each shard's transport
    /// @param libraryArg the order-entry library
    /// @param acceptorArg the order-entry acceptor
    /// @param pollerArg the outbound event poller
    /// @param storeArg the order contexts
    /// @param gtdExpiryMonitorArg the good-till-date expiry monitor, if any
    /// @param execIdGeneratorArg issues the `ExecID`s of the reports the session layer makes itself
    /// @param bootEpochArg the producer epoch this process started with
    /// @param outboundMarginArg the margin above the last number of the active's this spare knows
    /// @param journalArg opens this process's own journal
    public SessionTakeover(final SessionJournalFollower followerArg, final FollowingRouting routingArg,
            final List<ClusterSessionTransport> shardsArg, final FixLibrary libraryArg,
            final ArtioMarketAcceptor acceptorArg, final ArtioOutboundEventPoller pollerArg,
            final OrderContextStore storeArg, final @Nullable GtdExpiryMonitor gtdExpiryMonitorArg,
            final ExecIdGenerator execIdGeneratorArg, final int bootEpochArg, final int outboundMarginArg,
            final Supplier<SessionJournalPublisher> journalArg) {
        this.follower = followerArg;
        this.routing = routingArg;
        this.shards = shardsArg;
        this.library = libraryArg;
        this.acceptor = acceptorArg;
        this.poller = pollerArg;
        this.store = storeArg;
        this.gtdExpiryMonitor = gtdExpiryMonitorArg;
        this.execIdGenerator = execIdGeneratorArg;
        this.bootEpoch = bootEpochArg;
        this.outboundMargin = outboundMarginArg;
        this.journal = journalArg;
    }

    /// Takes the active's sessions over. Returns when the acceptor may be bound.
    public synchronized void run() {
        if (takenOver) {
            return;
        }
        long started = System.nanoTime();
        LOG.info("Session takeover: applying what has arrived of the active's journal");
        follower.drainAndStop(TimeUnit.MILLISECONDS.toNanos(500), TimeUnit.SECONDS.toNanos(5));

        // A new producer epoch, newer than the active's whenever the two started: the order ids and
        // the ExecIDs this process issues start above it, and every order id below is the active's.
        int epoch = Math.max(MatchingChannelCluster.epochNow(), bootEpoch + 1);
        openEpoch(epoch);
        long floor = (long) epoch << 20;
        acceptor.raiseOrderIdFloor(floor);
        execIdGenerator.raiseFloor(floor);
        OrphanOrders orphans = new OrphanOrders(follower::participantOfSession);
        poller.setOrphans(orphans, orderId -> (orderId & 0x0000_FFFF_FFFF_FFFFL) < floor);
        acceptor.setOrphanOrders(orphans);

        int sessions = takeOverSessions();
        routing.takeOver();
        long[] targets = fence();
        recoverGoodTillDate();
        openOwnJournal();
        takenOver = true;
        LOG.info("Session takeover: {} sessions taken over, {} contexts, {} orders kept for their resends; "
                + "fenced at {}; in {} ms", sessions, store.size(), orphans.size(), Arrays.toString(targets),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    private void openEpoch(final int epoch) {
        for (final ClusterSessionTransport transport : shards) {
            try {
                transport.newEpoch(epoch);
            } catch (final IllegalStateException e) {
                LOG.warn("Session takeover: the epoch stays ({})", e.getMessage());
            }
        }
    }

    private int takeOverSessions() {
        int sessions = 0;
        for (final SessionJournalFollower.Participant p : follower.participants()) {
            if (takeOverOffline(p)) {
                sessions++;
            }
        }
        return sessions;
    }

    /// A fence on each shard, and every event up to it routed.
    ///
    /// @return the last record announced on each shard after its fence
    private long[] fence() {
        long[] targets = new long[shards.size()];
        for (int shard = 0; shard < shards.size(); shard++) {
            ClusterSessionTransport transport = shards.get(shard);
            long request = transport.sendFence();
            await(() -> transport.acknowledgedThrough() >= request, "the fence of shard " + shard);
            targets[shard] = transport.announced();
        }
        routing.awaitDrained(targets);
        await(routing::drained, "the events up to the fence");
        return targets;
    }

    private void recoverGoodTillDate() {
        GtdExpiryMonitor gtd = gtdExpiryMonitor;
        if (gtd == null) {
            return;
        }
        List<MutableOrderContext> recovered = new ArrayList<>();
        for (final long orderId : store.orderIdsByTimeInForce(TimeInForce.GTD.wireValue())) {
            MutableOrderContext ctx = store.get(orderId);
            if (ctx != null) {
                recovered.add(ctx);
            }
        }
        gtd.recover(recovered, instrumentId -> false);
    }

    private void openOwnJournal() {
        SessionJournalPublisher own = journal.get();
        long[] reported = new long[routing.shardCount()];
        for (int shard = 0; shard < reported.length; shard++) {
            reported[shard] = routing.reportedThrough(shard);
        }
        own.snapshot(store::forEach, reported);
        own.start();
    }

    /// Sets an acquired session's numbers to continue the active's, if the session is one the
    /// journal named and its numbers are lower. Called before the session's Logon is answered: when
    /// it is taken over offline, and again when its participant logs on (the received number is
    /// not carried from the offline session to the logged-on one).
    ///
    /// @param session the acquired session
    public void resume(final Session session) {
        String compId = session.compositeKey().remoteCompId();
        if (fresh.remove(compId)) {
            // A fresh Logon to a session taken over offline: the numbers set then are undone, if the
            // Logon has not been taken yet (its received number is still the one set; reports kept for
            // the participant meanwhile have moved the sent one on, and are not delivered).
            int[] set = raised.remove(compId);
            if (set != null && session.lastReceivedMsgSeqNum() == set[1]) {
                session.lastSentMsgSeqNum(0);
                session.lastReceivedMsgSeqNum(0);
            }
            return;
        }
        SessionJournalFollower.Participant p = follower.participant(compId);
        if (p == null) {
            return;
        }
        int sent = Math.max(p.lastSent(), p.lastSentMessage()) + outboundMargin;
        if (session.lastSentMsgSeqNum() < sent) {
            session.lastSentMsgSeqNum(sent);
        }
        if (session.lastReceivedMsgSeqNum() < p.lastReceived()) {
            session.lastReceivedMsgSeqNum(p.lastReceived());
        }
        raised.put(compId, new int[] {session.lastSentMsgSeqNum(), session.lastReceivedMsgSeqNum()});
        if (session.state() == SessionState.DISCONNECTED) {
            offlineSessions.put(compId, session);
        } else {
            offlineSessions.remove(compId);
        }
        LOG.info("Session {} continues the replaced process's numbers: sent from {}, received {}",
                session.compositeKey(), session.lastSentMsgSeqNum(), session.lastReceivedMsgSeqNum());
    }

    /// A participant logged on afresh (`ResetSeqNumFlag=Y`, or at 1): its session starts afresh, not
    /// from the replaced process's numbers.
    ///
    /// @param remoteCompId the participant's CompID
    /// @param reset whether the Logon starts afresh
    public void onLogon(final String remoteCompId, final boolean reset) {
        if (!reset) {
            return;
        }
        follower.forget(remoteCompId);
        Session offline = offlineSessions.remove(remoteCompId);
        if (offline == null) {
            fresh.add(remoteCompId); // not taken over yet: undone when it is acquired
            return;
        }
        // The Logon reaches the session taken over offline (no second acquisition): its numbers are
        // undone now, before the library takes the Logon, under its send lock (the poll holds it).
        SessionOutboundWriter.locked(library, () -> {
            int[] set = raised.remove(remoteCompId);
            if (set != null && offline.lastReceivedMsgSeqNum() == set[1]) {
                offline.lastSentMsgSeqNum(0);
                offline.lastReceivedMsgSeqNum(0);
                LOG.info("Session {} starts afresh (a fresh Logon after the takeover)", offline.compositeKey());
            }
            return 0;
        });
    }

    /// Whether the takeover has run.
    ///
    /// @return whether taken over
    public boolean takenOver() {
        return takenOver;
    }

    private boolean takeOverOffline(final SessionJournalFollower.Participant p) {
        SessionWriter writer = follower.holdSession(p);
        if (writer == null) {
            return false;
        }
        AtomicReference<Reply<SessionReplyStatus>> reply = new AtomicReference<>();
        SessionOutboundWriter.locked(library, () -> {
            reply.set(library.requestSession(writer.id(), FixLibrary.NO_MESSAGE_REPLAY, FixLibrary.NO_MESSAGE_REPLAY,
                    5_000L));
            return 0;
        });
        Reply<SessionReplyStatus> r = reply.get();
        if (r == null) {
            return false;
        }
        await(() -> !r.isExecuting(), "the session of " + p.remoteCompId());
        if (r.resultIfPresent() != SessionReplyStatus.OK) {
            LOG.warn("Session takeover: {}'s session could not be taken over ({} {})", p.remoteCompId(), r.state(),
                    r.resultIfPresent());
            return false;
        }
        return true;
    }

    private static void await(final BooleanSupplier condition, final String what) {
        long deadline = System.nanoTime() + WAIT_NANOS;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                LOG.error("Session takeover: timed out waiting for {}", what);
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }
}
