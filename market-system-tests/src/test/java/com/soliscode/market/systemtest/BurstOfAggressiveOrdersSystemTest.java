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
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.RestingOrderCounts;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0273 — bursts of aggressive orders from one session, each burst larger than the queues
/// between the session layer and the matching engine (the `restart-test` profile's are 128
/// entries): every order is answered, once, and the session's resting-order count goes back to
/// its resting orders.
///
/// Before, about two-thirds of each burst stayed open in the session layer and were never
/// answered: the matching engine dropped the events its full outbound queue refused, and reused
/// events still in the queue, so some orders were reported twice and others never. After about
/// 700 orders their count reached the session's resting-order limit, and every further order was
/// refused. Since ADR 045 (T-0278) matching appends its events to the event journal, which the
/// session layer reads at its own pace, so there is no outbound queue to overflow.
@Tag("system")
class BurstOfAggressiveOrdersSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String BUYER = "ARTIORCCLIENT1";
    private static final String SELLER = "ARTIORCCLIENT2";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final int BURSTS = 10;
    /// Larger than the profile's inbound and outbound queues (128), and than the profile's
    /// resting-order limit (512) over the bursts.
    private static final int BURST = 150;

    @Test
    @DisplayName("every order of a burst is answered once and the resting count returns to the resting orders")
    void everyOrderOfABurstIsAnsweredOnceAndTheRestingCountReturnsToTheRestingOrders() throws Exception {
        int port = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(port);
        ArtioFixTestClient buyer = null;
        ArtioFixTestClient seller = null;
        try {
            venue.getBean(MarketStateManager.class).open();
            RestingOrderCounts counts = venue.getBean(RestingOrderCounts.class);
            buyer = start(venue, port, BUYER);
            seller = start(venue, port, SELLER);
            String buyId = id();
            // One more than every sell together, so the buy rests to the end even when no sell is
            // refused at the full inbound queue.
            buyer.send(limit(buyId, '1', Integer.toString(BURSTS * BURST + 1)), buyId);
            buyer.awaitExecReportWithType(buyId, '0', TIMEOUT);

            for (int burst = 0; burst < BURSTS; burst++) {
                List<String> ids = new ArrayList<>();
                for (int i = 0; i < BURST; i++) {
                    String id = id();
                    ids.add(id);
                    seller.send(limit(id, '2', "1"), id);
                }
                Map<String, List<FixView>> reports = awaitAnswers(seller, ids);
                for (final String id : ids) {
                    List<FixView> answers = reports.getOrDefault(id, List.of());
                    assertThat(answers).as("burst %d, order %s: answered", burst, id).isNotEmpty();
                    List<Character> execTypes = answers.stream().map(r -> r.getChar(150)).toList();
                    if (execTypes.equals(List.of('8'))) {
                        // Refused at the session layer's full inbound queue: told so, with a reason.
                        assertThat(answers.get(0).isSetField(58)).as("order %s: the reject's reason", id).isTrue();
                        continue;
                    }
                    assertThat(execTypes).as("burst %d, order %s: acknowledged and filled, once each", burst, id)
                            .containsExactly('0', 'F');
                    assertThat(answers.stream().map(r -> r.getString(37)).distinct())
                            .as("burst %d, order %s: the reports are of one order", burst, id).hasSize(1);
                }
                awaitRestingCount(counts, 1);
                seller.clearQueues();
                seller.clearCaptured();
                seller.clearArrivalTimes();
            }
        } finally {
            if (buyer != null) {
                buyer.stop();
            }
            if (seller != null) {
                seller.stop();
            }
            venue.close();
        }
    }

    /// Waits until each order has a fill (or a reject), then a moment more for any late repeat.
    private static Map<String, List<FixView>> awaitAnswers(final ArtioFixTestClient seller, final List<String> ids) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        Map<String, List<FixView>> reports = byClOrdId(seller);
        while (!allAnswered(reports, ids) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
            reports = byClOrdId(seller);
        }
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
        return byClOrdId(seller);
    }

    private static boolean allAnswered(final Map<String, List<FixView>> reports, final List<String> ids) {
        for (final String id : ids) {
            List<FixView> answers = reports.get(id);
            if (answers == null || answers.stream().noneMatch(r -> r.getChar(150) == 'F' || r.getChar(150) == '8')) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, List<FixView>> byClOrdId(final ArtioFixTestClient client) {
        Map<String, List<FixView>> reports = new HashMap<>();
        for (final FixView message : client.capturedMessages()) {
            if ("8".equals(message.msgType()) && message.isSetField(11)) {
                reports.computeIfAbsent(message.getString(11), k -> new ArrayList<>()).add(message);
            }
        }
        return reports;
    }

    /// The venue's resting-order count goes back to the resting orders: the buyer's alone.
    private static void awaitRestingCount(final RestingOrderCounts counts, final int resting) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (counts.total() != resting && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        assertThat(counts.total()).as("resting orders counted").isEqualTo(resting);
    }

    private static ArtioFixTestClient start(final ConfigurableApplicationContext venue, final int port,
            final String compId) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, compId, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                venue.getBean(MediaDriver.class).aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, compId, Duration.ofSeconds(10));
        return client;
    }

    private static Encoder limit(final String clOrdId, final char side, final String quantity) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2')
                .quantity(quantity).price("1").build();
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 12);
    }

    private static ConfigurableApplicationContext startVenue(final int port) throws Exception {
        Path dir = Files.createTempDirectory("burst-");
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run("--market.order-entry.port=" + port,
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.persistence.command-log-path=" + dir.resolve("commands"),
                        "--market.persistence.event-log-path=" + dir.resolve("events"),
                        "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                        "--market.persistence.enabled=true");
    }
}
