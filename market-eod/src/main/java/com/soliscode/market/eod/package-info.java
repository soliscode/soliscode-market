/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// End-of-day processing: position calculation, settlement file generation, and clearing
/// submission for the Electronic Market.
///
/// This module supports two trigger modes — scheduled close (calendar-based) and
/// administrative cut (for 24/7 markets) — and two settlement modes: EOD batch and
/// continuous/rolling T+N. It consumes fill, bust, and correction events from the audit
/// event log via `EodEventSource`, accumulates settlement positions per participant
/// and instrument, and writes settlement files in the configured format.
///
/// ## Key classes
///
///   - `EodController` - Settles a business date for the end-of-day run: waits until every source holds the
///       record that ends the date, and runs `EodProcessor` (T-0599, ADR 062).
///   - `EodProcessor` - Reads each source's events of a date, between the day-end record of the trading day
///       before it and the one that ends it, and the `CONTINUOUS` instruments' fills that mature that date
///       (T-0253). Delegates accumulation to `SettlementPositionAccumulator` and writes output via
///       `SettlementFormat`.
///   - `DayEnds`, `DayEndIndex` - Where a source's dates end, found from its own day-end records (a shard's
///       `DAY_CLOSED` that closed, an RFQ marker) and never saved: a restart reads the same records.
///   - `SettlementPositionAccumulator` - Aggregates net position, average cost, and
///       total notional per (participant, instrument) pair across all processed fills.
///   - `BusinessCalendar` - Determines settlement dates based on configured market
///       holidays. Used by `EodProcessor` to compute T+N settlement dates, and the dates a `CONTINUOUS`
///       instrument's fills mature on (T-0253).
///   - `SettlementFormat` - Strategy interface for writing settlement output.
///       `CsvSettlementFormat` is the default implementation.
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no framework annotations. All wiring is in `market-app`.
///   - EOD processing must not block order entry: the EOD processor runs off the matching thread, and
///       trading goes on while a date is settled (its records end at its day-end record).
@NullMarked
package com.soliscode.market.eod;

import org.jspecify.annotations.NullMarked;

