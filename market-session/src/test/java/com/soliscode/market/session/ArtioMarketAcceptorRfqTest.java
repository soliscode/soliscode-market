/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// T-0303 (Feature 011 Rules DC-1 to DC-3): what the order-entry acceptor tells the RFQ engine when a
/// session logs on or goes down, and the logon gate it keeps while a dealer's quotes are withdrawn.
@Tag("unit")
class ArtioMarketAcceptorRfqTest {

    private static final String SENDER = "MARKET";
    private static final String DEALER = "DEALER1";
    private static final String COMPOSITE_KEY = "FIX.4.4:MARKET->DEALER1";

    private final List<RfqCommand> sent = new ArrayList<>();
    private boolean refuse;
    private SessionRegistry sessionRegistry;
    private RfqLogonGate gate;
    private ArtioMarketAcceptor acceptor;
    private final CancelOnDisconnectHandler cancelOnDisconnect = mock(CancelOnDisconnectHandler.class);

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        sessionRegistry = new SessionRegistry();
        register(true);
        Transport<RfqCommand, RfqEvent> rfqTransport = new Transport<>() {
            @Override public boolean send(final RfqCommand command) {
                if (refuse) {
                    return false;
                }
                sent.add(command);
                return true;
            }
            @Override public @Nullable RfqEvent poll() { return null; }
            @Override public int drain(final Consumer<RfqEvent> handler, final int limit) { return 0; }
            @Override public void close() { }
        };
        acceptor = new ArtioMarketAcceptor(
                sessionRegistry, new InMemoryInstrumentService(),
                mock(OrderContextStore.class),
                mock(SessionDispatcher.class),
                rfqTransport,
                mock(DropCopyService.class),
                cancelOnDisconnect,
                translatorMock(),
                mock(ArtioExecutionReportBuilder.class),
                new PendingCancelAllRegistry(),
                null,
                new FeatureSetHolder(MarketFeatureSet.empty()),
                Map.of(),
                mock(Transport.class),
                null,
                true,
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null,
                null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        gate = new RfqLogonGate();
        acceptor.setRfqLogonGate(gate);
    }

    private void register(final boolean rfqCancelOnDisconnect) {
        register(rfqCancelOnDisconnect, RfqRole.BOTH);
    }

    private void register(final boolean rfqCancelOnDisconnect, final RfqRole role) {
        sessionRegistry.register(new SessionRegistry.SessionInfo(SENDER, DEALER, 7,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true, role, rfqCancelOnDisconnect));
    }

    @Test
    @DisplayName("a dealers logon is refused while its quotes are being withdrawn")
    void aDealersLogonIsRefusedWhileItsQuotesAreBeingWithdrawn() {
        gate.withdrawing(DEALER);

        acceptor.onSessionStart(mockSession(100L));
        assertThat(acceptor.loggedInSessionIds()).as("refused").isEmpty();

        gate.withdrawn(DEALER);
        acceptor.onSessionStart(mockSession(101L));
        assertThat(acceptor.loggedInSessionIds()).containsExactly(COMPOSITE_KEY);
        assertThat(sent).singleElement().satisfies(c -> {
            assertThat(c.commandType()).as("SESSION_UP").isEqualTo(8);
            assertThat(c.compId().toString()).isEqualTo(DEALER);
        });
    }

    @Test
    @DisplayName("a session acquired offline is not a logon and the dealer is not invited")
    void aSessionAcquiredOfflineIsNotALogonAndTheDealerIsNotInvited() {
        Session offline = mockSession(99L);
        when(offline.state()).thenReturn(SessionState.DISCONNECTED);

        acceptor.onSessionStart(offline);

        assertThat(sent).as("no SESSION_UP for a dealer who is away").isEmpty();
    }

    @Test
    @DisplayName("a dealer logging on to a session registered away is invited once")
    void aDealerLoggingOnToASessionRegisteredAwayIsInvitedOnce() {
        // Artio reattaches the same session object when its participant logs on (T-0269).
        Session session = mockSession(98L);
        when(session.state()).thenReturn(SessionState.DISCONNECTED);
        acceptor.onSessionStart(session);
        assertThat(sent).isEmpty();

        when(session.state()).thenReturn(SessionState.ACTIVE);
        acceptor.onSessionStart(session);
        acceptor.onSessionStart(session);

        assertThat(sent).singleElement().satisfies(c -> {
            assertThat(c.commandType()).as("SESSION_UP").isEqualTo(8);
            assertThat(c.compId().toString()).isEqualTo(DEALER);
        });
    }

