package com.soliscode.market.matching;

import java.util.Objects;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class OrderEntryPoolTest {

    @Test
    void should_reportFullCapacity_afterConstruction() {
        OrderEntryPool pool = new OrderEntryPool(10);
        assertThat(pool.available()).isEqualTo(10);
        assertThat(pool.capacity()).isEqualTo(10);
    }

    @Test
    void should_claimEntry_and_decrementAvailable() {
        OrderEntryPool pool = new OrderEntryPool(5);
        OrderEntry entry = pool.claim();
        assertThat(entry).isNotNull();
        assertThat(pool.available()).isEqualTo(4);
    }

    @Test
    void should_resetEntryFields_onClaim() {
        OrderEntryPool pool = new OrderEntryPool(5);
        OrderEntry entry = Objects.requireNonNull(pool.claim());
        entry.orderId(42L).price(10000L).quantity(100L);
        pool.release(entry);

        OrderEntry reclaimed = Objects.requireNonNull(pool.claim());
        assertThat(reclaimed.orderId()).isEqualTo(0L);
        assertThat(reclaimed.price()).isEqualTo(0L);
        assertThat(reclaimed.quantity()).isEqualTo(0L);
    }

    @Test
    void should_returnNull_whenExhausted() {
        OrderEntryPool pool = new OrderEntryPool(2);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    void should_releaseAndReclaimEntry() {
        OrderEntryPool pool = new OrderEntryPool(1);
        OrderEntry entry = Objects.requireNonNull(pool.claim());
        assertThat(pool.available()).isEqualTo(0);

        pool.release(entry);
        assertThat(pool.available()).isEqualTo(1);

        OrderEntry reclaimed = pool.claim();
        assertThat(reclaimed).isNotNull();
    }

    @Test
    void should_rejectNonPositiveCapacity() {
        assertThatThrownBy(() -> new OrderEntryPool(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OrderEntryPool(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void should_returnCorrectCapacity() {
        OrderEntryPool pool = new OrderEntryPool(100);
        assertThat(pool.capacity()).isEqualTo(100);
    }

    @Test
    void should_claimAllAndExhaust() {
        int cap = 8;
        OrderEntryPool pool = new OrderEntryPool(cap);
        for (int i = 0; i < cap; i++) {
            assertThat(pool.claim()).isNotNull();
        }
        assertThat(pool.available()).isEqualTo(0);
        assertThat(pool.claim()).isNull();
    }
}
