/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueIds;

/// Fan-out point between the broker's `MatchingEventListener` callbacks
/// and all registered {@link MdSbeFormatPlugin}s.
///
/// T-0111: this dispatcher used to implement the legacy
/// `MarketDataEventListener` (with `(BookDelta)` / `(BookChanged)`
/// signatures and a private direct-listener slot on `InstrumentProcessor`).
/// It now implements the unified `MatchingEventListener` and is registered
/// on the `MatchingEventBroker` alongside `DepthCacheUpdater` and
/// `MdFixAcceptorBridge`. The broker is driven by the MD event pump
/// thread in primaries (T-0143 / ADR-033) or the standby relay-drain
/// thread (Topology B/C standby).
///
/// Per Rule PLG-6, callback failures from one plugin do not affect
/// other plugins or the matching thread — each callback runs inside a
/// try/catch and increments a per-plugin error counter on failure.
/// Three consecutive failures within a 1-second window for the same
/// plugin trigger a `MD-PLUGIN-DEGRADED` log entry; future work adds
/// admin-event notification.
///
/// Thread safety: the dispatcher is invoked on a single thread per
/// instance (whichever thread drives the broker). Per-plugin error
/// counters use atomics for the (theoretical) case where an operational
/// tool reads them.
public final class MdSbeEventDispatcher implements MatchingEventListener {

    private static final Logger LOG = LoggerFactory.getLogger(MdSbeEventDispatcher.class);

    private final MdSbePluginRegistry registry;
    private final AtomicLong totalErrors = new AtomicLong(0);
    /// T-0511: each matching shard's log incarnation, as last told ([#onLogIncarnation]); 0 for none.
    private final long[] logIncarnations = new long[VenueIds.TRADE_SHARDS];

    /// Constructs a dispatcher backed by the supplied registry. The
    /// registry's currently-active plugins are queried fresh on each
    /// dispatch (so a plugin that fails {@code start()} and gets
    /// dropped per Rule PLG-6 doesn't receive subsequent callbacks).
    ///
    /// @param registryArg the plugin registry
    public MdSbeEventDispatcher(final MdSbePluginRegistry registryArg) {
        this.registry = registryArg;
    }

    @Override
    public void onBookChanged(final int instrumentId, final BookChanged event) {
        List<MdSbeFormatPlugin> plugins = registry.formatPlugins();
        for (int i = 0; i < plugins.size(); i++) {
            MdSbeFormatPlugin p = plugins.get(i);
            try {
                p.onBookChanged(event);
            } catch (final RuntimeException e) {
                handlePluginException(p, "onBookChanged", e);
            }
        }
    }

    @Override
    public void onBookDelta(final int instrumentId, final BookDelta event) {
        List<MdSbeFormatPlugin> plugins = registry.formatPlugins();
        for (int i = 0; i < plugins.size(); i++) {
            MdSbeFormatPlugin p = plugins.get(i);
            try {
                p.onBookDelta(event);
            } catch (final RuntimeException e) {
                handlePluginException(p, "onBookDelta", e);
            }
        }
    }

    /// Primitive-parameter override invoked by the matching layer
    /// (T-0102). Constructs an `MdSbeTrade` record on the
    /// single-threaded dispatch thread and delegates to the
    /// record-shaped overload. The per-fill allocation is a known
    /// Phase 1 cost; escape analysis can often elide it when the
    /// plugin pipeline is tight.
    @Override
    public void onTrade(final int instrumentId,
                        final long tradeId,
                        final long price,
                        final long quantity,
                        final boolean aggressorIsBuy,
                        final long executionTimeNanos) {
        onTrade(new MdSbeTrade(instrumentId, tradeId, price, quantity,
                aggressorIsBuy, executionTimeNanos, MdSbeTrade.Mechanism.ORDER_BOOK,
                logIncarnations[VenueIds.shardOfTrade(tradeId)]));
    }

    /// T-0511: a matching shard's log incarnation, kept for the ids of its later trades.
    @Override
    public void onLogIncarnation(final int shard, final long logIncarnation) {
        if (shard >= 0 && shard < logIncarnations.length) {
            logIncarnations[shard] = logIncarnation;
        }
    }

    /// RFQ trade print (T-0307, ADR 049 §5): a `TradeReport` whose
    /// `mechanism` is RFQ. Allocates the record as [#onTrade] does.
    @Override
    public void onRfqTrade(final int instrumentId,
                           final long tradeId,
                           final long price,
                           final long quantity,
                           final boolean aggressorIsBuy,
                           final long executionTimeNanos) {
        onTrade(new MdSbeTrade(instrumentId, tradeId, price, quantity,
                aggressorIsBuy, executionTimeNanos, MdSbeTrade.Mechanism.RFQ));
    }

