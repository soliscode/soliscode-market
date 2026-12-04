/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;

/// T-0513 (ADR 056, section 5) — what a gateway on a matching cluster knows of the reports that
/// each of its sessions is owed. A gateway keeps no report for a participant that is logged off:
/// at a Logon it asks an aggregation replica for the session's report tail, and sends what the
/// session lacks.
///
/// For each session (by its participant's CompID) the gateway knows, in its memory only:
///
/// - whether the session has logged on since the gateway started (its first Logon must start at 1);
/// - the last record of each shard that the gateway itself has sent it;
/// - whether a report of its orders was read since and not sent (it is **owed** a tail).
///
/// A session is **off** (logged off: a report of its orders is not sent, and the session is owed
/// a tail), **pending** (its Logon is on its way: its reports are **held** here, in order, while
/// its tail is fetched), or **on** (its reports are sent as they come). It goes from pending to on
/// only on the thread that routes the shards' events, between two events, once the tail's reports
/// and then the held ones are sent: so a session gets its reports in the output's order, each once
/// from this gateway.
///
/// A session stays owed until it has gone on: a Logon that comes to nothing (no replica answers,
/// the connection ends, a report is not taken) leaves it owed, and its next Logon fetches again.
/// A tail is everything after the last record that the gateway sent, so fetching again repeats
/// nothing.
///
/// Thread safety: one owner thread, the one that routes the shards' events (the outbound
/// poller's), reads and writes all of it, with no lock: a report on its way to a session takes
/// none. Every other thread hands its work to that thread ([ArtioOutboundEventPoller#betweenEvents]).
/// Only [#start] is called elsewhere, by the thread that reads the gateway's state back, before
/// the gateway's first event: what it writes is published by a volatile field that the owner
/// reads. Once the owner is known ([#ownedBy]), the calls that change a session's state refuse
/// any other thread.
public final class WaitingReports {

    /// The most reports that are held for one session while its tail is fetched. Past it the
    /// Logon comes to nothing, and the session stays owed.
    public static final int HELD_LIMIT = 100_000;

    /// A place in a shard's output: a record, by its incarnation and number.
    ///
    /// @param incarnation the record's log incarnation
    /// @param recordNumber the record's number; 0 for none
    public record Place(long incarnation, long recordNumber) {
    }

    /// One report of a session's tail, to be sent again.
    ///
    /// @param shard the shard of its record
    /// @param recordNumber its record's number
    /// @param event the record's event, with its record's identity
    /// @param after the order right after the event; `null` if the order's block could not be read
    public record Report(int shard, long recordNumber, MatchingEvent event, @Nullable MutableOrderContext after) {
    }

    /// One report that was read while its session was pending: the report as it was made, kept
    /// until the session's tail is sent.
    ///
    /// @param shard the shard of its record
    /// @param recordNumber its record's number
    /// @param report the `ExecutionReport`, or `null` for a cancel reject
    /// @param reject the `OrderCancelReject`, or `null` for an execution report
    /// @param cancelledOrder the order that the report says is cancelled, or 0: a mass cancel's
    ///        confirmation is recorded once the report is sent
    public record Held(int shard, long recordNumber, @Nullable MutableOeExecReportView report,
            @Nullable MutableOeCancelRejectView reject, long cancelledOrder) {
    }

    /// What is sent to a session whose Logon is answered: the tail's reports that it lacks, then
    /// the reports that were held meanwhile.
    ///
    /// @param tail the tail's reports after the last record that the gateway itself sent
    /// @param held the held reports that are in no tail
    public record Waiting(List<Report> tail, List<Held> held) {
    }

    /// What the gateway does with a Logon.
    public enum Logon {
        /// The session's first Logon since the gateway started does not start at 1: it is refused.
        MUST_RESET,
        /// The Logon may be answered once the session's tail is fetched as of the places given.
        FETCH_TAIL,
        /// The Logon may be answered: the session lacks nothing that the gateway has read.
        NOTHING_WAITS,
        /// The participant has a session that is on, or one whose Logon is on its way. Nothing of
        /// it is changed: the FIX engine refuses a second connection of a session, or the new one
        /// takes the first one's place.
        LEFT_AS_IT_IS
    }

    /// What the routing thread does with a report of a session's order.
    public enum Now {
        /// The session is on: send it.
        SEND,
        /// The session's Logon is on its way: hold it ([#hold], [#holdReject]).
        HOLD,
        /// The session is off: the report is not sent, and the session is owed a tail.
        NOT_SENT
    }

    private static final int OFF = 0;
    private static final int PENDING = 1;
    private static final int ON = 2;

