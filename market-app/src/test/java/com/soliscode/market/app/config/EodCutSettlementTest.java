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

import com.soliscode.market.api.DayClose;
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
        marker(MONDAY_YYYYMMDD, 0L, 0);
        trade(20L);
        marker(MONDAY_YYYYMMDD, 0L, 1);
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

    @Test
    @DisplayName("T-0523: one close of three dates gives the first the trades and the others nothing")
    void oneCloseOfThreeDatesGivesTheFirstTheTradesAndTheOthersNothing() throws Exception {
        marker(20260102L, 0L); // Friday, the shard's first close
        trade(10L);
        marker(20260107L, 20260102L); // back after Monday and Tuesday: one close up to Wednesday
        trade(99L);
        EodController controller = controller(1);

        controller.settle(MONDAY);
        assertThat(quantities()).as("Monday has the trades of the range").containsExactly("10", "10");
        // An in-memory capture lets go of what a settled date read: the next dates find the same cut all the same.
        capture.release(new FileEodWatermark(dir, 0).lastCommittedPosition(MONDAY));
        controller.settle(LocalDate.of(2026, 1, 6));
        controller.settle(LocalDate.of(2026, 1, 7));
        assertThat(rows(LocalDate.of(2026, 1, 6))).as("Tuesday is empty").isEmpty();
        assertThat(rows(LocalDate.of(2026, 1, 7))).as("Wednesday is empty, the trade after the close is not in it")
                .isEmpty();
    }

    @Test
    @DisplayName("T-0523: with shards whose closes cover different ranges each date waits for every shard")
    void withShardsWhoseClosesCoverDifferentRangesEachDateWaitsForEveryShard() {
        marker(20260102L, 0L, 0);
        marker(20260102L, 0L, 1);
        marker(MONDAY_YYYYMMDD, 20260102L, 0); // shard 0 closes Monday alone
        marker(20260106L, 20260102L, 1); // shard 1 closes Monday and Tuesday in one record
        SettlementCuts cuts = new SettlementCuts(capture, 2, Duration.ofMillis(100));
        long friday = cuts.awaitCut(LocalDate.of(2026, 1, 2), 0L);
        long monday = cuts.awaitCut(MONDAY, friday);
        assertThat(monday).as("Monday ends at the later of the two shards' closes").isEqualTo(4L);
        assertThat(cuts.awaitCut(LocalDate.of(2026, 1, 6), monday))
                .as("Tuesday waits for shard 0's own close of Tuesday").isEqualTo(-1L);
        marker(20260106L, MONDAY_YYYYMMDD, 0);
        assertThat(cuts.awaitCut(LocalDate.of(2026, 1, 6), monday)).isEqualTo(5L);
    }

    @Test
    @DisplayName("T-0523: a shard's cut of a later date read early is kept for that date")
    void aShardsCutOfALaterDateReadEarlyIsKept() {
        marker(MONDAY_YYYYMMDD, 0L, 0); // 1
        marker(20260106L, MONDAY_YYYYMMDD, 0); // 2: shard 0 closes Tuesday before shard 1 closes Monday
        marker(MONDAY_YYYYMMDD, 0L, 1); // 3
        marker(20260106L, MONDAY_YYYYMMDD, 1); // 4
        SettlementCuts cuts = new SettlementCuts(capture, 2, Duration.ofMillis(100));
        long monday = cuts.awaitCut(MONDAY, 0L);
        assertThat(monday).isEqualTo(3L);
        assertThat(cuts.awaitCut(LocalDate.of(2026, 1, 6), monday)).isEqualTo(4L);
        assertThat(cuts.awaitCut(LocalDate.of(2026, 1, 6), monday)).as("a retried lookup keeps nothing twice")
                .isEqualTo(4L);
    }

    @Test
    @DisplayName("T-0523: the test reset forgets the cuts read, as the records start again from 1")
    void theTestResetForgetsTheCutsRead() {
        marker(20260102L, 0L);
        trade(10L);
        marker(20260109L, 20260102L);
        SettlementCuts cuts = new SettlementCuts(capture, 1, Duration.ofMillis(100));
        assertThat(cuts.awaitCut(LocalDate.of(2026, 1, 9), 0L)).isEqualTo(4L);
        capture.reset();
        cuts.reset();
        marker(MONDAY_YYYYMMDD, 0L);
        assertThat(cuts.awaitCut(MONDAY, 0L)).as("the new records' cut, at position 1").isEqualTo(1L);
    }

    @Test
    @DisplayName("T-0523: a start or an already is no cut, and a first close ends its own date alone")
    void aStartOrAnAlreadyIsNoCut() {
        capture.accept(new MutableMatchingEvent().eventType(EventType.DAY_CLOSED.wireValue())
                .execType(DayClose.STARTED).fillPrice(20260102L).fillQuantity(20260102L).clOrdId(""));
        capture.accept(new MutableMatchingEvent().eventType(EventType.DAY_CLOSED.wireValue())
                .execType(DayClose.ALREADY).fillPrice(MONDAY_YYYYMMDD).fillQuantity(MONDAY_YYYYMMDD).clOrdId(""));
        SettlementCuts cuts = new SettlementCuts(capture, 1, Duration.ofMillis(100));
        assertThat(cuts.awaitCut(MONDAY, 0L)).isEqualTo(-1L);
        marker(20260106L, 0L);
        assertThat(cuts.awaitCut(MONDAY, 0L)).as("a first close ends its own date alone").isEqualTo(-1L);
        assertThat(cuts.awaitCut(LocalDate.of(2026, 1, 6), 0L)).as("the start and the already were not kept")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("T-0523: one RFQ marker ends every unsettled date up to its own")
    void oneRfqMarkerEndsEveryUnsettledDateUpToItsOwn() {
        InProcessSettlementCapture rfq = new InProcessSettlementCapture(new OrderContextStore());
        com.soliscode.market.api.RfqEvent marker = org.mockito.Mockito.mock(com.soliscode.market.api.RfqEvent.class);
        org.mockito.Mockito.when(marker.eventType()).thenReturn(com.soliscode.market.api.RfqEvent.EOD_CUT);
        org.mockito.Mockito.when(marker.price()).thenReturn(20260107L);
        rfq.acceptRfq(marker);
        SettlementCuts cuts = new SettlementCuts(rfq, 1, Duration.ofMillis(100));
        long monday = cuts.awaitCut(MONDAY, 0L);
        assertThat(monday).as("Monday ends at Wednesday's marker").isEqualTo(1L);
        assertThat(cuts.awaitCut(LocalDate.of(2026, 1, 6), monday)).as("Tuesday takes the same position")
                .isEqualTo(monday);
        assertThat(cuts.awaitCut(LocalDate.of(2026, 1, 7), monday)).as("so does Wednesday").isEqualTo(monday);
        assertThat(cuts.awaitCut(LocalDate.of(2026, 1, 8), monday)).as("Thursday has no marker yet").isEqualTo(-1L);
        assertThat(new SettlementCuts(rfq, 1, Duration.ofMillis(100)).awaitCut(LocalDate.of(2026, 1, 6), monday))
                .as("a new locator reads the record back").isEqualTo(monday);
        assertThat(new SettlementCuts(rfq, 1, Duration.ofMillis(100)).awaitCut(LocalDate.of(2026, 1, 8), monday))
                .as("a record that does not end the date is not its cut").isEqualTo(-1L);
        rfq.release(monday);
        assertThat(new SettlementCuts(rfq, 1, Duration.ofMillis(100)).awaitCut(LocalDate.of(2026, 1, 6), monday))
                .as("a record let go of cannot be read back by a new locator").isEqualTo(-1L);
    }

    @Test
    @DisplayName("T-0523: the RFQ source's latest marker is its highest date after the floor")
    void theRfqSourcesLatestMarkerIsItsHighestDateAfterTheFloor() {
        InProcessSettlementCapture rfq = new InProcessSettlementCapture(new OrderContextStore());
        assertThat(new EodConfiguration.RfqSettlementSource(null, null).latestMarkerDate()).isZero();
        assertThat(new EodConfiguration.RfqSettlementSource(rfq, null).latestMarkerDate()).isZero();
        for (final long date : new long[] {20260107L, 20260105L}) {
            com.soliscode.market.api.RfqEvent marker =
                    org.mockito.Mockito.mock(com.soliscode.market.api.RfqEvent.class);
            org.mockito.Mockito.when(marker.eventType()).thenReturn(com.soliscode.market.api.RfqEvent.EOD_CUT);
            org.mockito.Mockito.when(marker.price()).thenReturn(date);
            rfq.acceptRfq(marker);
        }
        assertThat(new EodConfiguration.RfqSettlementSource(rfq, null).latestMarkerDate())
                .as("a re-run's older marker does not lower it").isEqualTo(20260107L);
        rfq.release(rfq.lastPosition());
        assertThat(new EodConfiguration.RfqSettlementSource(rfq, null).latestMarkerDate())
                .as("nor does a release of the records").isEqualTo(20260107L);
        assertThat(new EodConfiguration.RfqSettlementSource(new RecordsOnly(rfq), null).latestMarkerDate())
                .as("a durable source is read").isZero();
        assertThat(new EodConfiguration.RfqSettlementSource(rfq, new com.soliscode.market.eod.InMemoryEodWatermark())
                .latestMarkerDate()).isEqualTo(20260107L);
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
        marker(date, 0L);
    }

    /// T-0523: a shard's close, from the date it had closed before.
    private void marker(final long date, final long before) {
        marker(date, before, 0);
    }

    /// T-0523: a shard's close, from the date it had closed before, naming its shard.
    private void marker(final long date, final long before, final int shard) {
        capture.accept(new MutableMatchingEvent().eventType(EventType.DAY_CLOSED.wireValue()).orderId(0L)
                .execType(DayClose.CLOSED).fillPrice(date).fillQuantity(date).cumulativeQuantity(before)
                .eventSeqNo(50L).clOrdId("").attribution(shard, 0, 0));
    }

    private List<String> rows(final LocalDate date) throws Exception {
        List<String> lines = Files.readAllLines(dir.resolve("settlement_" + date + "_0.csv"));
        return lines.subList(1, lines.size() - 1);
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

    /// Settlement records that are not the in-memory capture (as the durable sources are), over one.
    private record RecordsOnly(SettlementRecords inner) implements SettlementRecords {
        @Override
        public SettlementRecordReader openAfter(final long position) {
            return inner.openAfter(position);
        }

        @Override
        public long lastPosition() {
            return inner.lastPosition();
        }

        @Override
        public boolean isDurable() {
            return true;
        }

        @Override
        public void reset() {
            inner.reset();
        }
    }
}
