/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.ParticipantIdWriter;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.FeatureRejectText;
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
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeRejectView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.api.fixoe.spi.OeUserNotificationView;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.artiogen.builder.SecurityDefinitionEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityListEncoder;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.SafeOePluginProxy;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.SessionAcquiredInfo;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0425: [ArtioMarketAcceptor]'s paths the lifecycle tests leave out: a session removed, held
/// offline or taken over and back; drop-copy disconnects; the RFQ session commands and quote
/// withdrawal; the catalog gate; each RFQ and other message's dispatch; a dispatch that fails; mass
/// cancel under both semantics; an order request sent again; and the throttle's rejects.
@Tag("unit")
class ArtioMarketAcceptorBranchesTest {

    private static final String SENDER = "MARKET";
    private static final String TARGET = "CLIENT1";
    private static final String KEY = "FIX.4.4:MARKET->CLIENT1";

    private final SessionRegistry registry = new SessionRegistry();
    private final OrderContextStore store = new OrderContextStore();
    private long nextSession = 30_000L;
    private final SessionDispatcher dispatcher = mock(SessionDispatcher.class);
    @SuppressWarnings("unchecked")
    private final Transport<RfqCommand, RfqEvent> rfq = mock(Transport.class);
    private final DropCopyService dropCopy = mock(DropCopyService.class);
    private final CancelOnDisconnectHandler cod = mock(CancelOnDisconnectHandler.class);
    private final ArtioFixTranslator translator = MockTranslators.translator();
    private final ArtioExecutionReportBuilder reports = mock(ArtioExecutionReportBuilder.class);
    private final OeOutboundSender oe = mock(OeOutboundSender.class);
    private final ReleasedRequests released = new ReleasedRequests();

