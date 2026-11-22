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
import com.soliscode.market.session.EventLogCatchUpReader;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextLogWriter;
import com.soliscode.market.session.OrderContextStore;

/// Drives the cross-process restart recovery sequence: replays
/// the durable `OrderContextStore` log to rebuild session-side
/// state, then runs `EventLogCatchUpReader.catchUp()` to bring
/// fill tracking forward from the watermark. Beans depending on
/// the session-side recovery being complete declare
/// `@DependsOn("sessionContextRecoveryHook")` so Spring
/// constructs this hook (and runs the replay sequence in its
/// constructor) before they are instantiated.
///
/// When `market.persistence.enabled=false` the writer and
/// catch-up reader beans do not exist; the hook is constructed
/// with both null and is a no-op so `@DependsOn` callers do not
/// need to know whether persistence is enabled.
///
/// Ordering rationale (persistence-enabled case):
///   1. `OrderContextStore.replay()` — rebuild full session-side
///      context state (including senderCompID per F-035 / T1-5)
///      from the durable PUT/REMOVE/UPDATE_CLORDID log. The
///      writer itself is attached upstream by
///      `PersistenceConfiguration.orderContextLogWriter` so the
///      `OrderContextLogWriter` parameter on this hook is used
///      only as a presence signal indicating persistence is
///      enabled.
///   2. `EventLogCatchUpReader.catchUp()` — scan the matching
///      event log from the watermark forward and apply fills
///      against the now-populated contexts.
///
/// See ADR 020 (`docs/system-design/system/decisions/020-ownership-identity-across-restart.md`).
public final class SessionContextRecoveryHook {

    private static final Logger LOG = LoggerFactory.getLogger(SessionContextRecoveryHook.class);

    private final boolean persistenceEnabled;
    private final EventLogCatchUpReader.@Nullable CatchUpResult catchUpResult;

    /// Runs the session-side recovery sequence when both writer
    /// (presence signal — actual `setLogWriter` is upstream) and
    /// reader are present, otherwise no-ops.
    ///
    /// @param store           the session-layer order context store
    /// @param writer          durable Chronicle-Queue-backed writer (null when persistence disabled)
    /// @param eventLogCatchUp matching event-log catch-up reader (null when persistence disabled)
    /// @param marketAcceptor  Artio market acceptor (null in relay processes)
    /// @param gtdExpiryMonitor the good-till-date expiry monitor (null where there is none)
    public SessionContextRecoveryHook(
            final OrderContextStore store,
            final @Nullable OrderContextLogWriter writer,
            final @Nullable EventLogCatchUpReader eventLogCatchUp,
            final @Nullable ArtioMarketAcceptor marketAcceptor,
            final @Nullable GtdExpiryMonitor gtdExpiryMonitor) {
        this(store, writer, eventLogCatchUp, marketAcceptor, gtdExpiryMonitor, null, VenueClock.SYSTEM);
    }

    /// As above, with the schedules and the calendar, so that good-till-date orders whose last
    /// close passed while the venue was down are expired before logons too (T-0242).
    ///
    /// @param store           the session-layer order context store
    /// @param writer          durable Chronicle-Queue-backed writer (null when persistence disabled)
    /// @param eventLogCatchUp matching event-log catch-up reader (null when persistence disabled)
    /// @param marketAcceptor  Artio market acceptor (null in relay processes)
    /// @param gtdExpiryMonitor the good-till-date expiry monitor (null where there is none)
    /// @param tradingSessions the schedules and the trading calendar (null where there are none)
    /// @param venueClock      the venue clock
    public SessionContextRecoveryHook(
            final OrderContextStore store,
            final @Nullable OrderContextLogWriter writer,
            final @Nullable EventLogCatchUpReader eventLogCatchUp,
            final @Nullable ArtioMarketAcceptor marketAcceptor,
            final @Nullable GtdExpiryMonitor gtdExpiryMonitor,
            final @Nullable TradingSessions tradingSessions,
            final VenueClock venueClock) {
        this.persistenceEnabled = (writer != null && eventLogCatchUp != null);
        if (writer != null && eventLogCatchUp != null) {
            store.replay();
            LOG.info("OrderContextStore replay complete: size={}", store.size());
            EventLogCatchUpReader.CatchUpResult result = eventLogCatchUp.catchUp();
            LOG.info("EventLog catch-up complete: events={}, highWatermark={}",
                    result.eventCount(), result.highWatermark());
            this.catchUpResult = result;
        } else {
            LOG.info("Session context recovery hook: persistence disabled, skipping replay");
            this.catchUpResult = null;
        }
        // Recovery is complete once replay+catch-up finish (persistence
        // enabled) or trivially when there is nothing to replay (disabled).
        // In Topology A the acceptor initialises this flag to true at
        // construction; here we flip it for B/C deployments where the
        // session JVM otherwise rejects FIX logons with
        // "Recovery in progress". `marketAcceptor` is null on the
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

    /// Whether the recovery sequence ran (true iff both writer and reader were present).
    /// Visible for the wiring smoke test.
    ///
    /// @return `true` when persistence was enabled at construction time
    public boolean persistenceEnabled() {
        return persistenceEnabled;
    }

    /// The startup event-log catch-up's result — the replay that rebuilds session state after a
    /// restart. Visible for recovery tests.
    ///
    /// @return the result, or `null` when persistence is disabled
    public EventLogCatchUpReader.@Nullable CatchUpResult catchUpResult() {
        return catchUpResult;
    }
}
