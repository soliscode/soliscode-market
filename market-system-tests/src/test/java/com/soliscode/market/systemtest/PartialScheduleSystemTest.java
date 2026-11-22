/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.time.LocalTime;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.SharedPortAllocator;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0338: a venue starts with an instrument whose `schedule` gives only `opening-uncross-time` and
/// `open-time` (`topology-a-partial-schedule`). It stopped at start-up with a NullPointerException
/// before; the times it leaves out now take the venue's default schedule's.
@Tag("system")
class PartialScheduleSystemTest {

    private static final int MSFT = 7;

    @Test
    void aVenueStartsWithAnInstrumentScheduleGivenInPart() throws Exception {
        try (ConfigurableApplicationContext venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a", "topology-a-partial-schedule")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + SharedPortAllocator.allocate(),
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("partial-schedule-dc-"),
                        "--market.transport.type=IN_PROCESS",
                        "--market.persistence.enabled=false",
                        "--market.metrics.enabled=false")) {
            assertThat(venue.isRunning()).isTrue();
            Schedule schedule = venue.getBean(TradingScheduler.class).scheduleFor(MSFT);
            assertThat(schedule.openingUncross()).isEqualTo(LocalTime.of(9, 30));
            assertThat(schedule.openTime()).isEqualTo(LocalTime.of(9, 30, 1));
            assertThat(schedule.preClose()).isEqualTo(LocalTime.of(15, 55));
            assertThat(schedule.closingUncross()).isEqualTo(LocalTime.of(16, 0));
            assertThat(schedule.postCloseEndTime()).isEqualTo(LocalTime.of(16, 30));
        }
    }
}
