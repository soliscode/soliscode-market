package com.soliscode.market.app.config;

import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.jctools.queues.SpscArrayQueue;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.marketdata.BookChangeConsumer;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.DepthCacheUpdater;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MarketDataFIXAcceptor;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;
import com.soliscode.market.marketdata.MarketDataStandbyLagMonitor;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.marketdata.spi.MdSbeEventDispatcher;
import com.soliscode.market.matching.BookChangedBuffer;
import com.soliscode.market.matching.BookChangedBufferPool;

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
    public DepthCacheStore depthCacheStore(final MarketProperties props) {
        int instrumentCount = props.instruments() != null ? props.instruments().size() : 0;
        var store = new DepthCacheStore(instrumentCount);
        Set<FieldGroup> enabledGroups = resolveFieldGroups(props);
        int depth = props.marketData() != null ? props.marketData().depth() : 10;

        if (props.instruments() != null) {
            for (var instrument : props.instruments()) {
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
    @Bean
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
    @Bean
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

    /// Creates the FIX acceptor for market data sessions.
    ///
    /// Conditional on `market.artio.market-data.enabled` being absent /
    /// false — when the operator opts into the Artio MD path
    /// (T-0121), `MdArtioLibraryConfiguration` wires
    /// `MarketDataArtioAcceptor` instead and this QFJ acceptor stays
    /// out of the context.
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnProperty(name = "market.artio.market-data.enabled",
            havingValue = "false", matchIfMissing = true)
    public MarketDataFIXAcceptor marketDataFIXAcceptor(
            final DepthCacheStore depthCacheStore,
            final MdFixAcceptorBridge mdFixBridge,
            final @Autowired(required = false)
            SpscArrayQueue<BookChangedBuffer> bookChangedQueue,
            final @Autowired(required = false)
            BookChangedBufferPool bookChangedPool,
            final MarketDataLeaseHolder marketDataLeaseHolder,
            final MarketProperties properties) {
        List<MarketDataFIXAcceptor.SessionEntry> sessions =
                properties.allSessions().stream()
                        .filter(s -> "MARKET_DATA".equalsIgnoreCase(s.sessionType()))
                        .map(s -> new MarketDataFIXAcceptor.SessionEntry(
                                Objects.requireNonNull(s.senderCompId()),
                                s.targetCompId()))
                        .toList();

        MarketProperties.MarketData.Incremental inc =
                properties.marketData() != null
                        && properties.marketData().incremental() != null
                ? properties.marketData().incremental()
                : null;
        boolean incrementalEnabled = inc != null && inc.enabled();

        Integer maxSubscriptionsPerSession =
                properties.marketData() != null
                        ? properties.marketData().maxSubscriptionsPerSession()
                        : null;
        Integer maxSymbolsPerRequest =
                properties.marketData() != null
                        ? properties.marketData().maxSymbolsPerRequest()
                        : null;

        // bookChangedQueue + pool are unused now that BookChanged drains
        // through the broker via BookChangeConsumer; arguments are kept so
        // existing test wiring continues to autowire without changes.
        if (bookChangedQueue != null && bookChangedPool == null) {
            throw new IllegalStateException(
                    "bookChangedQueue requires bookChangedPool");
        }

        return new MarketDataFIXAcceptor(
                depthCacheStore,
                mdFixBridge,
                incrementalEnabled,
                maxSubscriptionsPerSession,
                maxSymbolsPerRequest,
                marketDataLeaseHolder,
                properties.marketData().port(),
                sessions);
    }

    private Set<FieldGroup> resolveFieldGroups(final MarketProperties props) {
        if (props.marketData() == null || props.marketData().fields() == null
                || props.marketData().fields().isEmpty()) {
            return EnumSet.of(FieldGroup.DEPTH);
        }
        Set<FieldGroup> groups = EnumSet.copyOf(props.marketData().fields());
        groups.add(FieldGroup.DEPTH);
        return groups;
    }
}
