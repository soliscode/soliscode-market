/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0260 (Feature 004 Rule R-2) — the resting-order limits, per session, per firm and for the
/// venue, each refusing with its own text and `OrdRejReason=3` (Exceeds limit). T-0264: the other
/// limits on an order (its price bounds, its position) refuse with `3` as well.
///
/// Each test starts a venue of its own with low limits (the restart-test profile: two order-entry
/// sessions, `ARTIORCCLIENT1` and `ARTIORCCLIENT2`, of one firm), so the shared venues' limits are
/// left alone.
@Tag("system")
class RestingOrderLimitsSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String ACCEPTOR = "RCMARKET";
    private static final String FIRST = "ARTIORCCLIENT1";
    private static final String SECOND = "ARTIORCCLIENT2";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// Three orders per session and five per firm. Before T-0260 the count was the venue's: the
    /// second session's first order would have been refused once the first held three.
    @Test
    @DisplayName("each session has its own count and the firms count covers both")
    void eachSessionHasItsOwnCountAndTheFirmsCountCoversBoth() throws Exception {
        ConfigurableApplicationContext venue = start("--market.pre-trade.max-resting-orders=3",
                "--market.pre-trade.max-firm-resting-orders=5");
        List<ArtioFixTestClient> clients = new ArrayList<>();
        try {
            int port = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
            ArtioFixTestClient first = client(venue, port, FIRST, clients);
            ArtioFixTestClient second = client(venue, port, SECOND, clients);

            List<String> firstOrders = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                firstOrders.add(rest(first));
            }
            assertRefused(first, "Maximum resting order count exceeded: session");

            rest(second);
            rest(second);
            assertRefused(second, "Maximum resting order count exceeded: firm");

            // An order that ends stops counting: the first session may rest another.
            String cancelId = id();
            first.send(ArtioOrderCancelRequestBuilder.create().clOrdId(cancelId).origClOrdId(firstOrders.get(0))
                    .symbol("AAPL").side('1').build(), cancelId);
            assertThat(first.awaitExecReport(cancelId, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('4');
            rest(first);
        } finally {
            stop(venue, clients);
        }
    }

    /// A venue-wide limit of four, below what the sessions and the firm allow.
    @Test
    void theVenuesCountCoversEverySession() throws Exception {
        ConfigurableApplicationContext venue = start("--market.pre-trade.max-resting-orders=10",
                "--market.pre-trade.max-venue-resting-orders=4");
        List<ArtioFixTestClient> clients = new ArrayList<>();
        try {
            int port = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
            ArtioFixTestClient first = client(venue, port, FIRST, clients);
            ArtioFixTestClient second = client(venue, port, SECOND, clients);

            rest(first);
            rest(first);
            rest(second);
            rest(second);

            assertRefused(second, "Maximum resting order count exceeded: venue");
            assertRefused(first, "Maximum resting order count exceeded: venue");
        } finally {
            stop(venue, clients);
        }
    }

    /// T-0264 (Rules P-2, N-3): a price above AAPL's maximum (1,000) and a buy beyond the account's
    /// net long limit of 5 are refused with `OrdRejReason=3`, as the open-order limits are; before,
    /// with `0`.
    @Test
    @DisplayName("a price bound and a position limit are refused as exceeding a limit")
    void aPriceBoundAndAPositionLimitAreRefusedAsExceedingALimit() throws Exception {
        ConfigurableApplicationContext venue = start("--market.risk.max-net-long-position=5");
        List<ArtioFixTestClient> clients = new ArrayList<>();
        try {
            int port = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
            ArtioFixTestClient first = client(venue, port, FIRST, clients);

            assertRefused(first, "1001", "5", "Price above maximum");
            assertRefused(first, "1", "10", "Position limit exceeded");
        } finally {
            stop(venue, clients);
        }
    }

    /// A buy of 10 AAPL at 1, which rests: nothing sells that low.
    private static String rest(final ArtioFixTestClient client) {
        String id = id();
        client.send(ArtioNewOrderSingleBuilder.create().clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("1").build(), id);
        assertThat(client.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE)).as("order %s rests", id)
                .isEqualTo('0');
        return id;
    }

    private static void assertRefused(final ArtioFixTestClient client, final String text) {
        assertRefused(client, "1", "10", text);
    }

    private static void assertRefused(final ArtioFixTestClient client, final String price, final String quantity,
            final String text) {
        String id = id();
        client.send(ArtioNewOrderSingleBuilder.create().clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity(quantity).price(price).build(), id);
        FixView reject = client.awaitExecReport(id, TIMEOUT);
        assertThat(reject.getChar(FixTags.EXEC_TYPE)).isEqualTo('8');
        assertThat(reject.getString(FixTags.TEXT)).isEqualTo(text);
        assertThat(reject.getInt(FixTags.ORD_REJ_REASON)).as("OrdRejReason: exceeds limit").isEqualTo(3);
    }

    private static ConfigurableApplicationContext start(final String... limits) throws Exception {
        Path dir = Files.createTempDirectory("resting-limits-");
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + SharedPortAllocator.allocate(),
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.persistence.enabled=true",
                "--market.eod.output-dir=" + dir.resolve("settlement")));
        args.addAll(List.of(limits));
        ConfigurableApplicationContext venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(org.springframework.boot.WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
        venue.getBean(MarketStateManager.class).open();
        return venue;
    }

    private static ArtioFixTestClient client(final ConfigurableApplicationContext venue, final int port,
            final String compId, final List<ArtioFixTestClient> clients) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, compId, ACCEPTOR,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                venue.getBean(MediaDriver.class).aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        clients.add(client);
        client.start();
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR, compId, Duration.ofSeconds(10));
        return client;
    }

    private static void stop(final ConfigurableApplicationContext venue, final List<ArtioFixTestClient> clients) {
        for (final ArtioFixTestClient client : clients) {
            client.stop();
        }
        venue.close();
        LockSupport.parkNanos(200_000_000L);
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
