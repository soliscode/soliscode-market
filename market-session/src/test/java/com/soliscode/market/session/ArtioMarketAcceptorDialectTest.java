/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.TestDialects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.library.SessionAcquiredInfo;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0181 (Feature 040 Rules NEG-3, NEG-6, design §6.1): how [ArtioMarketAcceptor] binds its
/// order-entry sessions to their dialects, and keys them by their `BeginString`.
@Tag("unit")
class ArtioMarketAcceptorDialectTest {

    private static final String SENDER = "MARKET";
    private static final String MAPPED = "MAPPED";
    private static final List<OeFixFormatPlugin> PLUGINS = List.of(TestDialects.standard(), TestDialects.other44(),
            TestDialects.fixt());

    private final SessionRegistry registry = new SessionRegistry();
    private final ArtioFixTranslator translator = mock(ArtioFixTranslator.class);
    private final OeSessionDialects dialects = dialects();
    private final OeOutboundSender oe = new OeOutboundSender(dialects);
    private ArtioMarketAcceptor acceptor;

    private static OeSessionDialects dialects() {
        Map<String, DialectIdentity> identities = new HashMap<>();
        PLUGINS.forEach(p -> identities.put(p.manifest().formatId(), DialectIdentity.of(p.manifest())));
        SessionDialectResolver resolver = new SessionDialectResolver(
                Map.of(MAPPED, TestDialects.OTHER_44, "FIXTCLIENT", TestDialects.FIXT),
                id -> Optional.ofNullable(identities.get(id)), TestDialects.STANDARD);
        return new OeSessionDialects(PLUGINS, TestDialects.STANDARD, resolver, true,
                OeSessionSetup.byVersion("FIX.4.4"), new Fix44OeStandardPlugin());
    }

