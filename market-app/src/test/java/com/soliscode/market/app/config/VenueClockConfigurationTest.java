/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.ScaledVenueClock;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0218 — the venue clock chosen at start-up from `market.clock.*`.
@Tag("unit")
class VenueClockConfigurationTest {

    private static final Instant NOW = Instant.parse("2026-10-08T12:00:00Z");

    @Test
    @DisplayName("with nothing set the venue runs on the system clock")
    void withNothingSetTheVenueRunsOnTheSystemClock() {
        assertThat(VenueClockConfiguration.create(new ClockProperties(null, null, null, null), NOW))
                .isSameAs(VenueClock.SYSTEM);
    }

    @Test
    @DisplayName("an offset starts that far from the anchor")
    void anOffsetStartsThatFarFromTheAnchor() {
        VenueClock clock = VenueClockConfiguration.create(
                new ClockProperties(null, Duration.ofHours(-6), null, real(-10)), NOW);

        // Ten real seconds after the anchor, six hours behind it.
        assertThat(clock.instant()).isBetween(real(-10).minus(Duration.ofHours(6)).plusSeconds(9),
                real(-10).minus(Duration.ofHours(6)).plusSeconds(12));
        assertThat(clock.rate()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a start and a rate run from the start at that speed")
    void aStartAndARateRunFromTheStartAtThatSpeed() {
        Instant start = Instant.parse("2026-01-05T09:00:00Z");
        VenueClock clock = VenueClockConfiguration.create(new ClockProperties(start, null, 60.0, real(-10)), NOW);

        // Ten real seconds at sixty times real speed: ten venue minutes.
        assertThat(clock.instant()).isBetween(start.plusSeconds(590), start.plusSeconds(700));
        assertThat(clock.rate()).isEqualTo(60.0);
    }

    @Test
    @DisplayName("a rate alone runs from now at that speed")
    void aRateAloneRunsFromNowAtThatSpeed() {
        VenueClock clock = VenueClockConfiguration.create(new ClockProperties(null, null, 0.0, null), NOW);

        assertThat(clock).isInstanceOf(ScaledVenueClock.class);
        assertThat(clock.instant()).as("stopped at the default anchor").isEqualTo(NOW);
    }

    @Test
    @DisplayName("start and offset together are refused")
    void startAndOffsetTogetherAreRefused() {
        assertThatThrownBy(() -> VenueClockConfiguration.create(
                new ClockProperties(NOW, Duration.ofHours(1), null, null), NOW))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market.clock.start");
    }

    @Test
    @DisplayName("two processes given the same values read the same time")
    void twoProcessesGivenTheSameValuesReadTheSameTime() {
        ClockProperties shared = new ClockProperties(Instant.parse("2026-01-05T09:00:00Z"), null, 4.0, real(-30));

        VenueClock first = VenueClockConfiguration.create(shared, real(-20));
        VenueClock second = VenueClockConfiguration.create(shared, real(-1));

        assertThat(Math.abs(first.millis() - second.millis())).isLessThan(50L);
    }

    @Test
    @DisplayName("the clock is bound from start up properties and given to every clock aware bean")
    void theClockIsBoundFromStartUpPropertiesAndGivenToEveryClockAwareBean() {
        try (ConfigurableApplicationContext context = start("--market.clock.offset=-6h",
                "--market.clock.rate=2.5", "--market.clock.anchor=2026-10-08T12:00:00Z")) {
            VenueClock clock = context.getBean(VenueClock.class);
            assertThat(clock).isInstanceOf(ScaledVenueClock.class);
            assertThat(clock.rate()).isEqualTo(2.5);
            assertThat(context.getBean(Recorder.class).clock).isSameAs(clock);
            assertThat(context.getBean(java.time.Clock.class).millis())
                    .isBetween(clock.millis() - 50, clock.millis() + 50);
        }
        try (ConfigurableApplicationContext context = start()) {
            assertThat(context.getBean(VenueClock.class)).isSameAs(VenueClock.SYSTEM);
        }
    }

    private static ConfigurableApplicationContext start(final String... arguments) {
        return new SpringApplicationBuilder(Props.class, VenueClockConfiguration.class)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).run(arguments);
    }

    private static Instant real(final long secondsFromNow) {
        return Instant.ofEpochMilli(System.currentTimeMillis()).plusSeconds(secondsFromNow);
    }

    @Configuration
    @EnableConfigurationProperties({ClockProperties.class, TradingScheduleProperties.class})
    static class Props {
        @Bean
        Recorder recorder() {
            return new Recorder();
        }
    }

    /// A clock-aware bean that records what it was given.
    static final class Recorder implements VenueClockAware {
        private VenueClock clock = VenueClock.SYSTEM;

        @Override
        public void setVenueClock(final VenueClock venueClock) {
            this.clock = venueClock;
        }
    }
}