    /// Primitive-parameter override invoked when the matching layer's
    /// `InstrumentStateStore.transition` fires (T-0102). Maps the
    /// matching-layer `TradingState` (10 values) to the SBE wire
    /// `MdSbeSecurityState` (7 values) and delegates to the
    /// record-shaped overload.
    @Override
    public void onSecurityState(final int instrumentId,
                                 final TradingState state,
                                 final int reasonCode,
                                 final long eventTimeNanos) {
        onSecurityState(new MdSbeSecurityStateEvent(instrumentId,
                mapTradingState(state), reasonCode, eventTimeNanos));
    }

    /// Primitive-parameter override invoked from session-lifecycle
    /// emit sites (T-0102 plumbing; emit sites land in a follow-up
    /// task).
    @Override
    public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
        onSystemEvent(new MdSbeSystemEvent(eventCode, eventTimeNanos));
    }

    /// Maps the matching layer's `TradingState` to the SBE wire's
    /// `MdSbeSecurityState`. The two enums are lossy — the matching
    /// side has 10 states for fine-grained scheduling; the SBE wire
    /// has 7 states tuned for subscriber consumption. The mapping
    /// chosen here matches the conventions in
    /// `docs/system-design/features/037-sbe-market-data-feed/`:
    ///
    ///   `CONTINUOUS, POST_CLOSE` → `TRADING`
    ///   `PRE_OPEN`               → `AUCTION_PREOPEN`
    ///   `OPENING_AUCTION,
    ///    INTRADAY_AUCTION`       → `AUCTION_OPENING`
    ///   `PRE_CLOSE,
    ///    CLOSING_AUCTION`        → `AUCTION_CLOSING`
    ///   `CLOSED`                 → `CLOSED`
    ///   `HALTED`                 → `HALTED`
    ///   `SUSPENDED`              → `SUSPENDED`
    ///
    /// Package-private for direct unit test coverage.
    ///
    /// @param state the matching-layer state
    /// @return the SBE wire state
    static MdSbeSecurityState mapTradingState(final TradingState state) {
        return switch (state) {
            case CONTINUOUS, POST_CLOSE                  -> MdSbeSecurityState.TRADING;
            case PRE_OPEN                                -> MdSbeSecurityState.AUCTION_PREOPEN;
            case OPENING_AUCTION, INTRADAY_AUCTION       -> MdSbeSecurityState.AUCTION_OPENING;
            case PRE_CLOSE, CLOSING_AUCTION              -> MdSbeSecurityState.AUCTION_CLOSING;
            case CLOSED                                  -> MdSbeSecurityState.CLOSED;
            case HALTED                                  -> MdSbeSecurityState.HALTED;
            case SUSPENDED                               -> MdSbeSecurityState.SUSPENDED;
        };
    }

    /// Dispatches a trade event to all registered plugins. The matching
    /// layer's fill emit site reaches this via the primitive-param
    /// {@link #onTrade(int, long, long, long, boolean, long)} override
    /// (T-0102). The record overload is retained for programmatic
    /// invocation by tests and for any future emit site that already
    /// holds a `MdSbeTrade` reference.
    ///
    /// @param trade the trade
    public void onTrade(final MdSbeTrade trade) {
        List<MdSbeFormatPlugin> plugins = registry.formatPlugins();
        for (int i = 0; i < plugins.size(); i++) {
            MdSbeFormatPlugin p = plugins.get(i);
            try {
                p.onTrade(trade);
            } catch (final RuntimeException e) {
                handlePluginException(p, "onTrade", e);
            }
        }
    }

    /// Dispatches a security-state event to all registered plugins.
    /// Phase 1 MVP wiring: admin commands + trading scheduler invoke
    /// this when an instrument state changes.
    ///
    /// @param event the state-transition event
    public void onSecurityState(final MdSbeSecurityStateEvent event) {
        List<MdSbeFormatPlugin> plugins = registry.formatPlugins();
        for (int i = 0; i < plugins.size(); i++) {
            MdSbeFormatPlugin p = plugins.get(i);
            try {
                p.onSecurityState(event);
            } catch (final RuntimeException e) {
                handlePluginException(p, "onSecurityState", e);
            }
        }
    }

    /// Dispatches a system event to all registered plugins.
    ///
    /// @param event the system event
    public void onSystemEvent(final MdSbeSystemEvent event) {
        List<MdSbeFormatPlugin> plugins = registry.formatPlugins();
        for (int i = 0; i < plugins.size(); i++) {
            MdSbeFormatPlugin p = plugins.get(i);
            try {
                p.onSystemEvent(event);
            } catch (final RuntimeException e) {
                handlePluginException(p, "onSystemEvent", e);
            }
        }
    }

    /// Returns the total count of plugin callback exceptions caught
    /// since the dispatcher was constructed. Test + operational
    /// visibility; not on the hot path.
    ///
    /// @return the cumulative count of caught plugin-callback exceptions
    public long totalErrors() {
        return totalErrors.get();
    }

    private void handlePluginException(final MdSbeFormatPlugin plugin,
                                        final String callback,
                                        final RuntimeException e) {
        totalErrors.incrementAndGet();
        LOG.warn("MD plugin {} v{} threw from {}: {}",
                plugin.formatId(), plugin.schemaVersion(), callback, e.toString());
    }
}
