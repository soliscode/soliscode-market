package com.soliscode.market.session;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0230 — when a good-till-date order expires, from `ExpireDate (432)` and `ExpireTime (126)`.
@Tag("unit")
class GtdExpiryTimeTest {

    @Test
    void anExpireDate_expiresAtTheEndOfThatDay_inTheVenuesZone() {
        assertThat(at("20260105", "", ZoneOffset.UTC)).isEqualTo(Instant.parse("2026-01-06T00:00:00Z"));
        // Midnight ending 5 January in New York is 05:00 UTC on the 6th.
        assertThat(at("20260105", "", ZoneId.of("America/New_York")))
                .isEqualTo(Instant.parse("2026-01-06T05:00:00Z"));
    }

    @Test
    void anExpireTime_expiresAtThatUtcInstant_andWinsOverTheDate() {
        assertThat(at("", "20260105-15:30:00", ZoneOffset.UTC)).isEqualTo(Instant.parse("2026-01-05T15:30:00Z"));
        assertThat(at("20260109", "20260105-15:30:00.250", ZoneId.of("America/New_York")))
                .isEqualTo(Instant.parse("2026-01-05T15:30:00.250Z"));
    }

    @Test
    void neitherField_orAnUnreadableOne_isInvalid() {
        for (String[] bad : new String[][] {{"", ""}, {"2026010", ""}, {"20261305", ""}, {"2026O105", ""},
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
