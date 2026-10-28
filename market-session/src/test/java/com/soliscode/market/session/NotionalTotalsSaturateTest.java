package com.soliscode.market.session;

import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Notional;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0289: a running notional total saturates instead of wrapping, so a huge notional can never
/// turn a total negative and let later orders through the limit.
@Tag("unit")
class NotionalTotalsSaturateTest {

    @Test
    void theSessionExposure_saturates_andRefusesWhatFollows() {
        OpenOrderTracker tracker = new OpenOrderTracker(1_000_000L);
        assertThat(tracker.tryAddOrder(1L, 500_000L)).isTrue();
        assertThat(tracker.tryAddOrder(2L, Notional.TOO_LARGE)).as("over the limit").isFalse();
        assertThat(tracker.getExposure()).isEqualTo(500_000L);

        OpenOrderTracker unlimited = new OpenOrderTracker(-1L);
        unlimited.tryAddOrder(1L, Long.MAX_VALUE - 10);
        unlimited.tryAddOrder(2L, 100L);
        assertThat(unlimited.getExposure()).as("saturated, not negative").isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void theFirmExposure_refusesANotionalThatWouldWrap() {
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(Map.of(10, 1_000_000L));
        assertThat(tracker.tryAddOrder(10, 1L, 900_000L)).isTrue();
        assertThat(tracker.tryAddOrder(10, 2L, Long.MAX_VALUE)).isFalse();
        assertThat(tracker.exposureOf(10)).isEqualTo(900_000L);
    }

    @Test
    void theDailyTotals_saturate_andRefuseWhatFollows() {
        DailyVolumeRecord day = new DailyVolumeRecord();
        day.addFill(10L, Long.MAX_VALUE - 5);
        day.addFill(10L, 100L);
        assertThat(day.dailyCumNotional()).isEqualTo(Long.MAX_VALUE);
        assertThat(day.checkLimits(1L, 1L, 0L, 1_000_000L)).isFalse();
    }
}
