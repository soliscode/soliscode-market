package com.soliscode.market.orchestrator.manifest;

import java.util.List;

/// The orchestrator's authoritative description of a deployment: which
/// hosts exist, which roles run on each, which artefact + config to
/// deploy, where to find secrets, where to send observability data.
///
/// Persisted in etcd at `/market/orchestrator/manifest` by
/// [com.soliscode.market.orchestrator.etcd.EtcdManifestStore]; validated
/// at write time by [ManifestValidator] against the per-topology rules
/// from ADR-027.
///
/// @param version monotonic version of the manifest schema (start at 1)
/// @param topology canonical topology kind (A / B / C / D / E)
/// @param region region identifier (e.g. `us-east-prod`); required for
///   Topology B+ since etcd keys are region-scoped
/// @param artifact deployable artefact + config overlay
/// @param hosts host inventory and per-host role assignments
/// @param secrets where to find runtime secrets
/// @param observability observability endpoints
public record DeploymentManifest(
    int version,
    TopologyKind topology,
    String region,
    ArtifactSpec artifact,
    List<HostSpec> hosts,
    SecretsSpec secrets,
    ObservabilitySpec observability
) {
    /// Validates the manifest's required fields and value constraints.
    public DeploymentManifest {
        if (version <= 0) {
            throw new IllegalArgumentException("Manifest version must be positive");
        }
        if (topology == null) {
            throw new IllegalArgumentException("Manifest.topology is required");
        }
        if (region == null || region.isBlank()) {
            throw new IllegalArgumentException("Manifest.region is required");
        }
        if (artifact == null) {
            throw new IllegalArgumentException("Manifest.artifact is required");
        }
        if (hosts == null || hosts.isEmpty()) {
            throw new IllegalArgumentException("Manifest.hosts is required and non-empty");
        }
        if (secrets == null) {
            throw new IllegalArgumentException("Manifest.secrets is required");
        }
        if (observability == null) {
            throw new IllegalArgumentException("Manifest.observability is required");
        }
        hosts = List.copyOf(hosts);
    }
}
