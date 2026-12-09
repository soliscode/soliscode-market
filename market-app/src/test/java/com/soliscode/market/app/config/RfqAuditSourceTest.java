/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.audit.AuditMetrics;
import com.soliscode.market.audit.AuditRecord;
import com.soliscode.market.audit.AuditStore;
import com.soliscode.market.audit.AuditTradeRecorder;
import com.soliscode.market.audit.FileAuditStore;
import com.soliscode.market.audit.FileBestExecutionRecords;
import com.soliscode.market.audit.JdbcAuditStore;
import com.soliscode.market.audit.JdbcBestExecutionRecords;
import com.soliscode.market.audit.OutputPlace;
import com.soliscode.market.audit.TradeDateFunction;
import com.soliscode.market.audit.TradeRecord;
import com.soliscode.market.audit.TradeRecordFormatter;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0617 (ADR 067, section 4): audit's source of RFQ's output, into the JDBC and the file store, over a stand-in
/// of RFQ's output: each trade leg and best-execution record once, keyed by its record's identity, the
/// best-execution records with the clients' ids of the context records; a batch read again writes nothing; with a
/// saved place two passes (the context records up to it, then the reader from it); a new log from its first record.
@Tag("unit")
class RfqAuditSourceTest {

    private static final long LOG_A = 0xA1L;
    private static final long LOG_B = 0xB2L;
    private static final TradeDateFunction DATE = (instrument, ms) -> 20_251_103;

    @TempDir
    Path dir;

    @Test
    @DisplayName("JDBC: every leg and best-execution record once, by identity, across a restart and a new log")
    void jdbcEveryRecordOnceAcrossARestartAndANewLog() throws Exception {
        DataSource ds = database();
        everyRecordOnce(() -> new JdbcAuditStore(ds));

        assertThat(count(ds, "SELECT COUNT(*) FROM market_trade_records WHERE shard_id = 15")).isEqualTo(6);
        assertThat(count(ds, "SELECT COUNT(DISTINCT log_incarnation) FROM market_trade_records")).isEqualTo(2);
        assertThat(count(ds, "SELECT COUNT(*) FROM market_rfq_best_execution WHERE shard_id = 15")).isEqualTo(2);
        assertThat(count(ds, "SELECT MIN(record_number) FROM market_rfq_best_execution WHERE log_incarnation = "
                + LOG_A)).as("the record's number").isEqualTo(10);
        assertThat(count(ds, "SELECT COUNT(*) FROM audit_watermarks WHERE shard_id = 15")).as("no queue position")
                .isZero();
        JdbcBestExecutionRecords reader = new JdbcBestExecutionRecords(ds);
        assertThat(reader.forDate(LocalDate.of(2025, 11, 3), 0, 10).records()).allSatisfy(r -> {
            assertThat(r.requesterCompId()).as("the clients' ids, from the context records").isEqualTo("REQ");
            assertThat(r.quoteReqId()).isEqualTo("qr-" + r.rfqId());
        });
        assertThat(new JdbcAuditStore(ds).outputPlace(RfqProtocol.SHARD, LOG_B)).isNotNull();
    }

    @Test
    @DisplayName("files: every leg and best-execution record once, by identity, across a restart and a new log")
    void filesEveryRecordOnceAcrossARestartAndANewLog() throws Exception {
        everyRecordOnce(() -> new FileAuditStore(dir, TradeRecordFormatter.Format.JSON));

        String trades = java.nio.file.Files.readString(dir.resolve("trades-2025-11-03.log"));
        assertThat(trades.lines()).hasSize(6);
        FileBestExecutionRecords reader = new FileBestExecutionRecords(dir);
        List<RfqBestExecution> records = reader.forDate(LocalDate.of(2025, 11, 3), 0, 10).records();
        assertThat(records).as("in the order written").extracting(RfqBestExecution::rfqId).containsExactly(2L, 1L);
        assertThat(records).allSatisfy(r -> assertThat(r.requesterCompId()).isEqualTo("REQ"));
    }

