/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0307 (ADR 049 §5): the RFQ engine's single-producer print channel.
@Tag("unit")
final class RfqTradePrintChannelTest {

    private final List<String> drained = new ArrayList<>();
    private final RfqTradePrintChannel.Handler recorder =
            (instrumentId, tradeId, price, quantity, aggressorIsBuy, executionTimeNanos) ->
                    drained.add(instrumentId + ":" + tradeId + ":" + price + ":" + quantity + ":"
                            + aggressorIsBuy + ":" + executionTimeNanos);

    @Test
    @DisplayName("offered prints are drained in order with every field")
    void offeredPrintsAreDrainedInOrderWithEveryField() {
        RfqTradePrintChannel channel = new RfqTradePrintChannel(4);

        assertThat(channel.offer(1, 10L, 100L, 5L, true, 1000L)).isTrue();
        assertThat(channel.offer(2, 11L, 101L, 6L, false, 1001L)).isTrue();
        assertThat(channel.size()).isEqualTo(2);

        assertThat(channel.drain(recorder)).isEqualTo(2);
        assertThat(drained).containsExactly("1:10:100:5:true:1000", "2:11:101:6:false:1001");
        assertThat(channel.size()).isZero();
        assertThat(channel.drain(recorder)).isZero();
    }

    @Test
    @DisplayName("full ring drops and counts then accepts again after a drain")
    void fullRingDropsAndCountsThenAcceptsAgainAfterADrain() {
        RfqTradePrintChannel channel = new RfqTradePrintChannel(2);

        assertThat(channel.offer(1, 1L, 1L, 1L, true, 1L)).isTrue();
        assertThat(channel.offer(1, 2L, 1L, 1L, true, 1L)).isTrue();
        assertThat(channel.offer(1, 3L, 1L, 1L, true, 1L)).isFalse();
        assertThat(channel.offer(1, 4L, 1L, 1L, true, 1L)).isFalse();
        assertThat(channel.dropped()).isEqualTo(2);

        assertThat(channel.drain(recorder)).isEqualTo(2);
        assertThat(channel.offer(1, 5L, 1L, 1L, true, 1L)).isTrue();
        channel.drain(recorder);
        assertThat(drained).extracting(s -> s.split(":")[1]).containsExactly("1", "2", "5");
        assertThat(channel.dropped()).isEqualTo(2);
    }

    @Test
    @DisplayName("wraps around the ring many times")
    void wrapsAroundTheRingManyTimes() {
        RfqTradePrintChannel channel = new RfqTradePrintChannel(4);
        long next = 0;
        for (int round = 0; round < 50; round++) {
            for (int i = 0; i < 3; i++) {
                assertThat(channel.offer(round, next, next * 2, next * 3, (next & 1) == 0, next * 4)).isTrue();
                next++;
            }
            assertThat(channel.drain(recorder)).isEqualTo(3);
        }
        assertThat(drained).hasSize(150);
        for (int k = 0; k < 150; k++) {
            assertThat(drained.get(k)).endsWith(":" + k + ":" + (k * 2L) + ":" + (k * 3L) + ":"
                    + ((k & 1) == 0) + ":" + (k * 4L));
        }
        assertThat(channel.dropped()).isZero();
    }

    @Test
    @DisplayName("a throwing handler loses only that print")
    void aThrowingHandlerLosesOnlyThatPrint() {
        RfqTradePrintChannel channel = new RfqTradePrintChannel(4);
        channel.offer(1, 1L, 1L, 1L, true, 1L);
        channel.offer(1, 2L, 1L, 1L, true, 1L);

        assertThatThrownBy(() -> channel.drain((i, t, p, q, b, e) -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(channel.drain(recorder)).isEqualTo(1);
        assertThat(drained).containsExactly("1:2:1:1:true:1");
    }

    @Test
    @DisplayName("capacity must be a power of two")
    void capacityMustBeAPowerOfTwo() {
        assertThat(new RfqTradePrintChannel(8).capacity()).isEqualTo(8);
        assertThatThrownBy(() -> new RfqTradePrintChannel(6)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RfqTradePrintChannel(1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RfqTradePrintChannel(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("one producer thread and one consumer thread see every print in order")
    void oneProducerThreadAndOneConsumerThreadSeeEveryPrintInOrder() throws InterruptedException {
        RfqTradePrintChannel channel = new RfqTradePrintChannel(64);
        int total = 200_000;
        AtomicLong expected = new AtomicLong();
        AtomicLong errors = new AtomicLong();
        Thread producer = new Thread(() -> {
            for (long n = 0; n < total; ) {
                if (channel.offer((int) n, n, n + 1, n + 2, (n & 1) == 0, n + 3)) {
                    n++;
                } else {
                    Thread.onSpinWait();
                }
            }
        });
        producer.start();
        RfqTradePrintChannel.Handler check = (i, t, p, q, b, e) -> {
            long n = expected.getAndIncrement();
            if (i != (int) n || t != n || p != n + 1 || q != n + 2 || b != ((n & 1) == 0) || e != n + 3) {
                errors.incrementAndGet();
            }
        };
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (expected.get() < total && System.nanoTime() < deadline) {
            if (channel.drain(check) == 0) {
                Thread.onSpinWait();
            }
        }
        producer.join(5_000L);
        assertThat(expected.get()).isEqualTo(total);
        assertThat(errors.get()).isZero();
    }
}
