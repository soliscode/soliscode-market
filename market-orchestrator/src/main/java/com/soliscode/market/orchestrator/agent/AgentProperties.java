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