    @Test
    @DisplayName("a dealer logging on through a new session object is invited once and routed to it")
    void aDealerLoggingOnThroughANewSessionObjectIsInvitedOnceAndRoutedToIt() {
        Session away = mockSession(97L);
        when(away.state()).thenReturn(SessionState.DISCONNECTED);
        acceptor.onSessionStart(away);

        Session back = mockSession(97L);
        when(back.state()).thenReturn(SessionState.ACTIVE);
        acceptor.onSessionStart(back);

        assertThat(sent).singleElement().satisfies(c -> assertThat(c.commandType()).isEqualTo(8));
        assertThat(acceptor.idToSessionMap().get(sent.get(0).sessionId())).as("the session's route").isSameAs(back);
    }

    /// T-0342: the participant's logon on a session registered away, through a new object, is not a
    /// displacement; its next disconnect cancels its orders and withdraws its quotes (Rule DC-2).
    @Test
    @DisplayName("a session registered away replaced by a new object at the logon is not displaced")
    void aSessionRegisteredAwayReplacedByANewObjectAtTheLogonIsNotDisplaced() {
        Session away = mockSession(96L);
        when(away.state()).thenReturn(SessionState.DISCONNECTED);
        acceptor.onSessionStart(away);
        Session back = mockSession(96L);
        when(back.state()).thenReturn(SessionState.ACTIVE);
        acceptor.onSessionStart(back);
        acceptor.quoted(DEALER);
        sent.clear();

        acceptor.onDisconnect(0, back, DisconnectReason.REMOTE_DISCONNECT);

        assertThat(sent).singleElement().satisfies(c -> {
            assertThat(c.commandType()).as("SESSION_DOWN").isEqualTo(7);
            assertThat(c.side()).as("withdraw").isEqualTo(1);
            assertThat(c.sessionId()).as("ADR 065: the session; the engine knows its participant").isPositive();
        });
        assertThat(gate.isPending(DEALER)).isTrue();
        verify(cancelOnDisconnect).onDisconnect(anyInt(), eq(SENDER), eq(DEALER));
    }

    /// T-0342: the same for a session that cannot quote: its orders are cancelled at its disconnect.
    @Test
    @DisplayName("a requester only session registered away replaced by a new object has its orders cancelled at its "
            + "disconnect")
    void aRequesterOnlySessionRegisteredAwayReplacedByANewObjectHasItsOrdersCancelledAtItsDisconnect() {
        register(true, RfqRole.REQUESTER);
        Session away = mockSession(94L);
        when(away.state()).thenReturn(SessionState.DISCONNECTED);
        acceptor.onSessionStart(away);
        Session back = mockSession(94L);
        when(back.state()).thenReturn(SessionState.ACTIVE);
        acceptor.onSessionStart(back);

        acceptor.onDisconnect(0, back, DisconnectReason.REMOTE_DISCONNECT);

        verify(cancelOnDisconnect).onDisconnect(anyInt(), eq(SENDER), eq(DEALER));
    }

    /// T-0342: a new object for a session whose participant is logged on still displaces it.
    @Test
    @DisplayName("a new object for a session logged on is still a displacement")
    void aNewObjectForASessionLoggedOnIsStillADisplacement() {
        Session first = mockSession(95L);
        acceptor.onSessionStart(first);
        Session second = mockSession(95L);
        acceptor.onSessionStart(second);
        acceptor.quoted(DEALER);
        sent.clear();

        acceptor.onDisconnect(0, second, DisconnectReason.REMOTE_DISCONNECT);

        assertThat(sent).singleElement().satisfies(c -> assertThat(c.side()).as("no withdrawal").isZero());
        verifyNoInteractions(cancelOnDisconnect);
    }

    @Test
    @DisplayName("a dealers disconnect withdraws its quotes and shuts the gate")
    void aDealersDisconnectWithdrawsItsQuotesAndShutsTheGate() {
        Session session = mockSession(102L);
        acceptor.onSessionStart(session);
        acceptor.quoted(DEALER);
        sent.clear();

        acceptor.onDisconnect(0, session, DisconnectReason.REMOTE_DISCONNECT);

        assertThat(sent).singleElement().satisfies(c -> {
            assertThat(c.commandType()).as("SESSION_DOWN").isEqualTo(7);
            assertThat(c.side()).as("withdraw").isEqualTo(1);
            assertThat(c.sessionId()).as("ADR 065: the session; the engine knows its participant").isPositive();
        });
        assertThat(gate.isPending(DEALER)).isTrue();
    }

