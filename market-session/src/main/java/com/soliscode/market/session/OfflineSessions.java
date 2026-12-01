/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.fixoe.OeSessionDialects;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.engine.SessionInfo;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.Session;

/// T-0237 — the order-entry sessions of participants who are logged off, held by the venue's
/// library as Artio offline sessions, so that their execution reports are not lost.
///
/// A report sent to an offline session is not sent to anyone: Artio numbers it in the session and
/// keeps it in the engine's archive. When the participant logs on again without starting afresh,
/// Artio reattaches the same session, and the participant's resend request fetches the report, with
/// its original `ExecID` (the exchange model: sequence numbers kept across logons within a trading
/// day, gaps filled by resend).
///
/// A session is held when its participant disconnects ([#hold]), and at start-up for every session
/// the engine knows ([#holdKnown]). A report for a participant whose session is not held yet waits
/// a moment for it ([#sessionFor]). Only the sessions asked for here are held: a session acquired
/// offline otherwise (a spare's takeover, T-0269) is not this holder's.
///
/// What the heap holds is one Artio session per participant who is logged off, bounded by the
/// participants on file: the reports themselves are in the archive, on disk.
///
/// Thread safety: [#hold] and [#onAcquired] on the library's thread; [#sessionFor] on any other
/// (it waits for the library's thread); the held sessions in a concurrent map.
public final class OfflineSessions {

    private static final Logger LOG = LoggerFactory.getLogger(OfflineSessions.class);
    private static final long REPLY_TIMEOUT_MS = 5_000L;
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(2);

    private final FixLibrary library;
    private final FixEngine engine;
    private final String localCompId;
    private final OeSessionDialects dialects;
    /// The held sessions by CompID: each is its participant's current one.
    private final Map<String, Session> held = new ConcurrentHashMap<>();
    /// The requests for sessions not acquired yet, by Artio session id.
    private final Map<Long, Reply<SessionReplyStatus>> requested = new ConcurrentHashMap<>();

    /// Creates the holder.
    ///
    /// @param libraryArg the order-entry library
    /// @param engineArg the order-entry engine (in this process)
    /// @param localCompIdArg the venue's CompID on its order-entry sessions
    /// @param dialectsArg the participants' current dialects, so which of their sessions is current
    public OfflineSessions(final FixLibrary libraryArg, final FixEngine engineArg, final String localCompIdArg,
            final OeSessionDialects dialectsArg) {
        this.dialects = dialectsArg;
        this.library = libraryArg;
        this.engine = engineArg;
        this.localCompId = localCompIdArg;
    }

    /// Asks the engine for an offline session to hold, unless it is asked for already. The answer
    /// comes through [#onAcquired].
    ///
    /// @param sessionId the Artio session id
    /// @return the request's reply, or `null` if it was asked for already or could not be made
    public @Nullable Reply<SessionReplyStatus> hold(final long sessionId) {
        AtomicReference<Reply<SessionReplyStatus>> reply = new AtomicReference<>();
        SessionOutboundWriter.locked(library, () -> {
            if (inFlight(requested.get(sessionId))) {
                return 0;
            }
            Reply<SessionReplyStatus> request = library.requestSession(sessionId, FixLibrary.NO_MESSAGE_REPLAY,
                    FixLibrary.NO_MESSAGE_REPLAY, REPLY_TIMEOUT_MS);
            if (request != null) {
                requested.put(sessionId, request);
            }
            reply.set(request);
            return 0;
        });
        return reply.get();
    }

    /// Holds a session whose participant has disconnected, if it is the participant's current one
    /// (T-0182: one in another version stays in the engine, and nothing is sent on it).
    ///
    /// @param session the session
    void holdDisconnected(final Session session) {
        if (dialects.isCurrent(session.compositeKey())) {
            hold(session.id());
        }
    }

    /// Holds every participant's current order-entry session the engine knows: at start-up, before the
    /// acceptor is bound, every one is offline. Waits for the answers.
    public void holdKnown() {
        List<Reply<SessionReplyStatus>> replies = new ArrayList<>();
        for (final SessionInfo info : engine.allSessions()) {
            if (localCompId.equals(info.sessionKey().localCompId()) && dialects.isCurrent(info.sessionKey())) {
                Reply<SessionReplyStatus> reply = hold(info.sessionId());
                if (reply != null) {
                    replies.add(reply);
                }
            }
        }
        long deadline = System.nanoTime() + WAIT_NANOS;
        for (final Reply<SessionReplyStatus> reply : replies) {
            await(reply, deadline);
        }
        LOG.info("Holding {} order-entry sessions offline (of {} the engine knows)", held.size(), replies.size());
    }

