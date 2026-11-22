/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// Unit coverage for `VenueResetBroadcastConsumer` (T-0161) — the relay-side
/// `RESET_VENUE_STATE` handler.
@Tag("unit")
class VenueResetBroadcastConsumerTest {

    private static AdminBroadcastFrame.Decoded record(final AdminCommandType type) {
        return new AdminBroadcastFrame.Decoded(
                (byte) type.wireValue(), 1L, 1L, "test-reset",
                List.of(), "venue reset",
                List.of(new AdminBroadcastFrame.Entry(
                        "venue", AdminBroadcastFrame.TypeTag.ABSENT, new byte[0])));
    }

    @Test
    @DisplayName("resets depth cache on reset venue state")
    void resetsDepthCacheOnResetVenueState() {
        DepthCacheStore depthCache = mock(DepthCacheStore.class);
        VenueResetBroadcastConsumer consumer =
                new VenueResetBroadcastConsumer(depthCache, null);

        consumer.accept(record(AdminCommandType.RESET_VENUE_STATE));

        verify(depthCache).reset();
    }

    @Test
    void ignoresOtherCommandTypes() {
        DepthCacheStore depthCache = mock(DepthCacheStore.class);
        VenueResetBroadcastConsumer consumer =
                new VenueResetBroadcastConsumer(depthCache, null);

        consumer.accept(record(AdminCommandType.UPDATE_CONFIG_TYPED));
        consumer.accept(record(AdminCommandType.MARKET_STATE_OPEN));

        verify(depthCache, never()).reset();
    }

    @Test
    @DisplayName("no op when no md surface")
    void noOpWhenNoMdSurface() {
        VenueResetBroadcastConsumer consumer =
                new VenueResetBroadcastConsumer(null, null);
        // Must not throw when neither dependency is present.
        consumer.accept(record(AdminCommandType.RESET_VENUE_STATE));
    }
}
