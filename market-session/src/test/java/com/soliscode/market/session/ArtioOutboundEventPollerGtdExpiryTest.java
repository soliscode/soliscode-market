/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0230 / T-0236 — how the outbound-event poller reports the end of a good-till-date order:
/// the confirmation of the cancel the expiry monitor sent is reported as `Expired`; any other
/// cancellation is reported as what it is.
@Tag("unit")
class ArtioOutboundEventPollerGtdExpiryTest {

    private static final long ORDER_ID = (1L << 48) | 9L;

    private final List<Integer> reportedExecTypes = new ArrayList<>();
    private final List<Long> reportedCumQty = new ArrayList<>();
    private final OrderContextStore store = new OrderContextStore();
    private final List<RecordedCancel> cancels = new ArrayList<>();
    private GtdExpiryMonitor monitor;
    private ArtioOutboundEventPoller poller;
    private MutableOrderContext order;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Transport<MatchingCommand, MatchingEvent> transport = mock(Transport.class);
        when(transport.send(any(), anyLong())).thenReturn(true); // T-0543: with the client's sequence number
        monitor = new GtdExpiryMonitor(
                new SessionDispatcher(new Transport[] {transport}, new int[] {0, 0}),
                (sessionId, instrumentId, orderId) -> {
                    cancels.add(new RecordedCancel(sessionId, instrumentId, orderId));
                    return mock(MatchingCommand.class);
                }, () -> 10_000L);

