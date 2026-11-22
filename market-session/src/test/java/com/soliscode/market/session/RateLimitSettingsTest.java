/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Rule RL-19: each setter bumps only its own concern's generation (T-0375).
@Tag("unit")
class RateLimitSettingsTest {

    private record Gens(long sw, long bucket, long queue, long breach, long warning, long reset) {
        static Gens of(final RateLimitSettings s) {
            return new Gens(s.switchGeneration(), s.bucketGeneration(), s.queueGeneration(), s.breachGeneration(),
                    s.warningGeneration(), s.testResetGeneration());
        }
    }

    @Test
    @DisplayName("the boot values are the documented defaults")
    void defaults() {
        RateLimitSettings s = RateLimitSettings.withDefaults(false);
        assertThat(s.enabled()).isFalse();
        assertThat(s.sessionCapacity()).isEqualTo(100.0);
        assertThat(s.sessionRefillPerSecond()).isEqualTo(50.0);
        assertThat(s.action()).isEqualTo(RateLimitAction.REJECT);
        assertThat(s.queueMaxMessages()).isEqualTo(100);
        assertThat(s.queueMaxWaitMillis()).isEqualTo(1000L);
        assertThat(s.disconnectEnabled()).isFalse();
        assertThat(s.disconnectMaxThrottled()).isEqualTo(100);
        assertThat(s.disconnectWindowSeconds()).isEqualTo(10);
        assertThat(s.warningThresholdPct()).isZero();
    }

    @Test
    @DisplayName("a change bumps its own concern's generation and no other")
    void perConcernGenerations() {
        RateLimitSettings s = RateLimitSettings.withDefaults(true);
        Gens g0 = Gens.of(s);
        s.setEnabled(false);
        assertThat(Gens.of(s)).isEqualTo(new Gens(g0.sw() + 1, g0.bucket(), g0.queue(), g0.breach(),
                g0.warning(), g0.reset()));
        s.setSessionCapacity(5);
        s.setSessionRefillPerSecond(5);
        assertThat(s.bucketGeneration()).isEqualTo(g0.bucket() + 2);
        s.setAction(RateLimitAction.QUEUE);
        s.setQueueMaxMessages(3);
        s.setQueueMaxWaitMillis(3);
        assertThat(s.queueGeneration()).isEqualTo(g0.queue() + 3);
        s.setDisconnectEnabled(true);
        s.setDisconnectMaxThrottled(2);
        s.setDisconnectWindowSeconds(2);
        assertThat(s.breachGeneration()).isEqualTo(g0.breach() + 3);
        s.setWarningThresholdPct(20);
        assertThat(s.warningGeneration()).isEqualTo(g0.warning() + 1);
        Gens before = Gens.of(s);
        s.setOtrMaxRatio(3);
        s.setOtrAction(RateLimitChecker.OtrAction.REJECT);
        assertThat(Gens.of(s)).as("an OTR change has no generation").isEqualTo(before);
        s.requestTestReset();
        assertThat(s.testResetGeneration()).isEqualTo(g0.reset() + 1);
        assertThat(s.bucketGeneration()).isEqualTo(before.bucket());
    }
}
