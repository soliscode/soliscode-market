/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.engine.SessionInfo;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0237 — the sessions of logged-off participants, held offline ([OfflineSessions]), and the
/// daily sequence reset over them and the logged-on ones ([DailySequenceReset]).
@Tag("unit")
class OfflineSessionsTest {

    private static final String VENUE = "MARKET";

    private final FixLibrary library = mock(FixLibrary.class);
    private final FixEngine engine = mock(FixEngine.class);
    private final OfflineSessions offline = new OfflineSessions(library, engine, VENUE);

    @Test
    @DisplayName("an offline session is held until its participant logs on")
    void anOfflineSessionIsHeldUntilItsParticipantLogsOn() {
        Session session = session("CLIENT1", SessionState.DISCONNECTED);
        Reply<SessionReplyStatus> ok = completed(SessionReplyStatus.OK);
        when(library.requestSession(eq(1L), anyInt(), anyInt(), anyLong())).thenReturn(ok);

        offline.hold(1L);
        assertThat(offline.onAcquired(session)).as("held, not a logon").isTrue();
        assertThat(offline.participants()).containsExactly("CLIENT1");
        assertThat(offline.sessionFor("CLIENT1")).isSameAs(session);

        Session loggedOn = session("CLIENT1", SessionState.ACTIVE);
        assertThat(offline.onAcquired(loggedOn)).as("a logon").isFalse();
        assertThat(offline.participants()).as("held until the logon is registered").containsExactly("CLIENT1");
        offline.onLoggedOn(loggedOn);
        assertThat(offline.participants()).isEmpty();
    }

    /// T-0269: a spare takes its sessions over offline. They are not this holder's: the acceptor
    /// registers them, and their participants' logons find them registered.
    @Test
    @DisplayName("an offline session not asked for is not held")
    void anOfflineSessionNotAskedForIsNotHeld() {
        Session takenOver = session("CLIENT3", SessionState.DISCONNECTED);

        assertThat(offline.onAcquired(takenOver)).isFalse();
        assertThat(offline.participants()).isEmpty();
    }

    @Test
    @DisplayName("a session not held yet is asked for and waited for")
    void aSessionNotHeldYetIsAskedForAndWaitedFor() {
        Session session = session("CLIENT2", SessionState.DISCONNECTED);
        Reply<Long> id = completed(42L);
        // The library's thread acquires the session, then answers the request.
        Reply<SessionReplyStatus> ok = answering(() -> offline.onAcquired(session));
        when(engine.lookupSessionId(eq(VENUE), eq("CLIENT2"), any(), any(), any(), any())).thenReturn(id);
        when(library.requestSession(eq(42L), anyInt(), anyInt(), anyLong())).thenReturn(ok);

        assertThat(offline.sessionFor("CLIENT2")).isSameAs(session);
    }

