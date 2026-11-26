/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
import com.soliscode.market.app.config.MdArtioLibraryConfiguration;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0469: the reports the venue makes on a session while the order-entry engine holds it reach the
/// client.
///
/// When the order-entry library does not poll for longer than the engine's reply timeout (10 s),
/// the engine times it out and takes its sessions back until the library reconnects. Here two
/// sessions' orders gather in the opening auction, the library's poll thread is stopped, and the
/// auction uncrosses late in the stall or after it, before the library reconnects: each order is
/// filled while the engine holds its session. Before, the engine dropped both fills, and the
/// sessions carried on with no gap for the clients to ask them again by. And within a stall the
/// engine rides out, the fills are sent once the poller is back.
@Tag("system")
class LibraryTimeoutReportSystemTest {

    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String SELLER = "LTSELLER";
    private static final String BUYER = "LTBUYER";
    private static final int AAPL = 1;
    private static final Duration LOGON_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration ACK_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration STALL = Duration.ofSeconds(12);
    private static final Duration SHORT_STALL = Duration.ofSeconds(5);
    private static final Duration FILL_TIMEOUT = Duration.ofSeconds(40);

    /// When the auction uncrosses, relative to the stall.
    private enum Uncross {
        /// Late in a stall past the reply timeout: the engine holds both sessions.
        LATE_IN_THE_STALL,
        /// Just after the poller is started again, before the library sees its own timeout and
        /// reconnects (a reply timeout later): the engine still holds both sessions.
        BEFORE_THE_RECONNECT,
        /// Within a stall the engine rides out: it keeps both sessions with the library.
        IN_A_SHORT_STALL
    }

    @Test
    @DisplayName("a fill made late in a stall past the reply timeout is reported once")
    void aFillMadeLateInAStallPastTheReplyTimeoutIsReported() throws Exception {
        fillAcrossAStall(STALL, Uncross.LATE_IN_THE_STALL);
    }

    @Test
    @DisplayName("a fill made after the stall, before the library reconnects, is reported once")
    void aFillMadeBeforeTheLibraryReconnectsIsReported() throws Exception {
        fillAcrossAStall(STALL, Uncross.BEFORE_THE_RECONNECT);
    }

    @Test
    @DisplayName("a fill made in a stall the engine rides out is reported once")
    void aFillMadeInAShortStallIsReported() throws Exception {
        fillAcrossAStall(SHORT_STALL, Uncross.IN_A_SHORT_STALL);
    }

