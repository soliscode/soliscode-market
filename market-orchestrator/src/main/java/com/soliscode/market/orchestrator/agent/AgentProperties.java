package com.soliscode.market.orchestrator.agent;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// Agent-side configuration bound at `market.orchestrator.agent.*`.
///
/// Per the memory note about Spring Boot nested-record binding, this
/// uses a flat record (no nested records) to avoid silent null bindings
/// under mixed YAML/CLI sources.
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
    public AgentProperties {
        if (hostId == null || hostId.isBlank()) {
            throw new IllegalArgumentException("market.orchestrator.agent.host-id is required");
        }
        if (agentVersion == null || agentVersion.isBlank()) {
            throw new IllegalArgumentException("market.orchestrator.agent.agent-version is required");
        }
        if (reportInterval == null) {
            reportInterval = Duration.ofSeconds(2);
        }
        if (respawnTimeout == null) {
            respawnTimeout = Duration.ofSeconds(5);
        }
        if (healthPollInterval == null) {
            healthPollInterval = Duration.ofSeconds(2);
        }
        if (healthFailureThreshold <= 0) {
            healthFailureThreshold = 3;
        }
        if (circuitBreakerConsecutiveFailures <= 0) {
            circuitBreakerConsecutiveFailures = 3;
        }
        if (circuitBreakerWindow == null) {
            circuitBreakerWindow = Duration.ofMinutes(5);
        }
        if (gracefulShutdownTimeout == null) {
            gracefulShutdownTimeout = Duration.ofSeconds(30);
        }
        if (etcdHostsKeyPrefix == null || etcdHostsKeyPrefix.isBlank()) {
            etcdHostsKeyPrefix = "/market/orchestrator/hosts/";
        }
        if (etcdHostsTtlSeconds <= 0) {
            // 2 × reportInterval default
            etcdHostsTtlSeconds = 4;
        }
    }
}
