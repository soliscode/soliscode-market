/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.OrderEntrySessions.Gate;
import com.soliscode.market.session.OrderEntrySessions.Registration;
import com.soliscode.market.session.SessionRegistry.SessionInfo;
import com.soliscode.market.session.SessionRegistry.SessionType;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/// Feature 042 Rules SET-2, SET-3, THR-1, THR-2: another protocol's session registered with the FIX
/// acceptor's ids, rate limits, throttle and cancel on disconnect (T-0443).
@Tag("unit")
class ArtioOrderEntrySessionsTest {

    private static final SessionInfo INFO = new SessionInfo("VENUE", "CLIENT1", 7, SessionType.ORDER_ENTRY,
            Set.of(), true);

    private final List<String> events = new ArrayList<>();
    private final ThrottleHost host = new ThrottleHost() {
        @Override
        public void process(final QueuedRequest request) {
            events.add("released " + request.protocol() + " " + request.seqNum());
        }

        @Override
        public void reject(final QueuedRequest request, final String text) {
            events.add("rejected " + request.seqNum() + " " + text);
        }

        @Override
        public void dropped(final QueuedRequest request) {
            events.add("dropped " + request.seqNum());
        }

        @Override
        public void warn(final String text) {
            events.add("warned");
        }

        @Override
        public long logout(final String text) {
            events.add("logout " + text);
            return 0L;
        }
    };

    private static QueuedRequest request(final char type, final long seqNo) {
        UnsafeBuffer frame = new UnsafeBuffer(("m" + seqNo).getBytes(StandardCharsets.US_ASCII));
        return new QueuedRequest().set(OrderEntryProtocol.FIXP, frame, 0, frame.capacity(), type, seqNo);
    }

    @Test
    @DisplayName("SET-2: a registration takes an id, binds the session and its rate-limit state")
    void registers() {
        OrderEntrySessionsFixture fixture = new OrderEntrySessionsFixture(RateLimitAction.QUEUE);

        Registration registration = fixture.sessions().register(INFO, "FIXP:VENUE->CLIENT1", host);

        int id = registration.sessionId();
        assertThat(id).isPositive();
        assertThat(fixture.otherProtocolIds()).containsExactly(id);
        assertThat(fixture.registry().getBySessionId(id)).isEqualTo(INFO);
        assertThat(registration.participantId()).as("no participant-id allocator").isZero();
        assertThat(registration.rateLimitContext()).isNotNull();
        assertThat(fixture.contexts()).containsEntry(id, registration.rateLimitContext());
        assertThat(Objects.requireNonNull(registration.rateLimitContext()).sessionKey())
                .isEqualTo("FIXP:VENUE->CLIENT1");
    }

    @Test
    @DisplayName("THR-1, THR-2: within the rate a message passes; over it, it is queued and released in order")
    void queuesAndReleases() {
        OrderEntrySessionsFixture fixture = new OrderEntrySessionsFixture(RateLimitAction.QUEUE);
        Registration registration = fixture.sessions().register(INFO, "k", host);
        SessionRateLimitContext ctx = Objects.requireNonNull(registration.rateLimitContext());

        QueuedRequest first = request('D', 1);
        assertThat(registration.arrive(first)).isEqualTo(Gate.PASS);
        assertThat(fixture.check("D", ctx)).as("within the bucket").isFalse();
        assertThat(registration.afterMessage(first)).isFalse();
        assertThat(registration.arrive(request('D', 2))).as("the bucket is empty").isEqualTo(Gate.PASS);
        assertThat(fixture.check("D", ctx)).as("step 11 stops it").isTrue();
        assertThat(registration.afterMessage(request('D', 2))).as("queued at step 11").isTrue();
        assertThat(registration.arrive(request('G', 3))).as("behind the queued one").isEqualTo(Gate.QUEUED);
        assertThat(registration.lowestQueuedSeqNumAbove(0)).isEqualTo(2);
        assertThat(registration.lowestQueuedSeqNumAbove(2)).isEqualTo(3);
        assertThat(registration.lowestQueuedSeqNumAbove(3)).isEqualTo(QueuedRequest.NO_SEQ_NUM);

        fixture.refill(ctx);
        fixture.dutyCycle();

        assertThat(events).containsExactly("released FIXP 2");
        fixture.refill(ctx);
        fixture.dutyCycle();
        assertThat(events).containsExactly("released FIXP 2", "released FIXP 3");
        assertThat(registration.lowestQueuedSeqNumAbove(0)).isEqualTo(QueuedRequest.NO_SEQ_NUM);
    }