    /// Called for each session the library acquires: an offline one this holder asked for is held.
    ///
    /// @param session the acquired session
    /// @return whether the session is held (offline, asked for here: not a logon)
    public boolean onAcquired(final Session session) {
        if (session.state() != SessionState.DISCONNECTED) {
            return false;
        }
        Reply<SessionReplyStatus> request = requested.remove(session.id());
        if (request == null || !(inFlight(request) || request.resultIfPresent() == SessionReplyStatus.OK)) {
            return false;
        }
        String compId = session.compositeKey().remoteCompId();
        held.put(compId, session);
        LOG.debug("Holding {}'s session offline (sent {}, received {})", compId, session.lastSentMsgSeqNum(),
                session.lastReceivedMsgSeqNum());
        return true;
    }

    /// T-0182: a logon was refused, so it is not registered. Until it disconnects, its participant's
    /// reports go to it: Artio has reattached the session, which numbers and keeps them. Then
    /// [#letGo] lets this object go, which Artio has closed, and the session is held again.
    ///
    /// @param session the refused logon's session
    void onRefused(final Session session) {
        if (dialects.isCurrent(session.compositeKey())) {
            held.put(session.compositeKey().remoteCompId(), session);
        }
    }

    /// T-0182: this object of a session is not to be sent on any more: it has disconnected, or the
    /// engine has taken its session back. Only a refused logon's is held then ([#onRefused]).
    ///
    /// @param session the object
    void letGo(final Session session) {
        held.remove(session.compositeKey().remoteCompId(), session);
    }

    /// Called once a logon is registered: the participant's session is no longer held.
    ///
    /// @param session the logged-on session
    public void onLoggedOn(final Session session) {
        String compId = session.compositeKey().remoteCompId();
        if (held.remove(compId) != null) {
            LOG.info("{} logged on again on its held session ({}, sent {}, received {})", compId, session.state(),
                    session.lastSentMsgSeqNum(), session.lastReceivedMsgSeqNum());
        }
    }

    /// The participant's current session, offline: held now or asked for and waited for. Not on the library's
    /// thread, which answers the request.
    ///
    /// @param compId the participant's CompID
    /// @return the session, or `null` if the engine does not know the participant or did not give it
    public @Nullable Session sessionFor(final String compId) {
        Session session = held.get(compId);
        if (session != null) {
            return session;
        }
        long deadline = System.nanoTime() + WAIT_NANOS;
        String version = dialects.currentDialect(compId).beginString();
        Reply<Long> id = engine.lookupSessionId(localCompId, compId, null, null,
                dialects.setup().lookupLocationId(version), null);
        if (!await(id, deadline) || id.resultIfPresent() == null) {
            return null;
        }
        long sessionId = id.resultIfPresent();
        Reply<SessionReplyStatus> reply = hold(sessionId);
        if (reply == null) {
            // Asked for already (its participant has just disconnected): held when it is acquired.
            Reply<SessionReplyStatus> pending = requested.get(sessionId);
            if (pending != null) {
                await(pending, deadline);
            }
        } else if (await(reply, deadline) && reply.resultIfPresent() != SessionReplyStatus.OK) {
            LOG.warn("{}'s session could not be held offline: {}", compId, reply.resultIfPresent());
        }
        return held.get(compId);
    }

    /// The participants whose sessions are held.
    ///
    /// @return their CompIDs
    public Collection<String> participants() {
        return List.copyOf(held.keySet());
    }

    /// The held sessions.
    ///
    /// @return the sessions
    public Collection<Session> sessions() {
        return List.copyOf(held.values());
    }

    private static boolean inFlight(final @Nullable Reply<?> reply) {
        return reply != null && reply.isExecuting();
    }

    private static boolean await(final Reply<?> reply, final long deadline) {
        while (reply.isExecuting()) {
            if (System.nanoTime() - deadline >= 0) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return reply.hasCompleted();
    }
}
