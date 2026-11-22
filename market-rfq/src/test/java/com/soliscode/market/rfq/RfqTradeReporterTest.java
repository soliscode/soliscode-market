/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqTradePrintSink;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307 (Feature 011 Rule MD-1): the RFQ engine tells market data of each trade once, with its
/// trade id, price, quantity, the requester's side as aggressor and the trade's time; only while it
/// holds its lease; a full channel drops and counts.
@Tag("unit")
class RfqTradeReporterTest {

    private record Print(int instrumentId, long tradeId, long price, long quantity, boolean buy, long nanos) {
    }

    @Test
    @DisplayName("a trade is offered with its id price size side and time")
    void aTradeIsOfferedWithItsIdPriceSizeSideAndTime() {
        List<Print> prints = new ArrayList<>();
        RfqTradePrintSink sink = (i, t, p, q, b, n) -> prints.add(new Print(i, t, p, q, b, n));
        RfqTradeReporter reporter = new RfqTradeReporter(sink, () -> true);

        reporter.reportTrade(7, 99L, 101_500_000_000L, 1_000L, true, 1_700_000_000_123L);

        assertThat(prints).containsExactly(
                new Print(7, 99L, 101_500_000_000L, 1_000L, true, 1_700_000_000_123_000_000L));
        assertThat(reporter.dropped()).isZero();
    }

    @Test
    @DisplayName("a standby prints nothing")
    void aStandbyPrintsNothing() {
        List<Print> prints = new ArrayList<>();
        AtomicBoolean held = new AtomicBoolean(false);
        RfqTradeReporter reporter = new RfqTradeReporter((i, t, p, q, b, n) -> prints.add(new Print(i, t, p, q, b, n)),
                held::get);

        reporter.reportTrade(7, 99L, 1L, 1L, false, 0L);
        held.set(true);
        reporter.reportTrade(7, 100L, 1L, 1L, false, 0L);

        assertThat(prints).extracting(Print::tradeId).containsExactly(100L);
    }

    @Test
    @DisplayName("a full channel drops the print and counts it")
    void aFullChannelDropsThePrintAndCountsIt() {
        RfqTradeReporter reporter = new RfqTradeReporter((i, t, p, q, b, n) -> false, () -> true);

        reporter.reportTrade(7, 99L, 1L, 1L, false, 0L);
        reporter.reportTrade(7, 100L, 1L, 1L, false, 0L);

        assertThat(reporter.dropped()).isEqualTo(2L);
    }
}
