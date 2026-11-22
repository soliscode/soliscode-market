/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.FixView;

/// The execution reports the mass-operation latency tests count: the NEW acknowledgements of a
/// resting batch, and the cancels a mass cancel sends for it.
public final class MassCancelReports {

    private static final long TAIL_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    private MassCancelReports() {
    }

    /// The cancels of a batch seen so far.
    ///
    /// @param count how many of the batch's orders have a cancel report
    /// @param lastArrivalNs the latest arrival time among them, or 0 for none
    public record Tail(int count, long lastArrivalNs) {
    }

    /// Counts the NEW execution reports (`150=0`) captured for the orders whose ClOrdID starts with
    /// a prefix.
    ///
    /// @param client the order-entry client
    /// @param prefix the batch's ClOrdID prefix
    /// @return how many were captured
    public static int countAcceptedNew(final FixTestClient client, final String prefix) {
        int accepted = 0;
        for (final FixView m : client.capturedMessages()) {
            if (isExecReportOfType(m, '0') && m.getString(FixTags.CL_ORD_ID).startsWith(prefix)) {
                accepted++;
            }
        }
        return accepted;
    }

    /// Waits until every order of a batch has a cancel execution report (`150=4`), or the timeout
    /// passes, polling every 2 ms.
    ///
    /// @param client the order-entry client
    /// @param prefix the batch's ClOrdID prefix
    /// @param expected the batch's size
    /// @param timeout how long to wait
    /// @return the cancels seen at the last poll
    public static Tail awaitCancels(final FixTestClient client, final String prefix, final int expected,
            final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        Tail tail = new Tail(0, 0);
        while (tail.count() < expected && System.nanoTime() < deadline) {
            tail = cancels(client, prefix);
            if (tail.count() < expected) {
                LockSupport.parkNanos(TAIL_POLL_NANOS);
            }
        }
        return tail;
    }

    private static Tail cancels(final FixTestClient client, final String prefix) {
        int count = 0;
        long lastArrivalNs = 0;
        for (final FixView m : client.capturedMessages()) {
            if (!isExecReportOfType(m, '4')) {
                continue;
            }
            String clOrdId = m.getString(FixTags.CL_ORD_ID);
            if (clOrdId.startsWith(prefix)) {
                count++;
                lastArrivalNs = Math.max(lastArrivalNs, arrival(client, clOrdId));
            }
        }
        return new Tail(count, lastArrivalNs);
    }

    private static long arrival(final FixTestClient client, final String clOrdId) {
        Long arrivalNs = client.arrivalTimeNs(clOrdId);
        return arrivalNs == null ? 0 : arrivalNs;
    }

    private static boolean isExecReportOfType(final FixView m, final char execType) {
        return "8".equals(m.msgType())
                && m.isSetField(FixTags.EXEC_TYPE)
                && m.getChar(FixTags.EXEC_TYPE) == execType
                && m.isSetField(FixTags.CL_ORD_ID);
    }
}
