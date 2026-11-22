/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.EnumSet;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.DepthCacheUpdater;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;
import com.soliscode.market.marketdata.MarketDataStandbyLagMonitor;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.MdEventChannel;
import com.soliscode.market.marketdata.MdEventPump;
import com.soliscode.market.marketdata.RfqTradePrintChannel;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.marketdata.spi.MdSbeEventDispatcher;
import com.soliscode.market.matching.BookChangedBuffer;
import com.soliscode.market.matching.BookChangedBufferPool;
import com.soliscode.market.matching.BookDeltaBufferPool;
import com.soliscode.market.matching.MutableBookDelta;

/// Wires the market data broadcast layer beans for Topology A (single
/// process) and the standby leg of B/C.
///
/// T-0110: the F-026 substrate (`IoDispatcher`, `IoThread`,
/// `SubscriptionRegistry`, `DeltaEncoder`, `SnapshotEncoder`,
/// `QfjSubscriberSender`, writability probes, `MarketDataAcceptor`,
/// `MarketDataHandoffGate`, `SnapshotPublisher`) was deleted; this
/// configuration now wires only the `MatchingEventBroker` →
/// `MdFixAcceptorBridge` plugin pipeline.
@Configuration
@Profile({"market-data-primary", "market-data-standby"})
public class MarketDataConfiguration {

    /// Creates market data configuration.
    public MarketDataConfiguration() {}

    /// Creates the lease holder for market data leadership.
    ///
    /// @param leaseManager the market-data lease manager
    /// @return the market-data lease holder
    @Bean
    public MarketDataLeaseHolder marketDataLeaseHolder(
            final @Qualifier("marketDataLeaseManager") LeaseManager leaseManager) {
        return new MarketDataLeaseHolder(leaseManager);
    }

    /// Creates the depth cache store and registers all instruments.
    ///
    /// @param marketData       market-data properties (depth, field groups)
    /// @param instrumentsProps instrument definitions to register
    /// @return the seeded depth cache store
    @Bean
    public DepthCacheStore depthCacheStore(
            final MarketDataProperties marketData,
            final InstrumentsProperties instrumentsProps) {
        int instrumentCount = instrumentsProps.instruments() != null
                ? instrumentsProps.instruments().size() : 0;
        var store = new DepthCacheStore(instrumentCount);
        Set<FieldGroup> enabledGroups = resolveFieldGroups(marketData);
        int depth = marketData.depth() > 0 ? marketData.depth() : 10;

        if (instrumentsProps.instruments() != null) {
            for (final var instrument : instrumentsProps.instruments()) {
                store.register(
                        instrument.id(),
                        new DepthCacheEntry(depth, instrument.symbol(), enabledGroups,
                                instrument.referenceOrNone()));
            }
        }
        return store;
    }

    /// T-0110/T-0111 `MatchingEventBroker` bean. Listener order:
    /// `DepthCacheUpdater` first (subsequent listeners see fresh cache
    /// state), then `MdFixAcceptorBridge` (F-038 FIX MD), then
    /// `MdSbeEventDispatcher` (F-037 SBE — when present).
    ///
    /// T-0126 regression fix: relay-shape profiles (`topology-b-relay`,
    /// `topology-c-relay`, `topology-b-marketdata-standby`,
    /// `topology-b-ha-relay`) include `market-data-primary` via their
    /// profile group, so this class loads in the relay context too — but
    /// the relay context defines its own `matchingEventBroker` in
    /// `MarketDataRelayConfiguration`. Excluding the relay profiles here
    /// prevents `BeanDefinitionOverrideException` on relay-context boot.
    ///
    /// T-0092: the FIX market-data listener is optional, as in the relay configurations: a
    /// role-driven market-data process with `market.md-fix.enabled=false` has none, and could
    /// not start (it was never started by the orchestrator before).
    ///
    /// @param depthCacheStore      the depth cache the updater writes to
    /// @param mdFixBridge          the F-038 FIX market-data listener, or null when absent
    /// @param mdSbeEventDispatcher the F-037 SBE listener, or null when absent
    /// @return the configured matching event broker
    @Bean
    @Profile("!topology-b-relay & !topology-c-relay & !topology-b-marketdata-standby"
            + " & !topology-b-ha-relay")
    public MatchingEventBroker matchingEventBroker(
            final DepthCacheStore depthCacheStore,
            final @Autowired(required = false) @Nullable MdFixAcceptorBridge mdFixBridge,
            final @Autowired(required = false) MdSbeEventDispatcher mdSbeEventDispatcher) {
        final MatchingEventBroker broker = new MatchingEventBroker();
        broker.register(new DepthCacheUpdater(depthCacheStore));
        if (mdFixBridge != null) {
            broker.register(mdFixBridge);
        }
        if (mdSbeEventDispatcher != null) {
            broker.register(mdSbeEventDispatcher);
        }
        return broker;
    }

