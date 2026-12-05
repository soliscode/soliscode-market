/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import org.agrona.BufferUtil;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.TailReport;
import com.soliscode.market.aggregation.ReadBackState;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.ReadBackInstaller;
import com.soliscode.market.session.SessionReports;
import com.soliscode.market.session.WaitingReports;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// T-0513 (ADR 056, section 5) — a participant logs on to a gateway on a matching cluster.
///
///   1. **The numbers.** The session's first Logon to this gateway since the gateway started must
///      start at 1 (a Logon with `ResetSeqNumFlag=Y` does). Any other is refused with a Logout whose
///      `Text` says so ([#RESET_TEXT]): no number is continued across a gateway's start, and the
///      venue starts no reset itself.
///   2. **The reports that wait** are fetched from a replica before the Logon is answered, on
///      threads of this class, never on the FIX engine's: the Logon is held meanwhile, and no other
///      Logon waits for it. With no replica that answers within the time allowed, counted from the
///      Logon's arrival, the Logon is refused with a text ([#NO_REPLICA_TEXT]).
///   3. **The Logon is answered, and the reports are sent** on the outbound poller's thread, in the
///      output's order: the tail's, then those that were held in the gateway while the tail was
///      fetched. Then the session's logon entry goes to the shards.
///
/// A session that does not take a report while it is logged on is logged out with a text
/// ([#NOT_TAKEN_TEXT]): its reports wait for its next Logon, and it must not stay connected
/// without them.
///
/// Thread safety: one owner thread, the outbound poller's, reads and writes everything that is
/// known of a Logon and of what a session is owed ([WaitingReports]). The FIX engine's thread
/// ([#onLogon], [#connectionClosed]), the library's ([#loggedOn], [#loggedOff]), the fetch threads
/// and the time-out only hand work to it, which it does in the order given, between two events.
/// So no report takes a lock, and no two threads decide about one session.
final class GatewayLogons implements SessionReports {

    /// What a Logon that does not start at 1 is told.
    static final String RESET_TEXT = "This gateway has started since your last session: log on with "
            + "ResetSeqNumFlag(141)=Y and MsgSeqNum(34)=1";
    /// What a Logon is told when no replica gives the session's reports.
    static final String NO_REPLICA_TEXT = "The reports that wait for this session cannot be fetched now: "
            + "log on again shortly";
    /// What a session is told when more reports arrived during its Logon than the gateway holds.
    static final String TOO_MANY_TEXT = "More reports arrived for this session during its Logon than are held: "
            + "log on again";
    /// What a session is told when it is registered and its waiting reports were not all sent.
    static final String NOT_ALL_SENT_TEXT = "The reports that wait for this session were not all sent: log on "
            + "again";
    /// What a session is told when it did not take a report.
    static final String NOT_TAKEN_TEXT = "A report could not be sent on this session: log on again to receive "
            + "your reports";

    /// What a Logon is answered with.
    interface Answer {

        /// The Logon is accepted.
        void accept();

        /// The Logon is refused with a Logout that has a text.
        ///
        /// @param text the text
        void refuse(String text);
    }

    /// Fetches a session's report tail from a replica.
    @FunctionalInterface
    interface Tails {

        /// The tail of a session, up to the gateway's place in each shard.
        ///
        /// @param compId the session's `SenderCompID`
        /// @param places the gateway's place in each shard
        /// @param deadlineNanos when to give up, as a `System.nanoTime()` value
        /// @return the tail, or `null` if no replica answered in time
        @Nullable List<TailReport> tail(String compId, List<RecordId> places, long deadlineNanos);
    }

    /// Runs a task after a delay.
    @FunctionalInterface
    interface Later {

        /// Runs `task` once `delay` has passed.
        ///
        /// @param delay how long to wait
        /// @param task the task; it must not block
        void after(Duration delay, Runnable task);
    }

    /// Logs a session out.
    @FunctionalInterface
    interface Logout {

