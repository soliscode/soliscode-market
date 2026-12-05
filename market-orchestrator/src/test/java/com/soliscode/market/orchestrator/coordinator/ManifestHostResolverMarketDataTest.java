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
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.MarketDataSpec;
import com.soliscode.market.orchestrator.manifest.ObservabilitySpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.manifest.SecretsSpec;
import com.soliscode.market.orchestrator.manifest.TopologyKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0266 — the market-data layer's processes: each a market-data venue process on the cluster's
/// output streams, numbered across the hosts, with its own FIX port, slot settings and Aeron block,
/// and every shard's members publish their output to each.
class ManifestHostResolverMarketDataTest {

    private static final String JAR = "/path/to/market-app-boot.jar";
    private static final String OVERLAY = "/path/to/overlay.yml";
    private static final String ROOT = "/tmp/test-transport";
    private static final String ETCD = "http://127.0.0.1:2379";

    private static DeploymentManifest layer(final int actives, final int spares) {
        return new DeploymentManifest(1, TopologyKind.C, "us-test", new ArtifactSpec(JAR, OVERLAY),
            List.of(
                new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.SESSION_ACTIVE, RoleSpec.ADMIN_ACTIVE,
                    RoleSpec.MATCHING_MEMBER, RoleSpec.MARKET_DATA)),
                new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.MATCHING_MEMBER, RoleSpec.MARKET_DATA)),
                new HostSpec("host-3", "10.0.0.3", List.of(RoleSpec.MATCHING_MEMBER, RoleSpec.MARKET_DATA))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null), null, 2,
            new MarketDataSpec(actives, spares));
    }

    private static ManifestHostResolver resolver(final DeploymentManifest manifest) {
        return new ManifestHostResolver(() -> Optional.of(manifest), ROOT, 41000, ETCD,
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
    @DisplayName("the processes are numbered across the market data hosts in turn")
    void theProcessesAreNumberedAcrossTheMarketDataHostsInTurn() {
        List<MarketDataSpec.LayerProcess> processes = MarketDataSpec.processes(layer(3, 1));
        assertThat(processes).extracting(MarketDataSpec.LayerProcess::processId)
            .containsExactly("host-1:market-data-0", "host-2:market-data-1", "host-3:market-data-2",
                "host-1:market-data-3");
    }

    @Test
    @DisplayName("a process is a market data process on the clusters output with its slot settings and port")
    void aProcessIsAMarketDataProcessOnTheClustersOutputWithItsSlotSettingsAndPort() {
        ManifestHostResolver resolver = resolver(layer(3, 1));
        String cluster = "market.transport.matching-channel.cluster.";
        Map<String, String> p3 = args(resolver, "host-1:market-data-3");
        assertThat(p3)
            .containsEntry("spring.profiles.active", "market-data-primary")
            .containsEntry("market.market-data.port", "9903")
            .containsEntry("market.market-data.slots.process", "3")
            .containsEntry("market.market-data.slots.etcd-endpoints", ETCD)
            .containsEntry("market.market-data.slots.key-prefix", "/market/orchestrator/market-data/us-test/")
            .containsEntry("market.transport.matching-channel.type", "CLUSTER")
            .containsEntry(cluster + "shards", "2")
            .containsEntry(cluster + "producer-id", "0")
            .containsEntry(cluster + "output-channel", "aeron:udp?endpoint=10.0.0.1:43060")
            .containsEntry(cluster + "shard-1.output-channel", "aeron:udp?endpoint=10.0.0.1:43061")
            .containsEntry(cluster + "ingress-endpoints", "0=10.0.0.1:41501,1=10.0.0.2:41511,2=10.0.0.3:41521")
            .containsEntry("market.admin.broadcast-channel.aeron.broadcast-channel",
                "aeron:udp?endpoint=10.0.0.1:43076")
            .containsEntry("market.readiness-file", ROOT + "/ready/host-1-market-data-3")
            .containsEntry("market.artio.market-data.enabled", "true")
            .containsEntry("market.md-fix.enabled", "true")
            .containsEntry("market.artio.market-data.inbound-library-stream", "6012")
            .containsEntry("market.artio.market-data.outbound-library-stream", "6013")
            .doesNotContainKey("market.md-sbe.enabled");
        assertThat(args(resolver, "host-1:market-data-0")).containsEntry("market.market-data.port", "9900")
            .containsEntry(cluster + "output-channel", "aeron:udp?endpoint=10.0.0.1:43000")
            .as("T-0522: every venue process checks the sessions' gateways")
            .containsEntry("market.session.gateways", "1");
        for (final String process : List.of("host-1:market-data-0", "host-1:session-active")) {
            List<String> command = resolver.resolve(process).command();
            int jar = command.indexOf("-jar");
            assertThat(command.subList(0, jar)).as("%s: no Spring argument before -jar, where java would refuse it",
                process).noneMatch(arg -> arg.startsWith("--market.") || arg.startsWith("--spring."));
        }
    }

    @Test
    @DisplayName("every shards members publish their output to every market data process and the admin broadcast "
            + "reaches them")
    void everyShardsMembersPublishTheirOutputToEveryMarketDataProcessAndTheAdminBroadcastReachesThem() {
        ManifestHostResolver resolver = resolver(layer(3, 1));
        Map<String, String> member = args(resolver, "host-2:matching-member");
        assertThat(member.get("market.cluster.output-destinations"))
            .contains("aeron:udp?endpoint=10.0.0.1:43000", "aeron:udp?endpoint=10.0.0.2:43020",
                "aeron:udp?endpoint=10.0.0.3:43040", "aeron:udp?endpoint=10.0.0.1:43060");
        assertThat(member.get("market.cluster.shard-1.output-destinations"))
            .contains("aeron:udp?endpoint=10.0.0.1:43001", "aeron:udp?endpoint=10.0.0.1:43061");
        String destinations = "market.admin.broadcast-channel.aeron.broadcast-destinations";
        assertThat(args(resolver, "host-1:admin-active").get(destinations))
            .contains("aeron:udp?endpoint=10.0.0.1:43016", "aeron:udp?endpoint=10.0.0.1:43076");
    }

    @Test
    @DisplayName("a process the manifest does not place on the host is rejected")
    void aProcessTheManifestDoesNotPlaceOnTheHostIsRejected() {
        ManifestHostResolver resolver = resolver(layer(3, 1));
        assertThatThrownBy(() -> resolver.resolve("host-2:market-data-3"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("market-data-3");
        assertThatThrownBy(() -> resolver.resolve("host-1:market-data-9"))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