    private static void fillAcrossAStall(final Duration stall, final Uncross when) throws Exception {
        int port = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(port);
        try (ResumingOrderEntryClient seller = new ResumingOrderEntryClient(SELLER, ACCEPTOR_COMP_ID);
             ResumingOrderEntryClient buyer = new ResumingOrderEntryClient(BUYER, ACCEPTOR_COMP_ID)) {
            venue.getBean(MarketStateManager.class).open();
            TradingScheduler scheduler = venue.getBean(TradingScheduler.class);
            MdArtioLibraryConfiguration.LibraryPoller poller =
                    venue.getBean("artioOeLibraryPoller", MdArtioLibraryConfiguration.LibraryPoller.class);
            assertThat(seller.connect("localhost", port, true, LOGON_TIMEOUT)).as("seller's logon").isTrue();
            assertThat(buyer.connect("localhost", port, true, LOGON_TIMEOUT)).as("buyer's logon").isTrue();

            scheduler.triggerOpeningAuctionCollecting(AAPL);
            seller.send(order("LTR-SELL", '2'));
            assertThat(seller.awaitReport("LTR-SELL", '0', ACK_TIMEOUT)).as("the sell order's ack").isNotNull();
            buyer.send(order("LTR-BUY", '1'));
            assertThat(buyer.awaitReport("LTR-BUY", '0', ACK_TIMEOUT)).as("the buy order's ack").isNotNull();

            // The uncross is triggered on a thread of its own, as the venue's scheduler does: it sends
            // the instrument's state to the sessions, and those sends wait while the engine may hold them.
            ExecutorService schedulerThread = Executors.newSingleThreadExecutor();
            try {
                poller.stop();
                if (when == Uncross.BEFORE_THE_RECONNECT) {
                    LockSupport.parkNanos(stall.toNanos());
                    poller.start();
                    // Past the hold after the stall (1 s at least), well within the reply timeout after it.
                    LockSupport.parkNanos(Duration.ofSeconds(2).toNanos());
                    schedulerThread.execute(() -> scheduler.triggerOpeningAuctionUncrossing(AAPL));
                } else if (when == Uncross.LATE_IN_THE_STALL) {
                    // A second past the engine's reply timeout.
                    LockSupport.parkNanos(stall.minusSeconds(1).toNanos());
                    schedulerThread.execute(() -> scheduler.triggerOpeningAuctionUncrossing(AAPL));
                    LockSupport.parkNanos(Duration.ofSeconds(1).toNanos());
                    poller.start();
                } else {
                    LockSupport.parkNanos(stall.minusSeconds(2).toNanos());
                    schedulerThread.execute(() -> scheduler.triggerOpeningAuctionUncrossing(AAPL));
                    LockSupport.parkNanos(Duration.ofSeconds(2).toNanos());
                    // The engine still has the sessions with the library, and would deliver the fills
                    // now: they wait, since whether it will time the library out is not known yet.
                    assertThat(seller.reportsOf("LTR-SELL").stream().filter(r -> r.execType() == 'F'))
                            .as("the seller's fill, while the poller is stopped").isEmpty();
                    assertThat(buyer.reportsOf("LTR-BUY").stream().filter(r -> r.execType() == 'F'))
                            .as("the buyer's fill, while the poller is stopped").isEmpty();
                    poller.start();
                }
                assertFilledOnce(seller, "LTR-SELL");
                assertFilledOnce(buyer, "LTR-BUY");
            } finally {
                schedulerThread.shutdown();
                assertThat(schedulerThread.awaitTermination(FILL_TIMEOUT.toSeconds(), TimeUnit.SECONDS))
                        .as("the uncross's sends are made").isTrue();
            }

            assertThat(seller.isConnected()).as("the seller's session carried on").isTrue();
            assertThat(buyer.isConnected()).as("the buyer's session carried on").isTrue();
        } finally {
            venue.close();
        }
    }

    /// The order's fill reached the client, once: a report sent again on the client's resend request
    /// keeps its `ExecID`.
    private static void assertFilledOnce(final ResumingOrderEntryClient client, final String clOrdId) {
        assertThat(client.awaitReport(clOrdId, 'F', FILL_TIMEOUT))
                .as("%s's fill (the client's reports: %s)", clOrdId, client.executionReports())
                .isNotNull();
        // A second report of it may come after the first: give it a moment, then look.
        LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
        assertThat(client.reportsOf(clOrdId).stream().filter(r -> r.execType() == 'F')
                .map(ResumingOrderEntryClient.Report::execId).distinct())
                .as("%s's fills (the client's reports: %s)", clOrdId, client.executionReports())
                .hasSize(1);
    }

    private static Encoder order(final String clOrdId, final char side) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side(side)
                .orderType('2').quantity("10").price("100").timeInForce('0').build();
    }

    private static ConfigurableApplicationContext startVenue(final int port) throws Exception {
        Path dir = Files.createTempDirectory("library-timeout-report-");
        List<String> args = List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.persistence.enabled=true",
                // A list given here replaces the profile's: one firm, with the two clients' sessions.
                "--market.firms[0].name=Library-timeout firm", "--market.firms[0].id=1",
                "--market.firms[0].smp-enabled=false",
                "--market.firms[0].sessions[0].target-comp-id=" + SELLER,
                "--market.firms[0].sessions[0].heartbeat-interval=30",
                "--market.firms[0].sessions[0].cancel-on-disconnect=false",
                "--market.firms[0].sessions[0].allowed-instruments=*",
                "--market.firms[0].sessions[1].target-comp-id=" + BUYER,
                "--market.firms[0].sessions[1].heartbeat-interval=30",
                "--market.firms[0].sessions[1].cancel-on-disconnect=false",
                "--market.firms[0].sessions[1].allowed-instruments=*");
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
