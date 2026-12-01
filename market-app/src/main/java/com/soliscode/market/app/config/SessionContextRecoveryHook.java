/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;

/// The second of the two steps of a session process's recovery (ADR 020), after
/// [OrderContextRecovery] and, where the process has RFQ, the RFQ response poller's catch-up:
///   1. the event log's catch-up is completed: its last-trade updates are applied, after RFQ's, and
///      the outbound poller may read (T-0182);
///   2. the good-till-date orders are registered for expiry, and the overdue ones are expired;
///   3. the order ids start after the recovered orders', and the Logon gate opens.
///
/// The outbound poller does not depend on this bean, only on the first step's: it waits for 1.
/// Without persistence, the hook only does 2 and 3.
///
/// See ADR 020 (`docs/system-design/system/decisions/020-ownership-identity-across-restart.md`).
public final class SessionContextRecoveryHook {

    private static final Logger LOG = LoggerFactory.getLogger(SessionContextRecoveryHook.class);

    /// Completes the recovery.
    ///
    /// @param recovery        the first step, done
    /// @param store           the session-layer order context store
    /// @param marketAcceptor  Artio market acceptor (null in relay processes)
    /// @param gtdExpiryMonitor the good-till-date expiry monitor (null where there is none)
    public SessionContextRecoveryHook(
            final OrderContextRecovery recovery,
            final OrderContextStore store,
            final @Nullable ArtioMarketAcceptor marketAcceptor,
            final @Nullable GtdExpiryMonitor gtdExpiryMonitor) {
        this(recovery, store, marketAcceptor, gtdExpiryMonitor, null, VenueClock.SYSTEM);
    }

    /// As above, with the schedules and the calendar, so that good-till-date orders whose last
    /// close passed while the venue was down are expired before logons too (T-0242).
    ///
    /// @param recovery        the first step, done
    /// @param store           the session-layer order context store
    /// @param marketAcceptor  Artio market acceptor (null in relay processes)
    /// @param gtdExpiryMonitor the good-till-date expiry monitor (null where there is none)
    /// @param tradingSessions the schedules and the trading calendar (null where there are none)
    /// @param venueClock      the venue clock
    public SessionContextRecoveryHook(
            final OrderContextRecovery recovery,
            final OrderContextStore store,
            final @Nullable ArtioMarketAcceptor marketAcceptor,
            final @Nullable GtdExpiryMonitor gtdExpiryMonitor,
            final @Nullable TradingSessions tradingSessions,
            final VenueClock venueClock) {
        recovery.complete();
        // Recovery is complete once replay+catch-up finish (persistence
        // enabled) or trivially when there is nothing to replay (disabled).
        // With an in-process matching transport and no persistence, the
        // acceptor starts with this flag true; anywhere else (Topologies
        // B and C with persistence among them, T-0182) it starts false,
        // and logons are refused until it is set here. `marketAcceptor` is null on the
        // matching-only profile narrowing — in that case there is no
        // FIX listener to unblock.
        // T-0230 / T-0236 (F-009 Rule P-20): the recovered good-till-date orders are registered
        // for expiry again, and those already past their expiry are expired now. Logons are held
        // until each of those expiries is confirmed: the hold is in place before the recovery
        // flag below opens the gate.
        // T-0251: registered and expired as one step. The monitor's thread is already running, and
        // an overdue order it took between the two was expired without holding logons.
        if (gtdExpiryMonitor != null) {
            if (marketAcceptor != null) {
                marketAcceptor.setOverdueExpiryHold(gtdExpiryMonitor::overdueExpiryPending);
            }
            List<MutableOrderContext> recovered = new ArrayList<>();
            for (final long orderId : store.orderIdsByTimeInForce(TimeInForce.GTD.wireValue())) {
                MutableOrderContext ctx = store.get(orderId);
                if (ctx != null) {
                    recovered.add(ctx);
                }
            }
            // T-0242: also the orders whose last close passed while the venue was down.
            final TradingSessions sessions = tradingSessions;
            final Instant now = Instant.ofEpochMilli(venueClock.millis());
            gtdExpiryMonitor.recover(recovered, instrumentId -> sessions != null
                    && sessions.stateAt(instrumentId, now).state() == TradingState.CLOSED);
        }
        if (marketAcceptor != null) {
            // Re-seed the orderId allocator past every recovered order so
            // the first post-restart order cannot reuse a recovered
            // order's orderId (both intSessionId and the counter otherwise
            // reset to their initial values on restart — T-0056).
            marketAcceptor.seedOrderIdCounter(store.maxOrderIdCounter() + 1);
            marketAcceptor.setRecoveryComplete();
            LOG.info("MarketAcceptor recovery flag set; FIX logons now accepted");
        }
    }
}
