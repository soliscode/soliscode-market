/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0092 — a venue channel's Aeron client connects to the configured media driver, else to the
/// process's embedded one, and is protected by the termination guard when there is one (T-0225).
@Tag("integration")
class VenueAeronClientTest {

    private static final long GUARD_DRIVER_TIMEOUT_MS = 45_000L;

    private static MediaDriver driver;

    @BeforeAll
    static void launchDriver() {
        driver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
    }

    @AfterAll
    static void closeDriver() {
        driver.close();
    }

    @Test
    @DisplayName("a blank directory means the embedded driver")
    void aBlankDirectoryMeansTheEmbeddedDriver() {
        try (VenueAeronClient client = VenueAeronClient.connect(" ", driver, null, "test", "market.x.dir")) {
            assertThat(client.aeron().context().aeronDirectoryName()).isEqualTo(driver.aeronDirectoryName());
            assertThat(client.aeron().context().driverTimeoutMs())
                    .as("no guard: Aeron's own timeout").isNotEqualTo(GUARD_DRIVER_TIMEOUT_MS);
        }
    }

    @Test
    @DisplayName("a configured directory is used, and the guard protects the client")
    void aConfiguredDirectoryIsUsedAndTheGuardProtects() {
        AeronClientTerminationGuard guard = new AeronClientTerminationGuard(GUARD_DRIVER_TIMEOUT_MS, 300L);
        try (VenueAeronClient client = VenueAeronClient.connect(driver.aeronDirectoryName(), null, guard, "test",
                "market.x.dir")) {
            assertThat(client.aeron().context().aeronDirectoryName()).isEqualTo(driver.aeronDirectoryName());
            assertThat(client.aeron().context().driverTimeoutMs()).isEqualTo(GUARD_DRIVER_TIMEOUT_MS);
        }
    }

    @Test
    @DisplayName("with neither a directory nor an embedded driver the start stops, naming the setting")
    void withNeitherTheStartStops() {
        assertThatThrownBy(() -> VenueAeronClient.connect("", null, null, "matching-channel", "market.x.dir"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("matching-channel needs a media driver: the embedded one (market.artio.enabled) or "
                        + "market.x.dir");
    }
}
