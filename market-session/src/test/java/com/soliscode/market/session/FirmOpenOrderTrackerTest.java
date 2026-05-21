package com.soliscode.market.session;

import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `FirmOpenOrderTracker`: per-firm aggregate exposure.
/// AC-PT-79, AC-PT-80.
@Tag("unit")
class FirmOpenOrderTrackerTest {

    // AC-PT-79: firm exposure within limit
    @Test
    void should_acceptOrder_when_withinFirmExposureLimit() {
        Map<Integer, Long> limits = Map.of(10, 1_000_000L);
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(limits);
        assertThat(tracker.tryAddOrder(10, 500_000L)).isTrue();
        assertThat(tracker.tryAddOrder(10, 400_000L)).isTrue();
    }

    // AC-PT-80: firm exposure limit breach
    @Test
    void should_rejectOrder_when_firmExposureLimitBreached() {
        Map<Integer, Long> limits = Map.of(10, 1_000_000L);
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(limits);
        tracker.tryAddOrder(10, 800_000L);
        assertThat(tracker.tryAddOrder(10, 300_000L)).isFalse();
    }

    @Test
    void should_allowUnlimited_when_noLimitConfiguredForFirm() {
        Map<Integer, Long> limits = Map.of(10, 1_000_000L);
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(limits);
        // firmId 20 has no limit
        assertThat(tracker.tryAddOrder(20, 999_999_999L)).isTrue();
    }

    @Test
    void should_alwaysAccept_when_firmIdIsZero() {
        Map<Integer, Long> limits = Map.of(10, 100L);
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(limits);
        assertThat(tracker.tryAddOrder(0, 999_999_999L)).isTrue();
    }

    @Test
    void should_decreaseExposure_when_orderRemoved() {
        Map<Integer, Long> limits = Map.of(10, 1_000_000L);
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(limits);
        tracker.tryAddOrder(10, 500_000L);
        tracker.removeOrder(10, 500_000L);
        // Now we should be able to add up to 1M again
        assertThat(tracker.tryAddOrder(10, 1_000_000L)).isTrue();
    }

    @Test
    void should_doNothing_when_removingFromFirmIdZero() {
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(Map.of());
        // no-op
        tracker.removeOrder(0, 100_000L);
    }

    @Test
    void should_notGoNegative_when_removeExceedsRunningSum() {
        Map<Integer, Long> limits = Map.of(10, 1_000_000L);
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(limits);
        tracker.tryAddOrder(10, 100L);
        // more than running sum
        tracker.removeOrder(10, 200L);
        // Should be clamped to 0, not negative
        assertThat(tracker.tryAddOrder(10, 1_000_000L)).isTrue();
    }

    // --- tryReplaceOrder ---

    @Test
    void should_acceptReplace_when_deltaWithinLimit() {
        Map<Integer, Long> limits = Map.of(10, 1_000_000L);
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(limits);
        tracker.tryAddOrder(10, 600_000L);
        assertThat(tracker.tryReplaceOrder(10, 600_000L, 500_000L)).isTrue();
    }

    @Test
    void should_rejectReplace_when_deltaBreachesLimit() {
        Map<Integer, Long> limits = Map.of(10, 1_000_000L);
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(limits);
        tracker.tryAddOrder(10, 800_000L);
        // runningSum=800K, delta=900K-200K=700K, projected=800K+700K=1.5M > 1M
        assertThat(tracker.tryReplaceOrder(10, 200_000L, 900_000L)).isFalse();
    }

    @Test
    void should_alwaysAcceptReplace_when_firmIdIsZero() {
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(Map.of());
        assertThat(tracker.tryReplaceOrder(0, 100L, 999_999_999L)).isTrue();
    }

    @Test
    void should_handleNullLimitsMap() {
        FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(null);
        assertThat(tracker.tryAddOrder(10, 999_999_999L)).isTrue();
    }
}
