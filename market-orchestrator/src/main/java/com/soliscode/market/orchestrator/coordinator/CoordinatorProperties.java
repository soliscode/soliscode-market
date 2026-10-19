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
        if (coordinatorId == null || coordinatorId.isBlank()) {
            throw new IllegalArgumentException("market.orchestrator.coordinator.coordinator-id is required");
        }
        if (etcdEndpoints == null || etcdEndpoints.isBlank()) {
            throw new IllegalArgumentException("market.orchestrator.coordinator.etcd-endpoints is required");
        }
        if (etcdManifestKey == null || etcdManifestKey.isBlank()) {
            etcdManifestKey = "/market/orchestrator/manifest";
        }
        if (etcdDeploysKeyPrefix == null || etcdDeploysKeyPrefix.isBlank()) {
            etcdDeploysKeyPrefix = "/market/orchestrator/deploys/";
        }
        if (etcdMigrationsKeyPrefix == null || etcdMigrationsKeyPrefix.isBlank()) {
            etcdMigrationsKeyPrefix = "/market/orchestrator/migrations/";
        }
        if (etcdSessionBindingsKeyPrefix == null || etcdSessionBindingsKeyPrefix.isBlank()) {
            etcdSessionBindingsKeyPrefix = "/market/orchestrator/session/";
        }
        if (etcdHostsKeyPrefix == null || etcdHostsKeyPrefix.isBlank()) {
            etcdHostsKeyPrefix = "/market/orchestrator/hosts/";
        }
        if (etcdHostsTtlSeconds <= 0) {
            etcdHostsTtlSeconds = 4;
        }
        if (etcdAuditKeyPrefix == null || etcdAuditKeyPrefix.isBlank()) {
            etcdAuditKeyPrefix = "/market/orchestrator/audit/";
        }
        if (etcdLeaseKeyPath == null || etcdLeaseKeyPath.isBlank()) {
            etcdLeaseKeyPath = "/market/orchestrator/coordinator/lease";
        }
        if (leaseTtlSeconds <= 0) {
            leaseTtlSeconds = 10;
        }
        if (migrationPhasePollInterval == null) {
            migrationPhasePollInterval = Duration.ofMillis(100);
        }
        if (migrationPhaseTimeout == null) {
            migrationPhaseTimeout = Duration.ofSeconds(60);
        }
        if (migrationCatchUpGapThreshold <= 0) {
            migrationCatchUpGapThreshold = 10L;
        }
        if (migrationSubscribeForwarderLagAbortThreshold <= 0) {
            migrationSubscribeForwarderLagAbortThreshold = 1000L;
        }
        if (warmStabilitySeconds <= 0) {
            warmStabilitySeconds = 30L;
        }
        if (minEtcdQuorum <= 0) {
            minEtcdQuorum = 1;
        }
        if (agentBaseUrlPattern == null || agentBaseUrlPattern.isBlank()) {
            agentBaseUrlPattern = "http://{address}:9999";
        }
        if (handoffPhaseTimeout == null) {
            handoffPhaseTimeout = Duration.ofSeconds(10);
        }
        if (transportRoot == null || transportRoot.isBlank()) {
            transportRoot = "/tmp/market-orchestrator-transport";
        }
        agentBaseUrls = agentBaseUrls == null ? java.util.Map.of() : java.util.Map.copyOf(agentBaseUrls);
        if (aeronBasePort <= 0) {
            aeronBasePort = ManifestHostResolver.DEFAULT_AERON_BASE_PORT;
        }
    }
}
