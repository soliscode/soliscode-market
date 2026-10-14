package com.soliscode.market.app.config;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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

    /// T-0259: the venue's limit on sessions counts the active ones other than the client's own.
    @Test
    void theActiveSessionsOtherThanAClients_areCounted() {
        sessions.onAcquired(session("MARKET", "A", true));
        sessions.onAcquired(session("MARKET", "B", true));
        sessions.onAcquired(session("MARKET", "C", false));

        assertThat(sessions.activeSessionsOtherThan("A")).isEqualTo(1);
        assertThat(sessions.activeSessionsOtherThan("NEW")).isEqualTo(2);
    }

    @Test
    void aReconnect_replacesTheEarlierSession() {
        sessions.onAcquired(session("MARKET", "MDCLIENT", false));
        sessions.onAcquired(session("MARKET", "MDCLIENT", true));

        assertThat(sessions.isAcquired("MARKET", "MDCLIENT")).isTrue();
    }

    /// T-0228: the request is accepted on the caller's thread and carried out by the drain.
    @Test
    void disconnectSession_requestsTheDisconnect_andTheDrainCarriesItOut() {
        Session session = session("MARKET", "MDCLIENT", true);
        when(session.isConnected()).thenReturn(true);
        sessions.onAcquired(session);

        assertThat(sessions.disconnectSession("MARKET", "MDCLIENT", "test")).isTrue();
        verify(session, never()).logoutAndDisconnect();

        assertThat(sessions.drainDisconnects()).isEqualTo(1);
        verify(session).logoutAndDisconnect();
        assertThat(sessions.drainDisconnects()).as("nothing left to do").isZero();
    }

    @Test
    void disconnectSession_isRefused_whenThereIsNoSessionBetweenTheCompIds() {
        sessions.onAcquired(session("MARKET", "MDCLIENT", true));

        assertThat(sessions.disconnectSession("MARKET", "OTHER", "test")).isFalse();
        assertThat(sessions.drainDisconnects()).isZero();
    }

    @Test
    void disconnectSession_isRefused_whenTheSessionIsNoLongerActive() {
        Session session = session("MARKET", "MDCLIENT", false);
        sessions.onAcquired(session);

        assertThat(sessions.disconnectSession("MARKET", "MDCLIENT", "test")).isFalse();
        assertThat(sessions.drainDisconnects()).isZero();
        verify(session, never()).logoutAndDisconnect();
    }

    /// The client may drop by itself between the request and the drain.
    @Test
    void theDrain_leavesASessionAlone_ifItDisconnectedInTheMeantime() {
        Session session = session("MARKET", "MDCLIENT", true);
        when(session.isConnected()).thenReturn(true);
        sessions.onAcquired(session);
        sessions.disconnectSession("MARKET", "MDCLIENT", "test");
        when(session.isConnected()).thenReturn(false);

        assertThat(sessions.drainDisconnects()).isZero();
        verify(session, never()).logoutAndDisconnect();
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
