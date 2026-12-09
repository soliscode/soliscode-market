/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.eventfeed.FeedSink;

import io.micrometer.core.instrument.MeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0197: the Spring Boot process boots from its `market.event-feed.*` settings, reports healthy,
/// exports the lag gauges, and publishes `feed-status` while it waits for the venue's queues. T-0617: without
/// `market.rfq.output.hosts` it reads no RFQ, and has no RFQ source.
class EventFeedApplicationTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("the process boots is healthy and publishes its status")
    void theProcessBootsIsHealthyAndPublishesItsStatus() throws Exception {
        try (EmbeddedKafkaBroker broker = EmbeddedKafkaBroker.start(dir.resolve("broker"))) {
            Path venue = Files.createDirectories(dir.resolve("venue"));
            try (ConfigurableApplicationContext app = new SpringApplicationBuilder(EventFeedApplication.class)
                    .web(WebApplicationType.NONE)
                    .run("--market.event-feed.venue-id=APPTEST",
                            "--market.event-feed.bootstrap-servers=" + broker.bootstrapServers(),
                            "--market.persistence.command-log-path=" + venue.resolve("commands"),
                            "--market.persistence.event-log-path=" + venue.resolve("events"),
                            "--market.admin.broadcast.log-path=" + venue.resolve("admin-broadcast"),
                            "--market.event-feed.checkpoint-file=" + dir.resolve("feed.checkpoint"),
                            "--market.event-feed.status-interval-millis=100")) {

                HealthIndicator health = app.getBean("eventFeedHealthIndicator", HealthIndicator.class);
                assertThat(health.health().getStatus()).isEqualTo(Status.UP);
                assertThat(app.getBean(MeterRegistry.class).find("market.event.feed.source.lag")
                        .tag("source", "event-log").gauge()).isNotNull();
                assertThat(app.getBean(MeterRegistry.class).find("market.event.feed.source.lag")
                        .tag("source", "shard-15").gauge()).as("T-0617: RFQ's output is a source's gauge").isNotNull();

                ConsumerRecord<String, String> status = firstRecord(broker,
                        new FeedTopics("market", "APPTEST").state(FeedSink.FEED_STATUS_ENTITY));
                assertThat(status.key()).isEqualTo("feed");
                assertThat(status.value()).contains("\"feed\":\"feed\"").contains("\"eventLogOpen\":false")
                        .as("T-0617: no RFQ hosts, no RFQ source").doesNotContain("shard15")
                        .doesNotContain("rfqEvents");
            }
        }
    }

    private static ConsumerRecord<String, String> firstRecord(final EmbeddedKafkaBroker broker, final String topic) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.bootstrapServers());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            TopicPartition partition = new TopicPartition(topic, 0);
            while (System.nanoTime() < deadline) {
                if (consumer.partitionsFor(topic, Duration.ofSeconds(2)).isEmpty()) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
                    continue;
                }
                consumer.assign(List.of(partition));
                consumer.seekToBeginning(List.of(partition));
                for (final ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    return record;
                }
            }
        }
        throw new AssertionError("no record on " + topic);
    }
}
