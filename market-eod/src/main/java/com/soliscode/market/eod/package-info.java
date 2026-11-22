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
///   - `EodController` - Settles a business date for the end-of-day run: finds the date's
///       `EOD_CUT` marker in the event source (`EodCutLocator`, T-0247) and runs `EodProcessor`
///       up to it.
///   - `EodProcessor` - Reads all fill, bust, and correction events between the previous
///       watermark and the EOD cut marker, and the `CONTINUOUS` instruments' fills that mature
///       that date (T-0253). Delegates accumulation to
///       `SettlementPositionAccumulator` and writes output via `SettlementFormat`.
///   - `SettlementPositionAccumulator` - Aggregates net position, average cost, and
///       total notional per (participant, instrument) pair across all processed fills.
///   - `BusinessCalendar` - Determines settlement dates based on configured market
///       holidays. Used by `EodProcessor` to compute T+N settlement dates, and the dates a `CONTINUOUS`
///       instrument's fills mature on (T-0253).
///   - `EodWatermark` - Tracks the last event log position successfully processed by
///       EOD, enabling restart without reprocessing already-settled events.
///   - `SettlementFormat` - Strategy interface for writing settlement output.
///       `CsvSettlementFormat` is the default implementation.
///
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no framework annotations. All wiring is in `market-app`.
///   - EOD processing must not block order entry. The matching layer quiesces before the
///       EOD cut marker is injected, and the EOD processor runs off the matching thread.
@NullMarked
package com.soliscode.market.eod;

import org.jspecify.annotations.NullMarked;