        // The builder is asked to fill a report from the event as the poller chose to report it.
        ArtioExecutionReportBuilder builder = mock(ArtioExecutionReportBuilder.class);
        when(builder.fill(any(), any(), anyInt(), any(), anyBoolean())).thenAnswer(call -> {
            MatchingEvent reported = call.getArgument(0);
            reportedExecTypes.add(reported.execType());
            reportedCumQty.add(reported.cumulativeQuantity());
            return false;
        });
        Map<Integer, Session> sessions = new HashMap<>();
        sessions.put(1, mock(Session.class));
        poller = new ArtioOutboundEventPoller(transport, store, builder, sessions,
                mock(PendingCancelAllRegistry.class), null, null, null, new SessionTradingStateCache(),
                mock(ArtioMarketAcceptor.class), participant -> null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setGtdExpiryMonitor(monitor);

        order = new MutableOrderContext(new OrderContext(
                ORDER_ID, "ORD-9", 1, 1, 0, 0, 6, 10_000L, 100L, 0L, 0L, 1, 7, 4_000L, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1");
        store.put(order);
    }

    @Test
    @DisplayName("the confirmation of the monitors cancel is reported as expired with the orders cum qty")
    void theConfirmationOfTheMonitorsCancelIsReportedAsExpiredWithTheOrdersCumQty() {
        monitor.track(order);
        assertThat(monitor.expireOverdue()).isEqualTo(1);
        assertThat(cancels).containsExactly(new RecordedCancel(1, 1, ORDER_ID));

        poller.route(event(ExecType.CANCELLED.wireValue(), 0L, 40L));

        assertThat(reportedExecTypes).containsExactly(ExecType.EXPIRED.wireValue());
        assertThat(reportedCumQty).containsExactly(40L);
        assertThat(monitor.isExpiring(ORDER_ID)).isFalse();
        assertThat(monitor.overdueExpiryPending()).isFalse();
    }

    @Test
    @DisplayName("a cancellation the monitor did not send is reported as cancelled")
    void aCancellationTheMonitorDidNotSendIsReportedAsCancelled() {
        monitor.track(order);

        poller.route(event(ExecType.CANCELLED.wireValue(), 0L, 0L));

        assertThat(reportedExecTypes).containsExactly(ExecType.CANCELLED.wireValue());
        assertThat(monitor.pendingCount()).as("no longer registered for expiry").isZero();
    }

    @Test
    @DisplayName("the participants own pending cancel is answered as a cancel even while the order is expiring")
    void theParticipantsOwnPendingCancelIsAnsweredAsACancelEvenWhileTheOrderIsExpiring() {
        monitor.track(order);
        monitor.expireOverdue();
        order.beginRequest(false, "CXL-9");

        poller.route(event(ExecType.CANCELLED.wireValue(), 0L, 0L));

        assertThat(reportedExecTypes).containsExactly(ExecType.CANCELLED.wireValue());
    }

    @Test
    @DisplayName("a new good till date order is registered with the monitor by its acknowledgement")
    void aNewGoodTillDateOrderIsRegisteredWithTheMonitorByItsAcknowledgement() {
        MutableOrderContext later = new MutableOrderContext(new OrderContext(
                ORDER_ID + 1, "ORD-10", 1, 1, 0, 0, 6, 10_000L, 100L, 0L, 0L, 1, 7, 50_000L, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1");
        store.put(later);

        poller.route(event(ORDER_ID + 1, ExecType.NEW.wireValue(), 100L, 0L));

        assertThat(monitor.pendingCount()).isEqualTo(1);
        assertThat(reportedExecTypes).containsExactly(ExecType.NEW.wireValue());
    }

    /// T-0246: the execution listener (the settlement capture) is given an order's event before
    /// the event is reported to the order's session; T-0271: and an event of an order this session
    /// layer has no context for (a late bust of an order whose context it released) as well.
    @Test
    @DisplayName("the execution listener is given an orders event before it is reported")
    void theExecutionListenerIsGivenAnOrdersEventBeforeItIsReported() {
        List<String> seen = new ArrayList<>();
        poller.setExecutionListener(event -> seen.add(event.execType() + " before " + reportedExecTypes.size()));

        poller.route(event(ExecType.FILL.wireValue(), 0L, 100L));
        poller.route(event(ORDER_ID + 99, ExecType.FILL.wireValue(), 0L, 100L));

        assertThat(seen).containsExactly(ExecType.FILL.wireValue() + " before 0",
                ExecType.FILL.wireValue() + " before 1");
        assertThat(reportedExecTypes).containsExactly(ExecType.FILL.wireValue());
    }

    /// T-0523: a shard's `DAY_CLOSED` carries no order. The execution listener (the settlement
    /// capture) is given it, to know where dates end, the day-closed listener is told with its shard, and
    /// nothing is reported.
    @Test
    @DisplayName("a day closed record goes to the execution and day-closed listeners only")
    void aDayClosedRecordGoesToTheExecutionAndDayClosedListenersOnly() {
        List<Integer> seen = new ArrayList<>();
        List<Integer> shards = new ArrayList<>();
        poller.setExecutionListener(event -> seen.add(event.eventType()));
        poller.setDayClosedListener((shard, event) -> shards.add(shard));

        MatchingEvent marker = mock(MatchingEvent.class);
        when(marker.eventType()).thenReturn(EventType.DAY_CLOSED.wireValue());
        when(marker.execType()).thenReturn(DayClose.ALREADY);
        when(marker.fillPrice()).thenReturn(20260105L);
        poller.route(marker);

        assertThat(seen).containsExactly(EventType.DAY_CLOSED.wireValue());
        assertThat(shards).containsExactly(0);
        assertThat(reportedExecTypes).isEmpty();
    }

    /// T-0242 (F-004 Rule TIF-2): the instrument's `PHASE_CHANGE` to `CLOSED` is what expires its
    /// orders due before the next open, here in the session layer.
    @Test
    @DisplayName("when the instrument becomes closed its orders due before the next open are expired")
    void whenTheInstrumentBecomesClosedItsOrdersDueBeforeTheNextOpenAreExpired() {
        MutableOrderContext dueLater = new MutableOrderContext(new OrderContext(
                ORDER_ID + 2, "ORD-11", 1, 1, 0, 0, 6, 10_000L, 100L, 0L, 0L, 1, 7, 90_000L, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1");
        MutableOrderContext dueSooner = new MutableOrderContext(new OrderContext(
                ORDER_ID + 3, "ORD-12", 1, 1, 0, 0, 6, 10_000L, 100L, 0L, 0L, 1, 7, 30_000L, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1");
        monitor.setNextOpen(instrumentId -> 50_000L);
        monitor.track(dueLater);
        monitor.track(dueSooner);

        poller.route(phaseChange(1, TradingState.CONTINUOUS));
        assertThat(cancels).as("an open instrument expires nothing").isEmpty();

        poller.route(phaseChange(2, TradingState.CLOSED));
        assertThat(cancels).as("another instrument closed").isEmpty();

        poller.route(phaseChange(1, TradingState.CLOSED));
        assertThat(cancels).containsExactly(new RecordedCancel(1, 1, ORDER_ID + 3));
        assertThat(monitor.isExpiring(ORDER_ID + 3)).as("its confirmation is reported as Expired").isTrue();
        assertThat(monitor.pendingCount()).isEqualTo(1);
    }

    /// T-0250 (F-016 Rule PH-9): an instrument held halted at the end of its trading day has its day
    /// closed out as at a close: its orders due before the next open expire, and the end of day is
    /// told; an ordinary announcement of the halt does neither.
    @Test
    @DisplayName("an instrument held halted at the end of its day has its day closed out as at a close")
    void anInstrumentHeldHaltedAtTheEndOfItsDayHasItsDayClosedOutAsAtAClose() {
        MutableOrderContext dueSooner = new MutableOrderContext(new OrderContext(
                ORDER_ID + 3, "ORD-12", 1, 1, 0, 0, 6, 10_000L, 100L, 0L, 0L, 1, 7, 30_000L, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1");
        monitor.setNextOpen(instrumentId -> 50_000L);
        monitor.track(dueSooner);
        List<Integer> closed = new ArrayList<>();
        poller.setInstrumentClosedListener(closed::add);

        poller.route(phaseChange(1, TradingState.HALTED));
        assertThat(cancels).isEmpty();
        assertThat(closed).isEmpty();

        MatchingEvent dayEnded = phaseChange(1, TradingState.HALTED);
        when(dayEnded.cumulativeQuantity()).thenReturn(MatchingEvent.PHASE_CHANGE_TRADING_DAY_ENDED);
        poller.route(dayEnded);

        assertThat(cancels).containsExactly(new RecordedCancel(1, 1, ORDER_ID + 3));
        assertThat(closed).containsExactly(1);
    }

    private static MatchingEvent phaseChange(final int instrumentId, final TradingState state) {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.eventType()).thenReturn(EventType.PHASE_CHANGE.wireValue());
        when(event.orderId()).thenReturn((long) instrumentId);
        when(event.execType()).thenReturn(state.wireValue());
        when(event.fillPrice()).thenReturn((long) AuctionSubPhase.NONE.wireValue());
        return event;
    }

    /// T-0271: an event that ends an order marks its context closed, for the retention to
    /// release; one that does not, does not.
    @Test
    @DisplayName("an orders closing event marks its context closed")
    void anOrdersClosingEventMarksItsContextClosed() {
        poller.route(event(ExecType.NEW.wireValue(), 100L, 0L));
        assertThat(store.closedContexts()).isZero();
        poller.route(event(ExecType.FILL.wireValue(), 0L, 100L));
        assertThat(store.closedContexts()).isEqualTo(1);
    }

    private static MatchingEvent event(final int execType, final long leaves, final long cum) {
        return event(ORDER_ID, execType, leaves, cum);
    }

    private static MatchingEvent event(final long orderId, final int execType, final long leaves, final long cum) {
        return new MatchingEvent() {
            @Override public int eventType()            { return 1; }
            @Override public long orderId()             { return orderId; }
            @Override public int execType()             { return execType; }
            @Override public long fillPrice()           { return 0L; }
            @Override public long fillQuantity()        { return 0L; }
            @Override public long leavesQuantity()      { return leaves; }
            @Override public long cumulativeQuantity()  { return cum; }
            @Override public long eventSeqNo()          { return 0L; }
            @Override public long receiptTimestampNs()  { return 0L; }
            @Override public long executionTimestampNs(){ return 0L; }
            @Override public String clOrdId()           { return ""; }
        };
    }

    private record RecordedCancel(int sessionId, int instrumentId, long orderId) {
    }
}
