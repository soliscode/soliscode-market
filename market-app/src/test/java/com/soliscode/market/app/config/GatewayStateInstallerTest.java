/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import com.soliscode.market.aggregation.ReadBackProtocol;
import com.soliscode.market.aggregation.ReadBackProtocol.Heading;
import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.State;
import com.soliscode.market.aggregation.ReadBackProtocol.UsedClOrdId;
import com.soliscode.market.aggregation.ReadBackState;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.BlockSweep;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.FirmOpenOrderTracker;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.LogBlocks;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OpenOrderTrackers;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.PositionFillHandler;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.RestingOrderCounts;
import com.soliscode.market.session.WaitingReports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0513 (ADR 056, section 4, step 4, and section 1) — a gateway's state built from a replica's
/// answer: the open orders with their exposure and counts, the used `ClOrdID`s, the order ids'
/// count and the sessions' numbers above what the answer holds, the gateway's own `ExecID`s under
/// its fence record in its first shard, the count of what each session is owed started at the
/// state's places, and the good-till-date orders given to the expiry monitor once the shards'
/// output is released.
@Tag("unit")
class GatewayStateInstallerTest {

    private static final long INCARNATION = 0xA1L;
    private static final long NOW = 1_700_000_000_000L;
    private static final int FIRM = 7;
    private static final long OPEN = (9L << 48) | 21L;
    private static final long SUSPENDED = (4L << 48) | 22L;
    private static final long GTD = (5L << 48) | 23L;
    private static final List<RecordId> FENCES = List.of(new RecordId(INCARNATION, 90L),
            new RecordId(INCARNATION + 1, 35L));
    private static final List<RecordId> PLACES = List.of(new RecordId(INCARNATION, 120L),
            new RecordId(INCARNATION + 1, 55L));

    private final OrderContextStore store = new OrderContextStore();
    private final OpenOrderTrackers exposure = new OpenOrderTrackers(0L);
    private final RestingOrderCounts resting = new RestingOrderCounts(0, 0, 0);
    private final ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
    private final ExecIdGenerator execIds = new ExecIdGenerator(500L);
    private final GtdExpiryMonitor expiries = mock(GtdExpiryMonitor.class);
    private final TradingSessions tradingSessions = mock(TradingSessions.class);
    private final VenueClock clock = mock(VenueClock.class);
    private final WaitingReports waiting = new WaitingReports(2);
    private final List<List<RecordId>> beforeRelease = new ArrayList<>();

    @Test
    @DisplayName("the orders are built, the ids start above the answer's, the ExecIDs are under the fence record "
            + "of the first shard, and the waiting reports start at the state's places")
    void theStateIsInstalled() {
        when(clock.millis()).thenReturn(NOW);
        GatewayStateInstaller installer = installer(expiries, tradingSessions);

        installer.install(state(), FENCES);

        MutableOrderContext open = store.get(OPEN);
        assertThat(open).isNotNull();
        assertThat(open.symbol()).isEqualTo("AAPL");
        assertThat(open.clOrdId()).isEqualTo("CL-2");
        assertThat(open.prevClOrdId()).isEqualTo("CL-1");
        assertThat(open.leavesQty()).isEqualTo(60L);
        assertThat(open.cumQty()).isEqualTo(40L);
        MutableOrderContext suspended = store.get(SUSPENDED);
        assertThat(suspended).isNotNull();
        assertThat(suspended.isSuspended()).isTrue();
        assertThat(exposure.exposureOf(9)).isEqualTo(250L);
        assertThat(exposure.exposureOf(4)).as("a suspended order's exposure is not counted").isZero();
        assertThat(resting.total()).as("T-0584: the suspended order too, as the live path counts it").isEqualTo(3);
        assertThat(resting.countOfFirm(FIRM)).as("its block says no firm counted it").isEqualTo(2);

        assertThat(store.isClOrdIdUsed("CL-1")).as("the one before the open order's replace").isTrue();
        assertThat(store.isClOrdIdUsed("CL-CLOSED")).isTrue();
        assertThat(store.retiredClOrdIds()).as("the open order's current ClOrdID is not kept twice").isEqualTo(2);

        verify(acceptor).raiseOrderIdFloor(77L);
        verify(acceptor).raiseSessionIdFloor(9);
        assertThat(execIds.next()).isEqualTo(VenueIds.execId(INCARNATION, 0, 90L) + ".1");

        assertThat(waiting.started()).isTrue();
        List<WaitingReports.Place> places = new ArrayList<>();
        waiting.logon("FIRM1", true, places);
        assertThat(places).containsExactly(new WaitingReports.Place(INCARNATION, 120L),
                new WaitingReports.Place(INCARNATION + 1, 55L));
        assertThat(waiting.possiblySent(0, 90L)).isTrue();
        assertThat(waiting.possiblySent(0, 91L)).isFalse();
        assertThat(waiting.possiblySent(1, 35L)).isTrue();
        assertThat(waiting.possiblySent(1, 36L)).isFalse();
        assertThat(beforeRelease).containsExactly(PLACES);
        // Before the output is released: an order's end that arrives after it finds the order registered.
        verify(expiries).recover(any(), any());
    }