    /// A session asked for when its participant disconnected is not asked for again: a report
    /// meanwhile waits for that request.
    @Test
    @DisplayName("a session asked for already is not asked for again")
    void aSessionAskedForAlreadyIsNotAskedForAgain() {
        Session session = session("CLIENT2", SessionState.DISCONNECTED);
        Reply<Long> id = completed(42L);
        Reply<SessionReplyStatus> ok = answering(() -> offline.onAcquired(session));
        when(engine.lookupSessionId(eq(VENUE), eq("CLIENT2"), any(), any(), any(), any())).thenReturn(id);
        when(library.requestSession(eq(42L), anyInt(), anyInt(), anyLong())).thenReturn(ok);

        offline.hold(42L); // at the disconnect

        assertThat(offline.sessionFor("CLIENT2")).isSameAs(session);
        verify(library, times(1)).requestSession(eq(42L), anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("a participant the engine does not know has no session")
    void aParticipantTheEngineDoesNotKnowHasNoSession() {
        Reply<Long> unknown = errored();
        when(engine.lookupSessionId(eq(VENUE), eq("NOBODY"), any(), any(), any(), any())).thenReturn(unknown);

        assertThat(offline.sessionFor("NOBODY")).isNull();
        verify(library, never()).requestSession(anyLong(), anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("the daily reset resets every session once and prunes the archive")
    void theDailyResetResetsEverySessionOnceAndPrunesTheArchive() {
        Session loggedOn = session("ONLINE", SessionState.ACTIVE);
        Session away = session("AWAY", SessionState.DISCONNECTED);
        Reply<SessionReplyStatus> ok = completed(SessionReplyStatus.OK);
        when(library.requestSession(eq(1L), anyInt(), anyInt(), anyLong())).thenReturn(ok);
        offline.hold(1L);
        offline.onAcquired(away);
        SessionInfo unheld = info(7L, "UNHELD");
        SessionInfo other = info(8L, "AWAY");
        when(engine.allSessions()).thenReturn(List.of(unheld, other));
        SequenceResets resets = new SequenceResets();
        DailySequenceReset reset = new DailySequenceReset(engine, VENUE, () -> List.of(loggedOn), offline, resets);
        LocalDate monday = LocalDate.of(2026, 1, 5);

        reset.onDayEnd(monday);
        reset.onDayEnd(monday); // another shard's marker

        verify(loggedOn).tryResetSequenceNumbers();
        verify(away).tryResetSequenceNumbers();
        verify(engine).resetSequenceNumber(7L);
        verify(engine, never()).resetSequenceNumber(8L);
        verify(engine).pruneArchive(null);
        assertThat(resets.isReset(monday)).isTrue();
        assertThat(resets.awaitingFirstLogon("AWAY")).isTrue();
        assertThat(resets.awaitingFirstLogon("UNHELD")).isTrue();
        assertThat(resets.awaitingFirstLogon("ONLINE")).as("reset in its session").isFalse();
    }

    @Test
    @DisplayName("at start-up every order-entry session the engine knows is asked for, and only those")
    void atStartUpEveryOrderEntrySessionTheEngineKnowsIsAskedFor() {
        SessionInfo first = info(1L, "CLIENT1");
        SessionInfo refused = info(3L, "CLIENT3");
        SessionInfo foreign = info(5L, "MD1");
        when(foreign.sessionKey().localCompId()).thenReturn("MARKETDATA");
        when(engine.allSessions()).thenReturn(List.of(first, refused, foreign));
        Reply<SessionReplyStatus> ok = completed(SessionReplyStatus.OK);
        when(library.requestSession(eq(1L), anyInt(), anyInt(), anyLong())).thenReturn(ok);
        when(library.requestSession(eq(3L), anyInt(), anyInt(), anyLong())).thenReturn(null);

        offline.holdKnown();

        verify(library).requestSession(eq(1L), anyInt(), anyInt(), anyLong());
        verify(library).requestSession(eq(3L), anyInt(), anyInt(), anyLong());
        verify(library, never()).requestSession(eq(5L), anyInt(), anyInt(), anyLong());
        assertThat(offline.onAcquired(session("CLIENT1", SessionState.DISCONNECTED))).isTrue();
        assertThat(offline.participants()).containsExactly("CLIENT1");
    }

    @Test
    @DisplayName("no session is held for an id the engine gives none for, or a request it refuses or cannot make")
    void noSessionIsHeldWhenTheEngineGivesNone() {
        Reply<Long> noId = completed(null);
        when(engine.lookupSessionId(eq(VENUE), eq("NOID"), any(), any(), any(), any())).thenReturn(noId);
        assertThat(offline.sessionFor("NOID")).isNull();

        Reply<Long> id = completed(42L);
        when(engine.lookupSessionId(eq(VENUE), eq("CLIENT2"), any(), any(), any(), any())).thenReturn(id);
        Reply<SessionReplyStatus> refused = completed(SessionReplyStatus.OTHER_SESSION_OWNER);
        when(library.requestSession(eq(42L), anyInt(), anyInt(), anyLong())).thenReturn(refused);
        assertThat(offline.sessionFor("CLIENT2")).as("refused").isNull();
        assertThat(offline.onAcquired(session("CLIENT2", SessionState.DISCONNECTED)))
                .as("a refused request holds nothing").isFalse();

        when(library.requestSession(eq(42L), anyInt(), anyInt(), anyLong())).thenReturn(null);
        assertThat(offline.sessionFor("CLIENT2")).as("no request made").isNull();
    }

    @Test
    @DisplayName("the daily reset counts a session reset in its session, and leaves the others' and a live hold")
    void theDailyResetLeavesForeignSessionsAndLiveHolds() {
        Session loggedOn = session("ONLINE", SessionState.ACTIVE);
        when(loggedOn.tryResetSequenceNumbers()).thenReturn(10L);
        Session held = session("CLIENT1", SessionState.DISCONNECTED);
        Reply<SessionReplyStatus> ok = completed(SessionReplyStatus.OK);
        when(library.requestSession(eq(1L), anyInt(), anyInt(), anyLong())).thenReturn(ok);
        offline.hold(1L);
        offline.onAcquired(held);
        when(held.state()).thenReturn(SessionState.ACTIVE); // logging on as the day ends
        SessionInfo foreign = info(9L, "MD1");
        when(foreign.sessionKey().localCompId()).thenReturn("MARKETDATA");
        when(engine.allSessions()).thenReturn(List.of(foreign));
        SequenceResets resets = new SequenceResets();
        LocalDate monday = LocalDate.of(2026, 1, 5);

        new DailySequenceReset(engine, VENUE, () -> List.of(loggedOn), offline, resets).onDayEnd(monday);

        verify(loggedOn).tryResetSequenceNumbers();
        verify(held, never()).tryResetSequenceNumbers();
        verify(engine, never()).resetSequenceNumber(anyLong());
        assertThat(resets.awaitingFirstLogon("CLIENT1")).isFalse();
        assertThat(resets.awaitingFirstLogon("MD1")).isFalse();
    }

    private static Session session(final String remoteCompId, final SessionState state) {
        Session session = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.remoteCompId()).thenReturn(remoteCompId);
        when(key.localCompId()).thenReturn(VENUE);
        when(session.compositeKey()).thenReturn(key);
        when(session.state()).thenReturn(state);
        when(session.id()).thenReturn(remoteCompId.equals("CLIENT2") ? 42L : 1L);
        return session;
    }

    private static SessionInfo info(final long id, final String remoteCompId) {
        SessionInfo info = mock(SessionInfo.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.remoteCompId()).thenReturn(remoteCompId);
        when(key.localCompId()).thenReturn(VENUE);
        when(info.sessionKey()).thenReturn(key);
        when(info.sessionId()).thenReturn(id);
        return info;
    }

    @SuppressWarnings("unchecked")
    private static <T> Reply<T> completed(final T value) {
        Reply<T> reply = mock(Reply.class);
        when(reply.isExecuting()).thenReturn(false);
        when(reply.hasCompleted()).thenReturn(true);
        when(reply.resultIfPresent()).thenReturn(value);
        return reply;
    }

    /// A request in flight, which the library's thread answers when it is polled again, running
    /// `acquisition` first.
    @SuppressWarnings("unchecked")
    private static Reply<SessionReplyStatus> answering(final Runnable acquisition) {
        Reply<SessionReplyStatus> reply = mock(Reply.class);
        AtomicInteger polls = new AtomicInteger();
        when(reply.isExecuting()).thenAnswer(call -> {
            int poll = polls.incrementAndGet();
            if (poll == 1) {
                return true;
            }
            if (poll == 2) {
                acquisition.run();
            }
            return false;
        });
        when(reply.hasCompleted()).thenReturn(true);
        when(reply.resultIfPresent()).thenReturn(SessionReplyStatus.OK);
        return reply;
    }

    @SuppressWarnings("unchecked")
    private static <T> Reply<T> errored() {
        Reply<T> reply = mock(Reply.class);
        when(reply.isExecuting()).thenReturn(false);
        when(reply.hasCompleted()).thenReturn(false);
        return reply;
    }
}
