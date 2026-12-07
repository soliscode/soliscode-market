/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.api.Codec;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.FeedStatus;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.checkpoint.FileCheckpointStore;
import com.soliscode.market.eventfeed.cluster.ClusterOutput;
import com.soliscode.market.eventfeed.reference.AdminRestSnapshotSource;
import com.soliscode.market.eventfeed.reference.AdminSnapshotSource;
import com.soliscode.market.eventfeed.source.VenueSources;
import com.soliscode.market.eventfeed.venue.VenueFeed;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.text.TextCodec;

import io.aeron.driver.MediaDriver;

/// T-0197: runs one venue's feed ([FeedRuntime] over [VenueFeed]) into a [KafkaFeedSink] on a
/// dedicated thread.
///
/// On [#close] the thread finishes its cycle, waits (bounded) for the sink to drain so the final
/// checkpoint covers everything published, closes the runtime (a last commit and checkpoint), and
/// closes the sink.
///
/// Thread safety: [#start] and [#close] from one controlling thread; the accessors from any thread.
public final class EventFeedService implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(EventFeedService.class);

    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(10);
    private static final long IDLE_PARK_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final FeedRuntime runtime;
    private final KafkaFeedSink sink;
    /// T-0524: the embedded media driver of a feed that reads a matching cluster, or `null`.
    private final @Nullable MediaDriver driver;
    private final Thread thread;
    private volatile boolean running;
    private volatile @Nullable Throwable crash;

    /// Builds the feed from its settings; nothing runs until [#start].
    ///
    /// @param props the `market.event-feed.*` settings
    public EventFeedService(final EventFeedProperties props) {
        this(props, new StandardEnvironment());
    }

    /// Builds the feed from its settings; nothing runs until [#start]. T-0524 (ADR 063, section 4): with
    /// `market.event-feed.cluster.ingress-endpoints` set, the feed reads a matching cluster's output
    /// ([ClusterFeedSettings]); else Topology B's queues.
    ///
    /// @param props the `market.event-feed.*` settings
    /// @param environment the settings, for the cluster's
    public EventFeedService(final EventFeedProperties props, final Environment environment) {
        this.sink = new KafkaFeedSink(new FeedTopics(props.topicPrefix(), props.venueId()), settings(props));
        if (ClusterFeedSettings.reads(environment)) {
            MediaDriver embedded = ClusterFeedSettings.launchDriver(environment);
            this.driver = embedded;
            this.runtime = clusterRuntime(props, environment, embedded.aeronDirectoryName());
        } else {
            this.driver = null;
            this.runtime = queueRuntime(props);
        }
        this.thread = new Thread(this::loop, "event-feed");
    }

    /// The feed over a matching cluster's output: the shards' events and books, and the admin broadcast and the RFQ
    /// journal where their paths are set.
    private FeedRuntime clusterRuntime(final EventFeedProperties props, final Environment environment,
            final String aeronDirectory) {
        ClusterOutput output = new ClusterOutput(ClusterFeedSettings.follower(environment, aeronDirectory),
                OutputFollower.ForkList.parse(environment.getProperty("market.output.resume-after-fork", "")));
        VenueProjections projections = VenueProjections.standardForOutput(adminSnapshots(props),
                System::currentTimeMillis, output);
        FeedRuntime.Builder builder = FeedRuntime.builder();
        List<Path> venueDirs = new ArrayList<>();
        String admin = props.adminBroadcastPath();
        if (admin != null && !admin.isBlank()) {
            builder.source(VenueSources.adminBroadcast(Path.of(admin)), projections.adminBroadcast());
            venueDirs.add(Path.of(admin));
        }
        builder.source(output.events(), projections.eventLog());
        String rfq = props.rfqEventLogPath();
        if (rfq != null && !rfq.isBlank()) {
            builder.source(VenueSources.rfqEvents(Path.of(rfq)), projections.rfqEvents());
            venueDirs.add(Path.of(rfq));
        }
        return builder.source(output.books(), projections.bookChanged())
                .stateful(projections.stateful())
                .stateful(List.of(output))
                .sink(sink)
                .checkpointStore(new FileCheckpointStore(required(props.checkpointFile(), "checkpoint-file"),
                        venueDirs))
                .checkpointIntervalMillis(props.checkpointIntervalMillis())
                .statusIntervalMillis(props.statusIntervalMillis())
                .build();
    }

    /// The feed over Topology B's queues.
    private FeedRuntime queueRuntime(final EventFeedProperties props) {
        Path eventLog = required(props.eventLogPath(), "event-log-path");
        String rfqEventLog = props.rfqEventLogPath();
        VenuePaths paths = new VenuePaths(required(props.commandLogPath(), "command-log-path"), eventLog,
                required(props.adminBroadcastPath(), "admin-broadcast-path"),
                rfqEventLog == null || rfqEventLog.isBlank()
                        ? VenuePaths.defaultRfqEventLogDir(eventLog) : Path.of(rfqEventLog));
        return VenueFeed.builder(paths,
                        VenueProjections.standard(adminSnapshots(props), codec(props.codec()),
                                System::currentTimeMillis))
                .sink(sink)
                .checkpointStore(new FileCheckpointStore(required(props.checkpointFile(), "checkpoint-file"),
                        paths.all()))
                .checkpointIntervalMillis(props.checkpointIntervalMillis())
                .statusIntervalMillis(props.statusIntervalMillis())
                .build();
    }

    /// Starts the feed thread.
    public void start() {
        running = true;
        thread.start();
        LOG.info("market event feed started");
    }

    /// Stops the feed thread and waits for it to close the runtime and the sink.
    @Override
    public void close() {
        running = false;
        try {
            thread.join(TimeUnit.SECONDS.toMillis(30));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /// Whether the feed thread is running and the sink healthy.
    ///
    /// @return `true` while the feed advances normally
    public boolean healthy() {
        return thread.isAlive() && crash == null && sink.failure().isEmpty();
    }

    /// Why the feed is unhealthy, if it is.
    ///
    /// @return the feed thread's crash or the sink's failure
    public Optional<Throwable> problem() {
        Throwable failed = crash;
        return failed != null ? Optional.of(failed) : sink.failure();
    }

    /// The latest published status (the `feed-status` row's content).
    ///
    /// @return the status, or empty before the first one
    public Optional<FeedStatus> status() {
        return Optional.ofNullable(runtime.latestStatus());
    }

    /// The sink's queued and unacknowledged operations.
    ///
    /// @return the pending count
    public long pending() {
        return sink.pending();
    }

    private void loop() {
        try {
            while (running) {
                if (runtime.doWork() == 0) {
                    LockSupport.parkNanos(IDLE_PARK_NANOS);
                }
            }
            if (!sink.awaitDrained(DRAIN_TIMEOUT)) {
                LOG.warn("Kafka output did not drain within {}; unacknowledged output is re-emitted on restart",
                        DRAIN_TIMEOUT);
            }
        } catch (final RuntimeException e) {
            crash = e;
            LOG.error("market event feed stopped with an error", e);
        } finally {
            try {
                runtime.close();
            } finally {
                sink.close();
                MediaDriver embedded = driver;
                if (embedded != null) {
                    embedded.close();
                }
            }
        }
    }

    private static Path required(final @Nullable String value, final String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("market.event-feed." + name + " is required");
        }
        return Path.of(value);
    }

    private static KafkaFeedSettings settings(final EventFeedProperties props) {
        Map<String, String> producer = props.producer();
        return new KafkaFeedSettings(props.bootstrapServers(),
                props.partitions() > 0 ? Optional.of(props.partitions()) : Optional.empty(),
                props.replicationFactor() > 0 ? Optional.of(props.replicationFactor()) : Optional.empty(),
                props.eventRetentionMillis(), props.lingerMillis(), props.maxBlockMillis(), props.maxPending(),
                producer == null ? Map.of() : producer);
    }

    private static @Nullable AdminSnapshotSource adminSnapshots(final EventFeedProperties props) {
        String url = props.adminRestUrl();
        if (url == null || url.isBlank()) {
            return null;
        }
        return new AdminRestSnapshotSource(url, props.adminApiKey(), Duration.ofMillis(props.adminRestTimeoutMillis()));
    }

    private static Codec<MatchingCommand, MatchingEvent> codec(final String type) {
        return switch (type.toUpperCase(Locale.ROOT)) {
            case "SBE" -> new SbeCodec();
            case "TEXT" -> new TextCodec();
            default -> throw new IllegalArgumentException("market.event-feed.codec must be SBE or TEXT: " + type);
        };
    }
}
