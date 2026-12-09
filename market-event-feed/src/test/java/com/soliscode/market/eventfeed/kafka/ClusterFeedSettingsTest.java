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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0524 (ADR 063, section 4) — the settings of a feed that reads a matching cluster, and the feed built on them:
/// it reads a cluster only with shard 0's ingress endpoints, needs a replay endpoint, takes each shard's members,
/// and starts and stops with its own media driver.
@Tag("unit")
class ClusterFeedSettingsTest {

    private static final String SHARD_0 = "0=127.0.0.1:41501,1=127.0.0.1:41511,2=127.0.0.1:41521";
    private static final String SHARD_1 = "0=127.0.0.1:41601,1=127.0.0.1:41611,2=127.0.0.1:41621";

    private final Map<String, Object> settings = new HashMap<>();
    private final StandardEnvironment environment = new StandardEnvironment();

    ClusterFeedSettingsTest() {
        environment.getPropertySources().addFirst(new MapPropertySource("test", settings));
    }

    @Test
    @DisplayName("the feed reads a cluster only with shard 0's ingress endpoints")
    void theFeedReadsAClusterOnlyWithItsIngressEndpoints() {
        assertThat(ClusterFeedSettings.reads(environment)).isFalse();
        settings.put("market.event-feed.cluster.ingress-endpoints", SHARD_0);
        assertThat(ClusterFeedSettings.reads(environment)).isTrue();
    }

    @Test
    @DisplayName("each shard's members, and the answers on the replay endpoint's host")
    void eachShardsMembersAndTheAnswers() {
        settings.put("market.event-feed.cluster.ingress-endpoints", SHARD_0);
        settings.put("market.event-feed.cluster.shards", "2");
        settings.put("market.event-feed.cluster.shard-1.ingress-endpoints", SHARD_1);
        settings.put("market.event-feed.cluster.replay-endpoint", "10.0.0.4:41100");

        OutputFollower.Settings follower = ClusterFeedSettings.follower(environment, "/tmp/aeron");

        assertThat(follower.shards()).hasSize(2);
        assertThat(follower.replayEndpoint()).isEqualTo("10.0.0.4:41100");
        assertThat(follower.archiveResponseEndpoint()).isEqualTo("10.0.0.4:0");
        assertThat(follower.egressEndpoint()).isEqualTo("10.0.0.4:0");
        settings.put("market.event-feed.cluster.egress-endpoint", "10.0.0.4:41101");
        assertThat(ClusterFeedSettings.follower(environment, "/tmp/aeron").egressEndpoint())
                .isEqualTo("10.0.0.4:41101");
    }

    @Test
    @DisplayName("no replay endpoint, or a shard's endpoints out of the cluster's layout, refuse the start")
    void missingOrWrongEndpointsRefuseTheStart() {
        settings.put("market.event-feed.cluster.ingress-endpoints", SHARD_0);
        assertThatThrownBy(() -> ClusterFeedSettings.follower(environment, "/tmp/aeron"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("replay-endpoint");
        settings.put("market.event-feed.cluster.replay-endpoint", "10.0.0.4:41100");
        settings.put("market.event-feed.cluster.shards", "2");
        settings.put("market.event-feed.cluster.shards", "0");
        assertThatThrownBy(() -> ClusterFeedSettings.follower(environment, "/tmp/aeron"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("shards must be at least 1");
        settings.put("market.event-feed.cluster.shards", "2");
        settings.put("market.event-feed.cluster.shard-1.ingress-endpoints", "not an endpoint");
        assertThatThrownBy(() -> ClusterFeedSettings.follower(environment, "/tmp/aeron"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("shard-1.ingress-endpoints");
    }

    @Test
    @DisplayName("the feed on a cluster starts with its own media driver and stops cleanly, whatever it reads")
    void theFeedOnAClusterStartsAndStops(@TempDir final Path dir) {
        settings.put("market.event-feed.cluster.ingress-endpoints", SHARD_0);
        settings.put("market.event-feed.cluster.replay-endpoint", "127.0.0.1:0");
        settings.put("market.event-feed.cluster.aeron-dir", dir.resolve("aeron").toString());
        settings.put("market.output.resume-after-fork", "0:ab");
        EventFeedProperties props = new EventFeedProperties("XTST", "market", "127.0.0.1:1", null, null, null,
                dir.resolve("feed.checkpoint").toString(), null, null, 2000L, "SBE", 0, (short) 0, 0L, 20L, 100L,
                10_000L, 1000L, 1000L, null);

        EventFeedService feed = new EventFeedService(props, environment);
        feed.start();
        feed.close();

        assertThat(feed.healthy()).as("stopped").isFalse();

        // With the admin broadcast's path (not there yet: that source waits for it), and T-0617 RFQ's output, read
        // through the feed's own media driver.
        settings.put("market.rfq.output.hosts", "127.0.0.1");
        settings.put("market.rfq.output.base-port", "41700");
        settings.put("market.rfq.output.replay-endpoint", "127.0.0.1:0");
        EventFeedProperties withQueues = new EventFeedProperties("XTST", "market", "127.0.0.1:1", null, null,
                dir.resolve("admin").toString(), dir.resolve("feed2.checkpoint").toString(), null, null, 2000L,
                "SBE", 0, (short) 0, 0L, 20L, 100L, 10_000L, 1000L, 1000L, null);
        EventFeedService second = new EventFeedService(withQueues, environment);
        second.start();
        second.close();
        assertThat(second.healthy()).as("stopped").isFalse();
    }
}
