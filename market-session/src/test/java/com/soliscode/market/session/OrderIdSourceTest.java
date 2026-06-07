package com.soliscode.market.session;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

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
    void preAndPostRestartCounters_areDisjoint_withoutReseeding() throws IOException {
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
    void fallbackCounter_usedOnlyWithoutAllocator_andSeedIsIgnoredWhenAllocatorBacked()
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
}
