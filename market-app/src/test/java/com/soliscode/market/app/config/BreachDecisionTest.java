/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PublishedTotals;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.Transport;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.session.AdminCommandHandler;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.BlockSweep;
import com.soliscode.market.session.BreachDecider;
import com.soliscode.market.session.BreachReleases;
import com.soliscode.market.session.BreachState;
import com.soliscode.market.session.BreachTotals;
import com.soliscode.market.session.FirmOpenOrderTracker;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.LimitResolver;
import com.soliscode.market.session.LogBlocks;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.RestingOrderCounts;
import com.soliscode.market.session.SessionRegistry;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0587 (ADR 059, section 2): the decider's wiring in a session process: who decides, the
/// command it sends, the firms it evaluates, its meters and its thread.
@Tag("unit")
class BreachDecisionTest {

    private static final String LIST = BreachLevelSettings.PREFIX + ".firm-resting-orders";

    @Test
    @DisplayName("the command carries the firm, the limit and every value of the state")
    void theCommand() {
        BreachState state = new BreachState(0b101L, BreachAction.CANCEL_ALL, 250L, 40L, 0x5EEDL);
        MatchingCommand command = BreachDecision.command(7, BreachLimit.FIRM_RESTING_ORDERS, state);
        assertThat(command.commandType()).isEqualTo(CommandType.BREACH_LEVEL.wireValue());
        assertThat(command.instrumentId()).isEqualTo(-1);
        assertThat(command.firmId()).isEqualTo(7);
        assertThat((int) command.side()).isEqualTo(BreachLimit.FIRM_RESTING_ORDERS.wireValue());
        assertThat(command.quantity()).isEqualTo(0b101L);
        assertThat((int) command.orderType()).isEqualTo(BreachAction.CANCEL_ALL.wireValue());
        assertThat(command.minQuantity()).isEqualTo(0x5EEDL);
        assertThat(command.stopPrice()).isEqualTo(250L);
        assertThat(command.price()).isEqualTo(40L);
    }

    @Test
    @DisplayName("off a cluster the sender sends to the one transport")
    @SuppressWarnings("unchecked")
    void theSenders() {
        Transport<MatchingCommand, MatchingEvent> transport = mock(Transport.class);
        when(transport.send(any(MatchingCommand.class))).thenReturn(true);
        assertThat(BreachDecision.single(transport).send(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachState.NONE))
                .isTrue();
    }

