/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.ObservabilitySpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.manifest.SecretsSpec;
import com.soliscode.market.orchestrator.manifest.TopologyKind;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0606 (ADR 064, section 2): a drop-copy instance's command line: the drop-copy profile, each shard's members
/// as a gateway has them, a replay port of its own by its place among the instances, its partition, firms and
/// port, and an admin broadcast endpoint of its own, so that two instances may share an address.
@Tag("unit")
class ManifestHostResolverDropCopyTest {

    private static ManifestHostResolver resolver() {
        DeploymentManifest manifest = new DeploymentManifest(1, TopologyKind.C, "us-test",
            new ArtifactSpec("/path/to/market-app-boot.jar", "/path/to/overlay.yml"),
            List.of(new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ADMIN_ACTIVE,
                    RoleSpec.MATCHING_MEMBER)),
                new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.MATCHING_MEMBER, RoleSpec.AGGREGATION_REPLICA,
                    RoleSpec.DROP_COPY), null, null, new HostSpec.DropCopy(0, List.of(5, 6), 9901)),
                new HostSpec("host-3", "10.0.0.2", List.of(RoleSpec.MATCHING_MEMBER, RoleSpec.DROP_COPY), null, null,
                    new HostSpec.DropCopy(0, List.of(5, 6), null))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null), null, 2, null);
        return new ManifestHostResolver(() -> Optional.of(manifest), "/tmp/test-transport", 41000,
            "http://127.0.0.1:2379", "/market/orchestrator/session/", "/market/orchestrator/migrations/");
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
    @DisplayName("each instance has its partition, firms, port and a replay and broadcast port of its own")
    void eachInstanceHasItsOwnPorts() {
        ManifestHostResolver resolver = resolver();
        Map<String, String> first = args(resolver, "host-2:drop-copy");
        Map<String, String> second = args(resolver, "host-3:drop-copy");

        assertThat(first).containsEntry("spring.profiles.active", "drop-copy")
            .containsEntry("market.transport.matching-channel.cluster.shards", "2")
            .containsKey("market.transport.matching-channel.cluster.ingress-endpoints")
            .containsKey("market.transport.matching-channel.cluster.shard-1.ingress-endpoints")
            .containsEntry("market.drop-copy.replay-endpoint", "10.0.0.2:44800")
            .containsEntry("market.drop-copy.partition", "0")
            .containsEntry("market.drop-copy.firms", "5,6")
            .containsEntry("market.drop-copy.port", "9901");
        assertThat(second).containsEntry("market.drop-copy.replay-endpoint", "10.0.0.2:44801")
            .doesNotContainKey("market.drop-copy.port");
        assertThat(first.get("market.admin.broadcast-channel.aeron.broadcast-channel"))
            .as("two instances on one address have two broadcast endpoints")
            .isNotEqualTo(second.get("market.admin.broadcast-channel.aeron.broadcast-channel"));
        assertThat(args(resolver, "host-1:admin-active").get("market.admin.broadcast-channel.aeron."
            + "broadcast-destinations")).contains("10.0.0.2:44852", "10.0.0.2:44856");
    }
}
