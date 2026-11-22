/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.eod.CsvSettlementFormat;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.eod.EodMetrics;
import com.soliscode.market.eod.EodProcessor;
import com.soliscode.market.eod.FileEodWatermark;
import com.soliscode.market.eod.SettlementPositionAccumulator;
import com.soliscode.market.eod.TradeDates;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0247 (Feature 029 Rules EOD-2, EOD-11, EOD-14) — a business date is settled up to its
/// `EOD_CUT` marker, while trading goes on; and an end-of-day run interrupted before or after its
/// marker settles the same date correctly when it is started again after a restart.
///
/// The settlement pipeline is the venue's own (the in-memory capture, the event source, the
/// processor, the controller); the markers are fed in as the matching layer emits them, and a
/// restart is a new processor and controller over the same events and the same cut records.
class EodCutSettlementTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);
    private static final long MONDAY_YYYYMMDD = 20260105L;
    private static final int AAPL = 1;
    private static final int BUYER = 7;
    private static final int SELLER = 8;

    private InProcessSettlementCapture capture;
    private Path dir;
    private long fillIds;

    @BeforeEach
    void setUp(final @TempDir Path dirArg) {
        capture = new InProcessSettlementCapture(new OrderContextStore());
        dir = dirArg;
    }

    @Test
    @DisplayName("a date ends at its marker and trading after it is the next dates")
    void aDateEndsAtItsMarkerAndTradingAfterItIsTheNextDates() throws Exception {
        trade(10L);
        marker(MONDAY_YYYYMMDD);
        trade(99L);

        controller(1).settle(MONDAY);

        assertThat(quantities()).containsExactly("10", "10");
    }

    @Test
    @DisplayName("a run interrupted before its marker settles the date when started again")
    void aRunInterruptedBeforeItsMarkerSettlesTheDateWhenStartedAgain() throws Exception {
        trade(10L);
        // The cancel was sent, the marker never came (the process stopped): the run fails, records
        // nothing and writes no file.
        assertThatThrownBy(() -> controller(1).settle(MONDAY)).isInstanceOf(IllegalStateException.class);
        assertThat(Files.exists(file())).isFalse();
        assertThat(new FileEodWatermark(dir, 0).lastCommittedPosition(MONDAY)).isEqualTo(-1L);

        // Started again after the restart: trading went on, then the run's marker.
        trade(20L);
        marker(MONDAY_YYYYMMDD);
        trade(99L);
        controller(1).settle(MONDAY);

        assertThat(quantities()).containsExactly("30", "30");
    }

    @Test
    @DisplayName("a run interrupted after its marker settles up to that marker when started again")
    void aRunInterruptedAfterItsMarkerSettlesUpToThatMarkerWhenStartedAgain() throws Exception {
        trade(10L);
        marker(MONDAY_YYYYMMDD);
        // The process stopped before the cut was recorded. Trading went on after the restart, and
        // the run, started again, sent its marker again.
        trade(20L);
        marker(MONDAY_YYYYMMDD);
        trade(99L);

        controller(1).settle(MONDAY);

        assertThat(quantities()).as("the date ended at its first marker").containsExactly("10", "10");
        assertThat(new FileEodWatermark(dir, 0).lastCommittedPosition(MONDAY)).isEqualTo(3L);
    }

    @Test
    @DisplayName("with several shards the date ends at the last shards marker")
    void withSeveralShardsTheDateEndsAtTheLastShardsMarker() throws Exception {
        trade(10L);
        marker(MONDAY_YYYYMMDD);
        trade(20L);
        marker(MONDAY_YYYYMMDD);
        trade(99L);

        controller(2).settle(MONDAY);

        assertThat(quantities()).containsExactly("30", "30");
    }

    @Test
    @DisplayName("an earlier dates marker does not end this one")
    void anEarlierDatesMarkerDoesNotEndThisOne() {
        marker(20260102L);
        trade(10L);
        SettlementCuts cuts = new SettlementCuts(capture, 1, Duration.ofMillis(100));
        assertThat(cuts.awaitCut(MONDAY, 0L)).isEqualTo(-1L);
        marker(MONDAY_YYYYMMDD);
        assertThat(cuts.awaitCut(MONDAY, 0L)).isEqualTo(4L);
    }

    private EodController controller(final int shards) {
        FileEodWatermark watermark = new FileEodWatermark(dir, 0);
        SettlementEventSource source = new SettlementEventSource(capture,
                () -> TradeDates.of(watermark.committed(), MONDAY));
        EodProcessor processor = new EodProcessor(source, watermark, new SettlementPositionAccumulator(),
                new CsvSettlementFormat(), dir, new EodMetrics());
        return new EodController(new SettlementCuts(capture, shards, Duration.ofMillis(200)), processor);
    }

    /// One trade: a fill for each side, carrying its order's attribution (T-0271).
    private void trade(final long quantity) {
        long fillId = ++fillIds;
        capture.accept(fill(100L + fillId, fillId, 0, BUYER, quantity));
        capture.accept(fill(200L + fillId, fillId, 1, SELLER, quantity));
    }

    private void marker(final long date) {
        capture.accept(new MutableMatchingEvent().eventType(EventType.EOD_CUT.wireValue()).orderId(0L)
                .fillPrice(date).eventSeqNo(50L).clOrdId(""));
    }

    private static MutableMatchingEvent fill(final long orderId, final long fillId, final int side, final int account,
            final long quantity) {
        return new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue()).orderId(orderId)
                .execType(ExecType.FILL.wireValue()).fillPrice(10_000L).fillQuantity(quantity).fillId(fillId)
                .clOrdId("").attribution(AAPL, side, account);
    }

    private Path file() {
        return dir.resolve("settlement_2026-01-05_0.csv");
    }

    /// Each row's gross traded quantity, in the file's order (account, instrument).
    private List<String> quantities() throws Exception {
        List<String> lines = Files.readAllLines(file());
        int gross = List.of(lines.get(0).split(",")).indexOf("grossTraded");
        return lines.subList(1, lines.size()).stream().filter(l -> !l.startsWith("TRAILER"))
                .map(l -> l.split(",")[gross]).toList();
    }
}
