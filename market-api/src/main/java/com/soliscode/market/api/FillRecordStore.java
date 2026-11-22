/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Lookup fill records by TradeReportID for Feature 022 bust/correction eligibility.
///
/// Thread safety: implementations must document their threading contract.
/// In Topology A (in-memory) reads and writes may occur on the same thread.
/// In Topology B/C (JDBC-backed), reads occur on the bust/correction handler thread.
public interface FillRecordStore {

    /// Returns whether a fill with the given TradeReportID exists and is eligible
    /// for bust/correction (i.e. has not already been busted or corrected).
    ///
    /// @param tradeReportId the TradeReportID of the fill
    ///
    /// @return `true` if eligible; `false` if not found or already processed
    boolean isEligible(long tradeReportId);

    /// Marks a fill as processed (busted or corrected), preventing duplicate processing.
    ///
    /// @param tradeReportId the TradeReportID of the fill
    void markProcessed(long tradeReportId);
}
