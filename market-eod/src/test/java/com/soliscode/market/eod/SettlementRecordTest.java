/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SettlementRecordTest {

    private static final LocalDate BDATE = LocalDate.of(2025, 1, 15);
    private static final LocalDate SDATE = LocalDate.of(2025, 1, 17);

    @Test
    @DisplayName("should store all fields")
    void shouldStoreAllFields() {
        SettlementRecord r = new SettlementRecord(BDATE, 1, 2, "AAPL", 100L, 40L, 60L, 140L, 3, SDATE);
        assertThat(r.businessDate()).isEqualTo(BDATE);
        assertThat(r.accountId()).isEqualTo(1);
        assertThat(r.instrumentId()).isEqualTo(2);
        assertThat(r.symbol()).isEqualTo("AAPL");
        assertThat(r.longQty()).isEqualTo(100L);
        assertThat(r.shortQty()).isEqualTo(40L);
        assertThat(r.netQty()).isEqualTo(60L);
        assertThat(r.grossTraded()).isEqualTo(140L);
        assertThat(r.settledFillCount()).isEqualTo(3);
        assertThat(r.settlementDate()).isEqualTo(SDATE);
    }

    @Test
    @DisplayName("should support value equality as record")
    void shouldSupportValueEqualityAsRecord() {
        SettlementRecord r1 = new SettlementRecord(BDATE, 1, 2, "AAPL", 100L, 40L, 60L, 140L, 3, SDATE);
        SettlementRecord r2 = new SettlementRecord(BDATE, 1, 2, "AAPL", 100L, 40L, 60L, 140L, 3, SDATE);
        assertThat(r1).isEqualTo(r2);
        assertThat(r1.hashCode()).isEqualTo(r2.hashCode());
    }
}
