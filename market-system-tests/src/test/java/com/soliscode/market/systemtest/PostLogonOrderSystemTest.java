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
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0325: an order sent the moment a client has read the venue's Logon reply is answered. The
/// order-entry engine hands a new session to its library just after the Logon reply, and a message
/// that arrived in between used to be dropped without a reject (the simulator lost up to 7 orders
/// in 40 logons). Only a session's first logon goes through that hand-over: later ones find the
/// session still held by the library (T-0237). So here 40 sessions each log on for the first time
/// and, the moment the Logon reply is read, send an order for a symbol no market lists and an
/// immediate-or-cancel order for AAPL; every one must be answered.
@Tag("system")
class PostLogonOrderSystemTest {

    private static final int LOGONS = 40;
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT = "PLOGON";
    private static final Duration LOGON_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(5);

    @Test
    @DisplayName("an order sent at once after the logon is always answered")
    void anOrderSentAtOnceAfterTheLogonIsAlwaysAnswered() throws Exception {
        int port = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(port);
        List<String> unanswered = new ArrayList<>();
        List<String> repeated = new ArrayList<>();
        try {
            venue.getBean(MarketStateManager.class).open();
            for (int round = 1; round <= LOGONS; round++) {
                ResumingOrderEntryClient client = new ResumingOrderEntryClient(CLIENT + round, ACCEPTOR_COMP_ID);
                try {
                    assertThat(client.connect("localhost", port, true, LOGON_TIMEOUT)).as("logon %d", round).isTrue();
                    String unknown = "U" + round + "-" + id();
                    String ioc = "I" + round + "-" + id();
                    client.send(ArtioNewOrderSingleBuilder.create().clOrdId(unknown).symbol("NOSUCH").side('1')
                            .orderType('2').quantity("1").price("1").build());
                    client.send(ArtioNewOrderSingleBuilder.create().clOrdId(ioc).symbol("AAPL").side('1')
                            .orderType('2').quantity("1").price("1").timeInForce('3').build());
                    for (final String clOrdId : List.of(unknown, ioc)) {
                        if (!answered(client, clOrdId)) {
                            unanswered.add(clOrdId);
                        }
                    }
                    // Processed once, not again on a replay: one reject, and one ack and one cancel.
                    LockSupport.parkNanos(200_000_000L);
                    if (client.reportsOf(unknown).size() > 1) {
                        repeated.add(unknown + " " + client.reportsOf(unknown));
                    }
                    if (client.reportsOf(ioc).size() > 2) {
                        repeated.add(ioc + " " + client.reportsOf(ioc));
                    }
                } finally {
                    client.logout();
                }
            }
        } finally {
            venue.close();
        }
        assertThat(unanswered).as("orders sent at once after %d logons and never answered", LOGONS).isEmpty();
        assertThat(repeated).as("orders answered more than once").isEmpty();
    }

    private static boolean answered(final ResumingOrderEntryClient client, final String clOrdId) {
        long deadline = System.nanoTime() + ANSWER_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (!client.reportsOf(clOrdId).isEmpty()) {
                return true;
            }
            LockSupport.parkNanos(10_000_000L);
        }
        return false;
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static ConfigurableApplicationContext startVenue(final int port) throws Exception {
        Path dir = Files.createTempDirectory("post-logon-");
        List<String> args = new ArrayList<>(List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.persistence.enabled=true",
                // A list given here replaces the profile's: one firm, with a session for each logon.
                "--market.firms[0].name=Post-logon firm", "--market.firms[0].id=1",
                "--market.firms[0].smp-enabled=false"));
        for (int round = 1; round <= LOGONS; round++) {
            String p = "--market.firms[0].sessions[" + (round - 1) + "].";
            args.addAll(List.of(p + "target-comp-id=" + CLIENT + round, p + "heartbeat-interval=30",
                    p + "cancel-on-disconnect=false", p + "allowed-instruments=*"));
        }
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
