/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0523 (ADR 061, sections 1 and 2): the service's venue commands. A venue command is applied at
/// most once in a shard (its venue marks, in the snapshot), each is reported with its id and session 0,
/// a shard with no instrument answers a close too, and a close reaches a moving instrument only when the
/// shard closed.
@Tag("unit")
class VenueCommandServiceTest extends ClusteredServiceHarness {

    @Test
    @DisplayName("T-0523: a venue command is applied once in a shard; its id again is passed over, id 0 never")
    void aVenueCommandIsAppliedOnceInAShard() {
        Member member = new Member(new int[] {MOVING, STAYING});
        long first = VenueCommandIds.of(PRODUCER, 1);
        command(member, 1, killSwitch(first));
        MatchingEvent ack = lastEvent(member);
        assertThat(ack.eventType()).isEqualTo(EventType.KILL_SWITCH_ACK.wireValue());
        assertThat(ack.fillId()).as("the venue command id").isEqualTo(first);

        long events = member.service.eventNumber();
        command(member, 2, killSwitch(first));
        assertThat(session.outcome).as("a new request").isEqualTo(ClusterProtocol.APPLIED);
        assertThat(member.service.eventNumber()).as("its id again: no record").isEqualTo(events);
        command(member, 3, killSwitch(VenueCommandIds.of(PRODUCER, 1)));
        assertThat(member.service.eventNumber()).as("nor below the mark").isEqualTo(events);

        command(member, 4, killSwitch(VenueCommandIds.of(PRODUCER + 1, 1)));
        assertThat(member.service.eventNumber()).as("another producer's has a mark of its own").isEqualTo(events + 1);
        command(member, 5, killSwitch(0L));
        command(member, 6, killSwitch(0L));
        assertThat(member.service.eventNumber()).as("id 0 is applied each time").isEqualTo(events + 3);

        Member restored = new Member(new int[] {MOVING, STAYING});
        restored.service.restoreState(member.service.snapshotState(), restored.venue);
        long restoredEvents = restored.service.eventNumber();
        command(restored, 1, killSwitch(first));
        assertThat(restored.service.eventNumber()).as("the marks are in the snapshot").isEqualTo(restoredEvents);
    }

    @Test
    @DisplayName("T-0523: a close answers with one DAY_CLOSED, with session 0, and its repeat with already")
    void aCloseAnswersWithOneDayClosed() {
        Member member = new Member(new int[] {MOVING, STAYING});
        long id = VenueCommandIds.of(PRODUCER, 1);
        command(member, 1, closeDay(20260105L, id));
        MatchingEvent closed = lastEvent(member);
        assertThat(closed.eventType()).isEqualTo(EventType.DAY_CLOSED.wireValue());
        assertThat(closed.sessionId()).isZero();
        assertThat(closed.execType()).isEqualTo(DayClose.CLOSED);
        assertThat(closed.fillPrice()).isEqualTo(20260105L);
        assertThat(closed.fillId()).isEqualTo(id);

        command(member, 2, closeDay(20260105L, VenueCommandIds.of(PRODUCER, 2)));
        assertThat(lastEvent(member).execType()).isEqualTo(DayClose.ALREADY);

        Member empty = new Member(new int[0]);
        command(empty, 1, closeDay(20260105L, id));
        assertThat(lastEvent(empty).eventType()).as("a shard without instruments answers too")
                .isEqualTo(EventType.DAY_CLOSED.wireValue());
    }

    @Test
    @DisplayName("T-0523: a venue-wide state change is echoed once per shard with its id")
    void aVenueWideStateChangeIsEchoed() {
        Member member = new Member(new int[] {MOVING, STAYING});
        long id = VenueCommandIds.of(PRODUCER, 1);
        command(member, 1, new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(-1).quantity(TradingState.HALTED.wireValue()).displayQuantity(1L).minQuantity(0L)
                .orderId(id).clOrdId(""));
        MatchingEvent ack = lastEvent(member);
        assertThat(ack.eventType()).isEqualTo(EventType.STATE_ACK.wireValue());
        assertThat(ack.sessionId()).isZero();
        assertThat(ack.execType()).isEqualTo(TradingState.HALTED.wireValue());
        assertThat(ack.fillId()).isEqualTo(id);
        assertThat(ack.leavesQuantity()).isEqualTo(session.command);
        long events = member.service.eventNumber();
        command(member, 2, new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(-1).quantity(TradingState.HALTED.wireValue()).displayQuantity(1L).orderId(id)
                .clOrdId(""));
        assertThat(member.service.eventNumber()).as("its id again: nothing").isEqualTo(events);
    }

    @Test
    @DisplayName("T-0523: a close is tapped to a moving instrument only when the shard closed")
    void aCloseIsTappedOnlyWhenTheShardClosed() {
        Member source = new Member(new int[] {MOVING});
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 1, MOVING, 0);
        long before = source.service.eventNumber();
        command(source, 2, closeDay(20260105L, VenueCommandIds.of(PRODUCER, 1)));
        assertThat(source.service.eventNumber()).as("the answer and the tap").isEqualTo(before + 2);
        before = source.service.eventNumber();
        command(source, 3, closeDay(20260105L, VenueCommandIds.of(PRODUCER, 2)));
        assertThat(source.service.eventNumber()).as("already: the answer, no tap").isEqualTo(before + 1);
    }

    private static MutableMatchingCommand killSwitch(final long id) {
        return new MutableMatchingCommand().commandType(CommandType.KILL_SWITCH_ACCOUNT.wireValue())
                .instrumentId(-1).accountId(42).orderId(id).clOrdId("");
    }

    private static MutableMatchingCommand closeDay(final long date, final long id) {
        return new MutableMatchingCommand().commandType(CommandType.CLOSE_DAY.wireValue()).instrumentId(-1)
                .price(date).orderId(id).clOrdId("");
    }
}
