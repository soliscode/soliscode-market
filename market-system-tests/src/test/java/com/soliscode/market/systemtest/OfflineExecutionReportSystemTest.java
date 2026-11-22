/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
import com.soliscode.market.session.OfflineSessions;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.ResumingOrderEntryClient.Report;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0237 (the exchange model) — an execution report made while its participant is logged off is
/// kept for it: when the participant logs on again without a reset, its resend request fetches the
/// report, once, with its original `ExecID`, marked as a resend; a later logon does not deliver it
/// again. And the reports kept do not grow the venue's heap: they are in the order-entry engine's
/// archive, on disk.
///
/// The buyer is a session that outlives its connection ([ResumingOrderEntryClient]); the seller an
/// ordinary client that stays logged on.
@Tag("system")
class OfflineExecutionReportSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String BUYER = "ARTIORCCLIENT1";
    private static final String SELLER = "ARTIORCCLIENT2";
    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    /// Reports made for the logged-off buyer in the heap test, after a warm-up.
    private static final int OFFLINE_FILLS = 10_000;
    private static final int WARM_UP_FILLS = 1_000;
    /// What the venue's live heap may grow by while the buyer's reports pile up: 200 bytes a
    /// report, less than the reports themselves would take on the heap (some hundreds of bytes each).
    private static final long MAX_HEAP_GROWTH_BYTES = 2L * 1024 * 1024;

    /// A fill made while the buyer is logged off reaches it when it logs on again, through its
    /// resend request, once.
    @Test
    @DisplayName("a fill while the owner is logged off is delivered by resend once")
    void aFillWhileTheOwnerIsLoggedOffIsDeliveredByResendOnce() throws Exception {
        int port = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(port);
        ResumingOrderEntryClient buyer = new ResumingOrderEntryClient(BUYER, ACCEPTOR_COMP_ID);
        ArtioFixTestClient seller = null;
        try {
            venue.getBean(MarketStateManager.class).open();
            buyer.writeDelay(Duration.ofSeconds(1));
            assertThat(buyer.connect("localhost", port, true, TIMEOUT)).as("the buyer's logon").isTrue();
            String buyId = id();
            buyer.send(limit(buyId, '1', "10"));
            assertThat(buyer.awaitReport(buyId, '0', TIMEOUT)).as("the buy is acknowledged").isNotNull();

            buyer.logout();
            awaitHeld(venue, BUYER);

            seller = startSeller(venue, port);
            String sellId = id();
            seller.send(limit(sellId, '2', "10"), sellId);
            seller.awaitExecReportWithType(sellId, 'F', TIMEOUT);

            assertThat(buyer.reconnect("localhost", port, TIMEOUT)).as("the buyer logs on again").isTrue();
            Report fill = buyer.awaitReport(buyId, 'F', TIMEOUT);
            assertThat(fill).as("the fill made while the buyer was logged off").isNotNull();
            assertThat(fill.possDup()).as("fetched by the buyer's resend request").isTrue();
            assertThat(buyer.resendRequests()).as("the buyer asked for the gap").isPositive();
            // Its original ExecID: issued when the fill was made, before the next report's.
            String laterId = id();
            buyer.send(limit(laterId, '1', "1"));
            Report later = buyer.awaitReport(laterId, '0', TIMEOUT);
            assertThat(later).isNotNull();
            assertThat(Long.parseLong(fill.execId())).as("the fill's ExecID, from when it was made")
                    .isLessThan(Long.parseLong(later.execId()));

            // Logged on again: nothing comes a second time.
            buyer.logout();
            assertThat(buyer.reconnect("localhost", port, TIMEOUT)).as("the buyer logs on a third time").isTrue();
            LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(2));
            assertThat(fills(buyer, buyId)).as("the fill, once").hasSize(1);
            assertThat(buyer.sequenceErrors()).as("the session continued").isZero();
            assertThat(buyer.unmarkedRepeats()).isEmpty();
        } finally {
            buyer.close();
            if (seller != null) {
                seller.stop();
            }
            venue.close();
        }
    }

    /// Twenty thousand fills for a logged-off buyer: the venue's live heap stays flat, and every
    /// one reaches the buyer when it logs on again.
    @Test
    @DisplayName("reports kept for a logged off participant do not grow the heap and all arrive")
    void reportsKeptForALoggedOffParticipantDoNotGrowTheHeapAndAllArrive() throws Exception {
        int port = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(port,
                // Closed orders' contexts and ClOrdIDs are released at once (T-0271), so what is left
                // on the heap is what the offline reports themselves take.
                "--market.session.closed-orders.context-retention=1s",
                "--market.session.closed-orders.clordid-retention=1s");
        ResumingOrderEntryClient buyer = new ResumingOrderEntryClient(BUYER, ACCEPTOR_COMP_ID);
        ArtioFixTestClient seller = null;
        try {
            venue.getBean(MarketStateManager.class).open();
            buyer.writeDelay(Duration.ofSeconds(1));
            assertThat(buyer.connect("localhost", port, true, TIMEOUT)).as("the buyer's logon").isTrue();
            String buyId = id();
            int total = WARM_UP_FILLS + OFFLINE_FILLS;
            buyer.send(limit(buyId, '1', Integer.toString(total)));
            assertThat(buyer.awaitReport(buyId, '0', TIMEOUT)).as("the buy is acknowledged").isNotNull();
            buyer.logout();
            awaitHeld(venue, BUYER);

            seller = startSeller(venue, port);
            sell(seller, WARM_UP_FILLS);
            long before = liveHeap();
            sell(seller, OFFLINE_FILLS);
            long after = liveHeap();
            assertThat(after - before)
                    .as("the live heap's growth over %d reports kept for the logged-off buyer (%d -> %d bytes)",
                            OFFLINE_FILLS, before, after)
                    .isLessThan(MAX_HEAP_GROWTH_BYTES);

            assertThat(buyer.reconnect("localhost", port, TIMEOUT)).as("the buyer logs on again").isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
            while (fills(buyer, buyId).size() < total && System.nanoTime() < deadline) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
            }
            List<Report> fills = fills(buyer, buyId);
            assertThat(fills).as("every fill made while the buyer was logged off").hasSize(total);
            assertThat(fills).extracting(Report::seqNum).as("in order").isSorted();
            assertThat(fills).extracting(Report::execId).as("each once").doesNotHaveDuplicates();
            assertThat(buyer.sequenceErrors()).isZero();
            assertThat(buyer.unmarkedRepeats()).isEmpty();
        } finally {
            buyer.close();
            if (seller != null) {
                seller.stop();
            }
            venue.close();
        }
    }

    /// Sells `count` lots of one, each waited for: the buyer's resting order takes every one.
    private static void sell(final ArtioFixTestClient seller, final int count) {
        for (int sent = 0; sent < count; sent++) {
            String id = id();
            seller.send(limit(id, '2', "1"), id);
            seller.awaitExecReportWithType(id, 'F', TIMEOUT);
            if (sent % 500 == 0) {
                seller.clearQueues();
                seller.clearCaptured();
                seller.clearArrivalTimes();
            }
        }
        seller.clearQueues();
        seller.clearCaptured();
        seller.clearArrivalTimes();
    }

    private static List<Report> fills(final ResumingOrderEntryClient client, final String clOrdId) {
        List<Report> fills = new ArrayList<>();
        for (final Report report : client.reportsOf(clOrdId)) {
            if (report.execType() == 'F') {
                fills.add(report);
            }
        }
        return fills;
    }

    /// The live heap, after the closed orders' retention has passed and a collection.
    private static long liveHeap() {
        LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(3));
        long used = Long.MAX_VALUE;
        for (int i = 0; i < 3; i++) {
            System.gc();
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
            used = Math.min(used, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
        }
        return used;
    }

    private static void awaitHeld(final ConfigurableApplicationContext venue, final String compId) {
        OfflineSessions offline = venue.getBean(OfflineSessions.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!offline.participants().contains(compId)) {
            assertThat(System.nanoTime()).as("%s's session is held offline", compId).isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    private static Encoder limit(final String clOrdId, final char side, final String quantity) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2')
                .quantity(quantity).price("1").build();
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 12);
    }

    private static ArtioFixTestClient startSeller(final ConfigurableApplicationContext venue, final int port) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, SELLER, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                venue.getBean(MediaDriver.class).aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, SELLER, Duration.ofSeconds(10));
        return client;
    }

    private static ConfigurableApplicationContext startVenue(final int port, final String... more) throws Exception {
        Path dir = Files.createTempDirectory("offline-er-");
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.persistence.enabled=true"));
        args.addAll(List.of(more));
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
