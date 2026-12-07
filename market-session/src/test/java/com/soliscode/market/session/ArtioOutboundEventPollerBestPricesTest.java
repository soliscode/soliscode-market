/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// T-0323 — the outbound-event poller keeps the best-price cache from matching's `BEST_PRICES`
/// events, and does not treat them as order events.
@Tag("unit")
class ArtioOutboundEventPollerBestPricesTest {

    private final BestPriceCache cache = new BestPriceCache(4);
    private final OrderContextStore orders = mock(OrderContextStore.class);

    @SuppressWarnings("unchecked")
    private ArtioOutboundEventPoller poller() {
        ArtioOutboundEventPoller poller = new ArtioOutboundEventPoller(
                (Transport<MatchingCommand, MatchingEvent>) mock(Transport.class),
                orders, mock(ArtioExecutionReportBuilder.class), new HashMap<>(),
                mock(PendingCancelAllRegistry.class), null, null, null, new SessionTradingStateCache(),
                mock(ArtioMarketAcceptor.class), participant -> null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setBestPriceCache(cache);
        return poller;
    }

    @Test
    @DisplayName("best prices update the cache per instrument")
    void bestPricesUpdateTheCachePerInstrument() {
        ArtioOutboundEventPoller poller = poller();

        poller.route(bestPrices(7, 99_500_000_000L, 0L));
        poller.route(bestPrices(8, 10_000_000_000L, 10_010_000_000L));

        assertThat(cache.getBestBid(7)).isEqualTo(99_500_000_000L);
        assertThat(cache.getBestAsk(7)).as("no offer yet").isZero();
        assertThat(cache.getBestBid(8)).isEqualTo(10_000_000_000L);
        assertThat(cache.getBestAsk(8)).isEqualTo(10_010_000_000L);

        poller.route(bestPrices(7, 99_500_000_000L, 100_000_000_000L));
        assertThat(cache.getBestAsk(7)).isEqualTo(100_000_000_000L);
        verifyNoInteractions(orders);
    }

    @Test
    @DisplayName("T-0522: on a cluster another gateway's events are dropped before any lookup; its own and those of no "
            + "session are handled")
    void anotherGatewaysEventsAreDropped() {
        ArtioOutboundEventPoller poller = poller();
        poller.setSessionIds(SessionIds.cluster(1));

        MatchingEvent other = mock(MatchingEvent.class);
        when(other.eventType()).thenReturn(1);
        when(other.orderId()).thenReturn(2L << 48 | 5L);
        when(other.sessionId()).thenReturn(2 << 16 | 3);
        when(other.execType()).thenReturn(com.soliscode.market.api.ExecType.CANCELLED.wireValue());
        poller.route(other);
        verifyNoInteractions(orders);

        MatchingEvent own = mock(MatchingEvent.class);
        when(own.eventType()).thenReturn(1);
        when(own.orderId()).thenReturn(1L << 48 | 5L);
        when(own.sessionId()).thenReturn(1 << 16 | 3);
        poller.route(own);
        org.mockito.Mockito.verify(orders).get(1L << 48 | 5L);

        poller.route(bestPrices(7, 1L, 2L));
        assertThat(cache.getBestBid(7)).as("an event of no session").isEqualTo(1L);
    }

    @Test
    @DisplayName("without a cache the event is still not an order event")
    void withoutACacheTheEventIsStillNotAnOrderEvent() {
        @SuppressWarnings("unchecked")
        ArtioOutboundEventPoller poller = new ArtioOutboundEventPoller(
                (Transport<MatchingCommand, MatchingEvent>) mock(Transport.class),
                orders, mock(ArtioExecutionReportBuilder.class), new HashMap<>(),
                mock(PendingCancelAllRegistry.class), null, null, null, new SessionTradingStateCache(),
                mock(ArtioMarketAcceptor.class), participant -> null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));

        poller.route(bestPrices(7, 1L, 2L));

        verifyNoInteractions(orders);
    }

    @Test
    @DisplayName("T-0587: a cluster's kill-switch and breach-level acks of no session are not order events")
    void killSwitchAndBreachLevelAcksAreNotOrderEvents() {
        ArtioOutboundEventPoller poller = poller();
        poller.setSessionIds(SessionIds.cluster(1));

        for (final EventType type : new EventType[] {EventType.KILL_SWITCH_ACK, EventType.BREACH_LEVEL_ACK}) {
            MatchingEvent ack = mock(MatchingEvent.class);
            when(ack.eventType()).thenReturn(type.wireValue());
            when(ack.orderId()).thenReturn(1L);
            when(ack.execType()).thenReturn(2);
            poller.route(ack);
        }

        verifyNoInteractions(orders);
    }

    @Test
    @DisplayName("T-0524: a cluster's reference prices (session 0) are not order events: no lookup of their instrument "
            + "id as an order")
    void referencePricesAreNotOrderEvents() {
        ArtioOutboundEventPoller poller = poller();
        poller.setSessionIds(SessionIds.cluster(1));

        MatchingEvent price = mock(MatchingEvent.class);
        when(price.eventType()).thenReturn(EventType.PRICE_REFERENCE.wireValue());
        when(price.orderId()).thenReturn(7L); // the instrument
        when(price.execType()).thenReturn(1); // the source: a phase change
        when(price.fillPrice()).thenReturn(99_500_000_000L);
        poller.route(price);

        verifyNoInteractions(orders);
    }

    private static MatchingEvent bestPrices(final int instrumentId, final long bid, final long ask) {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.eventType()).thenReturn(EventType.BEST_PRICES.wireValue());
        when(event.orderId()).thenReturn((long) instrumentId);
        when(event.fillPrice()).thenReturn(bid);
        when(event.fillQuantity()).thenReturn(ask);
        return event;
    }
}