    @BeforeEach
    void setUp() {
        for (final String client : List.of(MAPPED, "ANYONE", "FIXTCLIENT")) {
            registry.register(new SessionRegistry.SessionInfo(SENDER, client, 7,
                    SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), false));
        }
        when(translator.rfqIds()).thenReturn(new RfqIds(16));
        when(translator.rfqLists()).thenReturn(mock(ArtioRfqListTranslator.class));
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent> matching = mock(Transport.class);
        @SuppressWarnings("unchecked")
        Transport<RfqCommand, RfqEvent> rfq = mock(Transport.class);
        acceptor = new ArtioMarketAcceptor(registry, new InMemoryInstrumentService(), new OrderContextStore(),
                mock(SessionDispatcher.class), rfq, mock(DropCopyDispatcher.class),
                mock(CancelOnDisconnectHandler.class), translator, mock(ArtioExecutionReportBuilder.class),
                new PendingCancelAllRegistry(), null, new FeatureSetHolder(MarketFeatureSet.empty()), Map.of(),
                matching, null, true, new ConcurrentHashMap<>(), MassCancelTotalAffectedSemantics.DISPATCHED, 5, null,
                null, oe);
    }

    @Test
    @DisplayName("an order-entry session is bound to its Logon's dialect, before it is held offline")
    void anOrderEntrySessionIsBoundBeforeItIsHeldOffline() {
        dialects.onLogon(MAPPED, "FIX.4.4", null, 60L);
        Session session = session(MAPPED, 1L, 60L, "FIX.4.4", SessionState.DISCONNECTED);
        OfflineSessions offline = mock(OfflineSessions.class);
        String[] seen = new String[1];
        when(offline.onAcquired(session)).thenAnswer(inv -> {
            seen[0] = dialects.forSession(1L).formatId();
            return true;
        });
        acceptor.setOfflineSessions(offline, new SequenceResets());

        acceptor.orderEntryLibraryAcquiring(session);
        acceptor.onSessionAcquired(session, mock(SessionAcquiredInfo.class));

        assertThat(seen[0]).as("bound when the session was held").isEqualTo(TestDialects.OTHER_44);
    }

    @Test
    @DisplayName("a session not handed over by the order-entry library is not bound")
    void aSessionNotHandedOverByTheOrderEntryLibraryIsNotBound() {
        dialects.onLogon(MAPPED, "FIX.4.4", null, 61L);
        Session session = session(MAPPED, 2L, 61L, "FIX.4.4", SessionState.ACTIVE);

        acceptor.onSessionAcquired(session, mock(SessionAcquiredInfo.class));

        assertThat(dialects.forSession(2L)).isSameAs(dialects.defaultDialect());
    }

    @Test
    @DisplayName("a session whose resolved dialect has another BeginString is logged out with the reason")
    void aSessionWhoseResolvedDialectHasAnotherBeginStringIsLoggedOut() {
        Session session = session("FIXTCLIENT", 3L, 62L, "FIX.4.4", SessionState.ACTIVE);

        acceptor.orderEntryLibraryAcquiring(session);
        acceptor.onSessionAcquired(session, mock(SessionAcquiredInfo.class));

        verify(session).logoutAndDisconnect(any(byte[].class));
        assertThat(acceptor.isSessionRegistered(SENDER, "FIXTCLIENT")).isFalse();
    }

    @Test
    @DisplayName("T-0182: a refused session that is offline is neither held, registered nor logged out")
    void aRefusedOfflineSessionIsNeitherHeldNorRegistered() {
        Session session = session("FIXTCLIENT", 13L, 70L, "FIX.4.4", SessionState.DISCONNECTED);
        OfflineSessions offline = mock(OfflineSessions.class);
        acceptor.setOfflineSessions(offline, new SequenceResets());

        acceptor.orderEntryLibraryAcquiring(session);
        acceptor.onSessionAcquired(session, mock(SessionAcquiredInfo.class));

        verify(offline, never()).onAcquired(any());
        verify(session, never()).logoutAndDisconnect(any(byte[].class));
        assertThat(acceptor.isSessionRegistered(SENDER, "FIXTCLIENT")).isFalse();
    }

    @Test
    @DisplayName("T-0182: a Logon of another version reaching a session already held logs it out and refuses it")
    void aLogonOfAnotherVersionAtSessionStartLogsItOut() {
        Session session = session("FIXTCLIENT", 14L, 71L, "FIXT.1.1", SessionState.ACTIVE);
        acceptor.orderEntryLibraryAcquiring(session);
        acceptor.onSessionAcquired(session, mock(SessionAcquiredInfo.class));
        dialects.onLogon("ANYONE", "FIX.4.4", null, 71L);

        acceptor.onSessionStart(session);

        verify(session).logoutAndDisconnect(any(byte[].class));
        assertThat(dialects.forSession(14L)).isNull();
        deliver(session, "35=D|11=C-9|", 'D', 1);
        verify(translator, never()).dialect(any());
    }

    @Test
    @DisplayName("an order before the hand-over is decoded with the Logon's dialect")
    void anOrderBeforeTheHandOverIsDecodedWithTheLogonsDialect() {
        dialects.onLogon(MAPPED, "FIX.4.4", null, 63L);
        Session session = session(MAPPED, 4L, 63L, "FIX.4.4", SessionState.ACTIVE);
        acceptor.receivedSequenceNumbers().library(1);
        OeFixFormatPlugin[] used = new OeFixFormatPlugin[1];
        doAnswer(inv -> {
            used[0] = inv.getArgument(0);
            return null;
        }).when(translator).dialect(any());

        deliver(session, "35=D|11=C-1|", 'D', 1);

        assertThat(dialects.forSession(4L).formatId()).isEqualTo(TestDialects.OTHER_44);
        assertThat(used[0]).isNotNull();
        assertThat(used[0].manifest().formatId()).isEqualTo(TestDialects.OTHER_44);
    }

    @Test
    @DisplayName("an early message from another library binds nothing")
    void anEarlyMessageFromAnotherLibraryBindsNothing() {
        dialects.onLogon(MAPPED, "FIX.4.4", null, 64L);
        Session session = session(MAPPED, 5L, 64L, "FIX.4.4", SessionState.ACTIVE);
        acceptor.receivedSequenceNumbers().library(1);

        deliver(session, "35=D|11=C-2|", 'D', 2);

        assertThat(dialects.forSession(5L)).isSameAs(dialects.defaultDialect());
    }

    @Test
    @DisplayName("an early message whose session cannot have its dialect is logged out, not taken")
    void anEarlyMessageWhoseSessionCannotHaveItsDialectIsLoggedOut() {
        Session session = session("FIXTCLIENT", 6L, 65L, "FIX.4.4", SessionState.ACTIVE);
        acceptor.receivedSequenceNumbers().library(1);

        deliver(session, "35=D|11=C-3|", 'D', 1);

        verify(session).logoutAndDisconnect(any(byte[].class));
        verify(translator, never()).dialect(any());
    }

    @Test
    @DisplayName("a session keyed by another BeginString is found by its CompIDs, and released by its stored key")
    void aSessionKeyedByAnotherBeginStringIsFoundAndReleased() {
        // A FIXT.1.1 dictionary session (as from T-0182), bound to the FIXT dialect.
        dialects.onLogon("FIXTCLIENT", "FIXT.1.1", "9", 66L);
        Session session = session("FIXTCLIENT", 7L, 66L, "FIXT.1.1", SessionState.ACTIVE);
        acceptor.orderEntryLibraryAcquiring(session);
        acceptor.onSessionAcquired(session, mock(SessionAcquiredInfo.class));

        assertThat(acceptor.isSessionRegistered(SENDER, "FIXTCLIENT")).isTrue();
        assertThat(acceptor.sessionFor("FIXT.1.1:MARKET->FIXTCLIENT")).isSameAs(session);

        // Its BeginString changes before the disconnect: the stored key is released.
        when(session.beginString()).thenReturn("FIX.4.4");
        acceptor.onDisconnect(1, session, DisconnectReason.LOGOUT);

        assertThat(acceptor.isSessionRegistered(SENDER, "FIXTCLIENT")).isFalse();
        assertThat(acceptor.disconnectSession(SENDER, "FIXTCLIENT", "gone")).isFalse();
    }

    @Test
    @DisplayName("a removed session is found under its BeginString and logged out")
    void aRemovedSessionIsFoundUnderItsBeginString() {
        dialects.onLogon("FIXTCLIENT", "FIXT.1.1", "9", 67L);
        Session session = session("FIXTCLIENT", 8L, 67L, "FIXT.1.1", SessionState.ACTIVE);
        acceptor.orderEntryLibraryAcquiring(session);
        acceptor.onSessionAcquired(session, mock(SessionAcquiredInfo.class));

        assertThat(acceptor.disconnectSession(SENDER, "FIXTCLIENT", "removed")).isTrue();

        verify(session).logoutAndDisconnect();
    }

    @Test
    @DisplayName("a Logon reaching a session the library holds re-binds it at onSessionStart")
    void aLogonReachingAHeldSessionRebindsIt() {
        Session session = session(MAPPED, 9L, 68L, "FIX.4.4", SessionState.ACTIVE);
        acceptor.orderEntryLibraryAcquiring(session);
        acceptor.onSessionAcquired(session, mock(SessionAcquiredInfo.class));
        assertThat(dialects.forSession(9L).formatId()).isEqualTo(TestDialects.OTHER_44);
        dialects.onLogon("ANYONE", "FIX.4.4", null, 68L); // the record of this connection's Logon

        acceptor.onSessionStart(session);

        assertThat(dialects.forSession(9L).formatId()).isEqualTo(TestDialects.STANDARD);
        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), eq(0), anyLong());
    }

    private void deliver(final Session session, final String body, final long messageType, final int libraryId) {
        String fix = ("8=FIX.4.4|9=5|49=" + session.compositeKey().remoteCompId() + "|56=" + SENDER + "|" + body
                + "10=000|").replace('|', '\u0001');
        byte[] bytes = fix.getBytes(StandardCharsets.US_ASCII);
        DirectBuffer buffer = new UnsafeBuffer(bytes);
        acceptor.onMessage(buffer, 0, bytes.length, libraryId, session, 0, messageType, 0L, 0L, null);
    }

    private static Session session(final String target, final long id, final long connectionId,
            final String beginString, final SessionState state) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn(SENDER);
        when(key.remoteCompId()).thenReturn(target);
        when(key.localLocationId()).thenReturn(beginString);
        Session session = mock(Session.class);
        when(session.compositeKey()).thenReturn(key);
        when(session.beginString()).thenReturn(beginString);
        when(session.id()).thenReturn(id);
        when(session.connectionId()).thenReturn(connectionId);
        when(session.state()).thenReturn(state);
        return session;
    }
}
