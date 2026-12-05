/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `FirmOpenOrderTracker`: per-firm aggregate exposure, counted per order.
/// AC-PT-79, AC-PT-80, and the cancel/replace accounting of T-0221.
@Tag("unit")
class FirmOpenOrderTrackerTest {

    private static final int FIRM = 10;
    private final FirmOpenOrderTracker tracker = new FirmOpenOrderTracker(Map.of(FIRM, 1_000_000L));

    // AC-PT-79: firm exposure within limit
    @Test
    @DisplayName("should accept orders when within firm exposure limit")
    void shouldAcceptOrdersWhenWithinFirmExposureLimit() {
        assertThat(tracker.tryAddOrder(FIRM, 1L, 500_000L)).isTrue();
        assertThat(tracker.tryAddOrder(FIRM, 2L, 400_000L)).isTrue();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(900_000L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(500_000L);
        assertThat(tracker.notionalOf(2L)).isEqualTo(400_000L);
    }

    // AC-PT-80: firm exposure limit breach
    @Test
    @DisplayName("should reject order and change nothing when firm exposure limit breached")
    void shouldRejectOrderAndChangeNothingWhenFirmExposureLimitBreached() {
        tracker.tryAddOrder(FIRM, 1L, 800_000L);

        assertThat(tracker.tryAddOrder(FIRM, 2L, 300_000L)).isFalse();

        assertThat(tracker.exposureOf(FIRM)).isEqualTo(800_000L);
        assertThat(tracker.notionalOf(2L)).as("a rejected order is not counted").isEqualTo(-1L);
    }

    @Test
    @DisplayName("should allow unlimited when no limit configured for firm")
    void shouldAllowUnlimitedWhenNoLimitConfiguredForFirm() {
        assertThat(tracker.tryAddOrder(20, 1L, 999_999_999L)).isTrue();
        assertThat(tracker.exposureOf(20)).isEqualTo(999_999_999L);
    }

    @Test
    @DisplayName("should handle null limits map")
    void shouldHandleNullLimitsMap() {
        assertThat(new FirmOpenOrderTracker(null).tryAddOrder(FIRM, 1L, 999_999_999L)).isTrue();
    }

    @Test
    @DisplayName("firm zero is never tracked and always passes")
    void firmZeroIsNeverTrackedAndAlwaysPasses() {
        assertThat(tracker.tryAddOrder(0, 1L, 999_999_999L)).isTrue();
        assertThat(tracker.tryReplaceOrder(0, 1L, 999_999_999L)).isTrue();
        tracker.restoreOrder(0, 1L, 5L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(-1L);
        assertThat(tracker.exposureOf(0)).isZero();
    }

    @Test
    @DisplayName("remove order releases exactly what is counted for the order")
    void removeOrderReleasesExactlyWhatIsCountedForTheOrder() {
        tracker.tryAddOrder(FIRM, 1L, 500_000L);
        tracker.tryAddOrder(FIRM, 2L, 300_000L);

        tracker.removeOrder(1L);

        assertThat(tracker.exposureOf(FIRM)).isEqualTo(300_000L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(-1L);
        // Room for the full limit again once the other order goes too.
        tracker.removeOrder(2L);
        assertThat(tracker.tryAddOrder(FIRM, 3L, 1_000_000L)).isTrue();
    }

    @Test
    @DisplayName("remove order is a no op for an order that is not counted and is idempotent")
    void removeOrderIsANoOpForAnOrderThatIsNotCountedAndIsIdempotent() {
        tracker.tryAddOrder(FIRM, 1L, 500_000L);

        tracker.removeOrder(99L);
        tracker.removeOrder(1L);
        tracker.removeOrder(1L);

        assertThat(tracker.exposureOf(FIRM)).isZero();
    }

    // --- T-0221: a cancel/replace changes the sum by the difference ---

    @Test
    @DisplayName("replace changes the sum by the difference up and down")
    void replaceChangesTheSumByTheDifferenceUpAndDown() {
        tracker.tryAddOrder(FIRM, 1L, 600_000L);

        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 900_000L)).isTrue();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(900_000L);

        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 200_000L)).isTrue();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(200_000L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(200_000L);
    }

    @Test
    @DisplayName("many replaces then the orders end leave the firm at zero")
    void manyReplacesThenTheOrdersEndLeaveTheFirmAtZero() {
        tracker.tryAddOrder(FIRM, 1L, 100_000L);
        for (long notional = 110_000L; notional <= 200_000L; notional += 10_000L) {
            assertThat(tracker.tryReplaceOrder(FIRM, 1L, notional)).isTrue();
        }
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(200_000L);

        tracker.removeOrder(1L);

        assertThat(tracker.exposureOf(FIRM)).isZero();
    }

