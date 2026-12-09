/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0617 (ADR 067, section 1): RFQ's output as its consumers see it: events only, each stamped with its record's
/// number and log incarnation; and the consumer's rules asked under RFQ's shard number.
@Tag("unit")
class RfqOutputTest {

    private static final long ROOT = 0x51L;
    private static final OutputFollower.Settings SETTINGS = RfqOutput.settings(List.of("localhost"), 20_000, "unused",
            "localhost:0", "localhost:0", "localhost:0");

    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[RfqProtocol.MAX_RECORD_LENGTH]);
    private final RfqEventCodec codec = new RfqEventCodec();

    @Test
    @DisplayName("events are handed on stamped with their record; other kinds of record are passed over")
    void eventsAreHandedOnStamped() {
        List<RfqEvent> events = new ArrayList<>();
        List<Place> places = new ArrayList<>();
        try (RfqOutput output = new RfqOutput(SETTINGS, OutputFollower.Rules.FROM_THE_FIRST, (place, event) -> {
            places.add(place);
            events.add(event);
        }, "test")) {
            output.record(place(1L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.RFQ_ENDED));
            output.record(place(2L), buffer, 0, record(ClusterProtocol.OUT_MD, RfqEvent.RFQ_ENDED));
            output.record(place(3L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.TRADE_EXECUTED));
        }
        assertThat(events).extracting(RfqEvent::eventType).containsExactly(RfqEvent.RFQ_ENDED, RfqEvent.TRADE_EXECUTED);
        assertThat(events).extracting(RfqEvent::recordNumber).containsExactly(1L, 3L);
        assertThat(events).extracting(RfqEvent::logIncarnation).containsExactly(ROOT, ROOT);
        assertThat(places).extracting(Place::recordNumber).containsExactly(1L, 3L);
    }

    @Test
    @DisplayName("the consumer's start places and forks are asked under RFQ's shard number")
    void rulesUnderRfqsShard() {
        Place saved = place(7L);
        OutputFollower.Rules rules = new OutputFollower.Rules(
                (shard, first) -> shard == RfqProtocol.SHARD && first == ROOT ? saved : null, true,
                (shard, incarnation) -> shard == RfqProtocol.SHARD && incarnation == 0x77L);

        OutputFollower.Rules own = RfqOutput.underShard(rules);

        assertThat(own.startPlaces().place(0, ROOT)).isSameAs(saved);
        assertThat(own.startPlaces().place(0, 0x99L)).isNull();
        assertThat(own.takeUpAt().listed(0, 0x77L)).isTrue();
        assertThat(own.takeUpAt().listed(0, 0x78L)).isFalse();
        assertThat(own.stopWhenBehind()).isTrue();
    }

    @Test
    @DisplayName("RFQ's output is one source")
    void oneSource() {
        OutputFollower.Settings two = new OutputFollower.Settings(List.of(SETTINGS.shards().getFirst(),
                SETTINGS.shards().getFirst()), "unused", "localhost:0", "localhost:0", "localhost:0");
        assertThatThrownBy(() -> new RfqOutput(two, OutputFollower.Rules.FROM_THE_FIRST, (place, event) -> { }, "t"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the context pass hands on context records up to the saved place only")
    void contextPassHandsOnContextUpToThePlace() {
        List<Long> handed = new ArrayList<>();
        try (RfqOutput output = new RfqOutput(SETTINGS, OutputFollower.Rules.FROM_THE_FIRST,
                RfqOutput.contextOnly(3L, (place, event) -> handed.add(place.recordNumber())), "test")) {
            output.record(place(1L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.PARTICIPANT));
            output.record(place(2L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.TRADE_EXECUTED));
            output.record(place(3L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.RFQ_CONTEXT));
            output.record(place(4L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.PARTICIPANT));
        }
        assertThat(handed).containsExactly(1L, 3L);
        assertThat(RfqOutput.isContext(RfqEvent.BEST_EXECUTION)).isFalse();
    }

    @Test
    @DisplayName("the context pass polls until it is done, and fails if its reader stops first")
    void contextPassPollsUntilDone() {
        AtomicInteger polls = new AtomicInteger();
        RfqOutput.pollUntil(() -> polls.incrementAndGet() % 2, () -> polls.get() >= 3, () -> null);
        assertThat(polls).hasValue(3);

        assertThatThrownBy(() -> RfqOutput.pollUntil(() -> 0, () -> false, () -> "behind"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("behind");

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> RfqOutput.pollUntil(() -> 0, () -> false, () -> null))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("interrupted");
        } finally {
            Thread.interrupted();
        }
    }

    private static Place place(final long recordNumber) {
        return new Place(ROOT, ROOT, RfqProtocol.SHARD, recordNumber, 1, recordNumber, recordNumber * 64L);
    }

    private int record(final int kind, final int eventType) {
        buffer.putInt(ClusterProtocol.OUT_KIND_OFFSET, kind);
        RfqEventCodec.Journaled event = new RfqEventCodec.Journaled(eventType, 5, 6, 1L, 0L, 3, 0, 100L, 10L,
                0L, 0L, 0L, 0L, -1, 0L, 0, 4L, "", 0, 0L);
        return ClusterProtocol.OUT_BODY_OFFSET + codec.encode(event, buffer, ClusterProtocol.OUT_BODY_OFFSET);
    }
}
