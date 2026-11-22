/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// Agent-side configuration bound at `market.orchestrator.agent.*`.
///
/// Per the memory note about Spring Boot nested-record binding, this
/// uses a flat record (no nested records) to avoid silent null bindings
/// under mixed YAML/CLI sources.
///
/// @param hostId stable identity of the host this agent runs on (required)
/// @param agentVersion the agent build version, reported to the coordinator (required)
/// @param reportInterval interval between host self-reports to etcd
/// @param respawnTimeout maximum time to wait for a respawned process to come up
/// @param healthPollInterval interval between health polls of managed processes
/// @param healthFailureThreshold consecutive failed health polls before a process is unhealthy
/// @param circuitBreakerConsecutiveFailures consecutive respawn failures that trip the circuit breaker
/// @param circuitBreakerWindow time window over which consecutive failures are counted
/// @param gracefulShutdownTimeout grace period granted on SIGTERM before escalating to SIGKILL
/// @param etcdHostsKeyPrefix etcd key prefix under which this agent publishes its self-report
/// @param etcdHostsTtlSeconds lease TTL, in seconds, applied to the self-report key
@ConfigurationProperties(prefix = "market.orchestrator.agent")
public record AgentProperties(
    String hostId,
    String agentVersion,
    Duration reportInterval,
    Duration respawnTimeout,
    Duration healthPollInterval,
    int healthFailureThreshold,
    int circuitBreakerConsecutiveFailures,
    Duration circuitBreakerWindow,
    Duration gracefulShutdownTimeout,
    String etcdHostsKeyPrefix,
    long etcdHostsTtlSeconds
) {
    /// Validates required fields and applies defaults for unset optional values.
    public AgentProperties {
        required(hostId, "market.orchestrator.agent.host-id is required");
        required(agentVersion, "market.orchestrator.agent.agent-version is required");
        reportInterval = orDefault(reportInterval, Duration.ofSeconds(2));
        respawnTimeout = orDefault(respawnTimeout, Duration.ofSeconds(5));
        healthPollInterval = orDefault(healthPollInterval, Duration.ofSeconds(2));
        healthFailureThreshold = positiveOr(healthFailureThreshold, 3);
        circuitBreakerConsecutiveFailures = positiveOr(circuitBreakerConsecutiveFailures, 3);
        circuitBreakerWindow = orDefault(circuitBreakerWindow, Duration.ofMinutes(5));
        gracefulShutdownTimeout = orDefault(gracefulShutdownTimeout, Duration.ofSeconds(30));
        etcdHostsKeyPrefix = orDefault(etcdHostsKeyPrefix, "/market/orchestrator/hosts/");
        // 2 × reportInterval default
        etcdHostsTtlSeconds = positiveOr(etcdHostsTtlSeconds, 4);
    }

    private static void required(final String value, final String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String orDefault(final String value, final String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static Duration orDefault(final Duration value, final Duration fallback) {
        return value == null ? fallback : value;
    }

    private static long positiveOr(final long value, final long fallback) {
        return value <= 0 ? fallback : value;
    }

    private static int positiveOr(final int value, final int fallback) {
        return value <= 0 ? fallback : value;
    }
}
