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

import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.engine.SessionInfo;
import uk.co.real_logic.artio.messages.SessionState;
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

    private final FixEngine engine;
    private final String localCompId;
    private final Supplier<Collection<Session>> loggedOn;
    private final OfflineSessions offline;
    private final SequenceResets resets;

    /// Creates the reset.
    ///
    /// @param engineArg the order-entry engine
    /// @param localCompIdArg the venue's CompID on its order-entry sessions
    /// @param loggedOnArg the sessions logged on
    /// @param offlineArg the sessions held offline
    /// @param resetsArg the record of the resets
    public DailySequenceReset(final FixEngine engineArg, final String localCompIdArg,
            final Supplier<Collection<Session>> loggedOnArg, final OfflineSessions offlineArg,
            final SequenceResets resetsArg) {
        this.engine = engineArg;
        this.localCompId = localCompIdArg;
        this.loggedOn = loggedOnArg;
        this.offline = offlineArg;
        this.resets = resetsArg;
    }

    /// The end of `businessDate` reached the session layer.
    ///
    /// @param businessDate the business date that ended
    public void onDayEnd(final LocalDate businessDate) {
        if (resets.isReset(businessDate)) {
            return;
        }
        Set<String> done = new HashSet<>();
        int online = 0;
        for (final Session session : loggedOn.get()) {
            if (SessionOutboundWriter.resetSequenceNumbers(session) > 0) {
                online++;
            }
            done.add(session.compositeKey().remoteCompId());
        }
        List<String> away = new ArrayList<>();
        for (final Session session : offline.sessions()) {
            String compId = session.compositeKey().remoteCompId();
            if (session.state() == SessionState.DISCONNECTED && done.add(compId)) {
                SessionOutboundWriter.resetSequenceNumbers(session);
                away.add(compId);
            }
        }
        // A session the engine knows that is neither logged on nor held (its hold was refused).
        for (final SessionInfo info : engine.allSessions()) {
            String compId = info.sessionKey().remoteCompId();
            if (localCompId.equals(info.sessionKey().localCompId()) && done.add(compId)) {
                engine.resetSequenceNumber(info.sessionId());
                away.add(compId);
            }
        }
        resets.reset(businessDate, away);
        engine.pruneArchive(null);
        LOG.info("End of {}: order-entry sequence numbers start again at 1 ({} logged on, {} logged off); "
                + "the day's messages are no longer offered for resend", businessDate, online, away.size());
    }
}
