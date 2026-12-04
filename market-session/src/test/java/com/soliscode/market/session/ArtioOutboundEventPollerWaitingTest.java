/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0513 (ADR 056, section 5) — the outbound poller of a gateway on a matching cluster: a report
/// of a session that is off is not sent and the session is owed it (its cancel still releases the
/// cancel-all gate), one of a session whose Logon is on its way is held as it was made, one of a
/// session that is on is sent and remembered as the last sent, and a send that fails turns the
/// session off, with no session held offline, and tells the send-failure listener. At a Logon the
/// session's fetched tail is sent in order on the poller's thread, marked `PossResend=Y` up to the
/// gateway's fence record, then the held reports, and then the session goes on.
@Tag("unit")
class ArtioOutboundEventPollerWaitingTest {

    private static final long ORDER_ID = (1L << 48) | 9L;
    private static final String OWNER = "CLIENT1";
    private static final long INCARNATION = 0xA1L;
    private static final long FENCE = 90L;
    private static final long WAIT_MILLIS = 5_000L;

    private final OrderContextStore store = new OrderContextStore();
    private final Map<Integer, OrderEntrySink> byId = new HashMap<>();
    private final Map<String, OrderEntrySink> byParticipant = new HashMap<>();
    private final Map<String, OrderEntrySink> offline = new HashMap<>();
    private final PendingCancelAllRegistry pendingCancelAll = mock(PendingCancelAllRegistry.class);
    private final ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
    private final ArtioExecutionReportBuilder builder = mock(ArtioExecutionReportBuilder.class);
    private final WaitingReports waiting = new WaitingReports(2);
    private final List<WaitingReports.Place> places = new ArrayList<>();
    private final List<String> failures = new CopyOnWriteArrayList<>();
    private final AtomicInteger made = new AtomicInteger();
    private ArtioOutboundEventPoller poller;
    private boolean started;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(builder.acceptOnce(any(), anyInt())).thenReturn(true);
        // Each report that is made has an ExecID of its own, so that a kept copy can be told from the view.
        when(builder.fill(any(), any(), anyInt(), any(), anyBoolean())).thenAnswer(invocation -> {
            invocation.<MutableOeExecReportView>getArgument(3).execId("EX-" + made.incrementAndGet());
            return true;
        });
        doAnswer(invocation -> {
            invocation.<MutableOeExecReportView>getArgument(2).execId("AGAIN");
            return null;
        }).when(builder).fillAgain(any(), any(), any());
        poller = new ArtioOutboundEventPoller(mock(Transport.class), store, builder, new HashMap<>(),
                pendingCancelAll, null, null, null, new SessionTradingStateCache(), acceptor,
                participant -> null, mock(OeOutboundSender.class));
        poller.setOrderEntrySinks(byId::get, byParticipant::get);
        poller.setOfflineSinks(offline::get);
        poller.setSendFailureListener(failures::add);
        store.put(order());
        waiting.start(List.of(new WaitingReports.Place(INCARNATION, 100L), new WaitingReports.Place(INCARNATION, 40L)),
                new long[] {FENCE, 35L});
    }

    @AfterEach
    void tearDown() {
        if (started) {
            poller.stop();
        }
    }

    // ------------------------------------------------------------ the live route

    @Test
    @DisplayName("a report of a session that is off is not sent, to the live sink or to one held offline, and "
            + "the session is owed it; its cancel still releases the cancel-all gate")
    void aReportOfASessionThatIsOffIsNotSent() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        RecordingSink away = new RecordingSink(false);
        byId.put(1, live);
        offline.put(OWNER, away);

        route(event(ExecType.FILL), 0, 101L);
        assertThat(live.sent).isEmpty();
        assertThat(away.sent).isEmpty();
        assertThat(waiting.notSent(OWNER)).isEqualTo(1L);
        assertThat(waiting.owed(OWNER)).isTrue();
        verify(pendingCancelAll, never()).decrementByParticipant(OWNER);

        route(event(ExecType.CANCELLED), 0, 102L);
        assertThat(live.sent).isEmpty();
        assertThat(waiting.notSent(OWNER)).isEqualTo(2L);
        verify(pendingCancelAll).decrementByParticipant(OWNER);
        verify(acceptor, never()).recordMassCancelConfirmation(ORDER_ID);
        assertThat(failures).as("nothing was sent: no send failed").isEmpty();
    }

    @Test
    @DisplayName("a report of a session that is on is sent, and the next tail starts after it")
    void aReportOfASessionThatIsOnIsSent() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byId.put(1, live);
        turnOn();

        route(event(ExecType.FILL), 0, 101L);

        assertThat(live.sent).containsExactly("report N 0 101");
        assertThat(waiting.notSent(OWNER)).isZero();
        assertThat(waiting.owed(OWNER)).isFalse();
        assertThat(failures).isEmpty();
        // What the gateway sent itself is not in the session's next tail.
        waiting.off(OWNER);
        assertThat(waiting.now(OWNER)).isEqualTo(WaitingReports.Now.NOT_SENT);
        assertThat(waiting.logon(OWNER, false, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        assertThat(places).as("the gateway's place moved with the event")
                .containsExactly(new WaitingReports.Place(INCARNATION, 101L),
                        new WaitingReports.Place(INCARNATION, 40L));
        fetched(report(0, 100L, null), report(0, 101L, null), report(0, 102L, null),
                report(1, 1L, null));
        assertThat(Objects.requireNonNull(waiting.take(OWNER)).tail()).extracting(WaitingReports.Report::recordNumber)
                .containsExactly(102L, 1L);
    }

    @Test
    @DisplayName("a send that fails turns the session off and owed, and the session is told to end: the report "
            + "waits, and no session held offline is used")
    void aFailedSendTurnsTheSessionOff() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        live.result = -1L;
        RecordingSink away = new RecordingSink(false);
        byId.put(1, live);
        offline.put(OWNER, away);
        turnOn();

        route(event(ExecType.FILL), 0, 101L);
        assertThat(live.sent).containsExactly("report N 0 101");
        assertThat(away.sent).isEmpty();
        assertThat(waiting.notSent(OWNER)).isEqualTo(1L);
        assertThat(waiting.owed(OWNER)).isTrue();
        assertThat(failures).as("the session must not stay logged on while its reports wait").containsExactly(OWNER);
        assertThat(waiting.lacking(OWNER, List.of(report(0, 101L, null)))).as("the report is in its next tail")
                .hasSize(1);

        live.result = 0L;
        route(event(ExecType.FILL), 0, 102L);
        assertThat(live.sent).as("off from the failed send on").hasSize(1);
        assertThat(waiting.notSent(OWNER)).isEqualTo(2L);
        assertThat(failures).as("told once: nothing more was sent to it").hasSize(1);
    }

    @Test
    @DisplayName("a report that the session's dialect cannot encode is passed: the session stays on, is not told "
            + "to end, and its next tail starts after the report")
    void aReportThatCannotBeEncodedIsPassed() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        live.result = OeOutboundSender.ENCODE_FAILED;
        byId.put(1, live);
        turnOn();

        route(event(ExecType.FILL), 0, 101L);

        assertThat(live.sent).containsExactly("report N 0 101");
        assertThat(failures).isEmpty();
        assertThat(waiting.owed(OWNER)).isFalse();
        assertThat(waiting.now(OWNER)).as("still on").isEqualTo(WaitingReports.Now.SEND);
        assertThat(waiting.lacking(OWNER, List.of(report(0, 101L, null), report(0, 102L, null))))
                .as("it can never be sent: it is not fetched again")
                .extracting(WaitingReports.Report::recordNumber).containsExactly(102L);
        live.result = 0L;
        route(event(ExecType.FILL), 0, 102L);
        assertThat(live.sent).containsExactly("report N 0 101", "report N 0 102");
    }

    @Test
    @DisplayName("a session that is on and has no connection any more is turned off, and its report waits")
    void aSessionThatIsOnWithNoSinkIsTurnedOff() {
        poller.setWaitingReports(waiting);
        RecordingSink away = new RecordingSink(false);
        offline.put(OWNER, away);
        turnOn();

        route(event(ExecType.CANCELLED), 0, 101L);

        assertThat(away.sent).as("no session is held offline on a matching cluster").isEmpty();
        assertThat(waiting.notSent(OWNER)).isEqualTo(1L);
        assertThat(waiting.owed(OWNER)).isTrue();
        verify(pendingCancelAll).decrementByParticipant(OWNER);
        assertThat(waiting.now(OWNER)).as("off").isEqualTo(WaitingReports.Now.NOT_SENT);
    }

    @Test
    @DisplayName("a session that keeps its own reports (its sink is not live) is given them while it is on")
    void aSinkThatIsNotLiveKeepsItsReports() {
        poller.setWaitingReports(waiting);
        RecordingSink fixp = new RecordingSink(false);
        byId.put(1, fixp);
        waiting.alwaysOn(OWNER);

        route(event(ExecType.FILL), 1, 41L);

        assertThat(fixp.sent).containsExactly("report N 1 41");
        assertThat(waiting.notSent(OWNER)).isZero();
    }

    @Test
    @DisplayName("an event that makes no report is not counted, and is not held for a pending session")
    void anEventWithNoReportIsNotCounted() {
        poller.setWaitingReports(waiting);
        doReturn(false).when(builder).fill(any(), any(), anyInt(), any(), anyBoolean());
        RecordingSink live = new RecordingSink(true);
        byId.put(1, live);
        byParticipant.put(OWNER, live);

        route(event(ExecType.FILL), 0, 101L);

        assertThat(waiting.notSent(OWNER)).isZero();
        assertThat(waiting.owed(OWNER)).isFalse();
        assertThat(live.sent).isEmpty();

        waiting.logon(OWNER, true, places);
        fetched();
        route(event(ExecType.FILL), 0, 102L);
        After after = new After();
        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);
        assertThat(live.sent).as("nothing was held").isEmpty();
        assertThat(after.calls).containsExactly("on");
    }

    @Test
    @DisplayName("a report of a session whose Logon is on its way is held as it was made, and sent after the "
            + "tail, in the output's order; a held cancel's report then confirms its mass cancel; then the "
            + "session is on")
    void aReportOfAPendingSessionIsHeldAndSentAfterTheTail() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byId.put(1, live);
        byParticipant.put(OWNER, live);
        doAnswer(invocation -> live.sent.add("mass cancel confirmed")).when(acceptor)
                .recordMassCancelConfirmation(ORDER_ID);
        waiting.logon(OWNER, true, places); // as of record 100 of shard 0, 40 of shard 1

        route(event(ExecType.FILL), 0, 101L);
        route(event(ExecType.CANCELLED), 0, 102L);
        route(event(ExecType.FILL), 1, 41L);

        assertThat(live.sent).as("held, not sent: the tail goes first").isEmpty();
        assertThat(waiting.notSent(OWNER)).isZero();
        // The held cancel counts against the participant's CancelAll gate at once: its Logon is
        // refused at the registration while the gate is closed.
        verify(pendingCancelAll).decrementByParticipant(OWNER);
        verify(acceptor, never()).recordMassCancelConfirmation(ORDER_ID);

        fetched(new WaitingReports.Report(0, 95L, event(ExecType.FILL), order()));
        After after = new After();
        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(live.sent).containsExactly("report N 0 95", "report N 0 101", "report N 0 102",
                "mass cancel confirmed", "report N 1 41");
        assertThat(live.execIds).as("each held report is the copy made when it was read, not the poller's view")
                .containsExactly("AGAIN", "EX-1", "EX-2", "EX-3");
        verify(acceptor).recordMassCancelConfirmation(ORDER_ID);
        assertThat(after.calls).containsExactly("on");
        assertThat(failures).isEmpty();
        assertThat(waiting.owed(OWNER)).isFalse();

        route(event(ExecType.FILL), 0, 103L);
        assertThat(live.sent).as("on: sent as it comes").endsWith("report N 0 103").hasSize(6);
        assertThat(waiting.lacking(OWNER, List.of(report(0, 102L, null), report(0, 104L, null), report(1, 41L, null))))
                .as("the held reports count as sent by this gateway")
                .extracting(WaitingReports.Report::recordNumber).containsExactly(104L);
    }

    @Test
    @DisplayName("the answer to a refused cancel is not sent to a session that is off: the session is owed it")
    void aRefusalOfASessionThatIsOffIsNotSent() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        RecordingSink away = new RecordingSink(false);
        byId.put(1, live);
        offline.put(OWNER, away);
        pendingCancel("CXL-1");

        route(refusal(), 0, 101L);

        assertThat(live.sent).isEmpty();
        assertThat(away.sent).isEmpty();
        assertThat(waiting.notSent(OWNER)).isEqualTo(1L);
        assertThat(waiting.owed(OWNER)).isTrue();
        assertThat(failures).isEmpty();
        assertThat(Objects.requireNonNull(store.get(ORDER_ID)).pendingRequest()).as("the request is let go").isNull();
    }

    @Test
    @DisplayName("the answer to a refused cancel is sent to a session that is on; one that it does not take turns "
            + "it off and tells it to end; with no sink it waits")
    void aRefusalOfASessionThatIsOn() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byId.put(1, live);
        turnOn();
        pendingCancel("CXL-1");
        route(refusal(), 0, 101L);
        assertThat(live.sent).containsExactly("cancelReject 0 101");
        assertThat(waiting.notSent(OWNER)).isZero();
        assertThat(waiting.lacking(OWNER, List.of(report(0, 101L, null)))).as("sent: not in its next tail").isEmpty();

        live.result = -1L;
        pendingCancel("CXL-2");
        route(refusal(), 0, 102L);
        assertThat(live.sent).hasSize(2);
        assertThat(waiting.notSent(OWNER)).as("not taken: it waits").isEqualTo(1L);
        assertThat(waiting.owed(OWNER)).isTrue();
        assertThat(waiting.now(OWNER)).as("off").isEqualTo(WaitingReports.Now.NOT_SENT);
        assertThat(failures).containsExactly(OWNER);

        // On again, with no connection.
        turnOn();
        byId.clear();
        offline.put(OWNER, new RecordingSink(false));
        pendingCancel("CXL-3");
        route(refusal(), 0, 103L);
        assertThat(waiting.owed(OWNER)).as("no sink: it waits").isTrue();
        assertThat(waiting.take(OWNER)).as("off: not pending").isNull();
        assertThat(((RecordingSink) offline.get(OWNER)).sent).isEmpty();
        assertThat(failures).as("no session to tell").hasSize(1);
    }

    @Test
    @DisplayName("the answer to a refused cancel of a session whose Logon is on its way is held as it was made, "
            + "and sent after the tail")
    void aRefusalOfAPendingSessionIsHeld() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byId.put(1, live);
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);

        pendingCancel("CXL-1");
        route(refusal(), 0, 101L);
        pendingCancel("CXL-2");
        route(refusal(), 0, 102L);

        assertThat(live.sent).isEmpty();
        assertThat(waiting.notSent(OWNER)).isZero();
        assertThat(Objects.requireNonNull(store.get(ORDER_ID)).pendingRequest()).as("the request is let go").isNull();

        fetched();
        After after = new After();
        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(live.sent).containsExactly("cancelReject 0 101", "cancelReject 0 102");
        assertThat(live.rejects).as("each is the copy made when it was read: the second did not overwrite the first")
                .containsExactly("CXL-1/ORD-9", "CXL-2/ORD-9");
        assertThat(after.calls).containsExactly("on");
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("without the waiting reports a failed send still goes to the session held offline, and the "
            + "send-failure listener is not told")
    void withoutWaitingReportsTheOfflineSessionIsUsed() {
        RecordingSink live = new RecordingSink(true);
        live.result = -1L;
        RecordingSink away = new RecordingSink(false);
        byId.put(1, live);
        offline.put(OWNER, away);

        route(event(ExecType.FILL), 0, 101L);

        assertThat(away.sent).containsExactly("report N 0 101");
        assertThat(failures).isEmpty();
    }

    // ------------------------------------------------------------ a Logon's tail

    @Test
    @DisplayName("with no waiting reports set the session is on at once")
    void withNoWaitingReportsTheSessionIsOnAtOnce() {
        After after = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(after.calls).containsExactly("on");
    }

    @Test
    @DisplayName("a participant with no sink is turned off, and stays owed")
    void aParticipantWithNoSinkIsTurnedOff() {
        poller.setWaitingReports(waiting);
        waiting.logon(OWNER, true, places);
        After after = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(after.calls).containsExactly("off");
        assertThat(waiting.on(OWNER)).as("not pending any more").isFalse();
        assertThat(waiting.owed(OWNER)).isTrue();
    }

    @Test
    @DisplayName("the tail is sent in order: marked PossResend up to the fence record, a refusal as a cancel "
            + "reject, a report with no order skipped; then the session is on")
    void theTailIsSentInOrder() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byParticipant.put(OWNER, live);
        MutableOrderContext after = order();
        MatchingEvent fill = event(ExecType.FILL);
        MatchingEvent late = event(ExecType.CANCELLED);
        waiting.logon(OWNER, true, places);
        fetched(
                new WaitingReports.Report(0, 80L, fill, after),
                new WaitingReports.Report(0, 85L, refusal(), after),
                new WaitingReports.Report(0, FENCE, fill, after),
                new WaitingReports.Report(0, 91L, refusal(), after),
                new WaitingReports.Report(0, 95L, late, after),
                new WaitingReports.Report(0, 96L, fill, null),
                new WaitingReports.Report(1, 35L, fill, after),
                new WaitingReports.Report(1, 36L, fill, after));
        After done = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), done);

        assertThat(live.sent).containsExactly("report Y 0 80", "cancelRejectAgain 0 85", "report Y 0 90",
                "cancelReject 0 91", "report N 0 95", "report Y 1 35", "report N 1 36");
        assertThat(live.rejects).as("the request's ClOrdID is the event's, the order's the one after it")
                .containsExactly("ORD-9/ORD-9", "ORD-9/ORD-9");
        verify(builder).fillAgain(eq(late), eq(after), any());
        verify(builder, never()).fill(any(), any(), anyInt(), any(), anyBoolean());
        verify(acceptor, never()).recordMassCancelConfirmation(ORDER_ID);
        assertThat(done.calls).containsExactly("on");
        assertThat(waiting.now(OWNER)).as("on: its reports are sent as they come").isEqualTo(WaitingReports.Now.SEND);
    }

    @Test
    @DisplayName("a tail's refusal of a cancel that the venue made itself (no ClOrdID) is skipped, and what "
            + "follows it is sent")
    void aTailRefusalWithNoClOrdIdIsSkipped() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byParticipant.put(OWNER, live);
        MutableOrderContext after = order();
        MatchingEvent empty = refusal();
        when(empty.clOrdId()).thenReturn("");
        MatchingEvent none = refusal();
        when(none.clOrdId()).thenReturn(null);
        waiting.logon(OWNER, true, places);
        fetched(
                new WaitingReports.Report(0, 93L, empty, after),
                new WaitingReports.Report(0, 94L, none, after),
                new WaitingReports.Report(0, 95L, refusal(), after),
                new WaitingReports.Report(0, 96L, event(ExecType.FILL), after));
        After done = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), done);

        assertThat(live.sent).as("the participant asked for nothing: no reject for records 93 and 94")
                .containsExactly("cancelReject 0 95", "report N 0 96");
        assertThat(done.calls).as("a skipped report does not end the sending").containsExactly("on");
    }

    @Test
    @DisplayName("a report of the tail that cannot be encoded is passed, and what follows it is sent")
    void aTailReportThatCannotBeEncodedIsPassed() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        live.failOn = "report N 0 95";
        live.failWith = OeOutboundSender.ENCODE_FAILED;
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);
        fetched(new WaitingReports.Report(0, 95L, event(ExecType.FILL), order()),
                new WaitingReports.Report(0, 96L, event(ExecType.FILL), order()));
        After after = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(live.sent).containsExactly("report N 0 95", "report N 0 96");
        assertThat(after.calls).containsExactly("on");
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("a report of the tail that the session does not take ends the sending: the session is off, owed "
            + "and told to end, and the held reports are not sent")
    void aTailReportThatIsNotTakenTurnsTheSessionOff() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        live.result = -1L;
        byId.put(1, live);
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);
        fetched(new WaitingReports.Report(0, 95L, event(ExecType.FILL), order()),
                new WaitingReports.Report(0, 96L, event(ExecType.FILL), order()));
        route(event(ExecType.FILL), 0, 101L);
        After after = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(live.sent).containsExactly("report N 0 95");
        assertThat(after.calls).containsExactly("off");
        assertThat(failures).containsExactly(OWNER);
        assertThat(waiting.notSent(OWNER)).isEqualTo(1L);
        assertThat(waiting.owed(OWNER)).isTrue();
        assertThat(waiting.logon(OWNER, false, places)).as("its first Logon came to nothing")
                .isEqualTo(WaitingReports.Logon.MUST_RESET);
        assertThat(waiting.logon(OWNER, true, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
    }

    @Test
    @DisplayName("a held report that the session does not take ends the sending: the session is off, owed and "
            + "told to end, and its next tail starts after the last report that it took")
    void aHeldReportThatIsNotTakenTurnsTheSessionOff() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        live.failOn = "report N 0 102";
        byId.put(1, live);
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);
        fetched(new WaitingReports.Report(0, 95L, event(ExecType.FILL), order()));
        route(event(ExecType.FILL), 0, 101L);
        route(event(ExecType.FILL), 0, 102L);
        route(event(ExecType.FILL), 0, 103L);
        After after = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(live.sent).containsExactly("report N 0 95", "report N 0 101", "report N 0 102");
        assertThat(after.calls).containsExactly("off");
        assertThat(failures).containsExactly(OWNER);
        assertThat(waiting.owed(OWNER)).isTrue();
        assertThat(waiting.now(OWNER)).as("off").isEqualTo(WaitingReports.Now.NOT_SENT);
        assertThat(waiting.lacking(OWNER, List.of(report(0, 101L, null), report(0, 102L, null),
                report(0, 103L, null)))).extracting(WaitingReports.Report::recordNumber).containsExactly(102L, 103L);
    }

    @Test
    @DisplayName("a session that went off while its tail was fetched is sent nothing")
    void aSessionThatWentOffIsSentNothing() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);
        fetched(new WaitingReports.Report(0, 95L, event(ExecType.FILL), order()));
        waiting.off(OWNER);
        After after = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(live.sent).isEmpty();
        assertThat(after.calls).as("it ended: there were not too many").containsExactly("off");
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("a session that is registered before the tail that its Logon needs is fetched is sent nothing, "
            + "not even what was held: it is off and owed, and not for too many reports")
    void aSessionRegisteredBeforeItsTailIsFetchedIsSentNothing() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byId.put(1, live);
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);
        route(event(ExecType.FILL), 0, 101L);
        After after = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(live.sent).as("the held report must follow the tail, which is not there").isEmpty();
        assertThat(after.calls).containsExactly("off");
        assertThat(waiting.owed(OWNER)).isTrue();
        assertThat(waiting.now(OWNER)).isEqualTo(WaitingReports.Now.NOT_SENT);
        assertThat(waiting.logon(OWNER, true, places)).as("its next Logon fetches the tail")
                .isEqualTo(WaitingReports.Logon.FETCH_TAIL);
    }

    @Test
    @DisplayName("a session that is on already (a new connection took the place of the first) is on at once: "
            + "nothing is sent, and nothing of its reports changes")
    void aSessionThatIsOnAlreadyIsOnAtOnce() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byId.put(1, live);
        turnOn();
        route(event(ExecType.FILL), 0, 101L);
        After after = new After();

        // No sink by participant: it would be turned off if it were looked at.
        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(after.calls).containsExactly("on");
        assertThat(live.sent).as("only the live report from before").containsExactly("report N 0 101");
        assertThat(waiting.isOn(OWNER)).isTrue();
        assertThat(waiting.owed(OWNER)).isFalse();
        assertThat(waiting.lacking(OWNER, List.of(report(0, 101L, null), report(0, 102L, null))))
                .as("what it was sent is still known").extracting(WaitingReports.Report::recordNumber)
                .containsExactly(102L);
        route(event(ExecType.FILL), 0, 102L);
        assertThat(live.sent).as("still on").hasSize(2);
    }

    @Test
    @DisplayName("a session that ends while its waiting reports are sent does not go on")
    void aSessionThatEndsDuringTheSendingDoesNotGoOn() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        live.duringSend = () -> waiting.off(OWNER);
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);
        fetched(new WaitingReports.Report(0, 95L, event(ExecType.FILL), order()));
        After after = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(live.sent).containsExactly("report N 0 95");
        assertThat(after.calls).containsExactly("off");
        assertThat(waiting.now(OWNER)).isEqualTo(WaitingReports.Now.NOT_SENT);
        assertThat(waiting.owed(OWNER)).as("a Logon that came to nothing leaves it owed").isTrue();
    }

    @Test
    @DisplayName("more reports than are held during a Logon: nothing is sent, the session is off and owed, and "
            + "what follows is told that there were too many")
    void moreReportsThanAreHeldEndTheLogon() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);
        fetched(new WaitingReports.Report(0, 95L, event(ExecType.FILL), order()));
        MutableOeExecReportView view = new MutableOeExecReportView();
        for (int i = 0; i <= WaitingReports.HELD_LIMIT; i++) {
            waiting.hold(OWNER, 0, 101L + i, view, 0L);
        }
        After after = new After();

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);

        assertThat(live.sent).isEmpty();
        assertThat(after.calls).containsExactly("off tooMany");
        assertThat(waiting.overflowed(OWNER)).isTrue();
        assertThat(waiting.owed(OWNER)).isTrue();
        assertThat(waiting.now(OWNER)).as("off").isEqualTo(WaitingReports.Now.NOT_SENT);
        assertThat(waiting.logon(OWNER, true, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
    }

    // ------------------------------------------------------------ on the poller's thread

    @Test
    @DisplayName("work between two events runs on the poller's thread, and one that throws does not stop the next")
    void workBetweenEventsRunsOnThePollersThread() throws InterruptedException {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);
        fetched(new WaitingReports.Report(0, 95L, event(ExecType.FILL), order()));
        AtomicReference<String> thread = new AtomicReference<>();
        CountDownLatch on = new CountDownLatch(1);
        After after = new After() {
            @Override
            public void on() {
                super.on();
                thread.set(Thread.currentThread().getName());
                on.countDown();
            }
        };
        poller.betweenEvents(() -> {
            throw new IllegalStateException("broken work");
        });
        poller.sendWaitingBetweenEvents(OWNER, waiting.attempt(OWNER), after);
        assertThat(after.calls).as("not on the caller's thread").isEmpty();

        startPoller();

        assertThat(on.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
        assertThat(thread.get()).isEqualTo("artio-outbound-event-poller");
        assertThat(live.sent).containsExactly("report N 0 95");
    }

    @Test
    @DisplayName("a session that keeps its own reports is given its tail, marked up to the fence record, and "
            + "what follows is always run: with no sink, with no waiting reports, and when the sink throws")
    void aTailIsGivenAndWhatFollowsIsAlwaysRun() throws InterruptedException {
        ArtioOutboundEventPoller bare = poller;
        List<Boolean> taken = new CopyOnWriteArrayList<>();
        CountDownLatch unset = new CountDownLatch(1);
        bare.giveTailBetweenEvents(OWNER, List.of(), all -> {
            taken.add(all);
            unset.countDown();
        }); // no waiting reports yet
        RecordingSink fixp = new RecordingSink(false);
        byParticipant.put(OWNER, fixp);
        startPoller();
        assertThat(unset.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();

        poller.setWaitingReports(waiting);
        CountDownLatch given = new CountDownLatch(1);
        poller.giveTailBetweenEvents(OWNER, List.of(new WaitingReports.Report(0, 80L, event(ExecType.FILL), order()),
                new WaitingReports.Report(0, 95L, event(ExecType.FILL), order())), all -> {
            taken.add(all);
            given.countDown();
        });
        assertThat(given.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
        assertThat(fixp.sent).containsExactly("report Y 0 80", "report N 0 95");

        // The same tail again (a read-back that started again), with one more report: only that one is given.
        CountDownLatch twice = new CountDownLatch(1);
        poller.giveTailBetweenEvents(OWNER, List.of(new WaitingReports.Report(0, 80L, event(ExecType.FILL), order()),
                new WaitingReports.Report(0, 95L, event(ExecType.FILL), order()),
                new WaitingReports.Report(0, 97L, event(ExecType.FILL), order())), all -> {
            taken.add(all);
            twice.countDown();
        });
        assertThat(twice.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
        assertThat(fixp.sent).as("what was given before is given once")
                .containsExactly("report Y 0 80", "report N 0 95", "report N 0 97");

        CountDownLatch nobody = new CountDownLatch(1);
        poller.giveTailBetweenEvents("NOBODY", List.of(new WaitingReports.Report(0, 80L, event(ExecType.FILL),
                order())), all -> {
            taken.add(all);
            nobody.countDown();
        });
        assertThat(nobody.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();

        OrderEntrySink throwing = mock(OrderEntrySink.class);
        when(throwing.report(any(), anyBoolean(), anyInt(), org.mockito.ArgumentMatchers.anyLong()))
                .thenThrow(new IllegalStateException("no store"));
        byParticipant.put("BROKEN", throwing);
        CountDownLatch broken = new CountDownLatch(1);
        poller.giveTailBetweenEvents("BROKEN", List.of(new WaitingReports.Report(0, 80L, event(ExecType.FILL),
                order())), all -> {
            taken.add(all);
            broken.countDown();
        });
        assertThat(broken.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();

        // A store that is full takes the report and drops an older one: the tail is not held whole.
        RecordingSink full = new RecordingSink(false);
        full.duringSend = full.dropped::incrementAndGet;
        byParticipant.put("FULL", full);
        CountDownLatch dropped = new CountDownLatch(1);
        poller.giveTailBetweenEvents("FULL", List.of(new WaitingReports.Report(0, 80L, event(ExecType.FILL),
                order())), all -> {
            taken.add(all);
            dropped.countDown();
        });
        assertThat(dropped.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
        assertThat(full.sent).hasSize(1);

        CountDownLatch next = new CountDownLatch(1);
        poller.betweenEvents(next::countDown);
        assertThat(next.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)).as("the loop goes on").isTrue();
        assertThat(taken).as("taken in full only where the session has a sink and took every report: not with "
                + "no waiting reports set, no sink, or a sink that throws")
                .containsExactly(false, true, true, false, false, false);
    }

    // ------------------------------------------------------------ a batch at a time

    @Test
    @DisplayName("a long tail is sent a batch at a time, between the events; what is held meanwhile is sent "
            + "after it, and only then is the session on")
    void aLongTailIsSentABatchAtATime() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byParticipant.put(OWNER, live);
        byId.put(1, live);
        waiting.logon(OWNER, true, places);
        fetched(longTail(600));
        After after = new After();
        int batch = ArtioOutboundEventPoller.WAITING_BATCH;

        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);
        assertThat(live.sent).as("one batch").hasSize(batch);
        assertThat(after.calls).isEmpty();

        route(event(ExecType.FILL), 0, 2_000L); // an event between two batches: the session's report is held
        assertThat(live.sent).hasSize(batch);

        poller.runBetweenEvents();
        assertThat(live.sent).as("one more batch for each turn").hasSize(2 * batch);
        poller.runBetweenEvents();
        assertThat(live.sent).as("the tail's end; the held report has the next turn").hasSize(600);
        assertThat(after.calls).isEmpty();
        assertThat(waiting.isOn(OWNER)).isFalse();

        poller.runBetweenEvents();
        assertThat(live.sent).hasSize(601);
        assertThat(live.sent.get(600)).isEqualTo("report N 0 2000");
        assertThat(after.calls).containsExactly("on");
        assertThat(waiting.isOn(OWNER)).isTrue();
    }

    @Test
    @DisplayName("the work of a Logon does nothing once the participant has logged on again: not when it "
            + "starts, and not between two batches")
    void theWorkOfAnEarlierLogonDoesNothing() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);
        fetched(longTail(300));
        long first = waiting.attempt(OWNER);
        After after = new After();
        poller.sendWaiting(OWNER, first, after);
        int sent = live.sent.size();

        waiting.off(OWNER); // the connection ends, and the participant logs on again
        waiting.logon(OWNER, true, places);
        poller.runBetweenEvents();
        After late = new After();
        poller.sendWaiting(OWNER, first, late);

        assertThat(live.sent).as("nothing more is sent for the first Logon").hasSize(sent);
        assertThat(after.calls).as("and the new connection is not logged out for it").isEmpty();
        assertThat(late.calls).isEmpty();
        assertThat(waiting.pending(OWNER, waiting.attempt(OWNER))).as("the new Logon is untouched").isTrue();
    }

    @Test
    @DisplayName("a session that ends between two batches is not sent the rest, and a report that is not "
            + "taken in a later batch ends the sending")
    void aSessionThatEndsBetweenTwoBatchesIsNotSentTheRest() {
        poller.setWaitingReports(waiting);
        RecordingSink live = new RecordingSink(true);
        byParticipant.put(OWNER, live);
        waiting.logon(OWNER, true, places);
        fetched(longTail(300));
        After after = new After();
        poller.sendWaiting(OWNER, waiting.attempt(OWNER), after);
        int sent = live.sent.size();
        waiting.off(OWNER);

        poller.runBetweenEvents();

        assertThat(live.sent).hasSize(sent);
        assertThat(after.calls).containsExactly("off");

        // Its next Logon: the report after the first batch is not taken.
        waiting.logon(OWNER, true, places);
        fetched(longTail(300));
        live.failOn = "report N 0 " + (1_000L + ArtioOutboundEventPoller.WAITING_BATCH + 1);
        After again = new After();
        poller.sendWaiting(OWNER, waiting.attempt(OWNER), again);
        poller.runBetweenEvents();

        assertThat(again.calls).containsExactly("off");
        assertThat(waiting.isOn(OWNER)).isFalse();
        assertThat(waiting.owed(OWNER)).isTrue();
    }

    /// A tail of that many fills, in shard 0, after the fence record.
    private static WaitingReports.Report[] longTail(final int count) {
        MatchingEvent fill = event(ExecType.FILL);
        MutableOrderContext order = order();
        WaitingReports.Report[] tail = new WaitingReports.Report[count];
        for (int i = 0; i < count; i++) {
            tail[i] = new WaitingReports.Report(0, 1_001L + i, fill, order);
        }
        return tail;
    }

    // ------------------------------------------------------------ helpers

    private void startPoller() {
        started = true;
        poller.start();
    }

    /// The session logs on for the first time, with an empty tail, and is on.
    private void turnOn() {
        waiting.logon(OWNER, true, places);
        fetched();
        WaitingReports.Waiting waits = Objects.requireNonNull(waiting.take(OWNER));
        assertThat(waits.tail()).isEmpty();
        assertThat(waits.held()).isEmpty();
        assertThat(waiting.on(OWNER)).isTrue();
    }

    /// The tail that was fetched for the session's Logon.
    private void fetched(final WaitingReports.Report... tail) {
        assertThat(waiting.fetched(OWNER, waiting.attempt(OWNER), List.of(tail))).isTrue();
    }

    private void route(final MatchingEvent event, final int shard, final long recordNumber) {
        when(event.streamEventId()).thenReturn(((long) (shard + 1) << 48) | recordNumber);
        when(event.logIncarnation()).thenReturn(INCARNATION);
        poller.journalOrigin(event, null);
        poller.route(event);
    }

    private void pendingCancel(final String clOrdId) {
        MutableOrderContext order = Objects.requireNonNull(store.get(ORDER_ID));
        order.beginRequest(false, clOrdId);
        store.updateClOrdId(ORDER_ID, clOrdId);
        order.setCancelRequested(true);
    }

    private static MutableOrderContext order() {
        return new MutableOrderContext(new OrderContext(ORDER_ID, "ORD-9", 1, 1, 0, 0, 1, 10_000L, 100L, 0L, 0L, 1,
                7, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1", OWNER);
    }

    private static WaitingReports.Report report(final int shard, final long recordNumber,
            final @Nullable MutableOrderContext after) {
        return new WaitingReports.Report(shard, recordNumber, mock(MatchingEvent.class), after);
    }

    private static MatchingEvent refusal() {
        MatchingEvent event = event(ExecType.REJECTED);
        when(event.isRequestRefusal()).thenReturn(true);
        when(event.refusedCommandType()).thenReturn(CommandType.CANCEL.wireValue());
        when(event.refusalReason()).thenReturn(RefusalReason.AUCTION_FREEZE.wireValue());
        return event;
    }

    private static MatchingEvent event(final ExecType execType) {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.eventType()).thenReturn(EventType.EXEC_REPORT.wireValue());
        when(event.orderId()).thenReturn(ORDER_ID);
        when(event.execType()).thenReturn(execType.wireValue());
        when(event.fillQuantity()).thenReturn(100L);
        when(event.cumulativeQuantity()).thenReturn(100L);
        when(event.clOrdId()).thenReturn("ORD-9");
        return event;
    }

    /// What followed the sending of a tail.
    private static class After implements ArtioOutboundEventPoller.AfterWaiting {
        private final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public void on() {
            calls.add("on");
        }

        @Override
        public void off(final boolean tooMany) {
            calls.add(tooMany ? "off tooMany" : "off");
        }
    }

    /// A sink that records what it is given.
    private static final class RecordingSink implements OrderEntrySink {
        private final boolean live;
        private final List<String> sent = new CopyOnWriteArrayList<>();
        private final List<String> rejects = new CopyOnWriteArrayList<>();
        private final List<String> execIds = new CopyOnWriteArrayList<>();
        private volatile long result;
        /// The one send that fails with `failWith`, as its line in `sent`.
        private volatile @Nullable String failOn;
        private volatile long failWith = -1L;
        private volatile @Nullable Runnable duringSend;
        private final AtomicLong dropped = new AtomicLong();

        RecordingSink(final boolean liveArg) {
            this.live = liveArg;
        }

        @Override
        public @Nullable String participantCompId() {
            return OWNER;
        }

        @Override
        public boolean isLive() {
            return live;
        }

        @Override
        public long droppedUnsent() {
            return dropped.get();
        }

        @Override
        public long report(final OeExecReportView view, final boolean possResend, final int shard,
                           final long journalPosition) {
            execIds.add(view.execId().toString());
            return sent("report " + (possResend ? "Y" : "N") + " " + shard + " " + journalPosition);
        }

        @Override
        public long cancelReject(final OeCancelRejectView view, final int shard, final long journalPosition) {
            rejects.add(view.clOrdId() + "/" + view.origClOrdId());
            return sent("cancelReject " + shard + " " + journalPosition);
        }

        @Override
        public long cancelRejectAgain(final OeCancelRejectView view, final int shard, final long journalPosition) {
            rejects.add(view.clOrdId() + "/" + view.origClOrdId());
            return sent("cancelRejectAgain " + shard + " " + journalPosition);
        }

        @Override
        public long massCancelReport(final OeMassCancelReportView view, final int shard,
                                     final long journalPosition) {
            return sent("massCancelReport " + shard + " " + journalPosition);
        }

        private long sent(final String line) {
            sent.add(line);
            final Runnable during = duringSend;
            if (during != null) {
                during.run();
            }
            return line.equals(failOn) ? failWith : result;
        }
    }
}
