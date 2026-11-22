/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.marketdata;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.orchestrator.agentclient.AgentClient;
import com.soliscode.market.orchestrator.host.HostStateReport;
import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.MarketDataSpec;
import com.soliscode.market.orchestrator.manifest.ObservabilitySpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.manifest.SecretsSpec;
import com.soliscode.market.orchestrator.manifest.TopologyKind;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0266 — resizing the market-data layer: a scale-down that would leave a participant without its
/// slot is refused, naming it; a scale-up deploys the new processes only; a scale-down stops the
/// dropped ones.
class MarketDataLayerTest {

    @TempDir
    @SuppressWarnings("NullAway.Init")
    Path dir;

    private final List<String> stopped = new ArrayList<>();

    @Test
    @DisplayName("the participants are read from the overlays sessions")
    void theParticipantsAreReadFromTheOverlaysSessions() throws IOException {
        Path overlay = overlay();
        assertThat(MarketDataParticipants.of(overlay)).containsOnly(Map.entry("MD1", 0), Map.entry("MD4", 3),
            Map.entry("INFRA", 1));
        assertThat(MarketDataParticipants.of(dir.resolve("absent.yml"))).isEmpty();
    }

    @Test
    @DisplayName("a scale down that removes an assigned participants slot is refused naming")
    void aScaleDownThatRemovesAnAssignedParticipantsSlotIsRefusedNaming() throws IOException {
        MarketDataLayer layer = new MarketDataLayer(agent(), MarketDataParticipants::of);
        Path overlay = overlay();
        assertThat(layer.refusals(manifest(overlay, 4, 1), manifest(overlay, 3, 1)))
            .singleElement().asString().contains("MD4").contains("slot 3");
        assertThat(layer.refusals(manifest(overlay, 4, 1), manifest(overlay, 4, 0))).isEmpty();
        assertThat(layer.refusals(manifest(overlay, 3, 1), manifest(overlay, 4, 1))).isEmpty();
    }

    @Test
    @DisplayName("a first layer is never refused, and removing the layer refuses every assigned participant")
    void aFirstLayerIsNeverRefusedAndRemovingTheLayerRefusesEveryParticipant() throws IOException {
        MarketDataLayer layer = new MarketDataLayer(agent(), MarketDataParticipants::of);
        Path overlay = overlay();
        assertThat(layer.refusals(null, manifest(overlay, 2, 0))).isEmpty();
        assertThat(layer.refusals(manifest(overlay, 2, 0).withMarketData(null), manifest(overlay, 2, 0))).isEmpty();
        assertThat(layer.refusals(manifest(overlay, 4, 1), manifest(overlay, 4, 1).withMarketData(null)))
            .hasSize(3)
            .anyMatch(r -> r.contains("MD1") && r.contains("slot 0") && r.contains("marketData.actives 4 → 0"))
            .anyMatch(r -> r.contains("INFRA") && r.contains("slot 1"))
            .anyMatch(r -> r.contains("MD4") && r.contains("slot 3"));
    }

    @Test
    @DisplayName("a scale up adds only the new processes and a scale down stops the dropped")
    void aScaleUpAddsOnlyTheNewProcessesAndAScaleDownStopsTheDropped() throws IOException {
        MarketDataLayer layer = new MarketDataLayer(agent(), MarketDataParticipants::of);
        Path overlay = overlay();
        assertThat(layer.added(manifest(overlay, 3, 1), manifest(overlay, 4, 1)))
            .containsExactly("host-1:market-data-4");
        assertThat(layer.stopRemoved(manifest(overlay, 4, 1), manifest(overlay, 3, 1))).isEqualTo(1);
        assertThat(stopped).containsExactly("host-1:market-data-4");
    }

    private Path overlay() throws IOException {
        Path overlay = dir.resolve("overlay.yml");
        Files.writeString(overlay, """
            market:
              firms:
                - name: one
                  sessions:
                    - target-comp-id: MD1
                      session-type: MARKET_DATA
                      market-data-slot: 0
                    - target-comp-id: OE1
                      session-type: ORDER_ENTRY
                - name: two
                  sessions:
                    - targetCompId: MD4
                      marketDataSlot: 3
              sessions:
                list:
                  - target-comp-id: INFRA
                    market-data-slot: 1
            """);
        return overlay;
    }

    private static DeploymentManifest manifest(final Path overlay, final int actives, final int spares) {
        return new DeploymentManifest(1, TopologyKind.C, "us-test", new ArtifactSpec("/a.jar", overlay.toString()),
            List.of(new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.MARKET_DATA))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null), null, 1,
            new MarketDataSpec(actives, spares));
    }

    private AgentClient agent() {
        return new AgentClient() {
            @Override
            public ProcessLaunchResult startProcess(final String hostId, final String role,
                    final List<String> command) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<HostStateReport> hostReport(final String hostId) {
                return Optional.empty();
            }

            @Override
            public void resetBreaker(final String hostId, final String role) {
            }

            @Override
            public boolean stopProcess(final String hostId, final String role) {
                stopped.add(hostId + ":" + role);
                return true;
            }

            @Override
            public Optional<ProcessStatusResult> processStatus(final String hostId, final String role) {
                return Optional.empty();
            }
        };
    }
}
