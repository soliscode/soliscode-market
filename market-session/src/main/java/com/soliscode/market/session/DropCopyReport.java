/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.LocalDate;

/// T-0606 (ADR 064, section 3): one trade as drop copy keeps it in its window: the paired trade, its ids, and its
/// times.
///
/// @param trade the paired trade; its `transactTimeMs` is venue time
/// @param reportId the `TradeReportID` (571), and the `ExecID` (17): on a matching cluster the first leg's `ExecID`
///        (made from its record's identity, as on its ExecutionReport); off a cluster the fill id; for an RFQ trade
///        `R` and the trade id. The same however often, and by whichever instance, it is sent
/// @param realTimeNs when the trade was made, real time in epoch nanoseconds (the fill's stamp), for `PossResend`
/// @param instrumentId the trade's instrument
/// @param tradeDate its `TradeDate` (75): its instrument's trading date at its venue time
public record DropCopyReport(DropCopyTradeRecord trade, String reportId, long realTimeNs, int instrumentId,
        LocalDate tradeDate) {

    /// Whether a firm is a side of the trade.
    ///
    /// @param firmId the firm
    /// @return `true` if either side's firm is `firmId`
    public boolean involves(final int firmId) {
        return trade.aggressorFirmId() == firmId || trade.passiveFirmId() == firmId;
    }
}
