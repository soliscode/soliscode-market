/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

/// T-0309: what the audit recorder writes: a trade record (T-0307) or an RFQ's best-execution record.
/// Each names its source and the position it was read at (0 for a record from the pollers' feed).
public sealed interface AuditRecord permits TradeRecord, BestExecutionRecord {

    /// The source the record was read from ([TradeRecord#SOURCE_MATCHING], [TradeRecord#SOURCE_RFQ]).
    ///
    /// @return the source's id
    int source();

    /// The position it was read at in a durable source; 0 for the pollers' feed.
    ///
    /// @return the position
    long position();

    /// The trading date it belongs to, `yyyymmdd`.
    ///
    /// @return the date
    int tradeDate();
}
