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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0587 (ADR 059, sections 3 and 5): the poller keeps the shards' records of blocks and breach
/// levels by shard and record, and sweeps the gateway's own orders accepted after a block.
@Tag("unit")
class ArtioOutboundEventPollerSweepTest {

    private static final SessionIds IDS = SessionIds.cluster(1);
    private static final int OWN_SESSION = IDS.session(1);
    private static final int OTHER_SESSION = SessionIds.cluster(2).session(1);
    private static final int FIRM = 7;

    private final OrderContextStore store = new OrderContextStore();
    private final KillSwitchRegistry killSwitches = new KillSwitchRegistry();
    private final List<Long> cancels = new ArrayList<>();
    private final List<Long> ends = new ArrayList<>();
    private ArtioOutboundEventPoller poller;
    private BlockSweep sweep;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Transport<MatchingCommand, MatchingEvent> transport = mock(Transport.class);
        ArtioExecutionReportBuilder builder = mock(ArtioExecutionReportBuilder.class);
        when(builder.fill(any(), any(), anyInt(), any(), anyBoolean())).thenReturn(false);
        when(builder.acceptOnce(any(), anyInt())).thenReturn(true);
        Map<Integer, Session> sessions = new HashMap<>();
        poller = new ArtioOutboundEventPoller(transport, store, builder, sessions,
                mock(PendingCancelAllRegistry.class), null, null, null, new SessionTradingStateCache(),
                mock(ArtioMarketAcceptor.class), participant -> null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setSessionIds(IDS);
        killSwitches.followReleases();
        sweep = new BlockSweep(killSwitches.logBlocks(), store, (sessionId, instrumentId, orderId) -> {
            cancels.add(orderId);
            return true;
        }, (instrumentId, orderId) -> ends.add(orderId), () -> 0L);
        poller.setBlockSweep(sweep);
    }

    private MutableOrderContext order(final long orderId, final int session) {
        MutableOrderContext ctx = new MutableOrderContext(new OrderContext(orderId, "ORD-" + orderId, 1, session,
                0, 0, 0, 10_000L, 100L, 0L, 0L, 11, FIRM, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null);
        store.put(ctx);
        return ctx;
    }

    private void deliver(final MatchingEvent event) {
        poller.journalOrigin(event, null);
        poller.route(event);
    }

    private static long id(final int shard, final long record) {
        return ((long) shard + 1) << 48 | record;
    }

    private static MatchingEvent killSwitch(final int shard, final long record, final KillSwitchScope scope,
            final int target, final boolean blocked) {
        return new Event(EventType.KILL_SWITCH_ACK.wireValue(), target, scope.wireValue(), 0, id(shard, record)) {
            @Override public long fillPrice() { return blocked ? 1L : 0L; }
        };
    }

    private static MatchingEvent breach(final int shard, final long record, final BreachLimit limit,
            final BreachAction action) {
        return new Event(EventType.BREACH_LEVEL_ACK.wireValue(), FIRM, limit.wireValue(), 0, id(shard, record)) {
            @Override public long fillPrice() { return action.wireValue(); }
            @Override public long fillQuantity() { return action == BreachAction.NONE ? 0L : 1L; }
        };
    }

    private static MatchingEvent accepted(final long orderId, final int session, final int shard, final long record) {
        return new Event(EventType.EXEC_REPORT.wireValue(), orderId, ExecType.NEW.wireValue(), session,
                id(shard, record)) {
            @Override public long leavesQuantity() { return 100L; }
        };
    }

    private static MatchingEvent cancelRefused(final long orderId, final int shard, final long record) {
        return new Event(EventType.EXEC_REPORT.wireValue(), orderId, 0, OWN_SESSION, id(shard, record)) {
            @Override public int refusedCommandType() { return CommandType.CANCEL.wireValue(); }
            @Override public int refusalReason() { return RefusalReason.OTHER.wireValue(); }
        };
    }

    @Test
    void theShardsRecordsAreKeptByShardAndRecord() {
        deliver(killSwitch(2, 40L, KillSwitchScope.FIRM, FIRM, true));
        deliver(breach(1, 41L, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.THROTTLE));
        LogBlocks.View view = killSwitches.logBlocks().view();
        assertThat(view.killSwitchSince(2, KillSwitchScope.FIRM, FIRM)).isEqualTo(40L);
        assertThat(view.firmAction(FIRM)).isEqualTo(BreachAction.THROTTLE);
        assertThat(killSwitches.isFirmBlocked(FIRM)).isTrue();
    }

    @Test
    void outsideAClusterABreachRecordNeverOverwritesTheDecidersState() {
        poller.setSessionIds(SessionIds.SINGLE);
        killSwitches.logBlocks().breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.REJECT_NEW, 0L,
                0L, 0L, 0L);
        deliver(breach(0, 41L, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.THROTTLE));
        assertThat(killSwitches.logBlocks().view().firmAction(FIRM)).isEqualTo(BreachAction.REJECT_NEW);
        // The session layer's registry owns a kill switch outside a cluster: its record is passed over.
        deliver(killSwitch(0, 42L, KillSwitchScope.FIRM, FIRM, true));
        assertThat(killSwitches.logBlocks().view().killSwitchSince(0, KillSwitchScope.FIRM, FIRM))
                .isEqualTo(LogBlocks.NOT_BLOCKED);
    }

