/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [ManifestValidator]'s host-count, core-role, Topology B standby and etcd rules,
/// each error checked by its exact text.
@Tag("unit")
class ManifestValidatorRolesTest {

    private static final List<RoleSpec> TOPOLOGY_B_ROLES = List.of(
        RoleSpec.SESSION_ACTIVE,
        RoleSpec.SEQUENCER_ACTIVE,
        RoleSpec.SEQUENCER_STANDBY,
        RoleSpec.MATCHING_PRIMARY,
        RoleSpec.MATCHING_STANDBY,
        RoleSpec.MARKET_DATA_PRIMARY,
        RoleSpec.MARKET_DATA_STANDBY,
        RoleSpec.ORCHESTRATOR_COORDINATOR_ACTIVE,
        RoleSpec.ORCHESTRATOR_AGENT,
        RoleSpec.ETCD);

    private final ManifestValidator validator = new ManifestValidator();

    @Test
    @DisplayName("the canonical Topology B host validates")
    void canonicalTopologyBValidates() {
        ManifestValidator.ValidationResult result = validator.validate(topologyB(TOPOLOGY_B_ROLES));
        assertThat(result.valid()).as("errors: %s", result.errors()).isTrue();
    }

    @Test
    @DisplayName("Topology B with no roles reports every missing core role, standby and etcd node, in order")
    void topologyBWithNoRolesReportsEveryRule() {
        assertThat(validator.validate(topologyB(List.of())).errors()).containsExactly(
            "B requires exactly 1 session-active (got 0)",
            "B requires exactly 1 sequencer-active (got 0)",
            "B requires at least 1 matching-primary (got 0)",
            "B requires at least 1 market-data-primary (got 0)",
            "B requires exactly 1 orchestrator-coordinator-active (got 0)",
            "Topology B requires 1 sequencer-standby",
            "Topology B requires 1 matching-standby",
            "Topology B requires 1 market-data-standby",
            "Topology B requires exactly 1 etcd node (got 0)");
    }

    @Test
    @DisplayName("Topology B has no coordinator standby or session cold spare")
    void topologyBRefusesTheTopologyDSpares() {
        List<RoleSpec> roles = new ArrayList<>(TOPOLOGY_B_ROLES);
        roles.add(RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY);
        roles.add(RoleSpec.SESSION_COLD_SPARE);
        assertThat(validator.validate(topologyB(roles)).errors()).containsExactly(
            "Topology B has no orchestrator-coordinator-standby (use Topology D for hot-standby coordinator)",
            "Topology B has no session-cold-spare (use Topology D for cold-spare session)");
    }

    @Test
    @DisplayName("Topology B with two shards needs a matching cluster")
    void topologyBWithTwoShardsNeedsMatchingMembers() {
        DeploymentManifest m = topologyB(TOPOLOGY_B_ROLES);
        DeploymentManifest twoShards = new DeploymentManifest(m.version(), m.topology(), m.region(), m.artifact(),
            m.hosts(), m.secrets(), m.observability(), null, 2);
        assertThat(validator.validate(twoShards).errors()).containsExactly(
            "2 matching shards need a matching cluster (ADR 041): matching-member roles");
    }

    @Test
    @DisplayName("Topology B with a market-data layer needs no market-data primary or standby")
    void topologyBWithAMarketDataLayerNeedsNoPrimaryOrStandby() {
        List<RoleSpec> roles = new ArrayList<>(TOPOLOGY_B_ROLES);
        roles.remove(RoleSpec.MARKET_DATA_PRIMARY);
        roles.remove(RoleSpec.MARKET_DATA_STANDBY);
        DeploymentManifest withoutLayer = topologyB(roles);
        assertThat(validator.validate(withoutLayer).errors()).containsExactly(
            "B requires at least 1 market-data-primary (got 0)",
            "Topology B requires 1 market-data-standby");
        assertThat(validator.validate(withoutLayer.withMarketData(new MarketDataSpec(1, 0))).errors())
            .noneMatch(e -> e.contains("market-data-primary") || e.contains("market-data-standby"));
    }

    @Test
    @DisplayName("each topology's host count is enforced")
    void eachTopologysHostCountIsEnforced() {
        assertThat(validator.validate(withHosts(TopologyKind.A, 2)).errors())
            .contains("Topology A requires exactly 1 host (got 2)");
        assertThat(validator.validate(withHosts(TopologyKind.A, 1)).errors())
            .noneMatch(e -> e.contains("host"));
        assertThat(validator.validate(withHosts(TopologyKind.B, 2)).errors())
            .contains("Topology B requires exactly 1 host (got 2)");
        assertThat(validator.validate(withHosts(TopologyKind.C, 2)).errors())
            .contains("Topology C requires exactly 3 hosts (got 2)");
        assertThat(validator.validate(withHosts(TopologyKind.C, 3)).errors())
            .noneMatch(e -> e.startsWith("Topology C requires exactly 3 hosts"));
        assertThat(validator.validate(withHosts(TopologyKind.D, 4)).errors())
            .contains("Topology D requires exactly 3 hosts (got 4)");
        assertThat(validator.validate(withHosts(TopologyKind.E, 5)).errors())
            .contains("Topology E requires at least 6 hosts (got 5)");
        assertThat(validator.validate(withHosts(TopologyKind.E, 6)).errors())
            .noneMatch(e -> e.startsWith("Topology E requires at least 6 hosts"));
    }

    @Test
    @DisplayName("Topology A runs no orchestrator, so no role is required")
    void topologyARequiresNoRoles() {
        assertThat(validator.validate(withHosts(TopologyKind.A, 1)).valid()).isTrue();
    }

    @Test
    @DisplayName("Topology E needs the core roles and a three-node etcd quorum but no standbys")
    void topologyERequiresCoreRolesAndQuorumOnly() {
        assertThat(validator.validate(withHosts(TopologyKind.E, 6)).errors())
            .contains("E requires exactly 1 session-active (got 0)", "E requires 3-node etcd quorum (got 0)")
            .noneMatch(e -> e.contains("standby") || e.contains("cold-spare"));
    }

    @Test
    @DisplayName("Topology C has no coordinator standby or session cold spare and needs a market-data standby")
    void topologyCStandbyRules() {
        List<HostSpec> hosts = new ArrayList<>();
        hosts.add(new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.ORCHESTRATOR_COORDINATOR_STANDBY)));
        hosts.add(new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.SESSION_COLD_SPARE)));
        hosts.add(new HostSpec("host-3", "10.0.0.3", List.of()));
        assertThat(validator.validate(manifest(TopologyKind.C, hosts)).errors()).contains(
            "Topology C requires 1 market-data-standby",
            "Topology C has no orchestrator-coordinator-standby",
            "Topology C has no session-cold-spare");
    }

    private static DeploymentManifest topologyB(final List<RoleSpec> roles) {
        return manifest(TopologyKind.B, List.of(new HostSpec("host-1", "10.0.0.1", roles)));
    }

    private static DeploymentManifest withHosts(final TopologyKind topology, final int count) {
        List<HostSpec> hosts = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            hosts.add(new HostSpec("host-" + i, "10.0.0." + i, List.of()));
        }
        return manifest(topology, hosts);
    }

    private static DeploymentManifest manifest(final TopologyKind topology, final List<HostSpec> hosts) {
        return new DeploymentManifest(1, topology, "test-region",
            new ArtifactSpec("/opt/market.jar", "/etc/market/overlay.yml"), hosts,
            new SecretsSpec(SecretsSpec.Source.FILE, "/etc/market/secrets/"),
            new ObservabilitySpec(15, "http://loki:3100"));
    }
}
