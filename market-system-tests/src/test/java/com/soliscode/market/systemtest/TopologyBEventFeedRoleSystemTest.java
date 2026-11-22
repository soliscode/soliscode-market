/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.yaml.snakeyaml.Yaml;

import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.kafka.EmbeddedKafkaBroker;
import com.soliscode.market.eventfeed.kafka.FeedTopics;
import com.soliscode.market.eventfeed.state.InstrumentStatusProjection;
import com.soliscode.market.orchestrator.agent.CircuitBreaker;
import com.soliscode.market.orchestrator.agent.ProcessSupervisor;
import com.soliscode.market.orchestrator.coordinator.ManifestHostResolver;
import com.soliscode.market.orchestrator.deploy.DeployDriver.ProcessRef;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.ManifestValidator;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.test.BootJars;
import com.soliscode.market.test.SharedPortAllocator;

import tools.jackson.databind.json.JsonMapper;

import static com.soliscode.market.systemtest.KafkaFeedTestSupport.await;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.awaitRow;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0197: the `event-feed` role launches from the Topology B orchestrator manifest.
///
/// The canonical Topology B manifest (`orchestrator/topology-b.yaml`, now with `EVENT_FEED` and its
/// `eventFeed` section) is loaded and validated; [ManifestHostResolver] resolves `host-1:event-feed`
/// to its launch command, and the agent's [ProcessSupervisor] starts it — the real
/// `market-event-feed` boot jar in its own JVM. Against a live venue and an embedded broker, the
/// launched feed reports healthy on Actuator, publishes the venue's `instrument-status` rows to the
/// manifest's venue topics, and stops gracefully on the supervisor's SIGTERM.
@Tag("system")
class TopologyBEventFeedRoleSystemTest {

    @TempDir
    Path work;

    private EmbeddedKafkaBroker broker;
    private ConfigurableApplicationContext venue;
    private ProcessSupervisor supervisor;

    @AfterEach
    void stopAll() {
        if (supervisor != null) {
            supervisor.stop(RoleSpec.EVENT_FEED.wire());
        }
        if (venue != null) {
            venue.close();
        }
        if (broker != null) {
            broker.close();
        }
    }

    @Test
    @DisplayName("the event feed role launches from the topology b manifest")
    void theEventFeedRoleLaunchesFromTheTopologyBManifest() throws Exception {
        broker = EmbeddedKafkaBroker.start(work.resolve("broker"));
        Path root = work.resolve("venue");
        Path transportRoot = work.resolve("transport");
        venue = KafkaFeedTestSupport.startVenue(root, transportRoot.resolve("admin"));

        Path overlay = work.resolve("overlay.yml");
        Files.writeString(overlay, String.join("\n",
                "market:",
                "  persistence:",
                "    command-log-path: " + root.resolve("commands"),
                "    event-log-path: " + root.resolve("events"),
                "  event-feed:",
                "    status-interval-millis: 200",
                "    checkpoint-interval-millis: 200",
                ""));
        int httpPort = SharedPortAllocator.allocate();
        DeploymentManifest manifest = loadManifest(Map.of(
                "marketAppJar", "/unused/market-app-boot.jar",
                "configOverlay", overlay.toString(),
                "eventFeedJar", eventFeedBootJar().toString(),
                "kafkaBootstrapServers", broker.bootstrapServers(),
                "eventFeedPort", Integer.toString(httpPort)));
        assertThat(new ManifestValidator().validate(manifest).errors()).isEmpty();

        ProcessRef ref = new ManifestHostResolver(() -> Optional.of(manifest), transportRoot.toString())
                .resolve("host-1:" + RoleSpec.EVENT_FEED.wire());
        List<String> command = new ArrayList<>(ref.command());
        command.set(0, Path.of(System.getProperty("java.home"), "bin", "java").toString()); // the JDK under test
        supervisor = new ProcessSupervisor(Duration.ofSeconds(15), () -> new CircuitBreaker(1, Duration.ofMinutes(5)),
                (role, event) -> { }, work.resolve("logs"));
        supervisor.start(ref.role(), command);

        String health = "http://127.0.0.1:" + httpPort + "/actuator/health";
        await("the launched feed to report UP (log: " + work.resolve("logs/event-feed.log") + ")",
                () -> httpGet(health).contains("\"status\":\"UP\""));
        FeedTopics topics = new FeedTopics("market", manifest.eventFeed().venueId());
        awaitRow(broker.bootstrapServers(), topics.state(FeedSink.FEED_STATUS_ENTITY), "feed",
                row -> row.get("eventLogOpen").asBoolean());
        awaitRow(broker.bootstrapServers(), topics.state(InstrumentStatusProjection.ENTITY), "1",
                row -> row.get("instrumentId").asLong() == 1L);

        assertThat(supervisor.stop(ref.role())).as("the feed stops on SIGTERM").isTrue();
        assertThat(transportRoot.resolve("event-feed/feed.checkpoint")).as("its checkpoint, outside the venue")
                .exists();
    }

    private static DeploymentManifest loadManifest(final Map<String, String> tokens) throws Exception {
        String template = Files.readString(Path.of(TopologyBEventFeedRoleSystemTest.class
                .getResource("/orchestrator/topology-b.yaml").toURI()));
        for (final Map.Entry<String, String> token : tokens.entrySet()) {
            template = template.replace("${" + token.getKey() + "}", token.getValue());
        }
        Object tree = new Yaml().load(template);
        return JsonMapper.builder().build().convertValue(tree, DeploymentManifest.class);
    }

    private static String httpGet(final String url) {
        try {
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(2)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.body();
        } catch (final IOException e) {
            return "";
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    private static Path eventFeedBootJar() {
        String prop = System.getProperty("market.event-feed.boot.jar");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop);
        }
        Path candidate = BootJars.in(Path.of("..", "market-event-feed", "target"), "market-event-feed");
        if (!Files.exists(candidate)) {
            throw new IllegalStateException("market-event-feed-*-boot.jar not found at " + candidate
                    + " — run `mvn install -Djacoco.check.skip=true -DskipTests` from the repo root first.");
        }
        return candidate;
    }
}
