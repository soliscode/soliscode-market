/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.agent.SupervisedProcess;
import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.ObservabilitySpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.manifest.SecretsSpec;
import com.soliscode.market.orchestrator.manifest.TopologyKind;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0539 (ADR 055) — the command line of an aggregation replica: where the shards' members are,
/// two ports of its own by its place among the replicas, the other replicas as its peers, and no
/// readiness file, so that a deploy does not wait for a replica that waits for its peers.
class ManifestHostResolverAggregationTest {

    private static final String ROOT = "/tmp/test-transport";

    private static ManifestHostResolver resolver(final int replicas) {
        List<RoleSpec> member = List.of(RoleSpec.MATCHING_MEMBER);
        List<RoleSpec> both = List.of(RoleSpec.MATCHING_MEMBER, RoleSpec.AGGREGATION_REPLICA);
        List<RoleSpec> first = new ArrayList<>(List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ADMIN_ACTIVE,
            RoleSpec.MATCHING_MEMBER));
        DeploymentManifest manifest = new DeploymentManifest(1, TopologyKind.C, "us-test",
            new ArtifactSpec("/path/to/market-app-boot.jar", "/path/to/overlay.yml"),
            List.of(new HostSpec("host-1", "10.0.0.1", first),
                new HostSpec("host-2", "10.0.0.2", replicas >= 1 ? both : member),
                new HostSpec("host-3", "10.0.0.3", replicas >= 2 ? both : member)),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null), null, 2, null);
        return new ManifestHostResolver(() -> Optional.of(manifest), ROOT, 41000, "http://127.0.0.1:2379",
            "/market/orchestrator/session/", "/market/orchestrator/migrations/");
    }

    private static Map<String, String> args(final ManifestHostResolver resolver, final String processId) {
        Map<String, String> args = new LinkedHashMap<>();
        for (final String arg : resolver.resolve(processId).command()) {
            int eq = arg.indexOf('=');
            if (arg.startsWith("--") && eq > 0) {
                args.put(arg.substring(2, eq), arg.substring(eq + 1));
            }
        }
        return args;
    }

    @Test
    @DisplayName("a replica is given the members' hosts, each shard's base port, its directory and its role")
    void aReplicaFindsTheShards() {
        Map<String, String> replica = args(resolver(2), "host-2:aggregation-replica");

        assertThat(replica).containsEntry("spring.profiles.active", "aggregation-replica")
            .containsEntry("market.aggregation.dir", ROOT + "/aggregation/host-2")
            .containsEntry("market.aggregation.hosts", "10.0.0.1,10.0.0.2,10.0.0.3")
            .containsEntry("market.aggregation.shards", "2")
            .containsEntry("market.aggregation.base-port", "41500")
            .containsEntry("market.aggregation.shard-1.base-port", "41600");
    }

    @Test
    @DisplayName("each replica has two ports of its own, and its peers are the other replicas, never itself")
    void eachReplicaHasItsOwnPortsAndTheOthersAsPeers() {
        ManifestHostResolver resolver = resolver(2);
        Map<String, String> first = args(resolver, "host-2:aggregation-replica");
        Map<String, String> second = args(resolver, "host-3:aggregation-replica");

        // T-0543: three ports for each replica; the third is where it answers gateways.
        assertThat(first).containsEntry("market.aggregation.replay-endpoint", "10.0.0.2:44500")
            .containsEntry("market.aggregation.checkpoint-endpoint", "10.0.0.2:44501")
            .containsEntry("market.aggregation.gateway-endpoint", "10.0.0.2:44502")
            .containsEntry("market.aggregation.peers", "10.0.0.3:44504");
        assertThat(second).containsEntry("market.aggregation.replay-endpoint", "10.0.0.3:44503")
            .containsEntry("market.aggregation.checkpoint-endpoint", "10.0.0.3:44504")
            .containsEntry("market.aggregation.gateway-endpoint", "10.0.0.3:44505")
            .containsEntry("market.aggregation.peers", "10.0.0.2:44501");
    }

    @Test
    @DisplayName("a replica declares no readiness file: a deploy waits only until it runs")
    void aReplicaDeclaresNoReadinessFile() {
        ManifestHostResolver resolver = resolver(2);

        assertThat(resolver.resolve("host-2:aggregation-replica").command())
            .noneMatch(token -> token.startsWith(SupervisedProcess.READINESS_FILE_OPTION));
        assertThat(resolver.resolve("host-2:matching-member").command())
            .as("a member does").anyMatch(token -> token.startsWith(SupervisedProcess.READINESS_FILE_OPTION));
    }

    @Test
    @DisplayName("a lone replica has no peers, and other roles get none of a replica's settings")
    void aLoneReplicaHasNoPeers() {
        ManifestHostResolver resolver = resolver(1);

        assertThat(args(resolver, "host-2:aggregation-replica")).doesNotContainKey("market.aggregation.peers")
            .containsEntry("market.aggregation.replay-endpoint", "10.0.0.2:44500");
        assertThat(args(resolver, "host-1:session-active").keySet())
            .noneMatch(key -> key.startsWith("market.aggregation"));
    }
}
