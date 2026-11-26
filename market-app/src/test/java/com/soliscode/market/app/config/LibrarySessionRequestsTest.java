/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.ReceivedSequenceNumbers;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.builder.AbstractResendRequestEncoder;
import uk.co.real_logic.artio.dictionary.FixDictionary;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0456 — the order-entry library's requests for the sessions its engine announces, and what is
/// done with the engine's answers ([LibrarySessionRequests]).
@Tag("unit")
class LibrarySessionRequestsTest {

    private static final int LIBRARY_ID = 3;
    private static final long SESSION_ID = 9L;

    private final FixLibrary library = mock(FixLibrary.class);
    private final ReceivedSequenceNumbers received = new ReceivedSequenceNumbers();
    private final List<Long> announced = new ArrayList<>();
    /// Requests that stop watching a request with no answer at once, and try a refused resend for
    /// the default time.
    private final LibrarySessionRequests requests = new LibrarySessionRequests(received, announced::add, 0L,
            LibrarySessionRequests.RESEND_NANOS);

    LibrarySessionRequestsTest() {
        received.library(LIBRARY_ID);
    }

    @Test
    @DisplayName("a session is asked for from its logon, or from just after the last message taken")
    void aSessionIsAskedForFromItsLogonOrFromJustAfterTheLastMessageTaken() {
        Reply<SessionReplyStatus> fromLogon = reply(Reply.State.EXECUTING, null);
        when(library.requestSession(SESSION_ID, 3, 0, LibrarySessionRequests.TIMEOUT_MS)).thenReturn(fromLogon);
        requests.request(library, SESSION_ID, true, 3, 0);
        verify(library).requestSession(SESSION_ID, 3, 0, LibrarySessionRequests.TIMEOUT_MS);

        received.received(LIBRARY_ID, SESSION_ID, 0, 40);
        Reply<SessionReplyStatus> fromLastTaken = reply(Reply.State.EXECUTING, null);
        when(library.requestSession(SESSION_ID, 41, 0, LibrarySessionRequests.TIMEOUT_MS)).thenReturn(fromLastTaken);
        requests.request(library, SESSION_ID, true, 3, 0);
        verify(library).requestSession(SESSION_ID, 41, 0, LibrarySessionRequests.TIMEOUT_MS);

        Reply<SessionReplyStatus> noReplay = reply(Reply.State.EXECUTING, null);

        when(library.requestSession(SESSION_ID, FixLibrary.NO_MESSAGE_REPLAY, FixLibrary.NO_MESSAGE_REPLAY,
                LibrarySessionRequests.TIMEOUT_MS)).thenReturn(noReplay);
        requests.request(library, SESSION_ID, false, 3, 0);
        verify(library).requestSession(SESSION_ID, FixLibrary.NO_MESSAGE_REPLAY, FixLibrary.NO_MESSAGE_REPLAY,
                LibrarySessionRequests.TIMEOUT_MS);

        assertThat(announced).as("each announcement is passed on").containsExactly(SESSION_ID, SESSION_ID,
                SESSION_ID);
        assertThat(requests.poll(library)).as("none answered yet").isZero();
        assertThat(requests.pending()).isEqualTo(3);
    }

