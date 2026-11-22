/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class RfqCommandConsumerTest {

    @Test
    @DisplayName("drain invokes handler via custom drain function")
    void drainInvokesHandlerViaCustomDrainFunction() {
        List<RfqCommand> received = new ArrayList<>();
        TestRfqCommand cmd = new TestRfqCommand();
        cmd.commandType = 1;
        cmd.rfqId = 42L;

        RfqCommandConsumer consumer = new RfqCommandConsumer(
                (handler, limit) -> { handler.accept(cmd); return 1; });

        int count = consumer.drain(received::add, 10);

        assertThat(count).isEqualTo(1);
        assertThat(received).containsExactly(cmd);
    }

    @Test
    @DisplayName("drain returns zero when nothing in queue")
    void drainReturnsZeroWhenNothingInQueue() {
        MpscArrayQueue<RfqCommand> queue = new MpscArrayQueue<>(16);
        RfqCommandConsumer consumer = new RfqCommandConsumer(queue);
        List<RfqCommand> received = new ArrayList<>();

        int count = consumer.drain(received::add, 10);

        assertThat(count).isZero();
        assertThat(received).isEmpty();
    }

    @Test
    @DisplayName("drain drains from jctools queue")
    void drainDrainsFromJctoolsQueue() {
        MpscArrayQueue<RfqCommand> queue = new MpscArrayQueue<>(16);
        TestRfqCommand c1 = TestRfqCommand.quoteRequest(1L, 10, 100, 0, 50L);
        TestRfqCommand c2 = TestRfqCommand.quoteRequest(2L, 10, 100, 0, 50L);
        queue.offer(c1);
        queue.offer(c2);

        RfqCommandConsumer consumer = new RfqCommandConsumer(queue);
        List<RfqCommand> received = new ArrayList<>();

        int count = consumer.drain(received::add, 10);

        assertThat(count).isEqualTo(2);
        assertThat(received).containsExactly(c1, c2);
    }

    @Test
    @DisplayName("drain respects limit")
    void drainRespectsLimit() {
        MpscArrayQueue<RfqCommand> queue = new MpscArrayQueue<>(16);
        for (int i = 0; i < 5; i++) {
            queue.offer(TestRfqCommand.quoteRequest(i, 10, 100, 0, 1L));
        }

        RfqCommandConsumer consumer = new RfqCommandConsumer(queue);
        List<RfqCommand> received = new ArrayList<>();

        int count = consumer.drain(received::add, 3);

        assertThat(count).isEqualTo(3);
        assertThat(received).hasSize(3);
    }
}