    /// The run of both tests: log A read whole, then again from its place after more trades (two passes), then a
    /// new log B from its first record.
    private void everyRecordOnce(final java.util.function.Supplier<AuditStore> stores) {
        FakeOutput output = new FakeOutput();
        output.add(LOG_A, 1, OutputRfqEvent.participant(41, "REQ"));
        output.add(LOG_A, 2, OutputRfqEvent.request(1L, 41, "qr-1"));
        output.add(LOG_A, 3, OutputRfqEvent.leg(1L, 70L, 9, 0, 5L));
        output.add(LOG_A, 3, OutputRfqEvent.leg(1L, 70L, 8, 1, 5L));
        output.add(LOG_A, 4, OutputRfqEvent.other(RfqEvent.RFQ_ENDED, 1L));
        output.add(LOG_A, 5, OutputRfqEvent.request(2L, 41, "qr-2"));
        output.add(LOG_A, 6, OutputRfqEvent.other(RfqEvent.REQUEST_ACCEPTED, 2L));

        run(stores.get(), output, () -> output.handedAfter(LOG_A, 6));
        assertThat(output.contextUpTo).as("no place kept: one pass").isEmpty();

        // More of log A: an RFQ whose context is before the place trades, and its record follows.
        output.add(LOG_A, 7, OutputRfqEvent.leg(2L, 71L, 9, 0, 6L));
        output.add(LOG_A, 7, OutputRfqEvent.leg(2L, 71L, 8, 1, 6L));
        output.add(LOG_A, 8, new RfqBestExecutionEvent(record(2L), 21));
        output.add(LOG_A, 9, new RfqBestExecutionEvent(record(1L), 21));
        run(stores.get(), output, () -> output.handedAfter(LOG_A, 9));
        assertThat(output.contextUpTo).as("two passes: the context up to the place, then from it")
                .containsExactly(7L);
        assertThat(output.openedAfter).last().isEqualTo(7L);

        // Read again from the last place: nothing more is written.
        run(stores.get(), output, () -> output.openedAfter.size() == 3);
        assertThat(output.openedAfter).last().isEqualTo(11L);

        // A new log: from its first record.
        FakeOutput second = new FakeOutput();
        second.add(LOG_B, 1, OutputRfqEvent.leg(5L, 70L, 9, 0, 7L));
        second.add(LOG_B, 1, OutputRfqEvent.leg(5L, 70L, 8, 1, 7L));
        run(stores.get(), second, () -> second.handedAfter(LOG_B, 1));
        assertThat(second.contextUpTo).as("no place kept for this log").isEmpty();
    }

    @Test
    @DisplayName("a failed start is tried again; nothing is read before the release")
    void aFailedStartIsTriedAgain() {
        FakeOutput output = new FakeOutput();
        output.add(LOG_A, 1, OutputRfqEvent.leg(1L, 70L, 9, 0, 5L));
        output.failFirst = true;
        RfqAuditSource source = new RfqAuditSource(output, (shard, incarnation) -> false, DATE);
        AuditStore store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        source.begin(store);
        List<AuditRecord> into = new ArrayList<>();
        assertThat(source.poll(into, 10)).as("not released").isZero();
        source.release();
        assertThat(source.poll(into, 10)).isZero(); // the first incarnation is read on a thread of its own
        await(() -> output.firstAsked > 0);
        await(() -> {
            try {
                source.poll(into, 10);
                return false;
            } catch (final IllegalStateException e) {
                return true;
            }
        });
        await(() -> {
            source.poll(into, 10);
            return !into.isEmpty();
        });
        assertThat(into).singleElement().isInstanceOfSatisfying(TradeRecord.class, t -> {
            assertThat(t.source()).isEqualTo(TradeRecord.SOURCE_RFQ);
            assertThat(t.logIncarnation()).isEqualTo(LOG_A);
            assertThat(t.position()).as("the command number").isEqualTo(1L);
        });
        assertThat(source.outputPlaces()).singleElement().extracting(OutputPlace::recordNumber).isEqualTo(1L);
        source.close();
        store.close();
    }