    @Test
    @DisplayName("as the state is installed, before the output is released, the good-till-date orders are given "
            + "to the expiry monitor, which holds the logons while expiries are due; an instrument is closed by "
            + "its schedule")
    void theGoodTillDateOrdersAreRecovered() {
        when(clock.millis()).thenReturn(NOW);
        when(expiries.recover(any(), any())).thenReturn(1);
        when(tradingSessions.stateAt(eq(1), eq(Instant.ofEpochMilli(NOW))))
                .thenReturn(TradingSessions.ScheduledState.CLOSED);
        when(tradingSessions.stateAt(eq(2), eq(Instant.ofEpochMilli(NOW)))).thenReturn(
                new TradingSessions.ScheduledState(TradingState.CONTINUOUS, AuctionSubPhase.NONE, null));
        GatewayStateInstaller installer = installer(expiries, tradingSessions);

        installer.install(state(), FENCES);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Iterable<MutableOrderContext>> recovered = ArgumentCaptor.forClass(Iterable.class);
        ArgumentCaptor<IntPredicate> closedNow = ArgumentCaptor.forClass(IntPredicate.class);
        verify(expiries).recover(recovered.capture(), closedNow.capture());
        assertThat(recovered.getValue()).extracting(MutableOrderContext::orderId).containsExactly(GTD);
        assertThat(closedNow.getValue().test(1)).isTrue();
        assertThat(closedNow.getValue().test(2)).isFalse();
        verify(acceptor).setOverdueExpiryHold(any());
        installer.done();
        verify(expiries).recover(any(), any()); // once: nothing more at the release
    }

    @Test
    @DisplayName("with no schedules no instrument counts as closed, and nothing due is no news")
    void withNoSchedulesNoInstrumentIsClosed() {
        when(clock.millis()).thenReturn(NOW);
        GatewayStateInstaller installer = installer(expiries, null);
        installer.install(state(), FENCES);

        installer.done();

        ArgumentCaptor<IntPredicate> closedNow = ArgumentCaptor.forClass(IntPredicate.class);
        verify(expiries).recover(any(), closedNow.capture());
        assertThat(closedNow.getValue().test(1)).isFalse();
    }

    @Test
    @DisplayName("nothing is recovered before a state is installed or with no expiry monitor; a reset forgets "
            + "the orders that the state before registered")
    void nothingIsRecoveredWithoutAStateOrAMonitor() {
        when(clock.millis()).thenReturn(NOW);
        GatewayStateInstaller installer = installer(expiries, tradingSessions);
        installer.done();
        verify(expiries, never()).recover(any(), any());
        verify(acceptor, never()).setOverdueExpiryHold(any());
        installer.install(state(), FENCES);
        installer.reset();
        installer.done();
        InOrder order = inOrder(expiries);
        order.verify(expiries).recover(any(), any());
        order.verify(expiries).forget();

        GatewayStateInstaller bare = installer(null, null);
        bare.install(state(), FENCES);
        bare.done();
        verify(acceptor).setOverdueExpiryHold(any()); // once, by the installer that has a monitor
    }

    @Test
    @DisplayName("a reset clears the orders, the exposure and the counts, so that a second answer is built afresh")
    void aResetClearsWhatWasBuilt() {
        when(clock.millis()).thenReturn(NOW);
        GatewayStateInstaller installer = installer(expiries, tradingSessions);
        installer.install(state(), FENCES);

        installer.reset();

        assertThat(store.get(OPEN)).isNull();
        assertThat(store.isClOrdIdUsed("CL-2")).isFalse();
        assertThat(exposure.ordersTracked()).isZero();
        assertThat(resting.total()).isZero();

        installer.install(state(), FENCES);
        assertThat(exposure.exposureOf(9)).isEqualTo(250L);
        assertThat(resting.total()).isEqualTo(3);
    }

