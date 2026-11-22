/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigKeyRegistrar;
import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.refdata.InMemoryConfigProvider;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.FirmOpenOrderTracker;
import com.soliscode.market.session.LimitResolver;
import com.soliscode.market.session.LimitType;
import com.soliscode.market.session.OpenOrderTrackers;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.RestingOrderCounts;
import com.soliscode.market.session.RiskConfig;
import com.soliscode.market.session.RiskConfigReloader;
import com.soliscode.market.session.RiskKeysRegistrar;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;

/// Wires the pre-trade risk limit beans that `PreTradeConfiguration`
/// injects into [com.soliscode.market.session.PreTradeValidator].
///
/// Phase B.1 of `docs/implementation-gap-plan.md` — these beans were
/// previously absent from `market-app`, so every risk check in
/// `PreTradeValidator` steps 23–24a was a no-op (all fields were null).
///
/// Feature 031 Phase 2 additions: `ConfigKeyCatalog` (aggregates all
/// `ConfigKeyRegistrar` beans in the context) and a default in-memory
/// `SystemConfigService` wired with the catalog + legacy `ConfigProvider`
/// bridge. Topology B/C primary processes replace this default with a
/// `CommandLogSystemConfigService` in `ConfigBroadcastConfiguration`.
///
/// Scope decisions (Phase B design review):
///
///   - `OpenOrderTracker` and `FirmOpenOrderTracker` are
///       per-process singletons. They track running notional sums keyed by
///       orderId / firmId and are accessed from the session thread
///       (`PreTradeValidator`) and the response-poller thread
///       (`ExposureReleaseHandler`). Both classes are internally
///       thread-safe for the access patterns used here.
///   - `PositionStore` and `DailyVolumeStore` are per-process
///       singletons. Updated on every fill by `PositionFillHandler`
///       running on the `SessionResponsePoller` thread.
///       `DailyVolumeStore.resetAll()` is called at start-of-day by
///       `EodResetScheduler` (not yet implemented — accumulates until
///       process restart for now).
@Configuration
@Profile("session-active")
public class RiskBeansConfiguration {

    /// The per-session resting-order limit where `market.pre-trade.max-resting-orders` sets none.
    static final int DEFAULT_MAX_RESTING_ORDERS = 1000;

    /// Creates risk beans configuration.
    public RiskBeansConfiguration() {}

    /// Creates the shared `ConfigProvider` singleton and seeds it with the
    /// initial risk limit values from `RiskProperties`.
    ///
    /// This bean is injected into both `LimitResolver` (session layer) and
    /// `AdminCommandProcessor` (matching layer) so that config updates
    /// written by the matching thread are visible to the session thread.
    ///
    /// @param risk risk properties
    /// @return the seeded config provider
    @Bean
    public ConfigProvider configProvider(final RiskProperties risk) {
        InMemoryConfigProvider provider = new InMemoryConfigProvider();
        RiskConfig initial = riskConfig(risk);
        for (final LimitType type : LimitType.values()) {
            long limit = initial.limitFor(type);
            // T-0280: a limit that is off is not seeded, so it reads as the key's default, 0 (no
            // limit), as in every other process.
            if (limit > 0) {
                provider.set(type.configKey(), limit);
            }
        }
        return provider;
    }

    /// Feature 031 Phase 2: registers `RiskKeys` with the typed-key catalog.
    /// Declared as a `@Bean` (not `@Component`) because `market-session`
    /// stays annotation-free per the constitution.
    ///
    /// @return the risk-keys registrar
    @Bean
    public ConfigKeyRegistrar riskKeysRegistrar() {
        return new RiskKeysRegistrar();
    }

    /// Feature 031 Phase 2: aggregates every `ConfigKeyRegistrar` bean
    /// into a single immutable `ConfigKeyCatalog` used by
    /// `SystemConfigService`, the admin REST controller, and startup
    /// validation.
    ///
    /// @param registrars all registrars discovered in the Spring context
    /// @return the aggregated catalog
    @Bean
    public ConfigKeyCatalog configKeyCatalog(final List<ConfigKeyRegistrar> registrars) {
        return new ConfigKeyCatalogImpl(registrars);
    }

