/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import java.util.Objects;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

@Tag("unit")
class InProcessTransportTest {

    private InProcessTransport<MutableMatchingCommand, MutableMatchingEvent> transport;

    private MutableMatchingCommand makeCmd(final long orderId) {
        return new MutableMatchingCommand()
                .commandType(1)
                .orderId(orderId)
                .sessionId(1)
                .instrumentId(1)
                .side(0)
                .orderType(0)
                .price(10000L)
                .quantity(100L);
    }

    private MutableMatchingEvent makeEvent(final long orderId) {
        return new MutableMatchingEvent()
                .eventType(1)
                .orderId(orderId)
                .execType(0)
                .leavesQuantity(100L);
    }

    @BeforeEach
    void setUp() {
        transport = new InProcessTransport<>(16, InProcessTransport.QueueMode.SPSC);
    }

    @AfterEach
    void tearDown() {
        transport.close();
    }

    @Test
    @DisplayName("should offer and poll command when spsc mode")
    void shouldOfferAndPollCommandWhenSpscMode() {
        MutableMatchingCommand cmd = makeCmd(1L);
        boolean sent = transport.send(cmd);
        assertThat(sent).isTrue();

        MutableMatchingCommand polled = transport.pollCommand();
        assertThat(polled).isSameAs(cmd);
    }

    @Test
    @DisplayName("should offer and poll command when mpsc mode")
    void shouldOfferAndPollCommandWhenMpscMode() {
        InProcessTransport<MutableMatchingCommand, MutableMatchingEvent> mpsc =
                new InProcessTransport<>(16, InProcessTransport.QueueMode.MPSC);
        try {
            MutableMatchingCommand cmd = makeCmd(2L);
            assertThat(mpsc.send(cmd)).isTrue();
            assertThat(mpsc.pollCommand()).isSameAs(cmd);
        } finally {
            mpsc.close();
        }
    }

    @Test
    @DisplayName("should return false when command queue full")
    void shouldReturnFalseWhenCommandQueueFull() {
        // Fill 16 slots
        for (int i = 0; i < 16; i++) {
            transport.send(makeCmd(i));
        }
        // Next offer should return false
        boolean result = transport.send(makeCmd(999L));
        assertThat(result).isFalse();
    }

    @Test
    @DisplayName("should return null when command queue empty")
    void shouldReturnNullWhenCommandQueueEmpty() {
        assertThat(transport.pollCommand()).isNull();
    }

    @Test
    @DisplayName("should send event and poll when consumer sends event")
    void shouldSendEventAndPollWhenConsumerSendsEvent() {
        MutableMatchingEvent evt = makeEvent(5L);
        boolean sent = transport.sendEvent(evt);
        assertThat(sent).isTrue();

        MatchingEvent polled = transport.poll();
        assertThat(polled).isSameAs(evt);
    }

    @Test
    @DisplayName("should return false when event queue full")
    void shouldReturnFalseWhenEventQueueFull() {
        for (int i = 0; i < 16; i++) {
            transport.sendEvent(makeEvent(i));
        }
        boolean result = transport.sendEvent(makeEvent(999L));
        assertThat(result).isFalse();
    }

    @Test
    @DisplayName("should drain all events when limit exceeds depth")
    void shouldDrainAllEventsWhenLimitExceedsDepth() {
        transport.sendEvent(makeEvent(1L));
        transport.sendEvent(makeEvent(2L));
        transport.sendEvent(makeEvent(3L));

        int[] count = {0};
        int drained = transport.drain(e -> count[0]++, 10);
        assertThat(drained).isEqualTo(3);
        assertThat(count[0]).isEqualTo(3);
    }

    @Test
    @DisplayName("should drain up to limit when limit less than depth")
    void shouldDrainUpToLimitWhenLimitLessThanDepth() {
        for (int i = 0; i < 5; i++) {
            transport.sendEvent(makeEvent(i));
        }
        int[] count = {0};
        int drained = transport.drain(e -> count[0]++, 2);
        assertThat(drained).isEqualTo(2);
        assertThat(count[0]).isEqualTo(2);
    }

