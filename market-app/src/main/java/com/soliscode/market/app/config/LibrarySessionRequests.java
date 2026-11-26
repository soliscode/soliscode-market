/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;

import org.agrona.collections.Long2LongHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.ReceivedSequenceNumbers;
import com.soliscode.market.session.SessionOutboundWriter;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.builder.AbstractResendRequestEncoder;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.Session;

/// T-0456: the order-entry library's requests for the sessions its engine announces, and what is
/// done with the engine's answers.
///
/// The engine announces a session when a client logs on, and again when it has timed the library
/// out (the library did not poll for its reply timeout: in the report, the whole process had
/// stalled) and the library has reconnected: meanwhile the engine held the session, and logged what
/// the client sent. The library asks for each session with a replay of what it has not taken: from
/// just after the last message it took ([ReceivedSequenceNumbers#resendFrom]), or from the Logon on
/// the session's first hand-over (T-0325). Before, it always asked from the Logon, so a replay after
/// a reconnect would have taken every order since the Logon a second time.
///
/// The answers:
///
/// - `OK`, or `SEQUENCE_NUMBER_TOO_HIGH` (nothing came after the last message taken): the session
///   is the library's, with nothing missing.
/// - `MISSING_MESSAGES`: the engine handed the session over but could not replay all of it (in the
///   report its archive client had been closed by the stall). What it could not replay was never
///   taken, and the client has no answer for it; the venue asks the client to send it again
///   (`ResendRequest` from just after the last message the replay delivered, to the end: the engine
///   resumes the session as it answers, so the last message taken tells nothing of where the
///   replay stopped; [ReceivedSequenceNumbers#lastReplayed] does). The client's resent orders carry
///   `PossDupFlag=Y`, so one already taken is not taken again (`ArtioMarketAcceptor`).
///   Before, nothing looked at the answer: those orders were lost without a word.
/// - Any other answer: the session was not handed over. The engine announces it again when the
///   library reconnects, and it is asked for again then; this is logged.
/// - None in time: the engine may still hand the session over (its catch-up waits for its index
///   before its own deadline starts), with an answer the library no longer takes. So the request is
///   watched for [#WATCH_NANOS]: if the session is handed to the library meanwhile ([#acquired],
///   from the library's acquire handler: Artio may hand back the same session object, so the object
///   tells nothing), whether whole or not is unknown, and the client is asked for the rest as for
///   `MISSING_MESSAGES`. A new announcement of the session ends the watch.
///
/// The resend asks from just after the last message the replay delivered up to the session's last
/// received number at the hand-over (the end of what the engine held): what comes after is live,
/// taken or held already, and a resent message other than an order is not told from a new one.
///
/// Thread safety: the order-entry library's poll thread only (the engine's announcements and
/// [#poll] both run there).
public final class LibrarySessionRequests {

    /// How long the library waits for the engine's answer: longer than the engine takes to give it.
    /// The engine's catch-up replay may run for half its reply timeout (5 s, Artio's default 10 s)
    /// from when it starts, after it has waited for its index, and answers `MISSING_MESSAGES` at
    /// the end; an answer that came after the library had given up would be dropped, and the client
    /// never asked for the rest.
    static final long TIMEOUT_MS = 15_000L;

    /// How long a resend request the session refuses is tried for, once per poll (a send that waited
    /// out back-pressure would stop the poller, for as long as the engine's reply timeout), before a
    /// WARN; it is tried on while the session is held and logged on.
    static final long RESEND_NANOS = TimeUnit.SECONDS.toNanos(10);

    /// How long a request that had no answer in time is watched for the session's hand-over.
    static final long WATCH_NANOS = TimeUnit.SECONDS.toNanos(60);

    private static final Logger LOG = LoggerFactory.getLogger(LibrarySessionRequests.class);

    private final ReceivedSequenceNumbers received;
    private final LongConsumer announced;
    /// T-0469: told of each session the engine answers it does not know.
    private LongConsumer unknown = id -> { };
    private final long watchNanos;
    private final long resendNanos;
    private final List<Pending> pending = new ArrayList<>();
    /// How many times each session has been handed to the library.
    private final Long2LongHashMap handOvers = new Long2LongHashMap(0L);
    /// Each session's sequence index and last received number at its last hand-over. The missing
    /// value is one no index and number pack to (Artio's unknown index and number, -1 each, pack to
    /// -1, which the map would refuse to store).
    private final Long2LongHashMap handOverEnds = new Long2LongHashMap(Long.MIN_VALUE);

    /// Creates the requests.
    ///
    /// @param receivedArg the last message taken on each session
    /// @param announcedArg told of each session the engine announces, before it is asked for (the
    ///        acceptor's hold after a library stall, `ArtioMarketAcceptor#sessionAnnounced`)
    public LibrarySessionRequests(final ReceivedSequenceNumbers receivedArg, final LongConsumer announcedArg) {
        this(receivedArg, announcedArg, WATCH_NANOS, RESEND_NANOS);
    }

