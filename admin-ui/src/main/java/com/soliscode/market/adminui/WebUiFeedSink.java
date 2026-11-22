/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.adminui;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;

/// The WebUI output of the market event feed (ADR-037 §1, dev mode): maps the core's [FeedSink]
/// calls onto WebUI table records. Each core entity is one table of full rows keyed by the core's
/// row key: upsert → `onRecord`, delete → `onDelete`, clear → `onClear`.
///
/// The sink keeps every entity's current rows, so a new subscriber first receives the current state
/// (one `onRecord` per row) and then live changes, and `snapshot()` can be served from the same
/// state. Replay and live delivery for an entity happen under that entity's lock, so a key is never
/// delivered concurrently and a subscriber can neither miss nor reorder a change that races its
/// subscription.
///
/// Event streams ([#append]) are a Kafka-output concern (trades and admin audit for reporting,
/// ADR-037 §3) and are not carried in dev mode; they are counted and dropped. The sink never
/// back-pressures ([#canAccept] is always true) and has nothing to make durable ([#commit] is
/// always true): the dev mode keeps no checkpoint and cold-starts on each plugin start.
///
/// A listener that throws is logged and skipped for that delivery; it keeps its subscription.
///
/// Thread safety: [FeedSink] methods are called by the feed thread; [#subscribe], [#rows] and
/// [#closeAll] may be called from host threads.
final class WebUiFeedSink implements FeedSink {

    private final Logger logger;
    private final Map<String, EntityTable> tables = new ConcurrentHashMap<>();
    private final AtomicLong droppedEvents = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();

    /// Creates an empty sink.
    ///
    /// @param loggerArg where listener failures are reported
    WebUiFeedSink(final Logger loggerArg) {
        this.logger = loggerArg;
    }

    @Override
    public boolean canAccept() {
        return true;
    }

    @Override
    public void upsert(final String entity, final String key, final FeedRow row) {
        table(entity).upsert(RecordKey.of(key), toFieldMap(row));
    }

    @Override
    public void delete(final String entity, final String key) {
        table(entity).delete(RecordKey.of(key));
    }

    @Override
    public void clear(final String entity) {
        table(entity).clear();
    }

    @Override
    public void append(final String stream, final String key, final FeedRow record) {
        droppedEvents.incrementAndGet();
    }

    @Override
    public boolean commit() {
        return true;
    }

    /// Subscribes `listener` to `entity`: delivers the current rows, then every change until the
    /// returned subscription is closed or the sink is closed.
    ///
    /// @param entity the core entity the table maps to
    /// @param listener the host's listener
    /// @return the subscription; closing it is idempotent
    Subscription subscribe(final String entity, final SubscriptionListener listener) {
        if (closed.get()) {
            throw new IllegalStateException("venue feed sink is closed");
        }
        return table(entity).subscribe(listener);
    }

    /// Returns a copy of the entity's current rows, in first-insertion order.
    ///
    /// @param entity the core entity
    /// @return a copy of the entity's current rows
    Map<RecordKey, FieldMap> rows(final String entity) {
        return table(entity).copy();
    }

    /// Returns the number of event-stream records dropped (not carried in dev mode).
    ///
    /// @return the number of event-stream records dropped
    long droppedEvents() {
        return droppedEvents.get();
    }

    /// Detaches every subscriber; no delivery happens afterwards. Idempotent.
    void closeAll() {
        if (closed.compareAndSet(false, true)) {
            tables.values().forEach(EntityTable::detachAll);
        }
    }

    private EntityTable table(final String entity) {
        return tables.computeIfAbsent(entity, e -> new EntityTable());
    }

    /// Converts a flat [FeedRow] to a WebUI [FieldMap], preserving each value's scalar type.
    ///
    /// @param row the core row
    /// @return the equivalent field map
    static FieldMap toFieldMap(final FeedRow row) {
        FieldMap.Builder fields = FieldMap.builder();
        row.fields().forEach((name, value) -> {
            switch (value) {
                case String s -> fields.string(name, s);
                case Long l -> fields.int64(name, l);
                case Double d -> fields.float64(name, d);
                case Boolean b -> fields.bool(name, b);
                default -> throw new IllegalArgumentException(
                        "field " + name + " has unsupported type " + value.getClass().getName());
            }
        });
        return fields.build();
    }

    /// One entity's rows and subscribers; all access under its own monitor.
    private final class EntityTable {

        private final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        private final List<Registration> registrations = new ArrayList<>();

        synchronized void upsert(final RecordKey key, final FieldMap row) {
            rows.put(key, row);
            for (final Registration r : List.copyOf(registrations)) {
                deliver(r, () -> r.listener.onRecord(key, row));
            }
        }

        synchronized void delete(final RecordKey key) {
            if (rows.remove(key) == null) {
                return;
            }
            for (final Registration r : List.copyOf(registrations)) {
                deliver(r, () -> r.listener.onDelete(key));
            }
        }

        synchronized void clear() {
            rows.clear();
            for (final Registration r : List.copyOf(registrations)) {
                deliver(r, r.listener::onClear);
            }
        }

        synchronized Subscription subscribe(final SubscriptionListener listener) {
            Registration registration = new Registration(this, listener);
            rows.forEach((key, row) -> deliver(registration, () -> listener.onRecord(key, row)));
            registrations.add(registration);
            return registration;
        }

        synchronized Map<RecordKey, FieldMap> copy() {
            return new LinkedHashMap<>(rows);
        }

        synchronized void remove(final Registration registration) {
            registrations.remove(registration);
        }

        synchronized void detachAll() {
            registrations.forEach(r -> r.active.set(false));
            registrations.clear();
        }

        private void deliver(final Registration registration, final Runnable delivery) {
            if (!registration.active.get()) {
                return;
            }
            try {
                delivery.run();
            } catch (final RuntimeException e) {
                logger.log(Level.WARNING, "venue feed listener threw; delivery skipped", e);
            }
        }
    }

    /// One subscriber of one entity.
    private static final class Registration implements Subscription {

        private final EntityTable owner;
        private final SubscriptionListener listener;
        private final AtomicBoolean active = new AtomicBoolean(true);

        Registration(final EntityTable ownerArg, final SubscriptionListener listenerArg) {
            this.owner = ownerArg;
            this.listener = listenerArg;
        }

        @Override
        public void close() {
            if (active.compareAndSet(true, false)) {
                owner.remove(this);
            }
        }
    }
}