    @BeforeEach
    void setUp() {
        registry.register(new SessionRegistry.SessionInfo(SENDER, TARGET, 7,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        registry.register(new SessionRegistry.SessionInfo(SENDER, "DC1", 7,
                SessionRegistry.SessionType.DROP_COPY, Set.of(), false));
        when(translator.rfqIds()).thenReturn(new RfqIds(16));
        when(oe.dialects()).thenReturn(OeSessionDialects.single(new Fix44OeStandardPlugin()));
        when(oe.releasedRequests()).thenReturn(released);
        when(oe.sendEncoded(any(), any())).thenAnswer(
                inv -> SessionOutboundWriter.send(inv.getArgument(0), inv.getArgument(1)));
        when(translator.rfqLists()).thenReturn(mock(ArtioRfqListTranslator.class));
        when(dispatcher.dispatch(any(), anyLong())).thenReturn(true); // T-0543: with the client's sequence number
        when(rfq.send(any())).thenReturn(true);
    }

    // ---------------------------------------------------------------- sessions

    @Test
    @DisplayName("a removed session is logged out, and its dealer's quotes are withdrawn at its disconnect")
    void aRemovedSessionIsLoggedOutAndItsQuotesWithdrawn() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        RfqLogonGate gate = new RfqLogonGate();
        acceptor.setRfqLogonGate(gate);
        Session s = session(TARGET, 10L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        when(translator.translateQuote(any(), anyInt(), anyInt(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new MutableRfqCommand());
        deliver(acceptor, s, "35=S|117=Q1|131=R1|", 'S');
        String dealer = TARGET; // ADR 065: the gate is keyed by the dealer's CompID

        assertThat(acceptor.disconnectSession(SENDER, "NOBODY", "gone")).isFalse();
        assertThat(acceptor.disconnectSession(SENDER, TARGET, "removed")).isTrue();
        verify(s).logoutAndDisconnect();
        acceptor.onDisconnect(1, s, DisconnectReason.LOGOUT);

        assertThat(gate.isPending(dealer)).as("withdrawing its quotes").isTrue();
        MutableRfqCommand down = lastRfq(7);
        assertThat(down.side()).as("withdraw").isEqualTo(1);
        assertThat(down.sessionId()).as("the session going down").isPositive();
        verify(cod, never()).onDisconnect(anyInt(), any(), any()); // marked displaced: it is not coming back
    }

    @Test
    @DisplayName("ADR 065: a quote withdrawal a full queue cannot take yet is kept, and the gate stays shut")
    void aQuoteWithdrawalTheEngineCannotTakeIsKept() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        RfqLogonGate gate = new RfqLogonGate();
        acceptor.setRfqLogonGate(gate);
        Session s = session(TARGET, 11L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        acceptor.quoted(TARGET);
        when(rfq.send(any())).thenReturn(false);

        acceptor.onDisconnect(1, s, DisconnectReason.REMOTE_DISCONNECT);

        assertThat(gate.isPending(TARGET)).as("the engine will report the withdrawal").isTrue();
        assertThat(acceptor.rfqSessionCommands().keptNow()).isEqualTo(1);
        when(rfq.send(any())).thenReturn(true);
        assertThat(acceptor.rfqSessionCommands().flush()).isTrue();
        assertThat(lastRfq(7).side()).isEqualTo(1);
    }

    @Test
    @DisplayName("T-0614: an RFQ request longer than RFQ's cluster takes is refused before it is sent")
    void anRfqRequestTooLongIsRefusedBeforeItIsSent() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 13L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        when(translator.translateQuoteCancel(any(), anyInt(), anyInt(), anyInt(), any(), any()))
                .thenAnswer(inv -> new MutableRfqCommand().commandType(3).sessionId(1));
        org.mockito.Mockito.doReturn(true).when(rfq).send(any());
        acceptor.setRfqRequestLimit(command -> 70_000, 65_536);

        deliver(acceptor, s, "35=Z|117=Q1|", 'Z');

        assertThat(lastBusinessReject().text().toString())
                .isEqualTo("Request too large: 70000 bytes, the venue's limit is 65536");
        verify(rfq, never()).send(org.mockito.ArgumentMatchers.argThat(c -> c.commandType() == 3));
    }

    @Test
    @DisplayName("ADR 065: while a session command is kept, a client's RFQ command is refused venue busy, not sent "
            + "ahead of it")
    void aClientCommandWaitsBehindAKeptSessionCommand() {
        registry.register(new SessionRegistry.SessionInfo(SENDER, "REQ2", 7, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true, com.soliscode.market.api.RfqRole.REQUESTER, false));
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 13L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        when(translator.translateQuoteCancel(any(), anyInt(), anyInt(), anyInt(), any(), any()))
                .thenAnswer(inv -> new MutableRfqCommand().commandType(3).sessionId(1));
        // The queue has room for a client's command but, for now, none for a logon.
        org.mockito.Mockito.doAnswer(inv -> ((RfqCommand) inv.getArgument(0)).commandType() != 8).when(rfq)
                .send(any());
        Session other = session("REQ2", 14L, SessionState.ACTIVE);
        acceptor.onSessionStart(other);
        assertThat(acceptor.rfqSessionCommands().keptNow()).as("REQ2's logon kept").isEqualTo(1);

        deliver(acceptor, s, "35=Z|117=Q1|", 'Z');
        assertThat(lastBusinessReject().text().toString()).isEqualTo(MatchingDispatchFailureHandler.VENUE_BUSY_TEXT);

        org.mockito.Mockito.doReturn(true).when(rfq).send(any());
        deliver(acceptor, s, "35=Z|117=Q2|", 'Z');
        ArgumentCaptor<RfqCommand> sent = ArgumentCaptor.forClass(RfqCommand.class);
        verify(rfq, atLeastOnce()).send(sent.capture());
        List<Integer> taken = new ArrayList<>();
        Map<RfqCommand, Boolean> seen = new java.util.IdentityHashMap<>();
        for (final RfqCommand c : sent.getAllValues()) {
            if (seen.put(c, Boolean.TRUE) == null) {
                taken.add(c.commandType());
            }
        }
        assertThat(taken).as("TARGET's logon, REQ2's (kept, then sent), then the cancel")
                .containsExactly(8, 8, 3);
        MutableRfqCommand up = (MutableRfqCommand) sent.getAllValues().stream()
                .filter(c -> c.commandType() == 8 && "REQ2".contentEquals(c.compId())).findFirst().orElseThrow();
        assertThat(up.firmDeals()).as("a requester logs on to RFQ too, and does not deal").isFalse();
        assertThat(up.firmId()).isEqualTo(7);
    }

    @Test
    @DisplayName("a displaced session's disconnect neither cancels its orders nor withdraws its quotes")
    void aDisplacedSessionsDisconnectKeepsOrdersAndQuotes() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        RfqLogonGate gate = new RfqLogonGate();
        acceptor.setRfqLogonGate(gate);
        Session first = session(TARGET, 12L, SessionState.ACTIVE);
        acceptor.onSessionStart(first);
        acceptor.quoted(TARGET);
        acceptor.markDisplacement(KEY);

        acceptor.onDisconnect(1, first, DisconnectReason.LOGOUT);

        verify(cod, never()).onDisconnect(anyInt(), any(), any());
        assertThat(gate.isPending(TARGET)).isFalse();
        assertThat(lastRfq(7).side()).as("not withdrawn").isZero();
    }

    @Test
    @DisplayName("a logon releases the participant's held session; without a holder it is registered as usual")
    void aLogonReleasesTheHeldSession() {
        FixLibrary library = mock(FixLibrary.class);
        Reply<SessionReplyStatus> executing = executingReply();
        when(library.requestSession(anyLong(), anyInt(), anyInt(), anyLong())).thenReturn(executing);
        OfflineSessions offline = new OfflineSessions(library, mock(FixEngine.class), SENDER,
                OeSessionDialects.single(new Fix44OeStandardPlugin()));
        SequenceResets resets = new SequenceResets();
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        acceptor.setOfflineSessions(offline, resets);
        offline.hold(20L);
        Session held = session(TARGET, 20L, SessionState.DISCONNECTED);
        acceptor.onSessionAcquired(held, mock(SessionAcquiredInfo.class));
        assertThat(offline.participants()).containsExactly(TARGET);

        Session logon = session(TARGET, 20L, SessionState.ACTIVE);
        acceptor.onSessionAcquired(logon, mock(SessionAcquiredInfo.class));

        assertThat(acceptor.loggedInSessionIds()).containsExactly(KEY);
        assertThat(offline.participants()).isEmpty();

        ArtioMarketAcceptor plain = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        plain.onSessionAcquired(session(TARGET, 21L, SessionState.ACTIVE), mock(SessionAcquiredInfo.class));
        assertThat(plain.loggedInSessionIds()).containsExactly(KEY);
    }

    @Test
    @DisplayName("a disconnected participant's session is held, not at shutdown and not when it is back already")
    void aDisconnectedParticipantsSessionIsHeld() {
        FixLibrary library = mock(FixLibrary.class);
        Reply<SessionReplyStatus> executing = executingReply();
        when(library.requestSession(anyLong(), anyInt(), anyInt(), anyLong())).thenReturn(executing);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        acceptor.setOfflineSessions(new OfflineSessions(library, mock(FixEngine.class), SENDER,
                OeSessionDialects.single(new Fix44OeStandardPlugin())),
                new SequenceResets());

        Session a = session(TARGET, 30L, SessionState.ACTIVE);
        acceptor.onSessionStart(a);
        acceptor.onDisconnect(1, a, DisconnectReason.ENGINE_SHUTDOWN);
        Session b = session(TARGET, 31L, SessionState.ACTIVE);
        acceptor.onSessionStart(b);
        acceptor.onDisconnect(1, b, DisconnectReason.LIBRARY_DISCONNECT);
        verify(library, never()).requestSession(anyLong(), anyInt(), anyInt(), anyLong());

        Session c = session(TARGET, 32L, SessionState.ACTIVE);
        acceptor.onSessionStart(c);
        Session d = session(TARGET, 33L, SessionState.ACTIVE);
        acceptor.onSessionStart(d); // logs on again on another connection: c is displaced
        acceptor.onDisconnect(1, c, DisconnectReason.REMOTE_DISCONNECT);
        verify(library, never()).requestSession(eq(32L), anyInt(), anyInt(), anyLong());

        acceptor.onDisconnect(1, d, DisconnectReason.REMOTE_DISCONNECT);
        verify(library).requestSession(eq(33L), anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("T-0182: a refused logon's session takes its participant's reports, held again once it disconnects")
    void aRefusedLogonsSessionIsHeldAgain() {
        for (final boolean heldBefore : new boolean[] {true, false}) {
            FixLibrary library = mock(FixLibrary.class);
            Reply<SessionReplyStatus> executing = executingReply();
            when(library.requestSession(anyLong(), anyInt(), anyInt(), anyLong())).thenReturn(executing);
            OfflineSessions offline = new OfflineSessions(library, mock(FixEngine.class), SENDER,
                    OeSessionDialects.single(new Fix44OeStandardPlugin()));
            ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
            acceptor.setOfflineSessions(offline, new SequenceResets());
            boolean[] overdue = {true};
            acceptor.setOverdueExpiryHold(() -> overdue[0]);
            if (heldBefore) {
                offline.hold(50L);
                acceptor.onSessionAcquired(session(TARGET, 50L, SessionState.DISCONNECTED),
                        mock(SessionAcquiredInfo.class));
            }

            Session refused = session(TARGET, 50L, SessionState.ACTIVE);
            acceptor.onSessionAcquired(refused, mock(SessionAcquiredInfo.class));
            assertThat(acceptor.sessionForParticipant(TARGET)).as("it is not logged on").isNull();
            assertThat(offline.sessionFor(TARGET)).as("a report made before it disconnects").isSameAs(refused);

            acceptor.onDisconnect(1, refused, DisconnectReason.APPLICATION_DISCONNECT);
            assertThat(offline.participants()).as("not the closed session").isEmpty();
            verify(library, times(heldBefore ? 2 : 1)).requestSession(eq(50L), anyInt(), anyInt(), anyLong());
            Session again = session(TARGET, 50L, SessionState.DISCONNECTED);
            acceptor.onSessionAcquired(again, mock(SessionAcquiredInfo.class));
            assertThat(offline.sessions()).as("held, so a daily reset finds it too").containsExactly(again);

            overdue[0] = false;
            Session accepted = session(TARGET, 50L, SessionState.ACTIVE);
            acceptor.onSessionAcquired(accepted, mock(SessionAcquiredInfo.class));
            assertThat(acceptor.sessionForParticipant(TARGET)).isSameAs(accepted);
            assertThat(offline.participants()).isEmpty();
        }
    }

    @Test
    @DisplayName("T-0182: a refused logon's session is let go when its library or engine goes, or takes it back")
    void aRefusedLogonsSessionIsLetGo() {
        for (final String how : new String[] {"LIBRARY_DISCONNECT", "ENGINE_SHUTDOWN", "timeout"}) {
            FixLibrary library = mock(FixLibrary.class);
            OfflineSessions offline = new OfflineSessions(library, mock(FixEngine.class), SENDER,
                    OeSessionDialects.single(new Fix44OeStandardPlugin()));
            ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
            acceptor.setOfflineSessions(offline, new SequenceResets());
            acceptor.setOverdueExpiryHold(() -> true);
            Session refused = session(TARGET, 70L, SessionState.ACTIVE);
            acceptor.onSessionAcquired(refused, mock(SessionAcquiredInfo.class));
            assertThat(offline.sessions()).as(how).containsExactly(refused);

            if (how.equals("timeout")) {
                acceptor.receivedSequenceNumbers().library(1); // the order-entry library
                acceptor.onTimeout(2, refused);
                assertThat(offline.sessions()).as("another library's").containsExactly(refused);
                acceptor.onTimeout(1, refused);
            } else {
                acceptor.onDisconnect(1, refused, DisconnectReason.valueOf(how));
            }

            assertThat(offline.sessions()).as(how).isEmpty();
            verify(library, never()).requestSession(anyLong(), anyInt(), anyInt(), anyLong());
        }
    }

    @Test
    @DisplayName("T-0182: a drop-copy session that a gate refuses is not held: order entry may have its id")
    void aRefusedDropCopySessionIsNotHeld() {
        FixLibrary library = mock(FixLibrary.class);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        // Keys with no version, as with replication: each session is its participant's current one.
        acceptor.setOfflineSessions(new OfflineSessions(library, mock(FixEngine.class), SENDER,
                OeSessionDialects.single(new Fix44OeStandardPlugin())), new SequenceResets());
        registry.register(new SessionRegistry.SessionInfo(SENDER, "DCREFUSED", 1,
                SessionRegistry.SessionType.DROP_COPY, Set.of(), false));
        acceptor.setOverdueExpiryHold(() -> true);
        Session dropCopySession = session("DCREFUSED", 71L, SessionState.ACTIVE);

        acceptor.onSessionAcquired(dropCopySession, mock(SessionAcquiredInfo.class));
        acceptor.onDisconnect(1, dropCopySession, DisconnectReason.APPLICATION_DISCONNECT);

        verify(library, never()).requestSession(anyLong(), anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("T-0182: a refused logon does not take the place of its participant's logged-on session")
    void aRefusedLogonDoesNotReplaceALoggedOnSession() {
        FixLibrary library = mock(FixLibrary.class);
        OfflineSessions offline = new OfflineSessions(library, mock(FixEngine.class), SENDER,
                OeSessionDialects.single(new Fix44OeStandardPlugin()));
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        acceptor.setOfflineSessions(offline, new SequenceResets());
        Session loggedOn = session(TARGET, 60L, SessionState.ACTIVE);
        acceptor.onSessionAcquired(loggedOn, mock(SessionAcquiredInfo.class));
        acceptor.setOverdueExpiryHold(() -> true);

        Session refused = session(TARGET, 61L, SessionState.ACTIVE);
        acceptor.onSessionAcquired(refused, mock(SessionAcquiredInfo.class));
        assertThat(acceptor.sessionForParticipant(TARGET)).isSameAs(loggedOn);
        assertThat(offline.participants()).isEmpty();
        acceptor.onDisconnect(1, refused, DisconnectReason.APPLICATION_DISCONNECT);

        assertThat(acceptor.sessionForParticipant(TARGET)).isSameAs(loggedOn);
        verify(library, never()).requestSession(anyLong(), anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("a session taken over offline is reattached at its participant's logon, and its dealer invited once")
    void aSessionTakenOverOfflineIsReattachedAtItsLogon() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session away = session(TARGET, 40L, SessionState.DISCONNECTED);
        acceptor.onSessionAcquired(away, mock(SessionAcquiredInfo.class));
        verify(rfq, never()).send(any());

        Session back = session(TARGET, 40L, SessionState.ACTIVE);
        acceptor.onSessionStart(back);
        acceptor.onSessionStart(back);

        assertThat(acceptor.sessionFor(KEY)).isSameAs(back);
        assertThat(acceptor.idToSessionMap().get(1)).isSameAs(back);
        assertThat(acceptor.idToSessionMap()).as("ADR 065: by session id alone").hasSize(1);
        verify(rfq, times(1)).send(any());
        assertThat(lastRfq(8).compId().toString()).isEqualTo(TARGET);
        assertThat(lastRfq(8).sessionId()).isEqualTo(1);
        assertThat(lastRfq(8).firmDeals()).as("its RFQ role may quote").isTrue();
    }

    @Test
    @DisplayName("T-0376: a queued Quote's ThrottleInst is not read; queued messages that expire are 35=j 380=8 with "
            + "their own RefSeqNum, type and id; a PossDup order already taken is not marked")
    void queuedMessagesOnAnExtensionSession() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setSessionCapacity(1);
        venue.setSessionRefillPerSecond(0);
        venue.setAction(RateLimitAction.QUEUE);
        venue.setQueueMaxWaitMillis(1);
        SessionRateLimitContextFactory limits = new SessionRateLimitContextFactory(venue,
                new RateLimitChecker(MessageWeightTable.allOnes(), venue), SessionRateLimitOverrides.none(), 60,
                false, new SessionRateLimitContextFactory.ExtensionDefaults(true, false));
        when(oe.dialects()).thenReturn(OeSessionDialects.single(new Fix50Sp2OeStandardPlugin()));
        List<String> rejects = new ArrayList<>(); // the view is reused: what each was when it was sent
        when(oe.sendBusinessReject(any(), any())).thenAnswer(inv -> {
            OeRejectView r = inv.getArgument(1);
            rejects.add(r.refSeqNum() + ":" + r.refMsgType() + ":" + r.refId() + ":" + r.businessRejectReason());
            return 1L;
        });
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, limits);
        Session s = session(TARGET, 310L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        when(translator.translateNewOrder(any(), anyInt(), anyInt(), anyInt(), anyLong(), anyInt(), any(),
                anyInt(), any(), any())).thenAnswer(call -> {
                    limits.checker().check("D", call.getArgument(8));
                    return null;
                });

        when(translator.translateQuote(any(), anyInt(), anyInt(), anyInt(), anyInt(), any(), any()))
                .thenAnswer(call -> {
                    limits.checker().check("S", call.getArgument(5));
                    return null;
                });
        when(translator.translateCancelReplace(any(), anyInt(), anyInt(), anyInt(), anyInt(), any(), anyInt(), any(),
                any())).thenAnswer(call -> {
                    limits.checker().check("G", call.getArgument(7));
                    return null;
                });

        deliver(acceptor, s, "34=2|35=D|11=C1|55=AAPL|54=1|", 'D');                 // the bucket's token
        deliver(acceptor, s, "34=3|35=S|117=QT1|131=QR9|1685=0|", 'S');            // queued, not rejected
        deliver(acceptor, s, "34=4|35=G|11=G1|41=O1|55=AAPL|54=1|", 'G');           // queued
        LockSupport.parkNanos(5_000_000L);
        acceptor.throttleDutyCycle();
        assertThat(rejects).containsExactly("3:S:QT1:8", "4:G:G1:8");

        deliver(acceptor, s, "34=5|35=D|11=C5|55=AAPL|54=1|", 'D');                 // queued
        deliver(acceptor, s, "34=6|35=D|11=O1|43=Y|55=AAPL|54=1|", 'D');            // queued: a resend of O1
        venue.setEnabled(false);
        acceptor.throttleDutyCycle();
        assertThat(released.take(310L, "C5")).isEqualTo(SessionRateLimitContext.NO_THROTTLE_INST);
        assertThat(released.isEmpty()).as("O1 was already taken: no answer, no mark").isTrue();
    }

    @Test
    @DisplayName("T-0376 (Codex): a weight-0 replace with ThrottleInst=0 that cannot join a full queue is 380=10")
    void aWeightZeroReplaceWithThrottleInstZeroIsReason10() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setSessionCapacity(1);
        venue.setSessionRefillPerSecond(0);
        venue.setAction(RateLimitAction.QUEUE);
        venue.setQueueMaxMessages(1);
        SessionRateLimitContextFactory limits = new SessionRateLimitContextFactory(venue,
                new RateLimitChecker(MessageWeightTable.of(1.0, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, 0.0), venue),
                SessionRateLimitOverrides.none(), 60, false,
                new SessionRateLimitContextFactory.ExtensionDefaults(true, false));
        when(oe.dialects()).thenReturn(OeSessionDialects.single(new Fix50Sp2OeStandardPlugin()));
        List<String> rejects = new ArrayList<>();
        when(oe.sendBusinessReject(any(), any())).thenAnswer(inv -> {
            OeRejectView r = inv.getArgument(1);
            rejects.add(r.refMsgType() + ":" + r.refId() + ":" + r.businessRejectReason());
            return 1L;
        });
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, limits);
        Session s = session(TARGET, 320L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        when(translator.translateNewOrder(any(), anyInt(), anyInt(), anyInt(), anyLong(), anyInt(), any(),
                anyInt(), any(), any())).thenAnswer(call -> {
                    limits.checker().check("D", call.getArgument(8));
                    return null;
                });

        deliver(acceptor, s, "34=2|35=D|11=C1|55=AAPL|54=1|", 'D');                 // the bucket's token
        deliver(acceptor, s, "34=3|35=D|11=C2|55=AAPL|54=1|", 'D');                 // queued: the queue is full
        deliver(acceptor, s, "34=4|35=G|11=G1|41=C1|55=AAPL|54=1|1685=0|", 'G');    // weight 0: must join it
        deliver(acceptor, s, "34=5|35=G|11=G2|41=C1|55=AAPL|54=1|", 'G');

        assertThat(rejects).containsExactly("G:G1:10", "G:G2:8");
    }

    @Test
    @DisplayName("T-0376: a session taken over offline is told its limits at its participant's logon, once")
    void aSessionTakenOverOfflineIsToldItsLimitsAtItsLogon() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        SessionRateLimitContextFactory limits = new SessionRateLimitContextFactory(venue,
                new RateLimitChecker(MessageWeightTable.allOnes(), venue), SessionRateLimitOverrides.none(), 60,
                false, new SessionRateLimitContextFactory.ExtensionDefaults(true, true));
        when(oe.dialects()).thenReturn(OeSessionDialects.single(new Fix50Sp2OeStandardPlugin()));
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, limits);
        Session away = session(TARGET, 41L, SessionState.DISCONNECTED);
        acceptor.onSessionAcquired(away, mock(SessionAcquiredInfo.class));
        verify(oe, never()).sendUserNotification(any(), any());

        Session back = session(TARGET, 41L, SessionState.ACTIVE);
        acceptor.onSessionStart(back);
        acceptor.onSessionStart(back);

        verify(oe, times(1)).sendUserNotification(eq(back), any());
    }

    @Test
    @DisplayName("a requester-only session logs on to RFQ as no dealer, and has no quotes at its disconnect")
    void aRequesterOnlySessionIsNoDealer() {
        registry.register(new SessionRegistry.SessionInfo(SENDER, "REQ1", 7, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true, com.soliscode.market.api.RfqRole.REQUESTER, false));
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        SessionRateLimitContextFactory limits = new SessionRateLimitContextFactory(venue,
                new RateLimitChecker(MessageWeightTable.allOnes(), venue), SessionRateLimitOverrides.none(), 60,
                false, SessionRateLimitContextFactory.ExtensionDefaults.STANDARD);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, limits);
        Session away = session("REQ1", 45L, SessionState.DISCONNECTED);
        acceptor.onSessionAcquired(away, mock(SessionAcquiredInfo.class));
        acceptor.onSessionStart(away); // acquired offline again: still away

        Session back = session("REQ1", 45L, SessionState.ACTIVE);
        acceptor.onSessionStart(back);
        assertThat(acceptor.idToSessionMap().get(1)).isSameAs(back);
        MutableRfqCommand up = lastRfq(8);
        assertThat(up.compId().toString()).as("ADR 065: SESSION_UP for a requester too").isEqualTo("REQ1");
        assertThat(up.firmDeals()).isFalse();

        acceptor.onDisconnect(1, back, DisconnectReason.REMOTE_DISCONNECT);
        MutableRfqCommand down = lastRfq(7);
        assertThat(down.side()).isZero();
    }

    @Test
    @DisplayName("a dealer whose rfq-cancel-on-disconnect is off keeps its quotes at its disconnect")
    void aDealerWithRfqCancelOnDisconnectOffKeepsItsQuotes() {
        registry.register(new SessionRegistry.SessionInfo(SENDER, "DLR1", 7, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true, com.soliscode.market.api.RfqRole.BOTH, false));
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session("DLR1", 46L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        acceptor.quoted("DLR1");

        acceptor.onDisconnect(1, s, DisconnectReason.REMOTE_DISCONNECT);

        assertThat(lastRfq(7).side()).as("not withdrawn").isZero();
    }

    @Test
    @DisplayName("T-0606: drop-copy logon; a stale disconnect changes nothing, its own ends it")
    void aDropCopySessionLogsOnAndOff() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session dc = session("DC1", 50L, SessionState.ACTIVE);
        acceptor.onSessionStart(dc);
        verify(dropCopy).logon(any(), eq(dc), anyInt());

        acceptor.onDisconnect(1, session("DC1", 51L, SessionState.ACTIVE), DisconnectReason.LOGOUT);
        verify(dropCopy, never()).logoff(any(), any());
        acceptor.onDisconnect(1, dc, DisconnectReason.REMOTE_DISCONNECT);
        verify(dropCopy).logoff(any(), eq(dc));

        deliver(acceptor, dc, "35=D|11=X|", 'D');
        verify(oe, never()).sendBusinessReject(any(), any());
    }

    @Test
    @DisplayName("each slow consumer the engine disconnects is counted")
    void eachSlowConsumerIsCounted() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 60L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        long before = ArtioMarketAcceptor.slowConsumerDisconnects();

        acceptor.onDisconnect(1, s, DisconnectReason.SLOW_CONSUMER);

        assertThat(ArtioMarketAcceptor.slowConsumerDisconnects()).isEqualTo(before + 1);
    }

    // ---------------------------------------------------------------- inbound

    @Test
    @DisplayName("a message before the hand-over registers its session; one from an unknown participant is dropped")
    void aMessageBeforeTheHandOverRegistersItsSession() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 70L, SessionState.ACTIVE);
        deliver(acceptor, s, "35=D|11=C1|55=AAPL|54=1|38=1|40=2|44=1|", 'D');
        assertThat(acceptor.loggedInSessionIds()).containsExactly(KEY);
        verify(translator).translateNewOrder(any(), anyInt(), anyInt(), eq(1), anyLong(), eq(7), eq(TARGET),
                eq(0), isNull(), any());