    LibrarySessionRequests(final ReceivedSequenceNumbers receivedArg, final LongConsumer announcedArg,
            final long watchNanosArg, final long resendNanosArg) {
        this.received = receivedArg;
        this.announced = announcedArg;
        this.watchNanos = watchNanosArg;
        this.resendNanos = resendNanosArg;
    }

    /// T-0469: sets what is told of each session the engine answers it does not know: it will not be
    /// handed back (the acceptor's sends no longer wait for it, `ArtioMarketAcceptor#sessionNotHandedBack`).
    ///
    /// @param unknownArg told of the session's id
    public void onUnknownSession(final LongConsumer unknownArg) {
        this.unknown = unknownArg;
    }

    /// The engine has handed a session to the library (the library's acquire handler): Artio has
    /// set its last received number from the engine's, the end of what the engine held, which the
    /// engine's replay does not move.
    ///
    /// @param session the session
    public void acquired(final Session session) {
        long id = session.id();
        handOvers.put(id, handOvers.get(id) + 1);
        handOverEnds.put(id, ((long) session.sequenceIndex() << Integer.SIZE)
                | (session.lastReceivedMsgSeqNum() & 0xFFFF_FFFFL));
    }

    /// Asks for a session the engine has announced.
    ///
    /// @param library the library
    /// @param sessionId the session's id
    /// @param replay whether the engine logs inbound messages, so can replay them
    /// @param logonSeqNum the Logon's `MsgSeqNum`
    /// @param logonSequenceIndex the Logon's sequence index
    public void request(final FixLibrary library, final long sessionId, final boolean replay, final int logonSeqNum,
            final int logonSequenceIndex) {
        announced.accept(sessionId);
        pending.removeIf(p -> p.sessionId == sessionId && p.watching);
        for (final Pending p : pending) {
            if (p.sessionId == sessionId) {
                p.superseded = true;
            }
        }
        long before = handOvers.get(sessionId);
        if (!replay) {
            pending.add(new Pending(sessionId, FixLibrary.NO_MESSAGE_REPLAY, library.requestSession(sessionId,
                    FixLibrary.NO_MESSAGE_REPLAY, FixLibrary.NO_MESSAGE_REPLAY, TIMEOUT_MS), before));
            return;
        }
        int from = received.resendFrom(sessionId, logonSeqNum, logonSequenceIndex);
        if (from != logonSeqNum) {
            LOG.info("Session {} handed back to the library: replayed from {}, after the last message taken",
                    sessionId, from);
        }
        pending.add(new Pending(sessionId, from,
                library.requestSession(sessionId, from, logonSequenceIndex, TIMEOUT_MS), before));
    }

    /// Acts on the answers that have come; run by the library's poller after each poll.
    ///
    /// @param library the library
    /// @return the answers acted on
    public int poll(final FixLibrary library) {
        if (pending.isEmpty()) {
            return 0;
        }
        int work = 0;
        Iterator<Pending> it = pending.iterator();
        while (it.hasNext()) {
            Pending p = it.next();
            if (p.reply.isExecuting() || !answered(library, p)) {
                continue;
            }
            it.remove();
            work++;
        }
        return work;
    }

    /// The requests not yet answered, or answered with a resend still to ask.
    ///
    /// @return how many
    int pending() {
        return pending.size();
    }

    /// Acts on an answer.
    ///
    /// @return whether it is done with; `false` when the resend request could not be sent yet (it is
    ///         tried again at the next poll)
    private boolean answered(final FixLibrary library, final Pending p) {
        SessionReplyStatus status = p.reply.resultIfPresent();
        if (!p.reply.hasCompleted() || status == null) {
            return unanswered(library, p);
        }
        return switch (status) {
            case OK, SEQUENCE_NUMBER_TOO_HIGH -> true;
            case MISSING_MESSAGES, INVALID_CONFIGURATION_NOT_LOGGING_MESSAGES ->
                    p.replayFrom == FixLibrary.NO_MESSAGE_REPLAY || askForTheRest(library, p, status);
            default -> {
                LOG.warn("Session {} not handed to the library: {}", p.sessionId, status);
                // T-0469: the engine no longer has it (its client disconnected meanwhile).
                if (status == SessionReplyStatus.UNKNOWN_SESSION) {
                    unknown.accept(p.sessionId);
                }
                yield true;
            }
        };
    }

    /// A request with no answer in time: watched for the session's hand-over.
    ///
    /// @return whether it is done with
    private boolean unanswered(final FixLibrary library, final Pending p) {
        if (!p.watching) {
            LOG.warn("Session {} not handed to the library: its request {}{}; asked again when the engine "
                    + "announces it, and watched meanwhile", p.sessionId, p.reply.state(),
                    errorText(p.reply.error()));
            // A request the engine's later announcement superseded leaves the hand-over to the later one.
            if (p.replayFrom == FixLibrary.NO_MESSAGE_REPLAY || p.superseded) {
                return true;
            }
            p.watching = true;
            p.watchUntilNanos = System.nanoTime() + watchNanos;
        }
        if (handOvers.get(p.sessionId) != p.handOversBefore) {
            return askForTheRest(library, p, p.reply.state());
        }
        return System.nanoTime() - p.watchUntilNanos >= 0;
    }

