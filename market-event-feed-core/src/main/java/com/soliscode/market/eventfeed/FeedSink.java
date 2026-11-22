/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

/// The feed's output interface (ADR-037 §1). The core emits keyed state rows
/// and event records here; each output maps them onto its own transport —
/// Kafka topics (the `market-event-feed` process, T-0197) or WebUI table
/// records (the venue data-source plugin, T-0198).
///
/// **Entities and streams.** `entity` names a keyed state table (e.g.
/// `instruments`, `book`, `feed-status`) whose rows are replaced whole by
/// [#upsert] and removed by [#delete]. A row must carry its own key column(s)
/// as fields (e.g. the `feed-status` row keyed `feed` has a `feed` field): table
/// consumers such as WebUI require every key column to be present in the row. `stream` names an append-only event
/// stream (e.g. `trades`, `admin-audit`) fed by [#append]. Names are
/// lower-case kebab-case.
///
/// **Back-pressure and durability (ADR-037 rule I-5, §4).** The runtime polls a
/// source only while [#canAccept] is true, so a slow or unavailable output
/// makes the feed lag instead of dropping output. [#commit] reports whether
/// everything emitted so far is durably delivered; the runtime advances its
/// checkpoint only after a successful commit, so a crash re-emits (full rows
/// are idempotent) rather than loses. An output must accept every operation
/// the runtime issues after a `true` from `canAccept()`, up to the output of
/// one source record, and must always accept the single `feed-status` row
/// (it may drop it when full, since the next status supersedes it).
///
/// Thread safety: called from the single feed thread only.
public interface FeedSink {

    /// Entity name of the feed's own status row (ADR-037 §3).
    String FEED_STATUS_ENTITY = "feed-status";

    /// Whether the output can take the output of at least one more source
    /// record. `false` pauses source polling (the feed lags).
    ///
    /// @return `true` if the runtime may poll another source record
    boolean canAccept();

    /// Replaces the whole row for `key` in `entity`.
    ///
    /// @param entity the state entity name
    /// @param key the row key
    /// @param row the full row
    void upsert(String entity, String key, FeedRow row);

    /// Removes the row for `key` in `entity` (a tombstone).
    ///
    /// @param entity the state entity name
    /// @param key the row key
    void delete(String entity, String key);

    /// Removes every row of `entity` (used on resync before a rebuild).
    ///
    /// @param entity the state entity name
    void clear(String entity);

    /// Appends one record to an event stream.
    ///
    /// @param stream the event stream name
    /// @param key the record key (partitioning / ordering key)
    /// @param record the record
    void append(String stream, String key, FeedRow record);

    /// Reports whether all output emitted so far is durably delivered, flushing
    /// if the output buffers. Called periodically by the runtime; a `false`
    /// return leaves the checkpoint where it was.
    ///
    /// @return `true` once everything emitted is durable
    boolean commit();
}