    /// T-0143 / ADR-033 `MdEventPump` — the broker's sole driver in the
    /// single-JVM primary shapes (Topology A / B / C). Drains the
    /// matching-layer MD event channel, fans each event to the broker,
    /// and recycles the pooled book buffers. Gated on `matching-primary`
    /// because the channel and pools only exist where matching runs
    /// (relay/standby shapes drive their broker from the relay-drain
    /// thread instead).
    ///
    /// T-0139 lineage: `destroyMethod = "stop"` so the pump's poll loop
    /// terminates when the context closes — cached test contexts must not
    /// leak idle pollers.
    ///
    /// @param mdEventChannel         the matching-layer MD event channel to drain
    /// @param matchingEventBroker    the broker each event is fanned to
    /// @param bookChangedBufferPool  pool to which book-changed buffers are released
    /// @param bookDeltaBufferPool    pool to which book-delta buffers are released
    /// @param rfqTradePrints T-0307: the RFQ engine's print channel, where RFQ runs in this process
    /// @return the configured MD event pump
    @Bean(destroyMethod = "stop")
    @Profile("matching-primary")
    public MdEventPump mdEventPump(
            final MdEventChannel mdEventChannel,
            final MatchingEventBroker matchingEventBroker,
            final BookChangedBufferPool bookChangedBufferPool,
            final BookDeltaBufferPool bookDeltaBufferPool,
            final ObjectProvider<RfqTradePrintChannel> rfqTradePrints) {
        Consumer<Object> bookChangedReleaser = obj ->
                bookChangedBufferPool.release((BookChangedBuffer) obj);
        Consumer<Object> bookDeltaReleaser = obj ->
                bookDeltaBufferPool.release((MutableBookDelta) obj);
        MdEventPump pump = new MdEventPump(mdEventChannel, matchingEventBroker,
                bookChangedReleaser, bookDeltaReleaser);
        // T-0307 (Feature 011 Rule MD-1): the RFQ engine's trade prints, where it runs in this process.
        pump.setRfqTradePrints(rfqTradePrints.getIfAvailable());
        return pump;
    }

    /// Starts the MdEventPump on a dedicated daemon thread.
    ///
    /// @param mdEventPump the pump to run
    /// @return the started pump thread
    @Bean
    @Profile("matching-primary")
    public Thread mdEventPumpThread(final MdEventPump mdEventPump) {
        Thread thread = new Thread(mdEventPump::run, "md-event-pump");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /// Topology B/C only: monitors standby lag against the primary's BookChanged stream.
    ///
    /// @return the standby lag monitor
    @Bean
    @Profile({"topology-b", "topology-c", "restart-test"})
    public MarketDataStandbyLagMonitor marketDataStandbyLagMonitor() {
        long lagAlertThreshold = 10_000L;
        return new MarketDataStandbyLagMonitor(() -> 0L, lagAlertThreshold);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    // T-0121 Wave 4: the QFJ `MarketDataFIXAcceptor` bean retired. The
    // Artio-backed acceptor (`MarketDataArtioAcceptor`, wired by
    // `MdArtioLibraryConfiguration`) is now the only MD path. The QFJ
    // initiator in `MarketDataTestClient` continues to work because FIX 4.4
    // over TCP is portable — Artio's `EngineConfiguration.bindTo(...)` on
    // `market.market-data.port` answers the same Logon + 35=V flow.

    private Set<FieldGroup> resolveFieldGroups(final MarketDataProperties marketData) {
        if (marketData.fields() == null
                || marketData.fields().isEmpty()) {
            return EnumSet.of(FieldGroup.DEPTH);
        }
        Set<FieldGroup> groups = EnumSet.copyOf(marketData.fields());
        groups.add(FieldGroup.DEPTH);
        return groups;
    }
}