    @Test
    @DisplayName("THR-1: a message with no counted FIX counterpart passes and is not weighed")
    void uncountedPasses() {
        OrderEntrySessionsFixture fixture = new OrderEntrySessionsFixture(RateLimitAction.REJECT);
        Registration registration = fixture.sessions().register(INFO, "k", host);
        SessionRateLimitContext ctx = Objects.requireNonNull(registration.rateLimitContext());
        fixture.check("D", ctx);

        QueuedRequest unknown = request((char) 0, 5);
        assertThat(registration.arrive(unknown)).isEqualTo(Gate.PASS);
        assertThat(registration.afterMessage(unknown)).as("not weighed, so nothing after").isFalse();
        assertThat(events).isEmpty();
    }

    @Test
    @DisplayName("THR-2: action REJECT rejects at the gate behind a queue, the host told with the FIXP number")
    void rejectsAtTheGate() {
        OrderEntrySessionsFixture fixture = new OrderEntrySessionsFixture(RateLimitAction.QUEUE);
        Registration registration = fixture.sessions().register(INFO, "k", host);
        SessionRateLimitContext ctx = Objects.requireNonNull(registration.rateLimitContext());
        registration.arrive(request('D', 1));
        fixture.check("D", ctx);
        registration.afterMessage(request('D', 1));
        registration.arrive(request('D', 2));
        fixture.check("D", ctx);
        assertThat(registration.afterMessage(request('D', 2))).isTrue();

        fixture.venue().setAction(RateLimitAction.REJECT);
        assertThat(registration.arrive(request('D', 3))).isEqualTo(Gate.TAKEN);

        assertThat(events).hasSize(1);
        assertThat(events.get(0)).startsWith("rejected 3 Rate limit exceeded");
    }

    @Test
    @DisplayName("SET-3, RL-17: at the disconnect the queue is discarded unanswered, the id released and cancel "
            + "on disconnect run once")
    void disconnects() {
        OrderEntrySessionsFixture fixture = new OrderEntrySessionsFixture(RateLimitAction.QUEUE);
        Registration registration = fixture.sessions().register(INFO, "k", host);
        SessionRateLimitContext ctx = Objects.requireNonNull(registration.rateLimitContext());
        int id = registration.sessionId();
        registration.arrive(request('D', 1));
        fixture.check("D", ctx);
        registration.afterMessage(request('D', 1));
        registration.arrive(request('D', 2));
        fixture.check("D", ctx);
        registration.afterMessage(request('D', 2));
        assertThat(ctx.queue().size()).isEqualTo(1);

        fixture.sessions().disconnected(registration);
        fixture.sessions().disconnected(registration);
        fixture.refill(ctx);
        fixture.dutyCycle();

        assertThat(ctx.queue().isEmpty()).isTrue();
        assertThat(events).as("discarded without reply").isEmpty();
        assertThat(fixture.otherProtocolIds()).isEmpty();
        assertThat(fixture.registry().getBySessionId(id)).isNull();
        assertThat(fixture.contexts()).isEmpty();
        verify(fixture.cancelOnDisconnect()).onDisconnect(id, "VENUE", "CLIENT1");
        verifyNoMoreInteractions(fixture.cancelOnDisconnect());
        assertThat(registration.arrive(request('D', 3))).as("after its end").isEqualTo(Gate.PASS);
        assertThat(registration.afterMessage(request('D', 3))).isFalse();
    }

    @Test
    @DisplayName("THR-2: while the throttle ends the session an arriving message is refused, not counted")
    void refusedWhileDisconnecting() {
        OrderEntrySessionsFixture fixture = new OrderEntrySessionsFixture(RateLimitAction.QUEUE);
        Registration registration = fixture.sessions().register(INFO, "k", host);
        Objects.requireNonNull(registration.rateLimitContext()).markDisconnecting();

        assertThat(registration.arrive(request('D', 4))).isEqualTo(Gate.REFUSED);
        assertThat(registration.arrive(request((char) 0, 5))).as("uncounted too").isEqualTo(Gate.REFUSED);
        assertThat(registration.afterMessage(request('D', 4))).isFalse();
        assertThat(events).isEmpty();
    }

