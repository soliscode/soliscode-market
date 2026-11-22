/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.eventfeed.source.VenueSources;

/// Where a Topology B venue keeps the queues the feed reads (ADR-037 §1). The
/// book-changed log is not configured separately: the venue writes it under
/// `<eventLogDir>/book-changed`.
///
/// @param commandLogDir the venue's `market.persistence.command-log-path`
/// @param eventLogDir the venue's `market.persistence.event-log-path`
/// @param adminBroadcastDir the venue's admin broadcast queue directory
/// @param rfqEventLogDir T-0307: the venue's RFQ event journal, or `null` for a feed that does not read
///        it; the venue keeps it at [#defaultRfqEventLogDir]
public record VenuePaths(Path commandLogDir, Path eventLogDir, Path adminBroadcastDir,
        @Nullable Path rfqEventLogDir) {

    /// Suffix of the event-log directory's sibling holding the venue's RFQ stores (`RfqStores` in
    /// `market-app`).
    public static final String RFQ_STORES_SUFFIX = "-rfq";
    /// Sub-directory of the RFQ stores directory holding the RFQ event journal.
    public static final String RFQ_EVENTS_SUBDIR = "events";

    /// Validates that every required path is present.
    ///
    /// @param commandLogDir the command-log directory
    /// @param eventLogDir the event-log directory
    /// @param adminBroadcastDir the admin broadcast directory
    /// @param rfqEventLogDir the RFQ event journal directory, or `null`
    public VenuePaths {
        Objects.requireNonNull(commandLogDir, "commandLogDir");
        Objects.requireNonNull(eventLogDir, "eventLogDir");
        Objects.requireNonNull(adminBroadcastDir, "adminBroadcastDir");
    }

    /// The venue's paths with the RFQ event journal where the venue keeps it,
    /// [#defaultRfqEventLogDir] of `eventLogDir`.
    ///
    /// @param commandLog the command-log directory
    /// @param eventLog the event-log directory
    /// @param adminBroadcast the admin broadcast directory
    public VenuePaths(final Path commandLog, final Path eventLog, final Path adminBroadcast) {
        this(commandLog, eventLog, adminBroadcast, defaultRfqEventLogDir(eventLog));
    }

    /// T-0307: where the venue keeps its RFQ event journal: `<eventLogDir>-rfq/events`.
    ///
    /// @param eventLogDir the venue's event-log directory
    /// @return the RFQ event journal's directory
    public static Path defaultRfqEventLogDir(final Path eventLogDir) {
        return Path.of(eventLogDir + RFQ_STORES_SUFFIX).resolve(RFQ_EVENTS_SUBDIR);
    }

    /// Returns the book-changed log directory derived from the event-log directory.
    ///
    /// @return the book-changed log directory derived from the event-log directory
    public Path bookChangedDir() {
        return eventLogDir.resolve(VenueSources.BOOK_CHANGED_SUBDIR);
    }

    /// Returns every venue directory the feed reads, e.g. to keep a checkpoint file out of them (rule I-2).
    ///
    /// @return every venue directory the feed reads
    public List<Path> all() {
        List<Path> dirs = new ArrayList<>(List.of(commandLogDir, eventLogDir, bookChangedDir(), adminBroadcastDir));
        if (rfqEventLogDir != null) {
            dirs.add(rfqEventLogDir);
        }
        return List.copyOf(dirs);
    }
}
