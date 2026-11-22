/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class DealerRouterTest {

    @Test
    @DisplayName("should return per instrument dealers when configured")
    void shouldReturnPerInstrumentDealersWhenConfigured() {
        int[] dealers = {1, 2, 3};
        DealerRouter router = new DealerRouter(Map.of(1, dealers), new int[]{10, 20});
        assertThat(router.resolveEligibleDealers(1)).containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("should fallback to all dealers when no per instrument config")
    void shouldFallbackToAllDealersWhenNoPerInstrumentConfig() {
        int[] all = {10, 20};
        DealerRouter router = new DealerRouter(Map.of(), all);
        assertThat(router.resolveEligibleDealers(99)).containsExactly(10, 20);
    }

    @Test
    @DisplayName("should return empty when no dealers configured")
    void shouldReturnEmptyWhenNoDealersConfigured() {
        DealerRouter router = new DealerRouter(Map.of(), new int[]{});
        assertThat(router.resolveEligibleDealers(1)).isEmpty();
    }

    @Test
    @DisplayName("should return correct dealers for different instruments")
    void shouldReturnCorrectDealersForDifferentInstruments() {
        DealerRouter router = new DealerRouter(
                Map.of(1, new int[]{1, 2}, 2, new int[]{3, 4}),
                new int[]{99});
        assertThat(router.resolveEligibleDealers(1)).containsExactly(1, 2);
        assertThat(router.resolveEligibleDealers(2)).containsExactly(3, 4);
        assertThat(router.resolveEligibleDealers(3)).containsExactly(99);
    }
}
