/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.FeedStatus;
import com.soliscode.market.eventfeed.SourceStatus;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.checkpoint.Checkpoint;
import com.soliscode.market.eventfeed.checkpoint.FileCheckpointStore;
import com.soliscode.market.eventfeed.kafka.EmbeddedKafkaBroker;
import com.soliscode.market.eventfeed.kafka.EventFeedProperties;
import com.soliscode.market.eventfeed.kafka.EventFeedService;
import com.soliscode.market.eventfeed.kafka.FeedTopics;
import com.soliscode.market.eventfeed.market.TradeStatsProjection;
import com.soliscode.market.eventfeed.state.InstrumentStatusProjection;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.PooledArtioClientSupport;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;
import tools.jackson.databind.JsonNode;

import static com.soliscode.market.systemtest.KafkaFeedTestSupport.STATE_ENTITIES;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.await;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.awaitRow;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.compactedState;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.readAll;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.referenceState;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0197: the market event feed's Kafka output (`market-event-feed`) against a live Topology B
/// venue and an embedded KRaft broker.
///
/// - **Broker outage.** The broker stops mid-stream while the venue keeps trading: the venue is
///   unaffected, the feed pauses (its sink stops accepting) and its source lag grows; when the
///   broker returns the feed resumes, and every state topic equals an uninterrupted in-memory
///   projection of the same logs — nothing lost.
/// - **Restart.** One feed runs uninterrupted, a second is stopped mid-stream and restarted from
///   its checkpoint (positions plus the projections' saved state): every state topic of the
///   restarted feed equals the uninterrupted feed's, including `trade-stats`, which counts the
///   trades from before the restart, and the restarted feed did not replay the logs.
@Tag("system")
class TopologyBKafkaFeedSystemTest {

    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final String AAPL = "1";

    @TempDir
    Path tempDir;

    /// This test's own directory: the suite runs test classes per-class, so `@TempDir` is shared.
    private Path work;

    private EmbeddedKafkaBroker broker;
    private ConfigurableApplicationContext venue;
    private ArtioFixTestClient orders;
    private final List<EventFeedService> feeds = new ArrayList<>();
    private int trades;

    @BeforeEach
    void freshState() throws Exception {
        work = Files.createTempDirectory(tempDir, "test");
        trades = 0;
        feeds.clear();
    }

    @AfterEach
    void stopAll() {
        for (final EventFeedService feed : feeds) {
            feed.close();
        }
        if (orders != null) {
            orders.stop();
        }
        if (venue != null) {
            venue.close();
        }
        if (broker != null) {
            broker.close();
        }
        feeds.clear();
        orders = null;
        venue = null;
        broker = null;
    }

    @Test
    @DisplayName("the feed pauses through a broker outage and resumes without loss")
    void theFeedPausesThroughABrokerOutageAndResumesWithoutLoss() throws Exception {
        VenuePaths paths = startVenueAndBroker("TBKAFKAO");
        FeedTopics topics = new FeedTopics("market", "OUTAGE");
        EventFeedService feed = startFeed(props("OUTAGE", paths, work.resolve("outage.checkpoint"), 2));

        shapeBook(95);
        trade(100);
        awaitRow(broker.bootstrapServers(), topics.state(TradeStatsProjection.ENTITY), AAPL,
                row -> row.get("tradeCount").asLong() == trades,
                () -> "status=" + feed.status() + " pending=" + feed.pending() + " problem=" + feed.problem());

        broker.stop();
        long outageStart = System.nanoTime();
        for (int i = 0; i < 6; i++) {
            trade(100 + i); // each order is acknowledged by the venue as usual
        }
        await("the feed to pause", () -> feed.status().map(s -> !s.sinkAccepting()).orElse(false));
        long lagWhenPaused = eventLogLag(feed);
        for (int i = 0; i < 6; i++) {
            trade(110 + i);
        }
        shapeBook(90);
        await("the feed's lag to grow while paused", () -> eventLogLag(feed) > lagWhenPaused);
        assertThat(feed.pending()).as("the output stays bounded while paused").isLessThanOrEqualTo(3L);
        assertThat(System.nanoTime() - outageStart).as("the venue kept its pace during the outage")
                .isLessThan(TimeUnit.SECONDS.toNanos(30));

        broker.start();
        await("the feed to catch up", () -> feed.status().map(s -> s.sinkAccepting() && caughtUp(s)).orElse(false),
                () -> "status=" + feed.status() + " pending=" + feed.pending() + " problem=" + feed.problem());

        Map<String, Map<String, JsonNode>> reference = referenceState(paths);
        assertThat(reference.get(TradeStatsProjection.ENTITY).get(AAPL).get("tradeCount").asLong()).isEqualTo(trades);
        assertThat(reference.get("book")).isNotEmpty();
        assertThat(reference.get(InstrumentStatusProjection.ENTITY)).isNotEmpty();
        await("every state topic to equal the uninterrupted projection", () -> STATE_ENTITIES.stream()
                .allMatch(e -> compactedState(broker.bootstrapServers(), topics.state(e)).equals(reference.get(e))));

        // The status taken during the outage reached the topic once the broker was back.
        List<ConsumerRecord<String, String>> statuses = readAll(broker.bootstrapServers(),
                topics.state(FeedSink.FEED_STATUS_ENTITY));
        assertThat(statuses).anyMatch(r -> r.value().contains("\"sinkAccepting\":false")
                && !r.value().contains("\"eventLogLag\":0,"));
    }

