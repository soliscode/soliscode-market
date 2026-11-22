/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Notional;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0308 (Feature 011 Rule RK-1, design "Trades in flight"): an RFQ trade executed and not yet
/// counted in the stores counts toward the next check, once or twice, never not at all.
@Tag("unit")
class RfqTradesInFlightTest {

    private static final int INSTRUMENT = 100;
    private static final int REQUESTER_ACCOUNT = 7;
    private static final int DEALER_ACCOUNT = 8;

    private final RfqTradesInFlight tally = new RfqTradesInFlight();
    private final RfqTradesInFlight.Sums sums = new RfqTradesInFlight.Sums();

    @Test
    @DisplayName("a trade added counts on both sides until settled")
    void aTradeAddedCountsOnBothSidesUntilSettled() {
        tally.add(1L, INSTRUMENT, REQUESTER_ACCOUNT, 0 /* buy */, DEALER_ACCOUNT, 50L, 5_000L);

        tally.read(REQUESTER_ACCOUNT, INSTRUMENT, sums);
        assertThat(sums.longQty()).isEqualTo(50L);
        assertThat(sums.shortQty()).isZero();
        assertThat(sums.notional()).isEqualTo(5_000L);
        tally.read(DEALER_ACCOUNT, INSTRUMENT, sums);
        assertThat(sums.shortQty()).isEqualTo(50L);
        assertThat(sums.quantity()).isEqualTo(50L);

        tally.settle(1L);
        tally.read(REQUESTER_ACCOUNT, INSTRUMENT, sums);
        assertThat(sums.quantity()).isZero();
        assertThat(sums.notional()).isZero();
        assertThat(tally.size()).isZero();
    }

    @Test
    @DisplayName("trades accumulate per account and instrument")
    void tradesAccumulatePerAccountAndInstrument() {
        tally.add(1L, INSTRUMENT, REQUESTER_ACCOUNT, 0, DEALER_ACCOUNT, 50L, 5_000L);
        tally.add(2L, INSTRUMENT, REQUESTER_ACCOUNT, 1 /* sell */, DEALER_ACCOUNT, 20L, 2_000L);
        tally.add(3L, INSTRUMENT + 1, REQUESTER_ACCOUNT, 0, DEALER_ACCOUNT, 99L, 9_900L);

        tally.read(REQUESTER_ACCOUNT, INSTRUMENT, sums);
        assertThat(sums.longQty()).isEqualTo(50L);
        assertThat(sums.shortQty()).isEqualTo(20L);
        assertThat(sums.notional()).isEqualTo(7_000L);

        tally.settle(1L);
        tally.read(REQUESTER_ACCOUNT, INSTRUMENT, sums);
        assertThat(sums.longQty()).isZero();
        assertThat(sums.shortQty()).isEqualTo(20L);
    }

    @Test
    @DisplayName("a settle of an unknown trade is ignored and a trade added twice counts once")
    void aSettleOfAnUnknownTradeIsIgnoredAndATradeAddedTwiceCountsOnce() {
        tally.settle(42L);
        tally.add(1L, INSTRUMENT, REQUESTER_ACCOUNT, 0, DEALER_ACCOUNT, 50L, 5_000L);
        tally.add(1L, INSTRUMENT, REQUESTER_ACCOUNT, 0, DEALER_ACCOUNT, 50L, 5_000L);

        tally.read(REQUESTER_ACCOUNT, INSTRUMENT, sums);
        assertThat(sums.longQty()).isEqualTo(50L);
        tally.settle(1L);
        tally.settle(1L);
        tally.read(REQUESTER_ACCOUNT, INSTRUMENT, sums);
        assertThat(sums.quantity()).isZero();
    }

    @Test
    @DisplayName("both sides on one account count each leg")
    void bothSidesOnOneAccountCountEachLeg() {
        tally.add(1L, INSTRUMENT, 0, 0, 0, 50L, 5_000L);

        tally.read(0, INSTRUMENT, sums);
        assertThat(sums.longQty()).isEqualTo(50L);
        assertThat(sums.shortQty()).isEqualTo(50L);
        assertThat(sums.notional()).isEqualTo(10_000L);
        tally.settle(1L);
        tally.read(0, INSTRUMENT, sums);
        assertThat(sums.notional()).isZero();
    }

    @Test
    @DisplayName("a too large sum stays too large until the trade that made it is settled")
    void aTooLargeSumStaysTooLargeUntilTheTradeThatMadeItIsSettled() {
        tally.add(1L, INSTRUMENT, REQUESTER_ACCOUNT, 0, DEALER_ACCOUNT, 1L, Notional.TOO_LARGE);
        tally.add(2L, INSTRUMENT, REQUESTER_ACCOUNT, 0, DEALER_ACCOUNT, 1L, 300L);

        tally.read(REQUESTER_ACCOUNT, INSTRUMENT, sums);
        assertThat(sums.notional()).isEqualTo(Notional.TOO_LARGE);
        tally.settle(1L);
        tally.read(REQUESTER_ACCOUNT, INSTRUMENT, sums);
        assertThat(sums.notional()).isEqualTo(300L);
    }
}
