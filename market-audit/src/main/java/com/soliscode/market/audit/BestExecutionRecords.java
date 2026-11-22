/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqClientIds;

/// T-0309 (RQ-9): builds the audit record of an RFQ's best execution, off the RFQ consumer.
public final class BestExecutionRecords {

    private BestExecutionRecords() {
    }

    /// The record of a journaled or fed best-execution record: an immutable copy, its client ids
    /// filled, dated by its end.
    ///
    /// @param view the record as journaled
    /// @param clientIds the session layer's ids
    /// @param tradeDates the trading dates
    /// @param source the source's id
    /// @param position the position it was read at, 0 from the feed
    /// @return the audit record
    public static BestExecutionRecord of(final RfqBestExecutionView view, final RfqClientIds clientIds,
                                         final TradeDateFunction tradeDates, final int source, final long position) {
        RfqBestExecution record = RfqBestExecution.copyOf(view).withClientIds(clientIds);
        int tradeDate = tradeDates.tradeDate(record.instrumentId(), record.endTimeMs());
        return new BestExecutionRecord(record, tradeDate, source, position);
    }
}