    /// Feature 031 Phase 2: in-process `SystemConfigService` used in
    /// Topology A and Topology B/C relay processes. Topology B/C primary
    /// processes replace this bean with `CommandLogSystemConfigService`
    /// via `@Primary` override in `ConfigBroadcastConfiguration` — the
    /// `@Autowired(required = false)` on the override constructor in
    /// `ConfigBroadcastConfiguration` honours the preferred
    /// `@Primary` selection.
    ///
    /// @param configProvider the legacy long-keyed provider to bridge to
    /// @param catalog        the typed-key catalog
    /// @return the typed-key system configuration service
    @Bean
    public InMemorySystemConfigService inMemorySystemConfigService(
            final ConfigProvider configProvider, final ConfigKeyCatalog catalog) {
        return new InMemorySystemConfigService(configProvider, catalog);
    }

    /// Default `SystemConfigService` binding.
    ///
    /// Topology A (no `AdminBroadcastChannel` bean): returns the plain
    /// `InMemorySystemConfigService` for in-process mutation.
    ///
    /// Topology B/C primary (`AdminBroadcastChannel` bean is present):
    /// wraps the overlay with `CommandLogSystemConfigService` so every
    /// mutation publishes to the broadcast channel.
    ///
    /// Topology B/C relay does NOT activate this configuration (it's on
    /// the primary profile path); the relay's `SystemConfigService` is
    /// supplied by `RelayConfigServiceSupport` with `InMemorySystemConfigService`
    /// directly.
    ///
    /// @param in      the in-memory overlay (always present)
    /// @param channel the primary-side broadcast channel (only present
    ///                when `market.admin.broadcast.mode=PRIMARY`)
    /// @return the bound `SystemConfigService`
    @Bean
    @Primary
    public SystemConfigService systemConfigService(
            final InMemorySystemConfigService in,
            final @Autowired(required = false) AdminBroadcastChannel channel) {
        if (channel != null) {
            return new CommandLogSystemConfigService(in, channel);
        }
        return in;
    }

    /// Creates the risk config from market properties.
    ///
    /// @param r risk properties
    /// @return risk config
    @Bean
    public RiskConfig riskConfig(final RiskProperties r) {
        if (!anyLimitSet(r)) {
            // Absent (or empty) market.risk block — all limits disabled,
            // matching the pre-split null-block semantics (T-0145).
            return RiskConfig.NONE;
        }
        return new RiskConfig(
                r.maxNetLongPosition(),
                r.maxNetShortPosition(),
                r.maxGrossPosition(),
                r.maxDailyQty(),
                r.maxDailyNotional(),
                r.maxOpenExposure(),
                r.maxFirmOpenExposure(),
                r.maxOrderNotional());
    }

    /// Whether the `market.risk` block sets any limit (a limit of 0 is unset).
    ///
    /// @param r risk properties
    /// @return `true` if any limit is non-zero
    static boolean anyLimitSet(final RiskProperties r) {
        return LongStream.of(r.maxNetLongPosition(), r.maxNetShortPosition(), r.maxGrossPosition(),
                r.maxDailyQty(), r.maxDailyNotional(), r.maxOpenExposure(), r.maxFirmOpenExposure(),
                r.maxOrderNotional()).anyMatch(limit -> limit != 0);
    }

    /// Creates the limit resolver backed by the typed `SystemConfigService`
    /// (Feature 031 Phase 3 migration). Production reads fall through the
    /// overlay → legacy-`ConfigProvider` bridge → `ConfigKey.defaultValue()`
    /// chain, so YAML-seeded values bound via `configProvider(RiskProperties)`
    /// remain visible to `LimitResolver.resolve(...)`.
    ///
    /// @param systemConfigService the typed-key service
    /// @param membershipService   firm/account entity service; supplies per-account
    ///                            risk overrides (Phase 3b-deferred threading)
    /// @return limit resolver
    @Bean
    public LimitResolver limitResolver(final SystemConfigService systemConfigService,
                                       final MembershipService membershipService) {
        return new LimitResolver(systemConfigService, membershipService);
    }

