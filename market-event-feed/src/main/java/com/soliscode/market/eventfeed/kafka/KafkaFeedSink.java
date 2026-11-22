/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.RetriableException;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.FeedStatus;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/// T-0197: the feed's Kafka output (ADR-037 §3). Maps [FeedSink] onto topics:
///
/// - [#upsert] / [#delete] → the entity's log-compacted state topic, keyed by the row key, with a
///   flat-JSON full row or a null-value tombstone;
/// - [#append] → the stream's retained event topic;
/// - [#clear] → a tombstone for every key currently live in the state topic (read back from the
///   topic, so it also covers rows published before a restart).
///
/// **Threading.** The feed thread only enqueues; a dedicated publisher thread creates topics (with
/// their cleanup policy) and hands records to an idempotent producer, so a slow or missing broker
/// never blocks the feed thread.
///
/// **Back-pressure and no loss (rule I-5).** [#canAccept] is `false` once `maxPending` operations
/// are queued or unacknowledged, which pauses the feed's source polling: during a broker outage the
/// feed stops reading and its lag grows, while the producer retries the records it holds until the
/// broker returns (the delivery timeout is effectively unbounded). [#commit] is `true` only when
/// every operation emitted so far is acknowledged, so the runtime never checkpoints past output the
/// broker has not stored. A non-retriable failure stops the sink ([#failure]); the checkpoint stays
/// where it was and a restarted feed re-emits.
///
/// The `feed-status` row is not queued: the latest one is held in a single slot and published when
/// the publisher gets to it, so status never adds to back-pressure and a status taken during an
/// outage (showing the lag) is delivered once the broker is back.
///
/// Thread safety: the [FeedSink] methods are called from the feed thread only; [#pending],
/// [#failure] and [#awaitDrained] are safe from any thread.
public final class KafkaFeedSink implements FeedSink, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaFeedSink.class);

    private static final Duration ADMIN_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CLEAR_POLL = Duration.ofMillis(200);
    private static final long RETRY_BACKOFF_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long IDLE_PARK_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final FeedTopics topics;
    private final KafkaFeedSettings settings;
    private final ObjectMapper json = JsonMapper.builder().build();
    private final ConcurrentLinkedQueue<Op> queue = new ConcurrentLinkedQueue<>();
    private final AtomicLong pending = new AtomicLong();
    private final AtomicReference<@Nullable FeedRow> statusSlot = new AtomicReference<>();
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Set<String> ensuredTopics = new HashSet<>();
    private final KafkaProducer<String, byte[]> producer;
    private final Admin admin;
    private final Thread publisher;
    private volatile boolean running = true;

    /// Creates the sink and starts its publisher thread.
    ///
    /// @param topicsArg the venue's topic names
    /// @param settingsArg broker address, topic layout and producer settings
    public KafkaFeedSink(final FeedTopics topicsArg, final KafkaFeedSettings settingsArg) {
        this.topics = topicsArg;
        this.settings = settingsArg;
        this.producer = new KafkaProducer<>(producerProperties(settingsArg));
        this.admin = Admin.create(adminProperties(settingsArg));
        this.publisher = new Thread(this::publish, "event-feed-kafka-publisher");
        this.publisher.setDaemon(true);
        this.publisher.start();
    }

    @Override
    public boolean canAccept() {
        return failure.get() == null && pending.get() < settings.maxPending();
    }

    @Override
    public void upsert(final String entity, final String key, final FeedRow row) {
        if (FEED_STATUS_ENTITY.equals(entity)) {
            statusSlot.set(row);
            return;
        }
        enqueue(new Send(topics.state(entity), key, encode(row), true));
    }

    @Override
    public void delete(final String entity, final String key) {
        enqueue(new Send(topics.state(entity), key, null, true));
    }

    @Override
    public void clear(final String entity) {
        enqueue(new Clear(topics.state(entity)));
    }

    @Override
    public void append(final String stream, final String key, final FeedRow record) {
        enqueue(new Send(topics.events(stream), key, encode(record), false));
    }

    @Override
    public boolean commit() {
        return failure.get() == null && pending.get() == 0L;
    }

    /// Operations queued or awaiting the broker's acknowledgement.
    ///
    /// @return the number of pending operations
    public long pending() {
        return pending.get();
    }

    /// The non-retriable failure that stopped the sink, if any.
    ///
    /// @return the failure, or empty while healthy
    public Optional<Throwable> failure() {
        return Optional.ofNullable(failure.get());
    }

    /// Waits until everything emitted is acknowledged, for a clean shutdown.
    ///
    /// @param timeout how long to wait
    /// @return `true` if the sink drained in time
    public boolean awaitDrained(final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!commit()) {
            if (failure.get() != null || System.nanoTime() > deadline) {
                return false;
            }
            LockSupport.parkNanos(IDLE_PARK_NANOS);
        }
        return true;
    }

    /// Stops the publisher and closes the producer, abandoning anything still unacknowledged (the
    /// checkpoint does not cover it, so a restarted feed re-emits it).
    @Override
    public void close() {
        running = false;
        publisher.interrupt();
        try {
            publisher.join(TimeUnit.SECONDS.toMillis(10));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        producer.close(Duration.ofSeconds(5));
        admin.close(Duration.ofSeconds(5));
    }

    // ------------------------------------------------------------------ feed thread

    private void enqueue(final Op op) {
        pending.incrementAndGet();
        queue.add(op);
    }

    private byte[] encode(final FeedRow row) {
        return json.writeValueAsBytes(row.fields());
    }

    // ------------------------------------------------------------------ publisher thread

    private void publish() {
        while (running) {
            if (failure.get() != null) {
                LockSupport.parkNanos(RETRY_BACKOFF_NANOS);
                continue;
            }
            Op op = queue.peek();
            if (op == null) {
                FeedRow status = statusSlot.getAndSet(null);
                if (status == null || !sendStatus(status)) {
                    LockSupport.parkNanos(IDLE_PARK_NANOS);
                }
                continue;
            }
            boolean done;
            try {
                done = op instanceof Send send ? send(send) : clear((Clear) op);
            } catch (final InterruptException e) {
                return; // close() interrupts a blocked send or flush
            } catch (final KafkaException | IllegalStateException e) {
                fail(e);
                continue;
            }
            if (done) {
                queue.poll();
                if (op instanceof Clear) {
                    pending.decrementAndGet();
                }
            } else {
                LockSupport.parkNanos(RETRY_BACKOFF_NANOS);
            }
        }
    }

    /// Hands one record to the producer; its acknowledgement settles the pending count. `false` if the
    /// producer turned it away before buffering it (topic metadata unavailable within `max.block.ms`,
    /// buffer exhausted): the caller retries it. The Kafka 4 producer reports that through the
    /// returned future and the callback, not by throwing, so it must not be taken as a failure.
    private boolean send(final Send send) {
        if (!ensureTopic(send.topic(), send.compacted())) {
            return false;
        }
        Attempt attempt = new Attempt();
        Future<RecordMetadata> result = producer.send(new ProducerRecord<>(send.topic(), send.key(), send.value()),
                (metadata, error) -> {
                    if (error == null) {
                        pending.decrementAndGet();
                    } else if (attempt.returned || !(error instanceof RetriableException)) {
                        // After buffering only a non-retriable error (or expiry) reaches the callback.
                        fail(error);
                    }
                });
        attempt.returned = true;
        if (rejectedBeforeBuffering(result)) {
            LOG.debug("broker unavailable for {}; retrying", send.topic());
            return false;
        }
        return true;
    }

    private boolean sendStatus(final FeedRow status) {
        String topic = topics.state(FEED_STATUS_ENTITY);
        try {
            if (!ensureTopic(topic, true)) {
                statusSlot.compareAndSet(null, status);
                return false;
            }
            Future<RecordMetadata> result = producer.send(
                    new ProducerRecord<>(topic, FeedStatus.ROW_KEY, encode(status)), (metadata, error) -> {
                        if (error != null && !(error instanceof RetriableException)) {
                            LOG.warn("feed-status not delivered: {}", error.toString());
                        }
                    });
            if (rejectedBeforeBuffering(result)) {
                statusSlot.compareAndSet(null, status);
                return false;
            }
            return true;
        } catch (final InterruptException e) {
            return false;
        }
    }

    /// Whether `send` completed at once with a retriable error, i.e. the record never entered the
    /// producer's buffer.
    private static boolean rejectedBeforeBuffering(final Future<RecordMetadata> result) {
        if (!result.isDone()) {
            return false;
        }
        try {
            result.get();
            return false;
        } catch (final ExecutionException e) {
            return e.getCause() instanceof RetriableException;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptException(e);
        }
    }

    /// Tombstones every key live in `topic`: flushes what is in flight so the log is current, reads
    /// the topic to its end, then deletes each key whose latest value is not already a tombstone.
    private boolean clear(final Clear clear) {
        if (!ensureTopic(clear.topic(), true)) {
            return false;
        }
        producer.flush();
        Set<String> live;
        try {
            live = liveKeys(clear.topic());
        } catch (final KafkaException e) {
            if (e instanceof RetriableException || e.getCause() instanceof RetriableException) {
                return false;
            }
            throw e;
        }
        for (final String key : live) {
            pending.incrementAndGet();
            if (!send(new Send(clear.topic(), key, null, true))) {
                pending.decrementAndGet();
                return false; // the whole clear is retried; repeated tombstones are harmless
            }
        }
        return true;
    }

    private Set<String> liveKeys(final String topic) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, settings.bootstrapServers());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        props.put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) ADMIN_TIMEOUT.toMillis());
        Map<String, Boolean> latest = new HashMap<>();
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(props)) {
            List<TopicPartition> partitions = new ArrayList<>();
            for (final PartitionInfo info : consumer.partitionsFor(topic, ADMIN_TIMEOUT)) {
                partitions.add(new TopicPartition(topic, info.partition()));
            }
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions, ADMIN_TIMEOUT);
            while (!reachedEnd(consumer, end)) {
                for (final ConsumerRecord<String, byte[]> record : consumer.poll(CLEAR_POLL)) {
                    if (record.key() != null) {
                        latest.put(record.key(), record.value() != null);
                    }
                }
            }
        }
        Set<String> live = new HashSet<>();
        latest.forEach((key, present) -> {
            if (present) {
                live.add(key);
            }
        });
        return live;
    }

    private static boolean reachedEnd(final KafkaConsumer<String, byte[]> consumer,
            final Map<TopicPartition, Long> end) {
        for (final Map.Entry<TopicPartition, Long> entry : end.entrySet()) {
            if (consumer.position(entry.getKey(), ADMIN_TIMEOUT) < entry.getValue()) {
                return false;
            }
        }
        return true;
    }

    /// Creates `topic` once, compacted for state and retained for events. `false` if the broker
    /// cannot be reached yet (the caller retries).
    private boolean ensureTopic(final String topic, final boolean compacted) {
        if (ensuredTopics.contains(topic)) {
            return true;
        }
        Map<String, String> configs = new HashMap<>();
        if (compacted) {
            configs.put(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT);
        } else {
            configs.put(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_DELETE);
            if (settings.eventRetentionMillis() > 0) {
                configs.put(TopicConfig.RETENTION_MS_CONFIG, Long.toString(settings.eventRetentionMillis()));
            }
        }
        NewTopic newTopic = new NewTopic(topic, settings.partitions(), settings.replicationFactor()).configs(configs);
        try {
            admin.createTopics(List.of(newTopic)).all().get(ADMIN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            LOG.info("created topic {} ({})", topic, compacted ? "compacted" : "retained");
        } catch (final ExecutionException e) {
            if (!(e.getCause() instanceof TopicExistsException)) {
                if (e.getCause() instanceof RetriableException) {
                    return false;
                }
                throw new IllegalStateException("could not create topic " + topic, e.getCause());
            }
        } catch (final TimeoutException e) {
            return false;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptException(e);
        }
        ensuredTopics.add(topic);
        return true;
    }

    private void fail(final Throwable error) {
        if (failure.compareAndSet(null, error)) {
            LOG.error("Kafka output failed; the feed stops advancing (restart re-emits from the checkpoint)",
                    error);
        }
    }

    private static Properties producerProperties(final KafkaFeedSettings settings) {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, settings.bootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
        props.put(ProducerConfig.RETRIES_CONFIG, Integer.MAX_VALUE);
        // Retry through an outage rather than expire records: the feed pauses instead (rule I-5).
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, Integer.MAX_VALUE);
        props.put(ProducerConfig.LINGER_MS_CONFIG, (int) settings.lingerMillis());
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, (int) settings.maxBlockMillis());
        props.put(ProducerConfig.RECONNECT_BACKOFF_MAX_MS_CONFIG, 1_000);
        props.putAll(settings.producerOverrides());
        return props;
    }

    private static Properties adminProperties(final KafkaFeedSettings settings) {
        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, settings.bootstrapServers());
        props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) ADMIN_TIMEOUT.toMillis());
        props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) ADMIN_TIMEOUT.toMillis());
        return props;
    }

    /// A queued operation.
    private sealed interface Op permits Send, Clear {
    }

    /// One record: a row, or a tombstone when `value` is null. A class, not a record: a record
    /// would compare its byte array by identity (ErrorProne's ArrayRecordComponent), and nothing
    /// here compares sends.
    private static final class Send implements Op {

        private final String topic;
        private final String key;
        private final byte @Nullable [] value;
        private final boolean compacted;

        Send(final String topicArg, final String keyArg, final byte @Nullable [] valueArg,
                final boolean compactedArg) {
            this.topic = topicArg;
            this.key = keyArg;
            this.value = valueArg;
            this.compacted = compactedArg;
        }

        String topic() {
            return topic;
        }

        String key() {
            return key;
        }

        byte @Nullable [] value() {
            return value;
        }

        boolean compacted() {
            return compacted;
        }
    }

    /// Tombstone every live key of a state topic.
    private record Clear(String topic) implements Op {
    }

    /// Whether `producer.send` has returned for one record: a callback before that is a rejection
    /// before buffering (handled by the caller when retriable).
    private static final class Attempt {
        private volatile boolean returned;
    }
}
