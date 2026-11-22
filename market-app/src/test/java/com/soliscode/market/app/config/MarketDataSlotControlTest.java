/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.soliscode.market.marketdata.sbe.ClusterLineChannelBinding;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0266 / T-0423 — [MarketDataSlotControl]: the acceptor is bound while a slot is held and
/// unbound for a spare, the SBE line follows the slot, a Logon is admitted only to its slot, and a
/// recorded session is resumed.
@Tag("unit")
final class MarketDataSlotControlTest {

    private static final long WAIT_MS = 5_000L;
    private static final long SHORT_TIMEOUT_NS = TimeUnit.MILLISECONDS.toNanos(50);

    private final FixEngine engine = mock(FixEngine.class);
    private final ClusterLineChannelBinding lines = mock(ClusterLineChannelBinding.class);
    private final MdSessionStates states = mock(MdSessionStates.class);
    private final MarketDataSlotAssignments assignments = MarketDataSlotAssignments.from(null,
            new SessionsProperties(null, null, null, 0, 0, 0, 0, "VENUE",
                    List.of(session("MD0", 0), session("MD1", 1))));
    private MarketDataSlotControl control;

    @BeforeEach
    void setUp() {
        control = new MarketDataSlotControl(engine, lines, assignments, states, 100);
    }

    @AfterEach
    void tearDown() {
        control.close();
    }

    @Test
    @DisplayName("holding a slot binds the acceptor and publishes its line")
    void holdingASlotBindsTheAcceptorAndPublishesItsLine() {
        doReturn(completed()).when(engine).bind();

        control.onSlot(0);

        verify(lines).line(ClusterLineChannelBinding.Line.A);
        verify(engine, timeout(WAIT_MS)).bind();
        awaitBound(true);
        assertThat(control.slot()).isZero();
        assertThat(control.outboundMargin()).isEqualTo(100);
    }

    @Test
    @DisplayName("moving to another slot unbinds then binds again, and a spare unbinds and releases")
    void movingToAnotherSlotUnbindsThenBindsAgainAndASpareUnbindsAndReleases() {
        doReturn(completed()).when(engine).bind();
        doReturn(completed()).when(engine).unbind(true);
        control.onSlot(0);
        awaitBound(true);

        control.onSlot(1);
        verify(lines).line(ClusterLineChannelBinding.Line.B);
        verify(engine, timeout(WAIT_MS).times(2)).bind();
        InOrder order = inOrder(engine);
        order.verify(engine).bind();
        order.verify(engine).unbind(true);
        order.verify(engine).bind();
        awaitBound(true);

        control.onSlot(-1);
        verify(lines).line(null);
        verify(states, timeout(WAIT_MS)).release();
        verify(engine, timeout(WAIT_MS).times(2)).unbind(true);
        awaitBound(false);
    }

    @Test
    @DisplayName("hearing the slot it holds again changes nothing")
    void hearingTheSlotItHoldsAgainChangesNothing() {
        doReturn(completed()).when(engine).bind();
        control.onSlot(0);
        awaitBound(true);

        control.onSlot(0);
        control.onSlot(-1);

        verify(states, timeout(WAIT_MS)).release();
        verify(engine).bind();
        verify(engine).unbind(true);
    }

    @Test
    @DisplayName("a slot change after a failed bind binds again without unbinding")
    void aSlotChangeAfterAFailedBindBindsAgainWithoutUnbinding() {
        MarketDataSlotControl impatient = new MarketDataSlotControl(engine, null, assignments, states, 0,
                SHORT_TIMEOUT_NS);
        Reply<?> failed = mock(Reply.class);
        doReturn(failed, failed, completed()).when(engine).bind();
        try {
            impatient.onSlot(0);
            verify(engine, timeout(WAIT_MS).atLeast(1)).bind();
            impatient.onSlot(1);

            verify(engine, timeout(WAIT_MS).atLeast(3)).bind();
            verify(engine, never()).unbind(true);
        } finally {
            impatient.close();
        }
    }

    @Test
    @DisplayName("an unbind with no reply still marks the acceptor unbound")
    void anUnbindWithNoReplyStillMarksTheAcceptorUnbound() {
        doReturn(completed()).when(engine).bind();
        control.onSlot(2);
        awaitBound(true);

        control.onSlot(3);

        verify(engine, timeout(WAIT_MS)).unbind(true);
        verify(engine, timeout(WAIT_MS).times(2)).bind();
        verify(lines, times(2)).line(null);
    }

    @Test
    @DisplayName("a bind that never completes leaves the acceptor unbound")
    void aBindThatNeverCompletesLeavesTheAcceptorUnbound() {
        MarketDataSlotControl impatient = new MarketDataSlotControl(engine, null, assignments, states, 0,
                SHORT_TIMEOUT_NS);
        Reply<?> executing = mock(Reply.class);
        when(executing.isExecuting()).thenReturn(true);
        doReturn(null, executing).when(engine).bind();
        try {
            impatient.onSlot(0);

            verify(engine, timeout(WAIT_MS).atLeast(2)).bind();
            assertThat(impatient.bound()).isFalse();
        } finally {
            impatient.close();
        }
    }

