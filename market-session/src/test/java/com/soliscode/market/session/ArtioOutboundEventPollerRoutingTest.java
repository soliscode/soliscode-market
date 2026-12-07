/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0425: the outbound-event poller's routing of the cases the other poller tests leave out: an
/// order with no context, a stale session id owned by someone else, a report the live session could
/// not take, the
/// offline session's back-pressure and CancelAll gate, the refusals (with and without a context,
/// a participant's and the venue's) and the phase changes it cannot read.
@Tag("unit")
class ArtioOutboundEventPollerRoutingTest {

    private static final long ORDER_ID = (1L << 48) | 9L;
    private static final String OWNER = "CLIENT1";

    private final OrderContextStore store = new OrderContextStore();
    private final Map<Integer, Session> loggedOn = new HashMap<>();
    private final Map<String, Session> held = new HashMap<>();
    private final Map<String, Session> byParticipant = new HashMap<>();
    private final OeOutboundSender sender = mock(OeOutboundSender.class);
    private final ArtioExecutionReportBuilder builder = mock(ArtioExecutionReportBuilder.class);
    private final PendingCancelAllRegistry cancelAll = mock(PendingCancelAllRegistry.class);
    private final DropCopyPairer pairing = mock(DropCopyPairer.class);
    private final ExposureReleaseHandler exposure = mock(ExposureReleaseHandler.class);
    private final PositionFillHandler positions = mock(PositionFillHandler.class);
    private final ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
    private final GtdExpiryMonitor gtd = mock(GtdExpiryMonitor.class);
    private final SessionTradingStateCache states = new SessionTradingStateCache();
    @SuppressWarnings("NullAway")
    private ArtioOutboundEventPoller poller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(builder.fill(any(), any(), anyInt(), any(), anyBoolean())).thenReturn(true);
        when(builder.acceptOnce(any(), anyInt())).thenReturn(true);
        poller = new ArtioOutboundEventPoller(mock(Transport.class), store, builder, loggedOn, cancelAll, pairing,
                exposure, positions, states, acceptor, byParticipant::get, sender);
        poller.setOfflineSessions(held::get);
        poller.setGtdExpiryMonitor(gtd);
    }

    // ------------------------------------------------------------ no context

    @Test
    @DisplayName("a cancel of an order with no context opens the CancelAll gate and still goes downstream")
    void aCancelOfAnOrderWithNoContextOpensTheGateAndGoesDownstream() {
        List<MatchingEvent> executions = new ArrayList<>();
        poller.setExecutionListener(executions::add);
        poller.addExecutionListener(executions::add);
        MatchingEvent cancel = event(ExecType.CANCELLED);

        poller.route(cancel);

        verify(cancelAll).decrementBySessionId(1);
        verify(gtd).onEvent(cancel, null);
        verify(pairing).onEvent(cancel, DropCopyPairer.NO_SHARD, 0L, 0L);
        verify(exposure).onEvent(cancel);
        verify(positions).onEvent(cancel);
        assertThat(executions).as("both listeners").containsExactly(cancel, cancel);
        verify(sender, never()).sendExecutionReport(any(), any(OeExecReportView.class), anyBoolean());
    }

    @Test
    @DisplayName("a fill of an order with no context is dropped without opening the CancelAll gate")
    void aFillOfAnOrderWithNoContextIsDropped() {
        poller.route(event(ExecType.FILL));

        verify(cancelAll, never()).decrementBySessionId(anyInt());
        verify(positions).onEvent(any());
    }

    // --------------------------------------------------------- live session

    @Test
    @DisplayName("a stale session id owned by another participant is not delivered to while the owner is away")
    void aStaleSessionIdOwnedByAnotherParticipantIsNotDeliveredTo() {
        seed(OWNER);
        loggedOn.put(1, session("SOMEONE-ELSE"));

        poller.route(event(ExecType.FILL));

        verify(sender, never()).sendExecutionReport(any(), any(OeExecReportView.class), anyBoolean());
    }

    @Test
    @DisplayName("a report the live session could not take goes to the session held offline")
    void aReportTheLiveSessionCouldNotTakeGoesOffline() {
        seed(OWNER);
        Session online = session(OWNER);
        loggedOn.put(1, online);
        Session offline = mock(Session.class);
        held.put(OWNER, offline);
        when(sender.sendExecutionReport(eq(online), any(OeExecReportView.class), anyBoolean())).thenReturn(-1L);
        when(sender.sendExecutionReport(eq(offline), any(OeExecReportView.class), anyBoolean())).thenReturn(-1L);

        poller.route(event(ExecType.FILL));

        verify(sender).sendExecutionReport(eq(offline), any(OeExecReportView.class), anyBoolean());
    }

    @Test
    @DisplayName("a report is not sent twice to a session that is both live and held")
    void aReportIsNotSentTwiceToTheSameSession() {
        seed(OWNER);
        Session online = session(OWNER);
        loggedOn.put(1, online);
        held.put(OWNER, online);
        when(sender.sendExecutionReport(eq(online), any(OeExecReportView.class), anyBoolean())).thenReturn(-1L);

        poller.route(event(ExecType.FILL));

        verify(sender, times(1)).sendExecutionReport(eq(online), any(OeExecReportView.class), anyBoolean());
    }

    @Test
    @DisplayName("a report the builder does not report is not sent, and a live cancel is a mass cancel confirmation")
    void anUnreportableEventIsNotSent() {
        seed(OWNER);
        loggedOn.put(1, session(OWNER));
        when(builder.fill(any(), any(), anyInt(), any(), anyBoolean())).thenReturn(false);

        poller.route(event(ExecType.CANCELLED));

        verify(sender, never()).sendExecutionReport(any(), any(OeExecReportView.class), anyBoolean());
        verify(acceptor).recordMassCancelConfirmation(ORDER_ID);
    }

    // ------------------------------------------------------ offline session

    @Test
    @DisplayName("an offline cancel opens the CancelAll gate by the participant, or by the session without one")
    void anOfflineCancelOpensTheCancelAllGate() {
        seed(OWNER);
        Session offline = mock(Session.class, RETURNS_DEEP_STUBS);
        held.put(OWNER, offline);
        when(sender.sendExecutionReport(eq(offline), any(OeExecReportView.class), anyBoolean())).thenReturn(-1L);

        poller.route(event(ExecType.CANCELLED));
        verify(cancelAll).decrementByParticipant(OWNER);
        verify(sender).sendExecutionReport(eq(offline), any(OeExecReportView.class), anyBoolean());

        seed(null);
        poller.route(event(ExecType.CANCELLED));
        verify(cancelAll).decrementBySessionId(1);
    }

    @Test
    @DisplayName("an offline order event that is not a cancel leaves the CancelAll gate alone")
    void anOfflineFillLeavesTheGateAlone() {
        seed(OWNER);

        poller.route(event(ExecType.FILL));

        verify(cancelAll, never()).decrementByParticipant(anyString());
        verify(cancelAll, never()).decrementBySessionId(anyInt());
    }

    // -------------------------------------------------------------- refusals

    @Test
    @DisplayName("a refusal of an order with no context opens the gate and tells the expiry monitor")
    void aRefusalWithNoContextOpensTheGate() {
        poller.route(refusal(CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN));

        verify(cancelAll).decrementBySessionId(1);
        verify(gtd).onRefusal(ORDER_ID, false, null);
    }

    @Test
    @DisplayName("a refused request is put back and answered, even when the answer cannot be sent")
    void aRefusedRequestIsPutBackAndAnswered() {
        MutableOrderContext ctx = seed(OWNER);
        ctx.beginRequest(false, "CXL-1");
        store.updateClOrdId(ORDER_ID, "CXL-1");
        Session online = session(OWNER);
        loggedOn.put(1, online);
        when(sender.sendOrderCancelReject(eq(online), any(OeCancelRejectView.class))).thenReturn(-1L);

        poller.route(refusal(CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN));

        verify(exposure).undoRequest(eq(ctx), any());
        verify(sender).sendOrderCancelReject(eq(online), any(OeCancelRejectView.class));
        assertThat(ctx.pendingRequest()).isNull();
        assertThat(ctx.clOrdId()).as("its ClOrdID put back").isEqualTo("ORD-9");
    }

    @Test
    @DisplayName("a refused request of a participant with no session is put back and not answered")
    void aRefusedRequestWithNoSessionIsNotAnswered() {
        MutableOrderContext ctx = seed(OWNER);
        ctx.beginRequest(false, "CXL-1");

        poller.route(refusal(CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN));

        verify(sender, never()).sendOrderCancelReject(any(), any(OeCancelRejectView.class));
        assertThat(ctx.pendingRequest()).isNull();
    }

    @Test
    @DisplayName("a refused venue cancel tells the expiry monitor whether to try again and opens the gate")
    void aRefusedVenueCancelTellsTheExpiryMonitor() {
        MutableOrderContext ctx = seed(OWNER);
        poller.route(refusal(CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN));
        verify(gtd).onRefusal(ORDER_ID, false, ctx);
        verify(cancelAll).decrementByParticipant(OWNER);

        seed(null);
        poller.setGtdExpiryMonitor(null);
        poller.route(refusal(CommandType.CANCEL, RefusalReason.fromWire(0)));
        verify(cancelAll).decrementBySessionId(1);
    }

    @Test
    @DisplayName("a refused cancel is not the answer to a pending replace")
    void aRefusedCancelIsNotTheAnswerToAPendingReplace() {
        MutableOrderContext ctx = seed(OWNER);
        ctx.beginRequest(false, "CXL-1");
        loggedOn.put(1, session(OWNER));

        poller.route(refusal(CommandType.CANCEL_REPLACE, RefusalReason.ORDER_NOT_OPEN));

        assertThat(ctx.pendingRequest()).as("the cancel is still pending").isNotNull();
        verify(acceptor).recordMassCancelConfirmation(ORDER_ID);
    }

    // --------------------------------------------------------- phase change

    @Test
    @DisplayName("a phase change with an unknown state or sub-phase is ignored")
    void aPhaseChangeWithAnUnknownStateIsIgnored() {
        states.setState(5, TradingState.CONTINUOUS);
        poller.route(phaseChange(5, 99, AuctionSubPhase.NONE.wireValue()));
        poller.route(phaseChange(5, TradingState.HALTED.wireValue(), 99));
        assertThat(states.getState(5)).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("a close sets the trading state and tells the day's end of the instrument")
    void aCloseSetsTheStateAndTellsTheDaysEnd() {
        List<Integer> closed = new ArrayList<>();
        poller.setInstrumentClosedListener(closed::add);

        poller.route(phaseChange(5, TradingState.CLOSED.wireValue(), AuctionSubPhase.NONE.wireValue()));
        assertThat(states.getState(5)).isEqualTo(TradingState.CLOSED);
        assertThat(closed).containsExactly(5);
        verify(gtd).onInstrumentClosed(5);
    }

    @Test
    @DisplayName("a poller without a trading state cache ignores phase changes and still tells the day's end")
    @SuppressWarnings("unchecked")
    void aPollerWithoutACacheIgnoresPhaseChanges() {
        ArtioOutboundEventPoller bare = new ArtioOutboundEventPoller(mock(Transport.class), store, builder,
                loggedOn, cancelAll, null, null, null, null, acceptor, byParticipant::get, sender);
        bare.route(phaseChange(5, TradingState.HALTED.wireValue(), AuctionSubPhase.NONE.wireValue()));
        List<java.time.LocalDate> ended = new ArrayList<>();
        bare.setDayEndListener(ended::add);
        MatchingEvent cut = mock(MatchingEvent.class);
        when(cut.eventType()).thenReturn(EventType.DAY_CLOSED.wireValue());
        when(cut.execType()).thenReturn(DayClose.CLOSED);
        when(cut.fillPrice()).thenReturn(20260105L);
        when(cut.fillQuantity()).thenReturn(20260105L);
        bare.route(cut);
        assertThat(ended).containsExactly(java.time.LocalDate.of(2026, 1, 5));
        assertThat(states.getState(5)).as("untouched").isEqualTo(TradingState.CLOSED);
    }

    // --------------------------------------------------------------- helpers

    private MutableOrderContext seed(final @Nullable String owner) {
        MutableOrderContext ctx = new MutableOrderContext(new OrderContext(
                ORDER_ID, "ORD-9", 1, 1, 0, 0, 1, 10_000L, 100L, 0L, 0L, 1, 7, 0L, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1", owner);
        store.put(ctx);
        return ctx;
    }

    private static Session session(final String remoteCompId) {
        Session session = mock(Session.class, RETURNS_DEEP_STUBS);
        when(session.compositeKey().remoteCompId()).thenReturn(remoteCompId);
        return session;
    }

    private static MatchingEvent event(final ExecType execType) {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.eventType()).thenReturn(EventType.EXEC_REPORT.wireValue());
        when(event.orderId()).thenReturn(ORDER_ID);
        when(event.execType()).thenReturn(execType.wireValue());
        when(event.clOrdId()).thenReturn("ORD-9");
        return event;
    }

    private static MatchingEvent refusal(final CommandType refused, final RefusalReason reason) {
        MatchingEvent event = event(ExecType.CANCELLED);
        when(event.isRequestRefusal()).thenReturn(true);
        when(event.refusedCommandType()).thenReturn(refused.wireValue());
        when(event.refusalReason()).thenReturn(reason.wireValue());
        return event;
    }

    private static MatchingEvent phaseChange(final int instrumentId, final int state, final int subPhase) {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.eventType()).thenReturn(EventType.PHASE_CHANGE.wireValue());
        when(event.orderId()).thenReturn((long) instrumentId);
        when(event.execType()).thenReturn(state);
        when(event.fillPrice()).thenReturn((long) subPhase);
        return event;
    }
}
