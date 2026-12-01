/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.fixoe.OeSessionSetup;

import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.engine.SessionInfo;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0182: which sessions a daily reset resets, and whose first Logon it awaits.
@Tag("unit")
class DailySequenceResetTest {

    private static final String VENUE = "VENUE";
    private static final String V44 = "FIX.4.4";
    private static final String VT = "FIXT.1.1";
    private static final LocalDate DAY = LocalDate.of(2026, 1, 5);

    private final OeSessionSetup setup = OeSessionSetup.byVersion(V44);
    private final FixEngine engine = mock(FixEngine.class);
    private final OfflineSessions offline = mock(OfflineSessions.class);
    private final SequenceResets resets = new SequenceResets();

    @Test
    @DisplayName("each session is reset once, and all but the logged-on ones are awaited, in their own version")
    void eachSessionIsResetOnceAndAllButTheLoggedOnAreAwaited() {
        Session loggedOn = session(1L, "ON", V44, SessionState.ACTIVE, 10L);
        Session pressed = session(2L, "PRESSED", V44, SessionState.ACTIVE, -1L); // back-pressured: still logged on
        Session away = session(3L, "AWAY", VT, SessionState.DISCONNECTED, 10L);
        Session held = session(4L, "HELD", V44, SessionState.DISCONNECTED, 10L);
        Session back = session(5L, "BACK", V44, SessionState.ACTIVE, 10L); // held, and just logged on again
        Session both = session(3L, "AWAY", VT, SessionState.DISCONNECTED, 10L); // the away one, held too
        when(offline.sessions()).thenReturn(List.of(held, back, both));
        List<SessionInfo> known = List.of(info(1L, VENUE, "ON", V44), info(3L, VENUE, "AWAY", VT),
                info(4L, VENUE, "HELD", V44), info(6L, VENUE, "ON", VT), info(7L, "ANOTHER", "OTHER", V44));
        when(engine.allSessions()).thenReturn(known);
        DailySequenceReset reset = new DailySequenceReset(engine, VENUE, () -> List.of(loggedOn, pressed, away),
                offline, resets, setup);

        reset.onDayEnd(DAY);
        reset.onDayEnd(DAY); // the same marker again

        for (final Session once : List.of(loggedOn, pressed, away, held)) {
            verify(once, times(1)).tryResetSequenceNumbers();
        }
        verify(back, never()).tryResetSequenceNumbers();
        verify(both, never()).tryResetSequenceNumbers();
        verify(engine, times(1)).resetSequenceNumber(anyLong());
        verify(engine).resetSequenceNumber(6L); // only the engine knows ON's SP2 session
        verify(engine, times(1)).pruneArchive(null);

        assertThat(resets.awaitingFirstLogon("AWAY", VT)).as("registered as away").isTrue();
        assertThat(resets.awaitingFirstLogon("AWAY", V44)).isFalse();
        assertThat(resets.awaitingFirstLogon("HELD", V44)).isTrue();
        assertThat(resets.awaitingFirstLogon("ON", VT)).as("its other version's").isTrue();
        assertThat(resets.awaitingFirstLogon("ON", V44)).as("logged on").isFalse();
        assertThat(resets.awaitingFirstLogon("PRESSED", V44)).as("logged on").isFalse();
        assertThat(resets.awaitingFirstLogon("OTHER", V44)).as("another venue's").isFalse();
    }

    @Test
    @DisplayName("a session's state is read and its numbers are reset together, under its send lock")
    void theStateAndTheResetAreOneStep() throws InterruptedException {
        for (final boolean isHeld : new boolean[] {false, true}) {
            List<String> steps = new CopyOnWriteArrayList<>();
            List<Thread> others = new ArrayList<>();
            Session session = session(1L, "AWAY", V44, SessionState.DISCONNECTED, 10L);
            when(session.state()).thenAnswer(call -> {
                // The library's poll, which changes a session's state, takes the same lock.
                Thread other = new Thread(() -> SessionOutboundWriter.locked(session, () -> {
                    steps.add("poll");
                    return 0;
                }));
                others.add(other);
                other.start();
                other.join(200L);
                return SessionState.DISCONNECTED;
            });
            when(session.tryResetSequenceNumbers()).thenAnswer(call -> {
                steps.add("reset");
                return 10L;
            });
            when(offline.sessions()).thenReturn(isHeld ? List.of(session) : List.of());
            SequenceResets awaited = new SequenceResets();

            new DailySequenceReset(engine, VENUE, () -> isHeld ? List.of() : List.of(session), offline, awaited,
                    setup).onDayEnd(DAY);
            for (final Thread other : others) {
                other.join();
            }

            assertThat(others).as("held=%s", isHeld).isNotEmpty();
            assertThat(steps.getFirst()).as("held=%s", isHeld).isEqualTo("reset");
            assertThat(awaited.awaitingFirstLogon("AWAY", V44)).as("held=%s", isHeld).isTrue();
        }
    }

    private Session session(final long id, final String client, final String version, final SessionState state,
            final long position) {
        CompositeKey key = key(VENUE, client, version);
        Session session = mock(Session.class);
        when(session.id()).thenReturn(id);
        when(session.compositeKey()).thenReturn(key);
        when(session.state()).thenReturn(state);
        when(session.tryResetSequenceNumbers()).thenReturn(position);
        return session;
    }

    private SessionInfo info(final long id, final String venue, final String client, final String version) {
        CompositeKey key = key(venue, client, version);
        SessionInfo info = mock(SessionInfo.class);
        when(info.sessionId()).thenReturn(id);
        when(info.sessionKey()).thenReturn(key);
        return info;
    }

    private CompositeKey key(final String venue, final String client, final String version) {
        return Objects.requireNonNull(setup.newKeyStrategy()
                .onInitiateLogon(venue, null, version, client, null, null));
    }
}
