/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Feature 042 tech design "Settings": the acceptor's defaults and ranges.
@Tag("unit")
class FixpSettingsTest {

    private static FixpSettings with(final int maxFrame, final Duration keepaliveMin, final Duration keepaliveMax,
            final int retransmitMax, final long slowBytes, final int reads) {
        return new FixpSettings(maxFrame, keepaliveMin, keepaliveMax, Duration.ofSeconds(5), Duration.ofSeconds(5),
                Duration.ofSeconds(30), retransmitMax, slowBytes, Duration.ofSeconds(30), reads);
    }

    @Test
    @DisplayName("the defaults are the tech design's")
    void defaults() {
        FixpSettings settings = FixpSettings.defaults();
        assertThat(settings.maxFrameBytes()).isEqualTo(4096);
        assertThat(settings.keepaliveMin()).isEqualTo(Duration.ofMillis(100));
        assertThat(settings.keepaliveMax()).isEqualTo(Duration.ofSeconds(60));
        assertThat(settings.negotiateTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(settings.establishTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(settings.timestampSkew()).isEqualTo(Duration.ofSeconds(30));
        assertThat(settings.retransmitMaxCount()).isEqualTo(5000);
        assertThat(settings.slowConsumerMaxBytes()).isEqualTo(4L * 1024 * 1024);
        assertThat(settings.slowConsumerTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(settings.readsPerPoll()).isEqualTo(16);
    }

    @Test
    @DisplayName("a frame size outside 512 to 65,535, bad keepalive bounds, or a count under 1 is refused")
    void ranges() {
        Duration min = Duration.ofMillis(100);
        Duration max = Duration.ofSeconds(60);
        assertThat(with(512, min, max, 1, 1, 1).maxFrameBytes()).isEqualTo(512);
        assertThat(with(65_535, min, min, 1, 1, 1).maxFrameBytes()).isEqualTo(65_535);
        assertThatThrownBy(() -> with(511, min, max, 1, 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> with(65_536, min, max, 1, 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> with(4096, Duration.ZERO, max, 1, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> with(4096, min.negated(), max, 1, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> with(4096, max, min, 1, 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> with(4096, min, max, 0, 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> with(4096, min, max, 1, 0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> with(4096, min, max, 1, 1, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("each timeout and the timestamp skew must be positive")
    void durations() {
        Duration min = Duration.ofMillis(100);
        Duration[] cases = {Duration.ZERO, Duration.ofSeconds(-1)};
        for (final Duration bad : cases) {
            assertThatThrownBy(() -> new FixpSettings(4096, min, min, bad, min, min, 1, 1, min, 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new FixpSettings(4096, min, min, min, bad, min, 1, 1, min, 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new FixpSettings(4096, min, min, min, min, bad, 1, 1, min, 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new FixpSettings(4096, min, min, min, min, min, 1, 1, bad, 1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
