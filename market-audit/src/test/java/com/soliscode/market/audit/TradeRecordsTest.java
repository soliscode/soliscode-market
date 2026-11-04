package com.soliscode.market.audit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307 (ADR 049): what audit records of each execution.
@Tag("unit")
class TradeRecordsTest {

    private static final TradeDateFunction DATES = (instrument, ms) -> 20_251_103;

    @Test
    void aFill_isRecorded_withItsInstrumentSideAccountAndTradeId() {
        TradeRecord r = TradeRecords.ofMatching(AuditFixtures.fill(2, 55L, 100L, 4, 1, 101_000_000_000L, 10L), 0, 9L,
                DATES);

        assertThat(r).isNotNull();
        assertThat(r.mechanismName()).isEqualTo("ORDER_BOOK");
        assertThat(r.tradeId()).isEqualTo(55L);
        assertThat(r.refTradeId()).isZero();
        assertThat(r.instrumentId()).isEqualTo(7);
        assertThat(r.side()).isEqualTo(1);
        assertThat(r.accountId()).isEqualTo(4);
        assertThat(r.transactTimeMs()).isEqualTo(AuditFixtures.T);
        assertThat(r.tradeDate()).isEqualTo(20_251_103);
        assertThat(r.position()).isEqualTo(9L);
    }

    @Test
    void aBustAndACorrection_nameTheFillTheyApplyTo() {
        TradeRecord bust = TradeRecords.ofMatching(AuditFixtures.fill(7, 55L, 100L, 4, 1, 1L, 10L), 0, 1L, DATES);
        TradeRecord correction = TradeRecords.ofMatching(AuditFixtures.fill(8, 55L, 100L, 4, 1, 1L, 10L), 0, 2L,
                DATES);

        assertThat(bust.refTradeId()).isEqualTo(55L);
        assertThat(bust.tradeId()).isEqualTo(55L);
        assertThat(correction.refTradeId()).isEqualTo(55L);
        assertThat(correction.tradeId()).isEqualTo(55L ^ Long.MIN_VALUE);
    }

    @Test
    void anOrdersAcknowledgement_isNotRecorded() {
        assertThat(TradeRecords.ofMatching(AuditFixtures.fill(0, 0L, 100L, 4, 1, 0L, 0L), 0, 1L, DATES)).isNull();
    }

    @Test
    void anRfqLeg_isRecorded_asRfq_withItsTradeIdAccountAndTime() {
        TradeRecord r = TradeRecords.ofRfq(AuditFixtures.leg(77L, 3L, 5, 0, 99_000_000_000L, 1_000L), 15, 4L, DATES);

        assertThat(r).isNotNull();
        assertThat(r.mechanismName()).isEqualTo("RFQ");
        assertThat(r.tradeId()).isEqualTo(77L);
        assertThat(r.orderId()).isEqualTo(3L);
        assertThat(r.accountId()).isEqualTo(5);
        assertThat(r.cumulativeQuantity()).isEqualTo(1_000L);
        assertThat(r.leavesQuantity()).isZero();
        assertThat(r.source()).isEqualTo(15);
    }
}
