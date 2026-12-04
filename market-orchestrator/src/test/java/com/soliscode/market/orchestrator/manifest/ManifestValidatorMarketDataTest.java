/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0266 — a scaled-out market-data layer: at least one slot, on `market-data` hosts, over a
/// matching cluster, in place of the market-data primary and standby.
class ManifestValidatorMarketDataTest {

    private final ManifestValidator validator = new ManifestValidator();

    private static DeploymentManifest topologyC(final MarketDataSpec layer, final List<RoleSpec> extra) {
        List<RoleSpec> host1 = new java.util.ArrayList<>(List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ADMIN_ACTIVE,
            RoleSpec.MATCHING_MEMBER, RoleSpec.MARKET_DATA, RoleSpec.ORCHESTRATOR_AGENT,
            RoleSpec.ORCHESTRATOR_COORDINATOR_ACTIVE, RoleSpec.ETCD));
        host1.addAll(extra);
        return new DeploymentManifest(1, TopologyKind.C, "us-test", new ArtifactSpec("/a.jar", "/o.yml"),
            List.of(
                new HostSpec("host-1", "10.0.0.1", host1),
                // T-0513: the gateway on a cluster reads its state back from an aggregation replica.
                new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.MATCHING_MEMBER, RoleSpec.MARKET_DATA,
                    RoleSpec.AGGREGATION_REPLICA, RoleSpec.ORCHESTRATOR_AGENT, RoleSpec.ETCD)),
                new HostSpec("host-3", "10.0.0.3", List.of(RoleSpec.MATCHING_MEMBER, RoleSpec.MARKET_DATA,
                    RoleSpec.ORCHESTRATOR_AGENT, RoleSpec.ETCD))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null), null, 2,
            layer);
    }

    @Test
    @DisplayName("a layer replaces the market data primary and standby")
    void aLayerReplacesTheMarketDataPrimaryAndStandby() {
        assertThat(validator.validate(topologyC(new MarketDataSpec(3, 1), List.of())).errors()).isEmpty();
    }

    @Test
    @DisplayName("a layer with the primary or standby too is refused")
    void aLayerWithThePrimaryOrStandbyTooIsRefused() {
        assertThat(validator.validate(topologyC(new MarketDataSpec(3, 1), List.of(RoleSpec.MARKET_DATA_PRIMARY)))
            .errors()).anyMatch(e -> e.contains("replaces market-data-primary"));
    }

    @Test
    @DisplayName("a layer needs a slot and at most sixty four processes")
    void aLayerNeedsASlotAndAtMostSixtyFourProcesses() {
        assertThat(validator.validate(topologyC(new MarketDataSpec(0, 1), List.of())).errors())
            .anyMatch(e -> e.contains("marketData.actives must be at least 1"));
        assertThat(validator.validate(topologyC(new MarketDataSpec(60, 5), List.of())).errors())
            .anyMatch(e -> e.contains("at most 64 market-data processes"));
    }

    @Test
    @DisplayName("the market data role without a layer is refused")
    void theMarketDataRoleWithoutALayerIsRefused() {
        DeploymentManifest withoutLayer = topologyC(new MarketDataSpec(3, 1), List.of(RoleSpec.MARKET_DATA_PRIMARY))
            .withMarketData(null);
        assertThat(validator.validate(withoutLayer).errors())
            .anyMatch(e -> e.contains("market-data role declared but the manifest has no marketData section"));
    }
}
