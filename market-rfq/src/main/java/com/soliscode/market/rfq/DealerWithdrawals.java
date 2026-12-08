/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntConsumer;

/// Feature 011 Rule DC-3, ADR 065 (section 6): a dealer that disconnected with `rfq-cancel-on-disconnect`
/// is told withdrawn (`WITHDRAWALS_DONE`, which opens its logon gate) only once every withdrawal of its live
/// quotes is applied; one of a quote a pending risk check holds waits for the check's answer.
///
/// Thread safety: the RFQ consumer thread only.
final class DealerWithdrawals {

    /// The withdrawals still waiting, by participant number.
    private final Map<Integer, Integer> waiting = new TreeMap<>();
    private final IntConsumer done;

    /// Creates the tracker.
    ///
    /// @param doneArg journals a dealer's `WITHDRAWALS_DONE`
    DealerWithdrawals(final IntConsumer doneArg) {
        this.done = doneArg;
    }

    /// The dealer disconnected with its quotes withdrawn, `deferred` of them waiting for a check; done now
    /// when none waits (nor any of an earlier disconnect).
    ///
    /// @param participant the dealer
    /// @param deferred how many withdrawals wait
    void disconnected(final int participant, final int deferred) {
        if (deferred > 0) {
            waiting.merge(participant, deferred, Integer::sum);
        } else if (!waiting.containsKey(participant)) {
            done.accept(participant);
        }
    }

    /// A withdrawal that waited was applied, or its RFQ ended; the dealer's last is done.
    ///
    /// @param participant the dealer
    void applied(final int participant) {
        Integer left = waiting.get(participant);
        if (left == null) {
            return;
        }
        if (left > 1) {
            waiting.put(participant, left - 1);
        } else {
            waiting.remove(participant);
            done.accept(participant);
        }
    }

    /// The withdrawals waiting, by dealer; the tests' replay check compares it.
    @Override
    public String toString() {
        return waiting.toString();
    }

    /// ADR 066 (T-0614, section 4): writes the withdrawals waiting, by dealer.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        out.putInt(waiting.size());
        waiting.forEach((dealer, left) -> {
            out.putInt(dealer);
            out.putInt(left);
        });
    }

    /// ADR 066: reads what [#write] wrote.
    ///
    /// @param in the snapshot
    void read(final SnapshotIn in) {
        waiting.clear();
        int n = in.getInt();
        for (int i = 0; i < n; i++) {
            waiting.put(in.getInt(), in.getInt());
        }
    }
}