        deliver(acceptor, session("STRANGER", 71L, SessionState.ACTIVE), "35=D|11=C2|", 'D');
        verify(translator, times(1)).translateNewOrder(any(), anyInt(), anyInt(), anyInt(), anyLong(), anyInt(),
                any(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("a message type the venue's catalog does not enable is refused with its feature text")
    void aMessageTypeTheCatalogDoesNotEnableIsRefused() {
        ArtioMarketAcceptor acceptor = new ArtioMarketAcceptor(registry, new InMemoryInstrumentService(), store,
                dispatcher, rfq, dropCopy, cod, translator, reports, new PendingCancelAllRegistry(), null,
                new FeatureSetHolder(MarketFeatureSet.empty()), Map.of(), mock(Transport.class), null, true,
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null, null, oe);
        Session s = session(TARGET, 80L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);

        deliver(acceptor, s, "35=R|131=QR1|55=AAPL|", 'R');

        OeRejectView reject = lastBusinessReject();
        assertThat(reject.refMsgType().toString()).isEqualTo("R");
        assertThat(reject.text().toString()).isEqualTo(FeatureRejectText.forValue(QuoteFeature.RFQ));
        verify(translator, never()).translateQuoteRequest(any(), anyInt(), anyInt(), anyInt(), anyInt(), any(),
                any(), any());
    }

    @Test
    @DisplayName("each RFQ message goes to the RFQ engine")
    void eachRfqMessageGoesToTheRfqEngine() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 90L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        MutableRfqCommand request = new MutableRfqCommand();
        when(translator.translateQuoteRequest(any(), anyInt(), anyInt(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(request);
        when(translator.translateQuote(any(), anyInt(), anyInt(), anyInt(), anyInt(), any(), any()))
                .thenReturn(null);
        when(translator.translateQuoteCancel(any(), anyInt(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new MutableRfqCommand());
        when(translator.translateQuoteResponse(any(), anyInt(), anyInt(), anyInt(), anyInt(), any(),
                any())).thenReturn(new MutableRfqCommand());
        when(translator.translateQuoteRequestReject(any(), anyInt(), anyInt(), anyInt(), any()))
                .thenReturn(new MutableRfqCommand());
        when(translator.translateQuoteStatusRequest(any(), anyInt(), anyInt(), anyInt(), any()))
                .thenReturn(new MutableRfqCommand());

        deliver(acceptor, s, "35=R|131=QR1|", 'R');
        deliver(acceptor, s, "35=S|117=Q1|", 'S');
        deliver(acceptor, s, "35=Z|117=Q1|", 'Z');
        deliver(acceptor, s, "35=AJ|693=QR2|", 'A' | ((long) 'J' << 8));
        deliver(acceptor, s, "35=AG|131=QR3|", 'A' | ((long) 'G' << 8));
        deliver(acceptor, s, "35=a|649=QS1|", 'a');

        assertThat(request.sessionId()).as("as the translator made it").isZero();
        verify(rfq, times(6)).send(any()); // the SESSION_UP, and every message but the Quote (null)
        verify(translator.rfqLists()).afterDispatch(eq(true), any());

        when(rfq.send(any())).thenReturn(false);
        deliver(acceptor, s, "35=Z|117=Q1|", 'Z');
        assertThat(lastBusinessReject().text().toString()).isEqualTo(MatchingDispatchFailureHandler.VENUE_BUSY_TEXT);
    }

    @Test
    @DisplayName("a SecurityStatusRequest goes to its handler, and is ignored without one")
    void aSecurityStatusRequestGoesToItsHandler() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 100L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        deliver(acceptor, s, "35=e|324=SS1|55=AAPL|263=0|", 'e');
        ArtioSecurityStatusRequestHandler handler = mock(ArtioSecurityStatusRequestHandler.class);
        acceptor.setSecurityStatusRequestHandler(handler);

        deliver(acceptor, s, "35=e|324=SS2|55=AAPL|263=0|", 'e');

        verify(handler).onSecurityStatusRequest(any(), eq(KEY));
        verify(oe, never()).sendBusinessReject(any(), any());
    }

    @Test
    @DisplayName("a mass status request reports each open order of the symbol asked for")
    void aMassStatusRequestReportsEachOpenOrderOfTheSymbol() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 110L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        seed(2L, "O2", 2, "MSFT");
        when(oe.sendExecutionReport(any(), any())).thenReturn(-1L);

        deliver(acceptor, s, "35=AF|584=MS1|585=7|55=AAPL|", 'A' | ((long) 'F' << 8));

        ArgumentCaptor<MutableOrderContext> order = ArgumentCaptor.forClass(MutableOrderContext.class);
        verify(reports).fillOrderStatus(order.capture(), eq("MS1"), any());
        assertThat(order.getValue().orderId()).isEqualTo(1L);
        verify(oe, times(1)).sendExecutionReport(any(), any(OeExecReportView.class));
    }

    @Test
    @DisplayName("T-0182: a mass status request with no symbol reports every open order")
    void aMassStatusRequestWithNoSymbolReportsEveryOpenOrder() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 111L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        seed(2L, "O2", 2, "MSFT");

        deliver(acceptor, s, "35=AF|584=MS2|585=7|", 'A' | ((long) 'F' << 8));

        ArgumentCaptor<MutableOrderContext> order = ArgumentCaptor.forClass(MutableOrderContext.class);
        verify(reports, times(2)).fillOrderStatus(order.capture(), eq("MS2"), any());
        assertThat(order.getAllValues()).extracting(MutableOrderContext::orderId).containsExactlyInAnyOrder(1L, 2L);
        verify(oe, times(2)).sendExecutionReport(any(), any(OeExecReportView.class));
    }

    @Test
    @DisplayName("instrument discovery answers in order and stops at a fragment not sent; a failure is not thrown")
    void instrumentDiscoveryAnswersInOrder() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 120L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        deliver(acceptor, s, "35=x|320=SL0|559=4|", 'x');
        assertThat(lastBusinessReject().text().toString()).as("no discovery wired")
                .isEqualTo("Unsupported message type");

        InstrumentDiscovery discovery = mock(InstrumentDiscovery.class);
        acceptor.setInstrumentDiscovery(discovery);
        SecurityListEncoder first = new SecurityListEncoder();
        SecurityListEncoder second = new SecurityListEncoder();
        when(discovery.securityList(any())).thenReturn(List.of(first, second));
        when(s.trySend(any(Encoder.class))).thenReturn(-1L);
        deliver(acceptor, s, "35=x|320=SL1|559=4|", 'x');
        verify(s, times(1)).trySend(first);
        verify(s, never()).trySend(second);

        when(discovery.securityDefinition(any())).thenThrow(new IllegalStateException("bad request"));
        deliver(acceptor, s, "35=c|320=SD1|321=0|55=AAPL|", 'c');
        SecurityDefinitionEncoder definition = new SecurityDefinitionEncoder();
        org.mockito.Mockito.doReturn(definition).when(discovery).securityDefinition(any());
        when(s.trySend(any(Encoder.class))).thenReturn(10L);
        deliver(acceptor, s, "35=c|320=SD2|321=0|55=AAPL|", 'c');
        verify(s).trySend(definition);
    }

    @Test
    @DisplayName("a command is stamped with its participant id, and one matching cannot take is refused")
    void aCommandIsStampedAndOneMatchingCannotTakeIsRefused() {
        ParticipantIdAllocator participants = mock(ParticipantIdAllocator.class);
        when(participants.allocateOrGet(TARGET)).thenReturn(55);
        ArtioMarketAcceptor acceptor = new ArtioMarketAcceptor(registry, new InMemoryInstrumentService(), store,
                dispatcher, rfq, dropCopy, cod, translator, reports, new PendingCancelAllRegistry(), null,
                new FeatureSetHolder(allFeatures()), Map.of(), mock(Transport.class), null, true,
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null, participants, oe);
        Session s = session(TARGET, 130L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        StampedCommand cmd = new StampedCommand(1, 77L);
        when(translator.translateNewOrder(any(), anyInt(), anyInt(), anyInt(), anyLong(), anyInt(), any(),
                anyInt(), any(), any())).thenReturn(cmd);
        when(dispatcher.dispatch(eq(cmd), anyLong())).thenReturn(false);

        deliver(acceptor, s, "35=D|11=C9|55=AAPL|54=1|38=1|40=2|44=1|", 'D');

        assertThat(cmd.participantId).isEqualTo(55);
        ArgumentCaptor<OeExecReportView> report = ArgumentCaptor.forClass(OeExecReportView.class);
        verify(oe).sendExecutionReport(any(), report.capture());
        assertThat(report.getValue().text().toString()).isEqualTo(MatchingDispatchFailureHandler.VENUE_BUSY_TEXT);
        assertThat(report.getValue().clOrdId().toString()).isEqualTo("C9");
    }

    // ------------------------------------------------------------- mass cancel

    @Test
    @DisplayName("a mass cancel of everything reports the count first, then cancels each order")
    void aMassCancelOfEverythingReportsTheCountFirst() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 140L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        seed(2L, "O2", 2, "MSFT");
        massCancel("M1", '7', null, null);
        when(dispatcher.dispatch(any(), anyLong())).thenReturn(true, false);

        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');

        OeMassCancelReportView report = lastMassCancelReport(s);
        assertThat(report.totalAffectedOrders()).isEqualTo(2);
        assertThat(report.massCancelResponse()).isEqualTo('7');
        assertThat(report.hasText()).isFalse();
        verify(translator, times(2)).buildCancel(eq(1), anyInt(), anyLong());
    }

    @Test
    @DisplayName("a mass cancel of one security cancels only its orders; an unknown one or another scope nothing")
    void aMassCancelOfOneSecurityCancelsOnlyItsOrders() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 150L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        seed(2L, "O2", 2, "MSFT");

        massCancel("M2", '1', "AAPL", 1);
        deliver(acceptor, s, "35=q|11=M2|530=1|55=AAPL|", 'q');
        assertThat(lastMassCancelReport(s).totalAffectedOrders()).isEqualTo(1);
        verify(translator).buildCancel(1, 1, 1L);

        massCancel("M3", '1', "ZZZZ", null);
        deliver(acceptor, s, "35=q|11=M3|530=1|55=ZZZZ|", 'q');
        assertThat(lastMassCancelReport(s).massCancelRejectReason().toString()).as("T-0487: an unknown one")
                .isEqualTo("1");
        massCancel("M4", '3', null, null);
        deliver(acceptor, s, "35=q|11=M4|530=3|", 'q');
        assertThat(lastMassCancelReport(s).massCancelRejectReason().toString()).as("an unsupported type")
                .isEqualTo("0");
        verify(oe, times(3)).sendMassCancelReport(any(), any());
        verify(s, never()).trySend(any(Encoder.class));
        verify(translator, times(1)).buildCancel(anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("under CONFIRMED the count follows the last cancel confirmed, once, and the timeout is cancelled")
    void underConfirmedTheCountFollowsTheLastConfirmation() {
        ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> timeout = mock(ScheduledFuture.class);
        org.mockito.Mockito.<ScheduledFuture<?>>when(executor.schedule(any(Runnable.class), anyLong(),
                any(TimeUnit.class))).thenReturn(timeout);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.CONFIRMED, executor, null);
        Session s = session(TARGET, 160L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        seed(2L, "O2", 2, "MSFT");
        massCancel("M6", '7', null, null);

        deliver(acceptor, s, "35=q|11=M6|530=7|", 'q');
        verify(oe, never()).sendMassCancelReport(any(), any());
        verify(s, never()).trySend(any(Encoder.class));
        acceptor.recordMassCancelConfirmation(1L);
        verify(oe, never()).sendMassCancelReport(any(), any());
        verify(s, never()).trySend(any(Encoder.class));
        acceptor.recordMassCancelConfirmation(2L);
        acceptor.recordMassCancelConfirmation(2L);

        assertThat(lastMassCancelReport(s).totalAffectedOrders()).isEqualTo(2);
        verify(oe, times(1)).sendMassCancelReport(any(), any());
        verify(s, never()).trySend(any(Encoder.class));
        verify(timeout).cancel(false);
    }

    @Test
    @DisplayName("under CONFIRMED a timeout reports a partial count with a warning; nothing to cancel, at once")
    void underConfirmedATimeoutReportsAPartialCount() {
        ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.CONFIRMED, executor, null);
        Session s = session(TARGET, 170L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        seed(2L, "O2", 2, "MSFT");
        massCancel("M7", '7', null, null);
        deliver(acceptor, s, "35=q|11=M7|530=7|", 'q');
        verify(executor).schedule(task.capture(), eq(5L), eq(TimeUnit.SECONDS));
        acceptor.recordMassCancelConfirmation(1L);

        task.getValue().run();
        task.getValue().run();

        OeMassCancelReportView report = lastMassCancelReport(s);
        assertThat(report.totalAffectedOrders()).isEqualTo(1);
        assertThat(report.text().toString()).isEqualTo("TotalAffectedOrders may be incomplete (timeout after 5s)");
        verify(oe, times(1)).sendMassCancelReport(any(), any());
        verify(s, never()).trySend(any(Encoder.class));

        store.remove(1L);
        store.remove(2L);
        massCancel("M8", '7', null, null);
        deliver(acceptor, s, "35=q|11=M8|530=7|", 'q');
        assertThat(lastMassCancelReport(s).totalAffectedOrders()).as("nothing to cancel").isZero();
    }

    @Test
    @DisplayName("a confirmation after the requester has gone sends nothing, and DISPATCHED ignores confirmations")
    void aConfirmationAfterTheRequesterHasGoneSendsNothing() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.CONFIRMED, null, null);
        Session s = session(TARGET, 180L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        massCancel("M9", '7', null, null);
        deliver(acceptor, s, "35=q|11=M9|530=7|", 'q');
        acceptor.onDisconnect(1, s, DisconnectReason.LOGOUT);

        java.io.PrintStream standardError = System.err;
        java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        try {
            System.setErr(new java.io.PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8));
            acceptor.recordMassCancelConfirmation(1L);
        } finally {
            System.setErr(standardError);
        }
        verify(oe, never()).sendMassCancelReport(any(), any());
        verify(s, never()).trySend(any(Encoder.class));
        assertThat(captured.toString(java.nio.charset.StandardCharsets.UTF_8)).contains(
                "Mass cancel ClOrdID=M9: the requester's session 1 has gone; its report is not sent");

        ArtioMarketAcceptor dispatched = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        dispatched.recordMassCancelConfirmation(1L);
        assertThat(dispatched.massCancelSemantics()).isEqualTo(MassCancelTotalAffectedSemantics.DISPATCHED);
    }

    @Test
    @DisplayName("Feature 042 RTX-4: under CONFIRMED another protocol's mass cancel report goes to the sink it "
            + "asked through, also once its connection has ended (the sink stores it offline)")
    void anotherProtocolsDeferredReport() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.CONFIRMED, null, null);
        SessionRegistry.SessionInfo info = new SessionRegistry.SessionInfo("VENUE", "FIXP1", 7,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true);
        OrderEntrySessions.Registration registration = acceptor.orderEntrySessions().register(info,
                "FIXP:VENUE->FIXP1", mock(ThrottleHost.class));
        int id = registration.sessionId();
        assertThat(id).as("the seeded order's session").isEqualTo(1);
        seed(1L, "O1", 1, "AAPL");
        OrderEntrySink fixp = mock(OrderEntrySink.class);
        OrderEntryOrigin origin = new OrderEntryOrigin(id, 7, "FIXP1", fixp);
        when(translator.massCancel(any())).thenReturn(allOrders("M1", null));
        when(translator.buildCancel(anyInt(), anyInt(), anyLong()))
                .thenAnswer(call -> new StampedCommand(call.getArgument(0), call.getArgument(2)));

