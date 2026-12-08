/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0614 (ADR 066, section 9): the RFQ trades before a poller's start count in the positions, and those after the
/// journal's last end-of-day cut in the daily volume; a leg after the start is the catch-up's to count.
@Tag("unit")
class RfqTotalsRebuildTest {

    private static final int ACCOUNT = 7;
    private static final int INSTRUMENT = 3;

    @Test
    @DisplayName("legs up to the start count in positions; those since the last cut in the daily volume too")
    void legsUpToTheStartAreCounted() {
        PositionStore positions = new PositionStore();
        DailyVolumeStore volumes = new DailyVolumeStore();
        RfqTotalsRebuild rebuild = new RfqTotalsRebuild(
                new PositionFillHandler(positions, volumes, new OrderContextStore()), 40L);

        rebuild.onJournaled(leg(0, 100L), 10L);              // yesterday's buy
        rebuild.onJournaled(TestRfqEvent.of(RfqEvent.EOD_CUT), 20L);
        rebuild.onJournaled(TestRfqEvent.of(RfqEvent.INVITATION), 25L);
        rebuild.onJournaled(leg(0, 30L), 30L);               // today's buy
        rebuild.onJournaled(leg(1, 5L), 40L);                // today's sell, at the start
        rebuild.onJournaled(leg(0, 1_000L), 50L);            // after the start: the catch-up's

        assertThat(rebuild.finish()).isEqualTo(3L);
        PositionRecord position = positions.getOrCreate(ACCOUNT, INSTRUMENT);
        assertThat(position.longQty()).isEqualTo(130L);
        assertThat(position.shortQty()).isEqualTo(5L);
        assertThat(volumes.getOrCreate(ACCOUNT, INSTRUMENT).dailyCumQty()).as("since the cut").isEqualTo(35L);
    }

    @Test
    @DisplayName("a read-back's reset keeps RFQ's share: positions, and the daily volume since RFQ's last cut")
    void aResetKeepsRfqsShare() {
        PositionStore positions = new PositionStore();
        DailyVolumeStore volumes = new DailyVolumeStore();
        PositionFillHandler fills = new PositionFillHandler(positions, volumes, new OrderContextStore());
        fills.onRfqPosition(ACCOUNT, INSTRUMENT, 0, 100L);    // an earlier day's, read at the start
        fills.onRfqTrade(ACCOUNT, INSTRUMENT, 0, 20L, 10L);
        fills.onRfqDayCut();
        fills.onRfqTrade(ACCOUNT, INSTRUMENT, 1, 5L, 10L);
        positions.onFill(ACCOUNT, INSTRUMENT, 1, 999L);       // a matching fill the read-back installs again

        fills.resetKeepingRfq(() -> {
            positions.resetAll();
            volumes.resetAll();
        });

        PositionRecord position = positions.getOrCreate(ACCOUNT, INSTRUMENT);
        assertThat(position.longQty()).isEqualTo(120L);
        assertThat(position.shortQty()).isEqualTo(5L);
        assertThat(volumes.getOrCreate(ACCOUNT, INSTRUMENT).dailyCumQty()).as("since the cut").isEqualTo(5L);
    }

    private static TestRfqEvent leg(final int side, final long quantity) {
        return TestRfqEvent.of(RfqEvent.TRADE_EXECUTED).account(ACCOUNT).instrument(INSTRUMENT).side(side)
                .quantity(quantity).price(100L);
    }
}
