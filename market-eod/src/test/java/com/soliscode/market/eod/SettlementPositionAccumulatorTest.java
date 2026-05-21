package com.soliscode.market.eod;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.FillEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

@Tag("unit")
class SettlementPositionAccumulatorTest {

    private static final LocalDate BDATE = LocalDate.of(2025, 1, 15);
    private static final LocalDate SDATE = LocalDate.of(2025, 1, 17);

    private SettlementPositionAccumulator acc;

    @BeforeEach
    void setUp() {
        acc = new SettlementPositionAccumulator();
    }

    private FillEvent buyFill(final int accountId, final int instrumentId, final long qty) {
        return new FillEvent(1L, 1L, accountId, instrumentId, 0, 10000L, qty, 20250115L);
    }

    private FillEvent sellFill(final int accountId, final int instrumentId, final long qty) {
        return new FillEvent(2L, 2L, accountId, instrumentId, 1, 10000L, qty, 20250115L);
    }

    @Test
    void should_returnEmptyList_when_noEventsAccumulated() {
        List<SettlementRecord> records = acc.buildRecords(BDATE, SDATE);
        assertThat(records).isEmpty();
    }

    @Test
    void should_accumulateBuyFill_into_longQty() {
        acc.accumulateFill(buyFill(1, 1, 100L));
        List<SettlementRecord> records = acc.buildRecords(BDATE, SDATE);
        assertThat(records).hasSize(1);
        SettlementRecord r = records.get(0);
        assertThat(r.longQty()).isEqualTo(100L);
        assertThat(r.shortQty()).isEqualTo(0L);
    }

    @Test
    void should_accumulateSellFill_into_shortQty() {
        acc.accumulateFill(sellFill(1, 1, 50L));
        List<SettlementRecord> records = acc.buildRecords(BDATE, SDATE);
        assertThat(records).hasSize(1);
        SettlementRecord r = records.get(0);
        assertThat(r.shortQty()).isEqualTo(50L);
        assertThat(r.longQty()).isEqualTo(0L);
    }

    @Test
    void should_computeNetQty_correctly() {
        acc.accumulateFill(buyFill(1, 1, 100L));
        acc.accumulateFill(sellFill(1, 1, 30L));
        SettlementRecord r = acc.buildRecords(BDATE, SDATE).get(0);
        assertThat(r.netQty()).isEqualTo(70L);
    }

    @Test
    void should_computeGrossTraded_correctly() {
        acc.accumulateFill(buyFill(1, 1, 100L));
        acc.accumulateFill(sellFill(1, 1, 40L));
        SettlementRecord r = acc.buildRecords(BDATE, SDATE).get(0);
        assertThat(r.grossTraded()).isEqualTo(140L);
    }

    @Test
    void should_countFills_in_settledFillCount() {
        acc.accumulateFill(buyFill(1, 1, 100L));
        acc.accumulateFill(buyFill(1, 1, 50L));
        acc.accumulateFill(sellFill(1, 1, 30L));
        SettlementRecord r = acc.buildRecords(BDATE, SDATE).get(0);
        assertThat(r.settledFillCount()).isEqualTo(3);
    }

    @Test
    void should_trackSeparateRecords_when_differentAccounts() {
        acc.accumulateFill(buyFill(1, 1, 100L));
        acc.accumulateFill(buyFill(2, 1, 200L));
        List<SettlementRecord> records = acc.buildRecords(BDATE, SDATE);
        assertThat(records).hasSize(2);
    }

    @Test
    void should_trackSeparateRecords_when_differentInstruments() {
        acc.accumulateFill(buyFill(1, 1, 100L));
        acc.accumulateFill(buyFill(1, 2, 50L));
        List<SettlementRecord> records = acc.buildRecords(BDATE, SDATE);
        assertThat(records).hasSize(2);
    }

    @Test
    void should_reverseFill_when_bustApplied() {
        acc.accumulateFill(buyFill(1, 1, 100L));
        BustEvent bust = new BustEvent(3L, 1L, 1, 1, 0, 10000L, 100L);
        acc.applyBust(bust);
        // Position should be 0 on both sides; buildRecords omits zero-activity pairs
        List<SettlementRecord> records = acc.buildRecords(BDATE, SDATE);
        assertThat(records).isEmpty();
    }

    @Test
    void should_ignoreUnknownBust_when_noAccumulatorExists() {
        BustEvent bust = new BustEvent(3L, 1L, 99, 99, 0, 10000L, 50L);
        // Must not throw
        assertThatCode(() -> acc.applyBust(bust)).doesNotThrowAnyException();
    }

    @Test
    void should_applyCorrectionDelta_when_correctionReceived() {
        // Accumulate original buy of 100, then correct to 80
        acc.accumulateFill(buyFill(1, 1, 100L));
        CorrectionEvent correction = new CorrectionEvent(4L, 1L, 1, 1, 0, 10000L, 100L, 10000L, 80L);
        acc.applyCorrection(correction);
        SettlementRecord r = acc.buildRecords(BDATE, SDATE).get(0);
        assertThat(r.longQty()).isEqualTo(80L);
    }

    @Test
    void should_clearAllPositions_after_reset() {
        acc.accumulateFill(buyFill(1, 1, 100L));
        acc.reset();
        assertThat(acc.buildRecords(BDATE, SDATE)).isEmpty();
    }

    @Test
    void should_storeBusinessDateAndSettlementDate_in_record() {
        acc.accumulateFill(buyFill(1, 1, 100L));
        SettlementRecord r = acc.buildRecords(BDATE, SDATE).get(0);
        assertThat(r.businessDate()).isEqualTo(BDATE);
        assertThat(r.settlementDate()).isEqualTo(SDATE);
    }
}
