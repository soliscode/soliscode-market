package com.soliscode.market.audit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class TradeRecordTest {

    @Test
    void should_storeAllFields() {
        TradeRecord record = new TradeRecord(
                42L,   // orderId
                1,     // instrumentId
                0,     // side BUY
                10000L, // fillPrice
                100L,  // fillQuantity
                100L,  // cumulativeQuantity
                0L,    // leavesQuantity
                999_000_000L  // timestampNanos
        );
        assertThat(record.orderId()).isEqualTo(42L);
        assertThat(record.instrumentId()).isEqualTo(1);
        assertThat(record.side()).isEqualTo(0);
        assertThat(record.fillPrice()).isEqualTo(10000L);
        assertThat(record.fillQuantity()).isEqualTo(100L);
        assertThat(record.cumulativeQuantity()).isEqualTo(100L);
        assertThat(record.leavesQuantity()).isEqualTo(0L);
        assertThat(record.timestampNanos()).isEqualTo(999_000_000L);
    }

    @Test
    void should_holdIndependentState_when_twoRecordsCreated() {
        TradeRecord buy = new TradeRecord(1L, 1, 0, 10000L, 100L, 100L, 0L, 0L);
        TradeRecord sell = new TradeRecord(2L, 1, 1, 10000L, 100L, 100L, 0L, 0L);
        assertThat(buy.orderId()).isNotEqualTo(sell.orderId());
        assertThat(buy.side()).isEqualTo(0);
        assertThat(sell.side()).isEqualTo(1);
    }

    @Test
    void should_supportValueEquality_as_record() {
        TradeRecord r1 = new TradeRecord(1L, 1, 0, 10000L, 100L, 100L, 0L, 0L);
        TradeRecord r2 = new TradeRecord(1L, 1, 0, 10000L, 100L, 100L, 0L, 0L);
        assertThat(r1).isEqualTo(r2);
        assertThat(r1.hashCode()).isEqualTo(r2.hashCode());
    }
}