    @Test
    @DisplayName("replace is rejected and changes nothing when the difference breaches the limit")
    void replaceIsRejectedAndChangesNothingWhenTheDifferenceBreachesTheLimit() {
        tracker.tryAddOrder(FIRM, 1L, 300_000L);
        tracker.tryAddOrder(FIRM, 2L, 600_000L);

        // 900,000 + (500,000 - 300,000) = 1,100,000 > 1,000,000
        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 500_000L)).isFalse();

        assertThat(tracker.exposureOf(FIRM)).isEqualTo(900_000L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(300_000L);
    }

    @Test
    @DisplayName("replace that lowers the sum is accepted even when the firm is over its limit")
    void replaceThatLowersTheSumIsAcceptedEvenWhenTheFirmIsOverItsLimit() {
        // A firm can be over its limit when the limit was lowered after its orders were placed.
        FirmOpenOrderTracker tight = new FirmOpenOrderTracker(Map.of(FIRM, 100_000L));
        tight.restoreOrder(FIRM, 1L, 500_000L);

        assertThat(tight.tryReplaceOrder(FIRM, 1L, 400_000L)).isTrue();
        assertThat(tight.exposureOf(FIRM)).isEqualTo(400_000L);
    }

    @Test
    @DisplayName("replace of an order that is not counted counts it in full")
    void replaceOfAnOrderThatIsNotCountedCountsItInFull() {
        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 250_000L)).isTrue();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(250_000L);
    }

    @Test
    @DisplayName("restore order puts back what was counted before or removes the order")
    void restoreOrderPutsBackWhatWasCountedBeforeOrRemovesTheOrder() {
        tracker.tryAddOrder(FIRM, 1L, 300_000L);
        tracker.tryReplaceOrder(FIRM, 1L, 700_000L);

        tracker.restoreOrder(FIRM, 1L, 300_000L);
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(300_000L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(300_000L);

        // An order that was not counted before the request is not counted after its undo.
        tracker.tryAddOrder(FIRM, 2L, 100_000L);
        tracker.restoreOrder(FIRM, 2L, -1L);
        assertThat(tracker.notionalOf(2L)).isEqualTo(-1L);
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(300_000L);
    }

    // --- T-0584 (ADR 058, section 4): the other gateways' share, and the read-back ---

    @Test
    @DisplayName("T-0584: the other gateways' exposure counts toward the limit's test, and is not stored")
    void othersCountTowardTheLimitAndAreNotStored() {
        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 300_000L, 600_000L)).as("300k + 600k others <= 1M").isTrue();
        assertThat(tracker.exposureOf(FIRM)).as("only this gateway's own count").isEqualTo(300_000L);

        assertThat(tracker.tryReplaceOrder(FIRM, 2L, 200_000L, 600_000L))
                .as("300k + 200k + 600k others > 1M, though 500k alone is within it").isFalse();
        assertThat(tracker.notionalOf(2L)).isEqualTo(-1L);
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(300_000L);

        assertThat(tracker.tryReplaceOrder(FIRM, 2L, 200_000L, 0L)).as("with no others it fits").isTrue();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(500_000L);
    }

    @Test
    @DisplayName("T-0584: a replace that lowers the order passes whatever the others hold")
    void aLoweringReplacePassesWhateverTheOthersHold() {
        tracker.tryAddOrder(FIRM, 1L, 400_000L);

        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 100_000L, 5_000_000L)).isTrue();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(100_000L);
        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 150_000L, 5_000_000L)).as("a raise over the limit").isFalse();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(100_000L);
    }

    @Test
    @DisplayName("T-0584: an order read back is installed at its counted value with no limit, once per order")
    void anOrderReadBackIsInstalledWithNoLimitOncePerOrder() {
        tracker.installOrder(FIRM, 1L, 900_000L);
        tracker.installOrder(FIRM, 2L, 800_000L);
        assertThat(tracker.exposureOf(FIRM)).as("over the limit: the orders are open already").isEqualTo(1_700_000L);

        tracker.installOrder(FIRM, 1L, 900_000L);
        assertThat(tracker.exposureOf(FIRM)).as("installed again: not counted twice").isEqualTo(1_700_000L);
        tracker.installOrder(FIRM, 1L, 600_000L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(600_000L);
        assertThat(tracker.exposureOf(FIRM)).as("a new value replaces the order's").isEqualTo(1_400_000L);

        tracker.installOrder(0, 3L, 50_000L);
        tracker.installOrder(FIRM, 4L, 0L);
        assertThat(tracker.notionalOf(3L)).as("firm 0 is not tracked").isEqualTo(-1L);
        assertThat(tracker.notionalOf(4L)).as("nothing counted, nothing installed").isEqualTo(-1L);
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(1_400_000L);

        tracker.removeOrder(2L);
        assertThat(tracker.exposureOf(FIRM)).as("an installed order ends as a counted one").isEqualTo(600_000L);
    }

    @Test
    @DisplayName("T-0584: reset forgets every order and every firm's sum")
    void resetForgetsEverything() {
        tracker.tryAddOrder(FIRM, 1L, 500_000L);
        tracker.installOrder(20, 2L, 70_000L);

        tracker.reset();

        assertThat(tracker.exposureOf(FIRM)).isZero();
        assertThat(tracker.exposureOf(20)).isZero();
        assertThat(tracker.notionalOf(1L)).isEqualTo(-1L);
        assertThat(tracker.notionalOf(2L)).isEqualTo(-1L);
        assertThat(tracker.tryAddOrder(FIRM, 3L, 1_000_000L)).as("the whole limit is free again").isTrue();
    }
}
