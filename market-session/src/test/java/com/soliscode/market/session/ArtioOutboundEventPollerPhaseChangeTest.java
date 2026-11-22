/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Duration;
import java.util.HashMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0190 — the outbound-event poller feeds `PHASE_CHANGE`s, and the admin transition tokens they
/// carry, into the session trading-state cache.
@Tag("unit")
class ArtioOutboundEventPollerPhaseChangeTest {

    private final SessionTradingStateCache cache = new SessionTradingStateCache();

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("phase change updates the cache and records its transition token")
    void phaseChangeUpdatesTheCacheAndRecordsItsTransitionToken() {
        ArtioOutboundEventPoller poller = new ArtioOutboundEventPoller(
                (Transport<MatchingCommand, MatchingEvent>) mock(Transport.class),
                mock(OrderContextStore.class), mock(ArtioExecutionReportBuilder.class), new HashMap<>(),
                mock(PendingCancelAllRegistry.class), null, null, null, cache,
                mock(ArtioMarketAcceptor.class), participant -> null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        assertThat(cache.hasPhaseChangeFeed()).isTrue();

        poller.route(phaseChange(7, TradingState.HALTED, 0L));
        assertThat(cache.getState(7)).isEqualTo(TradingState.HALTED);
        assertThat(cache.awaitTransitionToken(7, 1L, Duration.ZERO)).as("untagged").isFalse();

        poller.route(phaseChange(7, TradingState.CONTINUOUS, 42L));
        assertThat(cache.getState(7)).isEqualTo(TradingState.CONTINUOUS);
        assertThat(cache.awaitTransitionToken(7, 42L, Duration.ZERO)).isTrue();
        assertThat(cache.awaitTransitionToken(8, 42L, Duration.ZERO)).as("per instrument").isFalse();
    }

    private static MatchingEvent phaseChange(final int instrumentId, final TradingState state, final long token) {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.eventType()).thenReturn(EventType.PHASE_CHANGE.wireValue());
        when(event.orderId()).thenReturn((long) instrumentId);
        when(event.execType()).thenReturn(state.wireValue());
        when(event.fillPrice()).thenReturn((long) AuctionSubPhase.NONE.wireValue());
        when(event.leavesQuantity()).thenReturn(token);
        return event;
    }
}
