/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.function.Consumer;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.fixmd.MarketDataArtioAcceptor;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

/// Wires the Feature 031 Phase 2 admin-broadcast plumbing — the
/// cross-process `SystemConfigService` propagation path for Topology
/// B/C. Guarded by `market.admin.broadcast.mode` so Topology A (in-process,
/// no broadcast) and processes that do not need the broadcast are
/// unaffected.
///
/// Modes:
/// - `PRIMARY` — opens the broadcast channel as a writer. The
///   `RiskBeansConfiguration.systemConfigService(...)` factory detects
///   the channel bean and wraps its `InMemorySystemConfigService` with
///   `CommandLogSystemConfigService`.
/// - `TAILER` — opens the broadcast channel as a reader and starts a
///   daemon `ConfigBroadcastTailer` that applies inbound records to the
///   process's local `InMemorySystemConfigService` overlay.
/// - Absent — no beans created; the in-memory service is used as-is.
///
/// Configuration (read via `@Value` to side-step nested-record binding
/// quirks):
/// - `market.admin.broadcast.mode` — required (`PRIMARY` or `TAILER`)
/// - `market.admin.broadcast.log-path` — required (Chronicle Queue dir)
/// - `market.admin.broadcast.park-nanos-on-idle` — optional (default 100000)
@Configuration
@ConditionalOnProperty(name = "market.admin.broadcast.mode")
public class ConfigBroadcastConfiguration {

    /// Creates the admin broadcast configuration.
    public ConfigBroadcastConfiguration() {}

    // ------------------------------------------------------------------
    // PRIMARY mode — writer channel
    // ------------------------------------------------------------------

    /// Opens the broadcast channel in writer mode (primary process).
    /// `tailFromStart = false` — the primary only ever appends.
    ///
    /// @param logPath the Chronicle Queue directory path
    /// @return the broadcast channel
    @Bean(destroyMethod = "close")
    @ConditionalOnExpression(
            "'${market.admin.broadcast.mode}'.equals('PRIMARY')")
    public AdminBroadcastChannel adminBroadcastChannelPrimary(
            final @Value("${market.admin.broadcast.log-path}") String logPath) {
        requireNonBlank(logPath);
        return new AdminBroadcastChannel(logPath, /*tailFromStart=*/false);
    }

    // ------------------------------------------------------------------
    // TAILER mode — reader channel + daemon tailer
    // ------------------------------------------------------------------

    /// Opens the broadcast channel in reader mode (relay/standby) with
    /// `tailFromStart = true` so cold start replays every prior mutation.
    ///
    /// @param logPath the Chronicle Queue directory path
    /// @return the reader channel
    @Bean(destroyMethod = "close")
    @ConditionalOnExpression(
            "'${market.admin.broadcast.mode}'.equals('TAILER')")
    public AdminBroadcastChannel adminBroadcastChannelTailer(
            final @Value("${market.admin.broadcast.log-path}") String logPath) {
        requireNonBlank(logPath);
        return new AdminBroadcastChannel(logPath, /*tailFromStart=*/true);
    }

    /// Starts the daemon tailer that applies inbound records to the
    /// local overlay.
    ///
    /// @param channel         the reader channel
    /// @param overlay         the local overlay to apply to
    /// @param catalog         the typed-key catalog for resolving records
    /// @param parkNanosOnIdle tailer park-between-polls duration
    /// @param extraHandlers   additional decoded-frame handlers contributed by other beans
    /// @return the running tailer (stopped on context close)
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnExpression(
            "'${market.admin.broadcast.mode}'.equals('TAILER')")
    public ConfigBroadcastTailer configBroadcastTailer(
            final AdminBroadcastChannel channel,
            final InMemorySystemConfigService overlay,
            final ConfigKeyCatalog catalog,
            final @Value("${market.admin.broadcast.park-nanos-on-idle:100000}")
                    long parkNanosOnIdle,
            final ObjectProvider<Consumer<AdminBroadcastFrame.Decoded>> extraHandlers) {
        List<Consumer<AdminBroadcastFrame.Decoded>> handlers = extraHandlers
                .orderedStream()
                .toList();
        return new ConfigBroadcastTailer(
                channel, overlay, catalog,
                "admin-broadcast-tailer",
                Math.max(parkNanosOnIdle, 1_000L),
                handlers);
    }

    /// T-0161: registers a `RESET_VENUE_STATE` handler as an extra handler on
    /// the tailer (relay / standby), so the primary's `TestResetService`
    /// reset fans out to this process's local MD state. Gated on
    /// `market.testing.reset-enabled` — absent in production.
    ///
    /// @param depthCacheStore the local depth cache (null if no MD surface)
    /// @param marketDataAcceptor the local MD acceptor (null if absent)
    /// @return the reset broadcast consumer
    @Bean
    @ConditionalOnExpression(
            "'${market.admin.broadcast.mode}'.equals('TAILER')")
    @ConditionalOnProperty(name = "market.testing.reset-enabled", havingValue = "true")
    public Consumer<AdminBroadcastFrame.Decoded> venueResetBroadcastConsumer(
            final ObjectProvider<DepthCacheStore> depthCacheStore,
            final ObjectProvider<MarketDataArtioAcceptor> marketDataAcceptor) {
        return new VenueResetBroadcastConsumer(
                depthCacheStore.getIfAvailable(), marketDataAcceptor.getIfAvailable());
    }

    private static void requireNonBlank(final String logPath) {
        if (logPath == null || logPath.isBlank()) {
            throw new IllegalStateException(
                    "market.admin.broadcast.log-path must be set when "
                            + "market.admin.broadcast.mode is PRIMARY or TAILER");
        }
    }
}
