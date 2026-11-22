/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.util.ArrayList;
import java.util.List;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for the validation and defaults of the manifest's records: [ArtifactSpec],
/// [EventFeedSpec], [HostSpec] and [DeploymentManifest].
@Tag("unit")
class ManifestRecordValidationTest {

    private static final ArtifactSpec ARTIFACT = new ArtifactSpec("/opt/market.jar", "/etc/overlay.yml");
    private static final List<HostSpec> HOSTS = List.of(new HostSpec("h1", "10.0.0.1", List.of()));
    private static final SecretsSpec SECRETS = new SecretsSpec(SecretsSpec.Source.FILE, "/etc/secrets/");
    private static final ObservabilitySpec OBSERVABILITY = new ObservabilitySpec(15, "http://loki:3100");

    @Test
    @DisplayName("ArtifactSpec requires a jar and a config overlay")
    void artifactSpecRequiresJarAndOverlay() {
        rejects(() -> new ArtifactSpec(null, "o"), "ArtifactSpec.jar is required");
        rejects(() -> new ArtifactSpec(" ", "o"), "ArtifactSpec.jar is required");
        rejects(() -> new ArtifactSpec("j", null), "ArtifactSpec.configOverlay is required");
        rejects(() -> new ArtifactSpec("j", ""), "ArtifactSpec.configOverlay is required");
        assertThat(new ArtifactSpec("j", "o").jar()).isEqualTo("j");
    }

    @Test
    @DisplayName("EventFeedSpec requires its jar, brokers, venue and a positive port, and copies its JVM options")
    void eventFeedSpecValidation() {
        rejects(() -> new EventFeedSpec(null, "b", "v", 1, null, null), "EventFeedSpec.jar is required");
        rejects(() -> new EventFeedSpec(" ", "b", "v", 1, null, null), "EventFeedSpec.jar is required");
        rejects(() -> new EventFeedSpec("j", null, "v", 1, null, null),
            "EventFeedSpec.bootstrapServers is required");
        rejects(() -> new EventFeedSpec("j", "", "v", 1, null, null), "EventFeedSpec.bootstrapServers is required");
        rejects(() -> new EventFeedSpec("j", "b", null, 1, null, null), "EventFeedSpec.venueId is required");
        rejects(() -> new EventFeedSpec("j", "b", " ", 1, null, null), "EventFeedSpec.venueId is required");
        rejects(() -> new EventFeedSpec("j", "b", "v", 0, null, null), "EventFeedSpec.httpPort must be positive");

        assertThat(new EventFeedSpec("j", "b", "v", 1, null, null).jvmOptions()).isEmpty();
        List<String> options = new ArrayList<>(List.of("-Xmx1g"));
        EventFeedSpec spec = new EventFeedSpec("j", "b", "v", 1, null, options);
        options.add("-Xms1g");
        assertThat(spec.jvmOptions()).containsExactly("-Xmx1g");
    }

    @Test
    @DisplayName("HostSpec requires an id, an address and a role list, which it copies")
    void hostSpecValidation() {
        rejects(() -> new HostSpec(null, "a", List.of()), "Host id is required");
        rejects(() -> new HostSpec(" ", "a", List.of()), "Host id is required");
        rejects(() -> new HostSpec("h", null, List.of()), "Host address is required");
        rejects(() -> new HostSpec("h", "", List.of()), "Host address is required");
        rejects(() -> new HostSpec("h", "a", null), "Host roles is required (may be empty)");
        List<RoleSpec> roles = new ArrayList<>(List.of(RoleSpec.AUDIT));
        HostSpec host = new HostSpec("h", "a", roles);
        roles.add(RoleSpec.ETCD);
        assertThat(host.roles()).containsExactly(RoleSpec.AUDIT);
    }

    @Test
    @DisplayName("DeploymentManifest requires each of its sections and defaults the shard count to one")
    void deploymentManifestValidation() {
        rejects(() -> manifest(0, TopologyKind.B, "r", ARTIFACT, HOSTS, SECRETS, OBSERVABILITY, 1),
            "Manifest version must be positive");
        rejects(() -> manifest(1, null, "r", ARTIFACT, HOSTS, SECRETS, OBSERVABILITY, 1),
            "Manifest.topology is required");
        rejects(() -> manifest(1, TopologyKind.B, null, ARTIFACT, HOSTS, SECRETS, OBSERVABILITY, 1),
            "Manifest.region is required");
        rejects(() -> manifest(1, TopologyKind.B, " ", ARTIFACT, HOSTS, SECRETS, OBSERVABILITY, 1),
            "Manifest.region is required");
        rejects(() -> manifest(1, TopologyKind.B, "r", null, HOSTS, SECRETS, OBSERVABILITY, 1),
            "Manifest.artifact is required");
        rejects(() -> manifest(1, TopologyKind.B, "r", ARTIFACT, null, SECRETS, OBSERVABILITY, 1),
            "Manifest.hosts is required and non-empty");
        rejects(() -> manifest(1, TopologyKind.B, "r", ARTIFACT, List.of(), SECRETS, OBSERVABILITY, 1),
            "Manifest.hosts is required and non-empty");
        rejects(() -> manifest(1, TopologyKind.B, "r", ARTIFACT, HOSTS, null, OBSERVABILITY, 1),
            "Manifest.secrets is required");
        rejects(() -> manifest(1, TopologyKind.B, "r", ARTIFACT, HOSTS, SECRETS, null, 1),
            "Manifest.observability is required");

        assertThat(manifest(1, TopologyKind.B, "r", ARTIFACT, HOSTS, SECRETS, OBSERVABILITY, null).matchingShards())
            .as("absent from a manifest written before ADR 041").isEqualTo(1);
        assertThat(manifest(1, TopologyKind.B, "r", ARTIFACT, HOSTS, SECRETS, OBSERVABILITY, 0).matchingShards())
            .isEqualTo(1);
        assertThat(manifest(1, TopologyKind.B, "r", ARTIFACT, HOSTS, SECRETS, OBSERVABILITY, 4).matchingShards())
            .isEqualTo(4);
    }

    private static DeploymentManifest manifest(final int version, final TopologyKind topology, final String region,
            final ArtifactSpec artifact, final List<HostSpec> hosts, final SecretsSpec secrets,
            final ObservabilitySpec observability, final Integer shards) {
        return new DeploymentManifest(version, topology, region, artifact, hosts, secrets, observability, null,
            shards, null);
    }

    private static void rejects(final ThrowingCallable construct, final String message) {
        assertThatThrownBy(construct).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
