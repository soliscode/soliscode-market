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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqBestExecutionRecords;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqClientIds;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0309 (RQ-9, Feature 011 design "Kept in audit", "Exported through the admin API"): best-execution
/// records from RFQ's output (T-0617, keyed by their record's identity) and the feed, with their client ids and
/// trading date; the file and JDBC
/// stores write them with their position and once on a replay; the readers return them by RFQ and by
/// date, a repeated line once, an RFQ's complete record over its incomplete one.
@Tag("integration")
class BestExecutionAuditTest {

    private static final TradeDateFunction DATE = (instrument, ms) -> 20_251_103;
    private static final LocalDate DAY = LocalDate.of(2025, 11, 3);
    private static final RfqClientIds IDS = new RfqClientIds() {
        @Override
        public @Nullable String requesterCompId(final long rfqId) {
            return "REQ";
        }

        @Override
        public @Nullable String quoteReqId(final long rfqId) {
            return "QR-" + rfqId;
        }

        @Override
        public @Nullable String compIdOf(final int participantId) {
            return participantId == 41 ? "DLR" : null;
        }

        @Override
        public @Nullable String dealerCompIdOfQuote(final long quoteId) {
            return "DLR";
        }

        @Override
        public @Nullable String dealerQuoteId(final long quoteId) {
            return "dq-" + quoteId;
        }
    };

    @TempDir
    Path dir;

    static RfqBestExecution record(final long venueStart, final long rfqId, final boolean incomplete,
                                   final long endMs) {
        RfqBestExecution.QuoteLine quote = new RfqBestExecution.QuoteLine(7L, 41, 3, 1, 99_000_000_000L,
                101_000_000_000L, 10L, 10L, 0L, 1_000L, 0L, RfqBestExecutionView.END_EXECUTED, 1, 1, 1,
                null, null, null);
        RfqBestExecution.Dealer dealer = new RfqBestExecution.Dealer(41, 3, true, false, 1_000L, null);
        return new RfqBestExecution(venueStart, rfqId, 5, 0, 10L, 1, 40, 2, 9, RfqBestExecutionView.MODE_EXPLICIT,
                RfqBestExecutionView.PRESENTATION_SEALED, "BEST_PRICE", 500L, 2_000L, endMs, endMs - 500L,
                incomplete ? RfqBestExecutionView.OUTCOME_VENUE_RESTARTED : RfqBestExecutionView.OUTCOME_TRADED,
                "", 88L, 7L, 101_000_000_000L, 10L, 0L, 0L, 1, 1, 1, 1, 0, 0, incomplete, null, null, null,
                incomplete ? List.of() : List.of(dealer), incomplete ? List.of() : List.of(quote));
    }

    private static BestExecutionRecord stored(final RfqBestExecution r, final long position) {
        return new BestExecutionRecord(r, 20_251_103, TradeRecord.SOURCE_RFQ, position);
    }

    @Test
    @DisplayName("a record of RFQ's output is recorded with its identity client ids and date")
    void aRecordOfRfqsOutputIsRecordedWithItsIdentityClientIdsAndDate() {
        RfqBestExecution r = record(1L, 12L, false, 3_000L);
        RfqBestExecutionView view = new RfqBestExecutionEvent(r, 21).bestExecution();
        assertThat(view).isNotNull();

        BestExecutionRecord read = BestExecutionRecords.ofOutput(view, IDS, DATE, place(0x51L, 40L, 2));

        assertThat(read.source()).isEqualTo(TradeRecord.SOURCE_RFQ);
        assertThat(read.position()).as("the command number").isEqualTo(40L);
        assertThat(read.logIncarnation()).isEqualTo(0x51L);
        assertThat(read.count()).isEqualTo(2);
        assertThat(read.recordNumber()).isEqualTo(140L);
        assertThat(read.logPosition()).isEqualTo(4_000L);
        assertThat(read.tradeDate()).isEqualTo(20_251_103);
        assertThat(read.record().venueRfqId()).isEqualTo("R12");
        assertThat(read.record().requesterCompId()).isEqualTo("REQ");
        assertThat(read.record().quoteReqId()).isEqualTo("QR-12");
        assertThat(read.record().quotes().get(0).dealerQuoteId()).isEqualTo("dq-7");
        assertThat(read.record().dealers().get(0).compId()).isEqualTo("DLR");
        assertThat(BestExecutionJson.parse(BestExecutionJson.format(read))).as("the line keeps the identity")
                .isEqualTo(read);
    }

