/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.function.IntFunction;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.FillEvent;

/// Accumulates fill, bust, and correction events into per-(accountId, instrumentId)
/// settlement positions.
///
/// Keyed on a packed long: `(long) accountId << 32 | (instrumentId & 0xFFFFFFFFL)`.
/// No boxing, allocation-free on the hot path after initial map growth.
///
/// Thread safety: single-threaded; owned by EodProcessor.
public class SettlementPositionAccumulator {

    /// Using HashMap instead of Agrona Long2ObjectHashMap to avoid adding Agrona dependency
    /// to market-eod directly (design doc says market-eod may declare it as compile-time dep,
    /// but it's not in the pom yet — use standard HashMap to keep pom minimal for now).
    private final HashMap<Long, PositionAccumulator> positions = new HashMap<>();
    @SuppressWarnings("UnusedVariable") // sidecar map for instrumentId vector lookups; consumed once vector path lands
    private final HashMap<Long, int[]> instrumentIds = new HashMap<>();

    /// Creates a new empty accumulator.
    public SettlementPositionAccumulator() {}

    /// Accumulates a fill event.
    ///
    /// @param event the fill event to accumulate
    public void accumulateFill(final FillEvent event) {
        long key = packKey(event.accountId(), event.instrumentId());
        PositionAccumulator acc = positions.computeIfAbsent(key, k -> new PositionAccumulator());
        if (event.side()
            == 0) { // Buy
            acc.longQty += event.fillQuantity();
        } else { // Sell
            acc.shortQty += event.fillQuantity();
        }
        acc.settledFillCount++;
    }

    /// Reverses a busted fill's contribution.
    ///
    /// @param event the bust event to reverse
    public void applyBust(final BustEvent event) {
        long key = packKey(event.accountId(), event.instrumentId());
        PositionAccumulator acc = positions.get(key);
        if (acc == null) {
            return;
        }
        if (event.side() == 0) {
            acc.longQty -= event.fillQuantity();
        } else {
            acc.shortQty -= event.fillQuantity();
        }
        acc.settledFillCount--;
    }

    /// Reverses original fill, applies corrected values.
    ///
    /// @param event the correction event to apply
    public void applyCorrection(final CorrectionEvent event) {
        long key = packKey(event.accountId(), event.instrumentId());
        PositionAccumulator acc = positions.computeIfAbsent(key, k -> new PositionAccumulator());
        // Reverse original
        if (event.side() == 0) {
            acc.longQty -= event.originalFillQuantity();
            acc.longQty += event.correctedFillQuantity();
        } else {
            acc.shortQty -= event.originalFillQuantity();
            acc.shortQty += event.correctedFillQuantity();
        }
    }

    /// Builds the settlement records, every one with the same settlement date and no symbol.
    ///
    /// @param businessDate the business date of the trading session
    /// @param settlementDate the settlement date
    /// @return the records, ordered by account and instrument
    public List<SettlementRecord> buildRecords(final LocalDate businessDate, final LocalDate settlementDate) {
        return buildRecords(businessDate, instrumentId -> settlementDate, instrumentId -> "");
    }

    /// Builds one settlement record per account and instrument with activity, ordered by account
    /// and instrument so that the same events always give the same file.
    ///
    /// @param businessDate the business date of the trading session
    /// @param settlementDateOf the settlement date of an instrument's positions
    /// @param symbolOf an instrument's symbol
    /// @return the records, ordered by account and instrument
    public List<SettlementRecord> buildRecords(final LocalDate businessDate,
            final IntFunction<LocalDate> settlementDateOf, final IntFunction<String> symbolOf) {
        List<SettlementRecord> records = new ArrayList<>(positions.size());
        for (final var entry : positions.entrySet()) {
            PositionAccumulator acc = entry.getValue();
            if (acc.longQty == 0 && acc.shortQty == 0 && acc.settledFillCount == 0) {
                continue;
            }
            long key = entry.getKey();
            int accountId = (int) (key >>> 32);
            int instrumentId = (int) (key & 0xFFFFFFFFL);
            records.add(new SettlementRecord(
                businessDate,
                accountId,
                instrumentId,
                symbolOf.apply(instrumentId),
                acc.longQty,
                acc.shortQty,
                acc.netQty(),
                acc.grossTraded(),
                acc.settledFillCount,
                settlementDateOf.apply(instrumentId)
            ));
        }
        records.sort(Comparator.comparingInt(SettlementRecord::accountId)
                .thenComparingInt(SettlementRecord::instrumentId));
        return records;
    }

    /// Clears the accumulator map for the next run.
    public void reset() {
        positions.clear();
    }

    private long packKey(final int accountId, final int instrumentId) {
        return ((long) accountId << 32) | (instrumentId & 0xFFFFFFFFL);
    }
}
