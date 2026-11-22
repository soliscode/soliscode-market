/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;

/// T-0296: an insert-or-update of one row that runs on every database the venue supports (H2 and
/// PostgreSQL). H2's `MERGE … KEY(…)` is not PostgreSQL, and PostgreSQL's
/// `INSERT … ON CONFLICT … DO UPDATE` is not H2, so the row is updated by its key and inserted
/// when no row was updated.
///
/// The update-then-insert pair is not atomic against a concurrent writer of the same row. Each
/// JDBC writer writes from one thread, and a table has one writer, so none occurs; were one to,
/// the insert would fail on the key and the writer would log it.
///
/// Build one per table with [#table] and its columns, then call [#write] per row.
public final class JdbcUpsert {

    private final String table;
    private final List<String> keys;
    private final List<String> columns;
    private final String updateSql;
    private final String insertSql;

    private JdbcUpsert(final String tableArg, final List<String> keysArg, final List<String> columnsArg) {
        this.table = tableArg;
        this.keys = List.copyOf(keysArg);
        this.columns = List.copyOf(columnsArg);
        List<String> nonKeys = columns.stream().filter(c -> !keys.contains(c)).toList();
        this.updateSql = "UPDATE " + table + " SET "
                + nonKeys.stream().map(c -> c + " = ?").collect(Collectors.joining(", "))
                + " WHERE " + keys.stream().map(k -> k + " = ?").collect(Collectors.joining(" AND "));
        this.insertSql = "INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES ("
                + columns.stream().map(c -> "?").collect(Collectors.joining(", ")) + ")";
    }

    /// An upsert into `table`, whose row is identified by `keys`.
    ///
    /// @param table   the table
    /// @param keys    the key columns (at least one, and among `columns`)
    /// @param columns every column written, keys included, in the order [#write] takes values
    /// @return the upsert
    public static JdbcUpsert table(final String table, final List<String> keys, final List<String> columns) {
        if (keys.isEmpty() || !columns.containsAll(keys) || columns.size() == keys.size()) {
            throw new IllegalArgumentException("an upsert needs keys among its columns and other columns: "
                    + table);
        }
        return new JdbcUpsert(table, keys, columns);
    }

    /// The columns written, in [#write] order.
    ///
    /// @return the columns
    public List<String> columns() {
        return columns;
    }

    /// Writes one row: updates it by its key, and inserts it if no row was updated.
    ///
    /// @param conn   the connection
    /// @param values one value per column, in [#columns] order
    /// @throws SQLException if the database refuses the row
    public void write(final Connection conn, final List<Value> values) throws SQLException {
        if (values.size() != columns.size()) {
            throw new IllegalArgumentException(table + " takes " + columns.size() + " values, got "
                    + values.size());
        }
        List<Value> updateOrder = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            if (!keys.contains(columns.get(i))) {
                updateOrder.add(values.get(i));
            }
        }
        for (final String key : keys) {
            updateOrder.add(values.get(columns.indexOf(key)));
        }
        int updated;
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            bind(ps, updateOrder);
            updated = ps.executeUpdate();
        }
        if (updated == 0) {
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                bind(ps, values);
                ps.executeUpdate();
            }
        }
    }

    private static void bind(final PreparedStatement ps, final List<Value> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            Value v = values.get(i);
            if (v.value() == null) {
                ps.setNull(i + 1, v.sqlType());
            } else {
                ps.setObject(i + 1, v.value(), v.sqlType());
            }
        }
    }

    /// A column value with its SQL type (a [Types] constant), so that a `null` binds
    /// as the column's type, which PostgreSQL requires.
    ///
    /// @param value   the value, or `null` for SQL NULL
    /// @param sqlType its [Types] type
    public record Value(@Nullable Object value, int sqlType) {

        /// A `VARCHAR` value.
        ///
        /// @param v the string, or `null`
        /// @return the value
        public static Value text(final @Nullable String v) {
            return new Value(v, Types.VARCHAR);
        }

        /// A `BIGINT` value.
        ///
        /// @param v the number, or `null`
        /// @return the value
        public static Value bigint(final @Nullable Long v) {
            return new Value(v, Types.BIGINT);
        }

        /// An `INTEGER` value.
        ///
        /// @param v the number, or `null`
        /// @return the value
        public static Value integer(final @Nullable Integer v) {
            return new Value(v, Types.INTEGER);
        }

        /// A `BOOLEAN` value.
        ///
        /// @param v the flag
        /// @return the value
        public static Value bool(final boolean v) {
            return new Value(v, Types.BOOLEAN);
        }

        /// A nullable flag (T-0312): SQL NULL when absent.
        ///
        /// @param v the flag, or `null`
        /// @return the value
        public static Value flag(final @Nullable Boolean v) {
            return new Value(v, Types.BOOLEAN);
        }
    }
}
