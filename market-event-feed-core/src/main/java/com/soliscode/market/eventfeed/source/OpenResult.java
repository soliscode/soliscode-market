/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.source;

/// Outcome of [FeedSource#tryOpen].
public enum OpenResult {

    /// The venue queue does not exist yet (the venue has not started or has
    /// not written it). Nothing was created; the runtime retries later
    /// (ADR-037 rule I-2).
    NOT_PRESENT,

    /// Opened and positioned just after the checkpointed index.
    RESUMED,

    /// Opened with no checkpoint; reading from the first retained record.
    COLD_START,

    /// Opened, but the checkpointed index no longer exists (its roll cycle was
    /// removed, or the queue was recreated). Reading restarts from the first
    /// retained record and the gap is surfaced on `feed-status` (ADR-037
    /// rule I-3, §4).
    GAP
}
