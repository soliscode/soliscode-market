/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.List;

/// Pluggable sink for market data time-series capture.
///
/// Implementations live in optional `market-sink-*` modules.
/// Each implementation is loaded via Spring Boot auto-configuration
/// (`@ConditionalOnProperty`). Only the module on the classpath
/// is instantiated.
///
/// Thread safety: all methods are called from the single `SinkThread`.
/// Implementations do not need to be thread-safe.
public interface TimeSeriesSink {

    /// Writes a single data point to the time-series store.
    ///
    /// @param point the market data snapshot to persist
    void write(MarketDataPoint point);

    /// Writes a batch of data points to the time-series store.
    ///
    /// Preferred over repeated `write()` calls. Implementations
    /// should use batch-insert or batch-write APIs for efficiency.
    ///
    /// @param points the batch of data points; never null or empty
    void writeBatch(List<MarketDataPoint> points);

    /// Flushes any buffered writes to the underlying store.
    ///
    /// Called by `BatchingTimeSeriesSink` on time-based flush
    /// or on shutdown.
    void flush();

    /// Releases resources (connections, buffers).
    ///
    /// Called once on graceful shutdown. Idempotent.
    void close();
}
