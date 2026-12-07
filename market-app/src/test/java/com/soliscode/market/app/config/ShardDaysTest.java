/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0523 (ADR 061, section 3): what the end-of-day run knows of each shard's date, from the records.
@Tag("unit")
class ShardDaysTest {

    private static final LocalDate MON = LocalDate.of(2026, 1, 5);

    @Test
    @DisplayName("each shard's state comes from its records and a close waits for every shard")
    void eachShardsStateComesFromItsRecordsAndACloseWaitsForEveryShard() {
        ShardDays days = new ShardDays(2);
        List<Long> completed = new ArrayList<>();
        days.onComplete(completed::add);
        days.expect(7L);
        days.onDayClosed(0, record(DayClose.CLOSED, MON, 7L));
        assertThat(days.await(7L, Duration.ofMillis(20))).as("shard 1 has not answered").isNull();
        assertThat(days.missing(7L)).isEqualTo("1");
        assertThat(days.closedByAll()).isNull();
        assertThat(days.lowestKnown()).isNull();
        days.onDayClosed(1, record(DayClose.CLOSED, MON, 7L));
        assertThat(days.await(7L, Duration.ofMillis(20))).containsExactly(DayClose.CLOSED, DayClose.CLOSED);
        assertThat(completed).containsExactly(7L);
        assertThat(days.closedByAll()).isEqualTo(MON);
        assertThat(days.closedByAll(MON)).isTrue();
        assertThat(days.reached(MON.plusDays(1))).isFalse();
        assertThat(days.forget(7L)).isNotNull();
        assertThat(days.forget(7L)).isNull();
        assertThat(days.await(7L, Duration.ofMillis(1))).as("no longer expected").isNull();
    }

    @Test
    @DisplayName("an answer of another shard or of a close not expected only updates the state")
    void anAnswerOfAnotherShardOrNotExpectedOnlyUpdatesTheState() {
        ShardDays days = new ShardDays(1);
        days.onDayClosed(3, record(DayClose.CLOSED, MON, 1L)); // no such shard
        assertThat(days.days()[0]).isNull();
        days.onDayClosed(0, record(DayClose.STARTED, MON, 1L)); // nothing expected
        assertThat(days.days()[0]).isNotNull();
        assertThat(days.closedByAll()).as("a starting point is no close").isNull();
        assertThat(days.reached(MON)).as("but it is reached").isTrue();
        assertThat(days.lowestKnown()).isEqualTo(MON);
    }

    @Test
    @DisplayName("a seed fills an unknown shard only and the reset forgets every shard")
    void aSeedFillsAnUnknownShardOnly() {
        ShardDays days = new ShardDays(1);
        days.seed(0, new ShardDays.Day(20260105L, false, 0L, 20260105L));
        days.seed(0, new ShardDays.Day(20260102L, false, 0L, 20260102L)); // already known
        days.seed(5, new ShardDays.Day(20260102L, false, 0L, 20260102L)); // no such shard
        assertThat(days.closedByAll()).isEqualTo(MON);
        days.reset();
        assertThat(days.days()[0]).isNull();
        assertThat(days.shards()).isEqualTo(1);
    }

    @Test
    @DisplayName("a shard's first settled date is the day after its starting point or its first close")
    void aShardsFirstSettledDate() {
        assertThat(new ShardDays.Day(20260105L, false, 20260102L, 20260105L).firstSettled(MON))
                .isEqualTo(LocalDate.of(2026, 1, 3));
        assertThat(new ShardDays.Day(20260107L, false, 0L, 20260106L).firstSettled(MON))
                .isEqualTo(LocalDate.of(2026, 1, 6));
        assertThat(new ShardDays.Day(20260107L, false, 0L, 0L).firstSettled(MON)).isEqualTo(MON);
    }

    private static MutableMatchingEvent record(final int outcome, final LocalDate date, final long id) {
        MutableMatchingEvent event = new MutableMatchingEvent();
        event.eventType(EventType.DAY_CLOSED.wireValue()).execType(outcome).fillPrice(DayClose.toNumber(date))
                .fillQuantity(DayClose.toNumber(date)).fillId(id);
        return event;
    }
}
