/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Rule RL-14: the queue's ring of message copies.
@Tag("unit")
class ThrottleQueueTest {

    private static UnsafeBuffer msg(final String text) {
        return new UnsafeBuffer(text.getBytes(StandardCharsets.US_ASCII));
    }

    private static String head(final ThrottleQueue q) {
        byte[] b = new byte[q.headLength()];
        q.headBuffer().getBytes(0, b);
        return new String(b, StandardCharsets.US_ASCII);
    }

    @Test
    @DisplayName("keeps copies in arrival order, with their type, weight and arrival times")
    void fifo() {
        ThrottleQueue q = new ThrottleQueue(2);
        UnsafeBuffer one = msg("one");
        q.add(one, 0, 3, 'D', 1.0, 10L);
        one.putByte(0, (byte) 'X');
        q.add(msg("two"), 0, 3, 'F', 0.0, 20L);
        assertThat(q.size()).isEqualTo(2);
        assertThat(head(q)).as("a copy, not the inbound buffer").isEqualTo("one");
        assertThat(q.headMessageType()).isEqualTo('D');
        assertThat(q.headWeight()).isEqualTo(1.0);
        assertThat(q.headArrivalNanos()).isEqualTo(10L);
        q.removeHead();
        assertThat(head(q)).isEqualTo("two");
        assertThat(q.publishedSize()).isEqualTo(1);
    }

    @Test
    @DisplayName("grows keeping its order, and refuses a message longer than a slot")
    void growsAndBounds() {
        ThrottleQueue q = new ThrottleQueue(2);
        q.add(msg("a"), 0, 1, 'D', 1, 0);
        q.add(msg("b"), 0, 1, 'D', 1, 0);
        q.removeHead();
        q.add(msg("c"), 0, 1, 'D', 1, 0);
        q.ensureCapacity(4);
        assertThat(q.slotCount()).isEqualTo(4);
        assertThat(head(q)).isEqualTo("b");
        q.removeHead();
        assertThat(head(q)).isEqualTo("c");
        byte[] big = new byte[ThrottleQueue.SLOT_BYTES + 1];
        assertThatThrownBy(() -> q.add(new UnsafeBuffer(big), 0, big.length, 'D', 1, 0))
                .isInstanceOf(IllegalStateException.class);
        q.clear();
        assertThat(q.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("Feature 042: keeps each request's protocol and FIXP number, also when it grows")
    void keepsProtocolAndNumber() {
        ThrottleQueue q = new ThrottleQueue(1);
        q.add(msg("a"), 0, 1, 'D', 1, 0);
        q.ensureCapacity(2);
        q.add(new QueuedRequest().set(OrderEntryProtocol.FIXP, msg("xbx"), 1, 1, 'F', 7L), 0.5, 3L);
        QueuedRequest out = new QueuedRequest();
        assertThat(q.head(out)).isSameAs(out);
        assertThat(out.protocol()).isEqualTo(OrderEntryProtocol.FIX);
        assertThat(out.seqNum()).isEqualTo(QueuedRequest.NO_SEQ_NUM);
        q.removeHead();
        q.head(out);
        assertThat(out.protocol()).isEqualTo(OrderEntryProtocol.FIXP);
        assertThat(out.seqNum()).isEqualTo(7L);
        assertThat(out.messageType()).isEqualTo('F');
        assertThat(out.offset()).isZero();
        assertThat(out.length()).isEqualTo(1);
        assertThat(head(q)).as("the frame copied from its offset").isEqualTo("b");
        assertThat(q.headWeight()).isEqualTo(0.5);
    }
}
