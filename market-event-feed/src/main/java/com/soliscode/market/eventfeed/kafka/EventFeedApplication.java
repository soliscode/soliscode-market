/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.util.List;
import java.util.Optional;
import java.util.function.ToDoubleFunction;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;

import com.soliscode.market.eventfeed.FeedStatus;
import com.soliscode.market.eventfeed.SourceStatus;
import com.soliscode.market.eventfeed.cluster.ClusterOutput;
import com.soliscode.market.eventfeed.cluster.RfqFeedSource;
import com.soliscode.market.eventfeed.source.VenueSources;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;

/// T-0197: the market event feed's Kafka output process (ADR-037 §1), deployed as the
/// orchestrator's `event-feed` role. It runs `market-event-feed-core` over one venue's logs and
/// publishes to Kafka through [KafkaFeedSink].
///
/// Exposes Actuator health (`eventFeed`: DOWN if the feed thread stopped or the Kafka output hit a
/// non-retriable error) and the lag metrics (`market.event.feed.source.lag`,
/// `market.event.feed.sink.pending`, `market.event.feed.projection.errors`), which mirror the
/// `feed-status` row (rule I-5: lag is exported and alerted on).
@SpringBootApplication
@EnableConfigurationProperties(EventFeedProperties.class)
public class EventFeedApplication {

    private static final List<String> SOURCES = List.of(VenueSources.COMMAND_LOG, VenueSources.ADMIN_BROADCAST,
            VenueSources.EVENT_LOG, RfqFeedSource.NAME, VenueSources.BOOK_CHANGED, ClusterOutput.EVENTS,
            ClusterOutput.BOOKS);

    /// Creates the application's bean definitions holder.
    public EventFeedApplication() {
    }

    /// Boots the feed.
    ///
    /// @param args the command-line arguments
    public static void main(final String[] args) {
        SpringApplication.run(EventFeedApplication.class, args);
    }

    /// The running feed.
    ///
    /// @param props the `market.event-feed.*` settings
    /// @param environment the settings, for a matching cluster's (T-0524)
    /// @return the feed service, started
    @Bean(initMethod = "start", destroyMethod = "close")
    public EventFeedService eventFeedService(final EventFeedProperties props,
            final org.springframework.core.env.Environment environment) {
        return new EventFeedService(props, environment);
    }

    /// Health of the feed thread and its Kafka output.
    ///
    /// @param feed the feed service
    /// @return the `eventFeed` health indicator
    @Bean
    public HealthIndicator eventFeedHealthIndicator(final EventFeedService feed) {
        return () -> {
            Health.Builder health = feed.healthy() ? Health.up() : Health.down();
            feed.problem().ifPresent(problem -> health.withDetail("error", problem.toString()));
            feed.status().ifPresent(status -> health.withDetail("sinkAccepting", status.sinkAccepting())
                    .withDetail("lastCommitTs", status.lastCommitMillis()));
            return health.withDetail("pending", feed.pending()).build();
        };
    }

    /// The lag metrics.
    ///
    /// @param feed the feed service
    /// @return a binder registering the gauges
    @Bean
    public MeterBinder eventFeedMetrics(final EventFeedService feed) {
        return registry -> {
            for (final String source : SOURCES) {
                Gauge.builder("market.event.feed.source.lag", feed, sourceValue(source, SourceStatus::lag))
                        .tag("source", source)
                        .description("Records the feed has not yet read from this venue queue")
                        .register(registry);
                Gauge.builder("market.event.feed.source.position", feed, sourceValue(source, SourceStatus::position))
                        .tag("source", source)
                        .register(registry);
            }
            Gauge.builder("market.event.feed.sink.pending", feed, EventFeedService::pending)
                    .description("Kafka operations queued or awaiting acknowledgement")
                    .register(registry);
            Gauge.builder("market.event.feed.projection.errors", feed,
                    f -> f.status().map(FeedStatus::projectionErrors).orElse(0L))
                    .register(registry);
            Gauge.builder("market.event.feed.healthy", feed, f -> f.healthy() ? 1 : 0).register(registry);
        };
    }

    private static ToDoubleFunction<EventFeedService> sourceValue(final String source,
            final ToDoubleFunction<SourceStatus> field) {
        return feed -> {
            Optional<SourceStatus> status = feed.status().flatMap(s -> s.sources().stream()
                    .filter(src -> src.name().equals(source)).findFirst());
            return status.map(field::applyAsDouble).orElse(Double.NaN);
        };
    }
}