    @Test
    @DisplayName("the file store writes RFQ's output's records with their places, and a line is a repeat by identity")
    void theFileStoreWritesOutputRecordsAndALineIsARepeatByIdentity() {
        FileAuditStore store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        BestExecutionRecord first = output(record(1L, 1L, false, 3_000L), place(0x51L, 4L, 1));
        // The same command number and count in another log: another record.
        BestExecutionRecord other = output(record(1L, 2L, false, 4_000L), place(0x52L, 4L, 1));
        store.writeOutput(List.of(first, other), List.of(place(0x52L, 4L, 1)));
        // A line written again (a crash between the lines and the places, as a reader may meet it).
        store.writeOutput(List.of(first), List.of(place(0x52L, 4L, 1)));
        store.close();

        assertThat(new FileAuditStore(dir, TradeRecordFormatter.Format.CSV).outputPlace(TradeRecord.SOURCE_RFQ, 0x52L))
                .isEqualTo(place(0x52L, 4L, 1));
        FileBestExecutionRecords reader = new FileBestExecutionRecords(dir);
        assertThat(reader.forDate(DAY, 0, 10).records()).extracting(RfqBestExecution::rfqId).containsExactly(1L, 2L);
    }

    @Test
    @DisplayName("the jdbc store writes RFQ's output's records once by identity, with their place")
    void theJdbcStoreWritesOutputRecordsOnceByIdentity() throws Exception {
        JdbcDataSource ds = dataSource("bx-output");
        JdbcAuditStore store = new JdbcAuditStore(ds);
        BestExecutionRecord first = output(record(1L, 1L, false, 3_000L), place(0x51L, 4L, 1));
        BestExecutionRecord other = output(record(1L, 2L, false, 4_000L), place(0x52L, 4L, 1));
        store.writeOutput(List.of(first, other), List.of(place(0x52L, 4L, 1)));
        store.writeOutput(List.of(first, other), List.of(place(0x52L, 4L, 1)));

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT log_incarnation, seq_no, record_n, record_number, log_position "
                     + "FROM market_rfq_best_execution ORDER BY log_incarnation")) {
            assertThat(rs.next()).isTrue();
            assertThat(new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)})
                    .containsExactly(0x51L, 4L, 1L, 104L, 400L);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong(1)).isEqualTo(0x52L);
            assertThat(rs.next()).as("each once").isFalse();
        }
        assertThat(store.outputPlace(TradeRecord.SOURCE_RFQ, 0x52L)).isEqualTo(place(0x52L, 4L, 1));
    }

    private static OutputPlace place(final long incarnation, final long command, final int count) {
        return new OutputPlace(incarnation, incarnation, TradeRecord.SOURCE_RFQ, command, count, 100L + command,
                command * 100L);
    }

    private static BestExecutionRecord output(final RfqBestExecution r, final OutputPlace place) {
        return new BestExecutionRecord(r, 20_251_103, place.shard(), place.commandNumber(), place.incarnation(),
                place.count(), place.recordNumber(), place.logPosition());
    }

    /// An H2 database with the best-execution table as the migrations leave it (V16, V25) and audit's places.
    private static JdbcDataSource dataSource(final String name) throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE audit_watermarks (shard_id INTEGER PRIMARY KEY, position BIGINT NOT NULL,"
                    + " updated_at TIMESTAMP NOT NULL)");
            s.execute("CREATE TABLE audit_output_places (shard_id INTEGER NOT NULL, first_incarnation BIGINT NOT NULL,"
                    + " incarnation BIGINT NOT NULL, command_no BIGINT NOT NULL, record_n INTEGER NOT NULL,"
                    + " record_no BIGINT NOT NULL, log_position BIGINT NOT NULL, updated_at TIMESTAMP NOT NULL,"
                    + " PRIMARY KEY (shard_id, first_incarnation))");
            for (final String migration : List.of("V16__rfq_best_execution.sql",
                    "V25__rfq_best_execution_identity.sql")) {
                for (final String sql : Files.readString(Path.of("../market-app/src/main/resources/db/migration/"
                        + migration)).split(";")) {
                    String statement = sql.lines().filter(l -> !l.startsWith("--"))
                            .reduce("", (x, y) -> x + " " + y).trim();
                    if (!statement.isEmpty()) {
                        s.execute(statement);
                    }
                }
            }
        }
        return ds;
    }

    @Test
    @DisplayName("the feed drops and counts when full and its records have position 0")
    void theFeedDropsAndCountsWhenFullAndItsRecordsHavePosition0() {
        BestExecutionFeed feed = new BestExecutionFeed(256, DATE, IDS);
        for (int i = 0; i < 256; i++) {
            assertThat(feed.offer(record(1L, i, false, 3_000L))).isTrue();
        }
        assertThat(feed.offer(record(1L, 999, false, 3_000L))).isFalse();
        assertThat(feed.dropped()).isEqualTo(1L);

        List<AuditRecord> into = new ArrayList<>();
        assertThat(feed.poll(into, 300)).isEqualTo(256);
        assertThat(into).allSatisfy(a -> assertThat(a.position()).isZero());
        assertThat(feed.durable()).isFalse();
    }

    @Test
    @DisplayName("the file store writes json lines and the reader reads them back by rfq and by date")
    void theFileStoreWritesJsonLinesAndTheReaderReadsThemBackByRfqAndByDate() {
        FileAuditStore store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        store.write(List.of(stored(record(1L, 1L, false, 3_000L).withClientIds(IDS), 4L),
                stored(record(1L, 2L, false, 4_000L), 5L)), TradeRecord.SOURCE_RFQ, 5L);
        // A crash repeats the batch: the same source and position.
        store.write(List.of(stored(record(1L, 2L, false, 4_000L), 5L)), TradeRecord.SOURCE_RFQ, 5L);
        store.close();
        assertThat(dir.resolve("best-execution-2025-11-03.log")).exists();

        FileBestExecutionRecords reader = new FileBestExecutionRecords(dir);
        assertThat(reader.find(1L)).get().satisfies(r -> {
            assertThat(r.requesterCompId()).isEqualTo("REQ");
            assertThat(r.quotes()).hasSize(1);
            assertThat(r.quotes().get(0).bidPrice()).isEqualTo(99_000_000_000L);
        });
        assertThat(reader.find(3L)).isEmpty();
        RfqBestExecutionRecords.Page page = reader.forDate(DAY, 0, 10);
        assertThat(page.records()).extracting(RfqBestExecution::rfqId).containsExactly(1L, 2L);
        assertThat(page.more()).isFalse();
        assertThat(reader.forDate(LocalDate.of(2025, 11, 4), 0, 10).records()).isEmpty();
    }

    @Test
    @DisplayName("feed lines with position 0 are never dropped as repeats and rfq ids reused across runs are all "
            + "listed")
    void feedLinesWithPosition0AreNeverDroppedAsRepeatsAndRfqIdsReusedAcrossRunsAreAllListed() {
        FileAuditStore store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        // Topology A: two runs, RFQ ids starting again; no positions.
        store.write(List.of(stored(record(1L, 1L, false, 3_000L), 0L), stored(record(1L, 2L, false, 3_500L), 0L)),
                -1, 0L);
        store.write(List.of(stored(record(9L, 1L, false, 8_000L), 0L)), -1, 0L);
        store.close();

        FileBestExecutionRecords reader = new FileBestExecutionRecords(dir);
        assertThat(reader.forDate(DAY, 0, 10).records()).extracting(RfqBestExecution::venueStartTimeMs)
                .containsExactly(1L, 1L, 9L);
        assertThat(reader.find(1L)).get().extracting(RfqBestExecution::venueStartTimeMs).isEqualTo(9L);
    }

    @Test
    @DisplayName("an incomplete record is hidden behind its complete one in every export path")
    void anIncompleteRecordIsHiddenBehindItsCompleteOneInEveryExportPath() {
        FileAuditStore store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        store.write(List.of(stored(record(1L, 5L, false, 3_000L), 4L)), TradeRecord.SOURCE_RFQ, 4L);
        // A machine crash lost the record's journal entry; the restart journaled a partial one.
        store.write(List.of(stored(record(2L, 5L, true, 9_000L), 9L)), TradeRecord.SOURCE_RFQ, 9L);
        store.write(List.of(stored(record(2L, 6L, true, 9_000L), 10L)), TradeRecord.SOURCE_RFQ, 10L);
        store.close();

        FileBestExecutionRecords reader = new FileBestExecutionRecords(dir);
        assertThat(reader.find(5L)).get().extracting(RfqBestExecution::incomplete).isEqualTo(false);
        assertThat(reader.find(6L)).get().extracting(RfqBestExecution::incomplete).isEqualTo(true);
        assertThat(reader.forDate(DAY, 0, 10).records()).extracting(RfqBestExecution::rfqId).containsExactly(5L, 6L);
    }

    @Test
    @DisplayName("a dates pages cover each record once")
    void aDatesPagesCoverEachRecordOnce() {
        FileAuditStore store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        List<BestExecutionRecord> batch = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            batch.add(stored(record(1L, i, false, 1_000L * i), i));
        }
        store.write(batch, TradeRecord.SOURCE_RFQ, 5L);
        store.close();

        FileBestExecutionRecords reader = new FileBestExecutionRecords(dir);
        RfqBestExecutionRecords.Page first = reader.forDate(DAY, 0, 2);
        RfqBestExecutionRecords.Page last = reader.forDate(DAY, 4, 2);
        assertThat(first.records()).extracting(RfqBestExecution::rfqId).containsExactly(1L, 2L);
        assertThat(first.more()).isTrue();
        assertThat(last.records()).extracting(RfqBestExecution::rfqId).containsExactly(5L);
        assertThat(last.more()).isFalse();
    }

    @Test
    @DisplayName("the jdbc store writes once keeps the complete record and the reader pages")
    void theJdbcStoreWritesOnceKeepsTheCompleteRecordAndTheReaderPages() throws Exception {
        JdbcDataSource ds = dataSource("bx");
        JdbcAuditStore store = new JdbcAuditStore(ds);
        store.write(List.of(stored(record(1L, 1L, false, 3_000L).withClientIds(IDS), 4L),
                stored(record(1L, 2L, false, 4_000L), 5L)), TradeRecord.SOURCE_RFQ, 5L);
        store.write(List.of(stored(record(1L, 2L, false, 4_000L), 5L)), TradeRecord.SOURCE_RFQ, 5L);
        // An incomplete record after its complete one is not kept; feed records (position 0) are not keyed.
        store.write(List.of(stored(record(2L, 1L, true, 9_000L), 9L)), TradeRecord.SOURCE_RFQ, 9L);
        store.write(List.of(stored(record(1L, 3L, false, 5_000L), 0L), stored(record(1L, 4L, false, 6_000L), 0L)),
                -1, 0L);

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM market_rfq_best_execution")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(4);
        }
        assertThat(store.position(TradeRecord.SOURCE_RFQ)).isEqualTo(9L);

        JdbcBestExecutionRecords reader = new JdbcBestExecutionRecords(ds);
        assertThat(reader.find(1L)).get().satisfies(r -> {
            assertThat(r.incomplete()).isFalse();
            assertThat(r.requesterCompId()).isEqualTo("REQ");
        });
        assertThat(reader.find(7L)).isEmpty();
        RfqBestExecutionRecords.Page first = reader.forDate(DAY, 0, 3);
        assertThat(first.records()).extracting(RfqBestExecution::rfqId).containsExactly(1L, 2L, 3L);
        assertThat(first.more()).isTrue();
        assertThat(reader.forDate(DAY, 3, 3).records()).extracting(RfqBestExecution::rfqId).containsExactly(4L);
    }

    @Test
    @DisplayName("a complete record replaces an incomplete one in the table")
    void aCompleteRecordReplacesAnIncompleteOneInTheTable() throws Exception {
        JdbcDataSource ds = dataSource("bx2");
        JdbcAuditStore store = new JdbcAuditStore(ds);
        store.write(List.of(stored(record(2L, 1L, true, 9_000L), 9L)), TradeRecord.SOURCE_RFQ, 9L);
        store.write(List.of(stored(record(2L, 1L, false, 9_500L), 10L)), TradeRecord.SOURCE_RFQ, 10L);

        JdbcBestExecutionRecords reader = new JdbcBestExecutionRecords(ds);
        assertThat(reader.forDate(DAY, 0, 10).records()).singleElement()
                .extracting(RfqBestExecution::incomplete).isEqualTo(false);
    }

    /// T-0312: a line written before T-0312 has no `tradeSide`; it reads back with none, by the parser the
    /// JDBC reader uses and by the file reader.
    @Test
    @DisplayName("a record written before the trade side reads back with none by both readers")
    void aRecordWrittenBeforeTheTradeSideReadsBackWithNoneByBothReaders() throws Exception {
        String line = BestExecutionJson.format(stored(record(1L, 1L, false, 3_000L), 4L));
        String old = line.replaceFirst("\"tradeSide\":-?\\d+,", "");
        assertThat(old).isNotEqualTo(line).doesNotContain("tradeSide");

        assertThat(BestExecutionJson.parse(old).record().tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_NONE);
        java.nio.file.Files.writeString(dir.resolve("best-execution-2025-11-03.log"), old + "\n");
        assertThat(new FileBestExecutionRecords(dir).find(1L)).get()
                .satisfies(r -> assertThat(r.tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_NONE));
    }

    /// A record too long for the table's column is kept without its quotes, counted as not listed,
    /// rather than failing its batch for ever.
    @Test
    @DisplayName("a record too long for the table is kept without its quotes")
    void aRecordTooLongForTheTableIsKeptWithoutItsQuotes() {
        RfqBestExecution base = record(1L, 1L, false, 3_000L);
        String longId = "x".repeat(1_000);
        List<RfqBestExecution.QuoteLine> quotes = new ArrayList<>();
        for (int i = 0; i < 1_024; i++) {
            quotes.add(new RfqBestExecution.QuoteLine(i, 41, 3, 1, 99L, 101L, 10L, 10L, 0L, 1_000L, 0L, 0, 0, 0, 0,
                    "Q" + i, "DLR", longId));
        }
        RfqBestExecution big = new RfqBestExecution(1L, 1L, 5, 0, 10L, 1, 40, 2, 9, 0, 0, "BEST_PRICE", 500L, 2_000L,
                3_000L, 2_500L, 0, "", 88L, 7L, 101L, 10L, 0L, 0L, 1, 1, 1, 1, 0, 2, false, null, null, null,
                base.dealers(), quotes);

        String json = JdbcAuditStore.fitted(stored(big, 4L));

        assertThat(json.length()).isLessThanOrEqualTo(JdbcAuditStore.MAX_RECORD_JSON);
        BestExecutionRecord kept = BestExecutionJson.parse(json);
        assertThat(kept.record().quotes()).isEmpty();
        assertThat(kept.record().quotesNotListed()).isEqualTo(2 + 1_024);
        assertThat(JdbcAuditStore.fitted(stored(base, 4L))).isEqualTo(BestExecutionJson.format(stored(base, 4L)));
    }
}
