package com.soliscode.market.session;

import java.util.Map;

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
    void should_acceptOrders_when_withinFirmExposureLimit() {
        assertThat(tracker.tryAddOrder(FIRM, 1L, 500_000L)).isTrue();
        assertThat(tracker.tryAddOrder(FIRM, 2L, 400_000L)).isTrue();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(900_000L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(500_000L);
        assertThat(tracker.notionalOf(2L)).isEqualTo(400_000L);
    }

    // AC-PT-80: firm exposure limit breach
    @Test
    void should_rejectOrder_andChangeNothing_when_firmExposureLimitBreached() {
        tracker.tryAddOrder(FIRM, 1L, 800_000L);

        assertThat(tracker.tryAddOrder(FIRM, 2L, 300_000L)).isFalse();

        assertThat(tracker.exposureOf(FIRM)).isEqualTo(800_000L);
        assertThat(tracker.notionalOf(2L)).as("a rejected order is not counted").isEqualTo(-1L);
    }

    @Test
    void should_allowUnlimited_when_noLimitConfiguredForFirm() {
        assertThat(tracker.tryAddOrder(20, 1L, 999_999_999L)).isTrue();
        assertThat(tracker.exposureOf(20)).isEqualTo(999_999_999L);
    }

    @Test
    void should_handleNullLimitsMap() {
        assertThat(new FirmOpenOrderTracker(null).tryAddOrder(FIRM, 1L, 999_999_999L)).isTrue();
    }

    @Test
    void firmZero_isNeverTracked_andAlwaysPasses() {
        assertThat(tracker.tryAddOrder(0, 1L, 999_999_999L)).isTrue();
        assertThat(tracker.tryReplaceOrder(0, 1L, 999_999_999L)).isTrue();
        tracker.restoreOrder(0, 1L, 5L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(-1L);
        assertThat(tracker.exposureOf(0)).isZero();
    }

    @Test
    void removeOrder_releasesExactlyWhatIsCountedForTheOrder() {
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
    void removeOrder_isANoOp_forAnOrderThatIsNotCounted_andIsIdempotent() {
        tracker.tryAddOrder(FIRM, 1L, 500_000L);

        tracker.removeOrder(99L);
        tracker.removeOrder(1L);
        tracker.removeOrder(1L);

        assertThat(tracker.exposureOf(FIRM)).isZero();
    }

    // --- T-0221: a cancel/replace changes the sum by the difference ---

    @Test
    void replace_changesTheSumByTheDifference_upAndDown() {
        tracker.tryAddOrder(FIRM, 1L, 600_000L);

        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 900_000L)).isTrue();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(900_000L);

        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 200_000L)).isTrue();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(200_000L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(200_000L);
    }

    @Test
    void manyReplaces_thenTheOrdersEnd_leaveTheFirmAtZero() {
        tracker.tryAddOrder(FIRM, 1L, 100_000L);
        for (long notional = 110_000L; notional <= 200_000L; notional += 10_000L) {
            assertThat(tracker.tryReplaceOrder(FIRM, 1L, notional)).isTrue();
        }
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(200_000L);

        tracker.removeOrder(1L);

        assertThat(tracker.exposureOf(FIRM)).isZero();
    }

    @Test
    void replace_isRejected_andChangesNothing_whenTheDifferenceBreachesTheLimit() {
        tracker.tryAddOrder(FIRM, 1L, 300_000L);
        tracker.tryAddOrder(FIRM, 2L, 600_000L);

        // 900,000 + (500,000 - 300,000) = 1,100,000 > 1,000,000
        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 500_000L)).isFalse();

        assertThat(tracker.exposureOf(FIRM)).isEqualTo(900_000L);
        assertThat(tracker.notionalOf(1L)).isEqualTo(300_000L);
    }

    @Test
    void replace_thatLowersTheSum_isAccepted_evenWhenTheFirmIsOverItsLimit() {
        // A firm can be over its limit when the limit was lowered after its orders were placed.
        FirmOpenOrderTracker tight = new FirmOpenOrderTracker(Map.of(FIRM, 100_000L));
        tight.restoreOrder(FIRM, 1L, 500_000L);

        assertThat(tight.tryReplaceOrder(FIRM, 1L, 400_000L)).isTrue();
        assertThat(tight.exposureOf(FIRM)).isEqualTo(400_000L);
    }

    @Test
    void replace_ofAnOrderThatIsNotCounted_countsItInFull() {
        assertThat(tracker.tryReplaceOrder(FIRM, 1L, 250_000L)).isTrue();
        assertThat(tracker.exposureOf(FIRM)).isEqualTo(250_000L);
    }

    @Test
    void restoreOrder_putsBackWhatWasCountedBefore_orRemovesTheOrder() {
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
}
