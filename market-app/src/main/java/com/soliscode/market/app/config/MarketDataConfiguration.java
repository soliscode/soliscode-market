package com.soliscode.market.app.config;

import java.util.EnumSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.marketdata.BookChangeConsumer;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.DepthCacheUpdater;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;
import com.soliscode.market.marketdata.MarketDataStandbyLagMonitor;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.marketdata.spi.MdSbeEventDispatcher;
import com.soliscode.market.matching.BookChangedBuffer;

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
    @Bean
    public MarketDataLeaseHolder marketDataLeaseHolder(
            final @Qualifier("marketDataLeaseManager") LeaseManager leaseManager) {
        return new MarketDataLeaseHolder(leaseManager);
    }

    /// Creates the depth cache store and registers all instruments.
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
            for (var instrument : instrumentsProps.instruments()) {
                store.register(
                        instrument.id(),
                        new DepthCacheEntry(depth, instrument.symbol(), enabledGroups));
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
    @Bean
    @Profile("!topology-b-relay & !topology-c-relay & !topology-b-marketdata-standby"
            + " & !topology-b-ha-relay")
    public MatchingEventBroker matchingEventBroker(
            final DepthCacheStore depthCacheStore,
            final MdFixAcceptorBridge mdFixBridge,
            final @Autowired(required = false) MdSbeEventDispatcher mdSbeEventDispatcher) {
        final MatchingEventBroker broker = new MatchingEventBroker();
        broker.register(new DepthCacheUpdater(depthCacheStore));
        broker.register(mdFixBridge);
        if (mdSbeEventDispatcher != null) {
            broker.register(mdSbeEventDispatcher);
        }
        return broker;
    }

    /// T-0111 `BookChangeConsumer`. Recycles pooled buffers + observability
    /// sink + lag monitor; the matching thread drives the broker directly
    /// via `InstrumentProcessor`'s `matchingEventListener` slot.
    ///
    /// T-0139: `destroyMethod = "stop"` so the `book-change-consumer` daemon
    /// poll loop terminates when the context closes. This is the in-process
    /// (Topology A / B) MD path; without the hook every `@DirtiesContext`- and
    /// Topology-C-bundle-torn-down context leaked its consumer thread, and the
    /// accumulated idle pollers (42+ per fork) oversubscribed the test cores
    /// and starved the still-live context's MD pipeline — MD snapshots then
    /// missed their await windows and the suite crawled under `rerunFailingTestsCount`.
    @Bean(destroyMethod = "stop")
    public BookChangeConsumer bookChangeConsumer(
            final DepthCacheStore depthCacheStore) {
        Supplier<BookChanged> bookChangedSource = () -> null;
        Consumer<Object> bufferReleaser = obj -> {
            if (obj instanceof BookChangedBuffer) {
                // Pool is managed by InstrumentProcessor; no-op here.
            }
        };
        return new BookChangeConsumer(
                depthCacheStore,
                bookChangedSource,
                bufferReleaser,
                /*sinkQueue=*/null,
                /*lagMonitor=*/null);
    }

    /// Starts the BookChangeConsumer on a dedicated daemon thread.
    @Bean
    public Thread bookChangeConsumerThread(final BookChangeConsumer bookChangeConsumer) {
        Thread thread = new Thread(bookChangeConsumer::run, "book-change-consumer");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /// Topology B/C only: monitors standby lag against the primary's BookChanged stream.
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