    @Test
    @DisplayName("A registration that fails part way is undone and its failure thrown")
    void failedRegistrationUndone() {
        ParticipantIdAllocator participants = mock(ParticipantIdAllocator.class);
        when(participants.allocateOrGet("CLIENT1")).thenThrow(new IllegalStateException("disk full"));
        Set<Integer> ids = ConcurrentHashMap.newKeySet();
        SessionRegistry registry = new SessionRegistry();
        Map<Integer, Integer> participantIds = new ConcurrentHashMap<>();
        OrderEntrySessions sessions = new ArtioOrderEntrySessions(() -> 9, ids, registry, participants,
                participantIds, null, new ConcurrentHashMap<>(), null, mock(CancelOnDisconnectHandler.class),
                new FeatureSetHolder(MarketFeatureSet.empty()));

        assertThatIllegalStateException().isThrownBy(() -> sessions.register(INFO, "k", host))
                .withMessage("disk full");

        assertThat(ids).isEmpty();
        assertThat(registry.getBySessionId(9)).isNull();
        assertThat(participantIds).isEmpty();
    }

    @Test
    @DisplayName("Without a throttle every message passes and nothing is queued")
    void withoutAThrottle() {
        CancelOnDisconnectHandler cod = mock(CancelOnDisconnectHandler.class);
        Set<Integer> ids = ConcurrentHashMap.newKeySet();
        Map<Integer, Integer> participants = new ConcurrentHashMap<>();
        SessionRegistry registry = new SessionRegistry();
        OrderEntrySessions sessions = new ArtioOrderEntrySessions(() -> 9, ids, registry, null, participants, null,
                new ConcurrentHashMap<>(), null, cod, new FeatureSetHolder(MarketFeatureSet.empty()));

        Registration registration = sessions.register(INFO, "k", host);

        assertThat(registration.sessionId()).isEqualTo(9);
        assertThat(registration.rateLimitContext()).isNull();
        assertThat(registration.lowestQueuedSeqNumAbove(0)).isEqualTo(QueuedRequest.NO_SEQ_NUM);
        assertThat(registration.arrive(request('D', 1))).isEqualTo(Gate.PASS);
        assertThat(registration.afterMessage(request('D', 1))).isFalse();
        verify(cod, never()).onDisconnect(9, "VENUE", "CLIENT1");
        sessions.disconnected(registration);
        verify(cod).onDisconnect(9, "VENUE", "CLIENT1");
    }

    @Test
    @DisplayName("Feature 042: the acceptor's allocator wraps and skips 0, the ids another protocol's sessions hold "
            + "and those of a pending cancel-all")
    @SuppressWarnings("unchecked")
    void allocatorSkipsOtherProtocolIds() {
        SessionRegistry registry = new SessionRegistry();
        PendingCancelAllRegistry pending = new PendingCancelAllRegistry();
        ArtioMarketAcceptor acceptor = new ArtioMarketAcceptor(registry, new InMemoryInstrumentService(),
                mock(OrderContextStore.class), mock(SessionDispatcher.class), mock(Transport.class), null,
                mock(CancelOnDisconnectHandler.class), MockTranslators.translator(),
                mock(ArtioExecutionReportBuilder.class), pending, null,
                new FeatureSetHolder(MarketFeatureSet.empty()), Map.of(), mock(Transport.class), null, true,
                new ConcurrentHashMap<>(), MassCancelTotalAffectedSemantics.DISPATCHED, 5, null, null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));

        Registration registration = acceptor.orderEntrySessions().register(INFO, "k", host);

