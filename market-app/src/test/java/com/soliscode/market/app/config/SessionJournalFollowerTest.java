/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.OrderContextCodec;
import com.soliscode.market.session.OrderContextStore;

import io.aeron.logbuffer.Header;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.library.FixLibrary;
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

/// T-0269 (ADR 043) — how an order-entry spare applies its active's journal records
/// ([SessionJournalFollower]), without the archive: a message the active sent goes into the
/// spare's engine through a follower session, a session's numbers are kept, an event reported is
/// routed, and a record it cannot apply is skipped.
@Tag("unit")
class SessionJournalFollowerTest {

    private static final long NEW_ORDER_SINGLE = 'D';

    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[4096]);
    private final FixLibrary library = mock(FixLibrary.class);
    private final SessionWriter writer = mock(SessionWriter.class);
    private final FollowingRouting routing = new FollowingRouting(List.of());
    private final OrderContextStore store = new OrderContextStore();
    private SessionJournalFollower follower;

    @BeforeEach
    void setUp() {
        SessionReplicationArchive archive = mock(SessionReplicationArchive.class);
        when(archive.settings()).thenReturn(new SessionReplicationSettings(true, "/tmp/archive", "localhost:1",
                "localhost:2", "localhost:3", 1L, 7401, 7402, 7410, 100_000, 20L));
        follower = new SessionJournalFollower(archive, library, store, routing);
    }

    @Test
    @DisplayName("a message the active sent is written to the spare's engine under its number")
    void aSentMessageIsWrittenUnderItsNumber() {
        Reply<SessionWriter> reply = reply(writer);
        when(library.followerSession(any(), anyLong())).thenReturn(reply);
        when(writer.send(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenReturn(-1L, 10L);

        apply(sent(7, 0, "VENUE", "CLIENT1"));

        SessionJournalFollower.Participant p = follower.participant("CLIENT1");
        assertThat(p).isNotNull();
        assertThat(p.localCompId()).isEqualTo("VENUE");
        assertThat(p.lastSentMessage()).as("written after one back-pressured try").isEqualTo(7);
        assertThat(p.writer()).isSameAs(writer);
        verify(writer, times(2)).send(any(DirectBuffer.class), anyInt(), eq(5), eq(7), eq(NEW_ORDER_SINGLE));
        assertThat(follower.records()).isEqualTo(1);
    }

    @Test
    @DisplayName("a reset of the active's numbers starts a new sequence in the spare's copy")
    void aResetStartsANewSequence() {
        Reply<SessionWriter> reply = reply(writer);
        when(library.followerSession(any(), anyLong())).thenReturn(reply);
        when(writer.send(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenReturn(10L);
        when(writer.sequenceIndex()).thenReturn(3);

        apply(sent(7, 0, "VENUE", "CLIENT1"));
        apply(sent(8, 0, "VENUE", "CLIENT1"));
        verify(writer, never()).sequenceIndex(anyInt());
        apply(sent(1, 1, "VENUE", "CLIENT1"));

        verify(writer).sequenceIndex(4);
        assertThat(follower.participant("CLIENT1").lastSentMessage()).isEqualTo(1);
        verify(library, times(1)).followerSession(any(), anyLong());
    }

    @Test
    @DisplayName("with no follower session from the engine the message is not written")
    void withNoFollowerSessionTheMessageIsNotWritten() {
        Reply<SessionWriter> reply = reply(null);
        when(library.followerSession(any(), anyLong())).thenReturn(reply);

        apply(sent(7, 0, "VENUE", "CLIENT1"));

        SessionJournalFollower.Participant p = follower.participant("CLIENT1");
        assertThat(p.lastSentMessage()).isZero();
        assertThat(p.writer()).isNull();
        assertThat(follower.holdSession(p)).isNull();
    }

    @Test
    @DisplayName("holding a session waits for the engine's answer, and asks once")
    @SuppressWarnings("unchecked")
    void holdingASessionWaitsForTheEnginesAnswerAndAsksOnce() {
        Reply<SessionWriter> reply = mock(Reply.class);
        when(reply.isExecuting()).thenReturn(true, true, false);
        when(reply.resultIfPresent()).thenReturn(writer);
        when(library.followerSession(any(), anyLong())).thenReturn(reply);
        apply(sequence(42, 9, 4, 0, "VENUE", "CLIENT2"));
        SessionJournalFollower.Participant p = follower.participant("CLIENT2");

        assertThat(follower.holdSession(p)).isSameAs(writer);
        assertThat(follower.holdSession(p)).isSameAs(writer);
        verify(library, times(1)).followerSession(any(), anyLong());
    }

    @Test
    @DisplayName("a session's numbers and its active id are kept; a new sequence on a held session resets it")
    void aSessionsNumbersAreKept() {
        apply(sequence(42, 9, 4, 0, "VENUE", "CLIENT2"));

        SessionJournalFollower.Participant p = follower.participant("CLIENT2");
        assertThat(p.activeSessionId()).isEqualTo(42);
        assertThat(p.lastSent()).isEqualTo(9);
        assertThat(p.lastReceived()).isEqualTo(4);
        assertThat(follower.participantOfSession(42)).isEqualTo("CLIENT2");
        assertThat(follower.participants()).containsExactly(p);

        Reply<SessionWriter> reply = reply(writer);
        when(library.followerSession(any(), anyLong())).thenReturn(reply);
        when(writer.sequenceIndex()).thenReturn(0);
        follower.holdSession(p);
        apply(sequence(43, 1, 1, 1, "VENUE", "CLIENT2"));
        verify(writer).sequenceIndex(1);
        assertThat(follower.participantOfSession(43)).isEqualTo("CLIENT2");

        follower.forget("CLIENT2");
        follower.forget("CLIENT2");
        assertThat(follower.participant("CLIENT2")).isNull();
    }

    @Test
    @DisplayName("an event the active reported is routed; the journal's start is only logged")
    void anEventReportedIsRouted() {
        buffer.putInt(SessionJournalRecords.TYPE_OFFSET, SessionJournalRecords.ROUTED);
        buffer.putLong(SessionJournalRecords.TIME_OFFSET, 1L);
        buffer.putLong(SessionJournalRecords.BODY_OFFSET, (1L << 48) | 12L);
        apply(SessionJournalRecords.BODY_OFFSET + 8);
        assertThat(routing.reportedThrough(0)).isEqualTo(12L);

        buffer.putInt(SessionJournalRecords.TYPE_OFFSET, SessionJournalRecords.START);
        buffer.putLong(SessionJournalRecords.BODY_OFFSET, 1L);
        buffer.putInt(SessionJournalRecords.BODY_OFFSET + 8, 3);
        apply(SessionJournalRecords.BODY_OFFSET + 12);
        assertThat(follower.records()).isEqualTo(2);
    }

    @Test
    @DisplayName("an order context record goes to the store; an unknown or broken record is skipped")
    void contextRecordsGoToTheStoreAndBadOnesAreSkipped() {
        buffer.putInt(SessionJournalRecords.TYPE_OFFSET, SessionJournalRecords.REMOVE);
        buffer.putLong(SessionJournalRecords.BODY_OFFSET, 99L);
        apply(SessionJournalRecords.BODY_OFFSET + 8);
        assertThat(follower.records()).as("a removal of an unknown order is applied").isEqualTo(1);

        buffer.putInt(SessionJournalRecords.TYPE_OFFSET, 77);
        apply(SessionJournalRecords.BODY_OFFSET);
        assertThat(follower.records()).as("an unknown type is counted").isEqualTo(2);

        // A ClOrdID whose length runs past the record.
        buffer.putInt(SessionJournalRecords.TYPE_OFFSET, SessionJournalRecords.CL_ORD_ID);
        buffer.putLong(SessionJournalRecords.BODY_OFFSET, 99L);
        buffer.putShort(SessionJournalRecords.BODY_OFFSET + 8, Short.MAX_VALUE);
        apply(SessionJournalRecords.BODY_OFFSET + 10);
        assertThat(follower.records()).as("a record that cannot be decoded is not counted").isEqualTo(2);
    }

    @Test
    @DisplayName("the active's newest recording is taken; a new one is replayed from its start")
    void theNewestRecordingIsTaken() {
        assertThat(follower.selectRecording(-1L, 0L)).as("no journal yet").isFalse();
        assertThat(follower.selectRecording(3L, 64L)).isTrue();
        assertThat(follower.position()).isEqualTo(64L);
        assertThat(follower.selectRecording(3L, 0L)).as("the same recording: from where it was").isTrue();
        assertThat(follower.position()).isEqualTo(64L);
        assertThat(follower.selectRecording(5L, 128L)).isTrue();
        assertThat(follower.position()).isEqualTo(128L);
    }

    @Test
    @DisplayName("before it follows, the follower has no lag, is not connected, and stops at once")
    void beforeItFollows() {
        assertThat(follower.lagBytes()).isEqualTo(-1L);
        assertThat(follower.lagMillis()).isZero();
        assertThat(follower.connected()).isFalse();
        follower.drainAndStop(1_000_000L, 1_000_000L);
        follower.close();
        assertThat(follower.connected()).isFalse();
    }

    private void apply(final int length) {
        follower.onFragment(buffer, 0, length, mock(Header.class));
    }

    @SuppressWarnings("unchecked")
    private static Reply<SessionWriter> reply(final SessionWriter result) {
        Reply<SessionWriter> reply = mock(Reply.class);
        when(reply.isExecuting()).thenReturn(false);
        when(reply.resultIfPresent()).thenReturn(result);
        when(reply.state()).thenReturn(result == null ? Reply.State.ERRORED : Reply.State.COMPLETED);
        return reply;
    }

    /// A SENT record of a 5-byte message.
    private int sent(final int seqNum, final int sequenceIndex, final String local, final String remote) {
        buffer.putInt(SessionJournalRecords.TYPE_OFFSET, SessionJournalRecords.SENT);
        buffer.putLong(SessionJournalRecords.TIME_OFFSET, System.currentTimeMillis());
        int at = SessionJournalRecords.BODY_OFFSET;
        buffer.putInt(at, seqNum);
        buffer.putInt(at + 4, sequenceIndex);
        buffer.putLong(at + 8, NEW_ORDER_SINGLE);
        at = OrderContextCodec.putString(buffer, at + 16, local);
        at = OrderContextCodec.putString(buffer, at, remote);
        buffer.putInt(at, 5);
        buffer.putStringWithoutLengthAscii(at + 4, "8=FIX");
        return at + 9;
    }

    private int sequence(final int sessionId, final int lastSent, final int lastReceived, final int sequenceIndex,
            final String local, final String remote) {
        buffer.putInt(SessionJournalRecords.TYPE_OFFSET, SessionJournalRecords.SEQUENCE);
        buffer.putLong(SessionJournalRecords.TIME_OFFSET, System.currentTimeMillis());
        int at = SessionJournalRecords.BODY_OFFSET;
        buffer.putInt(at, sessionId);
        buffer.putInt(at + 4, lastSent);
        buffer.putInt(at + 8, lastReceived);
        buffer.putInt(at + 12, sequenceIndex);
        at = OrderContextCodec.putString(buffer, at + 16, local);
        return OrderContextCodec.putString(buffer, at, remote);
    }
}
