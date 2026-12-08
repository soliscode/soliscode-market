/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 065 (T-0310, section 2): [RfqCommandOutbox] keeps what a full queue refuses and offers it again, in
/// order, never blocking.
@Tag("unit")
class RfqCommandOutboxTest {

    private static MutableRfqCommand command(final int type) {
        return new MutableRfqCommand().commandType(type);
    }

    @Test
    @DisplayName("a command goes straight to a queue with room")
    void aCommandGoesStraightToAQueueWithRoom() {
        BoundedRfqTransport queue = new BoundedRfqTransport(5);
        RfqCommandOutbox outbox = new RfqCommandOutbox(queue);
        assertThat(outbox.send(command(8))).isTrue();
        assertThat(queue.types()).containsExactly(8);
        assertThat(outbox.keptNow()).isZero();
        assertThat(outbox.holdsKept()).isFalse();
        assertThat(outbox.wired()).isTrue();
    }

    @Test
    @DisplayName("a full queue keeps the commands, and later ones wait behind them, in order")
    void aFullQueueKeepsTheCommandsInOrder() {
        BoundedRfqTransport queue = new BoundedRfqTransport(0);
        RfqCommandOutbox outbox = new RfqCommandOutbox(queue);
        assertThat(outbox.send(command(8))).as("kept is taken").isTrue();
        assertThat(outbox.send(command(9))).isTrue();
        assertThat(outbox.keptNow()).isEqualTo(2);
        assertThat(outbox.keptCount()).isEqualTo(2);
        assertThat(outbox.holdsKept()).isTrue();

        queue.room(1);
        assertThat(outbox.send(command(7))).isTrue();
        assertThat(queue.types()).as("the oldest first; the new one behind the one still kept").containsExactly(8);
        assertThat(outbox.flush()).isFalse();

        queue.room(5);
        assertThat(outbox.flush()).isTrue();
        assertThat(queue.types()).containsExactly(8, 9, 7);
        assertThat(outbox.holdsKept()).isFalse();
        assertThat(outbox.flush()).isTrue();
    }

    @Test
    @DisplayName("without RFQ nothing is sent or kept")
    void withoutRfqNothingIsSent() {
        RfqCommandOutbox outbox = new RfqCommandOutbox(null);
        assertThat(outbox.send(command(8))).isFalse();
        assertThat(outbox.keptNow()).isZero();
        assertThat(outbox.flush()).isTrue();
        assertThat(outbox.wired()).isFalse();
    }
}