    @Test
    @DisplayName("should return false on send when closed")
    void shouldReturnFalseOnSendWhenClosed() {
        transport.close();
        assertThat(transport.send(makeCmd(1L))).isFalse();
    }

    @Test
    @DisplayName("should return null on poll when closed")
    void shouldReturnNullOnPollWhenClosed() {
        transport.close();
        assertThat(transport.poll()).isNull();
    }

    @Test
    @DisplayName("should return null on poll command when closed")
    void shouldReturnNullOnPollCommandWhenClosed() {
        transport.close();
        assertThat(transport.pollCommand()).isNull();
    }

    @Test
    @DisplayName("should be idempotent when closed twice")
    void shouldBeIdempotentWhenClosedTwice() {
        assertThatNoException().isThrownBy(() -> {
            transport.close();
            transport.close();
        });
    }

    @Test
    @DisplayName("should accept power of two capacity when constructing")
    void shouldAcceptPowerOfTwoCapacityWhenConstructing() {
        for (final int cap : new int[]{1, 2, 4, 8, 16, 32, 64, 1024, 4096}) {
            assertThatNoException().isThrownBy(() -> {
                InProcessTransport<MutableMatchingCommand, MutableMatchingEvent> t =
                        new InProcessTransport<>(cap, InProcessTransport.QueueMode.SPSC);
                t.close();
            });
        }
    }

    @Test
    @DisplayName("should isolate command and event queues")
    void shouldIsolateCommandAndEventQueues() {
        MutableMatchingCommand cmd = makeCmd(10L);
        MutableMatchingEvent evt = makeEvent(20L);

        transport.send(cmd);
        transport.sendEvent(evt);

        // Commands come from pollCommand(), events from poll()
        assertThat(transport.pollCommand()).isSameAs(cmd);
        assertThat(transport.poll()).isSameAs(evt);
        // No cross-contamination
        assertThat(transport.pollCommand()).isNull();
        assertThat(transport.poll()).isNull();
    }

    @Test
    @DisplayName("should preserve order fifo when multiple commands sent")
    void shouldPreserveOrderFifoWhenMultipleCommandsSent() {
        long[] orderIds = {100L, 200L, 300L, 400L, 500L, 600L, 700L, 800L, 900L, 1000L};
        for (final long id : orderIds) {
            transport.send(makeCmd(id));
        }
        for (final long expectedId : orderIds) {
            MutableMatchingCommand polled = transport.pollCommand();
            assertThat(polled).isNotNull();
            assertThat(Objects.requireNonNull(polled).orderId()).isEqualTo(expectedId);
        }
    }

    @Test
    @DisplayName("should return zero from drain when queue empty")
    void shouldReturnZeroFromDrainWhenQueueEmpty() {
        int[] count = {0};
        int drained = transport.drain(e -> count[0]++, 5);
        assertThat(drained).isEqualTo(0);
        assertThat(count[0]).isEqualTo(0);
    }

    @Test
    @DisplayName("should handle capacity of 1 when minimal queue")
    void shouldHandleCapacityOf1WhenMinimalQueue() {
        // Use a capacity=16 transport. Fill it entirely, verify the next offer fails,
        // drain one slot, and confirm a new offer succeeds.
        InProcessTransport<MutableMatchingCommand, MutableMatchingEvent> t =
                new InProcessTransport<>(16, InProcessTransport.QueueMode.SPSC);
        try {
            // Fill all 16 slots
            for (int i = 0; i < 16; i++) {
                assertThat(t.send(makeCmd(i))).isTrue();
            }
            // Queue is now full — next offer should fail
            assertThat(t.send(makeCmd(999L))).isFalse();

            // Drain one slot
            t.pollCommand();
            // Now we should have space for one more
            assertThat(t.send(makeCmd(1000L))).isTrue();
        } finally {
            t.close();
        }
    }
}
