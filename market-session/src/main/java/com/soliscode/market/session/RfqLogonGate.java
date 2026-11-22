/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0303 (Feature 011 Rule DC-3): the dealers whose quotes are being withdrawn after their
/// disconnect. A dealer's logon is refused until the RFQ engine reports the withdrawal done, so that
/// a new session never quotes on RFQs still settling the old one's quotes. The session layer adds a
/// dealer at its disconnect; the RFQ response poller removes it on the engine's report.
///
/// The report travels on a bounded queue and could be lost, so the gate also opens by itself after a
/// time (by default 10 s): a lost report can delay a dealer, never lock it out.
public final class RfqLogonGate {

    /// How long the gate stays shut without the engine's report.
    static final long DEFAULT_MAX_WAIT_NANOS = 10_000_000_000L;
    private static final Logger LOG = LoggerFactory.getLogger(RfqLogonGate.class);

    private final Map<Integer, Long> pendingSince = new ConcurrentHashMap<>();
    private final long maxWaitNanos;

    /// Creates an empty gate that opens by itself after 10 s.
    public RfqLogonGate() {
        this(DEFAULT_MAX_WAIT_NANOS);
    }

    /// Creates an empty gate.
    ///
    /// @param maxWaitNanosArg how long the gate stays shut without the engine's report
    public RfqLogonGate(final long maxWaitNanosArg) {
        this.maxWaitNanos = maxWaitNanosArg;
    }

    /// The dealer's quotes are being withdrawn.
    ///
    /// @param dealerId the id the RFQ engine knows the dealer by
    public void withdrawing(final int dealerId) {
        pendingSince.put(dealerId, System.nanoTime());
    }

    /// The engine has withdrawn the dealer's quotes.
    ///
    /// @param dealerId the id the RFQ engine knows the dealer by
    public void withdrawn(final int dealerId) {
        pendingSince.remove(dealerId);
    }

    /// Whether the dealer must wait to log on.
    ///
    /// @param dealerId the id the RFQ engine knows the dealer by
    /// @return `true` while its quotes are being withdrawn, at most the gate's longest wait
    public boolean isPending(final int dealerId) {
        Long since = pendingSince.get(dealerId);
        if (since == null) {
            return false;
        }
        if (System.nanoTime() - since < maxWaitNanos) {
            return true;
        }
        pendingSince.remove(dealerId, since);
        LOG.warn("RFQ logon gate opened without the engine's report for dealer {}", dealerId);
        return false;
    }
}
