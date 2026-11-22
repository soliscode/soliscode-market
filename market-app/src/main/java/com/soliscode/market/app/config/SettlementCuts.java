/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.LocalDate;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import com.soliscode.market.eod.EodCutLocator;

/// T-0247 (Feature 029 Rule EOD-2): finds a business date's `EOD_CUT` marker among the settlement
/// records ([SettlementRecords]), waiting for it to arrive: the end-of-day run has just sent the
/// command, and the marker comes back through the matching layer after every command before it.
///
/// With several matching shards (Topology D's clusters, `market.transport.matching-channel.cluster.shards`)
/// each emits its own marker; the date ends at the last of them. A shard's events between its own
/// marker and the last shard's are then the date's too, which moves a few milliseconds of trading
/// on that shard into the date it ends: each fill is still in exactly one date.
///
/// A marker of the date that is not the first after the date's start is one a run sent again after
/// a restart; the first ones are the date's end.
///
/// Thread safety: called by the end-of-day run, which serialises its runs.
final class SettlementCuts implements EodCutLocator {

    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    private final SettlementRecords records;
    private final int shards;
    private final Duration timeout;

    /// Creates the locator.
    ///
    /// @param recordsArg the settlement records
    /// @param shardsArg how many matching shards each emit a marker
    /// @param timeoutArg how long to wait for the markers
    SettlementCuts(final SettlementRecords recordsArg, final int shardsArg, final Duration timeoutArg) {
        this.records = recordsArg;
        this.shards = Math.max(1, shardsArg);
        this.timeout = timeoutArg;
    }

    @Override
    public long awaitCut(final LocalDate businessDate, final long after) {
        long date = businessDate.getYear() * 10_000L + businessDate.getMonthValue() * 100L
                + businessDate.getDayOfMonth();
        long deadline = System.nanoTime() + timeout.toNanos();
        long from = after;
        int seen = 0;
        while (true) {
            try (SettlementRecordReader reader = records.openAfter(from)) {
                while (reader.next()) {
                    from = reader.position();
                    if (reader.kind() == SettlementRecordReader.CUT && reader.price() == date && ++seen == shards) {
                        return from;
                    }
                }
            }
            if (System.nanoTime() - deadline >= 0) {
                return -1L;
            }
            LockSupport.parkNanos(POLL_NANOS);
        }
    }
}
