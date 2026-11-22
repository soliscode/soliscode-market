/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.util.List;
import java.util.Optional;

/// Point-in-time status of the feed (ADR-037 §3 `feed-status`, §2 rule I-5).
/// Published as the single `feed-status` row keyed [#ROW_KEY], and readable
/// from any thread through [FeedRuntime#latestStatus] (the lag-metric hook an
/// output bridges to its metrics registry).
///
/// @param sources per-source status, in registration order
/// @param sinkAccepting whether the output was accepting when sampled
/// @param lastCommitMillis when the output last confirmed durability and the
///        checkpoint advanced (epoch millis; 0 = never)
/// @param projectionErrors projection failures since start (records skipped)
/// @param statusSeq monotonic status sequence number
/// @param timestampMillis when the status was sampled (epoch millis)
public record FeedStatus(List<SourceStatus> sources, boolean sinkAccepting, long lastCommitMillis,
        long projectionErrors, long statusSeq, long timestampMillis) {

    /// Key of the single `feed-status` row.
    public static final String ROW_KEY = "feed";

    /// Key column of the `feed-status` row.
    public static final String ROW_KEY_COLUMN = "feed";

    /// Row schema version of `feed-status`.
    public static final int ROW_VERSION = 1;

    /// Copies `sources` defensively.
    ///
    /// @param sources per-source status
    /// @param sinkAccepting whether the output was accepting
    /// @param lastCommitMillis last successful commit time
    /// @param projectionErrors projection failures since start
    /// @param statusSeq status sequence number
    /// @param timestampMillis sample time
    public FeedStatus {
        sources = List.copyOf(sources);
    }

    /// Returns that source's status, if registered.
    ///
    /// @param name a source name
    /// @return that source's status, if registered
    public Optional<SourceStatus> source(final String name) {
        return sources.stream().filter(s -> s.name().equals(name)).findFirst();
    }

    /// Renders the status as the flat `feed-status` row, keyed and carrying the key column
    /// `feed` = [#ROW_KEY] (rows carry their own key columns, ADR-037 §3). Per-source fields are
    /// prefixed with the camel-cased source name, e.g. `event-log` →
    /// `eventLogOpen`, `eventLogPos`, `eventLogLag`, `eventLogGap`.
    ///
    /// @return the row
    public FeedRow toRow() {
        FeedRow.Builder row = FeedRow.builder(ROW_VERSION, statusSeq, timestampMillis)
                .string(ROW_KEY_COLUMN, ROW_KEY)
                .bool("sinkAccepting", sinkAccepting)
                .int64("lastCommitTs", lastCommitMillis)
                .int64("projectionErrors", projectionErrors);
        for (final SourceStatus s : sources) {
            String prefix = camelCase(s.name());
            row.bool(prefix + "Open", s.open())
                    .int64(prefix + "Pos", s.position())
                    .int64(prefix + "Lag", s.lag())
                    .bool(prefix + "Gap", s.gap());
        }
        return row.build();
    }

    static String camelCase(final String kebab) {
        StringBuilder out = new StringBuilder(kebab.length());
        boolean upper = false;
        for (int i = 0; i < kebab.length(); i++) {
            char c = kebab.charAt(i);
            if (c == '-' || c == '_' || c == '.') {
                upper = true;
            } else if (Character.isLetterOrDigit(c)) {
                out.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return out.toString();
    }
}
