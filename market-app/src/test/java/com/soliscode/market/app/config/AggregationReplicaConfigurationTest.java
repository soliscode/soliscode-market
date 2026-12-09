/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.convert.support.ConfigurableConversionService;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.ReplicaSettings;
import com.soliscode.market.cluster.RfqProtocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0539 (ADR 055, "Settings"): what the `aggregation-replica` role reads from `market.aggregation`.
@Tag("unit")
class AggregationReplicaConfigurationTest {

    private static StandardEnvironment environment(final Map<String, Object> settings) {
        StandardEnvironment environment = new StandardEnvironment();
        // As Spring Boot sets it on the application's environment: durations such as `5s`.
        environment.setConversionService((ConfigurableConversionService) ApplicationConversionService
                .getSharedInstance());
        environment.getPropertySources().addFirst(new MapPropertySource("test", settings));
        return environment;
    }

    private static Map<String, Object> required() {
        Map<String, Object> settings = new HashMap<>();
        settings.put("market.aggregation.dir", "/var/market/aggregation");
        settings.put("market.aggregation.hosts", "10.0.0.1, 10.0.0.2,10.0.0.3");
        settings.put("market.aggregation.base-port", "41500");
        settings.put("market.aggregation.replay-endpoint", "10.0.0.9:44500");
        return settings;
    }

    @Test
    @DisplayName("the required settings alone: one shard, the defaults, and answers on the replay endpoint's host")
    void theDefaults() {
        ReplicaSettings settings = AggregationReplicaConfiguration.settings(environment(required()));

        assertThat(settings.directory()).isEqualTo(Path.of("/var/market/aggregation"));
        assertThat(settings.shards()).hasSize(1);
        assertThat(settings.shards().get(0).hosts()).containsExactly("10.0.0.1", "10.0.0.2", "10.0.0.3");
        assertThat(settings.shards().get(0).basePort()).isEqualTo(41500);
        assertThat(settings.shards().get(0).archiveControlChannel(2)).isEqualTo("aeron:udp?endpoint=10.0.0.3:41525");
        assertThat(settings.checkpointInterval()).isEqualTo(Duration.ofMinutes(1));
        assertThat(settings.logReadInterval()).isEqualTo(Duration.ofMillis(20));
        assertThat(settings.checkpointHistory()).isEqualTo(Duration.ofHours(24));
        assertThat(settings.replayEndpoint()).isEqualTo("10.0.0.9:44500");
        assertThat(settings.archiveResponseEndpoint()).isEqualTo("10.0.0.9:0");
        assertThat(settings.egressEndpoint()).isEqualTo("10.0.0.9:0");
        assertThat(settings.checkpointEndpoint()).isNull();
        assertThat(settings.peers()).isEmpty();
        assertThat(settings.readinessFile()).isNull();
        assertThat(settings.aeronDirectory()).isNotBlank();
        // T-0543 (ADR 056): what a replica keeps for gateways, and that it answers none by default.
        assertThat(settings.readBack().clOrdIdRetention()).isEqualTo(Duration.ofMinutes(10));
        assertThat(settings.readBack().reportHold()).isEqualTo(Duration.ofSeconds(30));
        assertThat(settings.readBack().gatewayEndpoint()).isNull();
    }

