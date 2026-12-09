/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import com.soliscode.market.api.RfqBestExecution;

/// T-0309 (RQ-9): an RFQ's best-execution record as audit keeps it: the record with its client ids,
/// its trading date (its end's), and where it was read.
///
/// T-0617 (ADR 067, section 4): a record read from RFQ's output is keyed by its output record's identity,
/// `(source, logIncarnation, position, count)`: RFQ's shard (15), the log incarnation, the command number and the
/// record's count within its command, with its record number and the log position of its entry, as a trade
/// record of a cluster's output is ([TradeRecord]).
///
/// @param record the record
/// @param tradeDate the trading date of its end, `yyyymmdd`
/// @param source the source's id ([TradeRecord#SOURCE_RFQ])
/// @param position the position it was read at, 0 from the pollers' feed; T-0617: the command number of RFQ's
///        output record
/// @param logIncarnation T-0617: the incarnation of RFQ's output record; 0 for a record of the pollers' feed
/// @param count T-0617: the output record's count within its command, from 1; 0 otherwise
/// @param recordNumber T-0617: the output record's number in RFQ's output; 0 otherwise
/// @param logPosition T-0617: where the output record's entry ends in RFQ's log; 0 otherwise
public record BestExecutionRecord(RfqBestExecution record, int tradeDate, int source, long position,
        long logIncarnation, int count, long recordNumber, long logPosition) implements AuditRecord {

    /// A record with no output identity: of the pollers' feed (position 0), or a test's.
    ///
    /// @param recordArg the record
    /// @param tradeDateArg the trading date of its end, `yyyymmdd`
    /// @param sourceArg the source's id
    /// @param positionArg the position it was read at, 0 from the pollers' feed
    public BestExecutionRecord(final RfqBestExecution recordArg, final int tradeDateArg, final int sourceArg,
            final long positionArg) {
        this(recordArg, tradeDateArg, sourceArg, positionArg, 0L, 0, 0L, 0L);
    }

    /// The same identity with another record (one trimmed to fit its column).
    ///
    /// @param other the record
    /// @return the copy
    public BestExecutionRecord withRecord(final RfqBestExecution other) {
        return new BestExecutionRecord(other, tradeDate, source, position, logIncarnation, count, recordNumber,
                logPosition);
    }
}
