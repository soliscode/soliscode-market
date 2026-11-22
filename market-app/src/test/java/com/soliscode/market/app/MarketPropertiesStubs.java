/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.util.List;

import com.soliscode.market.app.config.LeaseProperties;
import com.soliscode.market.app.config.MarketDataProperties;
import com.soliscode.market.app.config.MatchingProperties;
import com.soliscode.market.app.config.PersistenceProperties;
import com.soliscode.market.app.config.TransportProperties;
import com.soliscode.market.marketdata.FieldGroup;

/// Test-support builders that produce minimal valid non-null values for
/// the per-subsystem properties records (T-0145 — formerly builders for
/// the monolithic `MarketProperties` root). Tests that need to construct
/// a properties instance for unit testing can use these helpers rather
/// than passing `null` literals (which would force a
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
    /// 4096-slot queues — see `TransportProperties`).
    public static TransportProperties inProcessTransport() {
        return new TransportProperties(
                TransportProperties.TransportType.IN_PROCESS,
                /* matchingHost */ null, /* matchingPort */ 0,
                /* marketDataHost */ null, /* marketDataPort */ 0,
                /* inboundQueueCapacity */ 4096,
                /* outboundQueueCapacity */ 4096);
    }

    /// Topology A persistence: disabled.
    public static PersistenceProperties noPersistence() {
        return new PersistenceProperties(
                /* enabled */ false,
                /* snapshotIntervalSeconds */ 0,
                /* commandLogPath */ null,
                /* eventLogPath */ null,
                /* snapshotPath */ null);
    }

    /// In-memory lease (Topology A) — no etcd config.
    public static LeaseProperties inMemoryLease() {
        return new LeaseProperties(
                LeaseProperties.LeaseType.IN_MEMORY,
                /* ttlSeconds */ 30,
                /* heartbeatIntervalSeconds */ 5,
                /* etcd */ null);
    }

    /// Matching defaults: 1 thread, no SMP, plain limit/market behaviour,
    /// pool-exhaustion REJECT, 1000-order state pool, 100 price levels.
    public static MatchingProperties defaultMatching() {
        return new MatchingProperties(
                /* threadCount */ 1,
                MatchingProperties.CancelReplacePriority.RESET_ON_ANY_CHANGE,
                MatchingProperties.SelfMatchPrevention.NONE,
                MatchingProperties.MarketOrderNoLiquidity.CANCEL,
                MatchingProperties.MarketOrderPriceProtection.NONE,
                /* marketOrderCollar */ null,
                /* orderStatePoolSize */ 1000,
                MatchingProperties.PoolExhaustionPolicy.REJECT,
                /* maxPriceLevelsPerInstrument */ 100,
                /* maxOrdersPerLevel */ 100,
                MatchingProperties.StopTriggerMode.DEFERRED,
                /* stopTriggerBatchSize */ 10,
                /* stopCascadeDepthLimit */ 5,
                /* stopTriggerFanOutLimit */ 10,
                /* stopMaxLevels */ 200,
                /* stopMaxOrders */ 2_000,
                /* bookChangedPoolSize */ 256,
                /* bookChangedMaxDepth */ 10,
                /* engineResultPoolSize */ 1_024,
                /* iceberg */ null,
                /* peg */ null,
                new MatchingProperties.Auction());
    }

    /// Default market-data settings: depth 5, single I/O thread, empty
    /// field group list, conventional pool/queue sizes.
    public static MarketDataProperties defaultMarketData() {
        return new MarketDataProperties(
                /* port */ 0,
                /* depth */ 5,
                /* ioThreads */ 1,
                /* poolSize */ 256,
                /* queueCapacity */ 4096,
                /* fields */ List.<FieldGroup>of(),
                /* rfqFillQueueCapacity */ 256,
                /* sink */ null);
    }
}