    private static final class Session {
        private boolean seen;
        private boolean always;
        private boolean owed;
        private boolean overflowed;
        private boolean tailNeeded;
        private long attempt;
        private int state = OFF;
        private long notSent;
        private final long[] lastSent;
        private final long[] captured;
        private @Nullable List<Report> tail;
        private final List<Held> held = new ArrayList<>();

        Session(final int shards) {
            this.lastSent = new long[shards];
            this.captured = new long[shards];
        }
    }

    private final int shards;
    private final long[] appliedNumber;
    private final long[] appliedIncarnation;
    private final long[] fences;
    private final Map<String, Session> sessions = new HashMap<>();
    /// Written last by [#start], and read first by the owner: it publishes the places and the fences.
    private volatile boolean started;
    private volatile @Nullable Thread ownerThread;

    /// Creates the state for a venue of `shardsArg` shards.
    ///
    /// @param shardsArg the number of matching shards
    public WaitingReports(final int shardsArg) {
        this.shards = shardsArg;
        this.appliedNumber = new long[shardsArg];
        this.appliedIncarnation = new long[shardsArg];
        this.fences = new long[shardsArg];
    }

    /// The gateway has read its state back: its place in each shard is the state's, and a report
    /// at or before its fence record there may have been sent by the gateway before it.
    ///
    /// @param places the state's place in each shard
    /// @param fenceRecords the number of this gateway's fence record in each shard
    public void start(final List<Place> places, final long[] fenceRecords) {
        for (int shard = 0; shard < shards; shard++) {
            appliedIncarnation[shard] = places.get(shard).incarnation();
            appliedNumber[shard] = places.get(shard).recordNumber();
            fences[shard] = fenceRecords[shard];
        }
        started = true;
    }

    /// {@return whether the gateway has read its state back}
    public boolean started() {
        return started;
    }

    /// The thread that routes the shards' events owns this state from here on.
    ///
    /// @param thread the owner thread
    public void ownedBy(final Thread thread) {
        if (ownerThread != thread) {
            ownerThread = thread;
        }
    }

    /// A session's state is changed only on the owner thread.
    private void onOwner() {
        final Thread thread = ownerThread;
        if (thread != null && thread != Thread.currentThread()) {
            throw new IllegalStateException("a session's waiting reports are changed on " + thread.getName()
                    + " only, not on " + Thread.currentThread().getName());
        }
    }

    /// The routing thread is about to route an event of a shard: the gateway's place there is that
    /// event's record.
    ///
    /// @param shard the shard
    /// @param recordNumber the event's record number
    /// @param incarnation the record's log incarnation
    public void applied(final int shard, final long recordNumber, final long incarnation) {
        if (started && shard >= 0 && shard < shards) {
            appliedIncarnation[shard] = incarnation;
            appliedNumber[shard] = recordNumber;
        }
    }

    /// A session that keeps its own reports whether or not it is connected (a FIXP session): its
    /// reports are always given to it.
    ///
    /// @param compId the participant's CompID
    public void alwaysOn(final String compId) {
        onOwner();
        Session session = session(compId);
        session.always = true;
        session.seen = true;
        session.state = ON;
    }

    /// A report of a session's order was read: what to do with it now.
    ///
    /// @param compId the participant's CompID, or `null` if the order's is not known
    /// @return whether to send it, hold it, or leave it for the session's next tail
    public Now now(final @Nullable String compId) {
        if (compId == null) {
            return Now.SEND;
        }
        Session session = session(compId);
        if (session.state == ON) {
            return Now.SEND;
        }
        if (session.state == PENDING) {
            return Now.HOLD;
        }
        session.owed = true;
        session.notSent++;
        return Now.NOT_SENT;
    }

    /// Holds an `ExecutionReport` of a pending session until its tail is sent.
    ///
    /// @param compId the participant's CompID
    /// @param shard the shard of the report's record
    /// @param recordNumber the record's number
    /// @param report a copy of the report, which this keeps
    /// @param cancelledOrder the order that the report says is cancelled, or 0
    public void hold(final String compId, final int shard, final long recordNumber,
            final MutableOeExecReportView report, final long cancelledOrder) {
        keep(compId, new Held(shard, recordNumber, report, null, cancelledOrder));
    }

    /// Holds an `OrderCancelReject` of a pending session until its tail is sent.
    ///
    /// @param compId the participant's CompID
    /// @param shard the shard of the refusal's record
    /// @param recordNumber the record's number
    /// @param reject a copy of the reject, which this keeps
    public void holdReject(final String compId, final int shard, final long recordNumber,
            final MutableOeCancelRejectView reject) {
        keep(compId, new Held(shard, recordNumber, null, reject, 0L));
    }

