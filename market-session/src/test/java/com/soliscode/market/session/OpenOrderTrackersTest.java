/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0260 (Feature 004 Rule N-2): open exposure is counted per session. There used to be one
/// tracker for the venue, so every session's orders counted toward the "per-session" limit.
@Tag("unit")
class OpenOrderTrackersTest {

    @Test
    @DisplayName("each session has its own limit")
    void eachSessionHasItsOwnLimit() {
        OpenOrderTrackers trackers = new OpenOrderTrackers(500_000L);

        assertThat(trackers.tryAddOrder(1, 101L, 400_000L)).isTrue();
        assertThat(trackers.tryAddOrder(2, 201L, 400_000L)).as("another session").isTrue();
        assertThat(trackers.tryAddOrder(1, 102L, 200_000L)).as("session 1 over its limit").isFalse();

        assertThat(trackers.exposureOf(1)).isEqualTo(400_000L);
        assertThat(trackers.exposureOf(2)).isEqualTo(400_000L);
        assertThat(trackers.totalExposure()).isEqualTo(800_000L);
    }

    @Test
    @DisplayName("a replace stays with the orders session and an end releases it there")
    void aReplaceStaysWithTheOrdersSessionAndAnEndReleasesItThere() {
        OpenOrderTrackers trackers = new OpenOrderTrackers(1_000_000L);
        trackers.tryAddOrder(1, 101L, 300_000L);

        assertThat(trackers.tryReplaceOrder(1, 101L, 500_000L)).isTrue();
        assertThat(trackers.notionalOf(101L)).isEqualTo(500_000L);
        assertThat(trackers.exposureOf(1)).isEqualTo(500_000L);

        trackers.removeOrder(101L);
        assertThat(trackers.exposureOf(1)).isZero();
        assertThat(trackers.notionalOf(101L)).isEqualTo(-1L);
        assertThat(trackers.ordersTracked()).isZero();
    }

    @Test
    @DisplayName("restoring puts the order back or forgets it")
    void restoringPutsTheOrderBackOrForgetsIt() {
        OpenOrderTrackers trackers = new OpenOrderTrackers(-1L);
        trackers.tryAddOrder(1, 101L, 300_000L);
        trackers.tryReplaceOrder(1, 101L, 500_000L);

        trackers.restoreOrder(101L, 300_000L);
        assertThat(trackers.exposureOf(1)).isEqualTo(300_000L);

        trackers.restoreOrder(101L, -1L);
        assertThat(trackers.exposureOf(1)).isZero();
        assertThat(trackers.ordersTracked()).isZero();

        trackers.restoreOrder(999L, 100L);
        assertThat(trackers.ordersTracked()).as("an order not counted is left alone").isZero();
    }
}
