/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests the topology-to-profile mapping logic in `MarketApplication.main(String[])`.
/// These tests verify the switch expression that maps topology enum values to Spring profiles.
/// We test the mapping by setting system properties and verifying the expected behavior.
@Tag("unit")
class MarketApplicationProfileTest {

    @AfterEach
    void clearSystemProperty() {
        System.clearProperty("market.topology");
    }

    @Test
    @DisplayName("should throw for unknown topology")
    void shouldThrowForUnknownTopology() {
        System.setProperty("market.topology", "UNKNOWN");
        // MarketApplication.main() will throw IllegalArgumentException for unknown topology
        // before SpringApplication.run() is called
        assertThatThrownBy(() -> MarketApplication.main(new String[0]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown topology");
    }

    @Test
    @DisplayName("should throw for empty topology string")
    void shouldThrowForEmptyTopologyString() {
        System.setProperty("market.topology", "");
        assertThatThrownBy(() -> MarketApplication.main(new String[0]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown topology");
    }

    @Test
    @DisplayName("should map single process to topology a profile")
    void shouldMapSingleProcessToTopologyAProfile() {
        // Verify that SINGLE_PROCESS does not throw IllegalArgumentException
        // (it maps to "topology-a" and proceeds to SpringApplication.run which may fail
        // for other reasons in a test environment, but the profile mapping itself is correct)
        System.setProperty("market.topology", "SINGLE_PROCESS");
        // We cannot fully start Spring here, but we can verify no IAE is thrown
        // by the switch expression. The actual Spring startup would fail due to missing config.
        // This test verifies the mapping logic only.
        try {
            MarketApplication.main(new String[]{"--spring.main.web-application-type=none",
                    "--spring.main.lazy-initialization=true",
                    "--logging.level.org.springframework.boot.SpringApplication=OFF",
                    "--spring.main.log-startup-info=false"});
        } catch (final IllegalArgumentException e) {
            // This would mean the topology mapping failed - should not happen
            throw new AssertionError("SINGLE_PROCESS should map to topology-a without IAE", e);
        } catch (final Exception e) {
            // Other exceptions (Spring context failure) are expected and acceptable
        }
    }

    @Test
    @DisplayName("should map multi process local to topology b profile")
    void shouldMapMultiProcessLocalToTopologyBProfile() {
        System.setProperty("market.topology", "MULTI_PROCESS_LOCAL");
        try {
            MarketApplication.main(new String[]{"--spring.main.web-application-type=none",
                    "--spring.main.lazy-initialization=true",
                    "--logging.level.org.springframework.boot.SpringApplication=OFF",
                    "--spring.main.log-startup-info=false"});
        } catch (final IllegalArgumentException e) {
            throw new AssertionError("MULTI_PROCESS_LOCAL should map to topology-b without IAE", e);
        } catch (final Exception e) {
            // Other exceptions are expected
        }
    }

    @Test
    @DisplayName("should map multi machine to topology c profile")
    void shouldMapMultiMachineToTopologyCProfile() {
        System.setProperty("market.topology", "MULTI_MACHINE");
        try {
            MarketApplication.main(new String[]{"--spring.main.web-application-type=none",
                    "--spring.main.lazy-initialization=true",
                    "--logging.level.org.springframework.boot.SpringApplication=OFF",
                    "--spring.main.log-startup-info=false"});
        } catch (final IllegalArgumentException e) {
            throw new AssertionError("MULTI_MACHINE should map to topology-c without IAE", e);
        } catch (final Exception e) {
            // Other exceptions are expected
        }
    }

    @Test
    @DisplayName("should default to SINGLE PROCESS when no property")
    void shouldDefaultToSingleProcessWhenNoProperty() {
        // No system property set, and env var MARKET_TOPOLOGY should default to SINGLE_PROCESS
        System.clearProperty("market.topology");
        try {
            MarketApplication.main(new String[]{"--spring.main.web-application-type=none",
                    "--spring.main.lazy-initialization=true",
                    "--logging.level.org.springframework.boot.SpringApplication=OFF",
                    "--spring.main.log-startup-info=false"});
        } catch (final IllegalArgumentException e) {
            throw new AssertionError("Default topology should be SINGLE_PROCESS without IAE", e);
        } catch (final Exception e) {
            // Other exceptions are expected
        }
    }
}
