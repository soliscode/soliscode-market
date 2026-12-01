/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;
import java.util.Set;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.fixoe.spi.OeRejectView;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionAcquiredInfo;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.MessageStatus;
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
import static org.mockito.Mockito.verify;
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
                translatorMock(),
                mock(ArtioExecutionReportBuilder.class),
                pendingCancelAllRegistry,
                /* orderIdAllocator */ null,
                new FeatureSetHolder(MarketFeatureSet.empty()),
                Map.of(),
                defaultTransport,
                /* rateLimitContextFactory */ null,
                /* topologyA */ true,
                /* dealerCompIdToId */ new java.util.concurrent.ConcurrentHashMap<>(),
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null,
                /* participantIdAllocator */ null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
    }

    @Test
    @DisplayName("composite key static builds string projection")
    void compositeKeyStaticBuildsStringProjection() {
        Session session = mockSession(SENDER, TARGET, 100L);
        assertThat(ArtioMarketAcceptor.compositeKey(session)).isEqualTo(COMPOSITE_KEY);
    }

    @Test
    @DisplayName("logged in session ids empty before any logon")
    void loggedInSessionIdsEmptyBeforeAnyLogon() {
        assertThat(acceptor.loggedInSessionIds()).isEmpty();
        assertThat(acceptor.idToSessionMap()).isEmpty();
    }

    @Test
    @DisplayName("on session start registers order entry session")
    void onSessionStartRegistersOrderEntrySession() {
        Session session = mockSession(SENDER, TARGET, 100L);

        acceptor.onSessionStart(session);

        assertThat(acceptor.loggedInSessionIds()).containsExactly(COMPOSITE_KEY);
        // T-0304: a session that may quote (RFQ role BOTH, the default) is also reachable by its
        // dealer id, assigned at its first logon.
        assertThat(acceptor.idToSessionMap()).hasSize(2);
        assertThat(acceptor.idToSessionMap().values()).containsOnly(session);
    }

    @Test
    @DisplayName("on session start skips unknown participant")
    void onSessionStartSkipsUnknownParticipant() {
        Session session = mockSession(SENDER, "ROGUE", 101L);

        acceptor.onSessionStart(session);

        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    @Test
    @DisplayName("on session start drop copy session does not register as order entry")
    void onSessionStartDropCopySessionDoesNotRegisterAsOrderEntry() {
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                SENDER, "DC1", /* firmId */ 7, SessionRegistry.SessionType.DROP_COPY,
                Set.of(), /* cancelOnDisconnect */ false));
        Session session = mockSession(SENDER, "DC1", 102L);

        acceptor.onSessionStart(session);

        // DC sessions don't land in the order-entry tracking maps.
        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    @Test
    @DisplayName("on session start blocked by recovery gate")
    void onSessionStartBlockedByRecoveryGate() {
        Session session = mockSession(SENDER, TARGET, 103L);
        ArtioMarketAcceptor acceptorWithoutTopologyA = new ArtioMarketAcceptor(
                sessionRegistry, new InMemoryInstrumentService(),
                mock(OrderContextStore.class), mock(SessionDispatcher.class),
                mock(Transport.class), mock(DropCopyDispatcher.class),
                mock(CancelOnDisconnectHandler.class),
                translatorMock(), mock(ArtioExecutionReportBuilder.class),
                pendingCancelAllRegistry, /* orderIdAllocator */ null, new FeatureSetHolder(MarketFeatureSet.empty()),
                Map.of(), mock(Transport.class), null,
                /* topologyA */ false, new java.util.concurrent.ConcurrentHashMap<>(),
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null,
                /* participantIdAllocator */ null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));

        acceptorWithoutTopologyA.onSessionStart(session);

        assertThat(acceptorWithoutTopologyA.loggedInSessionIds()).isEmpty();
    }

    @Test
    @DisplayName("on session start blocked by quiescence gate")
    void onSessionStartBlockedByQuiescenceGate() {
        acceptor.setQuiescenceWaiting(true);
        Session session = mockSession(SENDER, TARGET, 104L);

        acceptor.onSessionStart(session);

        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    /// T-0236 (F-009 Rule P-20): no logon while orders overdue at recovery are being expired.
    @Test
    @DisplayName("on session start blocked while overdue good till date orders are being expired")
    void onSessionStartBlockedWhileOverdueGoodTillDateOrdersAreBeingExpired() {
        java.util.concurrent.atomic.AtomicBoolean pending = new java.util.concurrent.atomic.AtomicBoolean(true);
        acceptor.setOverdueExpiryHold(pending::get);

        acceptor.onSessionStart(mockSession(SENDER, TARGET, 106L));
        assertThat(acceptor.loggedInSessionIds()).isEmpty();

        pending.set(false);
        acceptor.onSessionStart(mockSession(SENDER, TARGET, 107L));
        assertThat(acceptor.loggedInSessionIds()).as("taken once the expiries are confirmed").hasSize(1);
    }

    @Test
    @DisplayName("on session start blocked by pending cancel all")
    void onSessionStartBlockedByPendingCancelAll() {
        pendingCancelAllRegistry.register(/* sessionId */ 42, SENDER, TARGET, /* affectedOrders */ 0);
        Session session = mockSession(SENDER, TARGET, 105L);

        acceptor.onSessionStart(session);

        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    @Test
    @DisplayName("on disconnect unregisters session")
    void onDisconnectUnregistersSession() {
        Session session = mockSession(SENDER, TARGET, 106L);
        acceptor.onSessionStart(session);
        assertThat(acceptor.loggedInSessionIds()).isNotEmpty();

        acceptor.onDisconnect(0, session, DisconnectReason.LOGOUT);

        assertThat(acceptor.loggedInSessionIds()).isEmpty();
        assertThat(acceptor.idToSessionMap()).isEmpty();
    }

    @Test
    @DisplayName("on disconnect unknown session is idempotent")
    void onDisconnectUnknownSessionIsIdempotent() {
        Session session = mockSession(SENDER, TARGET, 107L);
        // No prior onSessionStart — onDisconnect should not throw.
        acceptor.onDisconnect(0, session, DisconnectReason.REMOTE_DISCONNECT);
        assertThat(acceptor.loggedInSessionIds()).isEmpty();
    }

    @Test
    @DisplayName("mark displacement records composite key")
    void markDisplacementRecordsCompositeKey() {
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
    @DisplayName("set recovery complete flips boolean")
    void setRecoveryCompleteFlipsBoolean() {
        // Construct an acceptor with recovery NOT complete.
        ArtioMarketAcceptor blocked = new ArtioMarketAcceptor(
                sessionRegistry, new InMemoryInstrumentService(),
                mock(OrderContextStore.class), mock(SessionDispatcher.class),
                mock(Transport.class), mock(DropCopyDispatcher.class),
                mock(CancelOnDisconnectHandler.class),
                translatorMock(), mock(ArtioExecutionReportBuilder.class),
                pendingCancelAllRegistry, /* orderIdAllocator */ null, new FeatureSetHolder(MarketFeatureSet.empty()),
                Map.of(), mock(Transport.class), null,
                /* topologyA */ false, new java.util.concurrent.ConcurrentHashMap<>(),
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
    /// T-0261: Heartbeats and Logouts reach the handler after Artio has dealt with them. They are
    /// neither refused nor reported, on an order-entry session or a drop-copy one.
    @Test
    @DisplayName("session level messages are neither rejected nor reported on order entry or drop copy sessions")
    void sessionLevelMessagesAreNeitherRejectedNorReportedOnOrderEntryOrDropCopySessions() {
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                SENDER, "DC1", /* firmId */ 7, SessionRegistry.SessionType.DROP_COPY,
                Set.of(), /* cancelOnDisconnect */ false));
        OeOutboundSender sender = mock(OeOutboundSender.class);
        ArtioMarketAcceptor handler = acceptorSendingWith(sender);
        Session orderEntry = mockSession(SENDER, TARGET, 110L);
        Session dropCopy = mockSession(SENDER, "DC1", 111L);
        handler.onSessionStart(orderEntry);
        handler.onSessionStart(dropCopy);

        for (final char type : new char[] {'0', '1', '2', '3', '4', '5', 'A'}) {
            assertThat(ArtioMarketAcceptor.isSessionLevel(type)).as("MsgType %s", type).isTrue();
            deliver(handler, orderEntry, type);
            deliver(handler, dropCopy, type);
        }

        verify(sender, never()).sendBusinessReject(any(), any());
    }

    /// T-0261: an application message the venue does not handle is refused with a 35=j naming
    /// it, not passed over; on a drop-copy session every application message still is.
    @Test
    @DisplayName("an unsupported application message is refused with a business reject")
    void anUnsupportedApplicationMessageIsRefusedWithABusinessReject() {
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                SENDER, "DC1", /* firmId */ 7, SessionRegistry.SessionType.DROP_COPY,
                Set.of(), /* cancelOnDisconnect */ false));
        OeOutboundSender sender = mock(OeOutboundSender.class);
        ArtioMarketAcceptor handler = acceptorSendingWith(sender);
        Session orderEntry = mockSession(SENDER, TARGET, 112L);
        Session dropCopy = mockSession(SENDER, "DC1", 113L);
        handler.onSessionStart(orderEntry);
        handler.onSessionStart(dropCopy);

        deliver(handler, orderEntry, 'B');   // News: not handled by this venue
        deliver(handler, dropCopy, 'D');     // a NewOrderSingle on a drop-copy session

        ArgumentCaptor<OeRejectView> rejects = ArgumentCaptor.forClass(OeRejectView.class);
        OeSessionDialects.Dialect defaultDialect = sender.dialects().dropCopyDialect();
        verify(sender).sendBusinessReject(eq(orderEntry), rejects.capture());
        // T-0181: a drop-copy session's reject names the default dialect: its id may be an order-entry one's.
        verify(sender).sendBusinessReject(eq(dropCopy), rejects.capture(), eq(defaultDialect));
        assertThat(rejects.getAllValues()).extracting(r -> r.refMsgType().toString())
                .containsExactly("B", "D");
    }

    /// T-0237: a session held offline for its participant's reports is not a logon.
    @Test
    @DisplayName("an offline session held for its reports is not registered")
    void anOfflineSessionHeldForItsReportsIsNotRegistered() {
        FixLibrary library = mock(FixLibrary.class);
        @SuppressWarnings("unchecked")
        Reply<SessionReplyStatus> request = mock(Reply.class);
        when(request.isExecuting()).thenReturn(true);
        when(library.requestSession(anyLong(), anyInt(), anyInt(), anyLong())).thenReturn(request);
        OfflineSessions offline = new OfflineSessions(library, mock(FixEngine.class), SENDER,
                OeSessionDialects.single(new Fix44OeStandardPlugin()));
        acceptor.setOfflineSessions(offline, new SequenceResets());
        Session away = mockSession(SENDER, TARGET, 120L);
        when(away.state()).thenReturn(SessionState.DISCONNECTED);

        offline.hold(120L);
        acceptor.onSessionAcquired(away, mock(SessionAcquiredInfo.class));

        assertThat(acceptor.loggedInSessionIds()).isEmpty();
        assertThat(offline.participants()).containsExactly(TARGET);
    }

    /// T-0269 with T-0237: a session a spare takes over offline is registered, as before, so that
    /// its participant's logon finds it registered, and is not held.
    @Test
    @DisplayName("a session taken over offline is registered not held")
    void aSessionTakenOverOfflineIsRegisteredNotHeld() {
        OfflineSessions offline = new OfflineSessions(mock(FixLibrary.class), mock(FixEngine.class), SENDER,
                OeSessionDialects.single(new Fix44OeStandardPlugin()));
        acceptor.setOfflineSessions(offline, new SequenceResets());
        Session takenOver = mockSession(SENDER, TARGET, 121L);
        when(takenOver.state()).thenReturn(SessionState.DISCONNECTED);

        acceptor.onSessionAcquired(takenOver, mock(SessionAcquiredInfo.class));

        assertThat(acceptor.loggedInSessionIds()).containsExactly(COMPOSITE_KEY);
        assertThat(offline.participants()).isEmpty();
    }

    /// T-0325: a message replayed as the library takes a session (sent between the Logon reply and
    /// the hand-over) is taken on its own logged-on session.
    @Test
    @DisplayName("a replayed order is taken on its logged on session")
    void aReplayedOrderIsTakenOnItsLoggedOnSession() {
        ArtioFixTranslator translator = translatorMock();
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translator);
        Session session = mockSession(SENDER, TARGET, 130L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        handler.onSessionStart(session);

        deliverOrder(handler, session, TARGET, MessageStatus.CATCHUP_REPLAY);

        assertThat(newOrdersTranslated(translator)).isEqualTo(1);
    }

    /// T-0325: one replayed to a session handed over offline came from a client that has gone, so it
    /// is not taken (cancel-on-disconnect would never cover it).
    @Test
    @DisplayName("a replayed order on a session that has gone is not taken")
    void aReplayedOrderOnASessionThatHasGoneIsNotTaken() {
        ArtioFixTranslator translator = translatorMock();
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translator);
        Session session = mockSession(SENDER, TARGET, 131L);
        handler.onSessionStart(session);
        when(session.state()).thenReturn(SessionState.DISCONNECTED);

        deliverOrder(handler, session, TARGET, MessageStatus.CATCHUP_REPLAY);

        assertThat(newOrdersTranslated(translator)).isZero();
    }

    /// T-0325: nor is one whose SenderCompID is another participant's (Artio routes the catch-up of
    /// every offline session by one connection id).
    @Test
    @DisplayName("a replayed order from another participant is not taken")
    void aReplayedOrderFromAnotherParticipantIsNotTaken() {
        ArtioFixTranslator translator = translatorMock();
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translator);
        Session session = mockSession(SENDER, TARGET, 132L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        handler.onSessionStart(session);

        deliverOrder(handler, session, "SOMEONEELSE", MessageStatus.CATCHUP_REPLAY);
        assertThat(newOrdersTranslated(translator)).isZero();

        deliverOrder(handler, session, "SOMEONEELSE", MessageStatus.OK);
        assertThat(newOrdersTranslated(translator)).as("live messages are Artio's to check").isEqualTo(1);
    }

    /// T-0456: the last message taken on a session is recorded for the library's next hand-over:
    /// one replayed by the engine, and one that arrives in order, but not one that arrives while
    /// Artio waits for the client to fill a gap.
    @Test
    @DisplayName("the last message taken on a session is recorded, not one past a gap")
    void theLastMessageTakenOnASessionIsRecordedNotOnePastAGap() {
        ArtioFixTranslator translator = translatorMock();
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translator);
        handler.receivedSequenceNumbers().library(1);
        Session session = mockSession(SENDER, TARGET, 133L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        handler.onSessionStart(session);

        deliverOrder(handler, session, TARGET, MessageStatus.OK, 5);
        assertThat(handler.receivedSequenceNumbers().lastReceived(133L, 0)).isEqualTo(5);

        when(session.awaitingResend()).thenReturn(true);
        deliverOrder(handler, session, TARGET, MessageStatus.OK, 9);
        assertThat(handler.receivedSequenceNumbers().lastReceived(133L, 0)).as("past a gap").isEqualTo(5);
        deliverOrder(handler, session, TARGET, MessageStatus.CATCHUP_REPLAY, 7);
        assertThat(handler.receivedSequenceNumbers().lastReceived(133L, 0)).as("replayed").isEqualTo(7);
        assertThat(newOrdersTranslated(translator)).isEqualTo(3);
    }

    /// T-0456: what the order-entry library reads just after a stall is held, then taken when the
    /// engine has not announced the session again meanwhile.
    @Test
    @DisplayName("an order read after a stall is held, then taken")
    void anOrderReadAfterAStallIsHeldThenTaken() {
        ArtioFixTranslator translator = translatorMock();
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translator);
        handler.receivedSequenceNumbers().library(1);
        Session session = mockSession(SENDER, TARGET, 134L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        handler.onSessionStart(session);
        long now = System.nanoTime();
        handler.stallDutyCycle(now - 2 * LibraryStallHold.STALL_NANOS, 0L);

        deliverOrder(handler, session, TARGET, MessageStatus.OK, 5);
        deliver(handler, session, '0');
        assertThat(newOrdersTranslated(translator)).as("held").isZero();
        assertThat(handler.receivedSequenceNumbers().lastReceived(134L, 0)).as("not recorded while held")
                .isEqualTo(ReceivedSequenceNumbers.NONE);

        assertThat(handler.stallDutyCycle(now + 2 * LibraryStallHold.HOLD_NANOS, 0L)).as("a poll read them")
                .isZero();
        assertThat(handler.stallDutyCycle(now + 2 * LibraryStallHold.HOLD_NANOS + 1, 0L)).isEqualTo(1);
        assertThat(newOrdersTranslated(translator)).isEqualTo(1);
        assertThat(handler.receivedSequenceNumbers().lastReceived(134L, 0)).isEqualTo(5);
    }

    /// T-0456: a message held while Artio waited for the client to fill a gap before it is, once
    /// taken, the highest message taken, not the last: a later replay starts before the gap.
    @Test
    @DisplayName("an order held past a gap is recorded as the highest taken, not the last")
    void anOrderHeldPastAGapIsRecordedAsTheHighestTakenNotTheLast() {
        ArtioFixTranslator translator = translatorMock();
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translator);
        handler.receivedSequenceNumbers().library(1);
        Session session = mockSession(SENDER, TARGET, 139L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        handler.onSessionStart(session);
        deliverOrder(handler, session, TARGET, MessageStatus.OK, 4);
        long now = System.nanoTime();
        handler.stallDutyCycle(now - 2 * LibraryStallHold.STALL_NANOS, 0L);
        when(session.awaitingResend()).thenReturn(true);
        deliverOrder(handler, session, TARGET, MessageStatus.OK, 9);
        when(session.awaitingResend()).thenReturn(false);

        handler.stallDutyCycle(now + 2 * LibraryStallHold.HOLD_NANOS, 0L);
        handler.stallDutyCycle(now + 2 * LibraryStallHold.HOLD_NANOS + 1, 0L);
        assertThat(newOrdersTranslated(translator)).isEqualTo(2);
        assertThat(handler.receivedSequenceNumbers().lastReceived(139L, 0)).isEqualTo(4);
        assertThat(handler.receivedSequenceNumbers().highestTaken(139L, 0)).isEqualTo(9);
    }

    /// T-0456: the library ignores the engine's announcement while it reconnects; on its reconnect
    /// Artio times out the session the engine took, which counts as the announcement.
    @Test
    @DisplayName("an order held after a stall is dropped when its session times out on the reconnect")
    void anOrderHeldAfterAStallIsDroppedWhenItsSessionTimesOutOnTheReconnect() {
        ArtioFixTranslator translator = translatorMock();
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translator);
        handler.receivedSequenceNumbers().library(1);
        Session session = mockSession(SENDER, TARGET, 140L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        handler.onSessionStart(session);
        long now = System.nanoTime();
        handler.stallDutyCycle(now - 2 * LibraryStallHold.STALL_NANOS, 0L);
        deliverOrder(handler, session, TARGET, MessageStatus.OK, 5);
        handler.libraryConnected(false);
        handler.stallDutyCycle(now + 1, 0L);
        assertThat(handler.stallDutyCycle(now + 2 * LibraryStallHold.MAX_HOLD_NANOS, 0L)).as("disconnected").isZero();

        handler.onTimeout(2, session);
        handler.onTimeout(1, session);
        handler.libraryConnected(true);
        assertThat(handler.stallDutyCycle(now + 2 * LibraryStallHold.MAX_HOLD_NANOS + 1, 0L)).isEqualTo(1);
        assertThat(newOrdersTranslated(translator)).isZero();
    }

    /// T-0456: when the engine announces the session during the hold it took it back, and replays
    /// what was held as it hands it over: the held order is dropped.
    @Test
    @DisplayName("an order held after a stall is dropped when the engine took its session back")
    void anOrderHeldAfterAStallIsDroppedWhenTheEngineTookItsSessionBack() {
        ArtioFixTranslator translator = translatorMock();
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translator);
        handler.receivedSequenceNumbers().library(1);
        Session session = mockSession(SENDER, TARGET, 135L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        handler.onSessionStart(session);
        long now = System.nanoTime();
        handler.stallDutyCycle(now - 2 * LibraryStallHold.STALL_NANOS, 0L);

        deliverOrder(handler, session, TARGET, MessageStatus.OK, 5);
        handler.sessionAnnounced(135L);
        handler.stallDutyCycle(now + 2 * LibraryStallHold.HOLD_NANOS, 0L);
        assertThat(handler.stallDutyCycle(now + 2 * LibraryStallHold.HOLD_NANOS + 1, 0L)).isEqualTo(1);

        assertThat(newOrdersTranslated(translator)).isZero();
        assertThat(handler.receivedSequenceNumbers().lastReceived(135L, 0)).isEqualTo(ReceivedSequenceNumbers.NONE);
        assertThat(handler.throttleDutyCycle()).as("nothing held now").isZero();
    }

    /// T-0469: the venue's sends on a session wait from when the engine takes it back (its
    /// announcement of a session the library holds, or Artio's timeout of it on the reconnect) until
    /// it hands it back or the session disconnects; a session the library does not hold yet (a new
    /// logon) is not waited for.
    @Test
    @DisplayName("sends on a session wait from its takeover until its hand-back or its disconnect")
    void sendsOnASessionWaitFromItsTakeoverUntilItsHandBackOrDisconnect() {
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translatorMock());
        handler.receivedSequenceNumbers().library(1);
        Session session = mockSession(SENDER, TARGET, 141L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        handler.onSessionStart(session);
        LibraryTakeoverGate gate = handler.takeoverGate();

        handler.sessionAnnounced(999L);
        assertThat(gate.isTaken(999L, System.nanoTime())).as("a new logon's announcement").isFalse();
        handler.sessionAnnounced(141L);
        assertThat(gate.isTaken(141L, System.nanoTime())).as("announced while the library holds it").isTrue();
        handler.sessionHandedBack(141L);
        assertThat(gate.isTaken(141L, System.nanoTime())).as("handed back").isFalse();

        handler.onTimeout(2, session);
        assertThat(gate.isTaken(141L, System.nanoTime())).as("another library's timeout").isFalse();
        handler.onTimeout(1, session);
        assertThat(gate.isTaken(141L, System.nanoTime())).as("timed out on the reconnect").isTrue();
        handler.onDisconnect(1, session, DisconnectReason.REMOTE_DISCONNECT);
        assertThat(gate.isTaken(141L, System.nanoTime())).as("disconnected").isFalse();

        handler.sessionAnnounced(141L);
        handler.sessionNotHandedBack(141L);
        assertThat(gate.isTaken(141L, System.nanoTime())).as("the engine does not know it").isFalse();

        // A session the library holds offline (T-0237) is not the engine's to take.
        when(session.state()).thenReturn(SessionState.DISCONNECTED);
        handler.onTimeout(1, session);
        assertThat(gate.isTaken(141L, System.nanoTime())).as("held offline").isFalse();
    }

    /// T-0469: a send that waited goes on the object registered for the session now, if it is the
    /// same library's; otherwise on the one it was given.
    @Test
    @DisplayName("a send that waited goes on the session registered now, if it is the same library's")
    void aSendThatWaitedGoesOnTheSessionRegisteredNow() {
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translatorMock());
        Session session = mockSession(SENDER, TARGET, 142L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        assertThat(handler.heldSession(session)).as("none registered").isSameAs(session);
        handler.onSessionStart(session);
        assertThat(handler.heldSession(session)).as("registered").isSameAs(session);
        // A mock has no publication, so another object stands for another library.
        Session other = mockSession(SENDER, TARGET, 142L);
        assertThat(handler.heldSession(other)).as("another library's").isSameAs(other);
    }

    /// T-0469: the gate sees the hold after a stall from the acceptor's duty cycle.
    @Test
    @DisplayName("the duty cycle tells the gate of a hold after a stall")
    void theDutyCycleTellsTheGateOfAHoldAfterAStall() {
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translatorMock());
        long now = System.nanoTime();
        long epoch = System.currentTimeMillis();
        handler.stallDutyCycle(now - 2 * LibraryStallHold.STALL_NANOS, epoch);
        handler.stallDutyCycle(now, epoch);
        assertThat(handler.takeoverGate().sendable(1L, now, epoch)).as("during the hold").isFalse();
        handler.stallDutyCycle(now + LibraryStallHold.HOLD_NANOS, epoch);
        assertThat(handler.takeoverGate().sendable(1L, now + LibraryStallHold.HOLD_NANOS, epoch))
                .as("after it").isTrue();
    }

    /// T-0456: a disconnect read during the hold follows the orders held for its session: they are
    /// taken first, as they arrived.
    @Test
    @DisplayName("an order held after a stall is taken before its session's disconnect")
    void anOrderHeldAfterAStallIsTakenBeforeItsSessionsDisconnect() {
        ArtioFixTranslator translator = translatorMock();
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translator);
        handler.receivedSequenceNumbers().library(1);
        Session session = mockSession(SENDER, TARGET, 136L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        handler.onSessionStart(session);
        handler.stallDutyCycle(System.nanoTime() - 2 * LibraryStallHold.STALL_NANOS, 0L);
        deliverOrder(handler, session, TARGET, MessageStatus.OK, 5);
        assertThat(newOrdersTranslated(translator)).as("held").isZero();

        handler.onDisconnect(1, session, DisconnectReason.REMOTE_DISCONNECT);
        assertThat(newOrdersTranslated(translator)).as("taken ahead of the disconnect").isEqualTo(1);
    }

    /// T-0456: a replayed message the session does not take (it is not logged on) is not recorded.
    @Test
    @DisplayName("a replayed order not taken is not recorded")
    void aReplayedOrderNotTakenIsNotRecorded() {
        ArtioMarketAcceptor handler = acceptorTranslatingWith(translatorMock());
        handler.receivedSequenceNumbers().library(1);
        Session session = mockSession(SENDER, TARGET, 137L);
        handler.onSessionStart(session);
        when(session.state()).thenReturn(SessionState.DISCONNECTED);
        deliverOrder(handler, session, TARGET, MessageStatus.CATCHUP_REPLAY, 8);
        assertThat(handler.receivedSequenceNumbers().lastReceived(137L, 0)).isEqualTo(ReceivedSequenceNumbers.NONE);
    }

    /// T-0456: a replayed order at or below the highest message taken may be one taken already (a
    /// replay may start before messages taken while Artio waited for a gap to be filled): with its
    /// ClOrdID used, it is not taken again. One above it is new, and goes on to the translator's
    /// duplicate check, which refuses a used ClOrdID with a reject.
    @Test
    @DisplayName("a replayed order already taken is not taken again, a new one with a used ClOrdID goes on")
    void aReplayedOrderAlreadyTakenIsNotTakenAgain() {
        ArtioFixTranslator translator = translatorMock();
        OrderContextStore store = mock(OrderContextStore.class);
        when(store.isClOrdIdUsed("C1")).thenReturn(true);
        ArtioMarketAcceptor handler = acceptorWith(translator, store);
        handler.receivedSequenceNumbers().library(1);
        Session session = mockSession(SENDER, TARGET, 138L);
        when(session.state()).thenReturn(SessionState.ACTIVE);
        handler.onSessionStart(session);
        when(session.awaitingResend()).thenReturn(true);
        deliverOrder(handler, session, TARGET, MessageStatus.OK, 9);
        assertThat(newOrdersTranslated(translator)).as("taken past a gap").isEqualTo(1);
        when(session.awaitingResend()).thenReturn(false);
        assertThat(handler.receivedSequenceNumbers().highestTaken(138L, 0)).isEqualTo(9);
        assertThat(handler.receivedSequenceNumbers().lastReceived(138L, 0)).isEqualTo(ReceivedSequenceNumbers.NONE);

        deliverOrder(handler, session, TARGET, MessageStatus.CATCHUP_REPLAY, 9);
        assertThat(newOrdersTranslated(translator)).as("its replay").isEqualTo(1);
        deliverOrder(handler, session, TARGET, MessageStatus.CATCHUP_REPLAY, 10);
        assertThat(newOrdersTranslated(translator)).as("a new one, to its duplicate check").isEqualTo(2);
    }

    private static long newOrdersTranslated(final ArtioFixTranslator translator) {
        return org.mockito.Mockito.mockingDetails(translator).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("translateNewOrder")).count();
    }

    private static void deliverOrder(final ArtioMarketAcceptor handler, final Session session, final String from,
                                     final MessageStatus status) {
        deliverOrder(handler, session, from, status, 2);
    }

    private static void deliverOrder(final ArtioMarketAcceptor handler, final Session session, final String from,
                                     final MessageStatus status, final int seqNum) {
        byte[] message = ("8=FIX.4.4\u00019=5\u000135=D\u000134=" + seqNum + "\u000149=" + from + "\u000156=" + SENDER
                + "\u000111=C1\u000155=AAPL\u000154=1\u000138=1\u000140=2\u000144=1\u000110=000\u0001")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        handler.onMessage(new UnsafeBuffer(message), 0, message.length, 1, session, 0, 'D', 0L, 0L,
                new OnMessageInfo().status(status));
    }

    private ArtioMarketAcceptor acceptorTranslatingWith(final ArtioFixTranslator translator) {
        return acceptorWith(translator, mock(OrderContextStore.class));
    }

    private ArtioMarketAcceptor acceptorWith(final ArtioFixTranslator translator, final OrderContextStore store) {
        return new ArtioMarketAcceptor(
                sessionRegistry, new InMemoryInstrumentService(),
                store, mock(SessionDispatcher.class),
                mock(Transport.class), mock(DropCopyDispatcher.class),
                mock(CancelOnDisconnectHandler.class),
                translator, mock(ArtioExecutionReportBuilder.class),
                pendingCancelAllRegistry, /* orderIdAllocator */ null,
                new FeatureSetHolder(MarketFeatureSet.empty()),
                Map.of(), mock(Transport.class), null,
                /* topologyA */ true, new java.util.concurrent.ConcurrentHashMap<>(),
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null,
                /* participantIdAllocator */ null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
    }

    private ArtioMarketAcceptor acceptorSendingWith(final OeOutboundSender sender) {
        @SuppressWarnings("unchecked")
        Transport<com.soliscode.market.api.MatchingCommand, com.soliscode.market.api.MatchingEvent> transport =
                mock(Transport.class);
        return new ArtioMarketAcceptor(
                sessionRegistry, new InMemoryInstrumentService(),
                mock(OrderContextStore.class), mock(SessionDispatcher.class),
                mock(Transport.class), mock(DropCopyDispatcher.class),
                mock(CancelOnDisconnectHandler.class),
                translatorMock(), mock(ArtioExecutionReportBuilder.class),
                pendingCancelAllRegistry, /* orderIdAllocator */ null,
                new FeatureSetHolder(MarketFeatureSet.empty()),
                Map.of(), transport, null,
                /* topologyA */ true, new java.util.concurrent.ConcurrentHashMap<>(),
                MassCancelTotalAffectedSemantics.DISPATCHED, 5, null,
                /* participantIdAllocator */ null,
                withDialects(sender));
    }

    /// T-0181: a mocked sender still has the sessions' dialects.
    private static OeOutboundSender withDialects(final OeOutboundSender sender) {
        if (org.mockito.Mockito.mockingDetails(sender).isMock()) {
            when(sender.dialects()).thenReturn(OeSessionDialects.single(new Fix44OeStandardPlugin()));
        }
        return sender;
    }

    private static void deliver(final ArtioMarketAcceptor handler, final Session session, final char type) {
        byte[] message = ("8=FIX.4.4\u00019=5\u000135=" + type + "\u000110=000\u0001")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        handler.onMessage(new UnsafeBuffer(message), 0, message.length, 1, session, 0, type, 0L, 0L, null);
    }

    private static Session mockSession(final String sender, final String target, final long sessionId) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn(sender);
        when(key.remoteCompId()).thenReturn(target);

        Session session = mock(Session.class);
        when(session.compositeKey()).thenReturn(key);
        when(session.beginString()).thenReturn("FIX.4.4");
        when(session.id()).thenReturn(sessionId);
        // logoutAndDisconnect returns long position; tests don't read it.
        when(session.logoutAndDisconnect()).thenReturn(0L);
        when(session.logoutAndDisconnect(any())).thenReturn(0L);
        return session;
    }

    /// T-0363: a translator mock with an RFQ id store, which the acceptor asks for a participant id at
    /// each disconnect.
    private static ArtioFixTranslator translatorMock() {
        ArtioFixTranslator translator = org.mockito.Mockito.mock(ArtioFixTranslator.class);
        org.mockito.Mockito.when(translator.rfqIds()).thenReturn(new RfqIds(16));
        return translator;
    }
}
