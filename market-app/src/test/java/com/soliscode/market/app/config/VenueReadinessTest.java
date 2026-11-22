/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0257: the readiness file is written once the venue's conditions hold, is withdrawn when the
/// venue stops, and a stale one from an earlier run is removed at start-up.
@Tag("unit")
class VenueReadinessTest {

    @Test
    @DisplayName("the file is written once the conditions hold and removed when the venue stops")
    void theFileIsWrittenOnceTheConditionsHoldAndRemovedWhenTheVenueStops(@TempDir final Path dir)
            throws Exception {
        Path file = dir.resolve("run").resolve("market.ready");
        AtomicBoolean connected = new AtomicBoolean();
        VenueReadiness readiness = new VenueReadiness(file, List.of(connected::get), Duration.ofSeconds(5),
                "order-entry-port=9001, market-data-port=9002");
        Thread.ofPlatform().start(() -> {
            LockSupport.parkNanos(200_000_000L);
            connected.set(true);
        });

        assertThat(readiness.markReady()).isTrue();

        assertThat(readiness.isReady()).isTrue();
        assertThat(Files.readAllLines(file)).contains("ready=true", "order-entry-port=9001", "market-data-port=9002")
                .anyMatch(line -> line.startsWith("pid="));

        readiness.markStopping();
        assertThat(file).doesNotExist();
        assertThat(readiness.isReady()).isFalse();
    }

    @Test
    @DisplayName("a file left by an earlier run is removed at start up")
    void aFileLeftByAnEarlierRunIsRemovedAtStartUp(@TempDir final Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("market.ready"), "ready=true\n");

        new VenueReadiness(file, List.of(() -> false), Duration.ofSeconds(5), "order-entry-port=1");

        assertThat(file).doesNotExist();
    }

    @Test
    @DisplayName("conditions that do not hold in time leave no file")
    void conditionsThatDoNotHoldInTimeLeaveNoFile(@TempDir final Path dir) {
        Path file = dir.resolve("market.ready");
        VenueReadiness readiness = new VenueReadiness(file, List.of(() -> false), Duration.ofMillis(200), "x=1");

        assertThat(readiness.markReady()).isFalse();
        assertThat(file).doesNotExist();
    }
}
