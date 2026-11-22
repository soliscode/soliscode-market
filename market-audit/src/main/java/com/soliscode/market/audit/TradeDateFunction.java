/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/// T-0307: an execution's trading date, from its instrument and time; injected by `market-app`
/// (the venue's trading dates, T-0291).
@FunctionalInterface
public interface TradeDateFunction {

    /// The UTC calendar date: for tests, and where no trading dates are known.
    TradeDateFunction UTC = (instrumentId, epochMs) -> {
        LocalDate date = LocalDate.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
        return date.getYear() * 10_000 + date.getMonthValue() * 100 + date.getDayOfMonth();
    };

    /// The trading date.
    ///
    /// @param instrumentId the instrument
    /// @param epochMs when it executed, epoch milliseconds
    /// @return the date as `yyyymmdd`
    int tradeDate(int instrumentId, long epochMs);
}
