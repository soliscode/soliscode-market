/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

/// T-0378 — a cancel or cancel/replace the session layer accepted before a restart, whose answer
/// it had not yet reported, is answered after the restart as it would have been without one: the
/// order's acknowledgement carries the order's own `ClOrdID`, the request's confirmation the
/// request's with the order's as `OrigClOrdID`, and a refusal of it is an `OrderCancelReject` that
/// puts the order's `ClOrdID` back. The pending request survives the restart in the context log.
///
/// Each test pauses the session layer's reports ([ArtioOutboundEventPoller#pause()]) so that
/// matching's answers wait in the event journal, logs the owner off, and stops the venue. The
/// venue is started again on the same paths (its sessions persisted), routes those answers, and
/// the owner, logging on again with its numbers, fetches them by resend.
@Tag("system")
class PendingRequestRestartSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String OWNER = "ARTIORCCLIENT1";
    private static final String SELLER = "ARTIORCCLIENT2";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// The venue's logs, kept across its restarts.
    private record Paths(String commands, String events, String snapshots, String sessions) {
        static Paths create(final String prefix) throws Exception {
            Path dir = Files.createTempDirectory(prefix);
            return new Paths(dir + "/commands", dir + "/events", dir + "/snapshots", dir + "/sessions");
        }
    }

    @Test
    @DisplayName("an order acknowledged after a restart, with a cancel accepted before it, carries its own ClOrdID")
    void anOrderAcknowledgedAfterARestartWithACancelAcceptedBeforeItCarriesItsOwnClOrdId() throws Exception {
        Paths paths = Paths.create("pr-cancel-");
        String orderId = id();
        String cancelId = id();
        ResumingOrderEntryClient owner = new ResumingOrderEntryClient(OWNER, ACCEPTOR_COMP_ID);
        try {
            ConfigurableApplicationContext venue = start(paths);
            try {
                logOn(owner, venue, true);
                ArtioOutboundEventPoller poller = venue.getBean(ArtioOutboundEventPoller.class);
                EventLogTailer journal = venue.getBean(EventLogTailerSupplier.class).openAt(0L);
                poller.pause();
                long before = journal.tailPosition();
                owner.send(limit(orderId, '1', "10"));
                owner.send(ArtioOrderCancelRequestBuilder.create().origClOrdId(orderId).clOrdId(cancelId)
                        .symbol("AAPL").side('1').build());
                awaitTrue("matching acknowledges and cancels the order", () -> journal.tailPosition() >= before + 2);
                journal.close();
                Assertions.assertThat(owner.reportsOf(orderId)).as("nothing reported before the stop").isEmpty();
                owner.logout();
            } finally {
                venue.close();
            }

            venue = start(paths);
            try {
                logOn(owner, venue, false);
                ResumingOrderEntryClient.Report ack = owner.awaitReport(orderId, '0', TIMEOUT);
                Assertions.assertThat(ack).as("the acknowledgement, under the order's own ClOrdID").isNotNull();
                Assertions.assertThat(ack.view().isSetField(41)).as("no OrigClOrdID").isFalse();
                ResumingOrderEntryClient.Report cancelled = owner.awaitReport(cancelId, '4', TIMEOUT);
                Assertions.assertThat(cancelled).as("the cancel's confirmation, under its ClOrdID").isNotNull();
                Assertions.assertThat(cancelled.view().getString(41)).isEqualTo(orderId);
                Assertions.assertThat(owner.reportsOf(cancelId)).as("no report of the order under the cancel's id")
                        .allMatch(r -> r.execType() == '4');
                Assertions.assertThat(owner.sequenceErrors()).isZero();
                owner.logout();
            } finally {
                venue.close();
            }
        } finally {
            owner.close();
        }
    }

    /// A replace RPL-1 is confirmed; then, while the reports wait, the order is partly filled and
    /// a second replace, RPL-2, for less than the filled quantity is sent. The session layer does
    /// not know of the fill, so it forwards RPL-2, and matching refuses it. After the restart that
    /// refusal is an `OrderCancelReject` for RPL-2, the order keeps RPL-1's `ClOrdID`, and after a
    /// second restart a cancel of RPL-1 is taken: no request comes back.
    @Test
    @DisplayName("a replace refused after a restart is answered with a cancel reject and the order is as before")
    void aReplaceRefusedAfterARestartIsAnsweredWithACancelReject() throws Exception {
        Paths paths = Paths.create("pr-replace-");
        String orderId = id();
        String rpl1 = id();
        String rpl2 = id();
        String cancelId = id();
        ResumingOrderEntryClient owner = new ResumingOrderEntryClient(OWNER, ACCEPTOR_COMP_ID);
        try {
            ConfigurableApplicationContext venue = start(paths);
            ArtioFixTestClient seller = null;
            try {
                logOn(owner, venue, true);
                seller = seller(venue);
                owner.send(limit(orderId, '1', "20"));
                Assertions.assertThat(owner.awaitReport(orderId, '0', TIMEOUT)).isNotNull();
                owner.send(replace(rpl1, orderId, "10"));
                Assertions.assertThat(owner.awaitReport(rpl1, '5', TIMEOUT)).as("RPL-1 confirmed").isNotNull();

                ArtioOutboundEventPoller poller = venue.getBean(ArtioOutboundEventPoller.class);
                EventLogTailer journal = venue.getBean(EventLogTailerSupplier.class).openAt(0L);
                poller.pause();
                long before = journal.tailPosition();
                String sellId = id();
                seller.send(sell(sellId, "6"), sellId);
                awaitTrue("the order is partly filled", () -> journal.tailPosition() >= before + 2);
                long filled = journal.tailPosition();
                owner.send(replace(rpl2, rpl1, "5"));
                awaitTrue("matching refuses RPL-2", () -> journal.tailPosition() >= filled + 1);
                journal.close();
                owner.logout();
            } finally {
                if (seller != null) {
                    seller.stop();
                }
                venue.close();
            }

            venue = start(paths);
            try {
                logOn(owner, venue, false);
                FixView reject = awaitCancelReject(owner, rpl2);
                Assertions.assertThat(reject.getString(41)).as("OrigClOrdID").isEqualTo(rpl1);
                Assertions.assertThat(reject.getChar(434)).as("CxlRejResponseTo: cancel/replace").isEqualTo('2');
                owner.logout();
            } finally {
                venue.close();
            }

            venue = start(paths);
            try {
                logOn(owner, venue, false);
                owner.send(ArtioOrderCancelRequestBuilder.create().origClOrdId(rpl1).clOrdId(cancelId)
                        .symbol("AAPL").side('1').build());
                ResumingOrderEntryClient.Report cancelled = owner.awaitReport(cancelId, '4', TIMEOUT);
                Assertions.assertThat(cancelled).as("a cancel of RPL-1 is taken after a second restart").isNotNull();
                Assertions.assertThat(cancelled.view().getString(41)).isEqualTo(rpl1);
                owner.logout();
            } finally {
                venue.close();
            }
        } finally {
            owner.close();
        }
    }

    /// The order is filled while the reports wait, and the owner's cancel, forwarded because the
    /// session layer does not know of the fill, is refused by matching. After the restart the
    /// refusal is an `OrderCancelReject`, too late, for the cancel.
    @Test
    @DisplayName("a cancel of an order filled before a restart is refused after it with a cancel reject")
    void aCancelOfAnOrderFilledBeforeARestartIsRefusedAfterIt() throws Exception {
        Paths paths = Paths.create("pr-filled-");
        String orderId = id();
        String cancelId = id();
        ResumingOrderEntryClient owner = new ResumingOrderEntryClient(OWNER, ACCEPTOR_COMP_ID);
        try {
            ConfigurableApplicationContext venue = start(paths);
            ArtioFixTestClient seller = null;
            try {
                logOn(owner, venue, true);
                seller = seller(venue);
                owner.send(limit(orderId, '1', "10"));
                Assertions.assertThat(owner.awaitReport(orderId, '0', TIMEOUT)).isNotNull();

                ArtioOutboundEventPoller poller = venue.getBean(ArtioOutboundEventPoller.class);
                EventLogTailer journal = venue.getBean(EventLogTailerSupplier.class).openAt(0L);
                poller.pause();
                long before = journal.tailPosition();
                String sellId = id();
                seller.send(sell(sellId, "10"), sellId);
                awaitTrue("the order is filled", () -> journal.tailPosition() >= before + 2);
                long filled = journal.tailPosition();
                owner.send(ArtioOrderCancelRequestBuilder.create().origClOrdId(orderId).clOrdId(cancelId)
                        .symbol("AAPL").side('1').build());
                awaitTrue("matching refuses the cancel", () -> journal.tailPosition() >= filled + 1);
                journal.close();
                owner.logout();
            } finally {
                if (seller != null) {
                    seller.stop();
                }
                venue.close();
            }

            venue = start(paths);
            try {
                logOn(owner, venue, false);
                FixView reject = awaitCancelReject(owner, cancelId);
                Assertions.assertThat(reject.getString(41)).as("OrigClOrdID").isEqualTo(orderId);
                Assertions.assertThat(reject.getChar(434)).as("CxlRejResponseTo: cancel").isEqualTo('1');
                Assertions.assertThat(reject.getString(102)).as("too late to cancel").isEqualTo("0");
                owner.logout();
            } finally {
                venue.close();
            }
        } finally {
            owner.close();
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static Encoder limit(final String clOrdId, final char side, final String quantity) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2')
                .quantity(quantity).price("1").account("RC_ALPHA").build();
    }

    private static Encoder sell(final String clOrdId, final String quantity) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side('2').orderType('2')
                .quantity(quantity).price("1").account("RC_BETA").build();
    }

    private static Encoder replace(final String clOrdId, final String origClOrdId, final String quantity) {
        return ArtioOrderCancelReplaceRequestBuilder.create().origClOrdId(origClOrdId).clOrdId(clOrdId)
                .symbol("AAPL").side('1').orderType('2').quantity(new BigDecimal(quantity))
                .price(BigDecimal.ONE).build();
    }

    private static FixView awaitCancelReject(final ResumingOrderEntryClient client, final String clOrdId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final ResumingOrderEntryClient.Message m : client.messages()) {
                if ("9".equals(m.msgType()) && clOrdId.equals(m.view().getString(11))) {
                    return m.view();
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no OrderCancelReject for " + clOrdId + " in " + TIMEOUT);
    }

    private static void awaitTrue(final String what, final BooleanSupplier condition) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out: " + what);
            }
            LockSupport.parkNanos(10_000_000L);
        }
    }

    private static void logOn(final ResumingOrderEntryClient owner, final ConfigurableApplicationContext venue,
            final boolean first) throws Exception {
        venue.getBean(MarketStateManager.class).open();
        registerAccounts(venue);
        int port = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
        if (first) {
            Assertions.assertThat(owner.connect("localhost", port, true, TIMEOUT)).as("logon").isTrue();
        } else {
            Assertions.assertThat(owner.reconnect("localhost", port, TIMEOUT))
                    .as("the owner logs on again, continuing its numbers").isTrue();
        }
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, OWNER, Duration.ofSeconds(10));
    }

    private static ArtioFixTestClient seller(final ConfigurableApplicationContext venue) {
        int port = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, SELLER, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                venue.getBean(MediaDriver.class).aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, SELLER, Duration.ofSeconds(10));
        return client;
    }

    /// Accounts RC_ALPHA (the owner's) and RC_BETA (the seller's), so the two do not self-match.
    private static void registerAccounts(final ConfigurableApplicationContext venue) throws Exception {
        MembershipService membership = venue.getBean(MembershipService.class);
        if (membership.findFirm(1).isEmpty()) {
            membership.createFirm(new NewFirmRequest(1, "pending-request-firm", false), Principal.SYSTEM,
                    "test setup").get();
        }
        if (membership.findAccount(4001).isEmpty()) {
            membership.createAccount(NewAccountRequest.of(4001, 1, "RC_ALPHA"), Principal.SYSTEM, "test setup").get();
        }
        if (membership.findAccount(4002).isEmpty()) {
            membership.createAccount(NewAccountRequest.of(4002, 1, "RC_BETA"), Principal.SYSTEM, "test setup").get();
        }
    }

    private static ConfigurableApplicationContext start(final Paths paths) {
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + SharedPortAllocator.allocate(),
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + paths.commands(),
                "--market.persistence.event-log-path=" + paths.events(),
                "--market.persistence.snapshot-path=" + paths.snapshots(),
                "--market.persistence.session-path=" + paths.sessions(),
                "--market.persistence.enabled=true"));
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
