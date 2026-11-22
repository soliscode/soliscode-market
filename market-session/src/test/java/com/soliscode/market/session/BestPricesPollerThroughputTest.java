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
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// T-0346 — the outbound event poller keeps up with matching's `BEST_PRICES` events on a busy
/// venue.
///
/// Release 0.1.25 (T-0323) sent an event per best-price change, and the CINB monitor answered
/// each by scanning every order context in the store, open or closed and retained, on the
/// poller's thread. With a store of the size here, that took about 5 ms an event (about 200
/// events a second, where matching sends several hundred), and the poller fell ever further
/// behind matching. This test routes best-price changes through the real poller, cache and
/// monitor with a store of that size, some instruments with CINB orders that stay at the best,
/// and requires a rate well above what matching produces (the fix runs some 200,000 a second).
@Tag("unit")
class BestPricesPollerThroughputTest {

    private static final int INSTRUMENTS = 346;
    private static final int OPEN_ORDERS = 20_000;
    private static final int CLOSED_ORDERS = 100_000;
    /// Open CINB buys, at a price no best bid in the test passes, so none is cancelled.
    private static final int CINB_ORDERS = 1_000;
    private static final int EVENTS = 20_000;
    /// Matching sent several hundred events a second in the simulator's runs; the 0.1.25 poller
    /// handled about 200 a second at this store size. The bound leaves wide room for a loaded
    /// host and still fails the old scan by some 25 times.
    private static final double REQUIRED_EVENTS_PER_SECOND = 5_000.0;

    @Test
    @DisplayName("best price changes on a busy store are routed far faster than matching sends them")
    void bestPriceChangesOnABusyStoreAreRoutedFarFasterThanMatchingSendsThem() {
        OrderContextStore store = new OrderContextStore();
        long orderId = 1L;
        for (int i = 0; i < OPEN_ORDERS; i++, orderId++) {
            store.put(context(orderId, i % INSTRUMENTS, 100L, ExecInstFlags.NONE));
        }
        for (int i = 0; i < CINB_ORDERS; i++, orderId++) {
            store.put(context(orderId, i % INSTRUMENTS, 100L, ExecInstFlags.CINB));
        }
        for (int i = 0; i < CLOSED_ORDERS; i++, orderId++) {
            store.put(context(orderId, i % INSTRUMENTS, 0L, ExecInstFlags.NONE));
        }
        int[] cancels = new int[1];
        BestPriceCache cache = new BestPriceCache(INSTRUMENTS);
        cache.setListener(new CinbBestPriceMonitor(store, (s, inst, o) -> {
            cancels[0]++;
            return true;
        }));
        ArtioOutboundEventPoller poller = poller(store, cache);

        route(poller, 2_000); // warm up
        long start = System.nanoTime();
        route(poller, EVENTS);
        double seconds = (System.nanoTime() - start) / 1e9;

        double rate = EVENTS / seconds;
        assertThat(rate)
                .as("best-price events routed a second, with %d contexts in the store",
                        OPEN_ORDERS + CINB_ORDERS + CLOSED_ORDERS)
                .isGreaterThan(REQUIRED_EVENTS_PER_SECOND);
        assertThat(cancels[0]).as("every CINB order stays at the best").isZero();
    }

    private static void route(final ArtioOutboundEventPoller poller, final int events) {
        for (int i = 0; i < events; i++) {
            // Each event moves the instrument's bid, so each is a change the monitor is told of; no
            // bid reaches the CINB buys' price.
            poller.route(new BestPrices(i % INSTRUMENTS, 1_000L + (i % 5_000), 20_000_000L + i));
        }
    }

    private static MutableOrderContext context(final long orderId, final int instrumentId,
            final long leaves, final int execInst) {
        OrderContext immutable = new OrderContext(
                orderId, "C-" + orderId, instrumentId, 7, 0,
                0, 0, 10_000L, 100L, 0, 0, 1, 1, 0, 0, null, 0, (byte) 0, 0, 0,
                execInst);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "S" + instrumentId, null);
        if (leaves == 0L) {
            ctx.replaced(0L); // closed, and kept for the retention
        }
        return ctx;
    }

    @SuppressWarnings("unchecked")
    private static ArtioOutboundEventPoller poller(final OrderContextStore store,
            final BestPriceCache cache) {
        ArtioOutboundEventPoller poller = new ArtioOutboundEventPoller(
                (Transport<MatchingCommand, MatchingEvent>) mock(Transport.class),
                store, mock(ArtioExecutionReportBuilder.class), new HashMap<>(),
                mock(PendingCancelAllRegistry.class), null, null, null, new SessionTradingStateCache(),
                mock(ArtioMarketAcceptor.class), participant -> null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setBestPriceCache(cache);
        return poller;
    }

    private record BestPrices(long orderId, long fillPrice, long fillQuantity) implements MatchingEvent {
        @Override public int eventType()             { return EventType.BEST_PRICES.wireValue(); }
        @Override public int execType()              { return 0; }
        @Override public long leavesQuantity()       { return 0L; }
        @Override public long cumulativeQuantity()   { return 0L; }
        @Override public long eventSeqNo()           { return 0L; }
        @Override public long receiptTimestampNs()   { return 0L; }
        @Override public long executionTimestampNs() { return 0L; }
        @Override public String clOrdId()            { return ""; }
    }
}
