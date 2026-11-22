/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// Coordinator-side configuration bound at `market.orchestrator.coordinator.*`.
///
/// Flat record to avoid the Spring Boot nested-record-binding fragility
/// noted in user memory.
///
/// @param coordinatorId stable identity of this coordinator instance (required)
/// @param etcdEndpoints comma-separated etcd client endpoints (required)
/// @param etcdManifestKey etcd key holding the current deployment manifest
/// @param etcdDeploysKeyPrefix etcd key prefix under which deploy records live
/// @param etcdMigrationsKeyPrefix etcd key prefix under which migration records live
/// @param etcdSessionBindingsKeyPrefix etcd key prefix for session-binding records
/// @param etcdHostsKeyPrefix etcd key prefix under which host self-reports live
/// @param etcdHostsTtlSeconds lease TTL, in seconds, applied to host self-report keys
/// @param etcdAuditKeyPrefix etcd key prefix under which audit records are mirrored
/// @param etcdLeaseKeyPath etcd key used to hold the coordinator leadership lease
/// @param leaseTtlSeconds TTL, in seconds, of the coordinator leadership lease
/// @param migrationPhasePollInterval poll interval between migration phase status checks
/// @param migrationPhaseTimeout maximum time to wait for a single migration phase
/// @param migrationCatchUpGapThreshold sequence-gap threshold below which a catch-up is considered complete
/// @param migrationSubscribeForwarderLagAbortThreshold subscribe-forwarder lag at which a migration is aborted
/// @param warmStabilitySeconds seconds a warmed process must stay healthy before promotion
/// @param minEtcdQuorum minimum etcd quorum size required before deploys proceed
/// @param agentBearerToken shared bearer token used to authenticate to host agents
/// @param agentBaseUrlPattern URL template for reaching a host agent, with `{address}` placeholder
/// @param handoffPhaseTimeout maximum time to wait for a leadership/role handoff phase
/// @param transportRoot filesystem root for the in-process transport artifacts
/// @param agentBaseUrls a host's agent URL by host id, overriding `agentBaseUrlPattern` for that
///     host (T-0092: several simulated hosts on one machine, whose agents listen on different ports)
/// @param aeronBasePort first UDP port of the Aeron channels of a Topology C+ deployment (T-0092; see
///     `ManifestHostResolver`); default 40000
@ConfigurationProperties(prefix = "market.orchestrator.coordinator")
public record CoordinatorProperties(
    String coordinatorId,
    String etcdEndpoints,
    String etcdManifestKey,
    String etcdDeploysKeyPrefix,
    String etcdMigrationsKeyPrefix,
    String etcdSessionBindingsKeyPrefix,
    String etcdHostsKeyPrefix,
    long etcdHostsTtlSeconds,
    String etcdAuditKeyPrefix,
    String etcdLeaseKeyPath,
    long leaseTtlSeconds,
    Duration migrationPhasePollInterval,
    Duration migrationPhaseTimeout,
    long migrationCatchUpGapThreshold,
    long migrationSubscribeForwarderLagAbortThreshold,
    long warmStabilitySeconds,
    int minEtcdQuorum,
    String agentBearerToken,
    String agentBaseUrlPattern,
    Duration handoffPhaseTimeout,
    String transportRoot,
    java.util.Map<String, String> agentBaseUrls,
    int aeronBasePort
) {
    /// Validates required fields and applies defaults for unset optional values.
    public CoordinatorProperties {
        required(coordinatorId, "market.orchestrator.coordinator.coordinator-id is required");
        required(etcdEndpoints, "market.orchestrator.coordinator.etcd-endpoints is required");
        etcdManifestKey = orDefault(etcdManifestKey, "/market/orchestrator/manifest");
        etcdDeploysKeyPrefix = orDefault(etcdDeploysKeyPrefix, "/market/orchestrator/deploys/");
        etcdMigrationsKeyPrefix = orDefault(etcdMigrationsKeyPrefix, "/market/orchestrator/migrations/");
        etcdSessionBindingsKeyPrefix = orDefault(etcdSessionBindingsKeyPrefix, "/market/orchestrator/session/");
        etcdHostsKeyPrefix = orDefault(etcdHostsKeyPrefix, "/market/orchestrator/hosts/");
        etcdHostsTtlSeconds = positiveOr(etcdHostsTtlSeconds, 4);
        etcdAuditKeyPrefix = orDefault(etcdAuditKeyPrefix, "/market/orchestrator/audit/");
        etcdLeaseKeyPath = orDefault(etcdLeaseKeyPath, "/market/orchestrator/coordinator/lease");
        leaseTtlSeconds = positiveOr(leaseTtlSeconds, 10);
        migrationPhasePollInterval = orDefault(migrationPhasePollInterval, Duration.ofMillis(100));
        migrationPhaseTimeout = orDefault(migrationPhaseTimeout, Duration.ofSeconds(60));
        migrationCatchUpGapThreshold = positiveOr(migrationCatchUpGapThreshold, 10L);
        migrationSubscribeForwarderLagAbortThreshold = positiveOr(migrationSubscribeForwarderLagAbortThreshold, 1000L);
        warmStabilitySeconds = positiveOr(warmStabilitySeconds, 30L);
        minEtcdQuorum = positiveOr(minEtcdQuorum, 1);
        agentBaseUrlPattern = orDefault(agentBaseUrlPattern, "http://{address}:9999");
        handoffPhaseTimeout = orDefault(handoffPhaseTimeout, Duration.ofSeconds(10));
        transportRoot = orDefault(transportRoot, "/tmp/market-orchestrator-transport");
        agentBaseUrls = agentBaseUrls == null ? java.util.Map.of() : java.util.Map.copyOf(agentBaseUrls);
        aeronBasePort = positiveOr(aeronBasePort, ManifestHostResolver.DEFAULT_AERON_BASE_PORT);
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
