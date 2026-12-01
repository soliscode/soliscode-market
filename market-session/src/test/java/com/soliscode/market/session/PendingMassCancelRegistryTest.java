/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.PendingMassCancelRegistry.PendingEntry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// Unit tests for [PendingMassCancelRegistry] (T-0164, T-0487): each mass cancel is known by itself,
/// never by its ClOrdID, and lets go only what is still its own.
@Tag("unit")
class PendingMassCancelRegistryTest {

    private final PendingMassCancelRegistry registry = new PendingMassCancelRegistry();

    private static PendingEntry entry(final String clOrdId, final long... orderIds) {
        List<long[]> orders = Arrays.stream(orderIds).mapToObj(id -> new long[] {1L, id}).toList();
        return new PendingEntry(clOrdId, '7', "AAPL", orders, 1, mock(OrderEntrySink.class));
    }

    @Test
    @DisplayName("only the last of a mass cancel's orders completes it, and each counts once")
    void onlyTheLastOrderCompletesIt() {
        PendingEntry entry = entry("Q-1", 1L, 2L, 3L);
        registry.register(entry);

        assertThat(registry.recordConfirmation(1L)).isNull();
        assertThat(registry.recordConfirmation(1L)).as("again").isNull();
        assertThat(registry.recordConfirmation(999L)).as("not its order").isNull();
        assertThat(registry.recordConfirmation(2L)).isNull();
        assertThat(registry.confirmedCount(entry)).isEqualTo(2);
        assertThat(registry.recordConfirmation(3L)).isSameAs(entry);
        assertThat(registry.confirmedCount(entry)).isEqualTo(3);
        assertThat(registry.size()).isZero();
    }

    @Test
    @DisplayName("one that is removed takes its orders with it, and no confirmation finds it")
    void oneThatIsRemovedTakesItsOrdersWithIt() {
        PendingEntry entry = entry("Q-1", 1L, 2L, 3L);
        registry.register(entry);
        registry.recordConfirmation(1L);
        registry.remove(entry);

        assertThat(registry.size()).isZero();
        assertThat(registry.recordConfirmation(2L)).isNull();
        assertThat(registry.confirmedCount(entry)).isEqualTo(1);
    }

    @Test
    @DisplayName("two with one ClOrdID and different orders are apart, also when one is removed")
    void twoWithOneClOrdIdAreApart() {
        PendingEntry first = entry("Q-1", 1L);
        PendingEntry second = entry("Q-1", 2L, 3L);
        registry.register(first);
        registry.register(second);
        registry.remove(second);

        assertThat(registry.recordConfirmation(2L)).isNull();
        assertThat(registry.recordConfirmation(1L)).isSameAs(first);
    }

    @Test
    @DisplayName("a retry of a removed one, with fewer orders, counts only its own")
    void aRetryCountsOnlyItsOwn() {
        PendingEntry failed = entry("Q-1", 1L, 2L, 3L);
        registry.register(failed);
        registry.remove(failed);
        PendingEntry retry = entry("Q-1", 1L, 3L);
        registry.register(retry);

        assertThat(registry.recordConfirmation(2L)).isNull();
        assertThat(registry.recordConfirmation(1L)).as("one of its two").isNull();
        assertThat(registry.recordConfirmation(3L)).isSameAs(retry);
    }

    @Test
    @DisplayName("an order two cover is the later one's, and removing the earlier one leaves it there (#447)")
    void anOrderTwoCoverIsTheLaterOnes() {
        PendingEntry earlier = entry("Q-1", 1L, 2L);
        PendingEntry later = entry("Q-2", 2L);
        registry.register(earlier);
        registry.register(later);
        registry.remove(earlier);

        assertThat(registry.recordConfirmation(1L)).isNull();
        assertThat(registry.recordConfirmation(2L)).isSameAs(later);
        assertThat(registry.confirmedCount(earlier)).isZero();
    }

    @Test
    @DisplayName("only one can claim it, and it can have no timer")
    void onlyOneCanClaimIt() {
        PendingEntry entry = entry("Q-1", 1L);
        entry.cancelTimeout();
        assertThat(entry.claim()).isTrue();
        assertThat(entry.claim()).isFalse();
    }
}
