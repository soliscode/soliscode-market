package com.soliscode.market.session;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.fixoe.OeOutboundSender;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Verifies [ArtioMarketAcceptor]'s session lifecycle and state
/// tracking with mocked Artio [Session] callbacks. Exercises
/// onSessionStart / onDisconnect plus the recovery + quiescence +
/// displacement gates.
@Tag("unit")
class ArtioMarketAcceptorTest {

    private static final String SENDER = "MARKET";
    private static final String TARGET = "CLIENT1";
    private static final String COMPOSITE_KEY = "FIX.4.4:MARKET->CLIENT1";

    private ArtioMarketAcceptor acceptor;
    private SessionRegistry sessionRegistry;
    private PendingCancelAllRegistry pendingCancelAllRegistry;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                SENDER, TARGET, /* firmId */ 7, SessionRegistry.SessionType.ORDER_ENTRY,
                /* allowedInstrumentIds */ Set.of(), /* cancelOnDisconnect */ true));

        InstrumentService instrumentService = new InMemoryInstrumentService();
        pendingCancelAllRegistry = new PendingCancelAllRegistry();
        Transport<com.soliscode.market.api.MatchingCommand, com.soliscode.market.api.MatchingEvent>
                defaultTransport = mock(Transport.class);

        acceptor = new ArtioMarketAcceptor(
                sessionRegistry, instrumentService,
                mock(OrderContextStore.class),
                mock(SessionDispatcher.class),
                mock(Transport.class),
                mock(DropCopyDispatcher.class),
                mock(CancelOnDisconnectHandler.class),
                mock(ArtioFixTranslator.class),
                mock(ArtioExecutionReportBuilder.class),
                pendingCancelAllRegistry,
                /* orderIdAllocator */ null,
                new FeatureSetHolder(MarketFeatureSet.empty()),
                Map.of(),
                defaultTransport,
                /* rateLimitContextFactory */ null,
                /* topologyA */ true,
                /* dealerCompIdToId */ Map.of(),
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null,
                /* participantIdAllocator */ null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
    }

    @Test
    void compositeKey_static_buildsStringProjection() {
        Session session = mockSession(SENDER, TARGET, 100L);
        assertThat(ArtioMarketAcceptor.compositeKey(session)).isEqualTo(COMPOSITE_KEY);
    }

    @Test
    void loggedInSessionIds_emptyBeforeAnyLogon() {
        assertThat(acceptor.loggedInSessionIds()).isEmpty();
        assertThat(acceptor.idToSessionMap()).isEmpty();
    }

    @Test
    void onSessionStart_registersOrderEntrySession() {
        Session session = mockSession(SENDER, TARGET, 100L);

        acceptor.onSessionStart(session);

        assertThat(acceptor.loggedInSessionIds()).containsExactly(COMPOSITE_KEY);
        assertThat(acceptor.idToSessionMap()).hasSize(1);
    }

    @Test
    void onSessionStart_skipsUnknownParticipant() {
        Session session = mockSession(SENDER, "ROGUE", 101L);

        acceptor.onSessionStart(session);

        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    @Test
    void onSessionStart_dropCopySession_doesNotRegisterAsOrderEntry() {
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                SENDER, "DC1", /* firmId */ 7, SessionRegistry.SessionType.DROP_COPY,
                Set.of(), /* cancelOnDisconnect */ false));
        Session session = mockSession(SENDER, "DC1", 102L);

        acceptor.onSessionStart(session);

        // DC sessions don't land in the order-entry tracking maps.
        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    @Test
    void onSessionStart_blockedByRecoveryGate() {
        Session session = mockSession(SENDER, TARGET, 103L);
        ArtioMarketAcceptor acceptorWithoutTopologyA = new ArtioMarketAcceptor(
                sessionRegistry, new InMemoryInstrumentService(),
                mock(OrderContextStore.class), mock(SessionDispatcher.class),
                mock(Transport.class), mock(DropCopyDispatcher.class),
                mock(CancelOnDisconnectHandler.class),
                mock(ArtioFixTranslator.class), mock(ArtioExecutionReportBuilder.class),
                pendingCancelAllRegistry, /* orderIdAllocator */ null, new FeatureSetHolder(MarketFeatureSet.empty()),
                Map.of(), mock(Transport.class), null,
                /* topologyA */ false, Map.of(),
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null,
                /* participantIdAllocator */ null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));

        acceptorWithoutTopologyA.onSessionStart(session);

        assertThat(acceptorWithoutTopologyA.loggedInSessionIds()).isEmpty();
    }

    @Test
    void onSessionStart_blockedByQuiescenceGate() {
        acceptor.setQuiescenceWaiting(true);
        Session session = mockSession(SENDER, TARGET, 104L);

        acceptor.onSessionStart(session);

        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    /// T-0236 (F-009 Rule P-20): no logon while orders overdue at recovery are being expired.
    @Test
    void onSessionStart_blockedWhileOverdueGoodTillDateOrdersAreBeingExpired() {
        java.util.concurrent.atomic.AtomicBoolean pending = new java.util.concurrent.atomic.AtomicBoolean(true);
        acceptor.setOverdueExpiryHold(pending::get);

        acceptor.onSessionStart(mockSession(SENDER, TARGET, 106L));
        assertThat(acceptor.loggedInSessionIds()).isEmpty();

        pending.set(false);
        acceptor.onSessionStart(mockSession(SENDER, TARGET, 107L));
        assertThat(acceptor.loggedInSessionIds()).as("taken once the expiries are confirmed").hasSize(1);
    }

    @Test
    void onSessionStart_blockedByPendingCancelAll() {
        pendingCancelAllRegistry.register(/* sessionId */ 42, SENDER, TARGET, /* affectedOrders */ 0);
        Session session = mockSession(SENDER, TARGET, 105L);

        acceptor.onSessionStart(session);

        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    @Test
    void onDisconnect_unregistersSession() {
        Session session = mockSession(SENDER, TARGET, 106L);
        acceptor.onSessionStart(session);
        assertThat(acceptor.loggedInSessionIds()).isNotEmpty();

        acceptor.onDisconnect(0, session, DisconnectReason.LOGOUT);

        assertThat(acceptor.loggedInSessionIds()).isEmpty();
        assertThat(acceptor.idToSessionMap()).isEmpty();
    }

    @Test
    void onDisconnect_unknownSession_isIdempotent() {
        Session session = mockSession(SENDER, TARGET, 107L);
        // No prior onSessionStart — onDisconnect should not throw.
        acceptor.onDisconnect(0, session, DisconnectReason.REMOTE_DISCONNECT);
        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    @Test
    void markDisplacement_recordsCompositeKey() {
        Session session = mockSession(SENDER, TARGET, 108L);
        acceptor.onSessionStart(session);

        acceptor.markDisplacement(COMPOSITE_KEY);
        acceptor.onDisconnect(0, session, DisconnectReason.LOGOUT);

        // Displacement flag should have been drained by onDisconnect — the
        // session is gone either way; the difference is whether
        // cancel-on-disconnect ran (currently logged-not-invoked in slice 3).
        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    @Test
    void setRecoveryComplete_flipsBoolean() {
        // Construct an acceptor with recovery NOT complete.
        ArtioMarketAcceptor blocked = new ArtioMarketAcceptor(
                sessionRegistry, new InMemoryInstrumentService(),
                mock(OrderContextStore.class), mock(SessionDispatcher.class),
                mock(Transport.class), mock(DropCopyDispatcher.class),
                mock(CancelOnDisconnectHandler.class),
                mock(ArtioFixTranslator.class), mock(ArtioExecutionReportBuilder.class),
                pendingCancelAllRegistry, /* orderIdAllocator */ null, new FeatureSetHolder(MarketFeatureSet.empty()),
                Map.of(), mock(Transport.class), null,
                /* topologyA */ false, Map.of(),
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null,
                /* participantIdAllocator */ null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        Session session = mockSession(SENDER, TARGET, 109L);
        blocked.onSessionStart(session);
        assertThat(blocked.loggedInSessionIds()).isEmpty();

        blocked.setRecoveryComplete();
        blocked.onSessionStart(session);
        assertThat(blocked.loggedInSessionIds()).containsExactly(COMPOSITE_KEY);
    }

    /// Mocks an Artio [Session] with a [CompositeKey] for `(sender,
    /// target)` and the given Artio `Session.id()`.
    private static Session mockSession(final String sender, final String target, final long sessionId) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn(sender);
        when(key.remoteCompId()).thenReturn(target);

        Session session = mock(Session.class);
        when(session.compositeKey()).thenReturn(key);
        when(session.id()).thenReturn(sessionId);
        // logoutAndDisconnect returns long position; tests don't read it.
        when(session.logoutAndDisconnect()).thenReturn(0L);
        when(session.logoutAndDisconnect(any())).thenReturn(0L);
        return session;
    }
}
