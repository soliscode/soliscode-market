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
/// three ports of its own by its place among the replicas (the third for gateways, T-0543), the other
/// replicas as its peers, and no readiness file, so that a deploy does not wait for a replica that
/// waits for its peers. And T-0513 (ADR 056, section 4): each session process is given every
/// replica's endpoint for gateways, from which it reads its state back.
class ManifestHostResolverAggregationTest {

    private static final String ROOT = "/tmp/test-transport";

    private static ManifestHostResolver resolver(final int replicas) {
        return resolver(replicas, "http://127.0.0.1:2379");
    }

    private static ManifestHostResolver resolver(final int replicas, final String etcd) {
        List<RoleSpec> member = List.of(RoleSpec.MATCHING_MEMBER);
        List<RoleSpec> both = List.of(RoleSpec.SESSION_COLD_SPARE, RoleSpec.MATCHING_MEMBER,
            RoleSpec.AGGREGATION_REPLICA);
        List<RoleSpec> first = new ArrayList<>(List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ADMIN_ACTIVE,
            RoleSpec.MATCHING_MEMBER));
        DeploymentManifest manifest = new DeploymentManifest(1, TopologyKind.C, "us-test",
            new ArtifactSpec("/path/to/market-app-boot.jar", "/path/to/overlay.yml"),
            List.of(new HostSpec("host-1", "10.0.0.1", first),
                new HostSpec("host-2", "10.0.0.2", replicas >= 1 ? both : member),
                new HostSpec("host-3", "10.0.0.3", replicas >= 2 ? both.subList(1, 3) : member)),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null), null, 2, null);
        return new ManifestHostResolver(() -> Optional.of(manifest), ROOT, 41000, etcd,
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
    @DisplayName("T-0588: with etcd every replica campaigns for the deciding lease; without it the first decides")
    void theDecidingReplica() {
        ManifestHostResolver resolver = resolver(2);
        assertThat(args(resolver, "host-2:aggregation-replica"))
            .containsEntry("market.aggregation.decider.mode", "lease")
            .containsEntry("market.aggregation.decider.etcd-endpoints", "http://127.0.0.1:2379")
            .containsEntry("market.aggregation.decider.region", "us-test")
            .containsEntry("market.aggregation.decider.holder-id", "host-2");
        assertThat(args(resolver, "host-3:aggregation-replica"))
            .containsEntry("market.aggregation.decider.mode", "lease")
            .containsEntry("market.aggregation.decider.holder-id", "host-3");

        ManifestHostResolver noEtcd = resolver(2, "");
        assertThat(args(noEtcd, "host-2:aggregation-replica")).as("the first replica, in the manifest's order")
            .containsEntry("market.aggregation.decider.mode", "always")
            .doesNotContainKey("market.aggregation.decider.etcd-endpoints");
        assertThat(args(noEtcd, "host-3:aggregation-replica")).doesNotContainKey("market.aggregation.decider.mode");
    }

    @Test
    @DisplayName("each replica has three ports of its own, and its peers are the other replicas, never itself")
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

    /// T-0513 (ADR 056, section 4): the replica at place `i` answers gateways at
    /// `aeronBasePort + 3500 + 3 i + 2`.
    @Test
    @DisplayName("both session roles are given every replica's gateway endpoint, in the manifest's order")
    void bothSessionRolesAreGivenEveryReplicasGatewayEndpoint() {
        ManifestHostResolver resolver = resolver(2);

        assertThat(args(resolver, "host-1:session-active"))
            .containsEntry("market.session.read-back.replicas", "10.0.0.2:44502,10.0.0.3:44505");
        assertThat(args(resolver, "host-2:session-cold-spare"))
            .containsEntry("market.session.read-back.replicas", "10.0.0.2:44502,10.0.0.3:44505")
            .containsEntry("market.session.mode", "COLD_SPARE");
        // What a session process is given is where each replica listens.
        assertThat(args(resolver, "host-2:aggregation-replica"))
            .containsEntry("market.aggregation.gateway-endpoint", "10.0.0.2:44502");
        assertThat(args(resolver, "host-3:aggregation-replica"))
            .containsEntry("market.aggregation.gateway-endpoint", "10.0.0.3:44505");
    }

    @Test
    @DisplayName("with one replica a session process is given that one's gateway endpoint")
    void withOneReplicaASessionProcessIsGivenThatOne() {
        ManifestHostResolver resolver = resolver(1);

        assertThat(args(resolver, "host-1:session-active"))
            .containsEntry("market.session.read-back.replicas", "10.0.0.2:44502");
        assertThat(args(resolver, "host-2:session-cold-spare"))
            .containsEntry("market.session.read-back.replicas", "10.0.0.2:44502");
    }

    @Test
    @DisplayName("no role but a session role is given the replicas to read back from")
    void noOtherRoleIsGivenTheReplicasToReadBackFrom() {
        ManifestHostResolver resolver = resolver(2);

        for (final String processId : List.of("host-1:admin-active", "host-1:matching-member",
                "host-2:matching-member", "host-2:aggregation-replica", "host-3:aggregation-replica")) {
            assertThat(args(resolver, processId).keySet()).as(processId)
                .noneMatch(key -> key.startsWith("market.session.read-back"));
        }
    }

    /// T-0513: the session journal and its replication to the spare are gone, and their settings with them.
    @Test
    @DisplayName("no command line of a cluster manifest carries a session replication argument")
    void noCommandLineOfAClusterCarriesASessionReplicationArgument() {
        ManifestHostResolver resolver = resolver(2);

        for (final String processId : List.of("host-1:session-active", "host-1:admin-active",
                "host-1:matching-member", "host-2:session-cold-spare", "host-2:matching-member",
                "host-2:aggregation-replica", "host-3:matching-member", "host-3:aggregation-replica")) {
            assertThat(resolver.resolve(processId).command()).as(processId)
                .noneMatch(token -> token.startsWith("--market.session.replication."));
        }
    }
}
