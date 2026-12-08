/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 065 (T-0310): the reply window's deadline is a function of the arming command's logged time and the
/// timeout; the monitor reads no clock and arms nothing.
@Tag("unit")
class NegotiationTimeoutMonitorTest {

    @Test
    @DisplayName("is enabled when the timeout is positive and disabled at zero")
    void isEnabledWhenTheTimeoutIsPositiveAndDisabledAtZero() {
        assertThat(new NegotiationTimeoutMonitor(30).isEnabled()).isTrue();
        assertThat(new NegotiationTimeoutMonitor(30).timeoutMs()).isEqualTo(30_000L);
        assertThat(new NegotiationTimeoutMonitor(0).isEnabled()).isFalse();
        assertThat(new NegotiationTimeoutMonitor(-5).timeoutMs()).isZero();
    }

    @Test
    @DisplayName("the run's start command sets the timeout")
    void theRunsStartCommandSetsTheTimeout() {
        NegotiationTimeoutMonitor monitor = new NegotiationTimeoutMonitor(0);
        monitor.setTimeoutSeconds(7);
        assertThat(monitor.timeoutMs()).isEqualTo(7_000L);
    }

    @Test
    @DisplayName("the deadline is the logged time plus the timeout, none without a timeout")
    void theDeadlineIsTheLoggedTimePlusTheTimeoutNoneWithoutATimeout() {
        assertThat(NegotiationTimeoutMonitor.deadline(1_000L, 500L)).isEqualTo(1_500L);
        assertThat(NegotiationTimeoutMonitor.deadline(1_000L, 0L)).isZero();
    }
}
