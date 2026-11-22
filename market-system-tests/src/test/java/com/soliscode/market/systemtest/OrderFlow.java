/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

/// T-0092 — a steady two-sided flow of crossing limit orders for one instrument, a buy from one
/// client and a sell from the other in turn, on a thread of its own; and what the clients' FIX
/// messages say became of each order.
final class OrderFlow implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(OrderFlow.class);

    private final List<String> sent = new ArrayList<>();
    private final AtomicBoolean flowing = new AtomicBoolean(true);
    private final Thread thread;
    private volatile ArtioFixTestClient buyer;
    private volatile boolean held;
    private volatile ArtioFixTestClient seller;

    /// Starts a flow.
    ///
    /// @param buyerArg sends the buys
    /// @param sellerArg sends the sells
    /// @param symbol the instrument
    /// @param interval the time between two orders
    /// @param prefix the orders' ClOrdID prefix
    OrderFlow(final ArtioFixTestClient buyerArg, final ArtioFixTestClient sellerArg, final String symbol,
            final Duration interval, final String prefix) {
        this.buyer = buyerArg;
        this.seller = sellerArg;
        this.thread = new Thread(() -> {
            long next = System.nanoTime();
            int n = 0;
            while (flowing.get()) {
                if (held) {
                    LockSupport.parkNanos(interval.toNanos());
                    continue;
                }
                boolean buy = n % 2 == 0;
                String clOrdId = prefix + "-" + (++n);
                try {
                    (buy ? buyer : seller).send(ArtioNewOrderSingleBuilder.create()
                        .clOrdId(clOrdId).symbol(symbol).side(buy ? '1' : '2').orderType('2').quantity("1")
                        .price("100").build());
                    synchronized (sent) {
                        sent.add(clOrdId);
                    }
                } catch (final RuntimeException notSent) {
                    // The client is not connected (its session process is gone): not an order sent.
                }
                next += interval.toNanos();
                LockSupport.parkNanos(Math.max(0, next - System.nanoTime()));
            }
        }, prefix + "-order-flow");
        thread.setDaemon(true);
        thread.start();
    }

    /// The orders sent so far.
    ///
    /// @return their count
    int sent() {
        synchronized (sent) {
            return sent.size();
        }
    }

    /// T-0269: sends nothing until [#switchTo]: the clients' session process is being lost, and a
    /// test client whose engine has gone must not be sent through (orders sent then are not
    /// counted anyway: the outcome is from the switch on).
    void hold() {
        held = true;
    }

    /// Sends the next orders through other clients (they reconnected elsewhere).
    ///
    /// @param buyerArg sends the buys from now on
    /// @param sellerArg sends the sells from now on
    void switchTo(final ArtioFixTestClient buyerArg, final ArtioFixTestClient sellerArg) {
        this.buyer = buyerArg;
        this.seller = sellerArg;
        this.held = false;
    }

    /// Stops the flow, and waits for the stragglers' reports.
    ///
    /// @param settle how long to wait for the last reports
    /// @throws InterruptedException if interrupted
    void stop(final Duration settle) throws InterruptedException {
        flowing.set(false);
        thread.join();
        LockSupport.parkNanos(settle.toNanos());
    }

    @Override
    public void close() {
        flowing.set(false);
    }

    /// What became of the orders sent from `from` on (by their position), from the messages of the
    /// given clients.
    ///
    /// @param from the first order to judge, by its position in the flow
    /// @param clients the clients whose messages to read
    /// @return the outcome
    Outcome outcome(final int from, final List<ArtioFixTestClient> clients) {
        List<String> orders;
        synchronized (sent) {
            orders = List.copyOf(sent.subList(from, sent.size()));
        }
        Map<String, Character> first = new HashMap<>();
        Map<String, Integer> tradeReports = new HashMap<>();
        int markedReports = 0;
        Map<String, List<FixView>> reports = new HashMap<>();
        for (final ArtioFixTestClient client : clients) {
            for (final FixView message : client.capturedMessages()) {
                if (!message.isSetField(FixTags.CL_ORD_ID) || !message.isSetField(FixTags.EXEC_TYPE)) {
                    continue;
                }
                String clOrdId = message.getString(FixTags.CL_ORD_ID);
                char execType = message.getChar(FixTags.EXEC_TYPE);
                first.putIfAbsent(clOrdId, execType);
                reports.computeIfAbsent(clOrdId, id -> new ArrayList<>()).add(message);
                // T-0269 (ADR 043): a report sent again across a session failover is marked as such
                // (PossDupFlag or PossResend); the participant drops it by its ExecID.
                boolean marked = (message.isSetField(43) && message.getChar(43) == 'Y')
                    || (message.isSetField(97) && message.getChar(97) == 'Y');
                if (marked) {
                    markedReports++;
                }
                if (execType == 'F' && message.isSetField(FixTags.TRADE_REPORT_ID) && !marked) {
                    tradeReports.merge(message.getString(FixTags.TRADE_REPORT_ID), 1, Integer::sum);
                }
            }
        }
        List<String> lost = orders.stream().filter(id -> !first.containsKey(id)).toList();
        List<String> rejected = orders.stream().filter(id -> first.get(id) != null && first.get(id) == '8').toList();
        List<String> outOfOrder = orders.stream().filter(id -> first.containsKey(id) && !inOrder(reports.get(id)))
            .toList();
        List<String> duplicated = tradeReports.entrySet().stream().filter(e -> e.getValue() > 2)
            .map(Map.Entry::getKey).toList();
        if (markedReports > 0) {
            LOG.info("{} reports marked PossDupFlag or PossResend (sent again across a failover)", markedReports);
        }
        return new Outcome(orders.size(), lost, rejected, outOfOrder, duplicated, tradeReports.size());
    }

    /// An order's reports, in the order received: new first, then a cumulative quantity that never
    /// falls.
    private static boolean inOrder(final @Nullable List<FixView> reports) {
        if (reports == null || reports.isEmpty() || reports.get(0).getChar(FixTags.EXEC_TYPE) != '0') {
            return false;
        }
        double cumulative = 0;
        for (final FixView report : reports) {
            if (report.isSetField(FixTags.CUM_QTY)) {
                double next = report.getDouble(FixTags.CUM_QTY);
                if (next < cumulative) {
                    return false;
                }
                cumulative = next;
            }
        }
        return true;
    }

    /// What became of a flow's orders.
    ///
    /// @param orders how many were judged
    /// @param lost those never acknowledged nor rejected
    /// @param rejected those rejected
    /// @param outOfOrder those whose reports came out of order
    /// @param duplicated trade report ids seen more than once on a side, unmarked (a report marked
    ///        `PossDupFlag=Y` or `PossResend=Y` may repeat one)
    /// @param trades the trades seen
    record Outcome(int orders, List<String> lost, List<String> rejected, List<String> outOfOrder,
            List<String> duplicated, int trades) {
    }
}
