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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingCommandLogger;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import uk.co.real_logic.artio.builder.Encoder;

/// T-0404 — a command matching logged before a stop, and did not get to apply, is applied by
/// recovery with its events written, so the participant gets its reports after the restart, once.
///
/// Each test stops matching on the real path: a command-logger decorator ([StopAfterLogging]) lets
/// the command's log append happen and then stops the matching thread before it applies it, as a
/// process stopping between the two would. The venue is closed and started again on the same paths;
/// its recovery applies the command and writes its events, which the session layer reports, held
/// for the participant offline until it logs on again with its numbers. A second restart sends
/// nothing again.
@Tag("system")
class MissingEventsRestartSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String OWNER = "ARTIORCCLIENT1";
    private static final String SELLER = "ARTIORCCLIENT2";
    private static final long DERIVED_EXEC_ID = 1L << 62;

    /// The venue's logs, kept across its restarts.
    private record Paths(String commands, String events, String snapshots, String sessions) {
        static Paths create(final String prefix) throws Exception {
            Path dir = Files.createTempDirectory(prefix);
            return new Paths(dir + "/commands", dir + "/events", dir + "/snapshots", dir + "/sessions");
        }
    }

    @Test
    @DisplayName("a cancel logged and not applied before a stop is confirmed after the restart, once")
    void aCancelLoggedAndNotAppliedIsConfirmedAfterTheRestart() throws Exception {
        Paths paths = Paths.create("me-cancel-");
        String orderId = id();
        String cancelId = id();
        ResumingOrderEntryClient owner = new ResumingOrderEntryClient(OWNER, ACCEPTOR_COMP_ID);
        try {
            ConfigurableApplicationContext venue = start(paths, true);
            try {
                logOn(owner, OWNER, venue, true);
                owner.send(limit(orderId, '1', "RC_ALPHA"));
                Assertions.assertThat(owner.awaitReport(orderId, '0', TIMEOUT)).as("the order rests").isNotNull();
                StopAfterLogging.arm(CommandType.CANCEL);
                owner.send(ArtioOrderCancelRequestBuilder.create().origClOrdId(orderId).clOrdId(cancelId)
                        .symbol("AAPL").side('1').build());
                awaitTrue("matching logs the cancel and stops", StopAfterLogging::fired);
                LockSupport.parkNanos(500_000_000L);
                Assertions.assertThat(owner.reportsOf(cancelId)).as("no confirmation before the stop").isEmpty();
                owner.logout();
            } finally {
                StopAfterLogging.disarm();
                venue.close();
            }

            venue = start(paths, false);
            try {
                logOn(owner, OWNER, venue, false);
                ResumingOrderEntryClient.Report cancelled = owner.awaitReport(cancelId, '4', TIMEOUT);
                Assertions.assertThat(cancelled).as("the cancel's confirmation, after the restart").isNotNull();
                Assertions.assertThat(cancelled.view().getString(41)).as("OrigClOrdID").isEqualTo(orderId);
                Assertions.assertThat(cancelled.execId()).as("the ExecID its journal position gives")
                        .isEqualTo(derivedExecId(venue, ExecType.CANCELLED));
                LockSupport.parkNanos(500_000_000L);
                Assertions.assertThat(owner.reportsOf(cancelId)).as("once").hasSize(1);
                Assertions.assertThat(owner.sequenceErrors()).isZero();
                owner.logout();
            } finally {
                venue.close();
            }

            venue = start(paths, false);
            try {
                logOn(owner, OWNER, venue, false);
                LockSupport.parkNanos(1_000_000_000L);
                Assertions.assertThat(owner.reportsOf(cancelId)).as("nothing again after a second restart")
                        .hasSize(1);
                owner.logout();
            } finally {
                venue.close();
            }
        } finally {
            owner.close();
        }
    }

    @Test
    @DisplayName("an order logged and not applied before a stop is filled after the restart, both sides once")
    void anOrderLoggedAndNotAppliedIsFilledAfterTheRestart() throws Exception {
        Paths paths = Paths.create("me-cross-");
        String buyId = id();
        String sellId = id();
        ResumingOrderEntryClient owner = new ResumingOrderEntryClient(OWNER, ACCEPTOR_COMP_ID);
        ResumingOrderEntryClient seller = new ResumingOrderEntryClient(SELLER, ACCEPTOR_COMP_ID);
        try {
            ConfigurableApplicationContext venue = start(paths, true);
            try {
                logOn(owner, OWNER, venue, true);
                logOn(seller, SELLER, venue, true);
                owner.send(limit(buyId, '1', "RC_ALPHA"));
                Assertions.assertThat(owner.awaitReport(buyId, '0', TIMEOUT)).as("the bid rests").isNotNull();
                StopAfterLogging.arm(CommandType.NEW_ORDER);
                seller.send(limit(sellId, '2', "RC_BETA"));
                awaitTrue("matching logs the crossing order and stops", StopAfterLogging::fired);
                LockSupport.parkNanos(500_000_000L);
                Assertions.assertThat(seller.reportsOf(sellId)).as("nothing before the stop").isEmpty();
                owner.logout();
                seller.logout();
            } finally {
                StopAfterLogging.disarm();
                venue.close();
            }

            venue = start(paths, false);
            try {
                logOn(owner, OWNER, venue, false);
                logOn(seller, SELLER, venue, false);
                Assertions.assertThat(owner.awaitReport(buyId, 'F', TIMEOUT)).as("the bid's fill").isNotNull();
                Assertions.assertThat(seller.awaitReport(sellId, '0', TIMEOUT)).as("the sell's ack").isNotNull();
                Assertions.assertThat(seller.awaitReport(sellId, 'F', TIMEOUT)).as("the sell's fill").isNotNull();
                LockSupport.parkNanos(500_000_000L);
                Assertions.assertThat(owner.reportsOf(buyId)).extracting(ResumingOrderEntryClient.Report::execType)
                        .as("the bid: its ack before the stop, its fill after, once").containsExactly('0', 'F');
                Assertions.assertThat(seller.reportsOf(sellId))
                        .extracting(ResumingOrderEntryClient.Report::execType)
                        .as("the sell: ack and fill, once").containsExactly('0', 'F');
                owner.logout();
                seller.logout();
            } finally {
                venue.close();
            }
        } finally {
            owner.close();
            seller.close();
        }
    }

    /// Wraps the venue's command logger: once armed for a command type, the next such command is
    /// logged and then matching stops (its thread ends with [Stop]) before it is applied. Every
    /// later `log()` stops as well, before logging: the matching loop numbers a command one past the
    /// last applied, so a command logged after it would take the same sequence number.
    @Configuration(proxyBeanMethods = false)
    static class StopAfterLogging {

        private static final AtomicInteger ARMED = new AtomicInteger(-1);
        private static final AtomicBoolean FIRED = new AtomicBoolean();

        static void arm(final CommandType type) {
            FIRED.set(false);
            ARMED.set(type.wireValue());
        }

        static void disarm() {
            ARMED.set(-1);
            FIRED.set(false);
        }

        static boolean fired() {
            return FIRED.get();
        }

        @Bean
        static BeanPostProcessor stopAfterLoggingDecorator() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(final Object bean, final String beanName) {
                    return bean instanceof MatchingCommandLogger logger ? new Decorator(logger) : bean;
                }
            };
        }

        /// The decorator.
        private record Decorator(MatchingCommandLogger delegate) implements MatchingCommandLogger, AutoCloseable {
            @Override
            public void log(final long seqNo, final MatchingCommand command) {
                if (FIRED.get()) {
                    throw new Stop();
                }
                delegate.log(seqNo, command);
                if (command.commandType() == ARMED.get()) {
                    FIRED.set(true);
                    throw new Stop();
                }
            }

            @Override
            public void close() throws Exception {
                if (delegate instanceof AutoCloseable closeable) {
                    closeable.close();
                }
            }
        }
    }

    /// The matching thread's end, as a stop would leave it: an `Error`, which its loop does not catch.
    private static final class Stop extends Error {
        private static final long serialVersionUID = 1L;

        Stop() {
            super("test: matching stops after logging the command");
        }
    }

    /// The `ExecID` of the journal's only execution report of `execType`: derived from its position.
    private static String derivedExecId(final ConfigurableApplicationContext venue, final ExecType execType) {
        EventLogTailer journal = venue.getBean(EventLogTailerSupplier.class).openAt(0L);
        try {
            List<Long> ids = new ArrayList<>();
            MatchingEvent event;
            while ((event = journal.poll()) != null) {
                if (event.eventType() == EventType.EXEC_REPORT.wireValue()
                        && event.execType() == execType.wireValue()) {
                    ids.add(event.streamEventId());
                }
            }
            Assertions.assertThat(ids).as("one %s in the journal", execType).hasSize(1);
            return Long.toString(DERIVED_EXEC_ID | ids.get(0));
        } finally {
            journal.close();
        }
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 12);
    }

    private static Encoder limit(final String clOrdId, final char side, final String account) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2')
                .quantity("10").price("1").account(account).build();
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

    private static void logOn(final ResumingOrderEntryClient client, final String compId,
            final ConfigurableApplicationContext venue, final boolean first) throws Exception {
        venue.getBean(MarketStateManager.class).open();
        registerAccounts(venue);
        int port = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
        if (first) {
            Assertions.assertThat(client.connect("localhost", port, true, TIMEOUT)).as("logon").isTrue();
        } else {
            Assertions.assertThat(client.reconnect("localhost", port, TIMEOUT))
                    .as("logs on again, continuing its numbers").isTrue();
        }
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, compId, Duration.ofSeconds(10));
    }

    /// Accounts RC_ALPHA (the owner's) and RC_BETA (the seller's), so the two do not self-match.
    private static void registerAccounts(final ConfigurableApplicationContext venue) throws Exception {
        MembershipService membership = venue.getBean(MembershipService.class);
        if (membership.findFirm(1).isEmpty()) {
            membership.createFirm(new NewFirmRequest(1, "missing-events-firm", false), Principal.SYSTEM,
                    "test setup").get();
        }
        if (membership.findAccount(4001).isEmpty()) {
            membership.createAccount(NewAccountRequest.of(4001, 1, "RC_ALPHA"), Principal.SYSTEM, "test setup").get();
        }
        if (membership.findAccount(4002).isEmpty()) {
            membership.createAccount(NewAccountRequest.of(4002, 1, "RC_BETA"), Principal.SYSTEM, "test setup").get();
        }
    }

    private static ConfigurableApplicationContext start(final Paths paths, final boolean withStop) {
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + SharedPortAllocator.allocate(),
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + paths.commands(),
                "--market.persistence.event-log-path=" + paths.events(),
                "--market.persistence.snapshot-path=" + paths.snapshots(),
                "--market.persistence.session-path=" + paths.sessions(),
                "--market.persistence.enabled=true"));
        SpringApplicationBuilder builder = withStop
                ? new SpringApplicationBuilder(MarketApplication.class, StopAfterLogging.class)
                : new SpringApplicationBuilder(MarketApplication.class);
        return builder
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