    /// Creates the risk config reloader backed by `SystemConfigService`
    /// (Feature 031 Phase 2 migration).
    ///
    /// @param systemConfigService the typed-key service
    /// @return risk config reloader
    @Bean
    public RiskConfigReloader riskConfigReloader(final SystemConfigService systemConfigService) {
        return new RiskConfigReloader(systemConfigService);
    }

    /// Creates each session's open-exposure tracker (Rule N-2; T-0260: one per session, where
    /// there used to be one for the venue).
    ///
    /// @param risk risk properties
    /// @return the per-session trackers
    @Bean
    public OpenOrderTrackers openOrderTrackers(final RiskProperties risk) {
        return new OpenOrderTrackers(risk.maxOpenExposure() > 0 ? risk.maxOpenExposure() : -1L);
    }

    /// Creates the resting-order counts (Rule R-2, T-0260): per session
    /// (`market.pre-trade.max-resting-orders`, default 1,000), per firm
    /// (`max-firm-resting-orders`, default none) and for the venue (`max-venue-resting-orders`,
    /// default the matching layer's `order-state-pool-size`).
    ///
    /// @param preTrade pre-trade properties
    /// @param matching matching properties: the order-state pool
    /// @return the counts
    @Bean
    public RestingOrderCounts restingOrderCounts(final PreTradeProperties preTrade,
            final MatchingProperties matching) {
        int perSession = preTrade.maxRestingOrders() > 0 ? preTrade.maxRestingOrders() : DEFAULT_MAX_RESTING_ORDERS;
        int perFirm = preTrade.maxFirmRestingOrders() != null ? preTrade.maxFirmRestingOrders() : 0;
        int venue = preTrade.maxVenueRestingOrders() != null ? preTrade.maxVenueRestingOrders()
                : matching.orderStatePoolSize();
        return new RestingOrderCounts(perSession, perFirm, venue);
    }

    /// Creates the firm open order tracker for per-firm exposure.
    ///
    /// @param risk risk properties
    /// @param sessionRegistry participant registry
    /// @return firm open order tracker
    @Bean
    public FirmOpenOrderTracker firmOpenOrderTracker(
            final RiskProperties risk, final SessionRegistry sessionRegistry) {
        long globalFirmLimit = risk.maxFirmOpenExposure() > 0
                ? risk.maxFirmOpenExposure()
                : -1L;
        // Build a firmId -> limit map. In YAML mode every session gets a
        // monotonically-assigned firmId in SessionRegistryConfiguration; the
        // global limit applies to all firms uniformly. Per-firm overrides are
        // deferred to a future phase.
        Map<Integer, Long> firmLimits = new HashMap<>();
        if (globalFirmLimit > 0) {
            // Iterate all registered participants to discover the firm id set.
            // SessionRegistry does not expose a values() iterator, so we
            // scan firmIds 1..size() (they are assigned sequentially by
            // SessionRegistryConfiguration).
            for (int firmId = 1; firmId <= sessionRegistry.size(); firmId++) {
                firmLimits.put(firmId, globalFirmLimit);
            }
        }
        return new FirmOpenOrderTracker(firmLimits);
    }

    /// Creates the position store for fill-based position tracking.
    ///
    /// @return position store
    @Bean
    public PositionStore positionStore() {
        return new PositionStore();
    }

    /// Creates the daily volume store for daily quantity/notional tracking.
    ///
    /// @return daily volume store
    @Bean
    public DailyVolumeStore dailyVolumeStore() {
        return new DailyVolumeStore();
    }
}