    @Test
    void outsideAClusterAnUnblockAdmitsAtOnceAfterTheBlocksRecord() {
        poller.setSessionIds(SessionIds.SINGLE);
        killSwitches.blockFirm(FIRM);
        deliver(killSwitch(0, 42L, KillSwitchScope.FIRM, FIRM, true));
        assertThat(killSwitches.isBlocked(OWN_SESSION, FIRM, 11)).isTrue();
        killSwitches.unblockFirm(FIRM);
        assertThat(killSwitches.isBlocked(OWN_SESSION, FIRM, 11)).isFalse();
        assertThat(killSwitches.logBlocks().view().isEmpty()).isTrue();
    }

    @Test
    void aReleaseRecordEndsTheLocalBlockOnACluster() {
        killSwitches.blockFirm(FIRM);
        deliver(killSwitch(0, 40L, KillSwitchScope.FIRM, FIRM, false));
        assertThat(killSwitches.isFirmBlocked(FIRM)).isFalse();
    }

    @Test
    void anOwnOrderAcceptedAfterTheBlockIsCancelledAndOneBeforeIsNot() {
        order(1L, OWN_SESSION);
        order(2L, OWN_SESSION);
        deliver(accepted(1L, OWN_SESSION, 0, 9L));
        deliver(killSwitch(0, 10L, KillSwitchScope.FIRM, FIRM, true));
        deliver(accepted(2L, OWN_SESSION, 0, 11L));
        assertThat(cancels).containsExactly(2L);
    }

    @Test
    void anotherGatewaysOrderIsNotSwept() {
        order(3L, OTHER_SESSION); // as if this gateway knew it: its events are not this gateway's
        deliver(killSwitch(0, 10L, KillSwitchScope.FIRM, FIRM, true));
        deliver(accepted(3L, OTHER_SESSION, 0, 11L));
        assertThat(cancels).isEmpty();
    }

    @Test
    void anOrderAcceptedAfterTheReleaseIsNotSwept() {
        order(1L, OWN_SESSION);
        deliver(breach(0, 10L, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.REJECT_NEW));
        deliver(breach(0, 12L, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.NONE));
        deliver(accepted(1L, OWN_SESSION, 0, 13L));
        assertThat(cancels).isEmpty();
    }

    @Test
    void underHaltTheSweepCancelsAsTheVenue() {
        MutableOrderContext ctx = order(1L, OWN_SESSION);
        deliver(breach(1, 10L, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.HALT));
        deliver(accepted(1L, OWN_SESSION, 1, 11L));
        assertThat(cancels).containsExactly(1L);
        assertThat(ctx.cancelText()).isEqualTo(BlockSweep.BREACH_LEVEL_TEXT);
    }

    @Test
    void aRefusedSweepCancelIsSentAgainWhenTheOutstandingReplaceIsAnswered() {
        MutableOrderContext ctx = order(1L, OWN_SESSION);
        deliver(breach(0, 10L, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.REJECT_NEW));
        deliver(accepted(1L, OWN_SESSION, 0, 11L));
        ctx.beginRequest(true, "RPL-1");
        deliver(cancelRefused(1L, 0, 12L));
        assertThat(cancels).containsExactly(1L);
        deliver(new Event(EventType.EXEC_REPORT.wireValue(), 1L, ExecType.REPLACE.wireValue(), OWN_SESSION,
                id(0, 13L)) {
            @Override public long leavesQuantity() { return 100L; }
        });
        assertThat(cancels).containsExactly(1L, 1L);
    }

