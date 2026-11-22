/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Lifecycle tests for `OpenOrderTracker`: exposure incremented on add and decremented
/// on the three terminal events (full fill, cancel, reject). Complements the parameter-edge
/// cases in `OpenOrderTrackerTest` with end-to-end add/release sequences.
///
/// The tracker itself is event-agnostic: callers invoke `OpenOrderTracker.removeOrder(long)`
/// for any terminal transition. These tests assert that the tracker exposes the same
/// "delta returns to zero" invariant regardless of which terminal path the caller chose.
///
/// Phase 5.1 of the system test coverage plan. Maps to AC-RL-EXPREL.
@Tag("unit")
class OpenOrderTrackerLifecycleTest {

    private static final long LIMIT = 1_000_000L;

    // --- Add then release on FILL ---

    @Test
    @DisplayName("should release exposure when order fully filled")
    void shouldReleaseExposureWhenOrderFullyFilled() {
        OpenOrderTracker tracker = new OpenOrderTracker(LIMIT);
        tracker.tryAddOrder(1L, 600_000L);
        assertThat(tracker.getExposure()).isEqualTo(600_000L);

        // Caller invokes removeOrder on terminal FILL
        tracker.removeOrder(1L);

        assertThat(tracker.getExposure()).isZero();
        assertThat(tracker.getRestingCount()).isZero();
        // Released capacity should now permit a fresh add up to the full limit.
        assertThat(tracker.tryAddOrder(2L, LIMIT)).isTrue();
    }

    // --- Add then release on CANCEL ---

    @Test
    @DisplayName("should release exposure when order cancelled")
    void shouldReleaseExposureWhenOrderCancelled() {
        OpenOrderTracker tracker = new OpenOrderTracker(LIMIT);
        tracker.tryAddOrder(1L, 400_000L);
        tracker.tryAddOrder(2L, 400_000L);
        assertThat(tracker.getExposure()).isEqualTo(800_000L);

        // Cancel order 1
        tracker.removeOrder(1L);

        assertThat(tracker.getExposure()).isEqualTo(400_000L);
        assertThat(tracker.getRestingCount()).isEqualTo(1);
    }

    // --- Add then release on REJECT (caller-side rollback) ---

    @Test
    @DisplayName("should release exposure when order rejected after add")
    void shouldReleaseExposureWhenOrderRejectedAfterAdd() {
        /// Models the PreTradeValidator pattern where a tentative add is rolled back
        /// when a downstream check rejects the order.
        OpenOrderTracker tracker = new OpenOrderTracker(LIMIT);
        tracker.tryAddOrder(1L, 700_000L);
        // Downstream check fails — caller rolls back.
        tracker.removeOrder(1L);

        assertThat(tracker.getExposure()).isZero();
        assertThat(tracker.getRestingCount()).isZero();
    }

    // --- Mixed lifecycle: many adds, partial releases ---

    @Test
    @DisplayName("should track exposure correctly across mixed lifecycle")
    void shouldTrackExposureCorrectlyAcrossMixedLifecycle() {
        OpenOrderTracker tracker = new OpenOrderTracker(LIMIT);
        tracker.tryAddOrder(1L, 200_000L);
        tracker.tryAddOrder(2L, 300_000L);
        tracker.tryAddOrder(3L, 100_000L);
        assertThat(tracker.getExposure()).isEqualTo(600_000L);

        // Order 2 fully fills
        tracker.removeOrder(2L);
        // Order 1 cancelled
        tracker.removeOrder(1L);
        // Order 3 still resting
        assertThat(tracker.getExposure()).isEqualTo(100_000L);
        assertThat(tracker.getRestingCount()).isEqualTo(1);

        // Add a fresh order — capacity returned by the two releases is reusable.
        assertThat(tracker.tryAddOrder(4L, 850_000L)).isTrue();
        assertThat(tracker.getExposure()).isEqualTo(950_000L);
    }

    // --- Reject does not change exposure when add itself fails ---

    @Test
    @DisplayName("should not change exposure when add rejected due to limit")
    void shouldNotChangeExposureWhenAddRejectedDueToLimit() {
        OpenOrderTracker tracker = new OpenOrderTracker(LIMIT);
        tracker.tryAddOrder(1L, 900_000L);
        // Second add would exceed limit and is rejected — must NOT consume capacity.
        assertThat(tracker.tryAddOrder(2L, 200_000L)).isFalse();
        assertThat(tracker.getExposure()).isEqualTo(900_000L);
        assertThat(tracker.getRestingCount()).isEqualTo(1);
        // Removing the unknown rejected id is a no-op.
        tracker.removeOrder(2L);
        assertThat(tracker.getExposure()).isEqualTo(900_000L);
    }
}
