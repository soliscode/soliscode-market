/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0149 / ADR-022 — order-id counter uniqueness across a session-layer
/// restart must come from the allocator's watermark file alone: no
/// `OrderContextStore.maxOrderIdCounter()` reseeding involved.
@Tag("unit")
class OrderIdSourceTest {

    @TempDir
    @SuppressWarnings("NullAway") // @TempDir initialization
    Path dir;

    @Test
    @DisplayName("pre and post restart counters are disjoint without reseeding")
    void preAndPostRestartCountersAreDisjointWithoutReseeding() throws IOException {
        String watermark = dir.resolve("orderid-watermark").toString();

        Set<Long> preRestart = new HashSet<>();
        OrderIdAllocator a1 = new OrderIdAllocator(watermark);
        a1.open();
        OrderIdSource source1 = new OrderIdSource(a1);
        assertThat(source1.allocatorBacked()).isTrue();
        for (int i = 0; i < 5_000; i++) {
            preRestart.add(source1.next());
        }
        // Simulated crash: close WITHOUT any reseed bookkeeping.
        a1.close();

        OrderIdAllocator a2 = new OrderIdAllocator(watermark);
        a2.open();
        OrderIdSource source2 = new OrderIdSource(a2);
        for (int i = 0; i < 5_000; i++) {
            long id = source2.next();
            assertThat(preRestart.contains(id))
                    .as("post-restart counter %s must not collide with any pre-restart counter", id)
                    .isFalse();
        }
        a2.close();
    }

    @Test
    @DisplayName("fallback counter used only without allocator and seed is ignored when allocator backed")
    void fallbackCounterUsedOnlyWithoutAllocatorAndSeedIsIgnoredWhenAllocatorBacked()
            throws IOException {
        OrderIdSource fallback = new OrderIdSource(null);
        assertThat(fallback.allocatorBacked()).isFalse();
        assertThat(fallback.next()).isEqualTo(1L);
        fallback.seed(100L);
        assertThat(fallback.next()).as("seed raises the fallback floor").isEqualTo(100L);

        OrderIdAllocator a = new OrderIdAllocator(dir.resolve("wm2").toString());
        a.open();
        OrderIdSource backed = new OrderIdSource(a);
        long first = backed.next();
        backed.seed(999_999L);
        assertThat(backed.next())
                .as("seed is a no-op when allocator-backed (ADR-022 owns uniqueness)")
                .isEqualTo(first + 1);
        a.close();
    }

    /// ADR 041 (T-0092): a session process that replaces another on a different host (a cold
    /// spare) shares no watermark file with it; each raises its counter to a floor from its
    /// producer epoch, so the replacement's ids are above the replaced one's.
    @Test
    @DisplayName("a raised floor puts the next id above it with or without the allocator")
    void aRaisedFloorPutsTheNextIdAboveItWithOrWithoutTheAllocator() throws IOException {
        OrderIdSource fallback = new OrderIdSource(null);
        fallback.next();
        fallback.raiseFloor(5L << 20);
        assertThat(fallback.next()).isEqualTo((5L << 20) + 1);
        fallback.raiseFloor(3L << 20);
        assertThat(fallback.next()).as("a lower floor changes nothing").isEqualTo((5L << 20) + 2);

        OrderIdAllocator a = new OrderIdAllocator(dir.resolve("wm-floor").toString(), /* buffer */ 4L);
        a.open();
        OrderIdSource backed = new OrderIdSource(a);
        backed.next();
        backed.raiseFloor(7L << 20);
        long first = backed.next();
        for (int i = 0; i < 10; i++) {
            backed.next(); // past the forward buffer, which the floor moved
        }
        a.close();
        assertThat(first).isEqualTo((7L << 20) + 1);

        OrderIdAllocator reopened = new OrderIdAllocator(dir.resolve("wm-floor").toString(), 4L);
        reopened.open();
        assertThat(reopened.allocateNext()).as("the raised floor is durable").isGreaterThan((7L << 20) + 11);
        reopened.close();
    }
}