        acceptor.orderEntryCore().massCancel(mock(OeMassCancelView.class), origin, mock(RejectSink.class));
        verify(fixp, never()).massCancelReport(any(), anyInt(), anyLong());
        acceptor.recordMassCancelConfirmation(1L);

        ArgumentCaptor<OeMassCancelReportView> report = ArgumentCaptor.forClass(OeMassCancelReportView.class);
        verify(fixp).massCancelReport(report.capture(), eq(OrderEntrySink.NO_SHARD), eq(OrderEntrySink.NO_POSITION));
        assertThat(report.getValue().clOrdId().toString()).isEqualTo("M1");
        assertThat(report.getValue().totalAffectedOrders()).isEqualTo(1);

        // the connection ends before the last confirmation: the report still goes to the session's sink
        store.remove(1L);
        seed(2L, "O2", 1, "AAPL");
        when(translator.massCancel(any())).thenReturn(allOrders("M2", null));
        acceptor.orderEntryCore().massCancel(mock(OeMassCancelView.class), origin, mock(RejectSink.class));
        acceptor.orderEntrySessions().disconnected(registration);
        acceptor.recordMassCancelConfirmation(2L);
        verify(fixp, times(2)).massCancelReport(any(), anyInt(), anyLong());
    }

    // ------------------------------------------------------------ resent orders

    @Test
    @DisplayName("an order request sent again whose ClOrdID is known is not taken twice, and any other is taken")
    void anOrderRequestSentAgainIsNotTakenTwice() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 190L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "C1", 1, "AAPL");

        deliver(acceptor, s, "35=D|43=Y|11=C1|", 'D');
        verify(translator, never()).translateNewOrder(any(), anyInt(), anyInt(), anyInt(), anyLong(), anyInt(),
                any(), anyInt(), any(), any());

        deliver(acceptor, s, "35=D|43=Y|11=C4|", 'D');
        deliver(acceptor, s, "35=F|43=Y|11=C5|41=C4|", 'F');
        deliver(acceptor, s, "35=D|43=Y|", 'D');
        verify(translator, times(2)).translateNewOrder(any(), anyInt(), anyInt(), anyInt(), anyLong(), anyInt(),
                any(), anyInt(), any(), any());
        verify(translator).translateCancel(any(), anyInt(), anyInt(), eq(1), any(), any(), any());
    }

    @Test
    @DisplayName("a resent order request whose ClOrdID is not known is taken as new")
    void aResentOrderRequestWithAnUnknownClOrdIdIsTakenAsNew() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 191L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);

        deliver(acceptor, s, "35=G|43=Y|11=C6|41=C5|", 'G');

        verify(translator).translateCancelReplace(any(), anyInt(), anyInt(), eq(1), eq(7), eq(TARGET), eq(0), any(),
                any());
    }

    // ---------------------------------------------------------------- throttle

    @Test
    @DisplayName("the venue's logout of a throttled session rejects each queued message, naming it, first")
    void theVenuesLogoutRejectsEachQueuedMessage() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setSessionCapacity(1);
        venue.setSessionRefillPerSecond(0);
        venue.setAction(RateLimitAction.QUEUE);
        SessionRateLimitContextFactory limits = new SessionRateLimitContextFactory(venue,
                new RateLimitChecker(MessageWeightTable.allOnes(), venue), SessionRateLimitOverrides.none(), 60,
                false, SessionRateLimitContextFactory.ExtensionDefaults.STANDARD);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, limits);
        Session s = session(TARGET, 200L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        when(translator.translateNewOrder(any(), anyInt(), anyInt(), anyInt(), anyLong(), anyInt(), any(),
                anyInt(), any(), any())).thenAnswer(call -> {
                    limits.checker().check("D", call.getArgument(8));
                    return null;
                });

        deliver(acceptor, s, "35=D|11=C1|55=AAPL|54=1|", 'D');   // the bucket's token
        deliver(acceptor, s, "35=D|11=C2|55=AAPL|54=1|", 'D');   // queued
        deliver(acceptor, s, "35=F|11=X1|41=UNKNOWN|55=AAPL|54=1|", 'F');
        deliver(acceptor, s, "35=G|11=X2|41=O1|55=AAPL|54=1|", 'G');
        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');
        deliver(acceptor, s, "35=q|530=7|", 'q');
        deliver(acceptor, s, "35=q|", 'q');             // T-0487: no type, so no report can be written
        deliver(acceptor, s, "35=R|131=QR1|", 'R');
        deliver(acceptor, s, "35=S|117=QT1|131=QR9|", 'S');
        deliver(acceptor, s, "35=Z|117=QT2|", 'Z');
        deliver(acceptor, s, "35=AJ|693=RESP1|", 'A' | ((long) 'J' << 8));

        assertThat(acceptor.disconnectSession(SENDER, TARGET, "removed")).isTrue();
        verify(s, never()).logoutAndDisconnect();
        acceptor.throttleDutyCycle();

        ArgumentCaptor<OeExecReportView> order = ArgumentCaptor.forClass(OeExecReportView.class);
        verify(oe).sendExecutionReport(any(), order.capture());
        assertThat(order.getValue().clOrdId().toString()).isEqualTo("C2");
        ArgumentCaptor<com.soliscode.market.api.fixoe.spi.OeCancelRejectView> cancels =
                ArgumentCaptor.forClass(com.soliscode.market.api.fixoe.spi.OeCancelRejectView.class);
        verify(oe, times(2)).sendOrderCancelReject(any(), cancels.capture());
        assertThat(cancels.getAllValues()).extracting(r -> r.origClOrdId().toString())
                .containsExactly("UNKNOWN", "O1");
        assertThat(cancels.getAllValues().get(1).orderId().toString()).as("the order named is known").isEqualTo("1");
        ArgumentCaptor<OeMassCancelReportView> sent = ArgumentCaptor.forClass(OeMassCancelReportView.class);
        verify(oe, times(2)).sendMassCancelReport(eq(s), sent.capture());
        OeMassCancelReportView massCancel = sent.getAllValues().get(0);
        assertThat(massCancel.massCancelResponse()).as("rejected").isEqualTo('0');
        assertThat(massCancel.clOrdId().toString()).isEqualTo("M1");
        OeMassCancelReportView bare = sent.getAllValues().get(1);
        assertThat(bare.clOrdId().toString()).as("it has none").isEmpty();
        assertThat(bare.massActionReportId().toString()).isNotEqualTo(massCancel.massActionReportId().toString());
        ArgumentCaptor<OeRejectView> others = ArgumentCaptor.forClass(OeRejectView.class);
        verify(oe, times(5)).sendBusinessReject(any(), others.capture());
        assertThat(others.getAllValues()).extracting(r -> r.refMsgType() + ":" + r.refId())
                .containsExactly("q:", "R:QR1", "S:QT1", "Z:QT2", "AJ:RESP1");
        verify(s, atLeastOnce()).logoutAndDisconnect();
    }

    @Test
    @DisplayName("T-0376: an SP2 session with the extension: its limits at logon, ThrottleInst, 380=10, the warning, "
            + "UserRequest, a released order marked, and a runtime change")
    void anSp2SessionWithTheThrottleExtension() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setSessionCapacity(1);
        venue.setSessionRefillPerSecond(0);
        venue.setAction(RateLimitAction.QUEUE);
        venue.setWarningThresholdPct(90.0);
        SessionRateLimitContextFactory limits = new SessionRateLimitContextFactory(venue,
                new RateLimitChecker(MessageWeightTable.allOnes(), venue), SessionRateLimitOverrides.none(), 60,
                false, new SessionRateLimitContextFactory.ExtensionDefaults(true, true));
        when(oe.dialects()).thenReturn(OeSessionDialects.single(new Fix50Sp2OeStandardPlugin()));
        List<String> notes = new ArrayList<>(); // the views are reused: what each was when it was sent
        when(oe.sendUserNotification(any(), any())).thenAnswer(inv -> {
            OeUserNotificationView n = inv.getArgument(1);
            notes.add(n.userStatus() + (n.throttle() != null ? "+group" : ""));
            return 1L;
        });
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, limits);
        Session s = session(TARGET, 300L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        when(translator.translateNewOrder(any(), anyInt(), anyInt(), anyInt(), anyLong(), anyInt(), any(),
                anyInt(), any(), any())).thenAnswer(call -> {
                    limits.checker().check("D", call.getArgument(8));
                    return null;
                });

        deliver(acceptor, s, "34=2|35=D|11=C1|55=AAPL|54=1|", 'D');           // the bucket's token; the warning
        deliver(acceptor, s, "34=3|35=D|11=C2|55=AAPL|54=1|1685=0|", 'D');    // rejected on request
        deliver(acceptor, s, "34=4|35=D|11=C3|55=AAPL|54=1|1685=1|", 'D');    // queued
        deliver(acceptor, s, "34=5|35=BE|923=U1|924=5|553=" + TARGET + "|", 'B' | ((long) 'E' << 8));
        deliver(acceptor, s, "34=6|35=D|55=AAPL|54=1|", 'D');                 // queued, with no ClOrdID
        deliver(acceptor, s, "34=7|35=R|131=QR1|", 'R');                     // queued: not an order request

        assertThat(notes).containsExactly("1+group", "6+group");
        OeRejectView reject = lastBusinessReject();
        assertThat(reject.businessRejectReason()).isEqualTo(ThrottleHost.REJECT_THROTTLED_ON_REQUEST);
        assertThat(reject.refMsgType() + ":" + reject.refId()).isEqualTo("D:C2");
        verify(oe).sendUserResponse(eq(s), argThat(r -> r.userStatus() == 1 && r.throttle() != null));

        venue.setEnabled(false);
        acceptor.throttleDutyCycle();
        assertThat(released.take(300L, "C3")).as("released, its answer marked")
                .isEqualTo(SessionRateLimitContext.THROTTLE_INST_QUEUE);
        assertThat(released.isEmpty()).as("only an order request with a ClOrdID is marked").isTrue();
        LockSupport.parkNanos(150_000_000L);
        acceptor.throttleDutyCycle();
        assertThat(notes).as("switched off: no group").containsExactly("1+group", "6+group", "9");
    }

    @Test
    @DisplayName("a mass cancel the throttle stops is not carried out")
    void aMassCancelTheThrottleStopsIsNotCarriedOut() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setSessionCapacity(1);
        venue.setSessionRefillPerSecond(0);
        venue.setAction(RateLimitAction.REJECT);
        SessionRateLimitContextFactory limits = new SessionRateLimitContextFactory(venue,
                new RateLimitChecker(MessageWeightTable.allOnes(), venue), SessionRateLimitOverrides.none(), 60,
                false, SessionRateLimitContextFactory.ExtensionDefaults.STANDARD);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, limits);
        Session s = session(TARGET, 210L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        massCancel("M1", '7', null, null);

        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');   // the bucket's token
        deliver(acceptor, s, "35=q|11=M2|530=7|", 'q');   // over the limit: rejected

        verify(translator, times(1)).buildCancel(anyInt(), anyInt(), anyLong());
        OeMassCancelReportView last = lastMassCancelReport(s);
        assertThat(last.massCancelResponse()).as("the second is rejected").isEqualTo('0');
    }

    @Test
    @DisplayName("T-0182: a mass cancel refused for its problem is counted by the throttle and cancels nothing")
    void aMassCancelRefusedForItsProblemIsCountedByTheThrottle() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, oneMessage());
        Session s = session(TARGET, 211L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        seed(1L, "O1", 1, "AAPL");
        massCancel("M1", '7', null, null);
        when(translator.translateMassCancelRequest(any(), anyInt(), anyInt(), any())).thenReturn(
                allOrders("M1", new OeRequestProblem(OeRequestProblem.Kind.UNSUPPORTED_FIELD, "MarketID", 1301,
                        null)));
        when(translator.dialect()).thenReturn(new Fix50Sp2OeStandardPlugin());

        deliver(acceptor, s, "35=q|11=M1|530=7|1301=X|", 'q');   // refused, with the bucket's token
        assertThat(lastMassCancelReport(s).text().toString()).isEqualTo("Unsupported on FIX 5.0 SP2: MarketID (1301)");
        deliver(acceptor, s, "35=q|11=M2|530=7|1301=X|", 'q');   // over the limit

        OeMassCancelReportView last = lastMassCancelReport(s);
        assertThat(last.clOrdId().toString()).isEqualTo("M2");
        assertThat(last.text().toString()).as("the throttle's").startsWith("Rate limit exceeded");
        verify(oe, times(2)).sendMassCancelReport(any(), any());
        verify(translator, never()).buildCancel(anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("T-0182: a throttled mass cancel with no type to report is a 35=j with 380=4, any other a 35=r")
    void aThrottledMassCancelWithNoTypeToReportIsABusinessReject() {
        List<OeRequestProblem> problems = new ArrayList<>();
        for (final OeRequestProblem.Kind kind : OeRequestProblem.Kind.values()) {
            problems.add(kind == OeRequestProblem.Kind.MALFORMED_FIELD ? OeRequestProblem.malformedField()
                    : new OeRequestProblem(kind, "MassCancelRequestType", 530, "17"));
        }
        problems.add(new OeRequestProblem(OeRequestProblem.Kind.REPEATED_FIELD, "Symbol", 55, null));
        for (final OeRequestProblem problem : problems) {
            OeRequestProblem.Kind kind = problem.kind();
            org.mockito.Mockito.clearInvocations(oe);
            OeFixFormatPlugin dialect = dialectFinding(problem);
            OeSessionDialects dialects = OeSessionDialects.single(dialect);
            when(oe.dialects()).thenReturn(dialects);
            ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, oneMessage());
            Session s = session(TARGET, 212L + problems.indexOf(problem), SessionState.ACTIVE);
            acceptor.onSessionStart(s);
            massCancel("M1", '7', null, null);
            deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
            deliver(acceptor, s, "35=q|11=M2|530=17|", 'q');   // over the limit

            boolean noReport = kind == OeRequestProblem.Kind.MISSING_FIELD
                    || kind == OeRequestProblem.Kind.INVALID_VALUE
                    || kind == OeRequestProblem.Kind.REPEATED_FIELD && problem.tag() == 530;
            verify(oe, times(noReport ? 1 : 2)).sendMassCancelReport(any(), any());
            verify(oe, times(noReport ? 1 : 0)).sendBusinessReject(any(), any());
            if (noReport) {
                OeRejectView reject = lastBusinessReject();
                assertThat(reject.businessRejectReason()).as("%s", kind).isEqualTo(4);
                assertThat(reject.refMsgType() + ":" + reject.refId()).isEqualTo("q:M2");
                assertThat(reject.text().toString()).startsWith("Rate limit exceeded");
            } else {
                assertThat(lastMassCancelReport(s).massCancelResponse()).as("%s", kind).isEqualTo('0');
            }
        }
    }

    @Test
    @DisplayName("T-0487: a throttled FIX 4.4 mass cancel is answered with the ClOrdID and type its dialect reads, "
            + "past a malformed field, and no type is made up")
    void aThrottledMassCancelIsAnsweredFromItsDialect() {
        OeSessionDialects dialects = OeSessionDialects.single(new Fix44OeStandardPlugin());
        when(oe.dialects()).thenReturn(dialects);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, oneMessage());
        Session s = session(TARGET, 290L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        massCancel("M1", '7', null, null);
        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
        org.mockito.Mockito.clearInvocations(oe);

        deliver(acceptor, s, "35=q|junk|11=M2|x=1|530=1|55=AAPL|", 'q');
        OeMassCancelReportView report = lastMassCancelReport(s);
        assertThat(report.clOrdId() + " " + report.massCancelRequestType() + report.massCancelResponse() + " "
                + report.massCancelRejectReason()).isEqualTo("M2 10 99");
        assertThat(report.text().toString()).startsWith("Rate limit exceeded");

        List<String> noType = List.of("35=q|junk|11=M3|", "35=q|11=M4|530=|", "35=q|junk|11=M5|530=75|");
        for (int i = 0; i < noType.size(); i++) {
            deliver(acceptor, s, noType.get(i), 'q');
            OeRejectView reject = lastBusinessReject();
            assertThat(reject.refMsgType() + ":" + reject.refId() + " " + reject.businessRejectReason())
                    .as(noType.get(i)).isEqualTo("q:M" + (i + 3) + " 4");
            assertThat(reject.text().toString()).startsWith("Rate limit exceeded");
        }
        verify(oe, times(1)).sendMassCancelReport(any(), any());
        verify(oe, times(3)).sendBusinessReject(any(), any());
    }

    @Test
    @DisplayName("T-0487: a throttled mass cancel its dialect cannot decode, or whose view fails, is a 35=j with the "
            + "scan's ClOrdID")
    void aThrottledMassCancelThatCannotBeDecoded() {
        OeFixFormatPlugin failing = dialectFinding(OeRequestProblem.malformedField());
        when(failing.decodeApplicationMessage(eq((long) 'q'), any(), anyInt(), anyInt(), any()))
                .thenReturn(false).thenThrow(new IllegalStateException("a plugin's fault"));
        OeSessionDialects dialects = OeSessionDialects.single(failing);
        when(oe.dialects()).thenReturn(dialects);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, oneMessage());
        Session s = session(TARGET, 291L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        massCancel("M1", '7', null, null);
        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
        for (final String id : List.of("M2", "M3")) {
            deliver(acceptor, s, "35=q|11=" + id + "|530=7|", 'q');
            assertThat(lastBusinessReject().refId() + " " + lastBusinessReject().businessRejectReason())
                    .isEqualTo(id + " 4");
        }
        verify(oe, times(1)).sendMassCancelReport(any(), any());
    }

    @Test
    @DisplayName("T-0487: a throttled mass cancel whose view has no type object, a plugin's fault, is a 35=j with "
            + "the ClOrdID the view gave")
    void aThrottledMassCancelWhoseViewHasNoTypeObject() {
        OeSessionDialects dialects = OeSessionDialects.single(dialectWithNoTypeObject("OWN-2"));
        when(oe.dialects()).thenReturn(dialects);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, oneMessage());
        Session s = session(TARGET, 292L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        massCancel("M1", '7', null, null);
        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
        deliver(acceptor, s, "35=q|11=M2|530=7|", 'q');

        assertThat(lastBusinessReject().refId() + " " + lastBusinessReject().businessRejectReason())
                .isEqualTo("OWN-2 4");
        verify(oe, times(1)).sendBusinessReject(any(), any());
        verify(oe, times(1)).sendMassCancelReport(any(), any());
    }

    @Test
    @DisplayName("T-0487: a throttled mass cancel whose view has no ClOrdID object, a plugin's fault, is a 35=j with "
            + "the scan's ClOrdID")
    void aThrottledMassCancelWhoseViewHasNoClOrdIdObject() {
        OeMassCancelView view = mock(OeMassCancelView.class); // its ClOrdID is null
        when(view.massCancelRequestType()).thenReturn(OeMassCancelRequestType.of("7"));
        OeSessionDialects dialects = OeSessionDialects.single(dialectGiving(view));
        when(oe.dialects()).thenReturn(dialects);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, oneMessage());
        Session s = session(TARGET, 300L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        massCancel("M1", '7', null, null);
        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
        deliver(acceptor, s, "35=q|11=M2|530=7|", 'q');

        assertThat(lastBusinessReject().refId() + " " + lastBusinessReject().businessRejectReason())
                .isEqualTo("M2 4");
        verify(oe, times(1)).sendBusinessReject(any(), any());
        verify(oe, times(1)).sendMassCancelReport(any(), any());
    }

    @Test
    @DisplayName("T-0487: queued mass cancels whose views have no type object expire, each answered once, and do not "
            + "block the queue")
    void expiredMassCancelsWhoseViewsHaveNoTypeObject() {
        OeSessionDialects dialects = OeSessionDialects.single(dialectWithNoTypeObject("OWN-2", "OWN-3"));
        when(oe.dialects()).thenReturn(dialects);
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null,
                oneMessage(venue, RateLimitAction.QUEUE));
        Session s = session(TARGET, 293L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        massCancel("M1", '7', null, null);
        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
        deliver(acceptor, s, "35=q|11=M2|530=7|", 'q');    // queued
        deliver(acceptor, s, "35=q|11=M3|530=7|", 'q');    // queued
        verify(oe, never()).sendBusinessReject(any(), any());

        expireWhatIsQueued(venue);
        acceptor.throttleDutyCycle();
        acceptor.throttleDutyCycle();

        ArgumentCaptor<OeRejectView> sent = ArgumentCaptor.forClass(OeRejectView.class);
        verify(oe, times(2)).sendBusinessReject(any(), sent.capture());
        assertThat(sent.getAllValues()).extracting(r -> r.refId() + " " + r.businessRejectReason())
                .containsExactly("OWN-2 4", "OWN-3 4");
        verify(oe, times(1)).sendMassCancelReport(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("T-0487: a queued FIX 4.4 mass cancel that expires, or is queued at a venue logout, is answered with "
            + "what its dialect reads, and no type is made up")
    void aQueuedMassCancelIsAnsweredFromItsDialect(final boolean expires) {
        OeSessionDialects dialects = OeSessionDialects.single(new Fix44OeStandardPlugin());
        when(oe.dialects()).thenReturn(dialects);
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null,
                oneMessage(venue, RateLimitAction.QUEUE));
        Session s = session(TARGET, expires ? 294L : 295L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        massCancel("M1", '7', null, null);
        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
        org.mockito.Mockito.clearInvocations(oe);
        for (final String queued : List.of("35=q|junk|11=M2|x=1|530=1|55=AAPL|", "35=q|junk|11=M3|",
                "35=q|11=M4|530=75|")) {
            deliver(acceptor, s, queued, 'q');
        }
        verify(oe, never()).sendMassCancelReport(any(), any());
        verify(oe, never()).sendBusinessReject(any(), any());

        if (expires) {
            expireWhatIsQueued(venue);
        } else {
            assertThat(acceptor.disconnectSession(SENDER, TARGET, "removed")).isTrue();
        }
        acceptor.throttleDutyCycle();
        acceptor.throttleDutyCycle();

        OeMassCancelReportView report = lastMassCancelReport(s);
        assertThat(report.clOrdId() + " " + report.massCancelRequestType() + report.massCancelResponse() + " "
                + report.massCancelRejectReason()).isEqualTo("M2 10 99");
        verify(oe, times(1)).sendMassCancelReport(any(), any());
        ArgumentCaptor<OeRejectView> sent = ArgumentCaptor.forClass(OeRejectView.class);
        verify(oe, times(2)).sendBusinessReject(any(), sent.capture());
        assertThat(sent.getAllValues()).extracting(r -> r.refId() + " " + r.businessRejectReason())
                .containsExactly("M3 4", "M4 4");
        verify(translator, never()).buildCancel(anyInt(), anyInt(), anyLong());
    }

    @ParameterizedTest
    @EnumSource(value = RateLimitAction.class, names = {"REJECT", "QUEUE", "DROP"})
    @DisplayName("T-0487: a mass cancel that cannot be decoded takes the last token and is answered; the next has the "
            + "throttle's action, and is not answered as a failure")
    void aMassCancelThatCannotBeDecodedIsCounted(final RateLimitAction action) {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null,
                oneMessage(RateLimitSettings.withDefaults(true), action));
        Session s = session(TARGET, 296L + action.ordinal(), SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        when(translator.translateMassCancelRequest(any(), anyInt(), anyInt(), any())).thenAnswer(call ->
                MassCancelRequestDescriptor.failed(String.valueOf(call.<CharSequence>getArgument(3)),
                        OeMassCancelRequestType.MISSING));

        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
        assertThat(lastBusinessReject().refId() + " " + lastBusinessReject().businessRejectReason() + " "
                + lastBusinessReject().text()).isEqualTo("M1 0 Internal error");
        org.mockito.Mockito.clearInvocations(oe);
        deliver(acceptor, s, "35=q|11=M2|530=7|", 'q');
        acceptor.throttleDutyCycle();

        verify(oe, never()).sendBusinessReject(any(), any());
        if (action == RateLimitAction.REJECT) {
            OeMassCancelReportView report = lastMassCancelReport(s);
            assertThat(report.clOrdId().toString()).isEqualTo("M2");
            assertThat(report.text().toString()).startsWith("Rate limit exceeded");
        } else {
            verify(oe, never()).sendMassCancelReport(any(), any());
        }
    }

    @Test
    @DisplayName("T-0487: a throttled FIX mass cancel whose type is a NUL byte is not answered with type 7")
    void aThrottledMassCancelsNulTypeIsNotMadeUp() {
        OeSessionDialects dialects = OeSessionDialects.single(new Fix44OeStandardPlugin());
        when(oe.dialects()).thenReturn(dialects);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, oneMessage());
        Session s = session(TARGET, 299L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        massCancel("M1", '7', null, null);
        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
        deliver(acceptor, s, "35=q|11=M2|530=" + (char) 0 + "|", 'q');

        OeMassCancelReportView report = lastMassCancelReport(s);
        assertThat(report.clOrdId() + " " + (int) report.massCancelRequestType()).isEqualTo("M2 0");
    }

    @ParameterizedTest
    @ValueSource(ints = {65, 1024, 1025})
    @DisplayName("T-0487: a throttled FIX mass cancel's answer has the whole ClOrdID, up to 1,024 characters: a 35=r, "
            + "a 35=j, and one its dialect cannot decode")
    void aThrottledMassCancelsAnswerHasTheWholeClOrdId(final int length) {
        String id = "M".repeat(length);
        String expected = "M".repeat(Math.min(length, 1024));
        OeFixFormatPlugin undecodable = dialectFinding(OeRequestProblem.malformedField());
        when(undecodable.decodeApplicationMessage(eq((long) 'q'), any(), anyInt(), anyInt(), any())).thenReturn(false);
        for (final OeFixFormatPlugin dialect : List.of(new Fix44OeStandardPlugin(), undecodable)) {
            org.mockito.Mockito.clearInvocations(oe);
            OeSessionDialects dialects = OeSessionDialects.single(dialect);
            when(oe.dialects()).thenReturn(dialects);
            ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, oneMessage());
            Session s = session(TARGET, (dialect == undecodable ? 20_000L : 10_000L) + length, SessionState.ACTIVE);
            acceptor.onSessionStart(s);
            massCancel("M1", '7', null, null);
            deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
            if (dialect != undecodable) {
                deliver(acceptor, s, "35=q|11=" + id + "|530=7|", 'q');
                assertThat(lastMassCancelReport(s).clOrdId().toString()).isEqualTo(expected);
            }
            deliver(acceptor, s, "35=q|11=" + id + "|", 'q');
            assertThat(lastBusinessReject().refId().toString()).isEqualTo(expected);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("T-0487: a throttled mass cancel whose view fails is a 35=j with the ClOrdID the view gave, and the "
            + "scan's only until it gave one, also when decoding then fails, and through the plugins' proxy")
    void aThrottledMassCancelWhoseViewFailsKeepsTheClOrdIdItGave(final boolean proxied) {
        String hidden = "35=q|junk|11=M2|530=7|"; // FIX 4.4's scan stops before its ClOrdID
        String scanned = "35=q|11=SCANNED|530=7|";
        IllegalStateException fault = new IllegalStateException("a plugin's fault");

        answeredWith("OWN", proxied, hidden, dialectWithNoTypeObject("OWN"));
        answeredWith("OWN", proxied, scanned, dialectWithNoTypeObject("OWN"));
        answeredWith("", proxied, scanned, dialectWithNoTypeObject(""));
        answeredWith("O".repeat(1024), proxied, scanned, dialectWithNoTypeObject("O".repeat(1025)));

        OeMassCancelView noProblem = mock(OeMassCancelView.class);
        when(noProblem.clOrdId()).thenReturn("OWN");
        when(noProblem.massCancelRequestType()).thenReturn(OeMassCancelRequestType.of("7"));
        when(noProblem.problem()).thenThrow(fault);
        answeredWith("OWN", proxied, hidden, dialectGiving(noProblem));

        OeMassCancelView noId = mock(OeMassCancelView.class);
        when(noId.clOrdId()).thenThrow(fault);
        answeredWith("SCANNED", proxied, scanned, dialectGiving(noId));
        answeredWith("SCANNED", proxied, scanned, dialectGiving(mock(OeMassCancelView.class))); // its ID is null

        OeMassCancelView whole = mock(OeMassCancelView.class);
        when(whole.clOrdId()).thenReturn("OWN");
        when(whole.massCancelRequestType()).thenReturn(OeMassCancelRequestType.of("7"));
        OeFixFormatPlugin failsAfter = dialectGiving(whole);
        when(failsAfter.decodeApplicationMessage(eq((long) 'q'), any(), anyInt(), anyInt(), any())).thenAnswer(call -> {
            call.<OeRequestSink>getArgument(4).onMassCancel(whole);
            throw fault;
        });
        answeredWith("OWN", proxied, scanned, failsAfter);
        answeredWith("OWN", proxied, hidden, failsAfter);
    }

    private void answeredWith(final String clOrdId, final boolean proxied, final String message,
            final OeFixFormatPlugin dialect) {
        org.mockito.Mockito.clearInvocations(oe);
        OeSessionDialects dialects = OeSessionDialects.single(proxied ? new SafeOePluginProxy(dialect) : dialect);
        when(oe.dialects()).thenReturn(dialects);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, oneMessage());
        Session s = session(TARGET, ++nextSession, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        massCancel("M1", '7', null, null);
        deliver(acceptor, s, "35=q|11=M1|530=7|", 'q');    // the bucket's token
        deliver(acceptor, s, message, 'q');

        assertThat(lastBusinessReject().refId() + " " + lastBusinessReject().businessRejectReason())
                .isEqualTo(clOrdId + " 4");
        verify(oe, times(1)).sendBusinessReject(any(), any());
        verify(oe, times(1)).sendMassCancelReport(any(), any()); // M1's
    }

    // ------------------------------------------- T-0543: what the log entries carry

    @Test
    @DisplayName("T-0543: a logon sends the session's logon entry: its number, the number of its Logon and the CompID "
            + "that its orders' client blocks carry")
    void aLogonSendsTheSessionsLogonEntry() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 300L, SessionState.ACTIVE);
        when(s.lastReceivedMsgSeqNum()).thenReturn(1);

        acceptor.onSessionStart(s);

        ArgumentCaptor<Integer> number = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<CharSequence> compId = ArgumentCaptor.forClass(CharSequence.class);
        verify(dispatcher).dispatchSession(eq(true), number.capture(), compId.capture(), eq(1L));
        assertThat(compId.getValue().toString()).isEqualTo(TARGET);

        deliver(acceptor, s, "35=D|34=2|11=C1|55=AAPL|54=1|38=1|40=2|44=1|", 'D');

        ArgumentCaptor<String> blockSender = ArgumentCaptor.forClass(String.class);
        verify(translator).translateNewOrder(any(), anyInt(), anyInt(), eq(number.getValue()), anyLong(), anyInt(),
                blockSender.capture(), anyInt(), any(), any());
        assertThat(blockSender.getValue()).as("the translator puts it in the order's client block as senderCompId")
                .isEqualTo(compId.getValue().toString());
        verify(dispatcher, never()).dispatchSession(eq(false), anyInt(), any(), anyLong());
    }

    @Test
    @DisplayName("T-0543: a disconnect sends the session's logoff entry before the cancel on disconnect's CancelAll")
    void aDisconnectSendsTheLogoffEntryBeforeTheCancelAll() {
        CancelOnDisconnectHandler cancelling = new CancelOnDisconnectHandler(registry, store, dispatcher,
                new PendingCancelAllRegistry(), sessionId -> new SessionDispatcherTest.StubMatchingCommand(
                        CommandType.CANCEL_ALL.wireValue(), 0, sessionId, 0));
        ArtioMarketAcceptor acceptor = new ArtioMarketAcceptor(registry, new InMemoryInstrumentService(), store,
                dispatcher, rfq, dropCopy, cancelling, translator, reports, new PendingCancelAllRegistry(), null,
                new FeatureSetHolder(allFeatures()), Map.of(), mock(Transport.class), null, true,
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null, null, oe);
        Session s = session(TARGET, 310L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        ArgumentCaptor<Integer> number = ArgumentCaptor.forClass(Integer.class);
        verify(dispatcher).dispatchSession(eq(true), number.capture(), eq(TARGET), eq(0L));
        int session = number.getValue();
        store.put(new MutableOrderContext(new OrderContext(1L, "O1", 1, session, 0, 0, 0, 10_000L, 100L, 0L, 0L, 0,
                7, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null, TARGET));

        acceptor.onDisconnect(1, s, DisconnectReason.REMOTE_DISCONNECT);

        InOrder order = inOrder(dispatcher);
        order.verify(dispatcher).dispatchSession(true, session, TARGET, 0L);
        order.verify(dispatcher).dispatchSession(false, session, TARGET, 0L);
        ArgumentCaptor<MatchingCommand> cancelAll = ArgumentCaptor.forClass(MatchingCommand.class);
        order.verify(dispatcher).dispatch(cancelAll.capture());
        assertThat(cancelAll.getValue().commandType()).isEqualTo(CommandType.CANCEL_ALL.wireValue());
        assertThat(cancelAll.getValue().sessionId()).isEqualTo(session);
        verify(dispatcher, times(1)).dispatchSession(eq(false), anyInt(), any(), anyLong());
    }

    @Test
    @DisplayName("T-0543: a displaced session's disconnect still sends its logoff entry, and no cancel on disconnect")
    void aDisplacedSessionsDisconnectStillSendsItsLogoffEntry() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session first = session(TARGET, 320L, SessionState.ACTIVE);
        acceptor.onSessionStart(first);
        ArgumentCaptor<Integer> number = ArgumentCaptor.forClass(Integer.class);
        verify(dispatcher).dispatchSession(eq(true), number.capture(), eq(TARGET), eq(0L));
        acceptor.markDisplacement(KEY);

        acceptor.onDisconnect(1, first, DisconnectReason.LOGOUT);

        verify(dispatcher).dispatchSession(false, number.getValue(), TARGET, 0L);
        verify(cod, never()).onDisconnect(anyInt(), any(), any());
    }

    @Test
    @DisplayName("T-0543: a session acquired offline has no logon entry until its participant logs on: then one, "
            + "with its Logon's sequence number, and none at the sequence-reset re-fire")
    void aSessionAcquiredOfflineHasItsLogonEntryAtItsParticipantsLogon() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session away = session(TARGET, 360L, SessionState.DISCONNECTED);

        acceptor.onSessionAcquired(away, mock(SessionAcquiredInfo.class));

        assertThat(acceptor.sessionFor(KEY)).as("registered").isSameAs(away);
        verify(dispatcher, never()).dispatchSession(anyBoolean(), anyInt(), any(), anyLong());

        Session back = session(TARGET, 360L, SessionState.ACTIVE);
        when(back.lastReceivedMsgSeqNum()).thenReturn(5);
        acceptor.onSessionStart(back);

        ArgumentCaptor<Integer> number = ArgumentCaptor.forClass(Integer.class);
        verify(dispatcher, times(1).description("with the number of the participant's Logon"))
                .dispatchSession(eq(true), number.capture(), eq(TARGET), eq(5L));
        assertThat(acceptor.idToSessionMap().get(number.getValue())).as("the session's own number").isSameAs(back);

        acceptor.onSessionStart(back);
        verify(dispatcher, times(1)).dispatchSession(eq(true), anyInt(), any(), anyLong());

        acceptor.onDisconnect(1, back, DisconnectReason.REMOTE_DISCONNECT);
        InOrder order = inOrder(dispatcher, cod);
        order.verify(dispatcher).dispatchSession(false, number.getValue(), TARGET, 0L);
        order.verify(cod).onDisconnect(number.getValue(), SENDER, TARGET);
        verify(dispatcher, times(2)).dispatchSession(anyBoolean(), anyInt(), any(), anyLong());
    }

    @Test
    @DisplayName("T-0543: a session acquired offline whose participant never logged on sends no logoff entry at its "
            + "disconnect, and its cancel on disconnect still runs")
    void aSessionThatNeverLoggedOnSendsNoLogoffEntry() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session away = session(TARGET, 370L, SessionState.DISCONNECTED);
        acceptor.onSessionAcquired(away, mock(SessionAcquiredInfo.class));
        acceptor.onSessionStart(away); // the re-fire while its participant is still away

        acceptor.onDisconnect(1, away, DisconnectReason.REMOTE_DISCONNECT);

        verify(dispatcher, never()).dispatchSession(anyBoolean(), anyInt(), any(), anyLong());
        verify(cod).onDisconnect(anyInt(), eq(SENDER), eq(TARGET));
    }

    @Test
    @DisplayName("T-0543: a logon's re-fire sends no second logon entry, and a second disconnect no second logoff")
    void aLogonsReFireSendsNoSecondLogonEntry() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 380L, SessionState.ACTIVE);

        acceptor.onSessionAcquired(s, mock(SessionAcquiredInfo.class));
        acceptor.onSessionStart(s);
        acceptor.onDisconnect(1, s, DisconnectReason.REMOTE_DISCONNECT);
        acceptor.onDisconnect(1, s, DisconnectReason.REMOTE_DISCONNECT);

        verify(dispatcher, times(1)).dispatchSession(eq(true), anyInt(), eq(TARGET), anyLong());
        verify(dispatcher, times(1)).dispatchSession(eq(false), anyInt(), eq(TARGET), anyLong());
    }

    @Test
    @DisplayName("T-0543: a drop-copy session's logon and disconnect send no entry: it enters no orders")
    void aDropCopySessionSendsNoEntry() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session dc = session("DC1", 330L, SessionState.ACTIVE);

        acceptor.onSessionStart(dc);
        acceptor.onDisconnect(1, dc, DisconnectReason.LOGOUT);

        verify(dispatcher, never()).dispatchSession(anyBoolean(), anyInt(), any(), anyLong());
    }

    @Test
    @DisplayName("T-0543: a FIX message's MsgSeqNum goes with the command that it makes: a new order, a cancel and a "
            + "replace; a message with none carries 0, not the last one's")
    void aFixMessagesMsgSeqNumGoesWithItsCommand() {
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, null);
        Session s = session(TARGET, 340L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        StampedCommand order = new StampedCommand(1, 71L);
        StampedCommand cancel = new StampedCommand(1, 72L);
        StampedCommand replace = new StampedCommand(1, 73L);
        when(translator.translateNewOrder(any(), anyInt(), anyInt(), anyInt(), anyLong(), anyInt(), any(),
                anyInt(), any(), any())).thenReturn(order);
        when(translator.translateCancel(any(), anyInt(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(cancel);
        when(translator.translateCancelReplace(any(), anyInt(), anyInt(), anyInt(), anyInt(), any(), anyInt(),
                any(), any())).thenReturn(replace);

        deliver(acceptor, s, "35=D|34=17|11=C1|55=AAPL|54=1|38=1|40=2|44=1|", 'D');
        deliver(acceptor, s, "35=F|34=18|11=X1|41=C1|55=AAPL|54=1|", 'F');
        deliver(acceptor, s, "35=G|34=19|11=X2|41=C1|55=AAPL|54=1|38=2|40=2|44=1|", 'G');

        InOrder sent = inOrder(dispatcher);
        sent.verify(dispatcher).dispatch(order, 17L);
        sent.verify(dispatcher).dispatch(cancel, 18L);
        sent.verify(dispatcher).dispatch(replace, 19L);

        deliver(acceptor, s, "35=F|11=X3|41=C1|55=AAPL|54=1|", 'F');
        sent.verify(dispatcher).dispatch(cancel, 0L);
        verify(dispatcher, times(4)).dispatch(any(), anyLong());
    }

    @Test
    @DisplayName("T-0543: a message released from the throttle's queue carries its own MsgSeqNum, not that of the "
            + "message that arrived last")
    void aReleasedMessageCarriesItsOwnMsgSeqNum() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        SessionRateLimitContextFactory limits = oneMessage(venue, RateLimitAction.QUEUE);
        ArtioMarketAcceptor acceptor = acceptor(MassCancelTotalAffectedSemantics.DISPATCHED, null, limits);
        Session s = session(TARGET, 350L, SessionState.ACTIVE);
        acceptor.onSessionStart(s);
        List<SessionRateLimitContext> state = new ArrayList<>();
        when(translator.translateNewOrder(any(), anyInt(), anyInt(), anyInt(), anyLong(), anyInt(), any(),
                anyInt(), any(), any())).thenAnswer(call -> {
                    SessionRateLimitContext ctx = call.getArgument(8);
                    state.add(ctx);
                    long orderId = call.getArgument(4);
                    return limits.checker().check("D", ctx) == null ? new StampedCommand(1, orderId) : null;
                });

        deliver(acceptor, s, "35=D|34=21|11=C1|55=AAPL|54=1|", 'D');   // the bucket's token
        deliver(acceptor, s, "35=D|34=22|11=C2|55=AAPL|54=1|", 'D');   // stopped at step 11: queued
        deliver(acceptor, s, "35=D|34=23|11=C3|55=AAPL|54=1|", 'D');   // queued behind it
        ArgumentCaptor<Long> sequences = ArgumentCaptor.forClass(Long.class);
        verify(dispatcher, times(1)).dispatch(any(), sequences.capture());
        assertThat(sequences.getAllValues()).containsExactly(21L);

        state.get(0).tokenBucket().reset();
        acceptor.throttleDutyCycle();
        sequences = ArgumentCaptor.forClass(Long.class);
        verify(dispatcher, times(2)).dispatch(any(), sequences.capture());
        assertThat(sequences.getAllValues()).as("22 is released after 23 arrived").containsExactly(21L, 22L);

        state.get(0).tokenBucket().reset();
        acceptor.throttleDutyCycle();
        sequences = ArgumentCaptor.forClass(Long.class);
        verify(dispatcher, times(3)).dispatch(any(), sequences.capture());
        assertThat(sequences.getAllValues()).containsExactly(21L, 22L, 23L);
    }

    // ----------------------------------------------------------------- helpers

    /// A throttle that passes one message and rejects the rest.
    private static SessionRateLimitContextFactory oneMessage() {
        return oneMessage(RateLimitSettings.withDefaults(true), RateLimitAction.REJECT);
    }

    /// Lets what is queued expire. The wait is long until then, so that nothing expires while a test
    /// is still queuing, however slow the machine is.
    private static void expireWhatIsQueued(final RateLimitSettings venue) {
        venue.setQueueMaxWaitMillis(1);
        java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(5));
    }

    /// A throttle that passes one message, and takes an action on the rest. What it queues waits for a
    /// minute ([#expireWhatIsQueued]).
    private static SessionRateLimitContextFactory oneMessage(final RateLimitSettings venue,
            final RateLimitAction action) {
        venue.setSessionCapacity(1);
        venue.setSessionRefillPerSecond(0);
        venue.setAction(action);
        venue.setQueueMaxWaitMillis(60_000);
        return new SessionRateLimitContextFactory(venue, new RateLimitChecker(MessageWeightTable.allOnes(), venue),
                SessionRateLimitOverrides.none(), 60, false,
                SessionRateLimitContextFactory.ExtensionDefaults.STANDARD);
    }

    /// FIX 4.4's dialect, finding a problem in every mass cancel.
    private static OeFixFormatPlugin dialectFinding(final OeRequestProblem problem) {
        OeMassCancelView view = mock(OeMassCancelView.class);
        when(view.clOrdId()).thenReturn("M2");
        when(view.massCancelRequestType()).thenReturn(OeMassCancelRequestType.of("7"));
        when(view.problem()).thenReturn(problem);
        return dialectGiving(view);
    }

    /// FIX 4.4's dialect, with a fault: each mass cancel's view gives `null` for its type.
    private static OeFixFormatPlugin dialectWithNoTypeObject(final String clOrdId, final String... next) {
        OeMassCancelView view = mock(OeMassCancelView.class);
        when(view.clOrdId()).thenReturn(clOrdId, next);
        return dialectGiving(view);
    }

    /// FIX 4.4's dialect, giving the same view of every mass cancel.
    private static OeFixFormatPlugin dialectGiving(final OeMassCancelView view) {
        OeFixFormatPlugin standard = new Fix44OeStandardPlugin();
        OeFixFormatPlugin dialect = mock(OeFixFormatPlugin.class);
        when(dialect.manifest()).thenReturn(standard.manifest());
        when(dialect.capabilities()).thenReturn(standard.capabilities());
        when(dialect.decodeApplicationMessage(eq((long) 'q'), any(), anyInt(), anyInt(), any())).thenAnswer(call -> {
            call.<OeRequestSink>getArgument(4).onMassCancel(view);
            return true;
        });
        return dialect;
    }

    private ArtioMarketAcceptor acceptor(final MassCancelTotalAffectedSemantics semantics,
            final @Nullable ScheduledExecutorService executor, final @Nullable SessionRateLimitContextFactory limits) {
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent> matching = mock(Transport.class);
        return new ArtioMarketAcceptor(registry, new InMemoryInstrumentService(), store, dispatcher, rfq, dropCopy,
                cod, translator, reports, new PendingCancelAllRegistry(), null, new FeatureSetHolder(allFeatures()),
                Map.of(), matching, limits, true, semantics, 5, executor, null, oe);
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

    private static MassCancelRequestDescriptor allOrders(final String clOrdId,
            final @Nullable OeRequestProblem problem) {
        return MassCancelRequestDescriptor.unnamed(clOrdId, OeMassCancelRequestType.of("7"), OeMassCancelSide.ABSENT,
                problem);
    }

    private void massCancel(final String clOrdId, final char scope, final @Nullable String symbol,
            final @Nullable Integer instrumentId) {
        when(translator.translateMassCancelRequest(any(), anyInt(), anyInt(), any())).thenReturn(
                new MassCancelRequestDescriptor(clOrdId, OeMassCancelRequestType.of(String.valueOf(scope)),
                        OeMassCancelSide.ABSENT, symbol == null ? MassCancelInstrument.NONE
                                : instrumentId == null ? MassCancelInstrument.UNKNOWN : MassCancelInstrument.KNOWN,
                        symbol, instrumentId, "", null, false));
        when(translator.buildCancel(anyInt(), anyInt(), anyLong()))
                .thenAnswer(call -> new StampedCommand(call.getArgument(0), call.getArgument(2)));
    }

    private void seed(final long orderId, final String clOrdId, final int instrumentId, final String symbol) {
        store.put(new MutableOrderContext(new OrderContext(orderId, clOrdId, instrumentId, 1, 0, 0, 0, 10_000L,
                100L, 0L, 0L, 0, 7, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), symbol, null));
    }

    private MutableRfqCommand lastRfq(final int commandType) {
        ArgumentCaptor<RfqCommand> sent = ArgumentCaptor.forClass(RfqCommand.class);
        verify(rfq, atLeastOnce()).send(sent.capture());
        RfqCommand last = null;
        for (final RfqCommand c : sent.getAllValues()) {
            if (c.commandType() == commandType) {
                last = c;
            }
        }
        return (MutableRfqCommand) Objects.requireNonNull(last);
    }

    private OeRejectView lastBusinessReject() {
        ArgumentCaptor<OeRejectView> reject = ArgumentCaptor.forClass(OeRejectView.class);
        verify(oe, atLeastOnce()).sendBusinessReject(any(), reject.capture());
        return reject.getValue();
    }

    /// The last `35=r`, through the session's dialect; each one sent so far has an id of its own.
    private OeMassCancelReportView lastMassCancelReport(final Session s) {
        ArgumentCaptor<OeMassCancelReportView> sent = ArgumentCaptor.forClass(OeMassCancelReportView.class);
        verify(oe, atLeastOnce()).sendMassCancelReport(eq(s), sent.capture());
        assertThat(sent.getAllValues()).extracting(r -> r.massActionReportId().toString())
                .allMatch(id -> id.matches("[0-9a-f]{1,16}-[0-9]+")).doesNotHaveDuplicates();
        return sent.getValue();
    }

    @SuppressWarnings("unchecked")
    private static Reply<SessionReplyStatus> executingReply() {
        Reply<SessionReplyStatus> reply = mock(Reply.class);
        when(reply.isExecuting()).thenReturn(true);
        return reply;
    }

    private static void deliver(final ArtioMarketAcceptor acceptor, final Session session, final String body,
            final long messageType) {
        String fix = ("8=FIX.4.4|9=5|49=" + session.compositeKey().remoteCompId() + "|56=" + SENDER + "|" + body
                + "10=000|").replace('|', '\u0001');
        byte[] bytes = fix.getBytes(StandardCharsets.US_ASCII);
        DirectBuffer buffer = new UnsafeBuffer(bytes);
        acceptor.onMessage(buffer, 0, bytes.length, 1, session, 0, messageType, 0L, 0L, null);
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
        return session;
    }

    /// A matching command that takes a participant id.
    private static final class StampedCommand implements MatchingCommand, ParticipantIdWriter {
        private final int sid;
        private final long ordId;
        private int participantId;

        StampedCommand(final int sidArg, final long ordIdArg) {
            this.sid = sidArg;
            this.ordId = ordIdArg;
        }

        @Override public void setParticipantId(final int id) { participantId = id; }
        @Override public int commandType()          { return 1; }
        @Override public int sessionId()            { return sid; }
        @Override public int instrumentId()         { return 1; }
        @Override public long orderId()             { return ordId; }
        @Override public int side()                 { return 0; }
        @Override public int orderType()            { return 0; }
        @Override public int accountId()            { return 0; }
        @Override public int firmId()               { return 0; }
        @Override public long price()               { return 0; }
        @Override public long stopPrice()           { return 0; }
        @Override public long quantity()            { return 0; }
        @Override public long displayQuantity()     { return 0; }
        @Override public long minQuantity()         { return 0; }
        @Override public long receiptTimestampNs()  { return 0; }
        @Override public String clOrdId()           { return ""; }
    }
}
