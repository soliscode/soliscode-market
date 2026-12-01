/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.fixoe.OeSessionSetup;

import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.engine.SessionInfo;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

/// T-0237 (the exchange model) — at the end of each business day the order-entry sessions' sequence
/// numbers start again at 1 for the next. The session layer does it when the day's `EOD_CUT` marker
/// reaches it (Feature 029 Rule EOD-2), after every report of the day before it, in every topology.
///
/// - A logged-on session is reset in the session: the venue sends a Logon with `ResetSeqNumFlag=Y`.
/// - A logged-off one is reset offline, and its participant's first Logon of the new day starts at
///   1 and continues the session ([SequenceResets]): the reports made for it since are fetched by
///   its resend request.
/// - The day's messages are no longer offered for resend: the archive keeps only each session's
///   current sequence ([FixEngine#pruneArchive]), which bounds its size on disk to about a day.
///
/// A date is reset once: the markers of the other shards, and a marker sent again after a restart,
/// change nothing.
///
/// Thread safety: [#onDayEnd] on the outbound event poller's thread.
public final class DailySequenceReset {

    private static final Logger LOG = LoggerFactory.getLogger(DailySequenceReset.class);

    /// What a reset found its session to be: logged on, its client away, or neither.
    private static final int ONLINE = 1;
    private static final int AWAY = 2;
    private static final int NEITHER = 0;

    private final FixEngine engine;
    private final String localCompId;
    private final Supplier<Collection<Session>> loggedOn;
    private final OfflineSessions offline;
    private final SequenceResets resets;
    private final OeSessionSetup setup;

    /// Creates the reset.
    ///
    /// @param engineArg the order-entry engine
    /// @param localCompIdArg the venue's CompID on its order-entry sessions
    /// @param loggedOnArg the sessions logged on
    /// @param offlineArg the sessions held offline
    /// @param resetsArg the record of the resets
    /// @param setupArg how a session's version is read
    public DailySequenceReset(final FixEngine engineArg, final String localCompIdArg,
            final Supplier<Collection<Session>> loggedOnArg, final OfflineSessions offlineArg,
            final SequenceResets resetsArg, final OeSessionSetup setupArg) {
        this.engine = engineArg;
        this.localCompId = localCompIdArg;
        this.loggedOn = loggedOnArg;
        this.offline = offlineArg;
        this.resets = resetsArg;
        this.setup = setupArg;
    }

    /// The end of `businessDate` reached the session layer.
    ///
    /// @param businessDate the business date that ended
    public void onDayEnd(final LocalDate businessDate) {
        if (resets.isReset(businessDate)) {
            return;
        }
        // T-0182: by session id, because a participant can have a session in each version.
        Set<Long> done = new HashSet<>();
        int online = 0;
        List<SequenceResets.Awaited> away = new ArrayList<>();
        for (final Session session : loggedOn.get()) {
            // T-0182: one registered while its client was away is awaited, as one that is held is. Else
            // its first Logon, at 1, would start it afresh and lose the reports made since the reset.
            int reset = SessionOutboundWriter.locked(session, () -> resetRegistered(session));
            if (reset == ONLINE) {
                online++;
            }
            if (done.add(session.id()) && reset == AWAY) {
                away.add(awaited(session.compositeKey()));
            }
        }
        for (final Session session : offline.sessions()) {
            if (SessionOutboundWriter.locked(session, () -> resetHeld(session, done)) == AWAY) {
                away.add(awaited(session.compositeKey()));
            }
        }
        // A session the engine knows that is neither logged on nor held: its hold was refused, or it is
        // not its participant's current one.
        for (final SessionInfo info : engine.allSessions()) {
            if (localCompId.equals(info.sessionKey().localCompId()) && done.add(info.sessionId())) {
                engine.resetSequenceNumber(info.sessionId());
                away.add(awaited(info.sessionKey()));
            }
        }
        resets.reset(businessDate, away);
        engine.pruneArchive(null);
        LOG.info("End of {}: order-entry sequence numbers start again at 1 ({} logged on, {} logged off); "
                + "the day's messages are no longer offered for resend", businessDate, online, away.size());
    }

    /// Under the session's send lock, as [#resetHeld] is: the library's poll, which changes its state,
    /// waits, so the state is the one it is reset in.
    private static int resetRegistered(final Session session) {
        boolean away = session.state() == SessionState.DISCONNECTED;
        boolean sent = SessionOutboundWriter.resetSequenceNumbers(session) > 0;
        if (away) {
            return AWAY;
        }
        return sent ? ONLINE : NEITHER;
    }

    private static int resetHeld(final Session session, final Set<Long> done) {
        if (session.state() != SessionState.DISCONNECTED || !done.add(session.id())) {
            return NEITHER;
        }
        SessionOutboundWriter.resetSequenceNumbers(session);
        return AWAY;
    }

    private SequenceResets.Awaited awaited(final CompositeKey key) {
        return new SequenceResets.Awaited(key.remoteCompId(), setup.versionOf(key));
    }
}
