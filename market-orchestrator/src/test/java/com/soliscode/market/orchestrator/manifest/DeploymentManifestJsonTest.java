/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0197: the manifest round-trips through JSON as `EtcdManifestStore` stores it, with and without
/// the optional `eventFeed` section.
class DeploymentManifestJsonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("a manifest with an event feed round trips")
    void aManifestWithAnEventFeedRoundTrips() {
        DeploymentManifest manifest = manifest(
            new EventFeedSpec("/opt/feed.jar", "kafka:9092", "XNAS", 8097, "/var/lib/feed/cp", List.of("-Xmx1g")));

        DeploymentManifest read = mapper.readValue(mapper.writeValueAsBytes(manifest), DeploymentManifest.class);

        assertThat(read).isEqualTo(manifest);
    }

    @Test
    @DisplayName("a manifest without an event feed reads it as absent")
    void aManifestWithoutAnEventFeedReadsItAsAbsent() {
        String json = new String(mapper.writeValueAsBytes(manifest(null)), StandardCharsets.UTF_8)
            .replace(",\"eventFeed\":null", "");

        DeploymentManifest read = mapper.readValue(json, DeploymentManifest.class);

        assertThat(json).doesNotContain("eventFeed");
        assertThat(read.eventFeed()).isNull();
        assertThat(read).isEqualTo(manifest(null));
    }

    /// T-0092: a manifest written before ADR 041's shards (no `matchingShards`) reads as one shard;
    /// one that names them keeps them.
    @Test
    @DisplayName("a manifest without matching shards has one and one with them keeps them")
    void aManifestWithoutMatchingShardsHasOneAndOneWithThemKeepsThem() {
        String json = new String(mapper.writeValueAsBytes(manifest(null)), StandardCharsets.UTF_8)
            .replace(",\"matchingShards\":1", "");
        assertThat(json).doesNotContain("matchingShards");
        assertThat(mapper.readValue(json, DeploymentManifest.class).matchingShards()).isEqualTo(1);

        DeploymentManifest one = manifest(null);
        DeploymentManifest two = new DeploymentManifest(one.version(), one.topology(), one.region(), one.artifact(),
            one.hosts(), one.secrets(), one.observability(), null, 2);
        assertThat(mapper.readValue(mapper.writeValueAsBytes(two), DeploymentManifest.class).matchingShards())
            .isEqualTo(2);
    }

    /// T-0266: a manifest's market-data layer round-trips, with its ports' defaults; one written
    /// before it (no `marketData`) has none.
    @Test
    @DisplayName("a manifests market data layer round trips and one without it has none")
    void aManifestsMarketDataLayerRoundTripsAndOneWithoutItHasNone() {
        DeploymentManifest layered = manifest(null).withMarketData(new MarketDataSpec(3, 1));
        DeploymentManifest read = mapper.readValue(mapper.writeValueAsBytes(layered), DeploymentManifest.class);
        assertThat(read.marketData()).isEqualTo(new MarketDataSpec(3, 1, 9900, 9800, false));
        String json = new String(mapper.writeValueAsBytes(manifest(null)), StandardCharsets.UTF_8)
            .replace(",\"marketData\":null", "");
        assertThat(json).doesNotContain("marketData");
        assertThat(mapper.readValue(json, DeploymentManifest.class).marketData()).isNull();
    }

    private static DeploymentManifest manifest(final @Nullable EventFeedSpec eventFeed) {
        return new DeploymentManifest(1, TopologyKind.B, "us-test", new ArtifactSpec("/opt/app.jar", "/etc/o.yml"),
            List.of(new HostSpec("host-1", "127.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.EVENT_FEED))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/s"), new ObservabilitySpec(15, null), eventFeed);
    }
}