        assertThat(registration.sessionId()).isEqualTo(1);
        pending.register(2, "VENUE", "OTHER", 1);
        for (int expected = 3; expected <= 0xFFFF; expected++) {
            assertThat(acceptor.allocateSessionId()).isEqualTo(expected);
        }
        assertThat(acceptor.allocateSessionId()).as("past 0, the 1 held and the 2 of a pending cancel-all")
                .isEqualTo(3);
        acceptor.orderEntrySessions().disconnected(registration);
        assertThat(registry.getBySessionId(1)).isNull();
    }

    @Test
    @DisplayName("Feature 034: a type the catalog gates and does not enable is refused with the catalog's text")
    void catalogRefusal() {
        OrderEntrySessionsFixture limits = new OrderEntrySessionsFixture(RateLimitAction.REJECT);
        OrderEntrySessions sessions = limits.sessions();
        assertThat(sessions.catalogRefusal('q')).isNull();
        assertThat(sessions.catalogRefusal('D')).isNull();
        assertThat(sessions.catalogRefusal(0L)).isNull();

        limits.featureSet().update(MarketFeatureSet.empty());
        assertThat(sessions.catalogRefusal('q'))
                .isEqualTo(com.soliscode.market.api.features.FeatureRejectText.forValue(
                        com.soliscode.market.api.features.MassOpFeature.MASS_CANCEL));
        assertThat(sessions.catalogRefusal('D')).as("gated by its fields, not its type").isNull();
    }

    // ------------------------------------------------- T-0543: logon and logoff entries

    /// Another protocol's sessions whose entries, and whose cancel on disconnect, go to one shard
    /// that keeps what it is given in order.
    private static final class Entries {
        private final NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        @SuppressWarnings("unchecked")
        private final SessionDispatcher dispatcher = new SessionDispatcher(new Transport[] {shard}, new int[] {0, 0});
        private final SessionRegistry registry = new SessionRegistry();
        private final OrderContextStore store = new OrderContextStore();
        private final ArtioOrderEntrySessions sessions;

        Entries() {
            registry.register(INFO);
            CancelOnDisconnectHandler cod = new CancelOnDisconnectHandler(registry, store, dispatcher,
                    new PendingCancelAllRegistry(), sessionId -> new SessionDispatcherTest.StubMatchingCommand(
                            CommandType.CANCEL_ALL.wireValue(), 0, sessionId, 0));
            sessions = new ArtioOrderEntrySessions(() -> 9, ConcurrentHashMap.newKeySet(), registry, null,
                    new ConcurrentHashMap<>(), null, new ConcurrentHashMap<>(), null, cod,
                    new FeatureSetHolder(MarketFeatureSet.empty()));
        }

        /// An open order of session 9, so that its cancel on disconnect has something to cancel.
        void openOrder() {
            store.put(new MutableOrderContext(new OrderContext((9L << 48) | 1L, "O1", 1, 9, 0, 0, 0, 10_000L, 100L,
                    0L, 0L, 1, 7, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null, "CLIENT1"));
        }
    }

    @Test
    @DisplayName("T-0543: a registration sends the session's logon entry: its number and the participant's CompID")
    void aRegistrationSendsTheLogonEntry() {
        Entries entries = new Entries();
        entries.sessions.entriesVia(entries.dispatcher);

        Registration registration = entries.sessions.register(INFO, "FIXP:VENUE->CLIENT1", host);

        assertThat(registration.sessionId()).isEqualTo(9);
        assertThat(entries.shard.sessions).containsExactly(
                new NewOrderBlocksTest.SessionEntry(true, 9, INFO.targetCompId(), 0L));
        assertThat(entries.shard.order).containsExactly("logon");
    }

    @Test
    @DisplayName("T-0543: a disconnect sends the logoff entry before the cancel on disconnect's CancelAll, once")
    void aDisconnectSendsTheLogoffEntryBeforeTheCancelAll() {
        Entries entries = new Entries();
        entries.sessions.entriesVia(entries.dispatcher);
        Registration registration = entries.sessions.register(INFO, "k", host);
        entries.openOrder();

        entries.sessions.disconnected(registration);
        entries.sessions.disconnected(registration);

        assertThat(entries.shard.order).containsExactly("logon", "logoff",
                "command:" + CommandType.CANCEL_ALL.wireValue());
        assertThat(entries.shard.sessions.get(1))
                .isEqualTo(new NewOrderBlocksTest.SessionEntry(false, 9, "CLIENT1", 0L));
        assertThat(entries.shard.plain.get(0).sessionId()).as("the cancel-all is the same session's").isEqualTo(9);
    }

    @Test
    @DisplayName("T-0543: with no dispatcher for the entries nothing is sent but the cancel on disconnect")
    void withoutADispatcherNoEntryIsSent() {
        Entries entries = new Entries();

        Registration registration = entries.sessions.register(INFO, "k", host);
        entries.openOrder();
        entries.sessions.disconnected(registration);

        assertThat(entries.shard.sessions).isEmpty();
        assertThat(entries.shard.order).containsExactly("command:" + CommandType.CANCEL_ALL.wireValue());
    }

    @Test
    @DisplayName("T-0543: an entry that the shard does not take fails neither the registration nor the disconnect")
    void anEntryNotTakenFailsNothing() {
        Entries entries = new Entries();
        entries.sessions.entriesVia(entries.dispatcher);
        entries.shard.closed = true;

        Registration registration = entries.sessions.register(INFO, "k", host);
        assertThat(entries.registry.getBySessionId(9)).isEqualTo(INFO);
        entries.shard.closed = false;
        entries.sessions.entry(true, 9, "CLIENT1", 3L);
        entries.sessions.disconnected(registration);

        assertThat(entries.shard.sessions).as("the logon entry that was not taken is not sent again; the logoff is")
                .containsExactly(new NewOrderBlocksTest.SessionEntry(false, 9, "CLIENT1", 0L));
        assertThat(entries.registry.getBySessionId(9)).isNull();
    }

    @Test
    @DisplayName("T-0513: a logon entry that waits is sent once, and not after the session's end or for a "
            + "registration before the latest")
    void aLogonEntryThatWaitsIsNotSentAfterTheSessionsEnd() {
        Entries entries = new Entries();
        entries.sessions.entriesVia(entries.dispatcher);

        Runnable sent = entries.sessions.logonLater(4, "CLIENT1", 7L);
        assertThat(entries.shard.sessions).as("not yet").isEmpty();
        sent.run();
        sent.run();
        assertThat(entries.shard.sessions).containsExactly(new NewOrderBlocksTest.SessionEntry(true, 4, "CLIENT1", 7L));
        entries.sessions.entry(false, 4, "CLIENT1", 0L);

        Runnable ended = entries.sessions.logonLater(4, "CLIENT1", 8L);
        entries.sessions.entry(false, 4, "CLIENT1", 0L); // the session ends while its reports are on their way
        ended.run();
        assertThat(entries.shard.sessions).as("no logon entry for a session that is gone").hasSize(2);

        Runnable first = entries.sessions.logonLater(4, "CLIENT1", 9L);
        Runnable second = entries.sessions.logonLater(4, "CLIENT1", 10L);
        first.run();
        assertThat(entries.shard.sessions).as("the earlier registration's entry is not sent").hasSize(2);
        second.run();
        assertThat(entries.shard.sessions).last()
                .isEqualTo(new NewOrderBlocksTest.SessionEntry(true, 4, "CLIENT1", 10L));
    }

    @Test
    @DisplayName("T-0543: a session has one logon entry, only when its participant is connected, and a logoff entry "
            + "only after a logon entry")
    void oneLogonEntryForAConnectedParticipantAndALogoffOnlyAfterIt() {
        Entries entries = new Entries();
        entries.sessions.entriesVia(entries.dispatcher);

        entries.sessions.logon(false, 4, "CLIENT1", 7L);
        entries.sessions.entry(false, 4, "CLIENT1", 0L);
        assertThat(entries.shard.sessions).as("away: no logon entry, and so no logoff").isEmpty();

        entries.sessions.logon(true, 4, "CLIENT1", -5L);
        entries.sessions.logon(true, 4, "CLIENT1", 8L);
        entries.sessions.logon(true, 5, "CLIENT2", 9L);
        entries.sessions.entry(false, 4, "CLIENT1", 0L);
        entries.sessions.entry(false, 4, "CLIENT1", 0L);
        entries.sessions.logon(true, 4, "CLIENT1", 10L);

        assertThat(entries.shard.sessions).containsExactly(
                new NewOrderBlocksTest.SessionEntry(true, 4, "CLIENT1", 0L),
                new NewOrderBlocksTest.SessionEntry(true, 5, "CLIENT2", 9L),
                new NewOrderBlocksTest.SessionEntry(false, 4, "CLIENT1", 0L),
                new NewOrderBlocksTest.SessionEntry(true, 4, "CLIENT1", 10L));
    }

    @Test
    @DisplayName("T-0543: a dispatcher that throws at the logon entry does not keep the session from registering, and "
            + "at the logoff entry the cancel on disconnect still runs")
    void aThrowingDispatcherFailsNeitherTheRegistrationNorTheCancelOnDisconnect() {
        SessionDispatcher throwing = mock(SessionDispatcher.class);
        when(throwing.dispatchSession(anyBoolean(), anyInt(), any(), anyLong()))
                .thenThrow(new IllegalStateException("the cluster client is closed"));
        CancelOnDisconnectHandler cod = mock(CancelOnDisconnectHandler.class);
        Set<Integer> ids = ConcurrentHashMap.newKeySet();
        SessionRegistry registry = new SessionRegistry();
        ArtioOrderEntrySessions sessions = new ArtioOrderEntrySessions(() -> 9, ids, registry, null,
                new ConcurrentHashMap<>(), null, new ConcurrentHashMap<>(), null, cod,
                new FeatureSetHolder(MarketFeatureSet.empty()));
        sessions.entriesVia(throwing);

        Registration registration = sessions.register(INFO, "k", host);

        assertThat(registration.sessionId()).isEqualTo(9);
        assertThat(registry.getBySessionId(9)).as("registered, though its logon entry failed").isEqualTo(INFO);
        assertThat(ids).containsExactly(9);
        verify(throwing).dispatchSession(true, 9, "CLIENT1", 0L);

        sessions.disconnected(registration);

        verify(throwing).dispatchSession(false, 9, "CLIENT1", 0L);
        verify(cod).onDisconnect(9, "VENUE", "CLIENT1");
        assertThat(registry.getBySessionId(9)).isNull();
        assertThat(ids).isEmpty();
    }
}