    @Test
    @DisplayName("a session handed over whole, or not handed over, is done with")
    void aSessionHandedOverWholeOrNotHandedOverIsDoneWith() {
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.OK));
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.SEQUENCE_NUMBER_TOO_HIGH));
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.UNKNOWN_LIBRARY));
        ask(reply(Reply.State.TIMED_OUT, null));
        Reply<SessionReplyStatus> errored = reply(Reply.State.ERRORED, null);
        when(errored.error()).thenReturn(new IllegalStateException("gone"));
        ask(errored);

        assertThat(requests.poll(library)).isEqualTo(5);
        assertThat(requests.pending()).isZero();
        assertThat(requests.poll(library)).isZero();
    }

    /// T-0469: a session the engine does not know will not be handed back: the acceptor is told, so
    /// its sends stop waiting for it. A refusal for another reason (the library timed out) is not.
    @Test
    @DisplayName("a session the engine does not know is reported as not handed back")
    void aSessionTheEngineDoesNotKnowIsReportedAsNotHandedBack() {
        List<Long> unknown = new ArrayList<>();
        requests.onUnknownSession(unknown::add);
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.UNKNOWN_LIBRARY));
        requests.poll(library);
        assertThat(unknown).as("the library refused").isEmpty();
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.UNKNOWN_SESSION));
        requests.poll(library);
        assertThat(unknown).containsExactly(SESSION_ID);
    }

    @Test
    @DisplayName("a session handed over with messages missing has the client asked for the rest")
    void aSessionHandedOverWithMessagesMissingHasTheClientAskedForTheRest() {
        AbstractResendRequestEncoder resend = resendEncoder();
        Session session = session(resend, 200);
        when(session.trySend(resend)).thenReturn(-1L, 1L);
        received.received(LIBRARY_ID, SESSION_ID, 0, 126);
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.MISSING_MESSAGES));

        assertThat(requests.poll(library)).as("refused: asked again at the next poll").isZero();
        assertThat(requests.poll(library)).isEqualTo(1);
        verify(resend, times(2)).beginSeqNo(127);
        verify(resend, times(2)).endSeqNo(200);
        verify(session, times(2)).trySend(resend);
        assertThat(requests.pending()).isZero();
    }

    @Test
    @DisplayName("the client is asked from just after the last message replayed, whatever was taken since")
    void theClientIsAskedFromJustAfterTheLastMessageReplayedWhateverWasTakenSince() {
        AbstractResendRequestEncoder resend = resendEncoder();
        Session session = session(resend, 200);
        when(session.trySend(resend)).thenReturn(1L);
        received.receivedReplayed(LIBRARY_ID, SESSION_ID, 0, 20);
        received.received(LIBRARY_ID, SESSION_ID, 0, 126);
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.MISSING_MESSAGES));
        // The replay delivered 127 to 140, then the engine resumed the session as it answered: a live
        // message is taken before the answer is.
        received.receivedReplayed(LIBRARY_ID, SESSION_ID, 0, 127);
        received.receivedReplayed(LIBRARY_ID, SESSION_ID, 0, 140);
        received.received(LIBRARY_ID, SESSION_ID, 0, 199);
        assertThat(received.lastReplayed(SESSION_ID, 0)).isEqualTo(140);

        assertThat(requests.poll(library)).isEqualTo(1);
        verify(resend).beginSeqNo(141);
    }

    @Test
    @DisplayName("a request with no answer in time whose session is handed over has the client asked for the rest")
    void aRequestWithNoAnswerInTimeWhoseSessionIsHandedOverHasTheClientAskedForTheRest() {
        LibrarySessionRequests watching = new LibrarySessionRequests(received, announced::add,
                LibrarySessionRequests.WATCH_NANOS, LibrarySessionRequests.RESEND_NANOS);
        AbstractResendRequestEncoder resend = resendEncoder();
        Session session = session(resend, 200);
        when(session.trySend(resend)).thenReturn(1L);
        received.received(LIBRARY_ID, SESSION_ID, 0, 126);
        Reply<SessionReplyStatus> timedOut = reply(Reply.State.TIMED_OUT, null);
        when(library.requestSession(eq(SESSION_ID), anyInt(), anyInt(), eq(LibrarySessionRequests.TIMEOUT_MS)))
                .thenReturn(timedOut);
        watching.request(library, SESSION_ID, true, 3, 0);

        assertThat(watching.poll(library)).as("not handed over yet").isZero();
        // Artio hands the same session object back: the hand-over is told by the acquire handler.
        when(session.lastReceivedMsgSeqNum()).thenReturn(149);
        watching.acquired(session);
        when(session.lastReceivedMsgSeqNum()).thenReturn(200);
        assertThat(watching.poll(library)).as("handed over after the request timed out").isEqualTo(1);
        verify(resend).beginSeqNo(127);
        verify(resend).endSeqNo(149);
        assertThat(watching.pending()).isZero();
    }

    @Test
    @DisplayName("a new announcement of the session ends the watch of its earlier request")
    void aNewAnnouncementOfTheSessionEndsTheWatchOfItsEarlierRequest() {
        LibrarySessionRequests watching = new LibrarySessionRequests(received, announced::add,
                LibrarySessionRequests.WATCH_NANOS, LibrarySessionRequests.RESEND_NANOS);
        Reply<SessionReplyStatus> timedOut = reply(Reply.State.TIMED_OUT, null);
        when(library.requestSession(eq(SESSION_ID), anyInt(), anyInt(), eq(LibrarySessionRequests.TIMEOUT_MS)))
                .thenReturn(timedOut);
        watching.request(library, SESSION_ID, true, 3, 0);
        assertThat(watching.poll(library)).isZero();
        assertThat(watching.pending()).isEqualTo(1);

        Reply<SessionReplyStatus> executing = reply(Reply.State.EXECUTING, null);
        when(library.requestSession(eq(SESSION_ID), anyInt(), anyInt(), eq(LibrarySessionRequests.TIMEOUT_MS)))
                .thenReturn(executing);
        watching.request(library, SESSION_ID, true, 3, 0);
        assertThat(watching.pending()).as("the new request only").isEqualTo(1);
    }

    @Test
    @DisplayName("a request a later announcement superseded is not watched")
    void aRequestALaterAnnouncementSupersededIsNotWatched() {
        LibrarySessionRequests watching = new LibrarySessionRequests(received, announced::add,
                LibrarySessionRequests.WATCH_NANOS, LibrarySessionRequests.RESEND_NANOS);
        AbstractResendRequestEncoder resend = resendEncoder();
        Session session = session(resend, 200);
        Reply<SessionReplyStatus> executing = reply(Reply.State.EXECUTING, null);
        when(library.requestSession(eq(SESSION_ID), anyInt(), anyInt(), eq(LibrarySessionRequests.TIMEOUT_MS)))
                .thenReturn(executing);
        watching.request(library, SESSION_ID, true, 3, 0);
        Reply<SessionReplyStatus> ok = reply(Reply.State.COMPLETED, SessionReplyStatus.OK);
        when(library.requestSession(eq(SESSION_ID), anyInt(), anyInt(), eq(LibrarySessionRequests.TIMEOUT_MS)))
                .thenReturn(ok);
        watching.request(library, SESSION_ID, true, 3, 0);
        watching.acquired(session);
        // The first request's answer never comes: it times out after the later one's hand-over.
        when(executing.isExecuting()).thenReturn(false);
        when(executing.state()).thenReturn(Reply.State.TIMED_OUT);

        assertThat(watching.poll(library)).isEqualTo(2);
        verify(session, never()).trySend(any());
    }

    @Test
    @DisplayName("a resend request the session keeps refusing is tried while it is logged on")
    void aResendRequestTheSessionKeepsRefusingIsTriedWhileItIsLoggedOn() {
        LibrarySessionRequests brief = new LibrarySessionRequests(received, announced::add, 0L, 0L);
        AbstractResendRequestEncoder resend = resendEncoder();
        Session session = session(resend, 200);
        when(session.trySend(resend)).thenReturn(-1L);
        received.received(LIBRARY_ID, SESSION_ID, 0, 126);
        Reply<SessionReplyStatus> missing = reply(Reply.State.COMPLETED, SessionReplyStatus.MISSING_MESSAGES);
        when(library.requestSession(eq(SESSION_ID), anyInt(), anyInt(), eq(LibrarySessionRequests.TIMEOUT_MS)))
                .thenReturn(missing);
        brief.request(library, SESSION_ID, true, 3, 0);

        assertThat(brief.poll(library)).as("refused").isZero();
        assertThat(brief.poll(library)).as("refused past its time: still tried").isZero();
        assertThat(brief.poll(library)).isZero();
        when(session.state()).thenReturn(SessionState.DISCONNECTED);
        assertThat(brief.poll(library)).as("logged off").isEqualTo(1);
        verify(session, times(3)).trySend(resend);
        verify(session.fixDictionary()).makeResendRequestEncoder();
    }

    @Test
    @DisplayName("a request with messages missing keeps its range across a later hand-over")
    void aRequestWithMessagesMissingKeepsItsRangeAcrossALaterHandOver() {
        AbstractResendRequestEncoder resend = resendEncoder();
        Session session = session(resend, 179);
        when(session.trySend(resend)).thenReturn(-1L, 1L);
        received.received(LIBRARY_ID, SESSION_ID, 0, 126);
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.MISSING_MESSAGES));
        requests.acquired(session);
        received.receivedReplayed(LIBRARY_ID, SESSION_ID, 0, 130);
        assertThat(requests.poll(library)).as("refused").isZero();
        // Live messages are taken, then the session is announced and handed over again.
        received.received(LIBRARY_ID, SESSION_ID, 0, 190);
        ask(reply(Reply.State.EXECUTING, null));
        when(session.lastReceivedMsgSeqNum()).thenReturn(195);
        requests.acquired(session);

        assertThat(requests.poll(library)).as("the earlier request is sent").isEqualTo(1);
        verify(resend, times(2)).beginSeqNo(131);
        verify(resend, times(2)).endSeqNo(179);
        assertThat(requests.pending()).as("the later request").isEqualTo(1);
    }

    @Test
    @DisplayName("the resend ends at the session's last received number at the hand-over")
    void theResendEndsAtTheSessionsLastReceivedNumberAtTheHandOver() {
        AbstractResendRequestEncoder resend = resendEncoder();
        Session session = session(resend, 179);
        when(session.trySend(resend)).thenReturn(1L);
        received.received(LIBRARY_ID, SESSION_ID, 0, 126);
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.MISSING_MESSAGES));
        requests.acquired(session);
        received.receivedReplayed(LIBRARY_ID, SESSION_ID, 0, 130);
        // Live messages come after the hand-over, taken or held: Artio's number moves on past them.
        when(session.lastReceivedMsgSeqNum()).thenReturn(200);

        assertThat(requests.poll(library)).isEqualTo(1);
        verify(resend).beginSeqNo(131);
        verify(resend).endSeqNo(179);
    }

    @Test
    @DisplayName("nothing is asked when the replay reached the end of what the engine held")
    void nothingIsAskedWhenTheReplayReachedTheEndOfWhatTheEngineHeld() {
        AbstractResendRequestEncoder resend = resendEncoder();
        Session session = session(resend, 130);
        received.received(LIBRARY_ID, SESSION_ID, 0, 126);
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.MISSING_MESSAGES));
        requests.acquired(session);
        received.receivedReplayed(LIBRARY_ID, SESSION_ID, 0, 130);
        when(session.lastReceivedMsgSeqNum()).thenReturn(200);

        assertThat(requests.poll(library)).isEqualTo(1);
        verify(session, never()).trySend(any());
    }

    @Test
    @DisplayName("with nothing taken since the hand-over the client is asked from where the replay began")
    void withNothingTakenTheClientIsAskedFromWhereTheReplayBegan() {
        AbstractResendRequestEncoder resend = resendEncoder();
        Session session = session(resend, 200);
        when(session.trySend(resend)).thenReturn(1L);
        Reply<SessionReplyStatus> notLogging = reply(Reply.State.COMPLETED,
                SessionReplyStatus.INVALID_CONFIGURATION_NOT_LOGGING_MESSAGES);
        when(library.requestSession(SESSION_ID, 3, 0, LibrarySessionRequests.TIMEOUT_MS)).thenReturn(notLogging);
        requests.request(library, SESSION_ID, true, 3, 0);

        assertThat(requests.poll(library)).isEqualTo(1);
        verify(resend).beginSeqNo(3);
    }

    @Test
    @DisplayName("the client is not asked when nothing is missing, the session is not held, or no replay was asked")
    void theClientIsNotAskedWhenNothingIsMissingOrTheSessionIsNotHeldOrNoReplayWasAsked() {
        AbstractResendRequestEncoder resend = resendEncoder();
        Session session = session(resend, 126);
        received.received(LIBRARY_ID, SESSION_ID, 0, 126);
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.MISSING_MESSAGES));
        assertThat(requests.poll(library)).as("everything taken").isEqualTo(1);

        when(library.sessions()).thenReturn(List.of());
        ask(reply(Reply.State.COMPLETED, SessionReplyStatus.MISSING_MESSAGES));
        assertThat(requests.poll(library)).as("not held").isEqualTo(1);

        Reply<SessionReplyStatus> missingNoReplay = reply(Reply.State.COMPLETED,
                SessionReplyStatus.MISSING_MESSAGES);
        when(library.requestSession(SESSION_ID, FixLibrary.NO_MESSAGE_REPLAY, FixLibrary.NO_MESSAGE_REPLAY,
                LibrarySessionRequests.TIMEOUT_MS)).thenReturn(missingNoReplay);
        requests.request(library, SESSION_ID, false, 3, 0);
        assertThat(requests.poll(library)).as("no replay asked").isEqualTo(1);

        verify(session, never()).trySend(any());
    }

    private void ask(final Reply<SessionReplyStatus> reply) {
        when(library.requestSession(eq(SESSION_ID), anyInt(), anyInt(), eq(LibrarySessionRequests.TIMEOUT_MS)))
                .thenReturn(reply);
        requests.request(library, SESSION_ID, true, 3, 0);
    }

    private Session session(final AbstractResendRequestEncoder resend, final int lastReceivedMsgSeqNum) {
        FixDictionary dictionary = mock(FixDictionary.class);
        when(dictionary.makeResendRequestEncoder()).thenReturn(resend);
        Session session = mock(Session.class);
        when(session.id()).thenReturn(SESSION_ID);
        when(session.sequenceIndex()).thenReturn(0);
        when(session.lastReceivedMsgSeqNum()).thenReturn(lastReceivedMsgSeqNum);
        when(session.fixDictionary()).thenReturn(dictionary);
        Session other = mock(Session.class);
        when(other.id()).thenReturn(SESSION_ID + 1);
        when(library.sessions()).thenReturn(List.of(other, session));
        return session;
    }

    private static AbstractResendRequestEncoder resendEncoder() {
        AbstractResendRequestEncoder resend = mock(AbstractResendRequestEncoder.class);
        when(resend.beginSeqNo(anyInt())).thenReturn(resend);
        when(resend.endSeqNo(anyInt())).thenReturn(resend);
        return resend;
    }

    @SuppressWarnings("unchecked")
    private static Reply<SessionReplyStatus> reply(final Reply.State state, final @Nullable SessionReplyStatus status) {
        Reply<SessionReplyStatus> reply = mock(Reply.class);
        when(reply.state()).thenReturn(state);
        when(reply.isExecuting()).thenReturn(state == Reply.State.EXECUTING);
        when(reply.hasCompleted()).thenReturn(state == Reply.State.COMPLETED);
        doReturn(status).when(reply).resultIfPresent();
        return reply;
    }
}
