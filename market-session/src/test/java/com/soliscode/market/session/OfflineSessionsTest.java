/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.TestDialects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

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
    private final OeSessionDialects dialects = dialects(OeSessionSetup.byVersion("FIX.4.4"));
    private final OfflineSessions offline = new OfflineSessions(library, engine, VENUE, dialects);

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
        when(loggedOn.id()).thenReturn(100L);
        Session away = session("AWAY", SessionState.DISCONNECTED);
        Reply<SessionReplyStatus> ok = completed(SessionReplyStatus.OK);
        when(library.requestSession(eq(1L), anyInt(), anyInt(), anyLong())).thenReturn(ok);
        offline.hold(1L);
        offline.onAcquired(away);
        SessionInfo unheld = info(7L, "UNHELD");
        SessionInfo other = info(1L, "AWAY");
        when(engine.allSessions()).thenReturn(List.of(unheld, other));
        SequenceResets resets = new SequenceResets();
        DailySequenceReset reset = new DailySequenceReset(engine, VENUE, () -> List.of(loggedOn), offline, resets,
                dialects.setup());
        LocalDate monday = LocalDate.of(2026, 1, 5);

        reset.onDayEnd(monday);
        reset.onDayEnd(monday); // another shard's marker

        verify(loggedOn).tryResetSequenceNumbers();
        verify(away).tryResetSequenceNumbers();
        verify(engine).resetSequenceNumber(7L);
        verify(engine, never()).resetSequenceNumber(1L);
        verify(engine).pruneArchive(null);
        assertThat(resets.isReset(monday)).isTrue();
        assertThat(resets.awaitingFirstLogon("AWAY", "FIX.4.4")).isTrue();
        assertThat(resets.awaitingFirstLogon("UNHELD", "FIX.4.4")).isTrue();
        assertThat(resets.awaitingFirstLogon("ONLINE", "FIX.4.4")).as("reset in its session").isFalse();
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
        when(loggedOn.id()).thenReturn(100L);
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

        new DailySequenceReset(engine, VENUE, () -> List.of(loggedOn), offline, resets, dialects.setup())
                .onDayEnd(monday);

        verify(loggedOn).tryResetSequenceNumbers();
        verify(held, never()).tryResetSequenceNumbers();
        verify(engine, never()).resetSequenceNumber(anyLong());
        assertThat(resets.awaitingFirstLogon("CLIENT1", "FIX.4.4")).isFalse();
        assertThat(resets.awaitingFirstLogon("MD1", "FIX.4.4")).isFalse();
    }

    @Test
    @DisplayName("T-0182: a lookup gives the participant's current version, and none with Artio's own key")
    void aLookupGivesTheCurrentVersion() {
        Reply<Long> unknown = errored();
        when(engine.lookupSessionId(any(), any(), any(), any(), any(), any())).thenReturn(unknown);

        offline.sessionFor("ANYONE");
        offline.sessionFor("SP2");
        new OfflineSessions(library, engine, VENUE, dialects(OeSessionSetup.oneVersion("FIX.4.4")))
                .sessionFor("SP2");

        verify(engine).lookupSessionId(VENUE, "ANYONE", null, null, "FIX.4.4", null);
        verify(engine).lookupSessionId(VENUE, "SP2", null, null, "FIXT.1.1", null);
        verify(engine).lookupSessionId(VENUE, "SP2", null, null, null, null);
    }

    @Test
    @DisplayName("T-0182: only the current session is held, at start-up and after a logoff")
    void onlyTheCurrentSessionIsHeld() {
        SessionInfo old = info(1L, "SP2");
        SessionInfo current = info(2L, "SP2");
        when(current.sessionKey().localLocationId()).thenReturn("FIXT.1.1");
        SessionInfo other = info(3L, "ANYONE");
        when(other.sessionKey().localLocationId()).thenReturn("FIXT.1.1");
        SessionInfo noVersion = info(4L, "ANYONE");
        when(noVersion.sessionKey().localLocationId()).thenReturn("");
        when(engine.allSessions()).thenReturn(List.of(old, current, other, noVersion));

        offline.holdKnown();

        verify(library).requestSession(eq(2L), anyInt(), anyInt(), anyLong());
        verify(library, times(1)).requestSession(anyLong(), anyInt(), anyInt(), anyLong());

        Session oldSession = session("SP2", SessionState.DISCONNECTED);
        offline.holdDisconnected(oldSession);
        verify(library, never()).requestSession(eq(1L), anyInt(), anyInt(), anyLong());
        when(oldSession.compositeKey().localLocationId()).thenReturn("FIXT.1.1");
        offline.holdDisconnected(oldSession);
        verify(library).requestSession(eq(1L), anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("T-0182: the daily reset resets a participant's session in each version: logged on, held or neither")
    void theDailyResetResetsEveryVersionsSession() {
        Session loggedOn = session("SP2", SessionState.ACTIVE);
        when(loggedOn.id()).thenReturn(10L);
        when(loggedOn.compositeKey().localLocationId()).thenReturn("FIXT.1.1");
        Session held = session("ANYONE", SessionState.DISCONNECTED);
        Reply<SessionReplyStatus> ok = completed(SessionReplyStatus.OK);
        when(library.requestSession(eq(1L), anyInt(), anyInt(), anyLong())).thenReturn(ok);
        offline.hold(1L);
        offline.onAcquired(held);
        SessionInfo loggedOnInfo = info(10L, "SP2");
        SessionInfo loggedOnOld = info(11L, "SP2");
        SessionInfo heldInfo = info(1L, "ANYONE");
        SessionInfo heldOther = info(12L, "ANYONE");
        when(heldOther.sessionKey().localLocationId()).thenReturn("FIXT.1.1");
        when(engine.allSessions()).thenReturn(List.of(loggedOnInfo, loggedOnOld, heldInfo, heldOther));
        SequenceResets resets = new SequenceResets();

        new DailySequenceReset(engine, VENUE, () -> List.of(loggedOn), offline, resets, dialects.setup())
                .onDayEnd(LocalDate.of(2026, 1, 5));

        verify(loggedOn).tryResetSequenceNumbers();
        verify(held).tryResetSequenceNumbers();
        verify(engine).resetSequenceNumber(11L);
        verify(engine).resetSequenceNumber(12L);
        verify(engine, times(2)).resetSequenceNumber(anyLong());
        assertThat(resets.awaitingFirstLogon("SP2", "FIXT.1.1")).as("reset in its session").isFalse();
        assertThat(resets.awaitingFirstLogon("SP2", "FIX.4.4")).isTrue();
        assertThat(resets.awaitingFirstLogon("ANYONE", "FIX.4.4")).isTrue();
        assertThat(resets.awaitingFirstLogon("ANYONE", "FIXT.1.1")).isTrue();
    }

    /// `SP2` is mapped to a FIXT.1.1 dialect, and everyone else has FIX 4.4.
    private static OeSessionDialects dialects(final OeSessionSetup setup) {
        List<OeFixFormatPlugin> plugins = List.of(TestDialects.standard(), TestDialects.fixt());
        SessionDialectResolver resolver = new SessionDialectResolver(Map.of("SP2", TestDialects.FIXT),
                id -> plugins.stream().map(OeFixFormatPlugin::manifest).filter(m -> m.formatId().equals(id))
                        .findFirst().map(DialectIdentity::of), TestDialects.STANDARD);
        return new OeSessionDialects(plugins, TestDialects.STANDARD, resolver, true, setup,
                new Fix44OeStandardPlugin());
    }

    private static Session session(final String remoteCompId, final SessionState state) {
        Session session = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.remoteCompId()).thenReturn(remoteCompId);
        when(key.localCompId()).thenReturn(VENUE);
        when(key.localLocationId()).thenReturn("FIX.4.4");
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
        when(key.localLocationId()).thenReturn("FIX.4.4");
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
