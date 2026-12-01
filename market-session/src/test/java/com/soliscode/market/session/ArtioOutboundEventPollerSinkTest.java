/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Feature 042 design §4.2: the outbound poller hands each report to the session's
/// [OrderEntrySink], whatever its protocol, with the event's place in matching's journal; a sink
/// that is not live (a FIXP session with no connection) keeps the report, and its session counts as
/// logged off.
@Tag("unit")
class ArtioOutboundEventPollerSinkTest {

    private static final long ORDER_ID = (1L << 48) | 9L;
    private static final String OWNER = "CLIENT1";

    private final OrderContextStore store = new OrderContextStore();
    private final Map<Integer, OrderEntrySink> byId = new HashMap<>();
    private final Map<String, OrderEntrySink> byParticipant = new HashMap<>();
    private final Map<String, OrderEntrySink> offline = new HashMap<>();
    private final PendingCancelAllRegistry pendingCancelAll = mock(PendingCancelAllRegistry.class);
    private final ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
    private final ArtioExecutionReportBuilder builder = mock(ArtioExecutionReportBuilder.class);
    private ArtioOutboundEventPoller poller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(builder.acceptOnce(any(), anyInt())).thenReturn(true);
        when(builder.fill(any(), any(), anyInt(), any(), anyBoolean())).thenReturn(true);
        poller = new ArtioOutboundEventPoller(mock(Transport.class), store, builder, new HashMap<>(),
                pendingCancelAll, null, null, null, new SessionTradingStateCache(), acceptor,
                participant -> null, mock(OeOutboundSender.class));
        poller.setOrderEntrySinks(byId::get, byParticipant::get);
        poller.setOfflineSinks(offline::get);
        store.put(new MutableOrderContext(new OrderContext(
                ORDER_ID, "ORD-9", 1, 1, 0, 0, 1, 10_000L, 100L, 0L, 0L, 1, 7, 0L, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1", OWNER));
    }

    @Test
    @DisplayName("a report goes to the live sink of the order's session, and nowhere else")
    void liveSink() {
        RecordingSink live = new RecordingSink(OWNER, true);
        RecordingSink away = new RecordingSink(OWNER, false);
        byId.put(1, live);
        offline.put(OWNER, away);

        poller.route(event(ExecType.FILL));

        assertThat(live.sent).containsExactly("report -1 -1");
        assertThat(away.sent).isEmpty();
    }

    @Test
    @DisplayName("a sink that is not live keeps the report, and its cancel releases the cancel-all gate")
    void notLiveSinkKeepsTheReport() {
        RecordingSink fixp = new RecordingSink(OWNER, false);
        byId.put(1, fixp);

        poller.route(event(ExecType.CANCELLED));

        assertThat(fixp.sent).containsExactly("report -1 -1");
        verify(pendingCancelAll).decrementByParticipant(OWNER);
        verify(acceptor, never()).recordMassCancelConfirmation(ORDER_ID);
    }

    @Test
    @DisplayName("a live sink's cancel counts as a mass cancel's confirmation")
    void liveSinkConfirmsAMassCancel() {
        byId.put(1, new RecordingSink(OWNER, true));

        poller.route(event(ExecType.CANCELLED));

        verify(acceptor).recordMassCancelConfirmation(ORDER_ID);
        verify(pendingCancelAll, never()).decrementByParticipant(OWNER);
    }

    @Test
    @DisplayName("T-0487: a mass cancel's deferred report that throws is let go, and the poller finishes the event: "
            + "its position is reported and the session's journal has it")
    void aDeferredMassCancelReportThatThrows(@TempDir final Path dir) {
        ArtioFixTranslator translator = mock(ArtioFixTranslator.class);
        when(translator.buildCancel(anyInt(), anyInt(), anyLong())).thenReturn(mock(MatchingCommand.class));
        OrderEntrySink failing = mock(OrderEntrySink.class);
        when(failing.massCancelReport(any(), anyInt(), anyLong())).thenThrow(new IllegalStateException("no report"));
        MassCancelFlow flow = new MassCancelFlow(new MassActionReportIds(), translator, store, (cmd, rejects) -> true,
                () -> 1L, (id, asked) -> asked, MassCancelTotalAffectedSemantics.CONFIRMED, 5, null);
        assertThat(flow.run(MassCancelRequestDescriptor.unnamed("M1", OeMassCancelRequestType.of("7"),
                OeMassCancelSide.ABSENT, null), new OrderEntryOrigin(1, 7, OWNER, failing), mock(RejectSink.class)))
                .isTrue();
        assertThat(flow.pendingOrders()).isEqualTo(1);
        doAnswer(call -> {
            flow.confirmed(call.getArgument(0));
            return null;
        }).when(acceptor).recordMassCancelConfirmation(ORDER_ID);
        byId.put(1, new RecordingSink(OWNER, true));
        MatchingEvent cancelled = event(ExecType.CANCELLED);
        when(cancelled.streamEventId()).thenReturn(77L);
        EventLogTailer tailer = mock(EventLogTailer.class);
        when(tailer.poll()).thenReturn(cancelled, (MatchingEvent) null);
        when(tailer.currentPosition()).thenReturn(42L);
        SessionJournal journal = mock(SessionJournal.class);
        try (SessionJournalPosition positions = SessionJournalPosition.open(dir.resolve("positions"))) {
            poller.setJournal(journal);
            poller.setEventJournal(() -> tailer, () -> true, positions);
            poller.start();
            try {
                verify(journal, timeout(5_000)).onRouted(77L);
            } finally {
                poller.stop();
            }
            assertThat(positions.reported()).isEqualTo(42L);
        }
        verify(failing).massCancelReport(any(), anyInt(), anyLong());
        assertThat(flow.pendingOrders()).as("let go").isZero();
    }

    @Test
    @DisplayName("T-0439: another protocol's sinks: by the order's session id after FIX's; by participant and "
            + "offline before FIX's, its sink of a participant with no live session being the session held offline")
    void anotherProtocolsSinks() {
        Map<Integer, OrderEntrySink> fixpById = new HashMap<>();
        Map<String, OrderEntrySink> fixpByParticipant = new HashMap<>();
        poller.addOrderEntrySinks(fixpById::get, fixpByParticipant::get);

        RecordingSink fixpLive = new RecordingSink(OWNER, true);
        fixpById.put(1, fixpLive);
        poller.route(event(ExecType.FILL));
        assertThat(fixpLive.sent).as("by the order's session id").containsExactly("report -1 -1");

        fixpById.clear();
        RecordingSink fixpAway = new RecordingSink(OWNER, false);
        fixpByParticipant.put(OWNER, fixpAway);
        RecordingSink fix = new RecordingSink(OWNER, true);
        byParticipant.put(OWNER, fix);
        RecordingSink fixOffline = new RecordingSink(OWNER, false);
        offline.put(OWNER, fixOffline);
        poller.route(event(ExecType.FILL));
        assertThat(fixpAway.sent).as("its configured session, before FIX's").containsExactly("report -1 -1");
        assertThat(fix.sent).isEmpty();
        assertThat(fixOffline.sent).as("not FIX's session held offline").isEmpty();

        RecordingSink fixpRefusing = new RecordingSink(OWNER, true);
        fixpRefusing.result = -1L;
        fixpById.put(1, fixpRefusing);
        poller.route(event(ExecType.FILL));
        assertThat(fixpRefusing.sent).hasSize(1);
        assertThat(fixpAway.sent).as("a refused report goes to the FIXP session held offline")
                .containsExactly("report -1 -1", "report -1 -1");
        assertThat(fixOffline.sent).as("not to FIX's session held offline").isEmpty();
        fixpById.clear();

        fixpByParticipant.clear();
        poller.route(event(ExecType.FILL));
        assertThat(fix.sent).as("a CompID the other protocol has not: FIX's").containsExactly("report -1 -1");
    }

    @Test
    @DisplayName("a report a live sink refuses goes to the session held offline, unless it is the same session")
    void refusedReportGoesOffline() {
        RecordingSink live = new RecordingSink(OWNER, true);
        live.result = -1L;
        RecordingSink away = new RecordingSink(OWNER, false);
        byId.put(1, live);
        offline.put(OWNER, away);

        poller.route(event(ExecType.FILL));
        assertThat(away.sent).containsExactly("report -1 -1");

        away.sent.clear();
        offline.put(OWNER, live);
        poller.route(event(ExecType.FILL));
        assertThat(live.sent).as("not sent twice to one session").hasSize(2);
        assertThat(away.sent).isEmpty();
    }

    @Test
    @DisplayName("a sink owned by another participant is not reported to: the owner's is looked up")
    void misroutedSinkIsResolvedByParticipant() {
        RecordingSink other = new RecordingSink("OTHER", true);
        RecordingSink owners = new RecordingSink(OWNER, true);
        byId.put(1, other);
        byParticipant.put(OWNER, owners);

        poller.route(event(ExecType.FILL));

        assertThat(other.sent).isEmpty();
        assertThat(owners.sent).containsExactly("report -1 -1");
    }

    @Test
    @DisplayName("with no live sink, a logged-off participant's report goes to its sink held offline")
    void offlineSink() {
        RecordingSink away = new RecordingSink(OWNER, false);
        offline.put(OWNER, away);

        poller.route(event(ExecType.FILL));

        assertThat(away.sent).containsExactly("report -1 -1");
    }

    @Test
    @DisplayName("design §3.6: the cluster's stream identity names the shard and record; else the reader's position")
    void journalOrigin() {
        RecordingSink live = new RecordingSink(OWNER, true);
        byId.put(1, live);
        MatchingEvent fill = event(ExecType.FILL);
        when(fill.streamEventId()).thenReturn((3L << 48) | 77L);
        poller.journalOrigin(fill, null);
        poller.route(fill);

        EventLogTailer reader = mock(EventLogTailer.class);
        when(reader.currentPosition()).thenReturn(4_096L);
        MatchingEvent local = event(ExecType.FILL);
        poller.journalOrigin(local, reader);
        poller.route(local);

        poller.journalOrigin(local, null);
        poller.route(local);

        assertThat(live.sent).containsExactly("report 2 77", "report 0 4096", "report -1 -1");
    }

    @Test
    @DisplayName("a refused cancel is answered to the session's sink, live or not")
    void refusalIsAnsweredToTheSink() {
        RecordingSink fixp = new RecordingSink(OWNER, false);
        byId.put(1, fixp);
        MutableOrderContext order = java.util.Objects.requireNonNull(store.get(ORDER_ID));
        order.beginRequest(false, "CXL-1");
        store.updateClOrdId(ORDER_ID, "CXL-1");
        order.setCancelRequested(true);

        poller.route(refusal());

        assertThat(fixp.sent).containsExactly("cancelReject -1 -1");
    }

    @Test
    @DisplayName("the venue's own refused cancel of a session that is not live releases its cancel-all gate")
    void venueCancelRefusalOfANotLiveSession() {
        byId.put(1, new RecordingSink(OWNER, false));

        poller.route(refusal());

        verify(pendingCancelAll).decrementByParticipant(OWNER);
        verify(acceptor, never()).recordMassCancelConfirmation(ORDER_ID);
    }

    @Test
    @DisplayName("design §3.6: while a spare keeps orphans, an event routed keeps its own shard and position")
    void journalOriginWhileOrphansAreKept() {
        RecordingSink live = new RecordingSink(OWNER, true);
        byId.put(1, live);
        poller.setOrphans(new OrphanOrders(session -> null), orderId -> false);
        MatchingEvent fill = event(ExecType.FILL);
        when(fill.streamEventId()).thenReturn((3L << 48) | 77L);

        poller.journalOrigin(fill, null);
        poller.route(fill);

        assertThat(live.sent).containsExactly("report 2 77");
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

    /// A sink that records what it is given.
    private static final class RecordingSink implements OrderEntrySink {
        private final String participant;
        private final boolean live;
        private final List<String> sent = new ArrayList<>();
        private long result;

        RecordingSink(final String participantArg, final boolean liveArg) {
            this.participant = participantArg;
            this.live = liveArg;
        }

        @Override
        public @Nullable String participantCompId() {
            return participant;
        }

        @Override
        public boolean isLive() {
            return live;
        }

        @Override
        public long report(final OeExecReportView view, final boolean possResend, final int shard,
                           final long journalPosition) {
            sent.add("report " + shard + " " + journalPosition);
            return result;
        }

        @Override
        public long cancelReject(final OeCancelRejectView view, final int shard, final long journalPosition) {
            sent.add("cancelReject " + shard + " " + journalPosition);
            return result;
        }

        @Override
        public long massCancelReport(final OeMassCancelReportView view, final int shard,
                                     final long journalPosition) {
            sent.add("massCancelReport " + shard + " " + journalPosition);
            return result;
        }
    }
}
