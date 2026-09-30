package com.soliscode.market.orchestrator.manifest;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0197: the manifest round-trips through JSON as `EtcdManifestStore` stores it, with and without
/// the optional `eventFeed` section.
class DeploymentManifestJsonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void aManifestWithAnEventFeed_roundTrips() {
        DeploymentManifest manifest = manifest(
            new EventFeedSpec("/opt/feed.jar", "kafka:9092", "XNAS", 8097, "/var/lib/feed/cp", List.of("-Xmx1g")));

        DeploymentManifest read = mapper.readValue(mapper.writeValueAsBytes(manifest), DeploymentManifest.class);

        assertThat(read).isEqualTo(manifest);
    }

    @Test
    void aManifestWithoutAnEventFeed_readsItAsAbsent() {
        String json = new String(mapper.writeValueAsBytes(manifest(null)), StandardCharsets.UTF_8)
            .replace(",\"eventFeed\":null", "");

        DeploymentManifest read = mapper.readValue(json, DeploymentManifest.class);

        assertThat(json).doesNotContain("eventFeed");
        assertThat(read.eventFeed()).isNull();
        assertThat(read).isEqualTo(manifest(null));
    }

    private static DeploymentManifest manifest(final @Nullable EventFeedSpec eventFeed) {
        return new DeploymentManifest(1, TopologyKind.B, "us-test", new ArtifactSpec("/opt/app.jar", "/etc/o.yml"),
            List.of(new HostSpec("host-1", "127.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.EVENT_FEED))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/s"), new ObservabilitySpec(15, null), eventFeed);
    }
}
