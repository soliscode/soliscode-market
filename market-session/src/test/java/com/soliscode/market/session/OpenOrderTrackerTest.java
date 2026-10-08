package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `OpenOrderTracker`: per-session open order count and notional exposure.
/// AC-PT-71, AC-PT-72, AC-PT-75 through AC-PT-78.
@Tag("unit")
class OpenOrderTrackerTest {

    // --- tryAddOrder ---

    // AC-PT-71: accept when within count limit
    @Test
    void should_addOrder_when_withinCountLimit() {
        OpenOrderTracker tracker = new OpenOrderTracker(3, -1);
        assertThat(tracker.tryAddOrder(1L, 100_000L)).isTrue();
        assertThat(tracker.tryAddOrder(2L, 100_000L)).isTrue();
        assertThat(tracker.tryAddOrder(3L, 100_000L)).isTrue();
        assertThat(tracker.getRestingCount()).isEqualTo(3);
    }

    // AC-PT-72: reject when count limit exceeded
    @Test
    void should_rejectOrder_when_countLimitExceeded() {
        OpenOrderTracker tracker = new OpenOrderTracker(2, -1);
        tracker.tryAddOrder(1L, 100_000L);
        tracker.tryAddOrder(2L, 100_000L);
        assertThat(tracker.tryAddOrder(3L, 100_000L)).isFalse();
        assertThat(tracker.getRestingCount()).isEqualTo(2);
    }

    // AC-PT-75: accept when within exposure limit
    @Test
    void should_addOrder_when_withinExposureLimit() {
        OpenOrderTracker tracker = new OpenOrderTracker(0, 500_000L);
        assertThat(tracker.tryAddOrder(1L, 200_000L)).isTrue();
        assertThat(tracker.tryAddOrder(2L, 200_000L)).isTrue();
        assertThat(tracker.getExposure()).isEqualTo(400_000L);
    }

    // AC-PT-76: reject when exposure limit exceeded
    @Test
    void should_rejectOrder_when_exposureLimitExceeded() {
        OpenOrderTracker tracker = new OpenOrderTracker(0, 500_000L);
        tracker.tryAddOrder(1L, 400_000L);
        assertThat(tracker.tryAddOrder(2L, 200_000L)).isFalse();
        // Exposure should not change on rejection
        assertThat(tracker.getExposure()).isEqualTo(400_000L);
    }

    @Test
    void should_allowUnlimited_when_bothLimitsDisabled() {
        OpenOrderTracker tracker = new OpenOrderTracker(0, -1);
        for (int i = 0; i < 100; i++) {
            assertThat(tracker.tryAddOrder(i, 1_000_000L)).isTrue();
        }
        assertThat(tracker.getRestingCount()).isEqualTo(100);
    }

    // --- removeOrder ---

    // AC-PT-77: exposure decreases on remove
    @Test
    void should_decreaseExposure_when_orderRemoved() {
        OpenOrderTracker tracker = new OpenOrderTracker(0, 500_000L);
        tracker.tryAddOrder(1L, 200_000L);
        tracker.tryAddOrder(2L, 100_000L);
        tracker.removeOrder(1L);
        assertThat(tracker.getExposure()).isEqualTo(100_000L);
        assertThat(tracker.getRestingCount()).isEqualTo(1);
    }

    @Test
    void should_doNothing_when_removingUnknownOrder() {
        OpenOrderTracker tracker = new OpenOrderTracker(0, -1);
        tracker.tryAddOrder(1L, 100_000L);
        // unknown
        tracker.removeOrder(999L);
        assertThat(tracker.getExposure()).isEqualTo(100_000L);
    }

    // --- tryReplaceOrder ---

    // AC-PT-78: replace reduces notional
    @Test
    void should_acceptReplace_when_deltaWithinLimit() {
        OpenOrderTracker tracker = new OpenOrderTracker(0, 500_000L);
        tracker.tryAddOrder(1L, 200_000L);
        tracker.tryAddOrder(2L, 200_000L);
        // Replace order 1 with lower notional
        assertThat(tracker.tryReplaceOrder(1L, 150_000L)).isTrue();
        assertThat(tracker.getExposure()).isEqualTo(350_000L);
    }

    @Test
    void should_rejectReplace_when_deltaBreachesLimit() {
        OpenOrderTracker tracker = new OpenOrderTracker(0, 500_000L);
        tracker.tryAddOrder(1L, 200_000L);
        tracker.tryAddOrder(2L, 200_000L);
        // Replace order 1 with higher notional that breaches limit
        assertThat(tracker.tryReplaceOrder(1L, 400_000L)).isFalse();
        // Exposure should not change on rejection
        assertThat(tracker.getExposure()).isEqualTo(400_000L);
    }

    @Test
    void should_treatReplaceAsAddOrder_when_orderIdUnknown() {
        OpenOrderTracker tracker = new OpenOrderTracker(0, 500_000L);
        assertThat(tracker.tryReplaceOrder(999L, 100_000L)).isTrue();
        assertThat(tracker.getExposure()).isEqualTo(100_000L);
        assertThat(tracker.getRestingCount()).isEqualTo(1);
    }

    // --- T-0221 ---

    @Test
    void replace_thatLowersTheTotal_isAccepted_evenWhenOverTheLimit() {
        OpenOrderTracker tight = new OpenOrderTracker(0, 100_000L);
        tight.restoreOrder(1L, 500_000L); // tracked from before the limit was lowered

        assertThat(tight.tryReplaceOrder(1L, 400_000L)).isTrue();
        assertThat(tight.getExposure()).isEqualTo(400_000L);
    }

    @Test
    void manyReplaces_thenRemoval_leaveTheTotalAtZero() {
        OpenOrderTracker tracker = new OpenOrderTracker(0, -1);
        tracker.tryAddOrder(1L, 100_000L);
        for (long notional = 110_000L; notional <= 200_000L; notional += 10_000L) {
            assertThat(tracker.tryReplaceOrder(1L, notional)).isTrue();
        }
        assertThat(tracker.getExposure()).isEqualTo(200_000L);

        tracker.removeOrder(1L);

        assertThat(tracker.getExposure()).isZero();
        assertThat(tracker.getRestingCount()).isZero();
    }

    @Test
    void restoreOrder_putsBackWhatWasTrackedBefore_orRemovesTheOrder() {
        OpenOrderTracker tracker = new OpenOrderTracker(0, -1);
        tracker.tryAddOrder(1L, 300_000L);
        tracker.tryReplaceOrder(1L, 700_000L);

        tracker.restoreOrder(1L, 300_000L);
        assertThat(tracker.getExposure()).isEqualTo(300_000L);

        tracker.restoreOrder(1L, -1L);
        assertThat(tracker.getExposure()).isZero();
        assertThat(tracker.notionalOf(1L)).isEqualTo(-1L);
    }
}
