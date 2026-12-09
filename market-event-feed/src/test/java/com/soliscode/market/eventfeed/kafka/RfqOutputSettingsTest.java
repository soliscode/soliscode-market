/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.cluster.RfqProtocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0617 (ADR 067, sections 1, 7 and 8): the settings of the feed's reader of RFQ's output; the feed without them,
/// which says so at its start (a warning in Topology B's runtime, whose venue runs RFQ's cluster); and the setting
/// of the RFQ journal it read before, which refuses its start.
@Tag("unit")
class RfqOutputSettingsTest {

    private final Map<String, Object> settings = new HashMap<>();
    private final StandardEnvironment environment = new StandardEnvironment();

    RfqOutputSettingsTest() {
        environment.getPropertySources().addFirst(new MapPropertySource("test", settings));
    }

    @Test
    @DisplayName("the RFQ journal's setting refuses the start, naming the settings that replace it")
    void theJournalsSettingRefusesTheStart(@TempDir final Path dir) {
        RfqOutputSettings.refuseGoneSettings(environment);
        settings.put("market.event-feed.rfq-event-log-path", dir.resolve("rfq").toString());

        assertThatThrownBy(() -> new EventFeedService(props(dir), environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.event-feed.rfq-event-log-path")
                .hasMessageContaining("market.rfq.output.hosts").hasMessageContaining("market.rfq.output.base-port")
                .hasMessageContaining("market.rfq.output.replay-endpoint");
    }

    @Test
    @DisplayName("without RFQ's hosts the feed reads no RFQ: a warning naming the settings in Topology B, "
            + "information on a matching cluster")
    void withoutTheHostsTheFeedReadsNoRfq() {
        assertThat(RfqOutputSettings.reads(environment)).isFalse();
        settings.put("market.rfq.output.hosts", " ");
        assertThat(RfqOutputSettings.reads(environment)).isFalse();
        settings.put("market.rfq.output.hosts", "10.0.0.7");
        assertThat(RfqOutputSettings.reads(environment)).isTrue();

        RfqOutputSettings.Notice queues = RfqOutputSettings.withoutRfq(true);
        assertThat(queues.warn()).isTrue();
        assertThat(queues.text()).contains("reads no RFQ trades", "market.rfq.output.hosts",
                "market.rfq.output.base-port", "market.rfq.output.host ", "market.rfq.output.replay-endpoint",
                "market.rfq.cluster.base-port");
        RfqOutputSettings.Notice cluster = RfqOutputSettings.withoutRfq(false);
        assertThat(cluster.warn()).isFalse();
        assertThat(cluster.text()).contains("reads no RFQ");
    }

    @Test
    @DisplayName("RFQ's members and port, its replays' endpoint, and the answers on this host")
    void rfqsMembersAndEndpoints() {
        settings.put("market.rfq.output.hosts", "10.0.0.7, 10.0.0.8,10.0.0.9");
        settings.put("market.rfq.output.base-port", "40400");
        settings.put("market.rfq.output.replay-endpoint", "10.0.0.4:41300");

        OutputFollower.Settings follower = RfqOutputSettings.follower(environment, "/tmp/aeron-rfq");

        assertThat(follower.shards()).singleElement().satisfies(s -> {
            assertThat(s.hosts()).containsExactly("10.0.0.7", "10.0.0.8", "10.0.0.9");
            assertThat(s.basePort()).isEqualTo(40400);
            assertThat(s.shape()).isEqualTo(RfqProtocol.SHAPE);
        });
        assertThat(follower.aeronDirectory()).isEqualTo("/tmp/aeron-rfq");
        assertThat(follower.replayEndpoint()).isEqualTo("10.0.0.4:41300");
        assertThat(follower.archiveResponseEndpoint()).isEqualTo("10.0.0.4:0");
        assertThat(follower.egressEndpoint()).isEqualTo("10.0.0.4:0");

        settings.put("market.rfq.output.host", "feed-host");
        OutputFollower.Settings own = RfqOutputSettings.follower(environment, "/tmp/aeron-rfq");
        assertThat(own.archiveResponseEndpoint()).isEqualTo("feed-host:0");
        assertThat(own.egressEndpoint()).isEqualTo("feed-host:0");
        assertThat(own.shards()).extracting(ShardSource::basePort).containsExactly(40400);
    }

    @Test
    @DisplayName("no base port or no replay endpoint refuses the start")
    void missingSettingsRefuseTheStart() {
        settings.put("market.rfq.output.hosts", "10.0.0.7");
        settings.put("market.rfq.output.replay-endpoint", "10.0.0.4:41300");
        assertThatThrownBy(() -> RfqOutputSettings.follower(environment, "/tmp/aeron"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market.rfq.output.base-port");
        settings.put("market.rfq.output.base-port", "40400");
        settings.remove("market.rfq.output.replay-endpoint");
        assertThatThrownBy(() -> RfqOutputSettings.follower(environment, "/tmp/aeron"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market.rfq.output.replay-endpoint");
    }

    @Test
    @DisplayName("the reader shares the cluster runtime's media driver unless given another directory")
    void theReaderSharesTheDriver() {
        assertThat(RfqOutputSettings.ownDriver(environment, "/tmp/feed")).isFalse();
        settings.put("market.rfq.output.aeron-dir", "/tmp/feed");
        assertThat(RfqOutputSettings.ownDriver(environment, "/tmp/feed")).isFalse();
        settings.put("market.rfq.output.aeron-dir", "/tmp/rfq");
        assertThat(RfqOutputSettings.ownDriver(environment, "/tmp/feed")).isTrue();
    }

    @Test
    @DisplayName("Topology B's feed reads RFQ's output through a media driver of its own, and stops cleanly")
    void topologyBsFeedReadsRfqsOutput(@TempDir final Path dir) {
        settings.put("market.rfq.output.hosts", "127.0.0.1");
        settings.put("market.rfq.output.base-port", "41750");
        settings.put("market.rfq.output.replay-endpoint", "127.0.0.1:0");
        settings.put("market.rfq.output.aeron-dir", dir.resolve("aeron-rfq").toString());

        EventFeedService feed = new EventFeedService(props(dir), environment);
        feed.start();
        feed.close();
        assertThat(feed.healthy()).as("stopped").isFalse();

        settings.put("market.rfq.output.hosts", "");
        EventFeedService without = new EventFeedService(props(dir), environment);
        without.start();
        without.close();
        assertThat(without.problem()).isEmpty();
    }

    @Test
    @DisplayName("a reader's settings refused after its driver started leave no driver running")
    void aRefusedStartStopsTheDriver(@TempDir final Path dir) {
        settings.put("market.rfq.output.hosts", "127.0.0.1");
        settings.put("market.rfq.output.aeron-dir", dir.resolve("aeron-rfq").toString());

        assertThatThrownBy(() -> new EventFeedService(props(dir), environment))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("base-port");
        assertThat(dir.resolve("aeron-rfq")).as("the driver closed, its directory deleted").doesNotExist();
    }

    private static EventFeedProperties props(final Path dir) {
        return new EventFeedProperties("XTST", "market", "127.0.0.1:1", dir.resolve("commands").toString(),
                dir.resolve("events").toString(), dir.resolve("admin").toString(),
                dir.resolve("feed.checkpoint").toString(), null, null, 2000L, "SBE", 0, (short) 0, 0L, 20L, 100L,
                10_000L, 1000L, 1000L, null);
    }
}
