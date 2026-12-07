/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0523 (ADR 061): a venue command's id, which commands are venue commands, and the outcomes of a close.
@Tag("unit")
class VenueCommandIdsTest {

    @Test
    @DisplayName("an id holds its producer and its count")
    void anIdHoldsItsProducerAndItsCount() {
        long id = VenueCommandIds.of(4093, 12L);
        assertThat(VenueCommandIds.producer(id)).isEqualTo(4093);
        assertThat(VenueCommandIds.count(id)).isEqualTo(12L);
        assertThat(VenueCommandIds.of(1, 2L)).isGreaterThan(VenueCommandIds.of(1, 1L));
        assertThat(VenueCommandIds.producer(0L)).isZero();
        assertThat(VenueCommandIds.of(VenueCommandIds.MAX_PRODUCER, VenueCommandIds.MAX_COUNT))
                .as("every id is positive, whatever its producer").isPositive();
        assertThat(VenueCommandIds.of(2048, 1L)).isPositive();
        assertThat(VenueCommandIds.producer(VenueCommandIds.of(4093, 7L))).isEqualTo(4093);
        assertThat(VenueCommandIds.count(VenueCommandIds.of(VenueCommandIds.MAX_PRODUCER, VenueCommandIds.MAX_COUNT)))
                .isEqualTo(VenueCommandIds.MAX_COUNT);
    }

    @Test
    @DisplayName("a producer or a count out of range is refused")
    void aProducerOrACountOutOfRangeIsRefused() {
        assertThatThrownBy(() -> VenueCommandIds.of(0, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VenueCommandIds.of(4096, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VenueCommandIds.of(1, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VenueCommandIds.of(1, VenueCommandIds.MAX_COUNT + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the venue commands are the close, the kill switches, their release and a change of every instrument")
    void theVenueCommandsAreTheCloseTheKillSwitchesTheirReleaseAndAChangeOfEveryInstrument() {
        for (final CommandType type : new CommandType[] {CommandType.CLOSE_DAY, CommandType.KILL_SWITCH_SESSION,
                CommandType.KILL_SWITCH_FIRM, CommandType.KILL_SWITCH_ACCOUNT, CommandType.KILL_SWITCH_RELEASE}) {
            assertThat(VenueCommandIds.isVenueCommand(type.wireValue(), -1)).as("%s", type).isTrue();
        }
        assertThat(VenueCommandIds.isVenueCommand(CommandType.STATE_TRANSITION.wireValue(), -1)).isTrue();
        assertThat(VenueCommandIds.isVenueCommand(CommandType.STATE_TRANSITION.wireValue(), 5)).isFalse();
        assertThat(VenueCommandIds.isVenueCommand(CommandType.BREACH_LEVEL.wireValue(), -1)).isFalse();
        assertThat(VenueCommandIds.isVenueCommand(CommandType.NEW_ORDER.wireValue(), 5)).isFalse();
    }

    @Test
    @DisplayName("only a close ends a day, and an already at a starting point is an already")
    void onlyACloseEndsADay() {
        assertThat(DayClose.endsDay(DayClose.CLOSED)).isTrue();
        assertThat(DayClose.endsDay(DayClose.STARTED)).isFalse();
        assertThat(DayClose.endsDay(DayClose.ALREADY)).isFalse();
        assertThat(DayClose.isAlready(DayClose.ALREADY)).isTrue();
        assertThat(DayClose.isAlready(DayClose.ALREADY_AT_START)).isTrue();
        assertThat(DayClose.isAlready(DayClose.CLOSED)).isFalse();
        LocalDate date = LocalDate.of(2026, 1, 5);
        assertThat(DayClose.toNumber(date)).isEqualTo(20260105L);
        assertThat(DayClose.toDate(20260105L)).isEqualTo(date);
    }
}
