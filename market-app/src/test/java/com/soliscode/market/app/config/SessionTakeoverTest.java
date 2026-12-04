/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.session.SessionWriter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0269 (ADR 043) — an order-entry spare takes its lost active's sessions over
/// ([SessionTakeover]): a newer producer epoch, every session the journal named held offline, a
/// fence on each shard, the good-till-date orders, and its own journal; then a session that logs on
/// continues the active's numbers, unless its Logon starts afresh.
@Tag("unit")
class SessionTakeoverTest {

    private static final int BOOT_EPOCH = 1_000;
    private static final int MARGIN = 100;
    private static final long GTD_ORDER = (2L << 48) | 5L;

    private final SessionJournalFollower follower = mock(SessionJournalFollower.class);
    private final FollowingRouting routing = mock(FollowingRouting.class);
    private final ClusterSessionTransport shard = mock(ClusterSessionTransport.class);
    private final ClusterSessionTransport refusingShard = mock(ClusterSessionTransport.class);
    private final FixLibrary library = mock(FixLibrary.class);
    private final ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
    private final ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);
    private final OrderContextStore store = new OrderContextStore();
    private final GtdExpiryMonitor gtd = mock(GtdExpiryMonitor.class);
    private final ExecIdGenerator execIds = mock(ExecIdGenerator.class);
    private final SessionJournalPublisher ownJournal = mock(SessionJournalPublisher.class);
    private final SessionTakeover takeover = new SessionTakeover(follower, routing, List.of(shard, refusingShard),
            library, acceptor, poller, store, gtd, execIds, BOOT_EPOCH, MARGIN, () -> ownJournal);

    @Test
    @DisplayName("the takeover opens a newer epoch, holds the named sessions, fences, and opens its journal")
    @SuppressWarnings("unchecked")
    void theTakeoverRunsEachStep() {
        SessionJournalFollower.Participant held = participant("HELD");
        SessionJournalFollower.Participant noWriter = participant("NOWRITER");
        SessionJournalFollower.Participant refused = participant("REFUSED");
        when(follower.participants()).thenReturn(List.of(held, noWriter, refused));
        SessionWriter heldWriter = writer(11L);
        SessionWriter refusedWriter = writer(12L);
        when(follower.holdSession(held)).thenReturn(heldWriter);
        when(follower.holdSession(noWriter)).thenReturn(null);
        when(follower.holdSession(refused)).thenReturn(refusedWriter);
        Reply<SessionReplyStatus> ok = reply(SessionReplyStatus.OK);
        Reply<SessionReplyStatus> unknown = reply(SessionReplyStatus.UNKNOWN_SESSION);
        when(library.requestSession(eq(11L), anyInt(), anyInt(), anyLong())).thenReturn(ok);
        when(library.requestSession(eq(12L), anyInt(), anyInt(), anyLong())).thenReturn(unknown);
        // T-0543: each shard gives the epoch, and the grant is the fence; its record is the target.
        when(shard.openEpoch(anyLong())).thenReturn(BOOT_EPOCH + 40);
        when(shard.fenceRecord()).thenReturn(7L);
        when(refusingShard.openEpoch(anyLong())).thenReturn(BOOT_EPOCH + 3);
        when(refusingShard.fenceRecord()).thenReturn(2L);
        when(routing.drained()).thenReturn(true);
        when(routing.shardCount()).thenReturn(2);
        when(routing.reportedThrough(0)).thenReturn(5L);
        when(routing.reportedThrough(1)).thenReturn(0L);
        store.put(order(GTD_ORDER, TimeInForce.GTD.wireValue()));
        store.put(order(GTD_ORDER + 1, TimeInForce.DAY.wireValue()));

        takeover.run();

        assertThat(takeover.takenOver()).isTrue();
        verify(shard).openEpoch(anyLong());
        verify(refusingShard).openEpoch(anyLong());
        // The ids start above the time now, later than the process's start: not from the epoch.
        ArgumentCaptor<Long> floor = ArgumentCaptor.forClass(Long.class);
        verify(acceptor).raiseOrderIdFloor(floor.capture());
        assertThat(floor.getValue() >> 20).isGreaterThan(BOOT_EPOCH);
        assertThat(floor.getValue() & ((1L << 20) - 1)).isZero();
        verify(execIds).raiseFloor(floor.getValue());
        verify(acceptor).setOrphanOrders(any());
        verify(library, times(2)).requestSession(anyLong(), eq(FixLibrary.NO_MESSAGE_REPLAY),
                eq(FixLibrary.NO_MESSAGE_REPLAY), anyLong());
        verify(routing).takeOver();
        verify(routing).awaitDrained(new long[] {7L, 2L});

        ArgumentCaptor<Iterable<MutableOrderContext>> recovered = ArgumentCaptor.forClass(Iterable.class);
        verify(gtd).recover(recovered.capture(), any(IntPredicate.class));
        assertThat(recovered.getValue()).extracting(MutableOrderContext::orderId).containsExactly(GTD_ORDER);
        verify(ownJournal).snapshot(any(Consumer.class), eq(new long[] {5L, 0L}));
        verify(ownJournal).start();

        takeover.run();
        verify(follower, times(1)).drainAndStop(anyLong(), anyLong());
    }

    @Test
    @DisplayName("a session the journal named continues the active's numbers, plus the margin")
    void aNamedSessionContinuesTheActivesNumbers() {
        SessionJournalFollower.Participant p = participant("CLIENT1");
        when(p.lastSent()).thenReturn(9);
        when(p.lastSentMessage()).thenReturn(12);
        when(p.lastReceived()).thenReturn(4);
        when(follower.participant("CLIENT1")).thenReturn(p);
        Session session = session("CLIENT1", 0, 0, SessionState.ACTIVE);

        takeover.resume(session);

        verify(session).lastSentMsgSeqNum(12 + MARGIN);
        verify(session).lastReceivedMsgSeqNum(4);
    }

    @Test
    @DisplayName("a session already past the active's numbers, or one the journal did not name, is left alone")
    void aSessionPastTheNumbersOrUnnamedIsLeftAlone() {
        SessionJournalFollower.Participant p = participant("CLIENT1");
        when(p.lastSent()).thenReturn(9);
        when(p.lastReceived()).thenReturn(4);
        when(follower.participant("CLIENT1")).thenReturn(p);
        Session ahead = session("CLIENT1", 500, 50, SessionState.ACTIVE);
        takeover.resume(ahead);
        verify(ahead, never()).lastSentMsgSeqNum(anyInt());
        verify(ahead, never()).lastReceivedMsgSeqNum(anyInt());

        Session unnamed = session("OTHER", 0, 0, SessionState.ACTIVE);
        takeover.resume(unnamed);
        verify(unnamed, never()).lastSentMsgSeqNum(anyInt());
    }

    @Test
    @DisplayName("a fresh Logon to a session held offline undoes the numbers set")
    void aFreshLogonToAnOfflineSessionUndoesTheNumbers() {
        SessionJournalFollower.Participant p = participant("CLIENT1");
        when(p.lastSent()).thenReturn(9);
        when(follower.participant("CLIENT1")).thenReturn(p);
        Session offline = session("CLIENT1", 0, 0, SessionState.DISCONNECTED);
        takeover.resume(offline);

        takeover.onLogon("CLIENT1", false);
        verify(follower, never()).forget(any());
        takeover.onLogon("CLIENT1", true);

        verify(follower).forget("CLIENT1");
        verify(offline).lastSentMsgSeqNum(0);
        verify(offline).lastReceivedMsgSeqNum(0);
    }

    @Test
    @DisplayName("a fresh Logon before its session is acquired leaves the session to start afresh")
    void aFreshLogonBeforeTheAcquisitionStartsAfresh() {
        SessionJournalFollower.Participant p = participant("CLIENT1");
        when(p.lastSent()).thenReturn(9);
        when(follower.participant("CLIENT1")).thenReturn(p);
        Session first = session("CLIENT1", 0, 0, SessionState.ACTIVE);
        takeover.resume(first);

        takeover.onLogon("CLIENT1", true);
        Session acquired = session("CLIENT1", 0, 0, SessionState.ACTIVE);
        takeover.resume(acquired);

        verify(acquired).lastSentMsgSeqNum(0);
        verify(acquired).lastReceivedMsgSeqNum(0);
        verify(acquired, never()).lastSentMsgSeqNum(9 + MARGIN);

        Session again = session("CLIENT1", 0, 0, SessionState.ACTIVE);
        takeover.onLogon("CLIENT1", true);
        takeover.resume(again);
        verify(again, never()).lastSentMsgSeqNum(anyInt());
    }

    private static SessionJournalFollower.Participant participant(final String compId) {
        SessionJournalFollower.Participant p = mock(SessionJournalFollower.Participant.class);
        when(p.remoteCompId()).thenReturn(compId);
        when(p.localCompId()).thenReturn("VENUE");
        return p;
    }

    private static SessionWriter writer(final long id) {
        SessionWriter writer = mock(SessionWriter.class);
        when(writer.id()).thenReturn(id);
        return writer;
    }

    @SuppressWarnings("unchecked")
    private static Reply<SessionReplyStatus> reply(final SessionReplyStatus status) {
        Reply<SessionReplyStatus> reply = mock(Reply.class);
        when(reply.isExecuting()).thenReturn(false);
        when(reply.resultIfPresent()).thenReturn(status);
        when(reply.state()).thenReturn(Reply.State.COMPLETED);
        return reply;
    }

    private static Session session(final String remoteCompId, final int lastSent, final int lastReceived,
            final SessionState state) {
        Session session = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.remoteCompId()).thenReturn(remoteCompId);
        when(session.compositeKey()).thenReturn(key);
        when(session.lastSentMsgSeqNum()).thenReturn(lastSent);
        when(session.lastReceivedMsgSeqNum()).thenReturn(lastReceived);
        when(session.state()).thenReturn(state);
        return session;
    }

    private static MutableOrderContext order(final long orderId, final int timeInForce) {
        return new MutableOrderContext(new OrderContext(orderId, "ORD-" + orderId, 1, 2, 0, 2, timeInForce,
                1_000_000L, 100L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1", "CLIENT");
    }
}
