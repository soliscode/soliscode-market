/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.plugin.kafka.KafkaConsumerPlugin;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// T-0197 — the Kafka output's topic and record contract (ADR-037 §3), checked against an embedded
/// broker and consumed with the real WebUI `KafkaConsumerPlugin`, as the production admin UI does.
class KafkaFeedSinkTest {

    @TempDir
    static Path brokerDir;

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static EmbeddedKafkaBroker broker;

    private final String venue = "V" + UUID.randomUUID().toString().substring(0, 8);
    private final FeedTopics topics = new FeedTopics("market", venue);
    private final List<AutoCloseable> closeables = new ArrayList<>();
    private KafkaFeedSink sink;

    @BeforeAll
    static void startBroker() {
        broker = EmbeddedKafkaBroker.start(brokerDir);
    }

    @AfterAll
    static void stopBroker() {
        broker.close();
    }

    @AfterEach
    void closeAll() throws Exception {
        Collections.reverse(closeables);
        for (final AutoCloseable closeable : closeables) {
            closeable.close();
        }
        if (sink != null) {
            sink.close();
        }
    }

    @Test
    @DisplayName("rows go to the named topics as flat json full rows with tombstone deletes")
    void rowsGoToTheNamedTopicsAsFlatJsonFullRowsWithTombstoneDeletes() throws Exception {
        sink = new KafkaFeedSink(topics, KafkaFeedSettings.defaults(broker.bootstrapServers()));

        sink.upsert("instruments", "1", instrument(1, "AAPL", 10));
        sink.upsert("instruments", "2", instrument(2, "MSFT", 11));
        sink.upsert("instruments", "1", instrument(1, "AAPL", 12));
        sink.delete("instruments", "2");
        sink.append("trades", "1", FeedRow.builder(1, 44L, 1_000L).string("instrumentId", "1").int64("qty", 5)
                .float64("px", 101.25).bool("aggressorBuy", true).build());
        assertThat(sink.awaitDrained(TIMEOUT)).isTrue();
        assertThat(sink.commit()).isTrue();

        assertThat(cleanupPolicy(topics.state("instruments"))).isEqualTo(TopicConfig.CLEANUP_POLICY_COMPACT);
        assertThat(cleanupPolicy(topics.events("trades"))).isEqualTo(TopicConfig.CLEANUP_POLICY_DELETE);
        assertThat(topicConfig(topics.events("trades"), TopicConfig.RETENTION_MS_CONFIG))
                .as("event topics keep 30 days (ADR-037 open question 4)").isEqualTo("2592000000");
        assertThat(topics.state("instruments")).isEqualTo("market." + venue + ".state.instruments");
        assertThat(topics.events("trades")).isEqualTo("market." + venue + ".events.trades");

        List<ConsumerRecord<String, String>> state = readAll(topics.state("instruments"), 4);
        assertThat(state).extracting(ConsumerRecord::key).containsExactly("1", "2", "1", "2");
        assertThat(state.get(3).value()).as("delete is a tombstone").isNull();
        JsonNode row = JsonMapper.builder().build().readTree(state.get(2).value());
        assertThat(row.isObject()).isTrue();
        row.properties().forEach(field -> assertThat(field.getValue().isValueNode())
                .as("field %s is flat", field.getKey()).isTrue());
        assertThat(row.get(FeedRow.VERSION).asLong()).isEqualTo(1L);
        assertThat(row.get(FeedRow.SOURCE_SEQ).asLong()).isEqualTo(12L);
        assertThat(row.get(FeedRow.TIMESTAMP).asLong()).isEqualTo(1_000L);
        assertThat(row.get("symbol").asString()).isEqualTo("AAPL");

        List<ConsumerRecord<String, String>> trades = readAll(topics.events("trades"), 1);
        JsonNode trade = JsonMapper.builder().build().readTree(trades.get(0).value());
        assertThat(trade.get("px").asDouble()).isEqualTo(101.25);
        assertThat(trade.get("aggressorBuy").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("the web ui kafka consumer plugin replays the state topic from earliest to the current state")
    void theWebUiKafkaConsumerPluginReplaysTheStateTopicFromEarliestToTheCurrentState() {
        sink = new KafkaFeedSink(topics, KafkaFeedSettings.defaults(broker.bootstrapServers()));
        sink.upsert("instruments", "1", instrument(1, "AAPL", 10));
        sink.upsert("instruments", "2", instrument(2, "MSFT", 11));
        sink.upsert("instruments", "3", instrument(3, "IBM", 12));
        sink.upsert("instruments", "1", instrument(1, "AAPL", 13));
        sink.delete("instruments", "2");
        sink.upsert("instruments", "4", instrument(4, "ORCL", 14));
        assertThat(sink.awaitDrained(TIMEOUT)).isTrue();

        ViewListener view = subscribe(topics.state("instruments"));

        await(() -> view.rows().containsKey(RecordKey.of("4")));
        assertThat(view.rows().keySet()).containsExactlyInAnyOrder(RecordKey.of("1"), RecordKey.of("3"),
                RecordKey.of("4"));
        FieldMap aapl = view.rows().get(RecordKey.of("1"));
        assertThat(aapl.getString("instrumentId")).as("rows carry their key column").isEqualTo("1");
        assertThat(aapl.getString("symbol")).isEqualTo("AAPL");
        assertThat(aapl.getLong(FeedRow.SOURCE_SEQ)).isEqualTo(13L);
        assertThat(view.deletes()).contains("2");

        // Live: a later upsert and delete reach the subscribed view.
        sink.upsert("instruments", "3", instrument(3, "IBM", 15));
        sink.delete("instruments", "4");
        await(() -> !view.rows().containsKey(RecordKey.of("4"))
                && Long.valueOf(15L).equals(view.rows().get(RecordKey.of("3")).getLong(FeedRow.SOURCE_SEQ)));
    }

    @Test
    @DisplayName("clear tombstones every live key including rows from an earlier sink")
    void clearTombstonesEveryLiveKeyIncludingRowsFromAnEarlierSink() {
        KafkaFeedSink earlier = new KafkaFeedSink(topics, KafkaFeedSettings.defaults(broker.bootstrapServers()));
        earlier.upsert("config", "a", config("a", 1));
        earlier.upsert("config", "b", config("b", 2));
        earlier.delete("config", "b");
        assertThat(earlier.awaitDrained(TIMEOUT)).isTrue();
        earlier.close();

        sink = new KafkaFeedSink(topics, KafkaFeedSettings.defaults(broker.bootstrapServers()));
        sink.upsert("config", "c", config("c", 3));
        sink.clear("config");
        sink.upsert("config", "d", config("d", 4));
        assertThat(sink.awaitDrained(TIMEOUT)).isTrue();

        ViewListener view = subscribe(topics.state("config"));
        await(() -> view.rows().containsKey(RecordKey.of("d")));
        assertThat(view.rows().keySet()).containsExactly(RecordKey.of("d"));
        assertThat(view.deletes()).contains("a", "c");
    }

    /// A clear asked for while the broker is down waits, whether its topic is known to the sink (the
    /// live keys cannot be read) or not (the topic cannot be checked), and is done once it returns.
    @Test
    @Tag("integration")
    @DisplayName("a clear while the broker is down waits for it and then tombstones the live keys")
    void aClearWhileTheBrokerIsDownWaitsForItAndThenTombstonesTheLiveKeys() {
        sink = new KafkaFeedSink(topics, KafkaFeedSettings.defaults(broker.bootstrapServers()));
        sink.upsert("config", "a", config("a", 1));
        assertThat(sink.awaitDrained(TIMEOUT)).isTrue();
        KafkaFeedSink fresh;
        broker.stop();
        try {
            sink.clear("config");
            fresh = new KafkaFeedSink(topics, KafkaFeedSettings.defaults(broker.bootstrapServers()));
            closeables.add(fresh);
            fresh.clear("config");
            assertThat(sink.awaitDrained(Duration.ofSeconds(7))).as("held while the broker is down").isFalse();
            assertThat(fresh.awaitDrained(Duration.ofMillis(1))).isFalse();
        } finally {
            broker.start();
        }
        assertThat(sink.awaitDrained(TIMEOUT)).isTrue();
        assertThat(fresh.awaitDrained(TIMEOUT)).isTrue();
        assertThat(sink.failure()).isEmpty();
        assertThat(fresh.failure()).isEmpty();

        ViewListener view = subscribe(topics.state("config"));
        await(() -> view.deletes().contains("a"));
        assertThat(view.rows()).isEmpty();
    }

    @Test
    @DisplayName("feed status is published from its slot without holding up the commit")
    void feedStatusIsPublishedFromItsSlotWithoutHoldingUpTheCommit() {
        sink = new KafkaFeedSink(topics, KafkaFeedSettings.defaults(broker.bootstrapServers()));
        for (int i = 1; i <= 3; i++) {
            sink.upsert(FeedSink.FEED_STATUS_ENTITY, "feed", FeedRow.builder(1, i, i).string("feed", "feed").build());
        }
        assertThat(sink.commit()).as("status rows are not durable output").isTrue();

        ViewListener view = subscribe(topics.state(FeedSink.FEED_STATUS_ENTITY));
        await(() -> view.rows().containsKey(RecordKey.of("feed"))
                && Long.valueOf(3L).equals(view.rows().get(RecordKey.of("feed")).getLong(FeedRow.SOURCE_SEQ)));
    }

    @Test
    @DisplayName("a send turned away for missing metadata is retried not taken as a failure")
    void aSendTurnedAwayForMissingMetadataIsRetriedNotTakenAsAFailure() {
        // max.block.ms = 1: sends to brand-new topics are rejected before buffering (the Kafka 4
        // producer reports that through the callback, not by throwing), until metadata arrives.
        KafkaFeedSettings defaults = KafkaFeedSettings.defaults(broker.bootstrapServers());
        sink = new KafkaFeedSink(topics, new KafkaFeedSettings(defaults.bootstrapServers(), defaults.partitions(),
                defaults.replicationFactor(), 0L, 0L, 1L, 10_000L, Map.of()));
        for (int i = 0; i < 25; i++) {
            sink.upsert("t" + (i % 5), "k" + i, FeedRow.builder(1, i, i).string("k", "k" + i).build());
        }

        assertThat(sink.awaitDrained(TIMEOUT)).isTrue();
        assertThat(sink.failure()).isEmpty();
        for (int t = 0; t < 5; t++) {
            assertThat(readAll(topics.state("t" + t), 5)).hasSize(5);
        }
    }

    @Test
    @DisplayName("the feed pauses when too much is pending")
    void theFeedPausesWhenTooMuchIsPending() {
        broker.stop();
        try {
            sink = new KafkaFeedSink(topics, KafkaFeedSettings.defaults(broker.bootstrapServers()).withMaxPending(3));
            for (int i = 0; i < 3; i++) {
                assertThat(sink.canAccept()).isTrue();
                sink.upsert("book", Integer.toString(i), FeedRow.builder(1, i, i).string("instrumentId", "x").build());
            }
            assertThat(sink.canAccept()).as("3 unacknowledged operations: pause").isFalse();
            assertThat(sink.commit()).isFalse();
        } finally {
            broker.start();
        }
        assertThat(sink.awaitDrained(TIMEOUT)).as("the broker's return releases everything").isTrue();
        assertThat(sink.canAccept()).isTrue();
        assertThat(readAll(topics.state("book"), 3)).extracting(ConsumerRecord::key).containsExactly("0", "1", "2");
    }

    // ------------------------------------------------------------------

    private static FeedRow instrument(final int id, final String symbol, final long srcSeq) {
        return FeedRow.builder(1, srcSeq, 1_000L).string("instrumentId", Integer.toString(id))
                .string("symbol", symbol).int64("tickSize", 1).build();
    }

    private static FeedRow config(final String key, final long srcSeq) {
        return FeedRow.builder(1, srcSeq, 1_000L).string("key", key).string("value", key + srcSeq).build();
    }

    private ViewListener subscribe(final String topic) {
        VirtualThreadScheduler scheduler = new VirtualThreadScheduler();
        closeables.add(scheduler);
        KafkaConsumerPlugin plugin = new KafkaConsumerPlugin();
        plugin.init(new SimplePluginContext("kafka", Map.of("bootstrapServers", broker.bootstrapServers(),
                "groupId", "t0197-" + UUID.randomUUID(), "autoOffsetReset", "earliest"), scheduler));
        plugin.start();
        closeables.add(plugin::stop);
        ViewListener listener = new ViewListener();
        TableSpec table = new TableSpec("t", List.of("id"),
                TableSchema.of(TableSchema.column("id", FieldType.STRING)), Map.of("topic", topic));
        Subscription subscription = plugin.subscribe(table, listener);
        closeables.add(subscription::close);
        return listener;
    }

    private static String cleanupPolicy(final String topic) throws Exception {
        return topicConfig(topic, TopicConfig.CLEANUP_POLICY_CONFIG);
    }

    private static String topicConfig(final String topic, final String key) throws Exception {
        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.bootstrapServers());
        try (Admin admin = Admin.create(props)) {
            ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
            Config config = admin.describeConfigs(List.of(resource)).all().get(10, TimeUnit.SECONDS).get(resource);
            return config.get(key).value();
        }
    }

    private static List<ConsumerRecord<String, String>> readAll(final String topic, final int expected) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.bootstrapServers());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            TopicPartition partition = new TopicPartition(topic, 0);
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (records.size() < expected && System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
        }
        assertThat(records).as("records on %s", topic).hasSize(expected);
        return records;
    }

    private static void await(final BooleanSupplier condition) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("condition not met within " + TIMEOUT);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    /// Applies deliveries to a view, as a WebUI table would.
    private static final class ViewListener implements SubscriptionListener {

        private final Map<RecordKey, FieldMap> rows = new ConcurrentHashMap<>();
        private final List<String> deletes = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            rows.put(key, fields);
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap patch) {
            rows.merge(key, patch, FieldMap::merge);
        }

        @Override
        public void onDelete(final RecordKey key) {
            rows.remove(key);
            deletes.add(key.value());
        }

        @Override
        public void onClear() {
            rows.clear();
        }

        Map<RecordKey, FieldMap> rows() {
            return rows;
        }

        List<String> deletes() {
            synchronized (deletes) {
                return List.copyOf(deletes);
            }
        }
    }
}