    @Test
    @DisplayName("a gateway that tracks neither exposure nor counts installs and resets")
    void withoutTrackers() {
        when(clock.millis()).thenReturn(NOW);
        GatewayStateInstaller installer = new GatewayStateInstaller(store, null, null, id -> "AAPL", acceptor,
                execIds, null, null, clock, waiting, beforeRelease::add);

        List<String> after = new java.util.ArrayList<>();
        installer.setAfterReadBack(() -> after.add("end of day"));
        installer.install(new State(new Heading(true, false, 0L, 0L, PLACES), 0L, List.of(), List.of()), FENCES);
        installer.done();
        assertThat(after).as("T-0523: the end of day's start-up follows the read-back").containsExactly("end of day");
        installer.reset();

        verify(acceptor).raiseOrderIdFloor(0L);
        verify(acceptor).raiseSessionIdFloor(0);
        assertThat(beforeRelease).hasSize(1);
    }

    @Test
    @DisplayName("an open order of an instrument that the gateway does not know stops the read-back")
    void anUnknownInstrumentStopsTheReadBack() {
        when(clock.millis()).thenReturn(NOW);
        GatewayStateInstaller installer = new GatewayStateInstaller(store, exposure, resting, id -> null, acceptor,
                execIds, expiries, tradingSessions, clock, waiting, beforeRelease::add);

        assertThatThrownBy(() -> installer.install(state(), FENCES)).isInstanceOf(IllegalStateException.class);

        verify(acceptor, never()).raiseSessionIdFloor(anyInt());
        assertThat(waiting.started()).isFalse();
        assertThat(beforeRelease).isEmpty();
    }

    @Test
    @DisplayName("T-0584: the gateway's own share is read back: firm exposure (suspended orders too), positions "
            + "and daily volumes, and a reset clears them")
    void theOwnShareIsReadBack() {
        when(clock.millis()).thenReturn(NOW);
        FirmOpenOrderTracker firms = new FirmOpenOrderTracker(null);
        PositionStore positions = new PositionStore();
        DailyVolumeStore volumes = new DailyVolumeStore();
        GatewayStateInstaller installer = installer(expiries, tradingSessions);
        installer.ownShare(firms, positions, volumes);
        State state = new State(new Heading(true, false, 0L, 0L, PLACES), 77L, List.of(
                order(OPEN, false, TimeInForce.DAY.wireValue(), 250L, 60L, 40L, "CL-2", "CL-1", 300L),
                order(SUSPENDED, true, TimeInForce.DAY.wireValue(), 250L, 100L, 0L, "CL-S", "", 500L)),
                List.of(), List.of(new ReadBackProtocol.OwnPosition(1, 3, 40L, 15L)),
                List.of(new ReadBackProtocol.OwnVolume(1, 3, 0, 30L, 3_000L),
                        new ReadBackProtocol.OwnVolume(1, 3, 1, 25L, 2_500L)));

        installer.install(state, FENCES);

        assertThat(firms.exposureOf(FIRM)).as("both orders' firmCounted").isEqualTo(800L);
        assertThat(positions.getOrCreate(1, 3).longQty()).isEqualTo(40L);
        assertThat(positions.getOrCreate(1, 3).shortQty()).isEqualTo(15L);
        assertThat(resting.total()).as("the open order, and the suspended one counted for its firm").isEqualTo(2);
        assertThat(volumes.checkLimits(1, 3, 0L, 0L, 55L, 5_500L)).as("the two shards' rows summed, at the limit")
                .isTrue();
        assertThat(volumes.checkLimits(1, 3, 1L, 0L, 55L, 0L)).as("one more is over").isFalse();

        installer.reset();
        assertThat(firms.exposureOf(FIRM)).isZero();
        assertThat(positions.size()).isZero();
        assertThat(volumes.checkLimits(1, 3, 55L, 0L, 55L, 0L)).isTrue();
    }