    @Test
    void cancelAllEndsTheFirmsSuspendedOrders() {
        MutableOrderContext suspended = order(1L, OWN_SESSION);
        suspended.markSuspended();
        suspended.markSuspendedEntrySent();
        deliver(breach(0, 10L, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.REJECT_NEW));
        assertThat(ends).isEmpty();
        deliver(breach(0, 11L, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.CANCEL_ALL));
        assertThat(ends).containsExactly(1L);
        assertThat(suspended.cancelText()).isEqualTo(BlockSweep.BREACH_LEVEL_TEXT);
    }

    @Test
    void outsideAClusterACancellingRecordEndsSuspendedOrdersOnlyWhileTheDecidersStateCancels() {
        poller.setSessionIds(SessionIds.SINGLE);
        MutableOrderContext suspended = order(1L, OWN_SESSION);
        suspended.markSuspended();
        suspended.markSuspendedEntrySent();
        // A late cancel-all record after the decider has released: nothing is ended.
        deliver(breach(0, 10L, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.CANCEL_ALL));
        assertThat(ends).isEmpty();
        // The decider applies cancel-all itself; its record then ends the suspended order.
        killSwitches.logBlocks().breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.CANCEL_ALL, 0L,
                0L, 0L, 0L);
        deliver(breach(0, 11L, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.CANCEL_ALL));
        assertThat(ends).containsExactly(1L);
        // No record is written outside a cluster: the end closes the order here.
        assertThat(suspended.closedStatus()).isEqualTo(MutableOrderContext.CLOSED_CANCELLED);
    }

    @Test
    void aRecordOfAnUnknownScopeLimitOrActionIsPassedOver() {
        deliver(new Event(EventType.KILL_SWITCH_ACK.wireValue(), FIRM, 9, 0, id(0, 1L)) {
            @Override public long fillPrice() { return 1L; }
        });
        deliver(new Event(EventType.BREACH_LEVEL_ACK.wireValue(), FIRM, 9, 0, id(0, 2L)));
        deliver(new Event(EventType.BREACH_LEVEL_ACK.wireValue(), FIRM, 1, 0, id(0, 3L)) {
            @Override public long fillPrice() { return 42L; }
        });
        assertThat(killSwitches.logBlocks().view().isEmpty()).isTrue();
    }

    @Test
    void withoutASweepTheRecordsAreStillNoOrdersEvents() {
        poller.setBlockSweep(null);
        order(1L, OWN_SESSION);
        deliver(killSwitch(0, 10L, KillSwitchScope.FIRM, FIRM, true));
        deliver(accepted(1L, OWN_SESSION, 0, 11L));
        assertThat(poller.blockSweep()).isNull();
        assertThat(cancels).isEmpty();
        assertThat(killSwitches.logBlocks().view().isEmpty()).isTrue();
    }

    /// A matching event with its type, order or target, exec type, session and stream identity.
    private static class Event implements MatchingEvent {
        private final int type;
        private final long orderId;
        private final int execType;
        private final int session;
        private final long streamId;

        Event(final int typeArg, final long orderIdArg, final int execTypeArg, final int sessionArg,
                final long streamIdArg) {
            this.type = typeArg;
            this.orderId = orderIdArg;
            this.execType = execTypeArg;
            this.session = sessionArg;
            this.streamId = streamIdArg;
        }

        @Override public int eventType()            { return type; }
        @Override public long orderId()             { return orderId; }
        @Override public int execType()             { return execType; }
        @Override public long fillPrice()           { return 0L; }
        @Override public long fillQuantity()        { return 0L; }
        @Override public long leavesQuantity()      { return 0L; }
        @Override public long cumulativeQuantity()  { return 0L; }
        @Override public long eventSeqNo()          { return 0L; }
        @Override public long receiptTimestampNs()  { return 0L; }
        @Override public long executionTimestampNs(){ return 0L; }
        @Override public String clOrdId()           { return ""; }
        @Override public int sessionId()            { return session; }
        @Override public long streamEventId()       { return streamId; }
    }
}
