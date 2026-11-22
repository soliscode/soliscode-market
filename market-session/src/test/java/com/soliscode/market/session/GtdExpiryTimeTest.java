/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.TradingDates;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0230 — when a good-till-date order expires, from `ExpireDate (432)` and `ExpireTime (126)`.
@Tag("unit")
class GtdExpiryTimeTest {

    @Test
    @DisplayName("an expire date expires at the end of that day in the venues zone")
    void anExpireDateExpiresAtTheEndOfThatDayInTheVenuesZone() {
        assertThat(at("20260105", "", ZoneOffset.UTC)).isEqualTo(Instant.parse("2026-01-06T00:00:00Z"));
        // Midnight ending 5 January in New York is 05:00 UTC on the 6th.
        assertThat(at("20260105", "", ZoneId.of("America/New_York")))
                .isEqualTo(Instant.parse("2026-01-06T05:00:00Z"));
    }

    @Test
    @DisplayName("an expire time expires at that utc instant and wins over the date")
    void anExpireTimeExpiresAtThatUtcInstantAndWinsOverTheDate() {
        assertThat(at("", "20260105-15:30:00", ZoneOffset.UTC)).isEqualTo(Instant.parse("2026-01-05T15:30:00Z"));
        assertThat(at("20260109", "20260105-15:30:00.250", ZoneId.of("America/New_York")))
                .isEqualTo(Instant.parse("2026-01-05T15:30:00.250Z"));
    }

    /// T-0291: with the instrument's trading dates, an ExpireDate expires at the end of that trading
    /// day's session (a Treasury's ends at 17:30 New York); a date that is not a trading day, and
    /// an ExpireTime, are as before.
    @Test
    @DisplayName("an expire date expires at its trading days session end when the trading dates are known")
    void anExpireDateExpiresAtItsTradingDaysSessionEndWhenTheTradingDatesAreKnown() {
        ZoneId ny = ZoneId.of("America/New_York");
        TradingDates dates = new TradingDates() {
            @Override
            public LocalDate tradingDateAt(final int instrumentId, final Instant at) {
                return at.atZone(ny).toLocalDate();
            }

            @Override
            public Instant sessionEnd(final int instrumentId, final LocalDate date) {
                return date.getDayOfWeek().getValue() <= 5 ? date.atTime(17, 30).atZone(ny).toInstant() : null;
            }
        };
        assertThat(Instant.ofEpochMilli(GtdExpiryTime.epochMillis("20260202", "", ny, dates, 3)))
                .isEqualTo(Instant.parse("2026-02-02T22:30:00Z"));
        assertThat(Instant.ofEpochMilli(GtdExpiryTime.epochMillis("20260207", "", ny, dates, 3)))
                .as("a Saturday: the end of the day").isEqualTo(Instant.parse("2026-02-08T05:00:00Z"));
        assertThat(Instant.ofEpochMilli(GtdExpiryTime.epochMillis("20260202", "20260202-15:00:00", ny, dates, 3)))
                .isEqualTo(Instant.parse("2026-02-02T15:00:00Z"));
        assertThat(GtdExpiryTime.epochMillis("2026O202", "", ny, dates, 3)).isEqualTo(GtdExpiryTime.INVALID);
    }

    @Test
    @DisplayName("neither field or an unreadable one is invalid")
    void neitherFieldOrAnUnreadableOneIsInvalid() {
        for (final String[] bad : new String[][] {{"", ""}, {"2026010", ""}, {"20261305", ""}, {"2026O105", ""},
                {"", "20260105 15:30:00"}, {"", "20260105-25:30:00"}, {"", "20260105-15:30"},
                {"", "20260105-15:30:00.1"}}) {
            assertThat(GtdExpiryTime.epochMillis(bad[0], bad[1], ZoneOffset.UTC))
                    .as("ExpireDate '%s' ExpireTime '%s'", bad[0], bad[1]).isEqualTo(GtdExpiryTime.INVALID);
        }
    }

    private static Instant at(final String expireDate, final String expireTime, final ZoneId zone) {
        return Instant.ofEpochMilli(GtdExpiryTime.epochMillis(expireDate, expireTime, zone));
    }
}
