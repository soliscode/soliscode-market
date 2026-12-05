/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0584 (ADR 058, section 3) — the gateways' subscriptions, with sinks that take or refuse at will:
/// what each is sent, back pressure, and when a subscription ends.
@Tag("unit")
class TotalsSubscriptionsTest {

    private static final long START = 5L;
    private static final long SECOND = 1_000_000_000L;

    private final Map<String, FakeSink> sinks = new HashMap<>();
    private final TotalsSubscriptions subscriptions = new TotalsSubscriptions(START, request -> {
        FakeSink sink = new FakeSink();
        sinks.put(request.channel(), sink);
        return sink;
    });

    @Test
    @DisplayName("a new subscription waits for a whole publication, then gets the changes in sequence")
    void wholeThenChanges() {
        subscriptions.subscribe(request(1, "a", false), 0L);
        assertThat(subscriptions.size()).isEqualTo(1);
        assertThat(subscriptions.takeWholeWanted()).isTrue();
        assertThat(subscriptions.takeWholeWanted()).as("asking clears it").isFalse();

        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), null));
        assertThat(subscriptions.offerAll(0L)).as("nothing for one that waits for a whole one").isZero();
        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), snapshot(true)));
        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), null));
        assertThat(subscriptions.offerAll(0L)).isEqualTo(2);
        assertThat(sinks.get("a").kinds()).containsExactly(TotalsProtocol.WHOLE, TotalsProtocol.CHANGES);
        assertThat(sinks.get("a").sequences()).containsExactly(1L, 2L);
        assertThat(subscriptions.publications()).isEqualTo(2L);
    }

    @Test
    @DisplayName("a renewal changes nothing; one that asks for a whole publication gets one; another channel "
            + "replaces the subscription")
    void renewals() {
        subscriptions.subscribe(request(1, "a", false), 0L);
        subscriptions.takeWholeWanted();
        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), snapshot(true)));
        subscriptions.offerAll(0L);
        subscriptions.subscribe(request(1, "a", false), SECOND);
        assertThat(subscriptions.takeWholeWanted()).isFalse();

        subscriptions.subscribe(request(1, "a", true), SECOND);
        assertThat(subscriptions.takeWholeWanted()).isTrue();
        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), snapshot(true)));
        subscriptions.offerAll(SECOND);
        assertThat(sinks.get("a").kinds()).containsExactly(TotalsProtocol.WHOLE, TotalsProtocol.WHOLE);

        subscriptions.subscribe(request(1, "b", false), SECOND);
        assertThat(sinks.get("a").closed).isTrue();
        assertThat(subscriptions.size()).isEqualTo(1);
        assertThat(subscriptions.takeWholeWanted()).isTrue();
    }

    @Test
    @DisplayName("refused changes are dropped and a whole publication follows; a refused whole one waits, then the "
            + "subscription ends; so does one not renewed")
    void backPressure() {
        subscriptions.subscribe(request(1, "a", false), 0L);
        subscriptions.takeWholeWanted();
        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), snapshot(true)));
        subscriptions.offerAll(0L);
        FakeSink sink = sinks.get("a");

        sink.refuse = true;
        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), null));
        assertThat(subscriptions.offerAll(0L)).isZero();
        assertThat(subscriptions.takeWholeWanted()).as("refused changes ask for a whole one").isTrue();

        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), snapshot(true)));
        assertThat(subscriptions.offerAll(SECOND)).isZero();
        assertThat(subscriptions.takeWholeWanted()).as("a refused whole one is kept").isFalse();
        subscriptions.subscribe(request(1, "a", true), 3 * SECOND); // renewed, and asks: it is sending one already
        assertThat(subscriptions.takeWholeWanted()).isFalse();
        subscriptions.offerAll(SECOND + TotalsPublisher.WHOLE_NANOS + 1);
        assertThat(subscriptions.size()).as("the whole one given up").isZero();
        assertThat(sink.closed).isTrue();

        subscriptions.subscribe(request(2, "c", false), 0L);
        subscriptions.offerAll(TotalsPublisher.EXPIRY_NANOS + 1);
        assertThat(subscriptions.size()).as("not renewed").isZero();

        subscriptions.subscribe(request(3, "d", false), 0L);
        subscriptions.closeAll();
        assertThat(sinks.get("d").closed).isTrue();
        assertThat(subscriptions.size()).isZero();
    }

    @Test
    @DisplayName("dropped turns make every subscription wait for a whole publication; a sink that cannot be made "
            + "makes no subscription and stops nothing")
    void droppedTurnsAndRefusedSinks() {
        subscriptions.subscribe(request(1, "a", false), 0L);
        subscriptions.takeWholeWanted();
        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), snapshot(true)));
        subscriptions.offerAll(0L);
        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), null));
        subscriptions.allWaitForWhole();
        assertThat(subscriptions.takeWholeWanted()).isTrue();
        assertThat(subscriptions.offerAll(0L)).as("the pending changes were dropped").isZero();
        subscriptions.take(new TotalsPublisher.Turn(snapshot(false), snapshot(true)));
        subscriptions.offerAll(0L);
        assertThat(sinks.get("a").kinds()).containsExactly(TotalsProtocol.WHOLE, TotalsProtocol.WHOLE);
        assertThat(sinks.get("a").sequences()).as("a whole one after the drop").containsExactly(1L, 3L);

        TotalsSubscriptions refusing = new TotalsSubscriptions(START, request -> {
            throw new IllegalStateException("no such host");
        });
        refusing.subscribe(request(2, "x", false), 0L);
        assertThat(refusing.size()).isZero();
    }

    private static TotalsProtocol.Request request(final int producer, final String channel, final boolean whole) {
        return new TotalsProtocol.Request(producer, whole, 9, channel);
    }

    private static TotalsProtocol.Snapshot snapshot(final boolean whole) {
        return new TotalsProtocol.Snapshot(whole, false, new long[] {1L}, new long[] {10L}, List.of(), List.of(),
                List.of());
    }

    /// A sink that takes or refuses, and keeps what it took.
    private static final class FakeSink implements TotalsSubscriptions.Sink {
        private final List<byte[]> taken = new ArrayList<>();
        private boolean refuse;
        private boolean closed;

        @Override
        public long offer(final DirectBuffer buffer, final int offset, final int length) {
            if (refuse) {
                return -2L;
            }
            byte[] copy = new byte[length];
            buffer.getBytes(offset, copy);
            taken.add(copy);
            return taken.size();
        }

        @Override
        public void close() {
            closed = true;
        }

        List<Integer> kinds() {
            return taken.stream().map(m -> new UnsafeBuffer(m).getInt(TotalsProtocol.KIND_OFFSET)).toList();
        }

        List<Long> sequences() {
            return taken.stream().map(m -> new UnsafeBuffer(m).getLong(TotalsProtocol.SEQUENCE_OFFSET)).toList();
        }
    }
}