    @Test
    @DisplayName("the first record's read polls until done, and fails if its reader stops or the thread is stopped")
    void theFirstRecordsReadPollsUntilDone() {
        int[] polls = new int[1];
        RfqAuditSource.readUntil(() -> polls[0] >= 3, () -> polls[0]++ % 2, () -> null);
        assertThat(polls[0]).isEqualTo(3);
        assertThatThrownBy(() -> RfqAuditSource.readUntil(() -> false, () -> 0, () -> "behind"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("behind");
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> RfqAuditSource.readUntil(() -> false, () -> 0, () -> null))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("interrupted");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("a pass's result, or its failure")
    void aPassGivesItsResultOrItsFailure() {
        RfqAuditSource.Pass<Long> pass = RfqAuditSource.Pass.run(() -> 5L, "t");
        await(pass::done);
        assertThat(pass.result(() -> { })).isEqualTo(5L);
        RfqAuditSource.Pass<Long> failed = RfqAuditSource.Pass.run(() -> {
            throw new java.io.IOException("no");
        }, "t");
        await(failed::done);
        boolean[] restarted = new boolean[1];
        assertThatThrownBy(() -> failed.result(() -> restarted[0] = true)).isInstanceOf(IllegalStateException.class);
        assertThat(restarted[0]).isTrue();
    }

    /// Runs the recorder over the output until `done`, then a little more, then stops it.
    private static void run(final AuditStore store, final FakeOutput output, final BooleanSupplier done) {
        RfqAuditSource source = new RfqAuditSource(output, (shard, incarnation) -> false, DATE);
        source.release();
        AuditTradeRecorder recorder = new AuditTradeRecorder(List.of(source), store, new AuditMetrics(), 256, 1_000L);
        try {
            await(() -> {
                recorder.pollOnce();
                return done.getAsBoolean();
            });
            // A little more: nothing twice; and the place reached with no record is written after its interval.
            long until = System.nanoTime() + 1_200_000_000L;
            while (System.nanoTime() < until) {
                recorder.pollOnce();
                Thread.onSpinWait();
            }
        } finally {
            source.close();
            store.close();
        }
    }

    private static void await(final BooleanSupplier done) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!done.getAsBoolean()) {
            assertThat(System.nanoTime()).as("in time").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private static RfqBestExecution record(final long rfqId) {
        return new RfqBestExecution(1L, rfqId, 3, 0, 10L, 1, 41, 2, 9, RfqBestExecutionView.MODE_EXPLICIT,
                RfqBestExecutionView.PRESENTATION_SEALED, "BEST_PRICE", 500L, 2_000L, 3_000L, 2_500L,
                RfqBestExecutionView.OUTCOME_TRADED, "", 88L, 7L, 10_000L, 10L, 0L, 0L, 1, 1, 1, 1, 0, 0, false, null,
                null, null, List.of(), List.of());
    }

    private static DataSource database() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setUrl("jdbc:h2:mem:rfq-audit-" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;NON_KEYWORDS=KEY,VALUE");
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        return ds;
    }

    private static long count(final DataSource ds, final String sql) throws SQLException {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).as(sql).isTrue();
            return rs.getLong(1);
        }
    }

    /// RFQ's output as the source reads it: events with their places, a command's records counted from 1.
    private static final class FakeOutput implements RfqAuditSource.Readers {
        private final List<Place> places = new CopyOnWriteArrayList<>();
        private final List<RfqEvent> events = new CopyOnWriteArrayList<>();
        private final List<Long> contextUpTo = new CopyOnWriteArrayList<>();
        private final List<Long> openedAfter = new CopyOnWriteArrayList<>();
        private volatile @Nullable Place lastHanded;
        private volatile int firstAsked;
        private volatile boolean failFirst;

        void add(final long incarnation, final long command, final RfqEvent event) {
            int count = 1;
            for (final Place each : places) {
                if (each.commandNumber() == command) {
                    count++;
                }
            }
            long number = places.size() + 1L;
            places.add(new Place(incarnation, incarnation, RfqProtocol.SHARD, command, count, number, number * 64L));
            events.add(event);
        }

        boolean handedAfter(final long incarnation, final long command) {
            Place last = lastHanded;
            return last != null && last.firstIncarnation() == incarnation && last.commandNumber() >= command
                    && last.recordNumber() == places.size();
        }

        @Override
        public long firstIncarnation() {
            firstAsked++;
            if (failFirst) {
                failFirst = false;
                throw new IllegalStateException("RFQ's cluster cannot be reached");
            }
            return places.isEmpty() ? 0L : places.getFirst().firstIncarnation();
        }

        @Override
        public void contextUpTo(final long recordNumber, final RfqOutput.Handler handler) {
            contextUpTo.add(recordNumber);
            for (int i = 0; i < places.size() && places.get(i).recordNumber() <= recordNumber; i++) {
                if (RfqOutput.isContext(events.get(i).eventType())) {
                    handler.onEvent(places.get(i), events.get(i));
                }
            }
        }

        @Override
        public RfqAuditSource.Reader open(final OutputFollower.Rules rules, final RfqOutput.Handler handler) {
            Place first = places.getFirst();
            Place start = rules.startPlaces().place(RfqProtocol.SHARD, first.firstIncarnation());
            long after = start == null ? 0L : start.recordNumber();
            openedAfter.add(after);
            if (start == null) {
                handler.startedAt(first.recordNumber());
            }
            int[] next = {(int) after};
            return new RfqAuditSource.Reader() {
                @Override
                public int poll() {
                    int work = 0;
                    while (next[0] < places.size() && work < 2) { // a little at a time
                        Place place = places.get(next[0]);
                        handler.onEvent(place, events.get(next[0]));
                        lastHanded = place;
                        next[0]++;
                        work++;
                    }
                    return work;
                }

                @Override
                public @Nullable String failure() {
                    return null;
                }

                @Override
                public void close() {
                    // nothing held
                }
            };
        }
    }
}
