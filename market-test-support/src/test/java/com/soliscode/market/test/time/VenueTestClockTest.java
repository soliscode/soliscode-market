/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.time;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

import com.soliscode.market.api.VenueClock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// How the fixed test clock is put on a JVM and handed to a child venue.
@Tag("unit")
class VenueTestClockTest {

    private static final String[] PROPERTIES = {"market.test.clock", "market.clock.start", "market.clock.anchor",
        "market.clock.offset", "java.io.tmpdir"};

    private final Map<String, String> saved = new HashMap<>();

    @BeforeEach
    void saveProperties() {
        for (final String key : PROPERTIES) {
            String value = System.getProperty(key);
            if (value != null) {
                saved.put(key, value);
            }
            if (!"java.io.tmpdir".equals(key)) {
                System.clearProperty(key);
            }
        }
    }

    @AfterEach
    void restoreProperties() {
        for (final String key : PROPERTIES) {
            String value = saved.get(key);
            if (value != null) {
                System.setProperty(key, value);
            } else {
                System.clearProperty(key);
            }
        }
    }

    @Test
    void installSetsTheStartAndAnAnchorOnce() {
        assertThat(VenueTestClock.isInstalled()).isFalse();

        VenueTestClock.install();

        assertThat(VenueTestClock.isInstalled()).isTrue();
        assertThat(System.getProperty("market.clock.start")).isEqualTo(VenueTestClock.START.toString());
        String anchor = System.getProperty("market.clock.anchor");
        assertThat(anchor).isNotNull();
        System.setProperty("market.clock.anchor", "kept");
        VenueTestClock.install();
        assertThat(System.getProperty("market.clock.anchor")).isEqualTo("kept");
    }

    @Test
    void installDoesNothingOnTheSystemClockOrWithAnOffsetConfigured() {
        System.setProperty("market.test.clock", "system");
        VenueTestClock.install();
        assertThat(VenueTestClock.isInstalled()).isFalse();

        System.clearProperty("market.test.clock");
        System.setProperty("market.clock.offset", "PT1H");
        VenueTestClock.install();
        assertThat(VenueTestClock.isInstalled()).isFalse();
    }

    @Test
    void aChildVenueIsGivenTheClockAndTheTemporaryFolder() {
        System.setProperty("java.io.tmpdir", "/tmp/fork-1");
        assertThat(VenueTestClock.jvmArgs()).containsExactly("-Djava.io.tmpdir=/tmp/fork-1");

        System.setProperty("market.clock.start", "2026-01-05T12:00:00Z");
        assertThat(VenueTestClock.jvmArgs()).containsExactly("-Djava.io.tmpdir=/tmp/fork-1");

        System.setProperty("market.clock.anchor", "2026-11-17T10:00:00Z");
        assertThat(VenueTestClock.javaToolOptions()).isEqualTo("-Dmarket.clock.start=2026-01-05T12:00:00Z"
                + " -Dmarket.clock.anchor=2026-11-17T10:00:00Z -Djava.io.tmpdir=/tmp/fork-1");

        System.setProperty("java.io.tmpdir", " ");
        assertThat(VenueTestClock.jvmArgs()).hasSize(2);
    }

    @Test
    void aVenueOnTheSystemClockCannotBeMovedAndIsNotReset() {
        ApplicationContext venue = mock(ApplicationContext.class);
        when(venue.getBean(VenueClock.class)).thenReturn(mock(VenueClock.class));

        assertThatThrownBy(() -> VenueTestClock.of(venue)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("system clock");
        VenueTestClock.reset(venue);
    }
}
