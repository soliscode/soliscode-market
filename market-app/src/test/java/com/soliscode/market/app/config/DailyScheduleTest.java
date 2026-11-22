/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.LocalTime;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0240 / ADR-040 — an instrument's schedule on a day with a special open or close.
@Tag("unit")
class DailyScheduleTest {

    /// 09:30 open, 09:30:30 opening uncross, 15:55 pre-close, 16:00 close, 16:30 post-close end.
    private static final Schedule EQUITY = Schedule.equityDefaults();
    /// A longer closing auction and an earlier day: 08:00 open, 08:05 opening uncross, 16:45
    /// pre-close, 17:00 close, 17:10 post-close end; intraday auctions at 10:00, 12:00, 14:00.
    private static final Schedule FUTURES = new Schedule(
            LocalTime.of(8, 0), LocalTime.of(8, 5), LocalTime.of(16, 45), LocalTime.of(17, 0),
            LocalTime.of(17, 10), List.of(LocalTime.of(10, 0), LocalTime.of(12, 0), LocalTime.of(14, 0)));

    @Test
    @DisplayName("a day with no special session is the usual schedule")
    void aDayWithNoSpecialSessionIsTheUsualSchedule() {
        assertThat(DailySchedule.of(EQUITY, null, null)).isSameAs(EQUITY);
    }

    @Test
    @DisplayName("an early close moves the pre close and the post close end keeping their distance")
    void anEarlyCloseMovesThePreCloseAndThePostCloseEndKeepingTheirDistance() {
        Schedule day = DailySchedule.of(EQUITY, null, LocalTime.of(13, 0));

        assertThat(day.preCloseTime()).isEqualTo(LocalTime.of(12, 55));
        assertThat(day.closingUncrossTime()).isEqualTo(LocalTime.of(13, 0));
        assertThat(day.postCloseEndTime()).isEqualTo(LocalTime.of(13, 30));
        assertThat(day.openTime()).as("the open is not moved").isEqualTo(EQUITY.openTime());
        assertThat(day.openingUncrossTime()).isEqualTo(EQUITY.openingUncrossTime());
    }

    @Test
    @DisplayName("a late close moves them later")
    void aLateCloseMovesThemLater() {
        Schedule day = DailySchedule.of(EQUITY, null, LocalTime.of(18, 30));

        assertThat(day.preCloseTime()).isEqualTo(LocalTime.of(18, 25));
        assertThat(day.closingUncrossTime()).isEqualTo(LocalTime.of(18, 30));
        assertThat(day.postCloseEndTime()).isEqualTo(LocalTime.of(19, 0));
    }

    @Test
    @DisplayName("one special close moves each instrument with its own lead and tail")
    void oneSpecialCloseMovesEachInstrumentWithItsOwnLeadAndTail() {
        LocalTime close = LocalTime.of(13, 0);

        Schedule equity = DailySchedule.of(EQUITY, null, close);
        Schedule futures = DailySchedule.of(FUTURES, null, close);

        assertThat(equity.closingUncrossTime()).isEqualTo(close);
        assertThat(futures.closingUncrossTime()).isEqualTo(close);
        assertThat(equity.preCloseTime()).as("five minutes of closing auction").isEqualTo(LocalTime.of(12, 55));
        assertThat(futures.preCloseTime()).as("fifteen minutes of closing auction").isEqualTo(LocalTime.of(12, 45));
        assertThat(equity.postCloseEndTime()).isEqualTo(LocalTime.of(13, 30));
        assertThat(futures.postCloseEndTime()).isEqualTo(LocalTime.of(13, 10));
    }

    @Test
    @DisplayName("a late open moves the opening uncross by the same amount")
    void aLateOpenMovesTheOpeningUncrossByTheSameAmount() {
        Schedule equity = DailySchedule.of(EQUITY, LocalTime.of(11, 0), null);
        Schedule futures = DailySchedule.of(FUTURES, LocalTime.of(11, 0), null);

        assertThat(equity.openTime()).isEqualTo(LocalTime.of(11, 0));
        assertThat(equity.openingUncrossTime()).isEqualTo(LocalTime.of(11, 0, 30));
        assertThat(futures.openTime()).isEqualTo(LocalTime.of(11, 0));
        assertThat(futures.openingUncrossTime()).isEqualTo(LocalTime.of(11, 5));
        assertThat(equity.closingUncrossTime()).as("the close is not moved").isEqualTo(EQUITY.closingUncrossTime());
    }

    @Test
    @DisplayName("an early open moves it earlier")
    void anEarlyOpenMovesItEarlier() {
        Schedule day = DailySchedule.of(EQUITY, LocalTime.of(7, 0), null);

        assertThat(day.openTime()).isEqualTo(LocalTime.of(7, 0));
        assertThat(day.openingUncrossTime()).isEqualTo(LocalTime.of(7, 0, 30));
    }

    @Test
    void aDayMayHaveBoth() {
        Schedule day = DailySchedule.of(EQUITY, LocalTime.of(11, 0), LocalTime.of(14, 0));

        assertThat(day.openTime()).isEqualTo(LocalTime.of(11, 0));
        assertThat(day.preCloseTime()).isEqualTo(LocalTime.of(13, 55));
        assertThat(day.closingUncrossTime()).isEqualTo(LocalTime.of(14, 0));
    }

    @Test
    @DisplayName("intraday auctions outside the days hours are not held")
    void intradayAuctionsOutsideTheDaysHoursAreNotHeld() {
        // Opens at 11:00, pre-close at 13:45: of 10:00, 12:00 and 14:00 only 12:00 is held.
        Schedule day = DailySchedule.of(FUTURES, LocalTime.of(11, 0), LocalTime.of(14, 0));
        assertThat(day.intradayAuctionTimesOrEmpty()).containsExactly(LocalTime.of(12, 0));

        // An auction exactly at the open is held; one exactly at the pre-close is not.
        Schedule atTheEdges = DailySchedule.of(FUTURES, LocalTime.of(10, 0), LocalTime.of(14, 15));
        assertThat(atTheEdges.preCloseTime()).isEqualTo(LocalTime.of(14, 0));
        assertThat(atTheEdges.intradayAuctionTimesOrEmpty()).containsExactly(LocalTime.of(10, 0), LocalTime.of(12, 0));
    }

    @Test
    @DisplayName("a special session that leaves the open not before the pre close is refused")
    void aSpecialSessionThatLeavesTheOpenNotBeforeThePreCloseIsRefused() {
        // The equity pre-close would be 09:25, before the 09:30 open.
        assertThatThrownBy(() -> DailySchedule.of(EQUITY, null, LocalTime.of(9, 30)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not earlier than the pre-close");
        // The open exactly at the pre-close.
        assertThatThrownBy(() -> DailySchedule.of(EQUITY, LocalTime.of(15, 55), null))
                .isInstanceOf(IllegalArgumentException.class);
        // A close that fits the equity instrument does not fit the one with the longer auction.
        assertThat(DailySchedule.of(EQUITY, LocalTime.of(9, 0), LocalTime.of(9, 10)).preCloseTime())
                .isEqualTo(LocalTime.of(9, 5));
        assertThatThrownBy(() -> DailySchedule.of(FUTURES, LocalTime.of(9, 0), LocalTime.of(9, 10)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a time moved past midnight is refused")
    void aTimeMovedPastMidnightIsRefused() {
        assertThatThrownBy(() -> DailySchedule.of(EQUITY, null, LocalTime.of(23, 45)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("post-close end")
                .hasMessageContaining("past midnight");
    }
}