        /// Logs a participant's session out with a text, if it is still the session of a connection.
        ///
        /// @param compId the participant's CompID
        /// @param connectionId the connection whose session is meant
        /// @param text the Logout's text
        void logout(String compId, long connectionId, String text);
    }

    /// One Logon that made its session pending, until its session is registered or it comes to
    /// nothing. Everything but `over` belongs to the owner thread.
    private static final class InFlight {
        private final String compId;
        private final long connectionId;
        private final long attempt;
        private final Answer answer;
        private boolean answered;
        /// Set once the Logon needs no tail any more: a fetch that has not started is not made.
        private volatile boolean over;

        InFlight(final String compIdArg, final long connectionIdArg, final long attemptArg,
                final Answer answerArg) {
            this.compId = compIdArg;
            this.connectionId = connectionIdArg;
            this.attempt = attemptArg;
            this.answer = answerArg;
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(GatewayLogons.class);
    /// How many ended connections are remembered.
    private static final int CLOSED_KEPT = 4096;

    private final WaitingReports waiting;
    private final Tails tails;
    private final ArtioOutboundEventPoller poller;
    private final Consumer<Runnable> owner;
    private final Executor executor;
    private final Later later;
    private final IntFunction<@Nullable String> symbolOf;
    private final Logout logout;
    private final Duration timeout;
    // What follows is read and written on the owner thread only.
    /// Each participant's latest Logon that is on its way, by its CompID.
    private final Map<String, InFlight> pending = new HashMap<>();
    /// The same Logons by their connection, until the session is registered or the connection ends.
    private final Map<Long, InFlight> byConnection = new HashMap<>();
    /// The connection of each participant's registered session.
    private final Map<String, Long> registered = new HashMap<>();
    /// The connections that ended lately: a registration that comes after its connection's end
    /// (a library that lags) is of a session that is gone.
    private final Set<Long> closed = Collections.newSetFromMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<Long, Boolean> eldest) {
            return size() > CLOSED_KEPT;
        }
    });

    /// Creates the handler.
    ///
    /// @param waitingArg what each session is owed
    /// @param tailsArg fetches a tail from a replica
    /// @param pollerArg the outbound poller, on whose thread the reports are sent
    /// @param ownerArg runs work on the owner thread, the outbound poller's, in the order given
    /// @param executorArg runs the requests to a replica
    /// @param laterArg runs a Logon's time-out
    /// @param symbolOfArg an instrument's FIX symbol by its id
    /// @param logoutArg logs a connection's session out, with a text
    /// @param timeoutArg how long a tail may take
    GatewayLogons(final WaitingReports waitingArg, final Tails tailsArg, final ArtioOutboundEventPoller pollerArg,
            final Consumer<Runnable> ownerArg, final Executor executorArg, final Later laterArg,
            final IntFunction<@Nullable String> symbolOfArg, final Logout logoutArg, final Duration timeoutArg) {
        this.waiting = waitingArg;
        this.tails = tailsArg;
        this.poller = pollerArg;
        this.owner = ownerArg;
        this.executor = executorArg;
        this.later = laterArg;
        this.symbolOf = symbolOfArg;
        this.logout = logoutArg;
        this.timeout = timeoutArg;
    }

    /// A Logon has passed its credentials and its dialect. Called on any thread: the Logon is
    /// decided on the owner thread.
    ///
    /// @param compId the participant's CompID
    /// @param msgSeqNum the Logon's `MsgSeqNum`
    /// @param connectionId the connection it arrived on
    /// @param answer answers the Logon, now or later, from any thread
    void onLogon(final String compId, final int msgSeqNum, final long connectionId, final Answer answer) {
        owner.accept(() -> decide(compId, msgSeqNum, connectionId, answer));
    }

    private void decide(final String compId, final int msgSeqNum, final long connectionId, final Answer answer) {
        List<WaitingReports.Place> places = new ArrayList<>();
        WaitingReports.Logon decision = waiting.logon(compId, msgSeqNum == 1, places);
        switch (decision) {
            case MUST_RESET -> {
                LOG.warn("Refusing the Logon of {} at MsgSeqNum {}: its first Logon since this gateway started "
                        + "must start at 1", compId, msgSeqNum);
                answer.refuse(RESET_TEXT);
            }
            case NOTHING_WAITS -> {
                InFlight logon = onItsWay(compId, connectionId, answer);
                logon.answered = true;
                answer.accept();
            }
            case FETCH_TAIL -> {
                InFlight logon = onItsWay(compId, connectionId, answer);
                long deadline = System.nanoTime() + timeout.toNanos();
                // The Logon is answered within its time whether or not a thread is free to fetch:
                // when every thread waits for a replica, a queued Logon is refused at its deadline.
                later.after(timeout, () -> owner.accept(() -> timedOut(logon)));
                executor.execute(() -> fetchFor(logon, places, deadline));
            }
            // The participant has a session, on or on its way, which stays as it is: the engine
            // decides between the two connections.
            case LEFT_AS_IT_IS -> answer.accept();
            default -> throw new IllegalStateException("unknown decision " + decision);
        }
    }

    /// The Logon that made its session pending is the participant's latest: one before it that is
    /// still on its way has come to nothing, and the session that was registered before is gone.
    private InFlight onItsWay(final String compId, final long connectionId, final Answer answer) {
        InFlight logon = new InFlight(compId, connectionId, waiting.attempt(compId), answer);
        InFlight before = pending.put(compId, logon);
        if (before != null) {
            refuse(before);
            byConnection.remove(before.connectionId, before);
        }
        byConnection.put(connectionId, logon);
        registered.remove(compId);
        return logon;
    }

    /// Refuses a Logon that is not answered yet; its fetch, if it has not started, is not made.
    private void refuse(final InFlight logon) {
        logon.over = true;
        if (!logon.answered) {
            logon.answered = true;
            logon.answer.refuse(NO_REPLICA_TEXT);
        }
    }

    /// A Logon came to nothing: if it is still its participant's latest, the session is off, and
    /// stays owed.
    private void cameToNothing(final InFlight logon) {
        logon.over = true;
        byConnection.remove(logon.connectionId, logon);
        if (pending.remove(logon.compId, logon)) {
            waiting.off(logon.compId);
        }
    }

    /// A Logon's time has run out. If it is not answered yet (its fetch is still queued, or still
    /// asking), it is refused, and the session stays owed.
    private void timedOut(final InFlight logon) {
        if (!logon.answered) {
            LOG.warn("Refusing the Logon of {}: its waiting reports were not fetched within {}", logon.compId,
                    timeout);
            refuse(logon);
            cameToNothing(logon);
        }
    }

    /// On a fetch thread: asks a replica for the Logon's tail, and gives it to the owner thread.
    private void fetchFor(final InFlight logon, final List<WaitingReports.Place> places, final long deadlineNanos) {
        if (logon.over) {
            return; // refused already: its time ran out, its connection ended, or a later Logon took its place
        }
        List<WaitingReports.Report> tail;
        try {
            tail = fetch(logon.compId, places, deadlineNanos);
        } catch (final RuntimeException e) {
            // A tail that cannot be read is no tail: the Logon is answered all the same, and the
            // thread and its connection to the replica go on.
            LOG.error("The waiting reports of {} could not be read", logon.compId, e);
            tail = null;
        }
        final List<WaitingReports.Report> fetched = tail;
        owner.accept(() -> fetched(logon, fetched));
    }

    private void fetched(final InFlight logon, final @Nullable List<WaitingReports.Report> tail) {
        if (logon.answered) {
            return; // refused meanwhile; the tail is as of an older place, and belongs to no Logon
        }
        if (tail == null) {
            LOG.warn("Refusing the Logon of {}: no replica gave its waiting reports within {}", logon.compId,
                    timeout);
            refuse(logon);
            cameToNothing(logon);
        } else if (pending.get(logon.compId) == logon && waiting.fetched(logon.compId, logon.attempt, tail)) {
            logon.answered = true;
            logon.answer.accept();
        } else {
            refuse(logon);
            cameToNothing(logon);
        }
    }

    /// The connection of a Logon ended. If it was its participant's latest Logon and its session
    /// was never registered, the Logon came to nothing. A connection that lost to a later Logon of
    /// its participant, or whose session was registered, changes nothing here. Called on any thread.
    ///
    /// @param connectionId the connection
    void connectionClosed(final long connectionId) {
        owner.accept(() -> {
            closed.add(connectionId);
            InFlight logon = byConnection.get(connectionId);
            if (logon != null) {
                refuse(logon); // to a connection that has ended, which does not notice
                cameToNothing(logon);
            }
        });
    }

    @Override
    public void loggedOn(final String compId, final long connectionId, final Runnable logonEntry) {
        owner.accept(() -> registered(compId, connectionId, logonEntry));
    }

    private void registered(final String compId, final long connectionId, final Runnable logonEntry) {
        if (closed.contains(connectionId)) {
            // The registration comes after its connection's end: the session is gone, and the
            // participant's reports are those of its next Logon, which may be on its way already.
            LOG.info("The session of {} is registered after its connection {} ended: nothing is sent to it",
                    compId, connectionId);
            return;
        }
        // The work is this Logon's: if the participant logs on again before it is done, it does
        // nothing more. A connection whose Logon made nothing pending (the participant had a
        // session, on or on its way) takes the participant's latest, and its place: that one's
        // end must not turn off the session that this one has.
        InFlight own = byConnection.remove(connectionId);
        if (own != null) {
            pending.remove(compId, own);
        } else {
            InFlight other = pending.remove(compId);
            if (other != null) {
                refuse(other); // if it is still held: its tail would be for a session that this one has taken
            }
        }
        long attempt = own != null ? own.attempt : waiting.attempt(compId);
        registered.put(compId, connectionId);
        poller.sendWaitingBetweenEvents(compId, attempt, new ArtioOutboundEventPoller.AfterWaiting() {
            @Override
            public void on() {
                logonEntry.run();
            }

            @Override
            public void off(final boolean tooMany) {
                // A session that is still connected must not stay logged on without its reports.
                if (tooMany) {
                    LOG.warn("More than {} reports arrived for {} during its Logon: the session is logged out, "
                            + "and its reports wait for its next Logon", WaitingReports.HELD_LIMIT, compId);
                    logout.logout(compId, connectionId, TOO_MANY_TEXT);
                } else {
                    LOG.info("The waiting reports of {} were not all sent: the session is logged out if it is "
                            + "still connected, and they wait for its next Logon", compId);
                    logout.logout(compId, connectionId, NOT_ALL_SENT_TEXT);
                }
            }
        });
    }

    @Override
    public void loggedOff(final String compId, final long connectionId) {
        owner.accept(() -> {
            // Only the session that is registered: one that ended after the participant's next
            // Logon was taken changes nothing of that Logon.
            if (registered.remove(compId, connectionId)) {
                waiting.off(compId);
            }
        });
    }

    /// A session did not take a report while it was logged on: it is logged out, so that it does
    /// not stay connected while its reports wait. On the owner thread.
    ///
    /// @param compId the participant's CompID
    void notTaken(final String compId) {
        Long connectionId = registered.get(compId);
        if (connectionId != null) {
            logout.logout(compId, connectionId, NOT_TAKEN_TEXT);
        }
    }

    /// Fetches and converts a tail.
    ///
    /// @param compId the participant's CompID
    /// @param places the gateway's place in each shard
    /// @param deadlineNanos when to give up, as a `System.nanoTime()` value
    /// @return the reports, or `null` if no replica answered
    @Nullable List<WaitingReports.Report> fetch(final String compId, final List<WaitingReports.Place> places,
            final long deadlineNanos) {
        List<RecordId> ids = new ArrayList<>();
        for (final WaitingReports.Place place : places) {
            ids.add(place.recordNumber() == 0L ? RecordId.NONE
                    : new RecordId(place.incarnation(), place.recordNumber()));
        }
        List<TailReport> tail = tails.tail(compId, ids, deadlineNanos);
        return tail == null ? null : convert(tail, symbolOf);
    }

    /// A tail's reports as the session layer sends them again: each record's event, with its
    /// record's identity, and the order right after it.
    ///
    /// @param tail the tail, as a replica gave it
    /// @param symbolOf an instrument's FIX symbol by its id
    /// @return the reports, in the tail's order
    static List<WaitingReports.Report> convert(final List<TailReport> tail,
            final IntFunction<@Nullable String> symbolOf) {
        SbeCodec codec = new SbeCodec();
        ByteBuffer buffer = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
        List<WaitingReports.Report> reports = new ArrayList<>(tail.size());
        for (final TailReport entry : tail) {
            ReadBackState.Report report = entry.report();
            byte[] record = report.record();
            if (record.length <= ClusterProtocol.OUT_BODY_OFFSET
                    || record.length > ClusterProtocol.MAX_RECORD_LENGTH) {
                LOG.error("A waiting report of record {} of shard {} is {} bytes, which is no output record: not "
                        + "sent", report.recordNumber(), entry.shard(), record.length);
                continue;
            }
            buffer.clear();
            buffer.put(0, record, ClusterProtocol.OUT_BODY_OFFSET, record.length - ClusterProtocol.OUT_BODY_OFFSET);
            MatchingEvent decoded = codec.decode(buffer, 0);
            MutableMatchingEvent event = new MutableMatchingEvent();
            event.eventType(decoded.eventType())
                    .orderId(decoded.orderId())
                    .execType(decoded.execType())
                    .fillPrice(decoded.fillPrice())
                    .fillQuantity(decoded.fillQuantity())
                    .leavesQuantity(decoded.leavesQuantity())
                    .cumulativeQuantity(decoded.cumulativeQuantity())
                    .eventSeqNo(decoded.eventSeqNo())
                    .receiptTimestampNs(decoded.receiptTimestampNs())
                    .executionTimestampNs(decoded.executionTimestampNs())
                    .clOrdId(decoded.clOrdId())
                    .fillId(decoded.fillId())
                    .refusal(decoded.refusedCommandType(), decoded.refusalReason())
                    .streamEventId((long) (entry.shard() + 1) << 48 | report.recordNumber())
                    .logIncarnation(report.incarnation())
                    .replaceFill(decoded.isReplaceFill())
                    .sessionId(decoded.sessionId())
                    .attribution(decoded.instrumentId(), decoded.side(), decoded.accountId());
            reports.add(new WaitingReports.Report(entry.shard(), report.recordNumber(), event,
                    orderAfter(report.after(), symbolOf)));
        }
        return reports;
    }

    /// The order right after a report, from the replica's snapshot; `null` if its block cannot be
    /// read or its instrument is not known.
    private static @Nullable MutableOrderContext orderAfter(final ReadBackState.After after,
            final IntFunction<@Nullable String> symbolOf) {
        byte[] bytes = after.block();
        try {
            ClientBlock.Order block = ClientBlock.decode(bytes, 0, bytes.length);
            String symbol = symbolOf.apply(block.order().instrumentId());
            return symbol == null ? null : ReadBackInstaller.contextOf(block, symbol, after.openQuantity(),
                    after.doneQuantity(), after.fillValue(), after.clOrdId(), after.previousClOrdId());
        } catch (final ClientBlock.RefusedException e) {
            LOG.error("A waiting report's client block cannot be read: {}", e.getMessage());
            return null;
        }
    }
}
