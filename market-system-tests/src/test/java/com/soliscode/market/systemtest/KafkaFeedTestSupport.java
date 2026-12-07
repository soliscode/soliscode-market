/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.market.BookProjection;
import com.soliscode.market.eventfeed.market.TradeStatsProjection;
import com.soliscode.market.eventfeed.reference.ReferenceEntities;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.state.InstrumentStatusProjection;
import com.soliscode.market.eventfeed.state.KillSwitchProjection;
import com.soliscode.market.eventfeed.venue.VenueFeed;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.market.test.SharedPortAllocator;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.fail;

/// T-0197: shared helpers for the Kafka feed system tests — a standalone Topology B venue with
/// persistence, a read-back of a compacted state topic as a WebUI consumer sees it, and a reference
/// (uninterrupted, in-memory) projection of the same venue logs.
final class KafkaFeedTestSupport {

    static final Duration TIMEOUT = Duration.ofSeconds(60);

    /// Every state entity the standard projections emit (not `feed-status`, which is the feed's own).
    static final List<String> STATE_ENTITIES = entities();

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private KafkaFeedTestSupport() {
    }

    /// Starts a Topology B venue whose command log, event log and admin broadcast live under `root`
    /// (`commands`, `events`, `adminBroadcast`).
    static ConfigurableApplicationContext startVenue(final Path root, final Path adminBroadcast) throws Exception {
        Files.createDirectories(root);
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-b")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + SharedPortAllocator.allocate(),
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.store-path=" + root.resolve("dc-store"),
                        "--market.persistence.enabled=true",
                        "--market.persistence.command-log-path=" + root.resolve("commands"),
                        "--market.persistence.event-log-path=" + root.resolve("events"),
                        "--market.persistence.snapshot-path=" + root.resolve("snapshots"),
                        "--market.admin.broadcast.log-path=" + adminBroadcast,
                        "--market.transport.type=SOCKET",
                        "--market.metrics.enabled=false");
    }

    /// The current state of a compacted topic as a WebUI consumer replaying it from `earliest` sees
    /// it: key → row, a tombstone removing the key. Each row is compared without `ts`, the wall-clock
    /// time the row was emitted, which differs between two feeds of the same logs.
    static Map<String, JsonNode> compactedState(final String bootstrap, final String topic) {
        Map<String, JsonNode> state = new TreeMap<>();
        for (final ConsumerRecord<String, String> record : readAll(bootstrap, topic)) {
            if (record.value() == null) {
                state.remove(record.key());
            } else {
                state.put(record.key(), withoutTimestamp(JSON.readTree(record.value())));
            }
        }
        return state;
    }

    /// Every record of `topic`, from the beginning to the current end; empty if the topic does not exist.
    static List<ConsumerRecord<String, String>> readAll(final String bootstrap, final String topic) {
        if (!topicExists(bootstrap, topic)) {
            return List.of();
        }
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            List<TopicPartition> partitions = new ArrayList<>();
            for (final PartitionInfo info : consumer.partitionsFor(topic, Duration.ofSeconds(10))) {
                partitions.add(new TopicPartition(topic, info.partition()));
            }
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions, Duration.ofSeconds(10));
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (!reachedEnd(consumer, end)) {
                if (System.nanoTime() > deadline) {
                    fail("could not read " + topic + " to its end");
                }
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
        }
        return records;
    }

    /// The reference: the standard projections run uninterrupted over the venue's logs into memory,
    /// until they are idle and every conflated row is flushed. Rows are in the same JSON form as
    /// [#compactedState].
    static Map<String, Map<String, JsonNode>> referenceState(final VenuePaths paths) {
        InMemoryFeedSink sink = new InMemoryFeedSink();
        runUntilIdle(paths, sink);
        Map<String, Map<String, JsonNode>> state = new HashMap<>();
        for (final String entity : STATE_ENTITIES) {
            Map<String, JsonNode> rows = new TreeMap<>();
            sink.rows(entity).forEach((key, row) -> rows.put(key, toJson(row)));
            state.put(entity, rows);
        }
        return state;
    }

    /// T-0192: the records of an event stream from the standard projections run uninterrupted over the
    /// venue's logs, by their deduplication field (`eventId` since T-0524, `auditSeq`), in the JSON form of
    /// [#dedupedEvents].
    static Map<String, JsonNode> referenceEvents(final VenuePaths paths, final String stream, final String dedupField) {
        InMemoryFeedSink sink = new InMemoryFeedSink();
        runUntilIdle(paths, sink);
        Map<String, JsonNode> records = new TreeMap<>();
        for (final InMemoryFeedSink.Event event : sink.events(stream)) {
            JsonNode record = toJson(event.record());
            records.putIfAbsent(record.get(dedupField).asText(), record);
        }
        return records;
    }

    /// T-0192: an event topic as a reporting consumer deduplicating on `dedupField` sees it: the first
    /// record per value (a feed restarted from its checkpoint may re-emit), without `ts`.
    static Map<String, JsonNode> dedupedEvents(final String bootstrap, final String topic, final String dedupField) {
        Map<String, JsonNode> records = new TreeMap<>();
        for (final ConsumerRecord<String, String> record : readAll(bootstrap, topic)) {
            JsonNode value = withoutTimestamp(JSON.readTree(record.value()));
            records.putIfAbsent(value.get(dedupField).asText(), value);
        }
        return records;
    }

    private static void runUntilIdle(final VenuePaths paths, final InMemoryFeedSink sink) {
        try (FeedRuntime runtime = VenueFeed.builder(paths, VenueProjections.standard(null, System::currentTimeMillis))
                .sink(sink)
                .build()) {
            long quietSince = System.nanoTime();
            long deadline = quietSince + TIMEOUT.toNanos();
            while (System.nanoTime() - quietSince < TimeUnit.SECONDS.toNanos(1)) {
                if (runtime.doWork() > 0) {
                    quietSince = System.nanoTime();
                }
                if (System.nanoTime() > deadline) {
                    fail("reference feed did not go idle");
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
        }
    }

    /// Waits until `condition` holds.
    static void await(final String what, final BooleanSupplier condition) {
        await(what, condition, () -> "");
    }

    /// Waits until `condition` holds; on timeout the failure includes `detail`.
    static void await(final String what, final BooleanSupplier condition, final Supplier<String> detail) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("timed out waiting for " + what + " " + detail.get());
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
        }
    }

    /// Waits until the compacted `topic` has a row for `key` that satisfies `condition`.
    static JsonNode awaitRow(final String bootstrap, final String topic, final String key,
            final Predicate<JsonNode> condition) {
        return awaitRow(bootstrap, topic, key, condition, () -> "");
    }

    /// Waits until the compacted `topic` has a row for `key` that satisfies `condition`; on timeout
    /// the failure includes the last row seen and `detail`.
    static JsonNode awaitRow(final String bootstrap, final String topic, final String key,
            final Predicate<JsonNode> condition, final Supplier<String> detail) {
        JsonNode[] seen = new JsonNode[1];
        await(topic + " row " + key, () -> {
            seen[0] = compactedState(bootstrap, topic).get(key);
            return seen[0] != null && condition.test(seen[0]);
        }, () -> "last=" + seen[0] + " " + detail.get());
        return seen[0];
    }

    private static JsonNode toJson(final FeedRow row) {
        return withoutTimestamp(JSON.readTree(JSON.writeValueAsString(row.fields())));
    }

    private static JsonNode withoutTimestamp(final JsonNode row) {
        ObjectNode copy = (ObjectNode) row.deepCopy();
        copy.remove(FeedRow.TIMESTAMP);
        return copy;
    }

    private static boolean topicExists(final String bootstrap, final String topic) {
        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        try (Admin admin = Admin.create(props)) {
            Set<String> names = admin.listTopics().names().get(10, TimeUnit.SECONDS);
            return names.contains(topic);
        } catch (final Exception e) {
            throw new IllegalStateException("could not list topics", e);
        }
    }

    private static boolean reachedEnd(final KafkaConsumer<String, String> consumer,
            final Map<TopicPartition, Long> end) {
        for (final Map.Entry<TopicPartition, Long> entry : end.entrySet()) {
            if (consumer.position(entry.getKey(), Duration.ofSeconds(10)) < entry.getValue()) {
                return false;
            }
        }
        return true;
    }

    private static List<String> entities() {
        List<String> entities = new ArrayList<>(ReferenceEntities.ALL);
        entities.add(InstrumentStatusProjection.ENTITY);
        entities.add(KillSwitchProjection.ENTITY);
        entities.add(BookProjection.ENTITY);
        entities.add(TradeStatsProjection.ENTITY);
        return List.copyOf(entities);
    }
}
