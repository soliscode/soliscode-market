package com.soliscode.market.app;

import java.util.List;

import com.soliscode.market.marketdata.FieldGroup;

/// Test-support builders that produce minimal valid non-null values for
/// `MarketProperties` non-nullable fields. Tests that need to construct a
/// `MarketProperties` instance for unit testing can use these helpers
/// rather than passing `null` literals (which would force a
/// `@SuppressWarnings("NullAway")` annotation at every call site).
///
/// Public so tests in sibling packages (e.g. `com.soliscode.market.app.config`)
/// can use it. Lives in the `market-app` test source tree only;
/// downstream modules do not depend on it.
public final class MarketPropertiesStubs {

    private MarketPropertiesStubs() {
        // utility class
    }

    /// In-process transport for Topology A. Non-null `type`; remaining
    /// fields default-initialised (nullable host strings, zero ports,
    /// 4096-slot queues — see `MarketProperties.TransportConfig`).
    public static MarketProperties.TransportConfig inProcessTransport() {
        return new MarketProperties.TransportConfig(
                MarketProperties.TransportConfig.TransportType.IN_PROCESS,
                /* matchingHost */ null, /* matchingPort */ 0,
                /* marketDataHost */ null, /* marketDataPort */ 0,
                /* inboundQueueCapacity */ 4096,
                /* eventQueueCapacity */ 4096);
    }

    /// Topology A persistence: disabled.
    public static MarketProperties.Persistence noPersistence() {
        return new MarketProperties.Persistence(
                /* enabled */ false,
                /* snapshotIntervalSeconds */ 0,
                /* commandLogDir */ null,
                /* eventLogDir */ null,
                /* snapshotDir */ null);
    }

    /// In-memory lease (Topology A) — no etcd config.
    public static MarketProperties.Lease inMemoryLease() {
        return new MarketProperties.Lease(
                MarketProperties.Lease.LeaseType.IN_MEMORY,
                /* ttlSeconds */ 30,
                /* heartbeatIntervalSeconds */ 5,
                /* etcd */ null);
    }

    /// Matching defaults: 1 thread, no SMP, plain limit/market behaviour,
    /// pool-exhaustion REJECT, 1000 price-level cap.
    public static MarketProperties.Matching defaultMatching() {
        return new MarketProperties.Matching(
                /* threadCount */ 1,
                MarketProperties.Matching.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MarketProperties.Matching.SelfMatchPrevention.NONE,
                MarketProperties.Matching.MarketOrderNoLiquidity.CANCEL,
                MarketProperties.Matching.MarketOrderPriceProtection.NONE,
                /* marketOrderCollar */ null,
                /* maxInstruments */ 1000,
                MarketProperties.Matching.PoolExhaustionPolicy.REJECT,
                /* orderStatePoolSize */ 100,
                MarketProperties.Matching.StopTriggerMode.DEFERRED,
                /* stopTriggerBatchSize */ 10,
                /* maxPriceLevelsPerInstrument */ 5,
                /* fillEntryPoolSize */ 10,
                /* selfMatchPreventionKey */ null,
                /* iceberg */ null);
    }

    /// Default market-data settings: depth 5, single I/O thread, empty
    /// field group list, conventional pool/queue sizes.
    public static MarketProperties.MarketData defaultMarketData() {
        return new MarketProperties.MarketData(
                /* port */ 0,
                /* depth */ 5,
                /* ioThreads */ 1,
                /* poolSize */ 256,
                /* queueCapacity */ 4096,
                /* fields */ List.<FieldGroup>of(),
                /* rfqFillQueueCapacity */ 256,
                /* sink */ null);
    }

    /// Builds a minimal valid Topology-A `MarketProperties` with the
    /// supplied feature-catalog block. All non-nullable fields receive
    /// real values; nullable fields are left null.
    ///
    /// @param features the venue feature catalog block (may be null)
    /// @return a Topology-A market properties instance
    public static MarketProperties topologyAWithFeatures(
            final MarketProperties.@org.jspecify.annotations.Nullable FeaturesConfig features) {
        return new MarketProperties(
                MarketProperties.Topology.SINGLE_PROCESS,
                /* config */ null,
                defaultMatching(),
                /* orderEntry */ null,
                defaultMarketData(),
                /* preTrade */ null,
                inProcessTransport(),
                /* codec */ null,
                /* metrics */ null,
                noPersistence(),
                /* sessions */ null,
                /* session */ null,
                /* rfq */ null,
                inMemoryLease(),
                /* sequencer */ null,
                /* admin */ null,
                /* rateLimit */ null,
                /* risk */ null,
                /* dropCopy */ null,
                /* eod */ null,
                /* instruments */ null,
                /* firms */ null,
                /* tradingSchedule */ null,
                /* quiescence */ null,
                /* instrumentGroups */ null,
                features);
    }
}
