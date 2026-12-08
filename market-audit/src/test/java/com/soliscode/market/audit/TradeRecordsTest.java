/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307 (ADR 049): what audit records of each execution.
@Tag("unit")
class TradeRecordsTest {

    private static final TradeDateFunction DATES = (instrument, ms) -> 20_251_103;

    @Test
    @DisplayName("a fill is recorded with its instrument side account and trade id")
    void aFillIsRecordedWithItsInstrumentSideAccountAndTradeId() {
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
    @DisplayName("a bust and a correction name the fill they apply to")
    void aBustAndACorrectionNameTheFillTheyApplyTo() {
        TradeRecord bust = TradeRecords.ofMatching(AuditFixtures.fill(7, 55L, 100L, 4, 1, 1L, 10L), 0, 1L, DATES);
        TradeRecord correction = TradeRecords.ofMatching(AuditFixtures.fill(8, 55L, 100L, 4, 1, 1L, 10L), 0, 2L,
                DATES);

        assertThat(bust.refTradeId()).isEqualTo(55L);
        assertThat(bust.tradeId()).isEqualTo(55L);
        assertThat(correction.refTradeId()).isEqualTo(55L);
        assertThat(correction.tradeId()).isEqualTo(55L ^ Long.MIN_VALUE);
    }

    @Test
    @DisplayName("an orders acknowledgement is not recorded")
    void anOrdersAcknowledgementIsNotRecorded() {
        assertThat(TradeRecords.ofMatching(AuditFixtures.fill(0, 0L, 100L, 4, 1, 0L, 0L), 0, 1L, DATES)).isNull();
    }

    @Test
    @DisplayName("an rfq leg is recorded as rfq with its trade id account and time")
    void anRfqLegIsRecordedAsRfqWithItsTradeIdAccountAndTime() {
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

    @Test
    @DisplayName("T-0614: an rfq leg copied from rfq's cluster carries its output record's identity")
    void anRfqLegFromRfqsClusterCarriesItsRecord() {
        RfqEvent leg = AuditFixtures.leg(77L, 3L, 5, 0, 99_000_000_000L, 1_000L);
        RfqEvent copied = new RfqEvent() {
            @Override public int eventType() { return leg.eventType(); }
            @Override public int targetSessionId() { return leg.targetSessionId(); }
            @Override public int status() { return leg.status(); }
            @Override public long rfqId() { return leg.rfqId(); }
            @Override public long quoteId() { return leg.quoteId(); }
            @Override public int instrumentId() { return leg.instrumentId(); }
            @Override public int side() { return leg.side(); }
            @Override public long price() { return leg.price(); }
            @Override public long quantity() { return leg.quantity(); }
            @Override public long tradeId() { return leg.tradeId(); }
            @Override public long recordNumber() { return 12L; }
            @Override public long logIncarnation() { return 0xABCL; }
        };
        TradeRecord r = TradeRecords.ofRfq(copied, 15, 4L, DATES);

        assertThat(r).isNotNull();
        assertThat(r.logIncarnation()).isEqualTo(0xABCL);
        assertThat(r.recordNumber()).isEqualTo(12L);
        assertThat(TradeRecords.ofRfq(leg, 15, 4L, DATES).logIncarnation()).as("off a cluster").isZero();
    }
}
