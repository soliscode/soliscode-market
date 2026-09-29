package com.soliscode.market.app.config;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0208 — the MD library's acquired-session registry.
@Tag("unit")
class MdArtioSessionsTest {

    private final MdArtioSessions sessions = new MdArtioSessions();

    @Test
    void aSessionIsAcquired_whileItIsActive_andOnlyForItsCompIds() {
        Session session = session("MARKET", "MDCLIENT", true);
        assertThat(sessions.isAcquired("MARKET", "MDCLIENT")).isFalse();

        sessions.onAcquired(session);

        assertThat(sessions.isAcquired("MARKET", "MDCLIENT")).isTrue();
        assertThat(sessions.isAcquired("MARKET", "OTHER")).isFalse();
        when(session.isActive()).thenReturn(false);
        assertThat(sessions.isAcquired("MARKET", "MDCLIENT")).as("disconnected").isFalse();
    }

    @Test
    void aReconnect_replacesTheEarlierSession() {
        sessions.onAcquired(session("MARKET", "MDCLIENT", false));
        sessions.onAcquired(session("MARKET", "MDCLIENT", true));

        assertThat(sessions.isAcquired("MARKET", "MDCLIENT")).isTrue();
    }

    private static Session session(final String local, final String remote, final boolean active) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn(local);
        when(key.remoteCompId()).thenReturn(remote);
        Session session = mock(Session.class);
        when(session.compositeKey()).thenReturn(key);
        when(session.isActive()).thenReturn(active);
        return session;
    }
}
