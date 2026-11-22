/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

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

import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 031 Phase 3 — unit coverage for `ConfigAuditProjector`.
/// Uses H2 + a temp Chronicle Queue to verify that broadcast records
/// surface as rows in the `market_config_audit` table.
@Tag("unit")
class ConfigAuditProjectorTest {

    @Test
    @DisplayName("drain inserts one row per entry")
    void drainInsertsOneRowPerEntry(final @TempDir Path dir) throws Exception {
        JdbcDataSource ds = newDataSource();
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            writer.publish(encodeSingle("risk.max-order-notional", 42L),
                    0, encodeSingle("risk.max-order-notional", 42L).length);
            byte[] batch = encodeBatch("risk.max-daily-qty", 100L,
                    "risk.max-order-notional", 200L);
            writer.publish(batch, 0, batch.length);

            ConfigAuditProjector projector = new ConfigAuditProjector(
                    reader, ds, "test-projector", 10_000L);
            int drained = projector.drainNow();

            assertThat(drained).isEqualTo(2);
            assertThat(rowCount(ds)).isEqualTo(3);
            assertThat(values(ds, "risk.max-order-notional"))
                    .containsExactly("42", "200");
            assertThat(values(ds, "risk.max-daily-qty"))
                    .containsExactly("100");
        }
    }

    @Test
    @DisplayName("drain empty channel writes nothing")
    void drainEmptyChannelWritesNothing(final @TempDir Path dir) throws Exception {
        JdbcDataSource ds = newDataSource();
        try (AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {
            ConfigAuditProjector projector = new ConfigAuditProjector(
                    reader, ds, "t", 10_000L);
            assertThat(projector.drainNow()).isZero();
            assertThat(rowCount(ds)).isZero();
        }
    }

    @Test
    @DisplayName("drain absent entry inserts null value")
    void drainAbsentEntryInsertsNullValue(final @TempDir Path dir) throws Exception {
        JdbcDataSource ds = newDataSource();
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
            int len = AdminBroadcastFrame.encode(scratch,
                    (byte) 0x42, 99L, 1_000_000_000L,
                    "alice", List.of("VENUE_OPERATOR"), "reset key",
                    List.of(new AdminBroadcastFrame.Entry(
                            "risk.max-daily-qty",
                            AdminBroadcastFrame.TypeTag.ABSENT,
                            new byte[0])));
            writer.publish(scratch, 0, len);

            ConfigAuditProjector projector = new ConfigAuditProjector(
                    reader, ds, "t", 10_000L);
            projector.drainNow();

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT value_text FROM market_config_audit "
                                 + "WHERE key_name='risk.max-daily-qty'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isNull();
            }
        }
    }

    @Test
    @DisplayName("each value is written as text and a type it does not know is named")
    void eachValueIsWrittenAsTextAndATypeItDoesNotKnowIsNamed() {
        assertThat(ConfigAuditProjector.describeValue(entry(AdminBroadcastFrame.TypeTag.ABSENT, new byte[0])))
                .isNull();
        assertThat(ConfigAuditProjector.describeValue(entry(AdminBroadcastFrame.TypeTag.LONG,
                AdminBroadcastFrame.encodeLong(-5L)))).isEqualTo("-5");
        assertThat(ConfigAuditProjector.describeValue(entry(AdminBroadcastFrame.TypeTag.INTEGER,
                AdminBroadcastFrame.encodeInteger(12)))).isEqualTo("12");
        assertThat(ConfigAuditProjector.describeValue(entry(AdminBroadcastFrame.TypeTag.BOOLEAN,
                AdminBroadcastFrame.encodeBoolean(true)))).isEqualTo("true");
        assertThat(ConfigAuditProjector.describeValue(entry(AdminBroadcastFrame.TypeTag.STRING,
                AdminBroadcastFrame.encodeString("text")))).isEqualTo("text");
        assertThat(ConfigAuditProjector.describeValue(entry(AdminBroadcastFrame.TypeTag.ENUM,
                AdminBroadcastFrame.encodeString("HALTED")))).isEqualTo("HALTED");
        assertThat(ConfigAuditProjector.describeValue(entry(AdminBroadcastFrame.TypeTag.DOUBLE,
                AdminBroadcastFrame.encodeDouble(0.5)))).isEqualTo("<unknown-tag:7>");
    }

    private static AdminBroadcastFrame.Entry entry(final byte tag, final byte[] value) {
        return new AdminBroadcastFrame.Entry("k", tag, value);
    }

    @Test
    @DisplayName("the projector thread writes the records published while it runs")
    void theProjectorThreadWritesTheRecordsPublishedWhileItRuns(final @TempDir Path dir) throws Exception {
        JdbcDataSource ds = newDataSource();
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {
            ConfigAuditProjector projector = new ConfigAuditProjector(reader, ds, "test-projector", 1_000_000L);
            projector.start();
            projector.start();
            try {
                byte[] record = encodeSingle("risk.max-order-notional", 7L);
                writer.publish(record, 0, record.length);
                long deadline = System.nanoTime() + 10_000_000_000L;
                while (rowCount(ds) == 0 && System.nanoTime() < deadline) {
                    java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
                }
                assertThat(values(ds, "risk.max-order-notional")).containsExactly("7");
            } finally {
                projector.stop();
                projector.stop();
            }
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static JdbcDataSource newDataSource() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setUrl("jdbc:h2:mem:auditprojector-" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;NON_KEYWORDS=KEY,VALUE");
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE market_config_audit ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                    + "correlation_id BIGINT NOT NULL, "
                    + "command_type SMALLINT NOT NULL, "
                    + "key_name VARCHAR(255) NOT NULL, "
                    + "type_tag SMALLINT NOT NULL, "
                    + "value_text VARCHAR(1000), "
                    + "principal_name VARCHAR(128), "
                    + "principal_roles VARCHAR(512), "
                    + "reason VARCHAR(512), "
                    + "wall_clock_nanos BIGINT NOT NULL, "
                    + "recorded_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        }
        return ds;
    }

    private static byte[] encodeSingle(final String keyName, final long value) {
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = AdminBroadcastFrame.encode(scratch,
                (byte) 0x41, 1L, 0L,
                "alice", List.of("RISK_ADMIN"), "set",
                List.of(new AdminBroadcastFrame.Entry(
                        keyName,
                        AdminBroadcastFrame.TypeTag.LONG,
                        AdminBroadcastFrame.encodeLong(value))));
        byte[] out = new byte[len];
        System.arraycopy(scratch, 0, out, 0, len);
        return out;
    }

    private static byte[] encodeBatch(final String k1, final long v1, final String k2, final long v2) {
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = AdminBroadcastFrame.encode(scratch,
                (byte) 0x41, 2L, 0L,
                "alice", List.of("RISK_ADMIN"), "batch",
                List.of(
                        new AdminBroadcastFrame.Entry(
                                k1, AdminBroadcastFrame.TypeTag.LONG,
                                AdminBroadcastFrame.encodeLong(v1)),
                        new AdminBroadcastFrame.Entry(
                                k2, AdminBroadcastFrame.TypeTag.LONG,
                                AdminBroadcastFrame.encodeLong(v2))));
        byte[] out = new byte[len];
        System.arraycopy(scratch, 0, out, 0, len);
        return out;
    }

    private static int rowCount(final JdbcDataSource ds) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM market_config_audit")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static List<String> values(final JdbcDataSource ds, final String keyName) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT value_text FROM market_config_audit "
                             + "WHERE key_name='" + keyName + "' ORDER BY id")) {
            java.util.ArrayList<String> out = new java.util.ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }
}
