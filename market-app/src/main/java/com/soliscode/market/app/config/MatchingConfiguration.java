/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import com.soliscode.market.api.ConfigKeyRegistrar;
import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingCommandLogger;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.Transport;
import com.soliscode.market.marketdata.MdEventChannel;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.BookChangedBufferPool;
import com.soliscode.market.matching.BookChangedLogWriter;
import com.soliscode.market.matching.BookDeltaBufferPool;
import com.soliscode.market.matching.CollarKeys;
import com.soliscode.market.matching.CollarKeysRegistrar;
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.EventLogWriter;
import com.soliscode.market.matching.FillEntryPool;
import com.soliscode.market.matching.InstrumentRouter;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.matching.MatchingRecoveryCoordinator;
import com.soliscode.market.matching.MatchingShard;
import com.soliscode.market.matching.MatchingThreadPool;
import com.soliscode.market.matching.VenueSnapshotter;
import com.soliscode.market.transport.inprocess.InMemoryEventJournal;

import io.micrometer.core.instrument.MeterRegistry;

/// Wires the matching layer beans.
///
/// Creates one `InstrumentProcessor` per instrument (T-0202), each owning its
/// [com.soliscode.market.matching.OrderBook], `StopList`, `InstrumentStateStore`,
/// `AuctionManager` and peg state, and one `MatchingShard` loop that dispatches
/// sequenced commands to them.
///
/// T-0145: subsystem defaults live in [MatchingProperties]'s canonical
/// constructor and config-enum → engine-enum translation lives in
/// [MatchingPolicyResolver]; this class only constructs the bean graph.
@Configuration
@Profile({"matching-primary", "matching-standby", "matching-member"})
public class MatchingConfiguration {

    /// Creates matching configuration.
    public MatchingConfiguration() {}

    /// Creates the BookChanged buffer pool.
    ///
    /// @param matching matching properties
    /// @return buffer pool
    @Bean
    public BookChangedBufferPool bookChangedBufferPool(final MatchingProperties matching) {
        return new BookChangedBufferPool(
                matching.bookChangedPoolSize(), matching.bookChangedMaxDepth());
    }

    /// The recipe of the matching layer's per-instrument processors (T-0202): see
    /// [MatchingInstrumentsRecipe].
    ///
    /// @param matching matching properties
    /// @param marketData market data properties
    /// @param instrumentsProps instrument catalog properties
    /// @param mdEventChannel MD event channel (T-0143 / ADR-033); null in
    ///     contexts without a market-data pipeline
    /// @param leaseManager matching lease manager
    /// @param eventLogWriter event log writer (null in Topology A)
    /// @param bookChangedLogWriter book-changed log writer
    ///     (null in Topology A)
    /// @param bookDeltaPool BookDelta buffer pool (Feature 026)
    /// @param meterRegistry metrics registry (null when metrics disabled)
    /// @param systemConfigService runtime system-config service
    /// @param collarKeys typed config keys for price-collar settings
    /// @param cancelReplaceStateGating T-0219: whether a cancel/replace is refused in the
    ///     states that gate a new order (halted, suspended, uncrossing, the auction freeze
    ///     windows); `market.matching.cancel-replace-state-gating`, one setting for every
    ///     instrument, default `true`
    /// @param inMemoryEventJournal ADR 045: the in-memory event journal, where there is no event log
    /// @param environment the venue's configuration; ADR 041: in a matching cluster member
    ///     (profile `matching-member`), configuration changes come through the cluster log, not
    ///     the config thread
    /// @return the recipe
    @Bean
    public MatchingInstrumentsRecipe matchingInstrumentsRecipe(
            final MatchingProperties matching,
            final MarketDataProperties marketData,
            final InstrumentsProperties instrumentsProps,
            final @Autowired(required = false)
            MdEventChannel mdEventChannel,
            final @Qualifier("matchingLeaseManager") LeaseManager leaseManager,
            final @Autowired(required = false)
            EventLogWriter eventLogWriter,
            final @Autowired(required = false)
            BookChangedLogWriter bookChangedLogWriter,
            final @Autowired(required = false)
            BookDeltaBufferPool bookDeltaPool,
            final @Autowired(required = false)
            MeterRegistry meterRegistry,
            final SystemConfigService systemConfigService,
            final CollarKeys collarKeys,
            final @Value("${market.matching.cancel-replace-state-gating:true}")
            boolean cancelReplaceStateGating,
            final ObjectProvider<InMemoryEventJournal> inMemoryEventJournal,
            final Environment environment) {
        MatchingInstrumentsRecipe recipe = new MatchingInstrumentsRecipe(matching, marketData, instrumentsProps,
                mdEventChannel, leaseManager, eventLogWriter, bookChangedLogWriter, bookDeltaPool, meterRegistry,
                systemConfigService, collarKeys, cancelReplaceStateGating,
                environment.acceptsProfiles(Profiles.of("matching-member")));
        // ADR 045: matching writes its events to the journal the session layer reads (the event log,
        // or the in-memory journal where there is none). ROLE_DRIVEN processes keep pushing them to
        // their matching channel for now: their session process reads no journal of this process.
        if (!"ROLE_DRIVEN".equalsIgnoreCase(environment.getProperty("market.topology", ""))) {
            recipe.eventJournal(eventLogWriter != null ? eventLogWriter : inMemoryEventJournal.getIfAvailable());
        }
        return recipe;
    }

