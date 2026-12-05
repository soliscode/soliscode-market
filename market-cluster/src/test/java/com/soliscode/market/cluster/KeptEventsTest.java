/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0513 (ADR 056, section 4, step 5) — the queue of the events that a gateway keeps while it
/// reads its state back: each comes out as it went in, in order, across chunks, and the queue
/// refuses one more than its bound.
@Tag("unit")
class KeptEventsTest {

    private static final long SHARD_TAG = 3L << 48;

    @Test
    @DisplayName("an event comes out with every field it went in with, and its record's identity")
    void anEventComesOutAsItWentIn() {
        KeptEvents kept = new KeptEvents(10);
        MutableMatchingEvent in = new MutableMatchingEvent();
        in.eventType(2).orderId(7L << 48 | 9L).execType(5).fillPrice(1_250_000L).fillQuantity(300L)
                .leavesQuantity(700L).cumulativeQuantity(300L).eventSeqNo(44L).receiptTimestampNs(111L)
                .executionTimestampNs(222L).clOrdId("ORD-é-1").fillId(98_765L).refusal(3, 4)
                .replaceFill(true).attribution(17, 2, 23);

        assertThat(kept.add(1_000L, 0xABCDL, in)).isTrue();
        assertThat(kept.isEmpty()).isFalse();
        assertThat(kept.size()).isEqualTo(1L);
        assertThat(kept.headNumber()).isEqualTo(1_000L);

        MutableMatchingEvent out = new MutableMatchingEvent();
        out.orderId(1L).clOrdId("other");
        kept.take(out, SHARD_TAG);

        assertThat(out.eventType()).isEqualTo(2);
        assertThat(out.orderId()).isEqualTo(7L << 48 | 9L);
        assertThat(out.execType()).isEqualTo(5);
        assertThat(out.fillPrice()).isEqualTo(1_250_000L);
        assertThat(out.fillQuantity()).isEqualTo(300L);
        assertThat(out.leavesQuantity()).isEqualTo(700L);
        assertThat(out.cumulativeQuantity()).isEqualTo(300L);
        assertThat(out.eventSeqNo()).isEqualTo(44L);
        assertThat(out.receiptTimestampNs()).isEqualTo(111L);
        assertThat(out.executionTimestampNs()).isEqualTo(222L);
        assertThat(out.clOrdId()).isEqualTo("ORD-é-1");
        assertThat(out.fillId()).isEqualTo(98_765L);
        assertThat(out.refusedCommandType()).isEqualTo(3);
        assertThat(out.refusalReason()).isEqualTo(4);
        assertThat(out.isReplaceFill()).isTrue();
        assertThat(out.instrumentId()).isEqualTo(17);
        assertThat(out.side()).isEqualTo(2);
        assertThat(out.accountId()).isEqualTo(23);
        assertThat(out.streamEventId()).as("the shard and the record number").isEqualTo(SHARD_TAG | 1_000L);
        assertThat(out.logIncarnation()).isEqualTo(0xABCDL);
        assertThat(kept.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("events come out in order across several chunks, while more are added behind them")
    void eventsComeOutInOrderAcrossChunks() {
        int total = KeptEvents.CHUNK_EVENTS * 3 + 17;
        KeptEvents kept = new KeptEvents(total);
        MutableMatchingEvent out = new MutableMatchingEvent();
        long next = 1;
        long expected = 1;
        // Two in, one out, until every event is in; then the rest out.
        while (next <= total) {
            assertThat(kept.add(next, 1L, event(next))).isTrue();
            next++;
            if (next <= total) {
                assertThat(kept.add(next, 1L, event(next))).isTrue();
                next++;
            }
            assertThat(kept.headNumber()).isEqualTo(expected);
            kept.take(out, 0L);
            assertThat(out.orderId()).isEqualTo(expected);
            expected++;
        }
        while (!kept.isEmpty()) {
            kept.take(out, 0L);
            assertThat(out.streamEventId()).isEqualTo(expected);
            expected++;
        }
        assertThat(expected).as("every event came out once").isEqualTo(total + 1L);
        assertThat(kept.size()).isZero();
    }

    @Test
    @DisplayName("the queue refuses one more event than its bound, and takes one again once one is taken")
    void theQueueRefusesMoreThanItsBound() {
        KeptEvents kept = new KeptEvents(3);
        for (long number = 1; number <= 3; number++) {
            assertThat(kept.add(number, 1L, event(number))).isTrue();
        }
        assertThat(kept.add(4L, 1L, event(4L))).as("the fourth of three").isFalse();
        assertThat(kept.size()).isEqualTo(3L);

        kept.drop();
        assertThat(kept.headNumber()).isEqualTo(2L);
        assertThat(kept.add(4L, 1L, event(4L))).isTrue();
    }

    @Test
    @DisplayName("a cleared queue is empty and takes events again")
    void aClearedQueueIsEmpty() {
        KeptEvents kept = new KeptEvents(KeptEvents.CHUNK_EVENTS * 2L);
        for (long number = 1; number <= KeptEvents.CHUNK_EVENTS + 5; number++) {
            kept.add(number, 1L, event(number));
        }
        kept.clear();
        assertThat(kept.isEmpty()).isTrue();

        assertThat(kept.add(77L, 1L, event(77L))).isTrue();
        assertThat(kept.headNumber()).isEqualTo(77L);
    }

    @Test
    @DisplayName("T-0522: an event's session is kept")
    void anEventsSessionIsKept() {
        KeptEvents kept = new KeptEvents(4);
        MutableMatchingEvent out = new MutableMatchingEvent();
        kept.add(1L, 1L, event(1L).sessionId((4094 << 16) | 65535).clOrdId("X".repeat(64)));
        kept.take(out, 0L);
        assertThat(out.sessionId()).isEqualTo((4094 << 16) | 65535);
        assertThat(out.clOrdId()).as("a full ClOrdID still fits").hasSize(64);
    }

    @Test
    @DisplayName("an event with no ClOrdID, and one with a ClOrdID longer than a slot holds, are kept")
    void aMissingOrLongClOrdIdIsKept() {
        KeptEvents kept = new KeptEvents(4);
        MutableMatchingEvent out = new MutableMatchingEvent();
        String longText = "X".repeat(200);

        kept.add(1L, 1L, event(1L).clOrdId(longText));
        kept.take(out, 0L);

        assertThat(out.clOrdId()).as("cut to what a slot holds").isEqualTo(longText.substring(0, 70));
    }

    @Test
    @DisplayName("the head of an empty queue, and a bound below one, are refused")
    void anEmptyQueueHasNoHead() {
        KeptEvents kept = new KeptEvents(1);
        assertThatThrownBy(kept::headNumber).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(kept::drop).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new KeptEvents(0)).isInstanceOf(IllegalArgumentException.class);
    }

    private static MutableMatchingEvent event(final long orderId) {
        MutableMatchingEvent event = new MutableMatchingEvent();
        event.eventType(1);
        event.orderId(orderId);
        event.clOrdId("");
        return event;
    }
}
