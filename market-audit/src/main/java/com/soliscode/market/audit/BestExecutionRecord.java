/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import com.soliscode.market.api.RfqBestExecution;

/// T-0309 (RQ-9): an RFQ's best-execution record as audit keeps it: the record with its client ids,
/// its trading date (its end's), and where it was read.
///
/// @param record the record
/// @param tradeDate the trading date of its end, `yyyymmdd`
/// @param source the source's id ([TradeRecord#SOURCE_RFQ])
/// @param position the position it was read at, 0 from the pollers' feed
public record BestExecutionRecord(RfqBestExecution record, int tradeDate, int source, long position)
        implements AuditRecord {
}