    /// Creates the matching layer's per-instrument processors (T-0202).
    ///
    /// Every instrument gets its own `InstrumentProcessor`, and so its own order book, trading
    /// state, stop list, auctions and pegs. Processors for the configured instruments are built
    /// here; an instrument first seen at runtime (e.g. created through the admin API) gets one on
    /// first sight, from the same factory. Order-state, order-entry and stop-entry pools are
    /// shared by the shard's instruments (one matching thread), so the configured pool sizes stay
    /// venue-wide totals as before.
    ///
    /// ADR 041 (T-0092): in a matching cluster member of a venue with more than one shard
    /// (`market.cluster.shards`), these are shard 0's, and only its configured instruments are
    /// created at start; [ClusterMemberConfiguration] builds the other shards' from the recipe.
    ///
    /// T-0266: in a matching cluster member, the instruments' market data goes to shard 0's output
    /// stream ([ClusterMarketData]).
    ///
    /// @param recipe the recipe
    /// @param matchingSideTransport matching-side transport
    /// @param bookChangedPool buffer pool
    /// @param clusterMarketData shard 0's market data in a matching cluster member, else absent
    /// @param environment the venue's configuration
    /// @return the per-instrument processors
    @Bean
    public MatchingInstruments matchingInstruments(final MatchingInstrumentsRecipe recipe,
            final @Qualifier("matchingSideTransport")
            Transport<MatchingCommand, MatchingEvent> matchingSideTransport,
            final BookChangedBufferPool bookChangedPool,
            final @Autowired(required = false) @Nullable ClusterMarketData clusterMarketData,
            final Environment environment) {
        boolean sharded = environment.acceptsProfiles(Profiles.of("matching-member"))
                && environment.getProperty("market.cluster.shards", Integer.class, 1) > 1;
        return recipe.build(matchingSideTransport, shard -> !sharded || shard == 0, bookChangedPool,
                clusterMarketData);
    }

    /// Boot-seeded typed keys for the runtime-adjustable market-order collar
    /// (T-0161). `defaultValue` = the booted matching config so a RESET
    /// restores it.
    ///
    /// @param matching matching properties
    /// @return the collar keys
    @Bean
    public CollarKeys collarKeys(final MatchingProperties matching) {
        MarketOrderPriceProtection priceProtection =
                MatchingPolicyResolver.resolveMarketOrderPriceProtection(matching);
        int widthBps = (matching.marketOrderCollar() != null)
                ? matching.marketOrderCollar().widthBps()
                : 0;
        CollarReference collarRef = MatchingPolicyResolver.resolveCollarReference(matching);
        return new CollarKeys(priceProtection, widthBps, collarRef);
    }

    /// Registers the collar keys with the typed-key catalog. Declared as a
    /// `@Bean` (not `@Component`) because `market-matching` stays
    /// annotation-free per the constitution.
    ///
    /// @param collarKeys the boot-seeded collar keys
    /// @return the collar keys registrar
    @Bean
    public ConfigKeyRegistrar collarKeysRegistrar(final CollarKeys collarKeys) {
        return new CollarKeysRegistrar(collarKeys);
    }

