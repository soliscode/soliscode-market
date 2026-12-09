/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.marketdata.ClusterFeedSequence;
import com.soliscode.market.marketdata.MatchingEventBroker;

import io.aeron.driver.MediaDriver;

/// T-0266 — a market-data process whose market data comes from the matching cluster (ADR 041;
/// `market.transport.matching-channel.type=CLUSTER` with the `market-data-primary` profile): its
/// broker is driven by a [MarketDataClusterFeed] on every shard's output stream, in place of the
/// MD event pump, which only a process that runs matching has.
///
/// The connection's settings are the session side's, under `market.transport.matching-channel.cluster`
/// (ingress endpoints and output channel per shard, the egress channel, the driver): the
/// orchestrator gives them ([MatchingChannelCluster]); the producer id is not used (the feed sends
/// no commands). T-0617 (ADR 067, section 3): given RFQ's cluster (`market.rfq.output.*`), the feed also prints
/// RFQ's trades ([MarketDataRfqPrints]).
@Configuration
@Profile("market-data-primary")
@ConditionalOnProperty(name = "market.transport.matching-channel.type", havingValue = "CLUSTER")
public class MarketDataClusterFeedConfiguration {

    /// Creates the configuration.
    public MarketDataClusterFeedConfiguration() {
    }

    /// The cluster record being delivered: its shard and market-data number, which number the SBE
    /// feed's lines.
    ///
    /// @return the context
    @Bean
    public ClusterFeedSequence clusterFeedSequence() {
        return new ClusterFeedSequence();
    }

    /// The feed: connects to every shard (blocking until each has a leader) and starts its thread.
    ///
    /// @param environment the venue's configuration
    /// @param mediaDriver the process's embedded media driver
    /// @param guard stops the process in an orderly way if the Aeron client terminates
    /// @param broker the broker the events go to
    /// @param sequence the record context
    /// @return the running feed
    @Bean(destroyMethod = "close")
    public MarketDataClusterFeed marketDataClusterFeed(final Environment environment,
            final ObjectProvider<MediaDriver> mediaDriver, final ObjectProvider<AeronClientTerminationGuard> guard,
            final MatchingEventBroker broker, final ClusterFeedSequence sequence) {
        MatchingChannelCluster.Settings settings = MatchingChannelCluster.Settings.of(environment);
        VenueAeronClient client = VenueAeronClient.connect(
                environment.getProperty("market.transport.matching-channel.cluster.directory", ""),
                mediaDriver.getIfAvailable(), guard.getIfAvailable(), "market-data-cluster-feed",
                "market.transport.matching-channel.cluster.directory");
        MarketDataClusterFeed feed = new MarketDataClusterFeed(broker.asListener(), sequence);
        feed.connect(settings, client);
        withRfqPrints(feed, environment, client.aeron().context().aeronDirectoryName());
        feed.start();
        return feed;
    }

    /// T-0617 (ADR 067, section 3): given RFQ's cluster (`market.rfq.output.*`, which the orchestrator gives when the
    /// manifest has `rfq-member`), the feed prints RFQ's trades, read from RFQ's output on a thread of its own.
    ///
    /// @param feed the feed, not started
    /// @param environment the settings
    /// @param runningDirectory the process's media driver
    /// @return the prints, started with the feed, or `null` when the process is given no RFQ cluster
    static @Nullable MarketDataRfqPrints withRfqPrints(final MarketDataClusterFeed feed,
            final Environment environment, final String runningDirectory) {
        MarketDataRfqPrints prints = MarketDataRfqPrints.of(environment, runningDirectory);
        if (prints != null) {
            feed.rfqPrints(prints);
        }
        return prints;
    }
}
