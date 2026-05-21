package com.soliscode.market.test.time;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `ManualClock`: deterministic time advance and fixed instant.
@Tag("unit")
class ManualClockTest {

    @Test
    void should_returnEpoch_byDefault() {
        ManualClock clock = new ManualClock();
        assertThat(clock.instant()).isEqualTo(Instant.EPOCH);
    }

    @Test
    void should_returnGivenStartTime() {
        Instant start = Instant.parse("2026-04-05T10:00:00Z");
        ManualClock clock = new ManualClock(start);
        assertThat(clock.instant()).isEqualTo(start);
    }

    @Test
    void should_advanceByDuration() {
        ManualClock clock = new ManualClock(Instant.EPOCH);
        clock.advance(Duration.ofSeconds(30));
        assertThat(clock.instant()).isEqualTo(Instant.EPOCH.plusSeconds(30));
    }

    @Test
    void should_advanceMultipleTimes() {
        ManualClock clock = new ManualClock(Instant.EPOCH);
        clock.advance(Duration.ofSeconds(10));
        clock.advance(Duration.ofMinutes(1));
        assertThat(clock.instant()).isEqualTo(Instant.EPOCH.plusSeconds(70));
    }

    @Test
    void should_setNow_overridingCurrentValue() {
        ManualClock clock = new ManualClock(Instant.EPOCH);
        Instant target = Instant.parse("2026-12-25T00:00:00Z");
        clock.setNow(target);
        assertThat(clock.instant()).isEqualTo(target);
    }

    @Test
    void should_returnUtcZone() {
        ManualClock clock = new ManualClock();
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
    }

    @Test
    void should_returnSameInstance_forWithZone() {
        ManualClock clock = new ManualClock();
        assertThat(clock.withZone(ZoneOffset.ofHours(5))).isSameAs(clock);
    }

    @Test
    void should_returnCorrectMillis() {
        Instant start = Instant.ofEpochMilli(123456789L);
        ManualClock clock = new ManualClock(start);
        assertThat(clock.millis()).isEqualTo(123456789L);
    }

    @Test
    void should_supportSubMillisecondPrecision() {
        // Instant supports nanos; millis() truncates but instant() preserves
        Instant start = Instant.ofEpochSecond(100, 500_000);
        ManualClock clock = new ManualClock(start);
        assertThat(clock.instant().getNano()).isEqualTo(500_000);
    }
}
