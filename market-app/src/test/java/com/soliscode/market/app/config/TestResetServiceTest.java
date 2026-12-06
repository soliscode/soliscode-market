/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.Validator;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.fixmd.MarketDataArtioAcceptor;
import com.soliscode.market.matching.CollarKeys;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.DropCopyDispatcher;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.PendingCancelAllRegistry;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.session.RateLimitSettings;
import com.soliscode.market.session.TradePairingCoordinator;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0423: `TestResetService.resetAll` resets every component it holds, skips those that are absent,
/// and resumes the outbound poller whatever happens.
@Tag("unit")
class TestResetServiceTest {

    private static final ConfigKey<Integer> CHANGED = key("market.test.changed");
    private static final ConfigKey<Integer> UNCHANGED = key("market.test.unchanged");
    private static final ConfigKey<Integer> COLLAR = key("market.test.collar");
    private static final ConfigKey<Integer> FEATURE = key("market.test.feature");

    private final OrderContextStore contexts = mock(OrderContextStore.class);
    private final PendingCancelAllRegistry cancelAll = mock(PendingCancelAllRegistry.class);
    @SuppressWarnings("unchecked")
    private final Transport<MatchingCommand, MatchingEvent> matching = mock(Transport.class);
    private final DepthCacheStore depthCache = mock(DepthCacheStore.class);
    private final MarketDataArtioAcceptor mdAcceptor = mock(MarketDataArtioAcceptor.class);
    private final PositionStore positions = mock(PositionStore.class);
    private final DailyVolumeStore volumes = mock(DailyVolumeStore.class);
    private final TradePairingCoordinator pairing = mock(TradePairingCoordinator.class);
    private final DropCopyDispatcher dropCopy = mock(DropCopyDispatcher.class);
    private final ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);
    private final KillSwitchRegistry killSwitches = mock(KillSwitchRegistry.class);
    private final TradingScheduler scheduler = mock(TradingScheduler.class);
    private final MembershipService membership = mock(MembershipService.class);
    private final SystemConfigService config = mock(SystemConfigService.class);
    private final RateLimitKeys rateLimitKeys = mock(RateLimitKeys.class);
    private final CollarKeys collarKeys = mock(CollarKeys.class);
    private final AdminBroadcastChannel broadcast = mock(AdminBroadcastChannel.class);
    private final FeatureCatalogKeys featureKeys = mock(FeatureCatalogKeys.class);
    private final RateLimitSettings rateLimitSettings = mock(RateLimitSettings.class);
    private final EndOfDayRun endOfDay = mock(EndOfDayRun.class);

    private static ConfigKey<Integer> key(final String name) {
        return new ConfigKey<>(name, Integer.class, 1, Mutability.LIVE, TakesEffect.IMMEDIATE,
                Validator.alwaysValid());
    }

    @BeforeEach
    void stubs() {
        when(membership.allFirms()).thenReturn(List.of(
                new Firm(1, "SUSPENDED", false, true, 0L, 0L),
                new Firm(2, "ACTIVE", false, false, 0L, 0L)));
        when(membership.resumeFirm(anyInt(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(rateLimitKeys.all()).thenReturn(List.of(CHANGED, UNCHANGED));
        when(collarKeys.all()).thenReturn(List.of(COLLAR));
        when(featureKeys.all()).thenReturn(List.of(FEATURE));
        when(config.get(CHANGED)).thenReturn(5);
        when(config.get(UNCHANGED)).thenReturn(1);
        when(config.reset(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(poller.skipJournalToTail(any(Duration.class))).thenReturn(true);
    }

    private TestResetService full() {
        TestResetService service = new TestResetService(contexts, cancelAll, matching, depthCache, mdAcceptor,
                positions, volumes, pairing, dropCopy, poller, killSwitches, scheduler, membership, config,
                rateLimitKeys, collarKeys, broadcast, featureKeys);
        service.setRateLimitSettings(rateLimitSettings);
        service.setEndOfDayRun(endOfDay);
        return service;
    }

    private TestResetService bare() {
        return new TestResetService(contexts, cancelAll, matching, depthCache, null, positions, volumes, null,
                null, null, killSwitches, null, membership, null, null, null, null, null);
    }

    @Test
    void resetsEveryComponentWithThePollerPausedAndBroadcastsTheReset() {
        List<String> ran = new ArrayList<>();
        TestResetService service = full();
        service.setSettlementReset(() -> ran.add("settlement"));
        service.addSettlementReset(() -> ran.add("rfq settlement"));
        service.setOpenOrderReset(() -> ran.add("open orders"));
        service.setBreachDecisionReset(() -> ran.add("breach decision"));

        service.resetAll();

        InOrder order = inOrder(rateLimitSettings, endOfDay, poller, contexts, matching, scheduler, killSwitches);
        order.verify(rateLimitSettings).requestTestReset();
        order.verify(endOfDay).reset();
        order.verify(poller).pause();
        order.verify(contexts).reset();
        order.verify(matching).send(any());
        order.verify(matching).drain(any(), eq(4096));
        order.verify(matching).send(any());
        order.verify(scheduler).transitionAll(TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        order.verify(matching).drain(any(), eq(4096));
        order.verify(poller).skipJournalToTail(Duration.ofSeconds(5));
        order.verify(killSwitches).clearAll();
        order.verify(rateLimitSettings).requestTestReset();
        order.verify(poller).resume();

        ArgumentCaptor<MatchingCommand> sent = ArgumentCaptor.forClass(MatchingCommand.class);
        verify(matching, times(2)).send(sent.capture());
        assertThat(sent.getAllValues()).extracting(MatchingCommand::commandType)
                .containsOnly(CommandType.RESET.wireValue());
        verify(cancelAll).reset();
        verify(pairing).reset();
        verify(dropCopy).reset();
        verify(mdAcceptor).drainPendingEvents();
        verify(depthCache).reset();
        verify(positions).resetAll();
        verify(volumes).resetAll();
        // Only the suspended firm is resumed; only the changed rate-limit key is reset.
        verify(membership).resumeFirm(1, Principal.SYSTEM, "test reset");
        verify(membership, never()).resumeFirm(eq(2), any(), any());
        verify(config).reset(CHANGED, Principal.SYSTEM, "test reset");
        verify(config, never()).reset(eq(UNCHANGED), any(), any());
        verify(config).reset(COLLAR, Principal.SYSTEM, "test reset");
        verify(config).reset(FEATURE, Principal.SYSTEM, "test reset");
        assertThat(ran).containsExactly("open orders", "breach decision", "settlement", "rfq settlement");

        ArgumentCaptor<byte[]> frame = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<Integer> length = ArgumentCaptor.forClass(Integer.class);
        verify(broadcast).publish(frame.capture(), eq(0), length.capture());
        AdminBroadcastFrame.Decoded decoded = AdminBroadcastFrame.decode(frame.getValue(), 0, length.getValue());
        assertThat(decoded.commandType()).isEqualTo((byte) AdminCommandType.RESET_VENUE_STATE.wireValue());
    }

    @Test
    void skipsTheAbsentComponents() {
        bare().resetAll();

        verify(contexts).reset();
        verify(cancelAll).reset();
        verify(matching, times(2)).send(any());
        verify(matching, times(2)).drain(any(), eq(4096));
        // Without the market-data acceptor (topology-C primary) the depth cache is left to the relay.
        verify(depthCache, never()).reset();
        verify(positions).resetAll();
        verify(killSwitches).clearAll();
        verify(membership).resumeFirm(1, Principal.SYSTEM, "test reset");
    }

    @Test
    void aKeyThatFailsToResetDoesNotStopTheRest() {
        when(config.reset(eq(COLLAR), any(), any())).thenThrow(new IllegalStateException("refused"));
        List<String> ran = new ArrayList<>();
        TestResetService service = full();
        service.setSettlementReset(() -> ran.add("settlement"));

        service.resetAll();

        verify(config).reset(FEATURE, Principal.SYSTEM, "test reset");
        assertThat(ran).containsExactly("settlement");
    }

    @Test
    void theJournalNotReachingItsTailOnlyWarns() {
        when(poller.skipJournalToTail(any(Duration.class))).thenReturn(false);

        full().resetAll();

        verify(positions).resetAll();
        verify(poller).resume();
    }

    @Test
    void aFailedBroadcastDoesNotFailTheReset() {
        when(broadcast.publish(any(), anyInt(), anyInt())).thenThrow(new IllegalStateException("closed"));

        full().resetAll();

        verify(poller).resume();
    }

    @Test
    void resumesThePollerWhenAStepFails() {
        doThrow(new IllegalStateException("wedged")).when(killSwitches).clearAll();
        TestResetService service = full();

        assertThatThrownBy(service::resetAll).isInstanceOf(IllegalStateException.class).hasMessage("wedged");

        verify(poller).pause();
        verify(poller).resume();
        verify(broadcast, never()).publish(any(), anyInt(), anyInt());
    }
}
