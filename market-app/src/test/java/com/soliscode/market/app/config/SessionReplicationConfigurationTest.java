/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0269 (ADR 043) — the session process's replication archive runs on the embedded media driver,
/// else on `market.artio.aeron-directory`, else on Aeron's default directory.
@Tag("unit")
class SessionReplicationConfigurationTest {

    @Test
    @DisplayName("the embedded driver comes first")
    void theEmbeddedDriverComesFirst() {
        MediaDriver driver = mock(MediaDriver.class);
        when(driver.aeronDirectoryName()).thenReturn("/dev/shm/embedded");
        assertThat(SessionReplicationConfiguration.aeronDirectory(driver, artio("/dev/shm/configured")))
                .isEqualTo("/dev/shm/embedded");
    }

    @Test
    @DisplayName("without one, the configured directory")
    void withoutOneTheConfiguredDirectory() {
        assertThat(SessionReplicationConfiguration.aeronDirectory(null, artio("/dev/shm/configured")))
                .isEqualTo("/dev/shm/configured");
    }

    @Test
    @DisplayName("with neither, Aeron's default")
    void withNeitherAeronsDefault() {
        assertThat(SessionReplicationConfiguration.aeronDirectory(null, artio("")))
                .isEqualTo(CommonContext.getAeronDirectoryName());
        MediaDriver driver = mock(MediaDriver.class);
        when(driver.aeronDirectoryName()).thenReturn(" ");
        assertThat(SessionReplicationConfiguration.aeronDirectory(driver, artio("/dev/shm/configured")))
                .as("a driver with no directory").isEqualTo(CommonContext.getAeronDirectoryName());
    }

    private static ArtioProperties artio(final String aeronDirectory) {
        return new ArtioProperties(true, false, aeronDirectory, "SHARED", null, null, null, 0L);
    }
}
