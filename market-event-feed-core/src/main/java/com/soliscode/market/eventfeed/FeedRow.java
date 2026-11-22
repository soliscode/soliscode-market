/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

/// One flat, immutable row emitted by the feed (ADR-037 §3 record rules).
///
/// Every row carries the three envelope fields [#VERSION] (schema version),
/// [#SOURCE_SEQ] (the source queue index / sequence the row was derived from)
/// and [#TIMESTAMP] (source timestamp, epoch millis), followed by the entity's
/// own fields in insertion order. Values are restricted to `String`, `Long`,
/// `Double` and `Boolean`: the scalar types both outputs carry losslessly (the
/// WebUI `KafkaConsumerPlugin` maps flat JSON to exactly these). Nested
/// structures are not representable by design; multi-valued data is flattened
/// into numbered columns (e.g. `bid1Px`, `bid1Qty`).
///
/// Thread safety: immutable.
public final class FeedRow {

    /// Envelope field: row schema version.
    public static final String VERSION = "v";
    /// Envelope field: source sequence (queue index) the row derives from.
    public static final String SOURCE_SEQ = "srcSeq";
    /// Envelope field: source timestamp, epoch millis.
    public static final String TIMESTAMP = "ts";

    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9]*");

    private final Map<String, Object> fields;

    private FeedRow(final Map<String, Object> fieldsArg) {
        this.fields = Collections.unmodifiableMap(fieldsArg);
    }

    /// Starts a row with its envelope fields.
    ///
    /// @param schemaVersion the entity's row schema version (≥ 1)
    /// @param srcSeq the source sequence / queue index the row derives from
    /// @param timestampMillis the source timestamp, epoch millis
    /// @return a builder
    public static Builder builder(final int schemaVersion, final long srcSeq, final long timestampMillis) {
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1: " + schemaVersion);
        }
        return new Builder(schemaVersion, srcSeq, timestampMillis);
    }

    /// Returns all fields, envelope first, in insertion order (unmodifiable).
    ///
    /// @return all fields, envelope first, in insertion order (unmodifiable)
    public Map<String, Object> fields() {
        return fields;
    }

    /// Returns the schema version envelope field.
    ///
    /// @return the schema version envelope field
    public int version() {
        return envelope(VERSION).intValue();
    }

    /// Returns the source sequence envelope field.
    ///
    /// @return the source sequence envelope field
    public long srcSeq() {
        return envelope(SOURCE_SEQ);
    }

    /// Returns the source timestamp envelope field (epoch millis).
    ///
    /// @return the source timestamp envelope field (epoch millis)
    public long timestampMillis() {
        return envelope(TIMESTAMP);
    }

    // The builder puts the three envelope fields first, so each is always present.
    private Long envelope(final String name) {
        return (Long) Objects.requireNonNull(fields.get(name), name);
    }

    @Override
    public boolean equals(final @Nullable Object o) {
        return o instanceof FeedRow other && fields.equals(other.fields);
    }

    @Override
    public int hashCode() {
        return fields.hashCode();
    }

    @Override
    public String toString() {
        return "FeedRow" + fields;
    }

    /// Builds a [FeedRow]. Field names must match `[A-Za-z][A-Za-z0-9]*`,
    /// must be unique, and must not reuse an envelope name.
    ///
    /// Thread safety: NOT thread-safe; build on one thread.
    public static final class Builder {

        private final Map<String, Object> fields = new LinkedHashMap<>();

        private Builder(final int schemaVersion, final long srcSeq, final long timestampMillis) {
            fields.put(VERSION, (long) schemaVersion);
            fields.put(SOURCE_SEQ, srcSeq);
            fields.put(TIMESTAMP, timestampMillis);
        }

        /// Adds a string field; a `null` value omits the field.
        ///
        /// @param name field name
        /// @param value field value, or `null` to omit
        /// @return this builder
        public Builder string(final String name, final @Nullable String value) {
            return value == null ? checkName(name) : put(name, value);
        }

        /// Adds a 64-bit integer field.
        ///
        /// @param name field name
        /// @param value field value
        /// @return this builder
        public Builder int64(final String name, final long value) {
            return put(name, value);
        }

        /// Adds a double-precision field. Must be finite.
        ///
        /// @param name field name
        /// @param value field value
        /// @return this builder
        public Builder float64(final String name, final double value) {
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException("field '" + name + "' is not finite: " + value);
            }
            return put(name, value);
        }

        /// Adds a boolean field.
        ///
        /// @param name field name
        /// @param value field value
        /// @return this builder
        public Builder bool(final String name, final boolean value) {
            return put(name, value);
        }

        /// Returns the immutable row.
        ///
        /// @return the immutable row
        public FeedRow build() {
            return new FeedRow(new LinkedHashMap<>(fields));
        }

        private Builder put(final String name, final Object value) {
            checkName(name);
            if (fields.containsKey(name)) {
                throw new IllegalArgumentException("duplicate or reserved field name: " + name);
            }
            fields.put(name, Objects.requireNonNull(value, name));
            return this;
        }

        private Builder checkName(final @Nullable String name) {
            if (name == null || !FIELD_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("invalid field name: " + name);
            }
            return this;
        }
    }
}
