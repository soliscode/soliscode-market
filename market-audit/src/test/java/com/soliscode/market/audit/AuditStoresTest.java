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

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0307 (ADR 049): the stores keep records and each durable source's position together; a replay
/// of a JDBC batch writes nothing twice; a file store writes a line per record in its trading date's
/// file and the position after it.
@Tag("integration")
class AuditStoresTest {

    /// T-0524: the first incarnation of the output records' log, and theirs.
    private static final long LOG = 0x5eedL;
    private static final long INCARNATION = 0x5eedL;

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
        assertThat(lines.get(0)).startsWith("RFQ,2,77,0,3,5,7,0,99,1000,1000,0,").endsWith(",20251103,15,4,0,0,0,0");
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
                    + " timestamp_nanos BIGINT NOT NULL,"
                    + " CONSTRAINT uq_trade_records_shard_seq UNIQUE (shard_id, seq_no))");
            s.execute("CREATE TABLE audit_watermarks (shard_id INTEGER PRIMARY KEY, position BIGINT NOT NULL,"
                    + " updated_at TIMESTAMP NOT NULL)");
            for (final String migration : List.of("V15__audit_trade_record_fields.sql",
                    "V24__audit_output_identity.sql")) {
                for (final String sql : Files.readString(Path.of("../market-app/src/main/resources/db/migration/"
                        + migration)).split(";")) {
                    String statement = sql.lines().filter(l -> !l.startsWith("--")).reduce("", (a, b) -> a + " " + b)
                            .trim();
                    if (!statement.isEmpty()) {
                        s.execute(statement);
                    }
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

    // ---- T-0524 (ADR 063, section 3): records of a matching cluster's output, keyed by identity, with places

    private static OutputPlace place(final int shard, final long command, final int count, final long record) {
        return new OutputPlace(LOG, INCARNATION, shard, command, count, record, 1_000L * record);
    }

    private static TradeRecord fill(final OutputPlace at) {
        MatchingEvent event = AuditFixtures.fill(2, at.recordNumber(), 9L, 5, 0, 99_000_000_000L, 1_000L);
        return java.util.Objects.requireNonNull(TradeRecords.ofOutput(event, at, (i, ms) -> 20_251_103));
    }

    @Test
    @DisplayName("T-0524: the jdbc store keys a shard's records by identity, keeps its place with them, and a "
            + "batch read again writes nothing twice")
    void theJdbcStoreKeysOutputRecordsByIdentityWithThePlace() throws Exception {
        JdbcDataSource ds = database();
        JdbcAuditStore store = new JdbcAuditStore(ds);
        assertThat(store.outputPlace(0, LOG)).isNull();
        // Two records of one command (the two sides of a fill): one command number, counts 1 and 2.
        OutputPlace first = place(0, 7L, 1, 10L);
        OutputPlace second = place(0, 7L, 2, 11L);

        store.writeOutput(List.of(fill(first), fill(second)), List.of(second));
        store.writeOutput(List.of(fill(first), fill(second)), List.of(second)); // read again after a crash
        // The same command number and count in another shard, or in another incarnation, is another record.
        store.writeOutput(List.of(fill(place(1, 7L, 1, 10L))), List.of(place(1, 7L, 1, 10L)));

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*), MIN(log_incarnation), MAX(record_n)"
                     + " FROM market_trade_records")) {
            rs.next();
            assertThat(rs.getInt(1)).as("three records, none twice").isEqualTo(3);
            assertThat(rs.getLong(2)).isEqualTo(INCARNATION);
            assertThat(rs.getInt(3)).isEqualTo(2);
        }
        assertThat(store.outputPlace(0, LOG)).isEqualTo(second);
        assertThat(store.outputPlace(0, LOG + 1)).as("another log has no place").isNull();
        assertThat(store.outputPlace(1, LOG)).isEqualTo(place(1, 7L, 1, 10L));
    }

    @Test
    @DisplayName("T-0524: a jdbc batch whose place cannot be kept writes none of its records")
    void aJdbcBatchWhosePlaceFailsRollsBack() throws Exception {
        JdbcDataSource ds = database();
        JdbcAuditStore store = new JdbcAuditStore(ds);
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE audit_output_places");
        }

        assertThatThrownBy(() -> store.writeOutput(List.of(fill(place(0, 7L, 1, 10L))),
                List.of(place(0, 7L, 1, 10L)))).isInstanceOf(AuditWriteException.class);

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM market_trade_records")) {
            rs.next();
            assertThat(rs.getInt(1)).as("rolled back with the place").isZero();
        }
    }

    @Test
    @DisplayName("T-0524: a file store stopped after a batch's lines and before its places cuts them back at its "
            + "start, and the files equal an uninterrupted run's")
    void aFileStoreStoppedBeforeItsPlacesCutsTheLinesBack() throws Exception {
        Path uninterrupted = dir.resolve("uninterrupted");
        FileAuditStore reference = new FileAuditStore(uninterrupted, TradeRecordFormatter.Format.CSV);
        reference.writeOutput(List.of(fill(place(0, 1L, 1, 1L))), List.of(place(0, 1L, 1, 1L)));
        reference.writeOutput(List.of(fill(place(0, 2L, 1, 2L))), List.of(place(0, 2L, 1, 2L)));

        Path crashed = dir.resolve("crashed");
        FileAuditStore store = new FileAuditStore(crashed, TradeRecordFormatter.Format.CSV);
        store.writeOutput(List.of(fill(place(0, 1L, 1, 1L))), List.of(place(0, 1L, 1, 1L)));
        // The next batch's pending list and lines are on disk, and the process stops before its places.
        String file = FileAuditStore.tradeFileName(20_251_103);
        long before = Files.size(crashed.resolve(file));
        Files.writeString(crashed.resolve(OutputPlacesFile.NAME), Files.readString(crashed.resolve(
                OutputPlacesFile.NAME)) + "pending " + before + " " + file + "\n");
        Files.writeString(crashed.resolve(file), "a line the next start must cut back\n",
                java.nio.file.StandardOpenOption.APPEND);

        FileAuditStore restarted = new FileAuditStore(crashed, TradeRecordFormatter.Format.CSV);
        assertThat(restarted.outputPlace(0, LOG)).as("the old place").isEqualTo(place(0, 1L, 1, 1L));
        restarted.writeOutput(List.of(fill(place(0, 2L, 1, 2L))), List.of(place(0, 2L, 1, 2L)));

        assertThat(Files.readAllLines(crashed.resolve(file)))
                .isEqualTo(Files.readAllLines(uninterrupted.resolve(file)));
        assertThat(Files.readString(crashed.resolve(OutputPlacesFile.NAME))).doesNotContain("pending");
    }

    @Test
    @DisplayName("T-0524: a file store stopped after a batch's places reads on from them, and cuts nothing")
    void aFileStoreStoppedAfterItsPlacesReadsOn() throws Exception {
        FileAuditStore store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        store.writeOutput(List.of(fill(place(0, 1L, 1, 1L)), fill(place(0, 1L, 2, 2L))),
                List.of(place(0, 1L, 2, 2L)));

        FileAuditStore restarted = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        assertThat(restarted.outputPlace(0, LOG)).isEqualTo(place(0, 1L, 2, 2L));
        List<String> lines = Files.readAllLines(dir.resolve(FileAuditStore.tradeFileName(20_251_103)));
        assertThat(lines).hasSize(2);
        assertThat(lines.get(1)).endsWith(",0,1," + Long.toHexString(INCARNATION) + ",2,2,2000");
    }

    @Test
    @DisplayName("T-0524: an RFQ batch written after a restart is not cut by the output's recovery: the unfinished "
            + "output batch is cut back first")
    void anRfqBatchAfterARestartSurvivesTheOutputsRecovery() throws Exception {
        FileAuditStore store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        store.writeOutput(List.of(fill(place(0, 1L, 1, 1L))), List.of(place(0, 1L, 1, 1L)));
        String file = FileAuditStore.tradeFileName(20_251_103);
        long before = Files.size(dir.resolve(file));
        Files.writeString(dir.resolve(OutputPlacesFile.NAME), Files.readString(dir.resolve(OutputPlacesFile.NAME))
                + "pending " + before + " " + file + "\n");
        Files.writeString(dir.resolve(file), "an unfinished output line\n", java.nio.file.StandardOpenOption.APPEND);

        FileAuditStore restarted = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        restarted.write(List.of(rfq(4L)), 15, 4L); // RFQ's source reads at once, before the output's reader
        restarted.writeOutput(List.of(fill(place(0, 2L, 1, 2L))), List.of(place(0, 2L, 1, 2L)));
        restarted.close();

        List<String> lines = Files.readAllLines(dir.resolve(file));
        assertThat(lines).hasSize(3).noneMatch(line -> line.startsWith("an unfinished"));
        assertThat(lines.get(1)).as("the RFQ line kept").startsWith("RFQ,");
        assertThat(lines.get(2)).endsWith(",0,2," + Long.toHexString(INCARNATION) + ",1,2,2000");
    }

    @Test
    @DisplayName("T-0524: after a write whose places were not saved, the state is read again and the batch cut back")
    void aFailedCommitIsCutBack() throws Exception {
        OutputPlacesFile state = new OutputPlacesFile(dir);
        state.commit(List.of(place(0, 1L, 1, 1L)));
        Files.writeString(dir.resolve("trades.log"), "kept\n");
        state.begin(List.of("trades.log"));
        Files.writeString(dir.resolve("trades.log"), "appended\n", java.nio.file.StandardOpenOption.APPEND);
        // The places of the batch changed in memory and their save failed: the disk still has the pending list.
        state.commit(List.of(place(0, 2L, 1, 2L)));
        Files.writeString(dir.resolve(OutputPlacesFile.NAME), "place 0 5eed 5eed 1 1 1 1000\npending 5 trades.log\n");

        state.forget();
        assertThat(state.place(0, LOG)).as("read again: the old place").isEqualTo(place(0, 1L, 1, 1L));
        assertThat(Files.readAllLines(dir.resolve("trades.log"))).containsExactly("kept");
    }
}
