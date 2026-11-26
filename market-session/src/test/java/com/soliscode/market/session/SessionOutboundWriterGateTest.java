/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.Publication;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0469 — a send on a gated library's session waits for the gate, and goes on the session it
/// gives back; the thread polling the library does not wait. The writer holds a gate weakly, so each
/// test keeps its own until the send is made.
@Tag("unit")
class SessionOutboundWriterGateTest {

    @Test
    @DisplayName("a send waits for the gate and goes on the session it gives back")
    void aSendWaitsForTheGateAndGoesOnTheSessionItGivesBack() {
        // A mock has no publication: the session stands for it.
        Session session = mock(Session.class);
        Session handedBack = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(handedBack.trySend(any(Encoder.class))).thenReturn(42L);
        List<Session> waited = new ArrayList<>();
        SessionOutboundWriter.SendGate gate = s -> {
            waited.add(s);
            return handedBack;
        };
        SessionOutboundWriter.gatePublication(session, gate);

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(42L);
        assertThat(waited).containsExactly(session);
        verify(handedBack).trySend(encoder);
        verify(session, never()).trySend(any(Encoder.class));
        Reference.reachabilityFence(gate);
    }

    /// Codex's review: a pause between the wait and the send lock may let the engine take the session
    /// back; the gate is checked again under the lock, and the send waits again if it closed.
    @Test
    @DisplayName("a send whose gate closed again before the lock waits again")
    void aSendWhoseGateClosedAgainBeforeTheLockWaitsAgain() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(session.trySend(any(Encoder.class))).thenReturn(46L);
        CountingGate gate = new CountingGate(1, Long.MAX_VALUE);
        SessionOutboundWriter.gatePublication(session, gate);

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(46L);
        assertThat(gate.waits).as("waited again").isEqualTo(2);
        assertThat(gate.checks).as("checked under the lock again after the second wait").isEqualTo(2);
        verify(session).trySend(encoder);
        Reference.reachabilityFence(gate);
    }

    /// Codex's review: an interrupted sender's send is made, not looped on.
    @Test
    @DisplayName("an interrupted sender's send is made though the gate stays closed")
    void anInterruptedSendersSendIsMade() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(session.trySend(any(Encoder.class))).thenReturn(51L);
        CountingGate gate = new CountingGate(Integer.MAX_VALUE, Long.MAX_VALUE);
        SessionOutboundWriter.gatePublication(session, gate);
        Thread.currentThread().interrupt();
        try {
            assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(51L);
        } finally {
            Thread.interrupted();
        }
        Reference.reachabilityFence(gate);
    }

    /// A send whose wait used the gate's bound is made, not made to wait a second time.
    @Test
    @DisplayName("a send whose wait used the bound is made without waiting again")
    void aSendWhoseWaitUsedTheBoundIsMadeWithoutWaitingAgain() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(session.trySend(any(Encoder.class))).thenReturn(47L);
        CountingGate gate = new CountingGate(Integer.MAX_VALUE, 0L);
        SessionOutboundWriter.gatePublication(session, gate);

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(47L);
        assertThat(gate.waits).as("waited once").isEqualTo(1);
        Reference.reachabilityFence(gate);
    }

    @Test
    @DisplayName("a back pressured send waits for the gate again before each retry")
    void aBackPressuredSendWaitsForTheGateAgainBeforeEachRetry() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(session.trySend(any(Encoder.class))).thenReturn(Publication.BACK_PRESSURED, 48L);
        CountingGate gate = new CountingGate(0, Long.MAX_VALUE);
        SessionOutboundWriter.gatePublication(session, gate);

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(48L);
        assertThat(gate.waits).as("before the send and before the retry").isEqualTo(2);
        Reference.reachabilityFence(gate);
    }

    /// Codex's review: a retry is checked against the gate under the lock too.
    @Test
    @DisplayName("a back pressured send whose gate closed before its retry waits again")
    void aBackPressuredSendWhoseGateClosedBeforeItsRetryWaitsAgain() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(session.trySend(any(Encoder.class))).thenReturn(Publication.BACK_PRESSURED, 50L);
        CountingGate gate = new CountingGate(Integer.MAX_VALUE, Long.MAX_VALUE) {
            @Override
            public boolean open(final Session s) {
                // Open for the first attempt, closed for the retry's first check.
                return super.open(s) || checksSoFar() != 2;
            }
        };
        SessionOutboundWriter.gatePublication(session, gate);

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(50L);
        assertThat(gate.waits).as("before the send, before the retry, and again").isEqualTo(3);
        Reference.reachabilityFence(gate);
    }

    @Test
    @DisplayName("sessions of one library share its send lock")
    void sessionsOfOneLibraryShareItsSendLock() {
        Session one = mock(Session.class);
        assertThat(SessionOutboundWriter.sameLibrary(one, one)).isTrue();
        assertThat(SessionOutboundWriter.sameLibrary(one, mock(Session.class))).isFalse();
    }

    @Test
    @DisplayName("a framed send waits for the gate too")
    void aFramedSendWaitsForTheGateToo() {
        Session session = mock(Session.class);
        Session handedBack = mock(Session.class);
        when(handedBack.lastSentMsgSeqNum()).thenReturn(6);
        when(handedBack.trySend(any(), anyInt(), anyInt(), anyInt(), anyLong())).thenReturn(43L);
        SessionOutboundWriter.SendGate gate = s -> handedBack;
        SessionOutboundWriter.gatePublication(session, gate);
        Frame frame = new Frame();

        assertThat(SessionOutboundWriter.sendNextInSequence(session, frame, 'D')).isEqualTo(43L);
        assertThat(frame.seqNum).as("numbered by the session handed back").isEqualTo(7);
        Reference.reachabilityFence(gate);
    }

    @Test
    @DisplayName("a framed send whose gate closed again before the lock waits again, and retries")
    void aFramedSendWhoseGateClosedAgainWaitsAgainAndRetries() {
        Session session = mock(Session.class);
        when(session.lastSentMsgSeqNum()).thenReturn(2);
        when(session.trySend(any(), anyInt(), anyInt(), anyInt(), anyLong()))
                .thenReturn(Publication.BACK_PRESSURED, 49L);
        CountingGate gate = new CountingGate(1, Long.MAX_VALUE);
        SessionOutboundWriter.gatePublication(session, gate);

        assertThat(SessionOutboundWriter.sendNextInSequence(session, new Frame(), 'D')).isEqualTo(49L);
        assertThat(gate.checks).as("checked under the lock at every attempt").isEqualTo(3);
        assertThat(gate.waits).as("the wait, the wait again, the retry's").isEqualTo(3);
        Reference.reachabilityFence(gate);
    }

    @Test
    @DisplayName("the thread polling the library does not wait for its gate")
    void theThreadPollingTheLibraryDoesNotWaitForItsGate() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(session.trySend(any(Encoder.class))).thenReturn(44L);
        SessionOutboundWriter.SendGate gate = s -> {
            throw new AssertionError("the poller waited");
        };
        SessionOutboundWriter.gatePublication(session, gate);
        SessionOutboundWriter.polledBy(session);

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(44L);
        Reference.reachabilityFence(gate);
    }

    @Test
    @DisplayName("an ungated session's send does not wait")
    void anUngatedSessionsSendDoesNotWait() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(session.trySend(any(Encoder.class))).thenReturn(45L);
        SessionOutboundWriter.SendGate gate = s -> {
            throw new AssertionError("waited");
        };
        SessionOutboundWriter.gatePublication(session, gate);
        SessionOutboundWriter.gatePublication(session, null);

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(45L);
        Reference.reachabilityFence(gate);
    }

    /// A gate that is closed under the lock for its first `closedChecks` checks.
    private static class CountingGate implements SessionOutboundWriter.SendGate {
        private final int closedChecks;
        private final long bound;
        private int checks;
        private int waits;

        CountingGate(final int closedChecksArg, final long boundArg) {
            this.closedChecks = closedChecksArg;
            this.bound = boundArg;
        }

        @Override
        public boolean open(final Session s) {
            return ++checks > closedChecks;
        }

        int checksSoFar() {
            return checks;
        }

        @Override
        public long waitBoundNanos() {
            return bound;
        }

        @Override
        public Session await(final Session s) {
            waits++;
            return s;
        }
    }

    /// A frame that records the number it was given.
    private static final class Frame implements SessionOutboundWriter.SequencedFrame {
        private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[8]);
        private int seqNum;

        @Override
        public void frame(final int seqNumArg) {
            this.seqNum = seqNumArg;
        }

        @Override
        public UnsafeBuffer buffer() {
            return buffer;
        }

        @Override
        public int offset() {
            return 0;
        }

        @Override
        public int length() {
            return 8;
        }
    }
}
