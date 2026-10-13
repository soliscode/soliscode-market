package com.soliscode.market.eod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.EodCutEvent;
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.FillEvent;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class ContinuousSettlementJobTest {

    private static final LocalDate TODAY = LocalDate.of(2025, 3, 10);

    private Path tempDir;
    private SettlementPositionAccumulator accumulator;
    private CsvSettlementFormat format;
    private BusinessCalendar calendar;
    private EodMetrics metrics;
    private ListEventSource eventSource;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
        accumulator = new SettlementPositionAccumulator();
        format = new CsvSettlementFormat();
        calendar = new BusinessCalendar();
        metrics = new EodMetrics();
        eventSource = new ListEventSource();
    }

    private ContinuousSettlementJob job(final Map<Integer, Integer> lagMap) {
        return new ContinuousSettlementJob(
            eventSource, accumulator, format, calendar, tempDir, lagMap, metrics);
    }

    @Test
    void should_includesFill_whenSettlementDateIsToday() throws IOException {
        // T+0 instrument: execution date = today → settles today
        long executionDateYYYYMMDD = 20250310L;
        eventSource.events.add(new FillEvent(1L, 100L, 1, 42, 0, 10000L, 100L, executionDateYYYYMMDD));
        eventSource.events.add(new EodCutEvent(2L, 20250310L, System.nanoTime()));

        job(Map.of(42, 0)).run(TODAY);

        Path outputFile = tempDir.resolve("continuous-settlement-" + TODAY + ".csv");
        assertThat(outputFile).exists();
        String content = Files.readString(outputFile);
        assertThat(content).contains("100");
    }

    @Test
    void should_deferFill_whenSettlementDateIsFuture() throws IOException {
        // T+2 instrument, execution = today → settles in 2 days → NOT included today
        long executionDateYYYYMMDD = 20250310L;
        eventSource.events.add(new FillEvent(1L, 100L, 1, 42, 0, 10000L, 200L, executionDateYYYYMMDD));
        eventSource.events.add(new EodCutEvent(2L, 20250310L, System.nanoTime()));

        job(Map.of(42, 2)).run(TODAY);

        Path outputFile = tempDir.resolve("continuous-settlement-" + TODAY + ".csv");
        assertThat(outputFile).exists();
        String content = Files.readString(outputFile);
        // Header only, no data rows with qty 200
        assertThat(content).doesNotContain("200");
    }

    @Test
    void should_applyBust_removingFilledPosition() throws IOException {
        // Fill qty=100 buy side, then bust it → net position = 0, file still written (header only)
        long executionDateYYYYMMDD = 20250310L;
        eventSource.events.add(new FillEvent(1L, 100L, 1, 42, 0, 10000L, 100L, executionDateYYYYMMDD));
        eventSource.events.add(new BustEvent(2L, 1L, 1, 42, 0, 10000L, 100L));
        eventSource.events.add(new EodCutEvent(3L, 20250310L, System.nanoTime()));

        job(Map.of(42, 0)).run(TODAY);

        Path outputFile = tempDir.resolve("continuous-settlement-" + TODAY + ".csv");
        assertThat(outputFile).exists();
        // After bust, net is zero — accumulator omits zero rows
        String content = Files.readString(outputFile);
        // Only the header line and the trailer; no data rows
        long lineCount = content.lines().filter(l -> !l.isBlank()).count();
        assertThat(lineCount).isEqualTo(2);
        assertThat(content).endsWith("TRAILER,RecordCount=0,ControlSum=0\n");
    }

    @Test
    void should_stopAccumulation_atEodCutEvent() throws IOException {
        // fill, cut, fill → only pre-cut fill is processed
        long executionDateYYYYMMDD = 20250310L;
        eventSource.events.add(new FillEvent(1L, 100L, 1, 42, 0, 10000L, 50L, executionDateYYYYMMDD));
        eventSource.events.add(new EodCutEvent(2L, 20250310L, System.nanoTime()));
        eventSource.events.add(new FillEvent(3L, 101L, 2, 42, 0, 10000L, 999L, executionDateYYYYMMDD));

        job(Map.of(42, 0)).run(TODAY);

        Path outputFile = tempDir.resolve("continuous-settlement-" + TODAY + ".csv");
        assertThat(outputFile).exists();
        String content = Files.readString(outputFile);
        // The pre-cut fill (qty 50) is included; the post-cut fill (qty 999) is not
        assertThat(content).contains("50");
        assertThat(content).doesNotContain("999");
    }

    /// AC-EOD-18 with the venue's trading calendar (T-0240 / ADR-040): a fill whose settlement
    /// date would fall on a closed date settles on the next trading day instead.
    @Test
    void should_deferFill_pastAHolidayOfTheTradingCalendar() throws IOException {
        // Friday 2025-03-07 is closed. A T+1 fill of Thursday 2025-03-06 settles on Monday
        // 2025-03-10 (TODAY), not on the Friday.
        java.time.LocalDate holiday = java.time.LocalDate.of(2025, 3, 7);
        calendar = new BusinessCalendar(date ->
                com.soliscode.market.api.TradingCalendar.WEEKDAYS.isTradingDay(date) && !date.equals(holiday));
        eventSource.events.add(new FillEvent(1L, 100L, 1, 42, 0, 10000L, 321L, 20250306L));
        eventSource.events.add(new EodCutEvent(2L, 20250310L, System.nanoTime()));

        job(Map.of(42, 1)).run(TODAY);

        String content = Files.readString(tempDir.resolve("continuous-settlement-" + TODAY + ".csv"));
        assertThat(content).as("settles today, the first trading day after the holiday").contains("321");
    }

    @Test
    void should_useDefaultLag_forUnknownInstrument() throws IOException {
        // Instrument 99 not in lag map → defaults to 2 days
        // Execution date must be 2 business days before today (Mon 2025-03-10, so exec = Thu 2025-03-06 = T+2 = Mon)
        // TODAY=2025-03-10 (Monday); 2 biz days back: Thu 2025-03-06
        long executionDateYYYYMMDD = 20250306L;
        eventSource.events.add(new FillEvent(1L, 100L, 5, 99, 0, 10000L, 75L, executionDateYYYYMMDD));
        eventSource.events.add(new EodCutEvent(2L, 20250310L, System.nanoTime()));

        // no entry for instrument 99 → default lag = 2
        // settlementDate(2025-03-06, 2) = 2025-03-10 = TODAY → included
        job(Map.of()).run(TODAY);

        Path outputFile = tempDir.resolve("continuous-settlement-" + TODAY + ".csv");
        assertThat(outputFile).exists();
        String content = Files.readString(outputFile);
        assertThat(content).contains("75");
    }

    @Test
    void should_not_throw_whenOutputDirDoesNotExist() {
        Path nonExistentDir = tempDir.resolve("does-not-exist");
        ContinuousSettlementJob brokenJob = new ContinuousSettlementJob(
            eventSource, accumulator, format, calendar, nonExistentDir, Map.of(), metrics);

        // Should not throw — IOException is caught internally
        brokenJob.run(TODAY);
    }

    @Test
    void should_notIncludeFill_whenItMaturedOnAnEarlierDay() throws IOException {
        // Wednesday 2025-03-05 + 2 business days = Friday 2025-03-07: matured before TODAY (Monday).
        eventSource.events.add(new FillEvent(1L, 100L, 1, 42, 0, 10000L, 111L, 20250305L));
        // Thursday 2025-03-06 + 2 = Monday 2025-03-10: matures TODAY.
        eventSource.events.add(new FillEvent(2L, 101L, 1, 42, 0, 10000L, 222L, 20250306L));
        job(Map.of(42, 2)).run(TODAY);

        String content = Files.readString(tempDir.resolve("continuous-settlement-" + TODAY + ".csv"));
        assertThat(content).contains(",222,0,222,222,1,").doesNotContain("111").doesNotContain("333");
    }

    @Test
    void should_ignoreBustAndCorrection_ofAFillThatDoesNotMatureToday() throws IOException {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 42, 0, 10000L, 111L, 20250305L));
        eventSource.events.add(new FillEvent(2L, 101L, 1, 42, 0, 10000L, 222L, 20250306L));
        eventSource.events.add(new BustEvent(3L, 1L, 1, 42, 0, 10000L, 111L));
        eventSource.events.add(new CorrectionEvent(4L, 1L, 1, 42, 0, 10000L, 111L, 10000L, 5L));
        job(Map.of(42, 2)).run(TODAY);

        String content = Files.readString(tempDir.resolve("continuous-settlement-" + TODAY + ".csv"));
        assertThat(content).contains(",222,0,222,222,1,");
    }

    @Test
    void should_applyCorrection_ofAFillThatMaturesToday() throws IOException {
        eventSource.events.add(new FillEvent(2L, 101L, 1, 42, 0, 10000L, 222L, 20250306L));
        eventSource.events.add(new CorrectionEvent(4L, 2L, 1, 42, 0, 10000L, 222L, 10000L, 200L));
        job(Map.of(42, 2)).run(TODAY);

        String content = Files.readString(tempDir.resolve("continuous-settlement-" + TODAY + ".csv"));
        assertThat(content).contains(",200,0,200,200,1,");
    }

    static class ListEventSource implements EodEventSource {
        final List<Object> events = new ArrayList<>();
        private int index = 0;
        private long position = 0;

        @Override
        public void seekTo(final long pos) {
            index = (int) Math.max(0, pos);
        }

        @Override
        public boolean hasNext(final long maxSeqNo) {
            return index < events.size();
        }

        @Override
        public Object next() {
            if (index >= events.size()) {
                throw new java.util.NoSuchElementException("no more events");
            }
            position = index;
            return events.get(index++);
        }

        @Override
        public long currentPosition() {
            return position;
        }

        @Override
        public void close() {}
    }
}