    @Test
    @DisplayName("T-0614: a read-back keeps RFQ's share of a position the replica holds as well")
    void aReadBackKeepsRfqsShareOfAPosition() {
        when(clock.millis()).thenReturn(NOW);
        PositionStore positions = new PositionStore();
        DailyVolumeStore volumes = new DailyVolumeStore();
        PositionFillHandler fills = new PositionFillHandler(positions, volumes, new OrderContextStore());
        fills.onRfqPosition(1, 3, 0, 7L);
        fills.onRfqPosition(1, 3, 1, 2L);
        GatewayStateInstaller installer = installer(expiries, tradingSessions);
        installer.ownShare(null, positions, volumes);
        installer.rfqShare(fills);
        State state = new State(new Heading(true, false, 0L, 0L, PLACES), 77L, List.of(), List.of(),
                List.of(new ReadBackProtocol.OwnPosition(1, 3, 40L, 15L)), List.of());

        installer.reset();
        installer.install(state, FENCES);

        assertThat(positions.getOrCreate(1, 3).longQty()).as("the replica's and RFQ's").isEqualTo(47L);
        assertThat(positions.getOrCreate(1, 3).shortQty()).isEqualTo(17L);
    }

    @Test
    @DisplayName("T-0587: the shards' blocks and breach states are installed, the open orders whose origin is after "
            + "a block of their shard are cancelled, and the suspended orders of a firm under cancel-all are ended")
    void theBlocksAreInstalledAndTheOrdersSwept() {
        when(clock.millis()).thenReturn(NOW);
        LogBlocks blocks = new LogBlocks();
        List<Long> cancels = new ArrayList<>();
        List<Long> ends = new ArrayList<>();
        BlockSweep sweep = new BlockSweep(blocks, store, (session, instrument, orderId) -> cancels.add(orderId),
                (instrument, orderId) -> ends.add(orderId), () -> 0L);
        GatewayStateInstaller installer = installer(null, null);
        installer.blocks(sweep);
        ReadBackProtocol.Order open = order(OPEN, false, TimeInForce.DAY.wireValue(), 250L, 60L, 40L, "CL-2", "CL-1");
        when(open.originRecord()).thenReturn(50L);
        ReadBackProtocol.Order early = order(GTD, false, TimeInForce.DAY.wireValue(), 0L, 100L, 0L, "CL-G", "");
        when(early.originRecord()).thenReturn(30L);
        ReadBackProtocol.Order suspended = order(SUSPENDED, true, TimeInForce.DAY.wireValue(), 0L, 100L, 0L, "CL-S",
                "");
        when(suspended.originRecord()).thenReturn(1L);
        State state = new State(new Heading(true, false, 0L, 0L, PLACES), 77L, List.of(open, early, suspended),
                List.of(), List.of(), List.of(),
                List.of(new ReadBackProtocol.KillSwitchBlock(0, KillSwitchScope.FIRM, FIRM, 60L, 40L)),
                List.of(new ReadBackProtocol.BreachState(1, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L,
                        BreachAction.CANCEL_ALL, 0L, 0L, 0L, 70L, 70L)));

        installer.install(state, FENCES);

        assertThat(blocks.view().killSwitchSince(0, KillSwitchScope.FIRM, FIRM)).isEqualTo(40L);
        assertThat(blocks.view().firmAction(FIRM)).isEqualTo(BreachAction.CANCEL_ALL);
        assertThat(cancels).as("after the block's first record; not the order before it").containsExactly(OPEN);
        assertThat(ends).as("whatever its origin").containsExactly(SUSPENDED);

        installer.reset();
        assertThat(blocks.view().isEmpty()).isTrue();
        assertThat(sweep.sweeping()).isZero();
    }

