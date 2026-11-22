/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.PriceScale;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.market.BookProjection;
import com.soliscode.market.eventfeed.market.TradeStatsProjection;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.venue.VenueFeed;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.PooledArtioClientSupport;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0191 comparison test: the market event feed's `book` row agrees with the venue's FIX market-data
/// snapshot, and `trade-stats` follows the trades.
///
/// A standalone Topology B venue (persistence on) runs with the feed over its logs. Orders rest on
/// several levels of both sides of AAPL; once a FIX full-refresh snapshot (35=W) shows the book, the
/// feed's `book` row must hold the same levels, prices (decimal strings since ADR 046, as the FIX
/// snapshot shows them) and quantities, best first. Then a crossing order trades and the
/// `trade-stats` row must show it.
@Tag("system")
class TopologyBMarketFeedSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final int AAPL = 1;
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    @TempDir
    Path work;

    private ConfigurableApplicationContext venue;
    private FeedRuntime feed;
    private Thread feedThread;
    private ArtioFixTestClient orders;
    private ArtioMarketDataTestClient marketData;

    @AfterEach
    void stopAll() throws InterruptedException {
        if (orders != null) {
            orders.stop();
        }
        if (marketData != null) {
            marketData.stop();
        }
        if (feed != null) {
            feed.stop();
            feedThread.join(TimeUnit.SECONDS.toMillis(10));
        }
        if (venue != null) {
            venue.close();
        }
    }

    @Test
    @DisplayName("the book row agrees with the fix snapshot and trade stats follow the trades")
    void theBookRowAgreesWithTheFixSnapshotAndTradeStatsFollowTheTrades() throws Exception {
        Path root = work.resolve("venue");
        venue = startVenue(root);
        venue.getBean(MarketStateManager.class).open();
        String aeron = venue.getBean(MediaDriver.class).aeronDirectoryName();
        int oePort = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
        int mdPort = venue.getEnvironment().getRequiredProperty("market.market-data.port", Integer.class);
        orders = PooledArtioClientSupport.startOeClient("localhost", oePort, "ARTIOMFPOOLOE", "TBMARKET", aeron,
                OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, venue);
        marketData = PooledArtioClientSupport.startMdClient("localhost", mdPort, "ARTIOMFPOOLMD", "TBMARKET", aeron,
                venue);
        InMemoryFeedSink sink = startFeed(root);

        rest('1', 99, 10);
        rest('1', 99, 5);   // same level: 15
        rest('1', 98, 7);
        rest('1', 97, 3);
        rest('2', 101, 4);
        rest('2', 102, 6);

        marketData.subscribe("AAPL");
        FixView snapshot = marketData.awaitSnapshotWith("AAPL", 3, 2, TIMEOUT);
        List<long[]> bids = levels(snapshot, '0');
        List<long[]> asks = levels(snapshot, '1');
        assertThat(bids).as("FIX snapshot bids").hasSize(3);
        Map<String, Object> book = awaitRow(sink, BookProjection.ENTITY,
                row -> Long.valueOf(3L).equals(row.get("bidLevels")) && Long.valueOf(2L).equals(row.get("askLevels")));
        for (int i = 0; i < bids.size(); i++) {
            assertThat(book).as("bid level %d", i + 1)
                    .containsEntry("bid" + (i + 1) + "Px", PriceScale.format(bids.get(i)[0]))
                    .containsEntry("bid" + (i + 1) + "Qty", bids.get(i)[1]);
        }
        for (int i = 0; i < asks.size(); i++) {
            assertThat(book).as("ask level %d", i + 1)
                    .containsEntry("ask" + (i + 1) + "Px", PriceScale.format(asks.get(i)[0]))
                    .containsEntry("ask" + (i + 1) + "Qty", asks.get(i)[1]);
        }
        assertThat(book).containsEntry("bid1Px", "99").containsEntry("bid1Qty", 15L)
                .containsEntry("ask1Px", "101");

        // A sell of 12 at 99 trades 10 then 2 against the two resting orders at 99.
        String sell = send('2', 99, 12);
        while (orders.awaitExecReportWithType(sell, 'F', TIMEOUT).getDouble(FixTags.LEAVES_QTY) > 0) {
            // read both fills
        }
        Map<String, Object> stats = awaitRow(sink, TradeStatsProjection.ENTITY,
                row -> Long.valueOf(2L).equals(row.get("tradeCount")));
        assertThat(stats).containsEntry("volume", 12L).containsEntry("lastPx", "99")
                .containsEntry("lastQty", 2L).containsEntry("vwap", "99");
        Map<String, Object> after = awaitRow(sink, BookProjection.ENTITY,
                row -> Long.valueOf(3L).equals(row.get("bid1Qty")));
        assertThat(after).containsEntry("bid1Px", "99").containsEntry("bidLevels", 3L);
    }

    // ------------------------------------------------------------------

    private void rest(final char side, final long price, final long qty) {
        String id = send(side, price, qty);
        orders.awaitExecReportWithType(id, '0', TIMEOUT);
    }

    private String send(final char side, final long price, final long qty) {
        String id = UUID.randomUUID().toString().substring(0, 8);
        orders.send(ArtioNewOrderSingleBuilder.create().clOrdId(id).symbol("AAPL").side(side).orderType('2')
                .quantity(Long.toString(qty)).price(Long.toString(price)).build(), id);
        return id;
    }

    /// The (price, size) entries of one side of a 35=W, in message order (best first); the price at
    /// the venue's scale ([PriceScale]).
    private static List<long[]> levels(final FixView snapshot, final char entryType) {
        String[] fields = new String(((ArtioFixView) snapshot).bytes(), StandardCharsets.US_ASCII).split("\u0001");
        List<long[]> levels = new ArrayList<>();
        char type = 0;
        long price = 0;
        for (final String field : fields) {
            int eq = field.indexOf('=');
            if (eq < 0) {
                continue;
            }
            int tag = Integer.parseInt(field.substring(0, eq));
            String value = field.substring(eq + 1);
            if (tag == FixTags.MD_ENTRY_TYPE) {
                type = value.charAt(0);
            } else if (tag == FixTags.MD_ENTRY_PX) {
                price = PriceScale.parse(value);
            } else if (tag == FixTags.MD_ENTRY_SIZE && type == entryType) {
                levels.add(new long[] {price, (long) Double.parseDouble(value)});
            }
        }
        return levels;
    }

    private static Map<String, Object> awaitRow(final InMemoryFeedSink sink, final String entity,
            final java.util.function.Predicate<Map<String, Object>> condition) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        Map<String, Object> last = Map.of();
        while (System.nanoTime() < deadline) {
            Optional<FeedRow> row = sink.row(entity, Integer.toString(AAPL));
            if (row.isPresent()) {
                last = row.get().fields();
                if (condition.test(last)) {
                    return last;
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        throw new AssertionError("No " + entity + " row matching the expectation; last seen: " + last);
    }

    private InMemoryFeedSink startFeed(final Path root) {
        InMemoryFeedSink sink = new InMemoryFeedSink();
        feed = VenueFeed.builder(
                        new VenuePaths(root.resolve("commands"), root.resolve("events"),
                                root.resolve("admin-broadcast")),
                        VenueProjections.standard(null, System::currentTimeMillis))
                .sink(sink)
                .statusIntervalMillis(100L)
                .idleParkNanos(TimeUnit.MILLISECONDS.toNanos(1))
                .build();
        feedThread = new Thread(feed::run, "t0191-feed");
        feedThread.start();
        return sink;
    }

    private static ConfigurableApplicationContext startVenue(final Path root) throws Exception {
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
                        "--market.admin.broadcast.log-path=" + root.resolve("admin-broadcast"),
                        "--market.transport.type=SOCKET",
                        "--market.metrics.enabled=false");
    }
}