    /// Asks the client to send again what the engine could not replay.
    private boolean askForTheRest(final FixLibrary library, final Pending p, final Object status) {
        Session session = find(library, p.sessionId);
        if (session == null || session.state() == SessionState.DISCONNECTED) {
            LOG.warn("Session {} handed over with messages missing ({}), but the library does not hold it "
                    + "logged on", p.sessionId, status);
            return true;
        }
        // The range is worked out once, when the answer is first acted on, and kept: a later hand-over
        // of the session would change the hand-over's end, and its replay does not cover this gap
        // (live messages taken since have moved the last message taken past it).
        if (!p.rangeKnown) {
            // From just after the last message the replay delivered (or where it began, if it
            // delivered none), not from the last message taken: the engine resumes the session as it
            // answers, so live messages may be taken in the same poll, before this is. Replayed
            // messages are at or after where the replay began; earlier hand-overs' are before it.
            int index = session.sequenceIndex();
            int replayed = received.lastReplayed(p.sessionId, index);
            p.rangeFrom = replayed >= p.replayFrom ? replayed + 1 : p.replayFrom;
            p.rangeTo = handOverEnd(p.sessionId, index, session);
            p.rangeKnown = true;
        }
        return p.rangeFrom > p.rangeTo || sendResend(session, p, status, p.rangeFrom, p.rangeTo);
    }

    /// The end of what the engine held at the session's last hand-over (its last received number
    /// then), or the session's last received number when that hand-over is in another index.
    private int handOverEnd(final long sessionId, final int index, final Session session) {
        long end = handOverEnds.get(sessionId);
        return end != Long.MIN_VALUE && (int) (end >>> Integer.SIZE) == index ? (int) end
                : session.lastReceivedMsgSeqNum();
    }

    /// Sends the resend request, once.
    ///
    /// @return whether it was sent; `false` when refused, to be tried at the next poll: giving up
    ///         would leave the missing orders with no gap the client can see
    private boolean sendResend(final Session session, final Pending p, final Object status, final int from,
            final int to) {
        AbstractResendRequestEncoder resend = p.resend;
        if (resend == null) {
            resend = session.fixDictionary().makeResendRequestEncoder();
            p.resend = resend;
        }
        resend.beginSeqNo(from).endSeqNo(to);
        if (SessionOutboundWriter.sendOnce(session, resend) < 0) {
            long now = System.nanoTime();
            if (!p.refused) {
                p.refused = true;
                p.resendUntilNanos = now + resendNanos;
            } else if (!p.refusalLogged && now - p.resendUntilNanos >= 0) {
                p.refusalLogged = true;
                LOG.warn("Session {} handed over with messages missing ({}): the resend request for {} to {} has "
                        + "been refused for {} ms; still trying", p.sessionId, status, from, to,
                        TimeUnit.NANOSECONDS.toMillis(resendNanos));
            }
            return false;
        }
        LOG.warn("Session {} handed over with messages missing ({}): the replay from {} stopped before {}; "
                + "asked the client to resend {} to {}", p.sessionId, status, p.replayFrom, from, from, to);
        return true;
    }

    private static @Nullable Session find(final FixLibrary library, final long sessionId) {
        for (final Session session : library.sessions()) {
            if (session.id() == sessionId) {
                return session;
            }
        }
        return null;
    }

    private static String errorText(final @Nullable Throwable error) {
        return error == null ? "" : ": " + error.getMessage();
    }

    /// A request, where its replay starts ([FixLibrary#NO_MESSAGE_REPLAY] for none), how many times
    /// the session had been handed over when it asked, the resend request it may need and until when
    /// it is tried, and, once it has had no answer in time, until when it is watched.
    private static final class Pending {
        private final long sessionId;
        private final int replayFrom;
        private final Reply<SessionReplyStatus> reply;
        private final long handOversBefore;
        private @Nullable AbstractResendRequestEncoder resend;
        private boolean refused;
        private boolean refusalLogged;
        private long resendUntilNanos;
        private boolean watching;
        private long watchUntilNanos;
        private boolean superseded;
        private boolean rangeKnown;
        private int rangeFrom;
        private int rangeTo;

        Pending(final long sessionIdArg, final int replayFromArg, final Reply<SessionReplyStatus> replyArg,
                final long handOversBeforeArg) {
            this.sessionId = sessionIdArg;
            this.replayFrom = replayFromArg;
            this.reply = replyArg;
            this.handOversBefore = handOversBeforeArg;
        }
    }
}
