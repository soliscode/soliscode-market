/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.fixmd.MarketDataArtioAcceptor;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

/// Non-primary-process handler for the `RESET_VENUE_STATE` admin broadcast
/// command (T-0161, Feature 039).
///
/// `TestResetService.resetAll()` runs in-process on the primary, but in a
/// multi-process topology (B/C) the relay / standby processes hold their own
/// state (market-data depth cache, pending MD events) that the in-process
/// bean cannot reach. The primary publishes `RESET_VENUE_STATE` on the
/// `AdminBroadcastChannel` after its local reset; this consumer — registered
/// as an extra handler on the `ConfigBroadcastTailer` of each tailing
/// process — applies the process-local reset on receipt.
///
/// Registered only when `market.testing.reset-enabled=true`, so it is inert
/// in production. The handler runs on the broadcast tailer daemon thread.
///
/// The relay reset mirrors the MD-side steps of `TestResetService.resetAll()`
/// (drain pending MD events + reset the depth cache); both dependencies are
/// optional so the consumer degrades to a no-op on a process that lacks an
/// MD surface.
public final class VenueResetBroadcastConsumer implements Consumer<AdminBroadcastFrame.Decoded> {

    private static final Logger LOG = LoggerFactory.getLogger(VenueResetBroadcastConsumer.class);

    private final @Nullable DepthCacheStore depthCacheStore;
    private final @Nullable MarketDataArtioAcceptor marketDataAcceptor;

    /// Creates a consumer that resets the local MD surface on
    /// `RESET_VENUE_STATE`.
    ///
    /// @param depthCacheStoreArg the local depth cache, or null if absent
    /// @param marketDataAcceptorArg the local MD acceptor, or null if absent
    public VenueResetBroadcastConsumer(final @Nullable DepthCacheStore depthCacheStoreArg,
                                       final @Nullable MarketDataArtioAcceptor marketDataAcceptorArg) {
        this.depthCacheStore = depthCacheStoreArg;
        this.marketDataAcceptor = marketDataAcceptorArg;
    }

    @Override
    public void accept(final AdminBroadcastFrame.Decoded record) {
        if (record.commandType() != (byte) AdminCommandType.RESET_VENUE_STATE.wireValue()) {
            return;
        }
        if (marketDataAcceptor != null) {
            marketDataAcceptor.drainPendingEvents();
        }
        if (depthCacheStore != null) {
            depthCacheStore.reset();
        }
        LOG.info("Applied RESET_VENUE_STATE (correlationId={}, principal={}, reason='{}')",
                record.correlationId(), record.principalName(), record.reason());
    }
}
