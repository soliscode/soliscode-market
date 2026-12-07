/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.LocalDate;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import com.soliscode.market.api.DayClose;
import com.soliscode.market.eod.EodCutLocator;

/// Finds where a business date ends among the settlement records ([SettlementRecords]), waiting for it
/// to arrive: the end-of-day run has just sent the close, and its records come back through the matching
/// layer after every command before it.
///
/// T-0523 (ADR 061, section 6): a cut record ends a range of dates ([SettlementRecordReader#covers]): a
/// shard's close every date it had not closed up to its own, an RFQ marker every date up to its own. A
/// date ends at the last of each shard's first cut that ends it (each record names its shard), and never
/// before the previous date's cut: a date that every shard's range covers takes that same position (its
/// events run from the cut to the same cut: none), so the first date of a range has the trades and the
/// others are empty, whatever ranges the shards' records have.
///
/// With several matching shards (Topology D's clusters, `market.transport.matching-channel.cluster.shards`)
/// each emits its own record; the date ends at the last of them. A shard's events between its own
/// record and the last shard's are then the date's too, which moves a few milliseconds of trading
/// on that shard into the date it ends: each fill is still in exactly one date. (Settlement from each
/// shard's output on its own is T-0599.)
///
/// Thread safety: called by the end-of-day run, which serialises its runs.
final class SettlementCuts implements EodCutLocator {

    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    private final SettlementRecords records;
    private final int shards;
    private final Duration timeout;
    /// T-0523: each shard's cuts read and not yet past, `{position, from, to}` in the order read (the in-memory
    /// capture lets go of what a settled date read, so they are kept here; a new locator starts from the
    /// previous date's cut).
    private final java.util.ArrayDeque<long[]>[] read;
    /// The position of the last cut kept.
    private long scanned = -1L;

    /// Creates the locator.
    ///
    /// @param recordsArg the settlement records
    /// @param shardsArg how many matching shards each emit a marker
    /// @param timeoutArg how long to wait for the markers
    SettlementCuts(final SettlementRecords recordsArg, final int shardsArg, final Duration timeoutArg) {
        this.records = recordsArg;
        this.shards = Math.max(1, shardsArg);
        this.timeout = timeoutArg;
        this.read = newLists(shards);
    }

    @SuppressWarnings("unchecked")
    private static java.util.ArrayDeque<long[]>[] newLists(final int count) {
        java.util.ArrayDeque<long[]>[] lists = new java.util.ArrayDeque[count];
        for (int i = 0; i < count; i++) {
            lists[i] = new java.util.ArrayDeque<>();
        }
        return lists;
    }

    /// Forgets every cut read: the test reset starts the records again from position 1 (review of T-0523).
    synchronized void reset() {
        for (final java.util.ArrayDeque<long[]> cuts : read) {
            cuts.clear();
        }
        scanned = -1L;
    }

    @Override
    public synchronized long awaitCut(final LocalDate businessDate, final long after) {
        long date = DayClose.toNumber(businessDate);
        long deadline = System.nanoTime() + timeout.toNanos();
        long from = after;
        if (after > 0L) {
            seedAt(after); // a new locator (a restart): the previous date's cut, while the records hold it
        }
        while (true) {
            long cut = cutIfCovered(date, after);
            if (cut >= 0L) {
                return cut;
            }
            try (SettlementRecordReader reader = records.openAfter(from)) {
                while (reader.next()) {
                    from = reader.position();
                    if (reader.kind() == SettlementRecordReader.CUT) {
                        keep(reader);
                        cut = cutIfCovered(date, after);
                        if (cut >= 0L) {
                            return cut;
                        }
                    }
                }
            }
            if (System.nanoTime() - deadline >= 0) {
                return -1L;
            }
            LockSupport.parkNanos(POLL_NANOS);
        }
    }

    /// Reads the record at `position`, the previous date's cut, for its shard if that shard has none yet.
    private void seedAt(final long position) {
        try (SettlementRecordReader reader = records.openAfter(position - 1L)) {
            if (reader.next() && reader.position() == position && reader.kind() == SettlementRecordReader.CUT
                    && read[Math.floorMod(reader.instrumentId(), shards)].isEmpty()) {
                keep(reader);
            }
        }
    }

    /// Keeps a cut in its shard's list, in the order read: every one, since a shard's cut of a later date can
    /// be read while an earlier date waits for another shard (Codex's branch review).
    private void keep(final SettlementRecordReader reader) {
        if (reader.position() <= scanned) {
            return; // read already (a retried lookup scans again from the previous date's cut)
        }
        scanned = reader.position();
        read[Math.floorMod(reader.instrumentId(), shards)]
                .add(new long[] {reader.position(), reader.quantity(), reader.price()});
    }

    /// The date's cut once each shard has a cut that ends it: the last of each shard's first such cut, and
    /// never before the previous date's cut (so a date that every shard's range covers is empty); -1
    /// otherwise. Cuts that end only earlier dates are let go of.
    private long cutIfCovered(final long date, final long after) {
        long cut = after;
        for (int shard = 0; shard < shards; shard++) {
            java.util.ArrayDeque<long[]> cuts = read[shard];
            while (!cuts.isEmpty() && cuts.peekFirst()[2] < date) {
                cuts.pollFirst();
            }
            long[] covering = null;
            for (final long[] each : cuts) {
                if (SettlementRecordReader.covers(each[1], each[2], date)) {
                    covering = each;
                    break;
                }
            }
            if (covering == null) {
                return -1L;
            }
            cut = Math.max(cut, covering[0]);
        }
        return cut;
    }
}
