package com.soliscode.market.matching;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0290 (ADR 046): the midpoint auction's tie-break reference is on the instrument's tick, to the
/// nearest tick and on a tie to the lower.
@Tag("unit")
class MidpointOnTickTest {

    private static final long CENT = 10_000_000L;
    private static final long TICK_256 = 3_906_250L;

    private static long mid(final long a, final long b, final long tick) {
        return MaxVolumeMidpointAuctionStrategy.midpointOnTick(a, b, tick);
    }

    @Test
    void aMidpointOnTheTick_isUnchanged() {
        assertThat(mid(100 * CENT, 104 * CENT, CENT)).isEqualTo(102 * CENT);
    }

    @Test
    void aMidpointBetweenTicks_isTheNearest_andOnATieTheLower() {
        // 1.00 and 1.01: the midpoint 1.005 is half way, so 1.00.
        assertThat(mid(100 * CENT, 101 * CENT, CENT)).isEqualTo(100 * CENT);
        // 1.00 and 1.03 in either order: 1.015 is half way, so 1.01.
        assertThat(mid(103 * CENT, 100 * CENT, CENT)).isEqualTo(101 * CENT);
        // A 1/256 tick: 99.5 and 99.5 + 3/256, midpoint 1.5 ticks up, so 1 tick up.
        long base = 99_500_000_000L;
        assertThat(mid(base, base + 3 * TICK_256, TICK_256))
                .isEqualTo(base + TICK_256);
    }

    @Test
    void aMidpointHalfAUnitAboveTheTick_roundsToTheNearer() {
        // Prices 1 unit apart around a tick of 4: 8 and 11 give 9.5, nearer 8 than 12.
        assertThat(mid(8, 11, 4)).isEqualTo(8);
        // 8 and 13 give 10.5, nearer 12.
        assertThat(mid(8, 13, 4)).isEqualTo(12);
        // 8 and 12 give 10, exactly half way: the lower.
        assertThat(mid(8, 12, 4)).isEqualTo(8);
    }

    @Test
    void aTickBelowOne_isTreatedAsOne() {
        assertThat(mid(10, 13, 0)).isEqualTo(11);
    }
}
