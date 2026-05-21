package com.soliscode.market.session;

import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Cancel/replace exposure tests for `FirmOpenOrderTracker`: verify that the firm-level
/// running sum is recomputed correctly when an order is replaced (with both upward and downward
/// notional deltas) and when an order is cancelled mid-stream.
///
/// Phase 5.1 of the system test coverage plan. Maps to AC-RL-EXPREL.
@Tag("unit")
class FirmOpenOrderTrackerCancelReplaceTest {

    private static final int FIRM = 10;
    private static final long LIMIT = 1_000_000L;

    private FirmOpenOrderTracker newTracker() {
        return new FirmOpenOrderTracker(Map.of(FIRM, LIMIT));
    }

    // --- Replace decreases notional ---

    @Test
    void should_recomputeRunningSum_when_replaceLowersNotional() {
        FirmOpenOrderTracker tracker = newTracker();
        tracker.tryAddOrder(FIRM, 800_000L);

        // Replace from 800_000 → 300_000 (delta -500_000). Running sum: 800_000 - 500_000 = 300_000.
        assertThat(tracker.tryReplaceOrder(FIRM, 800_000L, 300_000L)).isTrue();

        // After release the firm should have 700_000 of headroom available again.
        assertThat(tracker.tryAddOrder(FIRM, 700_000L)).isTrue();
        // But not a single token more.
        assertThat(tracker.tryAddOrder(FIRM, 1L)).isFalse();
    }

    // --- Replace increases notional within limit ---

    @Test
    void should_recomputeRunningSum_when_replaceRaisesNotionalWithinLimit() {
        FirmOpenOrderTracker tracker = newTracker();
        tracker.tryAddOrder(FIRM, 200_000L);

        // Replace 200_000 → 600_000 (delta +400_000). Running sum: 200_000 + 400_000 = 600_000.
        assertThat(tracker.tryReplaceOrder(FIRM, 200_000L, 600_000L)).isTrue();

        // Headroom is now 400_000.
        assertThat(tracker.tryAddOrder(FIRM, 400_000L)).isTrue();
        assertThat(tracker.tryAddOrder(FIRM, 1L)).isFalse();
    }

    // --- Replace increase that breaches limit must NOT mutate running sum ---

    @Test
    void should_leaveRunningSumUnchanged_when_replaceBreachesLimit() {
        FirmOpenOrderTracker tracker = newTracker();
        tracker.tryAddOrder(FIRM, 600_000L);
        tracker.tryAddOrder(FIRM, 300_000L);
        // Running sum 900_000.

        // Try to replace the 300_000 leg with 800_000. Delta +500_000 → projected 1_400_000 > 1M.
        assertThat(tracker.tryReplaceOrder(FIRM, 300_000L, 800_000L)).isFalse();

        // Verify running sum unchanged: only 100_000 of headroom remains.
        assertThat(tracker.tryAddOrder(FIRM, 100_000L)).isTrue();
        assertThat(tracker.tryAddOrder(FIRM, 1L)).isFalse();
    }

    // --- Cancel after replace cycle ---

    @Test
    void should_releaseFullExposure_when_replacedOrderIsCancelled() {
        FirmOpenOrderTracker tracker = newTracker();
        tracker.tryAddOrder(FIRM, 400_000L);
        tracker.tryReplaceOrder(FIRM, 400_000L, 700_000L);
        // Running sum 700_000.

        // Cancel: caller passes the *current* notional (the post-replace value). Decrement by 700_000.
        tracker.removeOrder(FIRM, 700_000L);

        // Full headroom restored.
        assertThat(tracker.tryAddOrder(FIRM, LIMIT)).isTrue();
    }

    // --- Mixed multi-order replace sequence ---

    @Test
    void should_handleInterleavedReplaceAndCancel_acrossOrders() {
        FirmOpenOrderTracker tracker = newTracker();
        // sum 300_000
        tracker.tryAddOrder(FIRM, 300_000L);
        // sum 700_000
        tracker.tryAddOrder(FIRM, 400_000L);

        // Replace first leg up by 200_000 → sum 900_000
        assertThat(tracker.tryReplaceOrder(FIRM, 300_000L, 500_000L)).isTrue();

        // Cancel second leg → sum 500_000
        tracker.removeOrder(FIRM, 400_000L);

        // Headroom is 500_000.
        assertThat(tracker.tryAddOrder(FIRM, 500_000L)).isTrue();
        assertThat(tracker.tryAddOrder(FIRM, 1L)).isFalse();
    }
}