    /// Creates the instrument router used by recovery replay.
    ///
    /// @param matchingInstruments the per-instrument processors
    /// @param adminCommandProcessor admin command processor
    /// @param mdEventChannel MD event channel producer wired into each
    ///     processor (T-0143 / ADR-033); null in contexts without a
    ///     market-data pipeline
    /// @return instrument router
    @Bean
    public InstrumentRouter instrumentRouter(
            final MatchingInstruments matchingInstruments,
            final AdminCommandProcessor adminCommandProcessor,
            @Autowired(required = false) final MdEventChannel mdEventChannel) {
        // T-0143 / ADR-033: wire the MD event channel's producer into each processor's listener
        // slot so trade / security-state events are enqueued for the MD event pump — no listener
        // fan-out runs on the matching thread. T-0202: applied to processors created later too.
        MatchingEventListener listener = mdEventChannel != null
                ? mdEventChannel.producer()
                : null;
        matchingInstruments.setInitializer(processor -> {
            processor.setAdminCommandProcessor(adminCommandProcessor);
            if (listener != null) {
                processor.setMatchingEventListener(listener);
            }
        });
        return new InstrumentRouter(matchingInstruments, adminCommandProcessor);
    }

    /// Creates the admin command processor for matching-layer state mutations.
    ///
    /// @param matching matching properties
    /// @param matchingInstruments the per-instrument processors
    /// @param configProvider shared config provider for UPDATE_CONFIG commands
    /// @return admin command processor
    @Bean
    public AdminCommandProcessor adminCommandProcessor(
            final MatchingProperties matching,
            final MatchingInstruments matchingInstruments,
            final ConfigProvider configProvider) {
        int fillPoolSize = matching.orderStatePoolSize();
        FillEntryPool fillPool = new FillEntryPool(fillPoolSize);
        return new AdminCommandProcessor(matchingInstruments, fillPool, fillPoolSize, configProvider);
    }

    /// Creates and starts the matching thread pool: one `MatchingShard` loop, which sequences,
    /// logs and dispatches commands to the per-instrument processors (T-0202). Only one shard is
    /// supported until multi-shard inbound routing exists (T-0203); `MarketConfigValidator`
    /// rejects `thread-count` > 1.
    ///
    /// `instrumentRouter` is listed as a parameter to guarantee the fill-pair
    /// listener is wired (via `setAdminCommandProcessor`) before matching
    /// threads start processing orders. When persistence is enabled, the
    /// `recoveryCoordinator` parameter forces Spring to create (and run
    /// recovery on) the `MatchingRecoveryCoordinator` bean first.
    ///
    /// @param matchingInstruments the per-instrument processors
    /// @param matchingSideTransport matching-side transport the shard drains
    /// @param commandLogger matching command logger (null when disabled)
    /// @param instrumentRouter router (ensures fill listener wired before start)
    /// @param recoveryCoordinator recovery coordinator (null in
    ///     Topology A when persistence is disabled)
    /// @param venueSnapshotter takes venue snapshots between command batches (null when
    ///     persistence is disabled)
    /// @return matching thread pool
    @Bean(initMethod = "start", destroyMethod = "stop")
    @Profile({"matching-primary", "matching-standby"}) // ADR 041: a cluster member's service thread dispatches
    public MatchingThreadPool matchingThreadPool(
            final MatchingInstruments matchingInstruments,
            final @Qualifier("matchingSideTransport")
            Transport<MatchingCommand, MatchingEvent> matchingSideTransport,
            final @Autowired(required = false)
            MatchingCommandLogger commandLogger,
            final InstrumentRouter instrumentRouter,
            final @Autowired(required = false)
            MatchingRecoveryCoordinator
                    recoveryCoordinator,
            final @Autowired(required = false)
            VenueSnapshotter venueSnapshotter) {
        MatchingShard shard = new MatchingShard(0, matchingInstruments, matchingSideTransport, commandLogger);
        shard.setSnapshotter(venueSnapshotter); // T-0210: null without persistence
        return new MatchingThreadPool(1, new MatchingShard[] {shard});
    }
}