    @Test
    @DisplayName("a restarted feed resumes from its checkpoint and equals an uninterrupted run")
    void aRestartedFeedResumesFromItsCheckpointAndEqualsAnUninterruptedRun() throws Exception {
        VenuePaths paths = startVenueAndBroker("TBKAFKAR");
        FeedTopics uninterrupted = new FeedTopics("market", "UNINT");
        FeedTopics restarted = new FeedTopics("market", "RESTART");
        Path checkpoint = work.resolve("restart.checkpoint");
        startFeed(props("UNINT", paths, work.resolve("unint.checkpoint"), 10_000));
        EventFeedService first = startFeed(props("RESTART", paths, checkpoint, 10_000));

        shapeBook(95);
        trade(100);
        trade(101);
        awaitRow(broker.bootstrapServers(), restarted.state(TradeStatsProjection.ENTITY), AAPL,
                row -> row.get("tradeCount").asLong() == trades);
        int statusRowsBefore = readAll(broker.bootstrapServers(),
                restarted.state(InstrumentStatusProjection.ENTITY)).size();

        first.close();
        feeds.remove(first);
        Checkpoint saved = new FileCheckpointStore(checkpoint,
                List.of(paths.commandLogDir(), paths.eventLogDir(), paths.adminBroadcastDir())).load();
        assertThat(saved.positions()).isNotEmpty();
        assertThat(saved.states()).containsKeys("trade-stats", "book", "instrument-status");

        trade(102);          // while the feed is down
        shapeBook(93);
        startFeed(props("RESTART", paths, checkpoint, 10_000));
        trade(103);          // after the restart
        trade(104);

        for (final FeedTopics topics : List.of(uninterrupted, restarted)) {
            awaitRow(broker.bootstrapServers(), topics.state(TradeStatsProjection.ENTITY), AAPL,
                    row -> row.get("tradeCount").asLong() == trades);
        }
        await("every state topic of the restarted feed to equal the uninterrupted feed's", () -> STATE_ENTITIES
                .stream().allMatch(e -> compactedState(broker.bootstrapServers(), restarted.state(e))
                        .equals(compactedState(broker.bootstrapServers(), uninterrupted.state(e)))));
        assertThat(compactedState(broker.bootstrapServers(), restarted.state(TradeStatsProjection.ENTITY))
                .get(AAPL).get("volume").asLong()).as("volume includes the trades before the restart")
                .isEqualTo(5L * trades);
        assertThat(readAll(broker.bootstrapServers(), restarted.state(InstrumentStatusProjection.ENTITY)))
                .as("resumed from the checkpoint: the logs were not replayed").hasSize(statusRowsBefore);
    }

    // ------------------------------------------------------------------

    private VenuePaths startVenueAndBroker(final String targetCompId) throws Exception {
        broker = EmbeddedKafkaBroker.start(work.resolve("broker"));
        Path root = work.resolve("venue");
        Path adminBroadcast = root.resolve("admin-broadcast");
        venue = KafkaFeedTestSupport.startVenue(root, adminBroadcast);
        venue.getBean(MarketStateManager.class).open();
        String aeron = venue.getBean(MediaDriver.class).aeronDirectoryName();
        int oePort = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
        orders = PooledArtioClientSupport.startOeClient("localhost", oePort, "ARTIOKFPOOLOE", targetCompId, aeron,
                OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, venue);
        return new VenuePaths(root.resolve("commands"), root.resolve("events"), adminBroadcast);
    }

    private EventFeedService startFeed(final EventFeedProperties props) {
        EventFeedService feed = new EventFeedService(props);
        feeds.add(feed);
        feed.start();
        return feed;
    }

    private EventFeedProperties props(final String venueId, final VenuePaths paths, final Path checkpoint,
            final long maxPending) throws Exception {
        Files.createDirectories(checkpoint.getParent());
        return new EventFeedProperties(venueId, "market", broker.bootstrapServers(),
                paths.commandLogDir().toString(), paths.eventLogDir().toString(),
                paths.adminBroadcastDir().toString(), null, checkpoint.toString(), null, null, 2_000L, "SBE",
                0, (short) 0, 0L, 5L, 2_000L, maxPending, 100L, 100L, Map.of());
    }

    /// Rests a bid below `mid` and an ask far above every trade price.
    private void shapeBook(final long mid) {
        rest('1', mid - 1, 3);
        rest('2', mid + 50, 4);
    }

    /// One trade of 5 at `price`: a resting buy, then a sell that fills it.
    private void trade(final long price) {
        rest('1', price, 5);
        String sell = send('2', price, 5);
        while (orders.awaitExecReportWithType(sell, 'F', KafkaFeedTestSupport.TIMEOUT)
                .getDouble(FixTags.LEAVES_QTY) > 0) {
            // read every fill
        }
        trades++;
    }

    private void rest(final char side, final long price, final long qty) {
        String id = send(side, price, qty);
        orders.awaitExecReportWithType(id, '0', KafkaFeedTestSupport.TIMEOUT);
    }

    private String send(final char side, final long price, final long qty) {
        String id = UUID.randomUUID().toString().substring(0, 8);
        orders.send(ArtioNewOrderSingleBuilder.create().clOrdId(id).symbol("AAPL").side(side).orderType('2')
                .quantity(Long.toString(qty)).price(Long.toString(price)).build(), id);
        return id;
    }

    private static long eventLogLag(final EventFeedService feed) {
        return feed.status().flatMap(s -> s.sources().stream().filter(src -> src.name().equals("event-log"))
                .findFirst()).map(SourceStatus::lag).orElse(0L);
    }

    private static boolean caughtUp(final FeedStatus status) {
        return status.sources().stream().allMatch(s -> !s.open() || s.lag() == 0L);
    }
}