    @Test
    @DisplayName("with cancel on disconnect off or on a relogon displacement the quotes stay")
    void withCancelOnDisconnectOffOrOnARelogonDisplacementTheQuotesStay() {
        register(false);
        Session session = mockSession(103L);
        acceptor.onSessionStart(session);
        sent.clear();
        acceptor.onDisconnect(0, session, DisconnectReason.REMOTE_DISCONNECT);
        assertThat(sent).singleElement().satisfies(c -> assertThat(c.side()).isZero());

        register(true);
        Session displaced = mockSession(104L);
        acceptor.onSessionStart(displaced);
        sent.clear();
        acceptor.markDisplacement(COMPOSITE_KEY);
        acceptor.onDisconnect(0, displaced, DisconnectReason.REMOTE_DISCONNECT);
        assertThat(sent).singleElement().satisfies(c -> assertThat(c.side()).isZero());
        assertThat(gate.isPending(DEALER)).isFalse();
    }

    /// T-0304: a session that may quote but has not has nothing to withdraw, so its next logon is
    /// not held at the gate (every session of the default RFQ role BOTH is a dealer).
    @Test
    @DisplayName("a dealer that has not quoted is not held at the gate")
    void aDealerThatHasNotQuotedIsNotHeldAtTheGate() {
        Session session = mockSession(107L);
        acceptor.onSessionStart(session);
        sent.clear();

        acceptor.onDisconnect(0, session, DisconnectReason.REMOTE_DISCONNECT);

        assertThat(sent).singleElement().satisfies(c -> assertThat(c.side()).as("withdraw").isZero());
        assertThat(gate.isPending(DEALER)).isFalse();
    }

    @Test
    @DisplayName("a removed dealer has its quotes withdrawn whatever its setting")
    void aRemovedDealerHasItsQuotesWithdrawnWhateverItsSetting() {
        register(false);
        Session session = mockSession(105L);
        acceptor.onSessionStart(session);
        acceptor.quoted(DEALER);
        sent.clear();

        assertThat(acceptor.disconnectSession(SENDER, DEALER, "removed")).isTrue();
        acceptor.onDisconnect(0, session, DisconnectReason.LOGOUT);

        assertThat(sent).singleElement().satisfies(c -> assertThat(c.side()).as("withdraw").isEqualTo(1));
    }

    @Test
    @DisplayName("ADR 065: a session down a full queue refuses is kept, offered again in order, never dropped")
    void aSessionDownTheQueueRefusesIsKept() {
        Session session = mockSession(106L);
        acceptor.onSessionStart(session);
        acceptor.quoted(DEALER);
        refuse = true;

        acceptor.onDisconnect(0, session, DisconnectReason.REMOTE_DISCONNECT);
        acceptor.onSessionStart(mockSession(108L));

        assertThat(gate.isPending(DEALER)).as("the engine will report the withdrawal").isTrue();
        assertThat(acceptor.rfqSessionCommands().keptNow()).isEqualTo(1).as("the logon refused at the gate");
        refuse = false;
        assertThat(acceptor.rfqSessionCommands().flush()).isTrue();
        assertThat(sent).extracting(RfqCommand::commandType).containsExactly(8, 7);
    }

    @Test
    @DisplayName("ADR 065: a session's logon carries its CompID, its firm and whether it deals")
    void aLogonCarriesTheParticipantsFacts() {
        acceptor.onSessionStart(mockSession(109L));
        assertThat(sent).singleElement().satisfies(c -> {
            assertThat(c.commandType()).isEqualTo(8);
            assertThat(c.compId().toString()).isEqualTo(DEALER);
            assertThat(c.firmId()).isEqualTo(7);
            assertThat(c.firmDeals()).isTrue();
            assertThat(c.accountId()).isZero();
        });
    }

    @Test
    @DisplayName("ADR 065: a requester-only session logs on to RFQ too, as no dealer")
    void aRequesterOnlySessionLogsOnAsNoDealer() {
        register(true, RfqRole.REQUESTER);
        acceptor.onSessionStart(mockSession(110L));
        assertThat(sent).singleElement().satisfies(c -> {
            assertThat(c.commandType()).isEqualTo(8);
            assertThat(c.firmDeals()).isFalse();
        });
    }

    private static Session mockSession(final long sessionId) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn(SENDER);
        when(key.remoteCompId()).thenReturn(DEALER);
        Session session = mock(Session.class);
        when(session.compositeKey()).thenReturn(key);
        when(session.beginString()).thenReturn("FIX.4.4");
        when(session.id()).thenReturn(sessionId);
        when(session.logoutAndDisconnect()).thenReturn(0L);
        when(session.logoutAndDisconnect(any())).thenReturn(0L);
        return session;
    }

    /// T-0363, ADR 065: a translator mock with an RFQ id store, whose session's sent ids the acceptor forgets at
    /// each disconnect.
    private static ArtioFixTranslator translatorMock() {
        ArtioFixTranslator translator = MockTranslators.translator();
        org.mockito.Mockito.when(translator.rfqIds()).thenReturn(new RfqIds(16));
        return translator;
    }
}
