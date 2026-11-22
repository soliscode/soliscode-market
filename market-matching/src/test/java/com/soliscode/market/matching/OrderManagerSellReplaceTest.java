/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;

/// `OrderManager`'s cancel/replace of a resting sell order: in place when only the quantity goes
/// down, out of the ask side and back in at a new price otherwise.
@Tag("unit")
class OrderManagerSellReplaceTest {

    private static final long PX = 100_0000L;

    @Test
    @DisplayName("a sell replace that only lowers the quantity keeps the order's place in the queue")
    void aSellReplaceThatOnlyLowersTheQuantityKeepsTheOrdersPlaceInTheQueue() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(MatchingCommandFixtures.limitSell(1L, PX, 10));
        venue.apply(MatchingCommandFixtures.limitSell(2L, PX, 10));

        venue.apply(MatchingCommandFixtures.cancelReplace(1L, PX, 6).side(1));
        venue.apply(MatchingCommandFixtures.marketBuy(3L, 6));

        assertThat(venue.execTypes(1L)).containsExactly(ExecType.NEW.wireValue(), ExecType.REPLACE.wireValue(),
                ExecType.FILL.wireValue());
        assertThat(venue.fills(2L)).as("order 1 kept its place ahead of order 2").isZero();
    }

    @Test
    @DisplayName("a sell replace to a new price leaves the old level and rests at the new one")
    void aSellReplaceToANewPriceLeavesTheOldLevelAndRestsAtTheNewOne() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(MatchingCommandFixtures.limitSell(1L, PX, 10));

        venue.apply(MatchingCommandFixtures.cancelReplace(1L, PX + 100, 10).side(1));

        assertThat(venue.execTypes(1L)).containsExactly(ExecType.NEW.wireValue(), ExecType.REPLACE.wireValue());
        assertThat(venue.engine().asks().orderCount()).isEqualTo(1);
        assertThat(venue.engine().asks().bestPrice()).isEqualTo(PX + 100);
    }
}
