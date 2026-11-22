/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.time.Duration;
import java.util.List;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for the argument checks of [CircuitBreaker] and [SupervisedProcess].
@Tag("unit")
class AgentValidationTest {

    @Test
    @DisplayName("a circuit breaker needs a threshold of at least one and a positive window")
    void circuitBreakerArguments() {
        rejects(() -> new CircuitBreaker(0, Duration.ofSeconds(1)), "failureThreshold must be >= 1");
        rejects(() -> new CircuitBreaker(1, null), "windowDuration must be positive");
        rejects(() -> new CircuitBreaker(1, Duration.ofSeconds(-1)), "windowDuration must be positive");
        rejects(() -> new CircuitBreaker(1, Duration.ZERO), "windowDuration must be positive");
        assertThat(new CircuitBreaker(1, Duration.ofSeconds(1)).isOpen()).isFalse();
    }

    @Test
    @DisplayName("a supervised process needs a role and a command")
    void supervisedProcessArguments() {
        rejects(() -> new SupervisedProcess(null, List.of("java")), "role required");
        rejects(() -> new SupervisedProcess(" ", List.of("java")), "role required");
        rejects(() -> new SupervisedProcess("audit", List.of()), "command must be non-empty");
        SupervisedProcess process = new SupervisedProcess("audit", List.of("java"));
        assertThat(process.isRunning()).isFalse();
        assertThat(process.pid()).isEqualTo(-1L);
    }

    private static void rejects(final ThrowingCallable construct, final String message) {
        assertThatThrownBy(construct).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
