/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import com.soliscode.market.eventfeed.source.VenueSources;

/// Where a Topology B venue keeps the queues the feed reads (ADR-037 §1). The
/// book-changed log is not configured separately: the venue writes it under
/// `<eventLogDir>/book-changed`. T-0617 (ADR 067, section 8): RFQ's events are not among them: the feed reads
/// RFQ's recorded output.
///
/// @param commandLogDir the venue's `market.persistence.command-log-path`
/// @param eventLogDir the venue's `market.persistence.event-log-path`
/// @param adminBroadcastDir the venue's admin broadcast queue directory
public record VenuePaths(Path commandLogDir, Path eventLogDir, Path adminBroadcastDir) {

    /// Validates that every path is present.
    ///
    /// @param commandLogDir the command-log directory
    /// @param eventLogDir the event-log directory
    /// @param adminBroadcastDir the admin broadcast directory
    public VenuePaths {
        Objects.requireNonNull(commandLogDir, "commandLogDir");
        Objects.requireNonNull(eventLogDir, "eventLogDir");
        Objects.requireNonNull(adminBroadcastDir, "adminBroadcastDir");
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
        return List.of(commandLogDir, eventLogDir, bookChangedDir(), adminBroadcastDir);
    }
}