    private void keep(final String compId, final Held report) {
        Session session = session(compId);
        if (session.state != PENDING) {
            // The Logon came to nothing meanwhile: the report is for the next tail.
            session.owed = true;
            session.notSent++;
            return;
        }
        if (session.overflowed || session.held.size() >= HELD_LIMIT) {
            session.held.clear();
            session.overflowed = true;
            session.owed = true;
            return;
        }
        session.held.add(report);
    }

    /// A report was sent to a session, or was not.
    ///
    /// @param compId the participant's CompID
    /// @param shard the shard of the report's record
    /// @param recordNumber the record's number
    /// @param sent whether the session took the report: if not, the session is off from here on
    ///        and owed a tail, which has the report
    public void sent(final @Nullable String compId, final int shard, final long recordNumber,
            final boolean sent) {
        if (compId == null || shard < 0 || shard >= shards) {
            return;
        }
        Session session = session(compId);
        if (sent) {
            session.lastSent[shard] = Math.max(session.lastSent[shard], recordNumber);
        } else if (!session.always) {
            session.state = OFF;
            session.owed = true;
            session.notSent++;
            session.tail = null;
            session.held.clear();
        }
    }

    /// A Logon has arrived for a session, with its sequence number.
    ///
    /// @param compId the participant's CompID
    /// @param startsAtOne whether the Logon's `MsgSeqNum` is 1
    /// @param places receives the gateway's place in each shard, as of which the tail is to be fetched
    /// @return what to do with the Logon
    public Logon logon(final String compId, final boolean startsAtOne, final List<Place> places) {
        onOwner();
        Session session = session(compId);
        if (session.state != OFF) {
            return Logon.LEFT_AS_IT_IS;
        }
        if (!session.seen && !startsAtOne) {
            return Logon.MUST_RESET;
        }
        boolean waits = !session.seen || session.owed;
        session.state = PENDING;
        session.attempt++;
        session.tailNeeded = waits;
        session.tail = null;
        session.held.clear();
        session.overflowed = false;
        places.clear();
        for (int shard = 0; shard < shards; shard++) {
            long number = started ? appliedNumber[shard] : 0L;
            session.captured[shard] = number;
            places.add(new Place(appliedIncarnation[shard], number));
        }
        return waits ? Logon.FETCH_TAIL : Logon.NOTHING_WAITS;
    }

    /// The number of a session's latest Logon that made it pending ([#logon] with `FETCH_TAIL` or
    /// `NOTHING_WAITS`): a tail belongs to one Logon, and is taken only for that one ([#fetched]).
    ///
    /// @param compId the participant's CompID
    /// @return the Logon's number, 0 before any
    public long attempt(final String compId) {
        Session session = sessions.get(compId);
        return session == null ? 0L : session.attempt;
    }

    /// The tail that was fetched for a pending session, as of the places that its Logon was given.
    /// A tail of an earlier Logon of the session (its fetch was slow, and the participant has
    /// logged on again since) is dropped: it is as of an older place.
    ///
    /// @param compId the participant's CompID
    /// @param attempt the number of the Logon that the tail was fetched for ([#attempt])
    /// @param tail the tail's reports, in the output's order within each shard
    /// @return whether the tail was taken
    public boolean fetched(final String compId, final long attempt, final List<Report> tail) {
        onOwner();
        Session session = session(compId);
        if (session.state != PENDING || session.attempt != attempt) {
            return false;
        }
        session.tail = tail;
        return true;
    }

    /// The Logon was answered and the session is registered: on the routing thread, between two
    /// events, takes what is to be sent to it now, in this order: the fetched tail's reports after
    /// the last record that the gateway itself sent, then the held reports: all of them when no
    /// tail was fetched, and with a tail those that are after the place that it was fetched as of
    /// (a held report at or before it is in the tail).
    ///
    /// @param compId the participant's CompID
    /// @return what to send, or `null` if the session is not pending any more, more reports
    ///         arrived than are held ([#overflowed]), or the tail that its Logon needs is not
    ///         fetched (the session was registered through another connection than the one whose
    ///         Logon is held): its Logon has come to nothing
    public @Nullable Waiting take(final String compId) {
        onOwner();
        Session session = session(compId);
        if (session.state != PENDING || session.overflowed || (session.tailNeeded && session.tail == null)) {
            return null;
        }
        List<Report> lacking = lacking(session, session.tail);
        List<Held> after = new ArrayList<>();
        for (final Held report : session.held) {
            // Only a tail that was fetched has the reports up to the captured place: with none
            // fetched, every held report is sent (one can be at the captured place itself, when its
            // event was being routed as the Logon arrived).
            if (!session.tailNeeded || report.shard() < 0 || report.shard() >= shards
                    || report.recordNumber() > session.captured[report.shard()]) {
                after.add(report);
            }
        }
        session.tail = null;
        session.held.clear();
        return new Waiting(lacking, after);
    }

