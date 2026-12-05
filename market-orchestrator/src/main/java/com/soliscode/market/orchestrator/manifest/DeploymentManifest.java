/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.util.List;

import org.jspecify.annotations.Nullable;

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
/// @param eventFeed the `event-feed` role's artefact and Kafka settings (T-0197); required when a
///   host declares [RoleSpec#EVENT_FEED], otherwise `null`
/// @param matchingShards ADR 041 (T-0092): how many shards the matching layer has, each its own
///   matching cluster with a member on every [RoleSpec#MATCHING_MEMBER] host (one process per host
///   is a member of every shard); 1 when absent
/// @param marketData T-0266: the scaled-out market-data layer, run on the [RoleSpec#MARKET_DATA]
///   hosts, or `null` for none
public record DeploymentManifest(
    int version,
    TopologyKind topology,
    String region,
    ArtifactSpec artifact,
    List<HostSpec> hosts,
    SecretsSpec secrets,
    ObservabilitySpec observability,
    @Nullable EventFeedSpec eventFeed,
    Integer matchingShards,
    @Nullable MarketDataSpec marketData
) {
    /// Validates the manifest's required fields and value constraints.
    public DeploymentManifest {
        if (version <= 0) {
            throw new IllegalArgumentException("Manifest version must be positive");
        }
        requirePresent(topology, "Manifest.topology is required");
        if (region == null || region.isBlank()) {
            throw new IllegalArgumentException("Manifest.region is required");
        }
        requirePresent(artifact, "Manifest.artifact is required");
        if (hosts == null || hosts.isEmpty()) {
            throw new IllegalArgumentException("Manifest.hosts is required and non-empty");
        }
        requirePresent(secrets, "Manifest.secrets is required");
        requirePresent(observability, "Manifest.observability is required");
        hosts = List.copyOf(hosts);
        // Absent from a manifest written before ADR 041's shards (JSON null): one shard.
        if (matchingShards == null || matchingShards <= 0) {
            matchingShards = 1;
        }
    }

    /// A manifest without a scaled-out market-data layer (T-0266).
    ///
    /// @param versionArg monotonic version of the manifest schema
    /// @param topologyArg canonical topology kind
    /// @param regionArg region identifier
    /// @param artifactArg deployable artefact + config overlay
    /// @param hostsArg host inventory and per-host role assignments
    /// @param secretsArg where to find runtime secrets
    /// @param observabilityArg observability endpoints
    /// @param eventFeedArg the `event-feed` role's settings, or `null`
    /// @param matchingShardsArg the matching layer's shards
    public DeploymentManifest(final int versionArg, final TopologyKind topologyArg, final String regionArg,
                              final ArtifactSpec artifactArg, final List<HostSpec> hostsArg,
                              final SecretsSpec secretsArg, final ObservabilitySpec observabilityArg,
                              final @Nullable EventFeedSpec eventFeedArg, final Integer matchingShardsArg) {
        this(versionArg, topologyArg, regionArg, artifactArg, hostsArg, secretsArg, observabilityArg, eventFeedArg,
            matchingShardsArg, null);
    }

    /// A manifest with one matching shard.
    ///
    /// @param versionArg monotonic version of the manifest schema
    /// @param topologyArg canonical topology kind
    /// @param regionArg region identifier
    /// @param artifactArg deployable artefact + config overlay
    /// @param hostsArg host inventory and per-host role assignments
    /// @param secretsArg where to find runtime secrets
    /// @param observabilityArg observability endpoints
    /// @param eventFeedArg the `event-feed` role's settings, or `null`
    public DeploymentManifest(final int versionArg, final TopologyKind topologyArg, final String regionArg,
                              final ArtifactSpec artifactArg, final List<HostSpec> hostsArg,
                              final SecretsSpec secretsArg, final ObservabilitySpec observabilityArg,
                              final @Nullable EventFeedSpec eventFeedArg) {
        this(versionArg, topologyArg, regionArg, artifactArg, hostsArg, secretsArg, observabilityArg, eventFeedArg,
            1);
    }

    /// A manifest without an `event-feed` role.
    ///
    /// @param versionArg monotonic version of the manifest schema
    /// @param topologyArg canonical topology kind
    /// @param regionArg region identifier
    /// @param artifactArg deployable artefact + config overlay
    /// @param hostsArg host inventory and per-host role assignments
    /// @param secretsArg where to find runtime secrets
    /// @param observabilityArg observability endpoints
    public DeploymentManifest(final int versionArg, final TopologyKind topologyArg, final String regionArg,
                              final ArtifactSpec artifactArg, final List<HostSpec> hostsArg,
                              final SecretsSpec secretsArg, final ObservabilitySpec observabilityArg) {
        this(versionArg, topologyArg, regionArg, artifactArg, hostsArg, secretsArg, observabilityArg, null, 1);
    }

    /// The same manifest with another market-data layer (T-0266: scaling it).
    ///
    /// @param marketDataArg the layer
    /// @return the manifest
    public DeploymentManifest withMarketData(final @Nullable MarketDataSpec marketDataArg) {
        return new DeploymentManifest(version, topology, region, artifact, hosts, secrets, observability, eventFeed,
            matchingShards, marketDataArg);
    }

    /// T-0522 (ADR 057, section 5): the number of gateways, the highest gateway named on a host with
    /// `session-active` (1 when none is named).
    ///
    /// @return the number of gateways
    public int gateways() {
        int highest = 1;
        for (final HostSpec host : hosts) {
            if (host.hasRole(RoleSpec.SESSION_ACTIVE)) {
                highest = Math.max(highest, host.gatewayOrDefault());
            }
        }
        return highest;
    }

    private static void requirePresent(final Object value, final String message) {
        if (value == null) {
            throw new IllegalArgumentException(message);
        }
    }
}