    @Test
    @DisplayName("the firms are the configured sessions' and those with their own list, built again on a change")
    void theFirms() {
        SessionRegistry sessions = new SessionRegistry();
        sessions.register(new SessionRegistry.SessionInfo("MARKET", "A", 3, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), false));
        Supplier<int[]> firms = BreachDecision.firms(sessions, Set.of(9));
        assertThat(firms.get()).containsExactlyInAnyOrder(3, 9);
        assertThat(firms.get()).containsExactlyInAnyOrder(3, 9);
        sessions.register(new SessionRegistry.SessionInfo("MARKET", "B", 4, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), false));
        assertThat(firms.get()).containsExactlyInAnyOrder(3, 4, 9);
    }

    @Test
    @DisplayName("the decider starts when it may, ticks, takes the copy, and registers its meters")
    void theDecisionTicks() {
        RestingOrderCounts resting = new RestingOrderCounts(0, 10, 0);
        BreachTotals totals = new BreachTotals(new FirmOpenOrderTracker(null), resting,
                new LimitResolver(mock(SystemConfigService.class)));
        List<BreachState> sent = new ArrayList<>();
        BreachDecider decider = new BreachDecider(BreachLevelSettings.resolve(env(rejectAt(50))),
                new KillSwitchRegistry().logBlocks(), 1, (shard, firm, limit, state) -> sent.add(state), true, totals,
                () -> new int[] {3}, System::nanoTime, BreachDecider.DEFAULT_RESEND_NANOS);
        AtomicBoolean ready = new AtomicBoolean();
        BreachDecision decision = new BreachDecision(decider, totals, ready::get);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        BreachDecision.meters(meters, decider);

        decision.tick(1L);
        assertThat(decider.started()).as("not ready").isFalse();
        ready.set(true);
        decision.setOthers(new Shares(6L));
        decision.tick(2L);
        assertThat(decider.started()).isTrue();
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).action()).isEqualTo(BreachAction.REJECT_NEW);
        assertThat(meters.get("session.breach-levels.decided").tag("action", "reject-new").tag("change", "set")
                .functionCounter().count()).isEqualTo(1.0);
        assertThat(decision.decider()).isSameAs(decider);

        decision.setReady(() -> false);
        decision.startOwnThread();
        decision.startOwnThread(); // once
        decision.close();

        BreachDecision none = BreachDecision.none();
        none.tick(1L);
        none.setOthers(PublishedTotals.NONE);
        none.startOwnThread();
        none.close();
        assertThat(none.decider()).isNull();
    }

    @Test
    @DisplayName("off a cluster the session process decides when a level is set; with none, a release says so")
    void offAClusterTheSessionProcessDecides() {
        AdminCommandHandler admin = mock(AdminCommandHandler.class);
        BreachDecision off = decision(env(Map.of()), null, admin);
        assertThat(off.decider()).isNull();
        ArgumentCaptor<BreachReleases> releases = ArgumentCaptor.forClass(BreachReleases.class);
        verify(admin).setBreachReleases(releases.capture());
        assertThat(releases.getValue().release(3, BreachLimit.FIRM_OPEN_EXPOSURE).text()).contains("no breach levels");

        AdminCommandHandler deciding = mock(AdminCommandHandler.class);
        BreachDecision on = decision(env(rejectAt(50)), null, deciding);
        try {
            BreachDecider decider = Objects.requireNonNull(on.decider());
            verify(deciding).setBreachReleases(decider);
        } finally {
            on.close();
        }
    }

    @Test
    @DisplayName("T-0588: on a matching cluster no gateway decides; each queues a release for shard 0, and says if "
            + "it could not")
    void onAClusterEveryGatewayQueuesAReleaseForShardZero() {
        for (final int gateway : new int[] {1, 2}) {
            AdminCommandHandler admin = mock(AdminCommandHandler.class);
            MatchingChannelCluster cluster = cluster(gateway);
            ClusterSessionTransport shardZero = (ClusterSessionTransport) cluster.shardTransports().get(0);
            BreachDecision decision = decision(env(rejectAt(50)), cluster, admin);
            assertThat(decision.decider()).isNull();
            ArgumentCaptor<BreachReleases> releases = ArgumentCaptor.forClass(BreachReleases.class);
            verify(admin).setBreachReleases(releases.capture());

            when(shardZero.send(any(MatchingCommand.class))).thenReturn(true);
            BreachReleases.Outcome queued = releases.getValue().release(3, BreachLimit.FIRM_RESTING_ORDERS);
            assertThat(queued).isEqualTo(new BreachReleases.Outcome(true, BreachLevelConfiguration.QUEUED_TEXT, true));
            ArgumentCaptor<MatchingCommand> sent = ArgumentCaptor.forClass(MatchingCommand.class);
            verify(shardZero).send(sent.capture());
            assertThat(sent.getValue().commandType()).isEqualTo(CommandType.BREACH_RELEASE.wireValue());
            assertThat(sent.getValue().firmId()).isEqualTo(3);
            assertThat(sent.getValue().side()).isEqualTo(BreachLimit.FIRM_RESTING_ORDERS.wireValue());
            assertThat(sent.getValue().instrumentId()).isEqualTo(-1);

            when(shardZero.send(any(MatchingCommand.class))).thenReturn(false);
            assertThat(releases.getValue().release(3, BreachLimit.FIRM_RESTING_ORDERS)).isEqualTo(
                    new BreachReleases.Outcome(false, BreachLevelConfiguration.NOT_QUEUED_TEXT, true));
        }
    }

    @Test
    @DisplayName("off a cluster the poller's sweep follows the decider: a firm it applies as cancelling has its "
            + "suspended orders ended; no poller or no sweep, nothing is followed")
    void offAClusterTheSweepFollowsTheDecider() {
        OrderContextStore store = new OrderContextStore();
        MutableOrderContext ctx = new MutableOrderContext(new OrderContext(1L, "ORD-1", 1, 3, 0, 0, 0, 10_000L, 100L,
                0L, 0L, 11, 7, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null);
        store.put(ctx);
        ctx.markSuspended();
        ctx.markSuspendedEntrySent();
        List<Long> ends = new ArrayList<>();
        BlockSweep sweep = new BlockSweep(new LogBlocks(), store, (session, instrument, order) -> true,
                (instrument, order) -> ends.add(order), System::nanoTime);
        ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);
        when(poller.blockSweep()).thenReturn(sweep);
        BreachDecider decider = mock(BreachDecider.class);
        ArgumentCaptor<IntConsumer> listener = ArgumentCaptor.forClass(IntConsumer.class);

        BreachDecision.followSuspended(decider, poller);
        verify(decider).onCancelling(listener.capture());
        listener.getValue().accept(7);
        assertThat(ends).containsExactly(1L);
        assertThat(ctx.closedStatus()).isEqualTo(MutableOrderContext.CLOSED_CANCELLED);

        BreachDecider none = mock(BreachDecider.class);
        BreachDecision.followSuspended(none, null);
        BreachDecision.followSuspended(none, mock(ArtioOutboundEventPoller.class));
        verify(none, never()).onCancelling(any());
    }

    @SuppressWarnings("unchecked")
    private static BreachDecision decision(final StandardEnvironment environment,
            final @Nullable MatchingChannelCluster cluster, final AdminCommandHandler admin) {
        ObjectProvider<Transport<MatchingCommand, MatchingEvent>> transport = mock(ObjectProvider.class);
        when(transport.getObject()).thenReturn(mock(Transport.class));
        ObjectProvider<MatchingChannelCluster> channel = mock(ObjectProvider.class);
        when(channel.getIfAvailable()).thenReturn(cluster);
        ObjectProvider<AdminCommandHandler> handler = mock(ObjectProvider.class);
        when(handler.getIfAvailable()).thenReturn(admin);
        doAnswer(invocation -> {
            ((Consumer<AdminCommandHandler>) invocation.getArgument(0)).accept(admin);
            return null;
        }).when(handler).ifAvailable(any());
        ObjectProvider<MeterRegistry> meters = mock(ObjectProvider.class);
        ObjectProvider<TestResetService> testReset = mock(ObjectProvider.class);
        ObjectProvider<ArtioOutboundEventPoller> poller = mock(ObjectProvider.class);
        return new BreachLevelConfiguration().breachDecision(environment, new KillSwitchRegistry(),
                new FirmOpenOrderTracker(null), new RestingOrderCounts(0, 0, 0),
                new LimitResolver(mock(SystemConfigService.class)), new SessionRegistry(), transport, channel,
                handler, meters, testReset, poller);
    }

    private static MatchingChannelCluster cluster(final int producerId) {
        MatchingChannelCluster cluster = mock(MatchingChannelCluster.class);
        when(cluster.settings()).thenReturn(new MatchingChannelCluster.Settings(List.of(), 1, "aeron:udp", producerId,
                100L));
        when(cluster.shardTransports()).thenReturn(List.of(mock(ClusterSessionTransport.class)));
        return cluster;
    }

    private static Map<String, Object> rejectAt(final int at) {
        Map<String, Object> keys = new HashMap<>();
        keys.put(LIST + "[0].at", String.valueOf(at));
        keys.put(LIST + "[0].action", "reject-new");
        keys.put(LIST + "[0].release", "operator");
        return keys;
    }

    private static StandardEnvironment env(final Map<String, Object> keys) {
        StandardEnvironment env = new StandardEnvironment();
        env.setConversionService(new ApplicationConversionService());
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        return env;
    }

    /// The other gateways' resting orders of every firm.
    private record Shares(long resting) implements PublishedTotals {
        @Override
        public Pair firm(final int firmId) {
            return new Pair(0L, resting);
        }

        @Override
        public Pair position(final int accountId, final int instrumentId) {
            return Pair.ZERO;
        }

        @Override
        public Pair dailyVolume(final int accountId, final int instrumentId) {
            return Pair.ZERO;
        }

        @Override
        public long ageNanos(final long nowNanos) {
            return 0L;
        }
    }
}
