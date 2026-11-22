/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("should add order when within exposure limit")
    void shouldAddOrderWhenWithinExposureLimit() {
        OpenOrderTracker tracker = new OpenOrderTracker(500_000L);
        assertThat(tracker.tryAddOrder(1L, 200_000L)).isTrue();
        assertThat(tracker.tryAddOrder(2L, 200_000L)).isTrue();
        assertThat(tracker.getExposure()).isEqualTo(400_000L);
    }

    // AC-PT-76: reject when exposure limit exceeded
    @Test
    @DisplayName("should reject order when exposure limit exceeded")
    void shouldRejectOrderWhenExposureLimitExceeded() {
        OpenOrderTracker tracker = new OpenOrderTracker(500_000L);
        tracker.tryAddOrder(1L, 400_000L);
        assertThat(tracker.tryAddOrder(2L, 200_000L)).isFalse();
        // Exposure should not change on rejection
        assertThat(tracker.getExposure()).isEqualTo(400_000L);
    }

    @Test
    @DisplayName("should allow unlimited when both limits disabled")
    void shouldAllowUnlimitedWhenBothLimitsDisabled() {
        OpenOrderTracker tracker = new OpenOrderTracker(-1);
        for (int i = 0; i < 100; i++) {
            assertThat(tracker.tryAddOrder(i, 1_000_000L)).isTrue();
        }
        assertThat(tracker.getRestingCount()).isEqualTo(100);
    }

    // --- removeOrder ---

    // AC-PT-77: exposure decreases on remove
    @Test
    @DisplayName("should decrease exposure when order removed")
    void shouldDecreaseExposureWhenOrderRemoved() {
        OpenOrderTracker tracker = new OpenOrderTracker(500_000L);
        tracker.tryAddOrder(1L, 200_000L);
        tracker.tryAddOrder(2L, 100_000L);
        tracker.removeOrder(1L);
        assertThat(tracker.getExposure()).isEqualTo(100_000L);
        assertThat(tracker.getRestingCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("should do nothing when removing unknown order")
    void shouldDoNothingWhenRemovingUnknownOrder() {
        OpenOrderTracker tracker = new OpenOrderTracker(-1);
        tracker.tryAddOrder(1L, 100_000L);
        // unknown
        tracker.removeOrder(999L);
        assertThat(tracker.getExposure()).isEqualTo(100_000L);
    }

    // --- tryReplaceOrder ---

    // AC-PT-78: replace reduces notional
    @Test
    @DisplayName("should accept replace when delta within limit")
    void shouldAcceptReplaceWhenDeltaWithinLimit() {
        OpenOrderTracker tracker = new OpenOrderTracker(500_000L);
        tracker.tryAddOrder(1L, 200_000L);
        tracker.tryAddOrder(2L, 200_000L);
        // Replace order 1 with lower notional
        assertThat(tracker.tryReplaceOrder(1L, 150_000L)).isTrue();
        assertThat(tracker.getExposure()).isEqualTo(350_000L);
    }

    @Test
    @DisplayName("should reject replace when delta breaches limit")
    void shouldRejectReplaceWhenDeltaBreachesLimit() {
        OpenOrderTracker tracker = new OpenOrderTracker(500_000L);
        tracker.tryAddOrder(1L, 200_000L);
        tracker.tryAddOrder(2L, 200_000L);
        // Replace order 1 with higher notional that breaches limit
        assertThat(tracker.tryReplaceOrder(1L, 400_000L)).isFalse();
        // Exposure should not change on rejection
        assertThat(tracker.getExposure()).isEqualTo(400_000L);
    }

    @Test
    @DisplayName("should treat replace as add order when order id unknown")
    void shouldTreatReplaceAsAddOrderWhenOrderIdUnknown() {
        OpenOrderTracker tracker = new OpenOrderTracker(500_000L);
        assertThat(tracker.tryReplaceOrder(999L, 100_000L)).isTrue();
        assertThat(tracker.getExposure()).isEqualTo(100_000L);
        assertThat(tracker.getRestingCount()).isEqualTo(1);
    }

    // --- T-0221 ---

    @Test
    @DisplayName("replace that lowers the total is accepted even when over the limit")
    void replaceThatLowersTheTotalIsAcceptedEvenWhenOverTheLimit() {
        OpenOrderTracker tight = new OpenOrderTracker(100_000L);
        tight.restoreOrder(1L, 500_000L); // tracked from before the limit was lowered

        assertThat(tight.tryReplaceOrder(1L, 400_000L)).isTrue();
        assertThat(tight.getExposure()).isEqualTo(400_000L);
    }

    @Test
    @DisplayName("many replaces then removal leave the total at zero")
    void manyReplacesThenRemovalLeaveTheTotalAtZero() {
        OpenOrderTracker tracker = new OpenOrderTracker(-1);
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
    @DisplayName("restore order puts back what was tracked before or removes the order")
    void restoreOrderPutsBackWhatWasTrackedBeforeOrRemovesTheOrder() {
        OpenOrderTracker tracker = new OpenOrderTracker(-1);
        tracker.tryAddOrder(1L, 300_000L);
        tracker.tryReplaceOrder(1L, 700_000L);

        tracker.restoreOrder(1L, 300_000L);
        assertThat(tracker.getExposure()).isEqualTo(300_000L);

        tracker.restoreOrder(1L, -1L);
        assertThat(tracker.getExposure()).isZero();
        assertThat(tracker.notionalOf(1L)).isEqualTo(-1L);
    }
}
