package com.soliscode.market.app.config;

import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.MarketDataFIXAcceptor;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;
import com.soliscode.market.marketdata.StandbyPromotionWatcher;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.matching.InMemoryLeaseManager;

/// Feature 013: standby market-data process wiring for the
/// `topology-b-marketdata-standby` profile.
///
/// T-0110: F-026 substrate beans (`SubscriptionRegistry`, `IoDispatcher`,
/// `DeltaEncoder`) were retired; the acceptor is now constructed with
/// the F-038 plugin bridge as a mandatory argument.
@Configuration
@Profile("topology-b-marketdata-standby")
public class MarketDataStandbyConfiguration {

    private static final Logger log =
            LoggerFactory.getLogger(MarketDataStandbyConfiguration.class);

    /// Creates the standby market-data configuration.
    public MarketDataStandbyConfiguration() {}

    /// Provides the market-data lease manager for the standby process.
    @Bean
    public LeaseManager marketDataLeaseManager() {
        InMemoryLeaseManager mgr = new InMemoryLeaseManager();
        mgr.release(mgr.currentFencingToken()); // start not-held
        return mgr;
    }

    /// Overrides `MarketDataConfiguration.marketDataFIXAcceptor` so the acceptor
    /// is NOT auto-started on context refresh.
    @Bean(destroyMethod = "stop")
    public MarketDataFIXAcceptor marketDataFIXAcceptor(
            final DepthCacheStore depthCacheStore,
            final MdFixAcceptorBridge mdFixBridge,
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

        log.info("MarketDataStandbyConfiguration: creating acceptor on port {} "
                + "(NOT yet started — waiting for lease acquisition)",
                properties.marketData().port());

        return new MarketDataFIXAcceptor(
                depthCacheStore,
                mdFixBridge,
                incrementalEnabled,
                /*maxSubscriptionsPerSession=*/null,
                /*maxSymbolsPerRequest=*/null,
                marketDataLeaseHolder,
                properties.marketData().port(),
                sessions);
    }

    /// Wires and starts the `StandbyPromotionWatcher` daemon thread.
    @Bean(destroyMethod = "stop")
    public StandbyPromotionWatcher standbyPromotionWatcher(
            final @Qualifier("marketDataLeaseManager") LeaseManager leaseManager,
            final MarketDataLeaseHolder leaseHolder,
            final MarketDataFIXAcceptor acceptor,
            final MarketProperties properties,
            final @Value("${market.market-data.ha.standby-watcher-poll-interval-ms:-1}")
            long pollIntervalMs) {
        int ttlSeconds = properties.lease() != null ? properties.lease().ttlSeconds() : 10;
        StandbyPromotionWatcher watcher;
        if (pollIntervalMs > 0) {
            watcher = new StandbyPromotionWatcher(leaseManager, leaseHolder,
                    () -> {
                        log.info("StandbyPromotionWatcher: starting FIX acceptor on promotion");
                        acceptor.start();
                    },
                    pollIntervalMs);
        } else {
            watcher = new StandbyPromotionWatcher(leaseManager, leaseHolder,
                    () -> {
                        log.info("StandbyPromotionWatcher: starting FIX acceptor on promotion");
                        acceptor.start();
                    },
                    ttlSeconds);
        }
        watcher.start();
        return watcher;
    }
}
