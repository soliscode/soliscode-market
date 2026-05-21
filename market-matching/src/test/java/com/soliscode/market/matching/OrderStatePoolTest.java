package com.soliscode.market.matching;

import java.util.Objects;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `OrderStatePool`: claim/release lifecycle, exhaustion, field reset.
@Tag("unit")
class OrderStatePoolTest {

    @Test
    void should_returnNotNull_when_poolNonEmpty() {
        OrderStatePool pool = new OrderStatePool(10);
        for (int i = 0; i < 5; i++) {
            assertThat(pool.claim()).isNotNull();
        }
    }

    @Test
    void should_returnNull_when_poolExhausted() {
        OrderStatePool pool = new OrderStatePool(2);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    void should_reuseSlot_when_releasedThenClaimed() {
        OrderStatePool pool = new OrderStatePool(1);
        OrderState first = Objects.requireNonNull(pool.claim());
        assertThat(pool.available()).isEqualTo(0);
        pool.release(first);
        assertThat(pool.available()).isEqualTo(1);
        OrderState second = pool.claim();
        assertThat(second).isNotNull();
    }

    @Test
    void should_resetFields_when_claimed() {
        OrderStatePool pool = new OrderStatePool(1);
        OrderState state = Objects.requireNonNull(pool.claim());
        state.orderId(42L).price(10000L).leavesQty(100L).cumQty(50L).firmId(7);
        pool.release(state);

        OrderState reclaimed = Objects.requireNonNull(pool.claim());
        assertThat(reclaimed.orderId()).isEqualTo(0L);
        assertThat(reclaimed.price()).isEqualTo(0L);
        assertThat(reclaimed.leavesQty()).isEqualTo(0L);
        assertThat(reclaimed.cumQty()).isEqualTo(0L);
        assertThat(reclaimed.firmId()).isEqualTo(0);
        assertThat(reclaimed.status()).isEqualTo(OrderState.WORKING);
    }

    @Test
    void should_supportFullCapacityCycling_when_claimAndRelease() {
        int capacity = 50;
        OrderStatePool pool = new OrderStatePool(capacity);
        OrderState[] states = new OrderState[capacity];

        for (int cycle = 0; cycle < 100; cycle++) {
            for (int i = 0; i < capacity; i++) {
                states[i] = Objects.requireNonNull(pool.claim());
                assertThat(states[i]).isNotNull();
            }
            assertThat(pool.available()).isEqualTo(0);

            for (int i = capacity - 1; i >= 0; i--) {
                pool.release(states[i]);
            }
            assertThat(pool.available()).isEqualTo(capacity);
        }
    }

    @Test
    void should_reportCorrectCapacity() {
        OrderStatePool pool = new OrderStatePool(100);
        assertThat(pool.capacity()).isEqualTo(100);
        assertThat(pool.available()).isEqualTo(100);
    }
}
