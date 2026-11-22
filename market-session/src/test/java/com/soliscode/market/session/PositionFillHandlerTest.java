/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Notional;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PriceScale;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class PositionFillHandlerTest {

    private static final long HUNDRED = 100L * PriceScale.UNIT;
    private static final long TEN = 10L * PriceScale.UNIT;

    private PositionStore positionStore;
    private DailyVolumeStore dailyVolumeStore;
    private OrderContextStore orderContextStore;
    private PositionFillHandler handler;

    @BeforeEach
    void setUp() {
        positionStore = new PositionStore();
        dailyVolumeStore = new DailyVolumeStore();
        orderContextStore = new OrderContextStore();
        handler = new PositionFillHandler(positionStore, dailyVolumeStore, orderContextStore);

        // Seed order context: orderId=1, accountId=10, instrumentId=5, side=0 (Buy)
        OrderContext immutable = new OrderContext(
                1L, "C-001", 5, 1, 0 /*Buy*/, 2, 0, HUNDRED, 100L,
                0L, 0L, 10, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        orderContextStore.put(new MutableOrderContext(immutable, "AAPL", null));
    }

    @Test
    @DisplayName("on event no op when exec type is not fill")
    void onEventNoOpWhenExecTypeIsNotFill() {
        // execType=0 (New) — not a fill
        handler.onEvent(event(1L, 0, TEN, 50L));
        assertThat(positionStore.size()).isEqualTo(0);
    }

    @Test
    @DisplayName("on event no op when exec type is cancelled")
    void onEventNoOpWhenExecTypeIsCancelled() {
        // execType=3 (Cancelled) — not a fill
        handler.onEvent(event(1L, 3, 0L, 0L));
        assertThat(positionStore.size()).isEqualTo(0);
    }

    @Test
    @DisplayName("on event no op when order context not found")
    void onEventNoOpWhenOrderContextNotFound() {
        // orderId=999 not in store
        handler.onEvent(event(999L, 2, TEN, 50L));
        assertThat(positionStore.size()).isEqualTo(0);
    }

    @Test
    @DisplayName("on event updates position store on partial fill")
    void onEventUpdatesPositionStoreOnPartialFill() {
        // execType=1 (PartialFill)
        handler.onEvent(event(1L, 1, HUNDRED, 30L));

        PositionRecord position = positionStore.getOrCreate(10, 5);
        assertThat(position.longQty()).isEqualTo(30L); // Buy side → long qty
    }

    @Test
    @DisplayName("on event updates position store on full fill")
    void onEventUpdatesPositionStoreOnFullFill() {
        // execType=2 (Fill)
        handler.onEvent(event(1L, 2, HUNDRED, 100L));

        PositionRecord position = positionStore.getOrCreate(10, 5);
        assertThat(position.longQty()).isEqualTo(100L);
    }

    @Test
    @DisplayName("on event updates daily volume store on fill")
    void onEventUpdatesDailyVolumeStoreOnFill() {
        // execType=2, fillQty=50, fillPrice=100_0000 → notional=5_000_000_0000L
        handler.onEvent(event(1L, 2, HUNDRED, 50L));

        DailyVolumeRecord rec = dailyVolumeStore.getOrCreate(10, 5);
        assertThat(rec.dailyCumQty()).isEqualTo(50L);
        assertThat(rec.dailyCumNotional()).isEqualTo(50L * 100L * Notional.CURRENCY_SCALE);
    }

    @Test
    @DisplayName("on event accumulates fills across multiple partial fills")
    void onEventAccumulatesFillsAcrossMultiplePartialFills() {
        handler.onEvent(event(1L, 1, HUNDRED, 30L));
        handler.onEvent(event(1L, 1, HUNDRED, 20L));
        handler.onEvent(event(1L, 2, HUNDRED, 50L));

        PositionRecord position = positionStore.getOrCreate(10, 5);
        assertThat(position.longQty()).isEqualTo(100L);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static MatchingEvent event(final long orderId, final int execType, final long fillPrice,
                                       final long fillQty) {
        return new MatchingEvent() {
            @Override public int eventType()            { return 1; }
            @Override public long orderId()             { return orderId; }
            @Override public int execType()             { return execType; }
            @Override public long fillPrice()           { return fillPrice; }
            @Override public long fillQuantity()        { return fillQty; }
            @Override public long leavesQuantity()      { return 0L; }
            @Override public long cumulativeQuantity()  { return 0L; }
            @Override public long eventSeqNo()          { return 0L; }
            @Override public long receiptTimestampNs()  { return 0L; }
            @Override public long executionTimestampNs(){ return 0L; }
            @Override public String clOrdId()           { return ""; }
        };
    }
}