    @Test
    @DisplayName("a failed bind names its reply's error, its state, or no reply")
    void aFailedBindNamesItsRepliesErrorItsStateOrNoReply() {
        IllegalStateException error = new IllegalStateException("bind refused");
        Reply<?> errored = mock(Reply.class);
        when(errored.hasErrored()).thenReturn(true);
        doReturn(error).when(errored).error();
        Reply<?> timedOut = mock(Reply.class);
        doReturn(Reply.State.TIMED_OUT).when(timedOut).state();

        assertThat(MarketDataSlotControl.failure(null)).isEqualTo("no reply");
        assertThat(MarketDataSlotControl.failure(errored)).isSameAs(error);
        assertThat(MarketDataSlotControl.failure(timedOut)).isEqualTo(Reply.State.TIMED_OUT);
    }

    @Test
    @DisplayName("slot 0 publishes line A, slot 1 line B, any other none")
    void slot0PublishesLineASlot1LineBAnyOtherNone() {
        assertThat(MarketDataSlotControl.lineOf(0)).isEqualTo(ClusterLineChannelBinding.Line.A);
        assertThat(MarketDataSlotControl.lineOf(1)).isEqualTo(ClusterLineChannelBinding.Line.B);
        assertThat(MarketDataSlotControl.lineOf(2)).isNull();
        assertThat(MarketDataSlotControl.lineOf(-1)).isNull();
    }

    @Test
    @DisplayName("a logon is admitted only to the slot that serves it")
    void aLogonIsAdmittedOnlyToTheSlotThatServesIt() {
        assertThat(control.refusal("MD0", false)).isEqualTo("this market-data process holds no slot");
        doReturn(completed()).when(engine).bind();
        control.onSlot(0);

        assertThat(control.refusal("NOBODY", false))
                .isEqualTo("no market-data slot is assigned to it (market-data-slot)");
        assertThat(control.refusal("MD1", false))
                .isEqualTo("it is served by market-data slot 1; this process holds slot 0");
        assertThat(control.refusal("MD0", false)).isNull();
    }

    @Test
    @DisplayName("a logon that resets starts the session afresh even with a recorded one")
    void aLogonThatResetsStartsTheSessionAfreshEvenWithARecordedOne() {
        doReturn(completed()).when(engine).bind();
        control.onSlot(0);
        when(states.state("MD0")).thenReturn(new MdSessionStates.State(10, 20, Map.of("R", new byte[] {1})));
        Session session = session("MD0", 3, 4);
        assertThat(control.refusal("MD0", true)).isNull();

        assertThat(control.resume(session)).isEmpty();

        verify(states).restart("MD0", 3, 4);
        verify(session, never()).lastReceivedMsgSeqNum(anyInt());
    }

    @Test
    @DisplayName("a session with nothing recorded starts afresh")
    void aSessionWithNothingRecordedStartsAfresh() {
        Session session = session("MD0", 3, 4);

        assertThat(control.resume(session)).isEmpty();

        verify(states).restart("MD0", 3, 4);
    }

    @Test
    @DisplayName("a recorded session ahead of this one is resumed above its checkpoint")
    void aRecordedSessionAheadOfThisOneIsResumedAboveItsCheckpoint() {
        byte[] request = {1, 2};
        when(states.state("MD0")).thenReturn(new MdSessionStates.State(10, 20, Map.of("R", request)));
        Session session = session("MD0", 3, 4);

        List<byte[]> again = control.resume(session);

        assertThat(again).containsExactly(request);
        verify(session).lastReceivedMsgSeqNum(10);
        verify(session).lastSentMsgSeqNum(120);
        verify(states, never()).restart(anyString(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("a recorded session ahead only inbound is resumed inbound")
    void aRecordedSessionAheadOnlyInboundIsResumedInbound() {
        when(states.state("MD0")).thenReturn(new MdSessionStates.State(10, 2, Map.of()));
        Session session = session("MD0", 3, 4);

        assertThat(control.resume(session)).isEmpty();

        verify(session).lastReceivedMsgSeqNum(10);
        verify(session, never()).lastSentMsgSeqNum(anyInt());
        verify(states, never()).restart(anyString(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("a session already at its recorded numbers starts afresh")
    void aSessionAlreadyAtItsRecordedNumbersStartsAfresh() {
        when(states.state("MD0")).thenReturn(new MdSessionStates.State(3, 4, Map.of("R", new byte[] {1})));
        Session session = session("MD0", 3, 4);

        assertThat(control.resume(session)).isEmpty();

        verify(states).restart("MD0", 3, 4);
    }

    private void awaitBound(final boolean expected) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (control.bound() != expected && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(control.bound()).isEqualTo(expected);
    }

    private static Reply<?> completed() {
        Reply<?> reply = mock(Reply.class);
        when(reply.hasCompleted()).thenReturn(true);
        return reply;
    }

    private static Session session(final String compId, final int received, final int sent) {
        Session session = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.remoteCompId()).thenReturn(compId);
        when(session.compositeKey()).thenReturn(key);
        when(session.lastReceivedMsgSeqNum()).thenReturn(received);
        when(session.lastSentMsgSeqNum()).thenReturn(sent);
        return session;
    }

    private static SessionsProperties.SessionConfig session(final String compId, final Integer slot) {
        return new SessionsProperties.SessionConfig(null, compId, 30, false, null, "MARKET_DATA", null, slot);
    }
}
