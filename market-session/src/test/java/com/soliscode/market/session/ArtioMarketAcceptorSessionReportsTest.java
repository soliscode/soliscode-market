/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.library.SessionAcquiredInfo;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0513 (ADR 056, sections 4 and 5) — the acceptor of a gateway on a matching cluster: a session
/// that logs on is numbered above the sessions of the orders that were read back; its logon entry
/// goes to the shards only when the gateway's handling of its waiting reports says so; its end is
/// told to that handling when the participant has no other session; and no session is held offline.
@Tag("unit")
class ArtioMarketAcceptorSessionReportsTest {

    private static final String SENDER = "MARKET";
    private static final String TARGET = "CLIENT1";
    private static final long LOGON_NUMBER = 1L;

    private final SessionRegistry registry = new SessionRegistry();
    private final SessionDispatcher dispatcher = mock(SessionDispatcher.class);
    private final CancelOnDisconnectHandler cod = mock(CancelOnDisconnectHandler.class);
    private final ArtioFixTranslator translator = MockTranslators.translator();
    private final OeOutboundSender oe = mock(OeOutboundSender.class);
    private final Reports reports = new Reports();

    @BeforeEach
    void setUp() {
        registry.register(new SessionRegistry.SessionInfo(SENDER, TARGET, 7,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        registry.register(new SessionRegistry.SessionInfo(SENDER, "CLIENT2", 7,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        when(translator.rfqIds()).thenReturn(new RfqIds(16));
        when(translator.rfqLists()).thenReturn(mock(ArtioRfqListTranslator.class));
        when(oe.dialects()).thenReturn(OeSessionDialects.single(new Fix44OeStandardPlugin()));
        when(dispatcher.dispatch(any(), anyLong())).thenReturn(true);
        when(dispatcher.dispatchSession(anyBoolean(), anyInt(), any(), anyLong())).thenReturn(true);
    }

    @Test
    @DisplayName("a session that logs on is numbered above the floor; a lower floor changes nothing")
    void sessionsAreNumberedAboveTheFloor() {
        ArtioMarketAcceptor acceptor = acceptor();
        acceptor.raiseSessionIdFloor(41);
        acceptor.raiseSessionIdFloor(7);

        acceptor.onSessionAcquired(session(TARGET, 10L, SessionState.ACTIVE), mock(SessionAcquiredInfo.class));

        verify(dispatcher).dispatchSession(true, 42, TARGET, LOGON_NUMBER);
        assertThat(acceptor.allocateSessionId()).isEqualTo(43);

        ArtioMarketAcceptor untouched = acceptor();
        untouched.raiseSessionIdFloor(0);
        assertThat(untouched.allocateSessionId()).as("no order was read back").isEqualTo(1);
    }

    @Test
    @DisplayName("the logon entry is sent only once the handling of the session's waiting reports runs it")
    void theLogonEntryWaitsForTheWaitingReports() {
        ArtioMarketAcceptor acceptor = acceptor();
        acceptor.setSessionReports(reports);
        acceptor.raiseSessionIdFloor(41);

        acceptor.onSessionAcquired(session(TARGET, 10L, SessionState.ACTIVE), mock(SessionAcquiredInfo.class));

        assertThat(reports.calls).containsExactly("on " + TARGET);
        verify(dispatcher, never()).dispatchSession(anyBoolean(), anyInt(), any(), anyLong());

        reports.entries.get(0).run();
        verify(dispatcher).dispatchSession(true, 42, TARGET, LOGON_NUMBER);

        reports.entries.get(0).run();
        verify(dispatcher, times(1)).dispatchSession(eq(true), anyInt(), any(), anyLong());
    }

    @Test
    @DisplayName("a sequence reset by a Logon while connected neither asks for the reports again nor sends an entry")
    void aResetWhileConnectedAsksForNothing() {
        ArtioMarketAcceptor acceptor = acceptor();
        acceptor.setSessionReports(reports);
        Session s = session(TARGET, 10L, SessionState.ACTIVE);
        acceptor.onSessionAcquired(s, mock(SessionAcquiredInfo.class));

        acceptor.onSessionStart(s);

        assertThat(reports.calls).containsExactly("on " + TARGET);
        verify(dispatcher, never()).dispatchSession(anyBoolean(), anyInt(), any(), anyLong());
    }

    @Test
    @DisplayName("a session registered while its participant is not connected has no reports sent and no entry")
    void aSessionThatIsNotConnectedIsNotLoggedOn() {
        ArtioMarketAcceptor acceptor = acceptor();
        acceptor.setSessionReports(reports);

        acceptor.onSessionStart(session(TARGET, 10L, SessionState.DISCONNECTED));

        assertThat(reports.calls).isEmpty();
        verify(dispatcher, never()).dispatchSession(anyBoolean(), anyInt(), any(), anyLong());
    }

    @Test
    @DisplayName("a session's end is told when the participant has no other session, and not for a displaced one")
    void theEndOfAParticipantsLastSessionIsTold() {
        ArtioMarketAcceptor acceptor = acceptor();
        acceptor.setSessionReports(reports);
        Session first = session(TARGET, 10L, SessionState.ACTIVE);
        acceptor.onSessionAcquired(first, mock(SessionAcquiredInfo.class));
        Session second = session(TARGET, 11L, SessionState.ACTIVE);
        acceptor.onSessionAcquired(second, mock(SessionAcquiredInfo.class)); // another connection: first is displaced

        acceptor.onDisconnect(1, first, DisconnectReason.REMOTE_DISCONNECT);
        assertThat(reports.calls).doesNotContain("off " + TARGET);

        acceptor.onDisconnect(1, second, DisconnectReason.REMOTE_DISCONNECT);
        assertThat(reports.calls).endsWith("off " + TARGET);
        assertThat(reports.calls.stream().filter(("off " + TARGET)::equals)).hasSize(1);

        acceptor.onDisconnect(1, session("CLIENT2", 12L, SessionState.ACTIVE), DisconnectReason.REMOTE_DISCONNECT);
        assertThat(reports.calls).as("a session that never registered").doesNotContain("off CLIENT2");
    }

    @Test
    @DisplayName("no session is held offline: a disconnected one is let go, registered or not")
    void noSessionIsHeldOffline() {
        OfflineSessions offline = mock(OfflineSessions.class);
        ArtioMarketAcceptor acceptor = acceptor();
        acceptor.setOfflineSessions(offline, new SequenceResets());
        acceptor.setSessionReports(reports);
        Session registered = session(TARGET, 10L, SessionState.ACTIVE);
        acceptor.onSessionAcquired(registered, mock(SessionAcquiredInfo.class));
        Session unknown = session("CLIENT2", 12L, SessionState.ACTIVE);

        acceptor.onDisconnect(1, registered, DisconnectReason.REMOTE_DISCONNECT);
        acceptor.onDisconnect(1, unknown, DisconnectReason.REMOTE_DISCONNECT);

        verify(offline).letGo(registered);
        verify(offline).letGo(unknown);
        verify(offline, never()).holdDisconnected(any());
    }

    @Test
    @DisplayName("without the handling of waiting reports the logon entry is sent at the registration")
    void withoutSessionReportsTheEntryIsSentAtOnce() {
        ArtioMarketAcceptor acceptor = acceptor();

        acceptor.onSessionAcquired(session(TARGET, 10L, SessionState.ACTIVE), mock(SessionAcquiredInfo.class));

        verify(dispatcher).dispatchSession(true, 1, TARGET, LOGON_NUMBER);
    }

    private ArtioMarketAcceptor acceptor() {
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent> matching = mock(Transport.class);
        @SuppressWarnings("unchecked")
        Transport<RfqCommand, RfqEvent> rfq = mock(Transport.class);
        Map<String, Integer> dealers = new ConcurrentHashMap<>();
        return new ArtioMarketAcceptor(registry, new InMemoryInstrumentService(), new OrderContextStore(), dispatcher,
                rfq, mock(DropCopyService.class), cod, translator, mock(ArtioExecutionReportBuilder.class),
                new PendingCancelAllRegistry(), null, new FeatureSetHolder(allFeatures()), Map.of(), matching, null,
                true, dealers, MassCancelTotalAffectedSemantics.DISPATCHED, 5, null, null, oe);
    }

    private static MarketFeatureSet allFeatures() {
        return new MarketFeatureSet(EnumSet.allOf(OrderTypeFeature.class), EnumSet.allOf(TifFeature.class),
                EnumSet.allOf(SideFeature.class), EnumSet.allOf(PegTypeFeature.class),
                EnumSet.allOf(ExecInstFeature.class), EnumSet.allOf(MassOpFeature.class),
                EnumSet.allOf(QuoteFeature.class), EnumSet.allOf(CrossMultilegFeature.class),
                EnumSet.allOf(PostTradeFeature.class), EnumSet.allOf(MarketDataFeature.class),
                EnumSet.allOf(PreTradeFeature.class), EnumSet.allOf(SessionLayerFeature.class),
                EnumSet.allOf(AuxChannelFeature.class));
    }

    private static Session session(final String target, final long id, final SessionState state) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn(SENDER);
        when(key.remoteCompId()).thenReturn(target);
        Session session = mock(Session.class);
        when(session.compositeKey()).thenReturn(key);
        when(session.beginString()).thenReturn("FIX.4.4");
        when(session.id()).thenReturn(id);
        when(session.state()).thenReturn(state);
        when(session.lastReceivedMsgSeqNum()).thenReturn((int) LOGON_NUMBER);
        return session;
    }

    /// Records what the acceptor tells the gateway's handling of the sessions' reports.
    private static final class Reports implements SessionReports {
        private final List<String> calls = new ArrayList<>();
        private final List<Runnable> entries = new ArrayList<>();

        @Override
        public void loggedOn(final String compId, final long connectionId, final Runnable logonEntry) {
            calls.add("on " + compId);
            entries.add(logonEntry);
        }

        @Override
        public void loggedOff(final String compId, final long connectionId) {
            calls.add("off " + compId);
        }
    }
}
