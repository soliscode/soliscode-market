/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0513 — the deployment manifests the system tests deploy
/// (`market-system-tests/src/test/resources/orchestrator/`) pass [ManifestValidator], read as the
/// tests read them: the template's tokens filled in, the YAML tree converted to a
/// [DeploymentManifest]. A rule added to the validator (ADR 056: a cluster with a session process
/// has an aggregation replica) is so met by every one of them before a system test deploys it.
@Tag("unit")
class DeploymentManifestFilesTest {

    /// The manifests' directory, from this module's directory (where Surefire runs the tests).
    private static final Path MANIFESTS = Path.of("..", "market-system-tests", "src", "test", "resources",
        "orchestrator");

    /// Every token a manifest template has, with a value of the type its field takes.
    private static final Map<String, String> TOKENS = Map.ofEntries(
        Map.entry("marketAppJar", "/opt/market-app-boot.jar"),
        Map.entry("configOverlay", "/etc/market/overlay.yml"),
        Map.entry("eventFeedJar", "/opt/market-event-feed-boot.jar"),
        Map.entry("kafkaBootstrapServers", "kafka:9092"),
        Map.entry("eventFeedPort", "8097"),
        Map.entry("processBasePort", "42000"),
        Map.entry("slotBasePort", "42100"),
        Map.entry("actives", "3"),
        Map.entry("gatewayTwoPort", "9881"),
        Map.entry("spareOrderEntryPort", "9882"),
        Map.entry("dropCopyPortA", "9883"),
        Map.entry("dropCopyPortB", "9884"));

    private final ManifestValidator validator = new ManifestValidator();

    private static DeploymentManifest load(final String file) throws IOException {
        String template = Files.readString(MANIFESTS.resolve(file));
        for (final Map.Entry<String, String> token : TOKENS.entrySet()) {
            template = template.replace("${" + token.getKey() + "}", token.getValue());
        }
        assertThat(template).as("every token of %s has a value", file).doesNotContain("${");
        Object tree = new Yaml(new SafeConstructor(new LoaderOptions())).load(template);
        return JsonMapper.builder().build().convertValue(tree, DeploymentManifest.class);
    }

    private static int count(final DeploymentManifest manifest, final RoleSpec role) {
        return (int) manifest.hosts().stream().flatMap(host -> host.roles().stream()).filter(role::equals).count();
    }

    @ParameterizedTest(name = "{0} validates")
    @ValueSource(strings = {"topology-b.yaml", "topology-c.yaml", "topology-c-aggregation.yaml",
        "topology-c-market-data-layer.yaml", "topology-c-two-shards.yaml", "topology-d.yaml",
        "topology-c-two-gateways.yaml", "topology-d-spare-port.yaml", "topology-c-drop-copy.yaml",
        "topology-c-rfq.yaml", "topology-c-rfq-consumers.yaml"})
    void eachSystemTestManifestValidates(final String file) throws IOException {
        ManifestValidator.ValidationResult result = validator.validate(load(file));

        assertThat(result.valid()).as("%s: %s", file, result.errors()).isTrue();
    }

    @Test
    @DisplayName("no manifest in the directory is left unchecked")
    void noManifestInTheDirectoryIsLeftUnchecked() throws IOException {
        try (Stream<Path> files = Files.list(MANIFESTS)) {
            assertThat(files.map(path -> path.getFileName().toString()).toList()).containsExactlyInAnyOrder(
                "topology-b.yaml", "topology-c.yaml", "topology-c-aggregation.yaml",
                "topology-c-market-data-layer.yaml", "topology-c-two-shards.yaml", "topology-d.yaml",
                "topology-c-two-gateways.yaml", "topology-d-spare-port.yaml", "topology-c-drop-copy.yaml",
                "topology-c-rfq.yaml", "topology-c-rfq-consumers.yaml");
        }
    }

    /// ADR 056, section 4: the takeover deployment's two replicas are on the hosts that outlive the
    /// active session's, so the spare reads its state back whichever one of them is also lost.
    @Test
    @DisplayName("topology d's two replicas are away from the active session's host")
    void topologyDsReplicasAreAwayFromTheActiveSessionsHost() throws IOException {
        DeploymentManifest d = load("topology-d.yaml");

        assertThat(count(d, RoleSpec.AGGREGATION_REPLICA)).isEqualTo(2);
        List<HostSpec> withReplica = d.hosts().stream()
            .filter(host -> host.roles().contains(RoleSpec.AGGREGATION_REPLICA)).toList();
        assertThat(withReplica).extracting(HostSpec::id).containsExactly("host-2", "host-3");
        assertThat(withReplica).noneMatch(host -> host.roles().contains(RoleSpec.SESSION_ACTIVE));
    }

    @Test
    @DisplayName("the single-host manifest has no cluster and no replica")
    void theSingleHostManifestHasNoClusterAndNoReplica() throws IOException {
        DeploymentManifest b = load("topology-b.yaml");

        assertThat(count(b, RoleSpec.MATCHING_MEMBER)).isZero();
        assertThat(count(b, RoleSpec.AGGREGATION_REPLICA)).isZero();
    }
}