    @Test
    @DisplayName("T-0523: the read-back seeds the shards' dates and takes up the producer's venue commands")
    void theReadBackSeedsTheShardsDatesAndTakesUpTheVenueCommands() {
        when(clock.millis()).thenReturn(NOW);
        GatewayStateInstaller installer = installer(null, null);
        ShardDays days = new ShardDays(2);
        List<List<Long>> offered = List.of(new java.util.ArrayList<>(), new java.util.ArrayList<>());
        VenueCommandSender sender = VenueCommandSender.cluster(3, new VenueCommandSender.Shards() {
            @Override
            public int count() {
                return 2;
            }

            @Override
            public int offer(final int shard, final com.soliscode.market.api.MatchingCommand command) {
                offered.get(shard).add(command.orderId());
                return com.soliscode.market.cluster.ClusterSessionTransport.OFFERED;
            }
        });
        installer.setShardDays(days);
        installer.setVenueCommands(sender);
        long id = com.soliscode.market.api.VenueCommandIds.of(3, 4);
        State state = new State(new Heading(true, false, 0L, 0L, PLACES), 0L, List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), 4L,
                List.of(new ReadBackProtocol.VenueCommand(id, com.soliscode.market.api.CommandType.CLOSE_DAY
                        .wireValue(), -1, 20260105L, 0L, 0L, 0L, 0, 0, 0, List.of(1))),
                List.of(new ReadBackProtocol.ShardDay(0, 20260105L, false, 0L, 20260102L),
                        new ReadBackProtocol.ShardDay(1, 0L, false, 0L, 0L)));
        try {
            installer.install(state, FENCES);
            assertThat(offered.get(0)).isEmpty();
            assertThat(offered.get(1)).containsExactly(id);
            assertThat(days.days()[0]).isNotNull();
            assertThat(days.days()[1]).as("a shard with no date stays unknown").isNull();
            assertThat(com.soliscode.market.api.VenueCommandIds.count(sender.send(new com.soliscode.market.transport
                    .inprocess.MutableMatchingCommand().commandType(com.soliscode.market.api.CommandType
                    .KILL_SWITCH_FIRM.wireValue()).instrumentId(-1)))).isEqualTo(5L);
        } finally {
            sender.stop();
        }
    }

    private GatewayStateInstaller installer(final @Nullable GtdExpiryMonitor monitor,
            final @Nullable TradingSessions sessions) {
        return new GatewayStateInstaller(store, exposure, resting, id -> "AAPL", acceptor, execIds, monitor,
                sessions, clock, waiting, beforeRelease::add);
    }

    private static State state() {
        return new State(new Heading(true, false, 0L, 0L, PLACES), 77L, List.of(
                order(OPEN, false, TimeInForce.DAY.wireValue(), 250L, 60L, 40L, "CL-2", "CL-1"),
                order(SUSPENDED, true, TimeInForce.DAY.wireValue(), 250L, 100L, 0L, "CL-S", ""),
                order(GTD, false, TimeInForce.GTD.wireValue(), 0L, 100L, 0L, "CL-G", "")),
                List.of(new UsedClOrdId("FIRM1", "CL-2", 0, OPEN, false, 0L),
                        new UsedClOrdId("FIRM1", "CL-1", 0, OPEN, false, 0L),
                        new UsedClOrdId("FIRM1", "CL-CLOSED", 1, (9L << 48) | 3L, true, NOW - 1_000L)));
    }

    private static ReadBackProtocol.Order order(final long orderId, final boolean suspended, final int timeInForce,
            final long counted, final long open, final long done, final String clOrdId, final String previous) {
        return order(orderId, suspended, timeInForce, counted, open, done, clOrdId, previous, 0L);
    }

    private static ReadBackProtocol.Order order(final long orderId, final boolean suspended, final int timeInForce,
            final long counted, final long open, final long done, final String clOrdId, final String previous,
            final long firmCounted) {
        boolean gtd = timeInForce == TimeInForce.GTD.wireValue();
        ClientBlock block = new ClientBlock();
        assertThat(block.encode(suspended ? ClientBlock.TYPE_SUSPENDED : ClientBlock.TYPE_ORDER, new OrderContext(
                orderId, "CL-1", 1, (int) (orderId >>> 48), 1, 2, timeInForce, 101_0000L, 100L, 0L, 0L, 1, FIRM,
                gtd ? NOW + 86_400_000L : 0L, 5L, gtd ? "20270115" : null, 0L, (byte) 0, 0, 0L, 0), "ACC-1", "FIRM1",
                null)).isTrue();
        block.counted(counted);
        block.firmCounts(firmCounted, firmCounted > 0L, NotionalBasis.DEFAULT);
        byte[] bytes = new byte[block.length()];
        System.arraycopy(block.bytes(), 0, bytes, 0, bytes.length);
        ReadBackState.After now = mock(ReadBackState.After.class);
        when(now.block()).thenReturn(bytes);
        when(now.openQuantity()).thenReturn(open);
        when(now.doneQuantity()).thenReturn(done);
        when(now.fillValue()).thenReturn(done * 101_0000L);
        when(now.clOrdId()).thenReturn(clOrdId);
        when(now.previousClOrdId()).thenReturn(previous);
        ReadBackProtocol.Order order = mock(ReadBackProtocol.Order.class);
        when(order.orderId()).thenReturn(orderId);
        when(order.suspended()).thenReturn(suspended);
        when(order.now()).thenReturn(now);
        return order;
    }
}
