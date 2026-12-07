/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.MatchingEventCodec;
import com.soliscode.market.api.MatchingEventListener;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0307 (ADR 049 §5): the primary's relay publisher sends an RFQ trade print in a frame of its
/// own sub-type, lease-gated as a trade, with the trade id as the frame's `seq`.
@Tag("unit")
final class RelayMatchingEventPublisherTest {

    @Test
    @DisplayName("rfq trade is published as an rfq trade frame while the lease is held")
    void rfqTradeIsPublishedAsAnRfqTradeFrameWhileTheLeaseIsHeld() {
        RelayPublisher relay = mock(RelayPublisher.class);
        MarketDataLeaseHolder lease = mock(MarketDataLeaseHolder.class);
        when(lease.isHeld()).thenReturn(true);
        RelayMatchingEventPublisher publisher = new RelayMatchingEventPublisher(relay, lease, 0, 0);

        publisher.onRfqTrade(7, 900L, 100_5000L, 25L, true, 123L);

        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<Integer> length = ArgumentCaptor.forClass(Integer.class);
        verify(relay).publishMatchingEvent(eq(7), eq(900L), body.capture(), eq(0), length.capture());
        assertEquals(MatchingEventCodec.TRADE_BODY_BYTES, length.getValue());
        assertEquals(MatchingEventCodec.SUBTYPE_RFQ_TRADE, body.getValue()[0]);

        long[] got = new long[3];
        new MatchingEventCodec().decode(body.getValue(), 0, length.getValue(), new MatchingEventListener() {
            @Override
            public void onRfqTrade(final int instrumentId, final long tradeId, final long price,
                                   final long quantity, final boolean aggressorIsBuy,
                                   final long executionTimeNanos) {
                got[0] = tradeId;
                got[1] = quantity;
                got[2] = executionTimeNanos;
            }
        });
        assertEquals(900L, got[0]);
        assertEquals(25L, got[1]);
        assertEquals(123L, got[2]);
    }

    @Test
    @DisplayName("rfq trade is not published without the lease")
    void rfqTradeIsNotPublishedWithoutTheLease() {
        RelayPublisher relay = mock(RelayPublisher.class);
        MarketDataLeaseHolder lease = mock(MarketDataLeaseHolder.class);
        when(lease.isHeld()).thenReturn(false);
        RelayMatchingEventPublisher publisher = new RelayMatchingEventPublisher(relay, lease, 0, 0);

        publisher.onRfqTrade(7, 900L, 100_5000L, 25L, true, 123L);

        verify(relay, never()).publishMatchingEvent(anyInt(), anyLong(), any(), anyInt(), anyInt());
    }
}
