/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0269 (ADR 043) — an order flow over two order-entry sessions that outlive their connections
/// ([ResumingOrderEntryClient]), for a failover of the session process: a buyer and a seller each
/// send an order every interval at the same price, so each pair trades. The flow does not stop
/// when the session process is lost: its orders are numbered and kept, and the venue asks for them
/// when the sessions resume. [#reconnect] logs both on again without a reset.
///
/// [#assertUnharmed] checks what a participant of a venue whose sessions survive a failover sees:
/// the sessions resumed (one reset logon, then one that continued the numbers; no message below
/// the next expected number unless marked a possible duplicate), every order acknowledged and
/// none refused, every order filled but at most the last of each side, each side's fills alike,
/// and no `ExecutionReport` received twice unless the repeat is marked `PossDupFlag=Y` or
/// `PossResend=Y`.
final class ResumingOrderFlow implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ResumingOrderFlow.class);

    private final String host;
    private final int port;
    private final String symbol;
    private final Duration interval;
    private final ResumingOrderEntryClient buyer;
    private final ResumingOrderEntryClient seller;
    private final List<String> buys = new CopyOnWriteArrayList<>();
    private final List<String> sells = new CopyOnWriteArrayList<>();
    private volatile boolean running = true;
    private final Thread sender;

    /// Logs both sessions on (with a reset), past the per-logon window, and starts the flow.
    ///
    /// @param hostArg the venue's host
    /// @param portArg its order-entry port
    /// @param symbolArg the instrument
    /// @param intervalArg how often each side sends an order
    /// @param timeout how long to wait for each logon
    ResumingOrderFlow(final String hostArg, final int portArg, final String symbolArg, final Duration intervalArg,
            final Duration timeout) {
        this.host = hostArg;
        this.port = portArg;
        this.symbol = symbolArg;
        this.interval = intervalArg;
        this.buyer = new ResumingOrderEntryClient("TESTOE1", "TESTMARKET");
        this.seller = new ResumingOrderEntryClient("TESTOE2", "TESTMARKET");
        for (final ResumingOrderEntryClient client : List.of(buyer, seller)) {
            // Past the per-logon window (T-0123) before an order is written.
            client.writeDelay(Duration.ofSeconds(1));
            assertThat(client.connect(host, port, true, timeout)).as("logon").isTrue();
            warmUp(client);
        }
        this.sender = new Thread(this::send, "resuming-order-flow");
        sender.setDaemon(true);
        sender.start();
    }

    /// The buyer's session.
    ///
    /// @return the client
    ResumingOrderEntryClient buyer() {
        return buyer;
    }

    /// The seller's session.
    ///
    /// @return the client
    ResumingOrderEntryClient seller() {
        return seller;
    }

    /// Orders each side has sent.
    ///
    /// @return the count
    int sent() {
        return buys.size();
    }

    /// Both sessions log on again, continuing their numbers; each first forgets the last
    /// `forget` messages it received (as if they had been lost with the connection), so that the
    /// venue sends them again.
    ///
    /// @param forget how many received messages to forget
    /// @param timeout how long to keep trying
    void reconnect(final int forget, final Duration timeout) {
        for (final ResumingOrderEntryClient client : List.of(buyer, seller)) {
            client.close();
            client.sequenceNumbers(client.nextOutbound(), Math.max(1, client.expectedInbound() - forget));
            assertThat(client.reconnect(host, port, timeout)).as("resumed logon").isTrue();
        }
    }

    /// Stops sending, and waits for the last reports.
    ///
    /// @param settle how long to wait
    void stop(final Duration settle) {
        running = false;
        try {
            sender.join(5_000L);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        LockSupport.parkNanos(settle.toNanos());
    }

    /// Checks the flow (see the class).
    ///
    /// @param scenario what happened, for the messages
    void assertUnharmed(final String scenario) {
        for (final ResumingOrderEntryClient client : List.of(buyer, seller)) {
            String who = scenario + " (" + (client == buyer ? "buyer" : "seller") + ")";
            assertThat(client.logons()).as(who + ": logons (reset, then resumed)").isEqualTo(2);
            assertThat(client.sequenceErrors()).as(who + ": messages below the next expected number").isZero();
            assertThat(client.unmarkedRepeats()).as(who + ": reports received twice, unmarked").isEmpty();
        }
        assertOrders(buyer, buys, scenario + " (buyer)");
        assertOrders(seller, sells, scenario + " (seller)");
        assertThat(fills(buyer)).as(scenario + ": the buyer's fills and the seller's").isEqualTo(fills(seller));
        LOG.info("{}: {} orders each side, {} fills each side; buyer {} resend requests, {} gap fills, {} marked; "
                + "seller {} resend requests, {} gap fills, {} marked", scenario, buys.size(), fills(buyer),
                buyer.resendRequests(), buyer.gapFills(), marked(buyer), seller.resendRequests(), seller.gapFills(),
                marked(seller));
    }

    /// Reports marked as possibly received before.
    ///
    /// @param client the session
    /// @return the count
    static long marked(final ResumingOrderEntryClient client) {
        return client.executionReports().stream().filter(ResumingOrderEntryClient.Report::marked).count();
    }

    @Override
    public void close() {
        running = false;
        buyer.close();
        seller.close();
    }

    private void assertOrders(final ResumingOrderEntryClient client, final List<String> orders, final String who) {
        List<String> unacknowledged = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        List<String> unfilled = new ArrayList<>();
        for (final String clOrdId : orders) {
            List<ResumingOrderEntryClient.Report> reports = client.reportsOf(clOrdId);
            if (reports.stream().noneMatch(r -> r.execType() == '0')) {
                unacknowledged.add(clOrdId);
            }
            if (reports.stream().anyMatch(r -> r.execType() == '8')) {
                refused.add(clOrdId);
            }
            if (reports.stream().noneMatch(r -> r.execType() == 'F' || r.execType() == '2')) {
                unfilled.add(clOrdId);
            }
        }
        assertThat(orders).as(who + ": orders sent").isNotEmpty();
        assertThat(unacknowledged).as(who + ": orders never acknowledged").isEmpty();
        assertThat(refused).as(who + ": orders refused").isEmpty();
        assertThat(unfilled).as(who + ": orders never filled (the last may rest)").hasSizeLessThanOrEqualTo(1);
    }

    private static int fills(final ResumingOrderEntryClient client) {
        Set<String> execIds = new HashSet<>();
        for (final ResumingOrderEntryClient.Report report : client.executionReports()) {
            if (report.execType() == 'F' || report.execType() == '2') {
                execIds.add(report.execId());
            }
        }
        return execIds.size();
    }

    private void send() {
        long next = System.nanoTime();
        int n = 0;
        while (running) {
            n++;
            String buy = "B-" + n;
            String sell = "S-" + n;
            buys.add(buy);
            buyer.send(order(buy, '1'));
            sells.add(sell);
            seller.send(order(sell, '2'));
            next += interval.toNanos();
            long wait = next - System.nanoTime();
            if (wait > 0) {
                LockSupport.parkNanos(wait);
            }
        }
    }

    private Encoder order(final String clOrdId, final char side) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol(symbol).side(side).orderType('2')
            .quantity("1").price("50").build();
    }

    /// Past the session's per-logon window (T-0123): an order above the instrument's top price,
    /// refused, until its report arrives.
    private void warmUp(final ResumingOrderEntryClient client) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            String clOrdId = "warm-up-" + attempt + "-" + System.nanoTime();
            client.send(ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol(symbol).side('1').orderType('2')
                .quantity("1").price("101").build());
            if (client.awaitReport(clOrdId, '8', Duration.ofSeconds(10)) != null) {
                return;
            }
            LOG.warn("Warm-up order {} not answered (T-0123 logon window)", clOrdId);
        }
        throw new IllegalStateException("no warm-up order answered");
    }
}
