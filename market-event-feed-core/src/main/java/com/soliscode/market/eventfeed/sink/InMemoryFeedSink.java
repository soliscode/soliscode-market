/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.sink;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;

/// A [FeedSink] that keeps current state and event streams in memory. It is
/// the reference sink for projection tests (#189–#191) and output contract
/// tests: it applies exactly the state semantics both real outputs must
/// honour (full-row replace on upsert, removal on delete, per-entity clear,
/// append-only streams).
///
/// Back-pressure and durability are controllable, so tests can exercise the
/// runtime's I-5 behaviour: [#setAccepting] drives [#canAccept] and
/// [#setCommitSucceeds] drives [#commit]. Operations issued while "not
/// accepting" are still applied — the runtime only polls sources while
/// accepting, and the `feed-status` row is always taken.
///
/// Thread safety: all methods are synchronized, so a test thread may inspect
/// the sink while a feed thread writes to it.
public final class InMemoryFeedSink implements FeedSink {

    private final Map<String, Map<String, FeedRow>> state = new LinkedHashMap<>();
    private final Map<String, List<Event>> streams = new LinkedHashMap<>();
    private boolean accepting = true;
    private boolean commitSucceeds = true;
    private long commits;
    private long operations;

    /// Creates an empty sink that accepts output and commits successfully.
    public InMemoryFeedSink() {
    }

    @Override
    public synchronized boolean canAccept() {
        return accepting;
    }

    @Override
    public synchronized void upsert(final String entity, final String key, final FeedRow row) {
        state.computeIfAbsent(entity, e -> new LinkedHashMap<>()).put(key, row);
        operations++;
    }

    @Override
    public synchronized void delete(final String entity, final String key) {
        Map<String, FeedRow> rows = state.get(entity);
        if (rows != null) {
            rows.remove(key);
        }
        operations++;
    }

    @Override
    public synchronized void clear(final String entity) {
        state.remove(entity);
        operations++;
    }

    @Override
    public synchronized void append(final String stream, final String key, final FeedRow record) {
        streams.computeIfAbsent(stream, s -> new ArrayList<>()).add(new Event(key, record));
        operations++;
    }

    @Override
    public synchronized boolean commit() {
        if (commitSucceeds) {
            commits++;
        }
        return commitSucceeds;
    }

    /// Controls whether the sink reports capacity.
    ///
    /// @param accept whether [#canAccept] reports capacity
    public synchronized void setAccepting(final boolean accept) {
        this.accepting = accept;
    }

    /// Controls whether commits report durability.
    ///
    /// @param succeed whether [#commit] reports durability
    public synchronized void setCommitSucceeds(final boolean succeed) {
        this.commitSucceeds = succeed;
    }

    /// Returns a copy of the entity's rows by key, in first-insertion order.
    ///
    /// @param entity a state entity
    /// @return a copy of the entity's rows by key, in first-insertion order
    public synchronized Map<String, FeedRow> rows(final String entity) {
        return new LinkedHashMap<>(state.getOrDefault(entity, Map.of()));
    }

    /// Returns the current row, if present.
    ///
    /// @param entity a state entity
    /// @param key a row key
    /// @return the current row, if present
    public synchronized Optional<FeedRow> row(final String entity, final String key) {
        return Optional.ofNullable(state.getOrDefault(entity, Map.of()).get(key));
    }

    /// Returns a copy of the stream's records, in append order.
    ///
    /// @param stream an event stream
    /// @return a copy of the stream's records, in append order
    public synchronized List<Event> events(final String stream) {
        return List.copyOf(streams.getOrDefault(stream, List.of()));
    }

    /// Returns successful commits so far.
    ///
    /// @return successful commits so far
    public synchronized long commits() {
        return commits;
    }

    /// Returns operations applied so far (upsert, delete, clear, append).
    ///
    /// @return operations applied so far (upsert, delete, clear, append)
    public synchronized long operations() {
        return operations;
    }

    /// One appended event-stream record.
    ///
    /// @param key the record key
    /// @param record the record
    public record Event(String key, FeedRow record) {
    }
}
