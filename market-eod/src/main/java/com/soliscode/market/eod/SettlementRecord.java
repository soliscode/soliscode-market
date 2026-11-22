/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;

/// Immutable value record representing one row in the settlement file.
///
/// Built by `SettlementPositionAccumulator.buildRecords()`.
///
/// @param businessDate the business date of the trading session
/// @param accountId the participant account identifier
/// @param instrumentId the instrument identifier
/// @param symbol the human-readable instrument symbol
/// @param longQty total buy-side quantity accumulated
/// @param shortQty total sell-side quantity accumulated
/// @param netQty net position (long minus short)
/// @param grossTraded gross traded quantity (long plus short)
/// @param settledFillCount number of fills included in this record
/// @param settlementDate the computed settlement date
public record SettlementRecord(
    LocalDate businessDate,
    int accountId,
    int instrumentId,
    String symbol,
    long longQty,
    long shortQty,
    long netQty,
    long grossTraded,
    int settledFillCount,
    LocalDate settlementDate
) {}
