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

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.SessionJournalPosition;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.ResumingOrderEntryClient.Report;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0278 (ADR 045) — matching's events reach the session layer through the event journal:
///
/// - a session layer that stops taking events does not stop matching, and once it takes them
///   again every event reaches its session once;
/// - a client that stops reading its connection is disconnected alone, by the order-entry engine,
///   while the other sessions' reports flow; when it logs on again it receives every report it
///   missed, by resend, once.
@Tag("system")
class OutboundEventJournalSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String BUYER = "ARTIORCCLIENT1"; // cancel-on-disconnect off: its order stays
    private static final String SELLER = "ARTIORCCLIENT2";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final int BATCH = 100;
    private static final String SENDER_SOCKET_BUFFER = "fix.core.sender_socket_buffer_size";

    @Test
    @DisplayName("a stalled session layer does not stop matching and every event reaches its session once")
    void aStalledSessionLayerDoesNotStopMatchingAndEveryEventReachesItsSessionOnce() throws Exception {
        int sells = 1_000;
        int port = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(port);
        ResumingOrderEntryClient buyer = new ResumingOrderEntryClient(BUYER, ACCEPTOR_COMP_ID);
        ArtioFixTestClient seller = null;
        try {
            venue.getBean(MarketStateManager.class).open();
            assertThat(buyer.connect("localhost", port, true, TIMEOUT)).isTrue();
            // An order sent before the venue has taken the session over can be lost (the simulator's
            // M-16): wait for it, as the seller does.
            ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, BUYER, Duration.ofSeconds(10));
            String buyId = id();
            buyer.send(limit(buyId, '1', Integer.toString(sells)));
            assertThat(buyer.awaitReport(buyId, '0', TIMEOUT)).isNotNull();
            seller = startSeller(venue, port);

            ArtioOutboundEventPoller poller = venue.getBean(ArtioOutboundEventPoller.class);
            EventLogTailer journal = venue.getBean(EventLogTailerSupplier.class).openAt(0L);
            poller.pause();
            long before = journal.tailPosition();
            List<String> ids = new ArrayList<>();
            for (int sent = 0; sent < sells; sent += BATCH) {
                for (int i = 0; i < BATCH; i++) {
                    String id = id();
                    ids.add(id);
                    seller.send(limit(id, '2', "1"), id);
                }
                // Matching carries on: each sell is acknowledged and filled, and fills the buy,
                // in the journal, with the session layer taking nothing.
                long target = before + 3L * ids.size();
                awaitTrue("matching processes the sells while the session layer is stalled (journal tail "
                        + journal.tailPosition() + ", wanted " + target + ")", () -> journal.tailPosition() >= target);
            }
            assertThat(reportsBy(seller)).as("nothing is reported while the session layer is stalled").isEmpty();
            long reported = venue.getBean(SessionJournalPosition.class).reported();
            assertThat(journal.tailPosition() - reported).as("the session layer's lag, in events")
                    .isGreaterThanOrEqualTo(3L * sells);

            poller.resume();
            ArtioFixTestClient s = seller;
            awaitTrue("every sell is answered", () -> filled(reportsBy(s), ids) == sells);
            awaitTrue("the buy is filled by every sell", () -> fills(buyer, buyId).size() == sells);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
            Map<String, List<FixView>> reports = reportsBy(seller);
            for (final String id : ids) {
                assertThat(reports.get(id).stream().map(r -> r.getChar(150)).toList())
                        .as("sell %s: acknowledged and filled, once each", id).containsExactly('0', 'F');
            }
            assertThat(fills(buyer, buyId)).as("each fill of the buy once").hasSize(sells);
            assertThat(buyer.unmarkedRepeats()).isEmpty();
            journal.close();
        } finally {
            buyer.close();
            if (seller != null) {
                seller.stop();
            }
            venue.close();
        }
    }

    @Test
    @DisplayName("a client that stops reading is disconnected alone and recovers every report by resend")
    void aClientThatStopsReadingIsDisconnectedAloneAndRecoversEveryReportByResend() throws Exception {
        int sells = 1_000;
        int port = SharedPortAllocator.allocate();
        // The engine's socket buffer, small (Artio's default is 1 MB): a client that stops reading
        // then leaves reports in the engine's own buffer at once, and stays behind past the
        // timeout. The buffer's own limit stays at its default, so the resend after the next logon
        // fits.
        System.setProperty(SENDER_SOCKET_BUFFER, "8192");
        ConfigurableApplicationContext venue;
        try {
            venue = startVenue(port, "--market.artio.engine.slow-consumer.timeout=2s");
        } finally {
            System.clearProperty(SENDER_SOCKET_BUFFER);
        }
        ResumingOrderEntryClient buyer = new ResumingOrderEntryClient(BUYER, ACCEPTOR_COMP_ID);
        buyer.receiveBufferBytes(4096);
        ArtioFixTestClient seller = null;
        try {
            venue.getBean(MarketStateManager.class).open();
            assertThat(buyer.connect("localhost", port, true, TIMEOUT)).isTrue();
            // An order sent before the venue has taken the session over can be lost (the simulator's
            // M-16): wait for it, as the seller does.
            ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, BUYER, Duration.ofSeconds(10));
            String buyId = id();
            buyer.send(limit(buyId, '1', Integer.toString(sells)));
            assertThat(buyer.awaitReport(buyId, '0', TIMEOUT)).isNotNull();
            seller = startSeller(venue, port);
            long disconnectsBefore = ArtioMarketAcceptor.slowConsumerDisconnects();

            buyer.stopReading();
            long slowestBatchNanos = 0L;
            for (int sent = 0; sent < sells; sent += BATCH) {
                String last = null;
                long start = System.nanoTime();
                for (int i = 0; i < BATCH; i++) {
                    last = id();
                    seller.send(limit(last, '2', "1"), last);
                }
                seller.awaitExecReportWithType(last, 'F', TIMEOUT);
                slowestBatchNanos = Math.max(slowestBatchNanos, System.nanoTime() - start);
                seller.clearQueues();
                seller.clearCaptured();
                seller.clearArrivalTimes();
            }
            awaitTrue("the engine disconnects the slow client",
                    () -> ArtioMarketAcceptor.slowConsumerDisconnects() > disconnectsBefore);
            assertThat(Duration.ofNanos(slowestBatchNanos)).as("the other session's reports flow meanwhile")
                    .isLessThan(Duration.ofSeconds(10));

            buyer.resumeReading();
            awaitTrue("the slow client's connection is closed", () -> !buyer.isConnected());
            // The client logs on again and asks for what it missed. It reads slowly (it logs each
            // report), and the limit is tiny, so the engine may disconnect it again during the
            // resend: like any FIX client, it logs on again, and the resend continues.
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
            int logons = 0;
            while (fills(buyer, buyId).size() < sells && System.nanoTime() < deadline) {
                if (!buyer.isConnected()) {
                    assertThat(buyer.reconnect("localhost", port, TIMEOUT)).as("the client logs on again").isTrue();
                    logons++;
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            }
            assertThat(logons).as("logons again").isPositive();
            assertThat(fills(buyer, buyId)).as("every fill made for the client reaches it").hasSize(sells);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
            assertThat(fills(buyer, buyId)).as("each fill once").hasSize(sells);
            assertThat(buyer.unmarkedRepeats()).as("a repeat is marked as one").isEmpty();
            assertThat(buyer.sequenceErrors()).isZero();
        } finally {
            buyer.close();
            if (seller != null) {
                seller.stop();
            }
            venue.close();
        }
    }

    private static List<String> fills(final ResumingOrderEntryClient client, final String clOrdId) {
        List<String> fills = new ArrayList<>();
        for (final Report report : client.reportsOf(clOrdId)) {
            if (report.execType() == 'F' || report.execType() == '1') {
                fills.add(report.execId());
            }
        }
        return fills.stream().distinct().toList();
    }

    private static long filled(final Map<String, List<FixView>> reports, final List<String> ids) {
        return ids.stream().filter(id -> reports.getOrDefault(id, List.of()).stream()
                .anyMatch(r -> r.getChar(150) == 'F')).count();
    }

    private static Map<String, List<FixView>> reportsBy(final ArtioFixTestClient client) {
        Map<String, List<FixView>> reports = new HashMap<>();
        for (final FixView message : client.capturedMessages()) {
            if ("8".equals(message.msgType()) && message.isSetField(11)) {
                reports.computeIfAbsent(message.getString(11), k -> new ArrayList<>()).add(message);
            }
        }
        return reports;
    }

    private static void awaitTrue(final String what, final java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as(what).isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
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
        Path dir = Files.createTempDirectory("outbound-journal-");
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.persistence.session-path=" + dir.resolve("sessions"),
                "--market.persistence.enabled=true",
                "--market.pre-trade.max-resting-orders=100000"));
        args.addAll(List.of(more));
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
