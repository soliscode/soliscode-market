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
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.eod.CsvSettlementFormat;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.eod.EodMetrics;
import com.soliscode.market.eod.EodProcessor;
import com.soliscode.market.eod.SettlementPositionAccumulator;
import com.soliscode.market.eod.TradeDates;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0247, T-0599 (Feature 029 Rules EOD-2, EOD-11, EOD-14; ADR 062) — a business date is settled up to the record
/// that ends it, while trading goes on, and an end-of-day run interrupted before or after that record settles the
/// same date when it is started again: nothing is saved, so a restart reads the same records.
///
/// The settlement pipeline is the venue's own (the in-memory capture, its day ends, the event source, the
/// processor, the controller); the shards' closes are fed in as the matching layer emits them, and a restart is a
/// new processor and controller over the same records.
class EodCutSettlementTest {

    private static final LocalDate FRIDAY = LocalDate.of(2026, 1, 2);
    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 1, 6);
    private static final LocalDate WEDNESDAY = LocalDate.of(2026, 1, 7);
    private static final long MONDAY_YYYYMMDD = 20260105L;
    private static final LocalDate FIRST = LocalDate.of(2026, 1, 1);
    private static final Duration WAIT = Duration.ofMillis(200);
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
    @DisplayName("a date ends at its close and trading after it is the next dates")
    void aDateEndsAtItsCloseAndTradingAfterItIsTheNextDates() throws Exception {
        trade(capture, 10L);
        close(capture, MONDAY_YYYYMMDD, 0L);
        trade(capture, 99L);

        controller(capture).settle(MONDAY, FIRST);

        assertThat(quantities()).containsExactly("10", "10");
        assertThat(dir.toFile().list()).as("nothing is saved but the file").containsExactly(file().getFileName()
                .toString());
    }

    @Test
    @DisplayName("a run interrupted before its close settles the date when started again")
    void aRunInterruptedBeforeItsCloseSettlesTheDateWhenStartedAgain() throws Exception {
        trade(capture, 10L);
        // The close never came (the process stopped): the run fails and writes nothing.
        assertThatThrownBy(() -> controller(capture).settle(MONDAY, FIRST)).isInstanceOf(IllegalStateException.class);
        assertThat(dir.toFile().list()).isEmpty();

        // Started again after the restart: trading went on, then the close.
        trade(capture, 20L);
        close(capture, MONDAY_YYYYMMDD, 0L);
        trade(capture, 99L);
        controller(capture).settle(MONDAY, FIRST);

        assertThat(quantities()).containsExactly("30", "30");
    }

    @Test
    @DisplayName("a run interrupted after its close settles up to that close when started again")
    void aRunInterruptedAfterItsCloseSettlesUpToThatCloseWhenStartedAgain() throws Exception {
        trade(capture, 10L);
        close(capture, MONDAY_YYYYMMDD, 0L);
        // The process stopped before the file. Trading went on after the restart.
        trade(capture, 20L);

        controller(capture).settle(MONDAY, FIRST);

        assertThat(quantities()).as("the date ended at its close").containsExactly("10", "10");
    }

    /// T-0599 (ADR 062, section 2): each shard is a source of its own, and its fills are its date's by its own
    /// close, whatever the other shard's records are and when they came.
    @Test
    @DisplayName("each shard's fills are its date's by its own close")
    void eachShardsFillsAreItsDatesByItsOwnClose() throws Exception {
        InProcessSettlementCapture other = new InProcessSettlementCapture(new OrderContextStore());
        trade(capture, 10L);
        close(capture, MONDAY_YYYYMMDD, 0L);
        trade(capture, 99L); // after shard 0's close, before shard 1's: Tuesday's
        trade(other, 20L);
        close(other, MONDAY_YYYYMMDD, 0L);

        controller(capture, other).settle(MONDAY, FIRST);

        assertThat(quantities()).containsExactly("30", "30");
    }

    /// T-0599: a date waits for every shard's close.
    @Test
    @DisplayName("a date waits for every shard's close")
    void aDateWaitsForEveryShardsClose() {
        InProcessSettlementCapture other = new InProcessSettlementCapture(new OrderContextStore());
        close(capture, MONDAY_YYYYMMDD, 0L);

        assertThatThrownBy(() -> controller(capture, other).settle(MONDAY, FIRST))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("source 1");
        assertThat(Files.exists(file())).isFalse();
    }

    @Test
    @DisplayName("an earlier date's close does not end this one")
    void anEarlierDatesCloseDoesNotEndThisOne() {
        close(capture, 20260102L, 0L);
        trade(capture, 10L);
        RecordDayEnds days = new RecordDayEnds(capture, new BusinessCalendar());
        assertThat(days.awaitEnd(MONDAY, Duration.ofMillis(50))).isEqualTo(-1L);
        close(capture, MONDAY_YYYYMMDD, 20260102L);
        assertThat(days.awaitEnd(MONDAY, Duration.ofMillis(50))).isEqualTo(4L);
    }

    @Test
    @DisplayName("T-0523: one close of three dates gives the first the trades and the others nothing")
    void oneCloseOfThreeDatesGivesTheFirstTheTradesAndTheOthersNothing() throws Exception {
        close(capture, 20260102L, 0L); // Friday, the shard's first close
        controller(capture).settle(FRIDAY, FIRST);
        trade(capture, 10L);
        close(capture, 20260107L, 20260102L); // back after Monday and Tuesday: one close up to Wednesday
        trade(capture, 99L);
        RecordDayEnds days = new RecordDayEnds(capture, new BusinessCalendar());
        EodController controller = controller(capture);

        controller.settle(MONDAY, FIRST);
        assertThat(quantities()).as("Monday has the trades of the range").containsExactly("10", "10");
        // An in-memory capture lets go of what a settled date read: the next dates find the same end all the same.
        capture.release(days.end(MONDAY));
        controller.settle(TUESDAY, FIRST);
        controller.settle(WEDNESDAY, FIRST);
        assertThat(rows(TUESDAY)).as("Tuesday is empty").isEmpty();
        assertThat(rows(WEDNESDAY)).as("Wednesday is empty, the trade after the close is not in it").isEmpty();
    }

    @Test
    @DisplayName("T-0523: the test reset forgets the day ends read, as the records start again from 1")
    void theTestResetForgetsTheDayEndsRead() {
        close(capture, 20260102L, 0L);
        trade(capture, 10L);
        close(capture, 20260109L, 20260102L);
        RecordDayEnds days = new RecordDayEnds(capture, new BusinessCalendar());
        assertThat(days.end(LocalDate.of(2026, 1, 9))).isEqualTo(4L);
        capture.reset();
        days.reset();
        close(capture, MONDAY_YYYYMMDD, 0L);
        assertThat(days.end(MONDAY)).as("the new records' close, at position 1").isEqualTo(1L);
        assertThat(days.end(LocalDate.of(2026, 1, 9))).isEqualTo(-1L);
    }

    @Test
    @DisplayName("T-0523: a start or an already is no day end, and a first close ends its own date alone")
    void aStartOrAnAlreadyIsNoDayEnd() {
        capture.accept(new MutableMatchingEvent().eventType(EventType.DAY_CLOSED.wireValue())
                .execType(DayClose.STARTED).fillPrice(20260102L).fillQuantity(20260102L).clOrdId(""));
        capture.accept(new MutableMatchingEvent().eventType(EventType.DAY_CLOSED.wireValue())
                .execType(DayClose.ALREADY).fillPrice(MONDAY_YYYYMMDD).fillQuantity(MONDAY_YYYYMMDD).clOrdId(""));
        RecordDayEnds days = new RecordDayEnds(capture, new BusinessCalendar());
        assertThat(days.end(MONDAY)).isEqualTo(-1L);
        close(capture, 20260106L, 0L);
        assertThat(days.end(MONDAY)).as("a first close ends its own date alone").isEqualTo(-1L);
        assertThat(days.end(TUESDAY)).as("the start and the already were not kept").isEqualTo(1L);
    }

    /// T-0599 (ADR 062, section 1): an RFQ marker ends the dates after the highest earlier marker's, up to its own;
    /// the source's first marker ends its own date alone.
    @Test
    @DisplayName("an RFQ marker ends the dates after the one before it up to its own")
    void anRfqMarkerEndsTheDatesAfterTheOneBeforeItUpToItsOwn() {
        InProcessSettlementCapture rfq = new InProcessSettlementCapture(new OrderContextStore());
        rfq.acceptRfq(marker(20260102L));
        rfq.acceptRfq(marker(20260107L));
        RecordDayEnds days = new RecordDayEnds(rfq, new BusinessCalendar());

        assertThat(days.end(FRIDAY)).isEqualTo(1L);
        assertThat(days.end(MONDAY)).as("Monday ends at Wednesday's marker").isEqualTo(2L);
        assertThat(days.start(MONDAY, FIRST, null)).isEqualTo(1L);
        assertThat(days.start(TUESDAY, FIRST, null)).as("Tuesday is empty").isEqualTo(2L);
        assertThat(days.end(WEDNESDAY)).isEqualTo(2L);
        assertThat(days.end(LocalDate.of(2026, 1, 8))).as("Thursday has no marker yet").isEqualTo(-1L);
        rfq.acceptRfq(marker(20260102L)); // a re-run's
        assertThat(days.end(LocalDate.of(2026, 1, 8))).as("an older marker ends nothing").isEqualTo(-1L);
    }

    @Test
    @DisplayName("T-0523: the RFQ source's latest marker is its highest date")
    void theRfqSourcesLatestMarkerIsItsHighestDate() {
        InProcessSettlementCapture rfq = new InProcessSettlementCapture(new OrderContextStore());
        assertThat(new EodConfiguration.RfqSettlementSource(null).latestMarkerDate()).isZero();
        assertThat(source(rfq).latestMarkerDate()).isZero();
        rfq.acceptRfq(marker(20260107L));
        rfq.acceptRfq(marker(20260105L));
        assertThat(source(rfq).latestMarkerDate()).as("a re-run's older marker does not lower it")
                .isEqualTo(20260107L);
        rfq.release(rfq.lastPosition());
        assertThat(source(rfq).latestMarkerDate()).as("nor does a release of the records").isEqualTo(20260107L);
        assertThat(source(new RecordsOnly(rfq)).latestMarkerDate()).as("a durable source is read").isZero();
    }

    private static EodConfiguration.RfqSettlementSource source(final SettlementRecords records) {
        return new EodConfiguration.RfqSettlementSource(
                new EodConfiguration.Source(records, new RecordDayEnds(records, new BusinessCalendar())));
    }

    private static RfqEvent marker(final long date) {
        RfqEvent marker = mock(RfqEvent.class);
        when(marker.eventType()).thenReturn(RfqEvent.EOD_CUT);
        when(marker.price()).thenReturn(date);
        return marker;
    }

    /// A controller over shards' captures, one source each; a new one is a restart.
    private EodController controller(final InProcessSettlementCapture first,
            final InProcessSettlementCapture... others) {
        BusinessCalendar calendar = new BusinessCalendar();
        RecordDayEnds firstDays = new RecordDayEnds(first, calendar);
        EodProcessor processor = new EodProcessor(eventSource(first, firstDays), firstDays,
                new SettlementPositionAccumulator(), new CsvSettlementFormat(), dir, new EodMetrics());
        for (final InProcessSettlementCapture other : others) {
            RecordDayEnds days = new RecordDayEnds(other, calendar);
            processor.addSource(eventSource(other, days), days);
        }
        return new EodController(processor, WAIT);
    }

    private static SettlementEventSource eventSource(final SettlementRecords records, final RecordDayEnds days) {
        return new SettlementEventSource(records, () -> TradeDates.of(days.firstDates(), MONDAY));
    }

    /// One trade: a fill for each side, carrying its order's attribution (T-0271).
    private void trade(final InProcessSettlementCapture records, final long quantity) {
        long fillId = ++fillIds;
        records.accept(fill(100L + fillId, fillId, 0, BUYER, quantity));
        records.accept(fill(200L + fillId, fillId, 1, SELLER, quantity));
    }

    /// T-0523: a shard's close, from the date it had closed before.
    private static void close(final InProcessSettlementCapture records, final long date, final long before) {
        records.accept(new MutableMatchingEvent().eventType(EventType.DAY_CLOSED.wireValue()).orderId(0L)
                .execType(DayClose.CLOSED).fillPrice(date).fillQuantity(date).cumulativeQuantity(before)
                .eventSeqNo(50L).clOrdId(""));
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
