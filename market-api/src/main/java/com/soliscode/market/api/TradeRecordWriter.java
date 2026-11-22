/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Writes fill records to durable output with transactional watermark update support.
///
/// Fully asynchronous — never called from the matching thread. Implementations
/// must be idempotent (may be replayed on recovery).
public interface TradeRecordWriter {

    /// Writes a trade record.
    ///
    /// @param orderId the order identity
    /// @param instrumentId the instrument identity
    /// @param side 0=Buy, 1=Sell
    /// @param fillPrice fill price in fixed-point x 10,000
    /// @param fillQuantity fill quantity
    /// @param cumulativeQuantity cumulative filled quantity
    /// @param leavesQuantity remaining unfilled quantity
    /// @param timestampNanos fill timestamp in nanoseconds
    void write(long orderId, int instrumentId, int side,
               long fillPrice, long fillQuantity,
               long cumulativeQuantity, long leavesQuantity,
               long timestampNanos);

    /// Flushes any buffered records to durable storage.
    void flush();

    /// Closes the writer and releases resources. Idempotent.
    void close();
}