    @Test
    @DisplayName("every setting: each shard's base port, the intervals, the endpoints, the peers, the readiness file")
    void everySetting() {
        Map<String, Object> all = required();
        all.put("market.aggregation.shards", "2");
        all.put("market.aggregation.shard-1.base-port", "41600");
        all.put("market.aggregation.checkpoint-interval", "5s");
        all.put("market.aggregation.log-read-interval", "50ms");
        all.put("market.aggregation.checkpoint-history", "72h");
        all.put("market.aggregation.aeron-dir", "/dev/shm/aeron-replica");
        all.put("market.aggregation.archive-response-endpoint", "10.0.0.9:44510");
        all.put("market.aggregation.egress-endpoint", "10.0.0.9:44511");
        all.put("market.aggregation.checkpoint-endpoint", "10.0.0.9:44501");
        all.put("market.aggregation.peers", "10.0.0.8:44503, 10.0.0.7:44505");
        all.put("market.readiness-file", "/var/run/replica.ready");
        all.put("market.aggregation.gateway-endpoint", "10.0.0.9:44502");
        all.put("market.aggregation.clordid-retention", "3m");
        all.put("market.aggregation.report-hold", "45s");

        ReplicaSettings settings = AggregationReplicaConfiguration.settings(environment(all));

        assertThat(settings.shards()).hasSize(2);
        assertThat(settings.shards().get(1).basePort()).isEqualTo(41600);
        assertThat(settings.shards().get(1).hosts()).containsExactly("10.0.0.1", "10.0.0.2", "10.0.0.3");
        assertThat(settings.checkpointInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(settings.logReadInterval()).isEqualTo(Duration.ofMillis(50));
        assertThat(settings.checkpointHistory()).isEqualTo(Duration.ofHours(72));
        assertThat(settings.aeronDirectory()).isEqualTo("/dev/shm/aeron-replica");
        assertThat(settings.archiveResponseEndpoint()).isEqualTo("10.0.0.9:44510");
        assertThat(settings.egressEndpoint()).isEqualTo("10.0.0.9:44511");
        assertThat(settings.checkpointEndpoint()).isEqualTo("10.0.0.9:44501");
        assertThat(settings.peers()).containsExactly("10.0.0.8:44503", "10.0.0.7:44505");
        assertThat(settings.readinessFile()).isEqualTo(Path.of("/var/run/replica.ready"));
        assertThat(settings.readBack().gatewayEndpoint()).isEqualTo("10.0.0.9:44502");
        assertThat(settings.readBack().clOrdIdRetention()).isEqualTo(Duration.ofMinutes(3));
        assertThat(settings.readBack().reportHold()).isEqualTo(Duration.ofSeconds(45));
    }

    @Test
    @DisplayName("a missing required setting, a shard without its base port, and an endpoint without a port "
            + "each stop the start and name the key")
    void whatStopsTheStart() {
        for (final String key : new String[] {"dir", "hosts", "base-port", "replay-endpoint"}) {
            Map<String, Object> missing = required();
            missing.remove("market.aggregation." + key);
            assertThatThrownBy(() -> AggregationReplicaConfiguration.settings(environment(missing)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("profile aggregation-replica requires market.aggregation." + key);
        }
        Map<String, Object> twoShards = required();
        twoShards.put("market.aggregation.shards", "2");
        assertThatThrownBy(() -> AggregationReplicaConfiguration.settings(environment(twoShards)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.aggregation.shard-1.base-port");
        Map<String, Object> noPort = required();
        noPort.put("market.aggregation.replay-endpoint", "10.0.0.9");
        assertThatThrownBy(() -> AggregationReplicaConfiguration.settings(environment(noPort)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.aggregation.replay-endpoint").hasMessageContaining("host:port");
        // T-0543: the gateway endpoint without a port, and a retention or a hold that is not positive.
        for (final String[] bad : new String[][] {{"gateway-endpoint", "10.0.0.9"}, {"clordid-retention", "0s"},
            {"report-hold", "-1s"}}) {
            Map<String, Object> wrong = required();
            wrong.put("market.aggregation." + bad[0], bad[1]);
            assertThatThrownBy(() -> AggregationReplicaConfiguration.settings(environment(wrong)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("market.aggregation.")
                    .hasMessageContaining(bad[0]);
        }
    }

    @Test
    @DisplayName("T-0617: with no market.rfq.output.hosts the replica reads no RFQ and launches no driver for it")
    void noRfqOutput() {
        assertThat(AggregationReplicaConfiguration.rfqOutput(environment(required()), "/dev/shm/rfq")).isNull();
        assertThat(AggregationReplicaConfiguration.settings(environment(required())).rfqOutput()).isNull();
        try (AggregationReplicaConfiguration.RfqDriver driver = new AggregationReplicaConfiguration()
                .aggregationRfqDriver(environment(required()))) {
            assertThat(driver.directory()).isNull();
        }
    }

    @Test
    @DisplayName("T-0617: RFQ's output as the orchestrator gives it: RFQ's members as one source of RFQ's shape, the "
            + "replay endpoint, answers on the replica's own host, and the driver's directory")
    void rfqOutput() {
        Map<String, Object> all = required();
        all.put("market.rfq.output.hosts", "10.0.0.4, 10.0.0.5");
        all.put("market.rfq.output.base-port", "40400");
        all.put("market.rfq.output.host", "10.0.0.8");
        all.put("market.rfq.output.replay-endpoint", "10.0.0.8:43700");

        OutputFollower.Settings rfq = AggregationReplicaConfiguration.rfqOutput(environment(all), "/dev/shm/rfq");

        assertThat(rfq).isNotNull();
        assertThat(rfq.shards()).hasSize(1);
        assertThat(rfq.shards().get(0).hosts()).containsExactly("10.0.0.4", "10.0.0.5");
        assertThat(rfq.shards().get(0).basePort()).isEqualTo(40400);
        assertThat(rfq.shards().get(0).shape()).isEqualTo(RfqProtocol.SHAPE);
        assertThat(rfq.replayEndpoint()).isEqualTo("10.0.0.8:43700");
        assertThat(rfq.archiveResponseEndpoint()).isEqualTo("10.0.0.8:0");
        assertThat(rfq.egressEndpoint()).isEqualTo("10.0.0.8:0");
        assertThat(rfq.aeronDirectory()).isEqualTo("/dev/shm/rfq");
        assertThat(AggregationReplicaConfiguration.settings(environment(all)).withRfqOutput(rfq).rfqOutput())
                .isEqualTo(rfq);

        all.remove("market.rfq.output.host");
        assertThat(AggregationReplicaConfiguration.rfqOutput(environment(all), "d").archiveResponseEndpoint())
                .as("by default the replay endpoint's host").isEqualTo("10.0.0.8:0");
    }

    @Test
    @DisplayName("T-0617: RFQ's hosts without the base port or the replay endpoint, or a replay endpoint without a "
            + "port, stop the start and name the key")
    void rfqOutputIncomplete() {
        for (final String key : new String[] {"base-port", "replay-endpoint"}) {
            Map<String, Object> missing = required();
            missing.put("market.rfq.output.hosts", "10.0.0.4");
            missing.put("market.rfq.output.base-port", "40400");
            missing.put("market.rfq.output.replay-endpoint", "10.0.0.8:43700");
            missing.remove("market.rfq.output." + key);
            assertThatThrownBy(() -> AggregationReplicaConfiguration.rfqOutput(environment(missing), "d"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("requires market.rfq.output." + key);
        }
        Map<String, Object> noPort = required();
        noPort.put("market.rfq.output.hosts", "10.0.0.4");
        noPort.put("market.rfq.output.base-port", "40400");
        noPort.put("market.rfq.output.replay-endpoint", "10.0.0.8");
        assertThatThrownBy(() -> AggregationReplicaConfiguration.rfqOutput(environment(noPort), "d"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market.rfq.output.replay-endpoint")
                .hasMessageContaining("host:port");
    }

    @Test
    @DisplayName("T-0617: given RFQ's hosts, the replica's RFQ driver is launched in market.rfq.output.aeron-dir, "
            + "or by default in one of the process's own under the temporary directory")
    void rfqDriver(@TempDir final Path dir) {
        Map<String, Object> all = required();
        all.put("market.rfq.output.hosts", "10.0.0.4");
        all.put("market.rfq.output.base-port", "40400");
        all.put("market.rfq.output.replay-endpoint", "10.0.0.8:43700");
        assertThat(AggregationReplicaConfiguration.rfqDriverDirectory(environment(all)))
                .startsWith(System.getProperty("java.io.tmpdir").replaceAll("/$", ""))
                .endsWith("aeron-rfq-output-" + ProcessHandle.current().pid());
        String given = dir.resolve("aeron-rfq").toString();
        all.put("market.rfq.output.aeron-dir", given);
        assertThat(AggregationReplicaConfiguration.rfqDriverDirectory(environment(all))).isEqualTo(given);
        try (AggregationReplicaConfiguration.RfqDriver driver = new AggregationReplicaConfiguration()
                .aggregationRfqDriver(environment(all))) {
            assertThat(driver.directory()).isEqualTo(given);
            assertThat(dir.resolve("aeron-rfq")).isDirectory();
        }
    }
}
