/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.aggregation.ReadBackProtocol.Status;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0543 — how a gateway's client puts an answer's messages together: in order, each where the
/// last one ended, and an answer with a message out of its place is not taken.
@Tag("unit")
class ReadBackClientReceivingTest {

    private final ReadBackClient.Receiving receiving = new ReadBackClient.Receiving();

    @Test
    @DisplayName("an answer of several messages is whole when its last byte has arrived")
    void anAnswerOfSeveralMessages() {
        take(Status.OK, 5, 0, new byte[] {1, 2}, 0);
        assertThat(receiving.done()).isFalse();
        take(Status.OK, 5, 2, new byte[] {3, 4, 5}, 0);

        assertThat(receiving.done()).isTrue();
        assertThat(receiving.status()).isEqualTo(Status.OK);
        assertThat(receiving.body()).containsExactly(1, 2, 3, 4, 5);
        take(Status.FAILED, 0, 0, new byte[0], 0);
        assertThat(receiving.status()).as("nothing is taken after the end").isEqualTo(Status.OK);
    }

    @Test
    @DisplayName("an answer with no body is whole at once, and a status that is not OK ends it")
    void anEmptyAnswerAndARefusal() {
        take(Status.OK, 0, 0, new byte[0], 0);
        assertThat(receiving.done()).isTrue();
        assertThat(receiving.body()).isEmpty();

        ReadBackClient.Receiving refused = new ReadBackClient.Receiving();
        assertThat(refused.status()).isEqualTo(Status.NO_ANSWER);
        take(refused, Status.NOT_AT_FENCE, 0, 0, new byte[0], 0);
        assertThat(refused.done()).isTrue();
        assertThat(refused.status()).isEqualTo(Status.NOT_AT_FENCE);
    }

    @Test
    @DisplayName("a message out of its place fails the answer: a hole, a repeat, more bytes than the body, a "
            + "length that the message does not hold, a negative length or total, a total that no answer has")
    void aMessageOutOfItsPlace() {
        assertFailed(first -> take(first, Status.OK, 5, 1, new byte[] {1}, 0), "a first message that is not at 0");
        assertFailed(hole -> {
            take(hole, Status.OK, 5, 0, new byte[] {1}, 0);
            take(hole, Status.OK, 5, 3, new byte[] {4}, 0);
        }, "a hole");
        assertFailed(repeat -> {
            take(repeat, Status.OK, 5, 0, new byte[] {1, 2}, 0);
            take(repeat, Status.OK, 5, 0, new byte[] {1, 2}, 0);
        }, "a repeat");
        assertFailed(over -> take(over, Status.OK, 1, 0, new byte[] {1, 2}, 0), "more bytes than the body");
        assertFailed(lying -> take(lying, Status.OK, 9, 0, new byte[] {1, 2}, 3), "a length the message has not");
        assertFailed(negative -> take(negative, Status.OK, 9, 0, new byte[0], -1), "a negative length");
        assertFailed(negative -> take(negative, Status.OK, -1, 0, new byte[0], 0), "a negative total");
        assertFailed(huge -> take(huge, Status.OK, Long.MAX_VALUE, 0, new byte[] {1}, 0), "a total too large");
    }

    private static void assertFailed(final java.util.function.Consumer<ReadBackClient.Receiving> messages,
            final String what) {
        ReadBackClient.Receiving answer = new ReadBackClient.Receiving();
        messages.accept(answer);
        assertThat(answer.done()).as(what).isTrue();
        assertThat(answer.status()).as(what).isEqualTo(Status.FAILED);
    }

    private void take(final Status status, final long total, final long at, final byte[] bytes, final int extra) {
        take(receiving, status, total, at, bytes, extra);
    }

    /// One message of an answer; `extra` is added to the length that the message states.
    private static void take(final ReadBackClient.Receiving answer, final Status status, final long total,
            final long at, final byte[] bytes, final int extra) {
        UnsafeBuffer message = new UnsafeBuffer(new byte[ReadBackProtocol.CHUNK_BYTES_OFFSET + bytes.length]);
        message.putInt(ReadBackProtocol.TYPE_OFFSET, ReadBackProtocol.ANSWER);
        message.putInt(ReadBackProtocol.STATUS_OFFSET, status.code());
        message.putLong(ReadBackProtocol.TOTAL_OFFSET, total);
        message.putLong(ReadBackProtocol.CHUNK_OFFSET_OFFSET, at);
        message.putInt(ReadBackProtocol.CHUNK_LENGTH_OFFSET, bytes.length + extra);
        message.putBytes(ReadBackProtocol.CHUNK_BYTES_OFFSET, bytes);
        answer.take(message, 0, message.capacity());
    }
}
