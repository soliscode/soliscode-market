/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307 (ADR 049): the stores keep records and each durable source's position together; a replay
/// of a JDBC batch writes nothing twice; a file store writes a line per record in its trading date's
/// file and the position after it.
@Tag("integration")
class AuditStoresTest {

    @TempDir
    Path dir;

    private static TradeRecord rfq(final long position) {
        return TradeRecords.ofRfq(AuditFixtures.leg(77L, 3L, 5, 0, 99_000_000_000L, 1_000L), 15, position,
                (i, ms) -> 20_251_103);
    }

    @Test
    @DisplayName("the file store writes each record in its dates file and the position after")
    void theFileStoreWritesEachRecordInItsDatesFileAndThePositionAfter() throws Exception {
        FileAuditStore store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        assertThat(store.position(15)).isEqualTo(-1L);

        store.write(List.of(rfq(4L), rfq(5L)), 15, 5L);
        store.close();

        List<String> lines = Files.readAllLines(dir.resolve("trades-2025-11-03.log"));
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).startsWith("RFQ,2,77,0,3,5,7,0,99,1000,1000,0,").endsWith(",20251103,15,4");
        assertThat(new FileAuditStore(dir, TradeRecordFormatter.Format.CSV).position(15)).isEqualTo(5L);
    }

    @Test
    @DisplayName("the jdbc store writes records and position in one transaction and a replay once")
    void theJdbcStoreWritesRecordsAndPositionInOneTransactionAndAReplayOnce() throws Exception {
        JdbcDataSource ds = database();
        JdbcAuditStore store = new JdbcAuditStore(ds);
        assertThat(store.position(15)).isEqualTo(-1L);

        store.write(List.of(rfq(4L), rfq(5L)), 15, 5L);
        store.write(List.of(rfq(5L)), 15, 5L);

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*), MIN(mechanism), MIN(account_id), MIN(trade_date)"
                     + " FROM market_trade_records")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(2);
            assertThat(rs.getString(2)).isEqualTo("RFQ");
            assertThat(rs.getInt(3)).isEqualTo(5);
            assertThat(rs.getInt(4)).isEqualTo(20_251_103);
        }
        assertThat(store.position(15)).isEqualTo(5L);
    }

    private static JdbcDataSource database() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:audit-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE market_trade_records (shard_id INTEGER, seq_no BIGINT, order_id BIGINT NOT NULL,"
                    + " instrument_id INTEGER NOT NULL, side INTEGER NOT NULL, fill_price DECIMAL(19, 9) NOT NULL,"
                    + " fill_qty BIGINT NOT NULL, cum_qty BIGINT NOT NULL, leaves_qty BIGINT NOT NULL,"
                    + " timestamp_nanos BIGINT NOT NULL, CONSTRAINT uq UNIQUE (shard_id, seq_no))");
            s.execute("CREATE TABLE audit_watermarks (shard_id INTEGER PRIMARY KEY, position BIGINT NOT NULL,"
                    + " updated_at TIMESTAMP NOT NULL)");
            for (final String sql : Files.readString(Path.of("../market-app/src/main/resources/db/migration/"
                    + "V15__audit_trade_record_fields.sql")).split(";")) {
                String statement = sql.lines().filter(l -> !l.startsWith("--")).reduce("", String::concat).trim();
                if (!statement.isEmpty()) {
                    s.execute(statement);
                }
            }
        }
        return ds;
    }

    @Test
    @DisplayName("the jdbc store writes a fed record, which has no position, each time it is given")
    void theJdbcStoreWritesAFedRecordEachTime() throws Exception {
        JdbcDataSource ds = database();
        JdbcAuditStore store = new JdbcAuditStore(ds);

        store.write(List.of(rfq(0L)), -1, 0L);
        store.write(List.of(rfq(0L)), -1, 0L);

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*), COUNT(shard_id), COUNT(seq_no)"
                     + " FROM market_trade_records")) {
            rs.next();
            assertThat(rs.getInt(1)).as("both written").isEqualTo(2);
            assertThat(rs.getInt(2)).as("no source").isZero();
            assertThat(rs.getInt(3)).as("no position").isZero();
        }
        assertThat(store.position(15)).as("no position kept").isEqualTo(-1L);
    }
}