    /// Whether a session is still pending for the Logon of a number ([#attempt]): what is sent for
    /// a Logon is sent only while it is that Logon's turn.
    ///
    /// @param compId the participant's CompID
    /// @param attempt the Logon's number
    /// @return whether the session is pending for that Logon
    public boolean pending(final String compId, final long attempt) {
        Session session = sessions.get(compId);
        return session != null && session.state == PENDING && session.attempt == attempt;
    }

    /// The reports that were held for a pending session since its waiting reports were taken
    /// ([#take]): they are sent after those, in the order they were held.
    ///
    /// @param compId the participant's CompID
    /// @return the held reports, empty if none; `null` if more arrived than are held
    public @Nullable List<Held> takeHeld(final String compId) {
        Session session = session(compId);
        if (session.overflowed) {
            return null;
        }
        List<Held> more = new ArrayList<>(session.held);
        session.held.clear();
        return more;
    }

    /// The reports of a tail that a session lacks: those after the last record of their shard that
    /// the gateway itself sent it.
    ///
    /// @param compId the participant's CompID
    /// @param tail the tail's reports
    /// @return the lacking ones, in the tail's order
    public List<Report> lacking(final String compId, final List<Report> tail) {
        return lacking(session(compId), tail);
    }

    private List<Report> lacking(final Session session, final @Nullable List<Report> tail) {
        List<Report> lacking = new ArrayList<>();
        if (tail != null) {
            for (final Report report : tail) {
                if (report.shard() >= 0 && report.shard() < shards
                        && report.recordNumber() > session.lastSent[report.shard()]) {
                    lacking.add(report);
                }
            }
        }
        return lacking;
    }

    /// What [#take] gave was sent, on the routing thread: the session is on, and owed nothing.
    ///
    /// @param compId the participant's CompID
    /// @return whether the session is on now: `false` if it stopped being pending meanwhile (a
    ///         report was not taken, or it ended)
    public boolean on(final String compId) {
        onOwner();
        Session session = session(compId);
        if (session.state == PENDING) {
            session.state = ON;
            session.seen = true;
            session.owed = false;
        }
        return session.state == ON;
    }

    /// A session has ended, or its Logon came to nothing: its reports are not sent from here on.
    /// A pending session stays owed what was fetched and held for it.
    ///
    /// @param compId the participant's CompID
    public void off(final String compId) {
        onOwner();
        Session session = sessions.get(compId);
        if (session != null && !session.always) {
            if (session.state == PENDING) {
                session.owed = true;
            }
            session.state = OFF;
            session.tail = null;
            session.held.clear();
        }
    }

    /// Whether a session is on: its reports are sent as they come.
    ///
    /// @param compId the participant's CompID
    /// @return whether it is on
    public boolean isOn(final String compId) {
        Session session = sessions.get(compId);
        return session != null && session.state == ON;
    }

    /// Whether more reports arrived for a session during its latest Logon than are held.
    ///
    /// @param compId the participant's CompID
    /// @return whether its held reports overflowed
    public boolean overflowed(final String compId) {
        Session session = sessions.get(compId);
        return session != null && session.overflowed;
    }

    /// Whether a report at a record may have been sent by the gateway before this one: it is at or
    /// before this gateway's fence record in its shard.
    ///
    /// @param shard the shard
    /// @param recordNumber the record's number
    /// @return whether to mark it `PossResend=Y`
    public boolean possiblySent(final int shard, final long recordNumber) {
        return started && shard >= 0 && shard < shards && recordNumber <= fences[shard];
    }

    /// {@return the number of matching shards}
    public int shards() {
        return shards;
    }

    /// Whether a session is owed a tail: a report of its orders was read and not sent, or a Logon
    /// of it came to nothing.
    ///
    /// @param compId the participant's CompID
    /// @return whether it is owed
    public boolean owed(final String compId) {
        Session session = sessions.get(compId);
        return session != null && session.owed;
    }

    /// The reports of a session that were read and not sent since the gateway started.
    ///
    /// @param compId the participant's CompID
    /// @return the count
    public long notSent(final String compId) {
        Session session = sessions.get(compId);
        return session == null ? 0L : session.notSent;
    }

    private Session session(final String compId) {
        Session session = sessions.get(compId);
        if (session == null) {
            session = new Session(shards);
            sessions.put(compId, session);
        }
        return session;
    }
}
