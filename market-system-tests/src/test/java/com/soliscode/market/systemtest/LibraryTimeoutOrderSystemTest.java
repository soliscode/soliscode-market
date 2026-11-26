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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import com.soliscode.market.app.config.OrderEntrySessionStore;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0456: every order a client sends is answered once, across a stall of the order-entry library
/// longer than the engine's reply timeout.
///
/// When the library does not poll for longer than the engine's reply timeout (10 s, Artio's
/// default) the engine times it out and takes its sessions back: it goes on reading what their
/// clients send and logs it, and hands each session to the library again when it reconnects,
/// replaying to it what came meanwhile. In the report (#456) the whole process had stalled (the
/// host's idle sleep) and 36,791 orders the engine had accepted were never answered. Here only the
/// library's poll thread is stopped, for 12 s, while the client goes on sending, and is then
/// started again.
@Tag("system")
class LibraryTimeoutOrderSystemTest {

    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT = "LTIMEOUT";
    private static final Duration LOGON_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration STALL = Duration.ofSeconds(12);
    private static final Duration SHORT_STALL = Duration.ofSeconds(3);
    private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(30);
    private static final int ORDERS_BEFORE = 50;
    private static final int ORDERS_DURING = 100;
    private static final int ORDERS_AFTER = 50;

    @Test
    @DisplayName("every order sent across a library stall past the engine's reply timeout is answered once")
    void everyOrderSentAcrossALibraryStallPastTheReplyTimeoutIsAnsweredOnce() throws Exception {
        stallTheLibrary(STALL, false);
    }

    /// A stall the engine rides out: what the library reads after it is held for a moment, then
    /// taken, since the engine kept the session.
    @Test
    @DisplayName("every order sent across a library stall the engine rides out is answered once")
    void everyOrderSentAcrossAShortLibraryStallIsAnsweredOnce() throws Exception {
        stallTheLibrary(SHORT_STALL, false);
    }

    /// The engine's archive is gone when the library comes back (in the report, its client had been
    /// closed by the stall: `ArchiveException: client is closed`), so the engine cannot replay what
    /// it took while it held the session: the venue asks the client for it.
    @Test
    @DisplayName("when the engine cannot replay what it took during the stall, the client is asked for it")
    void whenTheEngineCannotReplayWhatItTookTheClientIsAskedForIt() throws Exception {
        stallTheLibrary(STALL, true);
    }

    private static void stallTheLibrary(final Duration stall, final boolean loseTheArchive) throws Exception {
        int port = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(port);
        try (ResumingOrderEntryClient client = new ResumingOrderEntryClient(CLIENT, ACCEPTOR_COMP_ID)) {
            venue.getBean(MarketStateManager.class).open();
            MdArtioLibraryConfiguration.LibraryPoller poller =
                    venue.getBean("artioOeLibraryPoller", MdArtioLibraryConfiguration.LibraryPoller.class);
            assertThat(client.connect("localhost", port, true, LOGON_TIMEOUT)).as("logon").isTrue();
            List<String> orders = new ArrayList<>();

            send(client, orders, ORDERS_BEFORE);
            Map<String, Set<String>> before = awaitAnswers(client, orders);
            assertThat(before.keySet()).as("orders answered before the stall").containsAll(orders);

            poller.stop();
            long resumeAt = System.nanoTime() + stall.toNanos();
            // Spread over the stall: some reach the library before the engine times it out, the
            // rest the engine alone.
            for (int i = 0; i < ORDERS_DURING; i++) {
                send(client, orders, 1);
                LockSupport.parkNanos(stall.toNanos() / ORDERS_DURING);
            }
            LockSupport.parkNanos(Math.max(0, resumeAt - System.nanoTime()));
            if (loseTheArchive) {
                venue.getBean(OrderEntrySessionStore.class).close();
            }
            poller.start();

            send(client, orders, ORDERS_AFTER);
            Map<String, Set<String>> answers = awaitAnswers(client, orders);
            List<String> unanswered = orders.stream().filter(id -> !answers.containsKey(id)).toList();
            List<String> repeated = orders.stream().filter(id -> answers.getOrDefault(id, Set.of()).size() > 1)
                    .toList();
            assertThat(unanswered).as("orders of %d never answered (the client asked for resends %d times, "
                    + "the venue %d times)", orders.size(), client.resendRequests(), client.venueResendRequests())
                    .isEmpty();
            assertThat(repeated).as("orders of %d answered more than once", orders.size()).isEmpty();
            assertThat(client.isConnected()).as("the session carried on").isTrue();
            // When the engine cannot replay what it took, the venue asks the client for it. (Artio may
            // ask too, in either case, for a gap of its own: a message read past the expected number.)
            if (loseTheArchive) {
                assertThat(client.venueResendRequests()).as("the venue's resend requests").isPositive();
            }
        } finally {
            venue.close();
        }
    }

    private static void send(final ResumingOrderEntryClient client, final List<String> orders, final int count) {
        for (int i = 0; i < count; i++) {
            String clOrdId = "LT-" + orders.size();
            orders.add(clOrdId);
            client.send(ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side('1')
                    .orderType('2').quantity("1").price("1").timeInForce('3').build());
        }
    }

    /// Each order's answers (the ExecutionReports accepting or rejecting it), by `ExecID`, once
    /// every order has one or the timeout has passed. A report sent again on the client's resend
    /// request keeps its `ExecID`; an order taken a second time gets a new one.
    private static Map<String, Set<String>> awaitAnswers(final ResumingOrderEntryClient client,
            final List<String> orders) {
        long deadline = System.nanoTime() + ANSWER_TIMEOUT.toNanos();
        while (!answers(client).keySet().containsAll(orders) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
        }
        // A second answer may come after the last first one: give it a moment, then look again.
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
        return answers(client);
    }

    private static Map<String, Set<String>> answers(final ResumingOrderEntryClient client) {
        Map<String, Set<String>> answers = new HashMap<>();
        for (final ResumingOrderEntryClient.Report report : client.executionReports()) {
            char execType = report.execType();
            if (execType == '0' || execType == '8') {
                answers.computeIfAbsent(report.clOrdId(), id -> new HashSet<>()).add(report.execId());
            }
        }
        return answers;
    }

    private static ConfigurableApplicationContext startVenue(final int port) throws Exception {
        Path dir = Files.createTempDirectory("library-timeout-");
        List<String> args = List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.persistence.enabled=true",
                // A list given here replaces the profile's: one firm, with the client's session.
                "--market.firms[0].name=Library-timeout firm", "--market.firms[0].id=1",
                "--market.firms[0].smp-enabled=false",
                "--market.firms[0].sessions[0].target-comp-id=" + CLIENT,
                "--market.firms[0].sessions[0].heartbeat-interval=30",
                "--market.firms[0].sessions[0].cancel-on-disconnect=false",
                "--market.firms[0].sessions[0].allowed-instruments=*");
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
