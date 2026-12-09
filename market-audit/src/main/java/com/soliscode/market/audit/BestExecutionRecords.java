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

    /// The record of a fed best-execution record: an immutable copy, its client ids filled, dated by its end.
    ///
    /// @param view the record as fed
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

    /// T-0617 (ADR 067, section 4): the record of a best-execution record read from RFQ's output, keyed by its
    /// output record's identity.
    ///
    /// @param view the record as RFQ's output holds it
    /// @param clientIds the clients' ids, from RFQ's context records
    /// @param tradeDates the trading dates
    /// @param place where the output record is
    /// @return the audit record
    public static BestExecutionRecord ofOutput(final RfqBestExecutionView view, final RfqClientIds clientIds,
                                               final TradeDateFunction tradeDates, final OutputPlace place) {
        BestExecutionRecord read = of(view, clientIds, tradeDates, place.shard(), place.commandNumber());
        return new BestExecutionRecord(read.record(), read.tradeDate(), place.shard(), place.commandNumber(),
                place.incarnation(), place.count(), place.recordNumber(), place.logPosition());
    }
}
