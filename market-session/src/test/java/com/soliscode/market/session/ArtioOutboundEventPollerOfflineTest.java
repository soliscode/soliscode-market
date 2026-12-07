/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0237 — the outbound-event poller's reports for a participant who is logged off go to its
/// session held offline, where Artio keeps them for the participant's resend request; and each
/// shard's close (`DAY_CLOSED`, T-0523) tells the end of the business day, for the daily sequence reset.
@Tag("unit")
class ArtioOutboundEventPollerOfflineTest {

    private static final long ORDER_ID = (1L << 48) | 9L;
    private static final String OWNER = "CLIENT1";

    private final OrderContextStore store = new OrderContextStore();
    private final Map<Integer, Session> loggedOn = new HashMap<>();
    private final Map<String, Session> held = new HashMap<>();
    private final OeOutboundSender sender = mock(OeOutboundSender.class);
    private ArtioOutboundEventPoller poller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Transport<MatchingCommand, MatchingEvent> transport = mock(Transport.class);
        ArtioExecutionReportBuilder builder = mock(ArtioExecutionReportBuilder.class);
        when(builder.fill(any(), any(), anyInt(), any(), anyBoolean())).thenReturn(true);
        poller = new ArtioOutboundEventPoller(transport, store, builder, loggedOn,
                mock(PendingCancelAllRegistry.class), null, null, null, new SessionTradingStateCache(),
                mock(ArtioMarketAcceptor.class), participant -> null, sender);
        poller.setOfflineSessions(held::get);
        store.put(new MutableOrderContext(new OrderContext(
                ORDER_ID, "ORD-9", 1, 1, 0, 0, 1, 10_000L, 100L, 0L, 0L, 1, 7, 0L, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1", OWNER));
    }

    @Test
    @DisplayName("a fill for a logged off participant goes to its session held offline")
    void aFillForALoggedOffParticipantGoesToItsSessionHeldOffline() {
        Session offline = mock(Session.class);
        held.put(OWNER, offline);

        poller.route(fill());

        verify(sender).sendExecutionReport(eq(offline), any(OeExecReportView.class), anyBoolean());
    }

    @Test
    @DisplayName("a fill for a logged on participant goes to its session")
    void aFillForALoggedOnParticipantGoesToItsSession() {
        Session online = mock(Session.class, RETURNS_DEEP_STUBS);
        when(online.compositeKey().remoteCompId()).thenReturn(OWNER);
        loggedOn.put(1, online);
        Session offline = mock(Session.class);
        held.put(OWNER, offline);

        poller.route(fill());

        verify(sender).sendExecutionReport(eq(online), any(OeExecReportView.class), anyBoolean());
        verify(sender, never()).sendExecutionReport(eq(offline), any(OeExecReportView.class), anyBoolean());
    }

    /// The participant logged on while its held session was being looked for: the report goes to
    /// its logged-on session, not nowhere.
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a fill for a participant just logged on goes to its logged on session")
    void aFillForAParticipantJustLoggedOnGoesToItsLoggedOnSession() {
        Session reattached = mock(Session.class);
        poller = new ArtioOutboundEventPoller(mock(Transport.class), store, fillingBuilder(), loggedOn,
                mock(PendingCancelAllRegistry.class), null, null, null, new SessionTradingStateCache(),
                mock(ArtioMarketAcceptor.class), participant -> OWNER.equals(participant) ? reattached : null,
                sender);
        poller.setOfflineSessions(held::get);

        poller.route(fill());

        verify(sender).sendExecutionReport(eq(reattached), any(OeExecReportView.class), anyBoolean());
    }

    private static ArtioExecutionReportBuilder fillingBuilder() {
        ArtioExecutionReportBuilder builder = mock(ArtioExecutionReportBuilder.class);
        when(builder.fill(any(), any(), anyInt(), any(), anyBoolean())).thenReturn(true);
        return builder;
    }

    @Test
    @DisplayName("a fill for a participant with no session is not sent")
    void aFillForAParticipantWithNoSessionIsNotSent() {
        poller.route(fill());

        verify(sender, never()).sendExecutionReport(any(), any(OeExecReportView.class), anyBoolean());
    }

    @Test
    @DisplayName("a close tells the end of the last day it closed; an already or a start tells nothing")
    void aCloseTellsTheEndOfTheLastDayItClosed() {
        List<LocalDate> ended = new ArrayList<>();
        poller.setDayEndListener(ended::add);

        poller.route(dayClosed(DayClose.ALREADY, 20260105L));
        poller.route(dayClosed(DayClose.STARTED, 20260105L));
        poller.route(dayClosed(DayClose.ALREADY_AT_START, 20260105L));
        assertThat(ended).as("T-0523: no session is reset mid-day by a repeat or a start").isEmpty();

        poller.route(dayClosed(DayClose.CLOSED, 20260107L));
        assertThat(ended).containsExactly(LocalDate.of(2026, 1, 7));
    }

    private static MatchingEvent dayClosed(final int outcome, final long closedDate) {
        MatchingEvent marker = mock(MatchingEvent.class);
        when(marker.eventType()).thenReturn(EventType.DAY_CLOSED.wireValue());
        when(marker.execType()).thenReturn(outcome);
        when(marker.fillPrice()).thenReturn(closedDate);
        when(marker.fillQuantity()).thenReturn(closedDate);
        return marker;
    }

    private static MatchingEvent fill() {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.eventType()).thenReturn(EventType.EXEC_REPORT.wireValue());
        when(event.orderId()).thenReturn(ORDER_ID);
        when(event.execType()).thenReturn(ExecType.FILL.wireValue());
        when(event.fillQuantity()).thenReturn(100L);
        when(event.cumulativeQuantity()).thenReturn(100L);
        when(event.clOrdId()).thenReturn("ORD-9");
        return event;
    }
}
