/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;

/// Single-threaded fan-out of matching events to every registered
/// `MatchingEventListener` (T-0110 §2 item 3; thread placement revised
/// by T-0143 / ADR-033).
///
/// **Primary roles (Topology A, B, C single-JVM and B/C primary
/// processes).** The [MdEventPump] is the broker's sole driver: it
/// drains the matching-layer `MdEventChannel` in emission order and
/// fans each event to the registered listeners — depth-cache applier
/// first, then `MdFixAcceptorBridge` / `MdSbeEventDispatcher` /
/// `RelayMatchingEventPublisher` as wired for the role. The
/// matching-dispatch thread never invokes the broker.
///
/// **Topology B/C standby.** The relay-drain thread decodes inbound
/// `MATCHING_EVENT` frames via `MatchingEventCodec` and routes them
/// to the broker, which fans them to the standby's listener set
/// (`DepthCacheStore` + `MdFixAcceptorBridge`; no `RelayPublisher`).
///
/// **Allocation policy.** Listener storage is a primitive
/// `MatchingEventListener[]` iterated by index — never an `Iterator`
/// or for-each loop (T-0110 §2 item 3). Zero allocation per event on
/// any caller thread. Registration is boot-time only; the broker
/// performs an array-copy on `register(...)`, but never on dispatch.
///
/// **Exception isolation.** A listener that throws does not stop
/// fan-out — the broker logs and continues with the next listener.
/// This mirrors `MdSbeEventDispatcher.handlePluginException` (T-0110
/// §3 broker test acceptance).
///
/// **Thread safety.** `register` is intended to be called only
/// during boot; the dispatch methods are not safe for concurrent use
/// from multiple threads. Either the MD event pump thread (primaries)
/// OR the standby's relay-drain thread owns the broker at any given
/// time.
public final class MatchingEventBroker {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingEventBroker.class);

    private static final MatchingEventListener[] EMPTY = new MatchingEventListener[0];

    private volatile MatchingEventListener[] listeners = EMPTY;

    /// Creates a broker with no registered listeners.
    public MatchingEventBroker() {
    }

    /// Registers a listener. Intended for boot-time wiring only.
    ///
    /// @param listener the listener to register
    public synchronized void register(final MatchingEventListener listener) {
        Objects.requireNonNull(listener, "listener");
        MatchingEventListener[] current = this.listeners;
        MatchingEventListener[] next = new MatchingEventListener[current.length + 1];
        System.arraycopy(current, 0, next, 0, current.length);
        next[current.length] = listener;
        this.listeners = next;
    }

    /// Returns the number of registered listeners.
    ///
    /// @return the count of currently registered listeners
    public int listenerCount() {
        return listeners.length;
    }

    /// Fan-out a `BookDelta` event to every registered listener.
    ///
    /// @param instrumentId the affected instrument
    /// @param delta        the matching-layer delta (flyweight, call-scoped)
    public void onBookDelta(final int instrumentId, final BookDelta delta) {
        MatchingEventListener[] snapshot = listeners;
        for (int i = 0; i < snapshot.length; i++) {
            try {
                snapshot[i].onBookDelta(instrumentId, delta);
            } catch (final Throwable t) {
                handleListenerError(snapshot[i], "onBookDelta", t);
            }
        }
    }

    /// Fan-out a `BookChanged` event to every registered listener.
    ///
    /// @param instrumentId the affected instrument
    /// @param book         the matching-layer snapshot (flyweight, call-scoped)
    public void onBookChanged(final int instrumentId, final BookChanged book) {
        MatchingEventListener[] snapshot = listeners;
        for (int i = 0; i < snapshot.length; i++) {
            try {
                snapshot[i].onBookChanged(instrumentId, book);
            } catch (final Throwable t) {
                handleListenerError(snapshot[i], "onBookChanged", t);
            }
        }
    }

    /// Fan-out a continuous-trading fill notification.
    ///
    /// @param instrumentId      the instrument that traded
    /// @param tradeId           venue-unique trade identifier
    /// @param price             execution price (fixed-point × 10,000)
    /// @param quantity          executed quantity
    /// @param aggressorIsBuy    true if the buy side was the aggressor
    /// @param executionTimeNanos venue-side execution timestamp
    public void onTrade(final int instrumentId,
                        final long tradeId,
                        final long price,
                        final long quantity,
                        final boolean aggressorIsBuy,
                        final long executionTimeNanos) {
        MatchingEventListener[] snapshot = listeners;
        for (int i = 0; i < snapshot.length; i++) {
            try {
                snapshot[i].onTrade(instrumentId, tradeId, price, quantity,
                        aggressorIsBuy, executionTimeNanos);
            } catch (final Throwable t) {
                handleListenerError(snapshot[i], "onTrade", t);
            }
        }
    }

    /// Fan-out a matching shard's log incarnation (T-0511), in order with the shard's trades.
    ///
    /// @param shard          the matching shard
    /// @param logIncarnation the incarnation of its log
    public void onLogIncarnation(final int shard, final long logIncarnation) {
        MatchingEventListener[] snapshot = listeners;
        for (int i = 0; i < snapshot.length; i++) {
            try {
                snapshot[i].onLogIncarnation(shard, logIncarnation);
            } catch (final Throwable t) {
                handleListenerError(snapshot[i], "onLogIncarnation", t);
            }
        }
    }

    /// Fan-out an RFQ trade print (T-0307, ADR 049 §5). Separate from
    /// [#onTrade] so order-book consumers (the depth cache) never see it;
    /// listeners that publish trade prints implement
    /// `MatchingEventListener.onRfqTrade`.
    ///
    /// @param instrumentId       the instrument that traded
    /// @param tradeId            the RFQ trade id
    /// @param price              execution price (fixed-point × 10,000)
    /// @param quantity           executed quantity
    /// @param aggressorIsBuy     true if the requester bought
    /// @param executionTimeNanos venue-side execution timestamp
    public void onRfqTrade(final int instrumentId,
                           final long tradeId,
                           final long price,
                           final long quantity,
                           final boolean aggressorIsBuy,
                           final long executionTimeNanos) {
        MatchingEventListener[] snapshot = listeners;
        for (int i = 0; i < snapshot.length; i++) {
            try {
                snapshot[i].onRfqTrade(instrumentId, tradeId, price, quantity,
                        aggressorIsBuy, executionTimeNanos);
            } catch (final Throwable t) {
                handleListenerError(snapshot[i], "onRfqTrade", t);
            }
        }
    }

    /// Fan-out a `TradingState` transition.
    ///
    /// @param instrumentId    the affected instrument
    /// @param state           the new trading state
    /// @param reasonCode      reason code; `0` if none
    /// @param eventTimeNanos  venue-side timestamp
    public void onSecurityState(final int instrumentId,
                                final TradingState state,
                                final int reasonCode,
                                final long eventTimeNanos) {
        MatchingEventListener[] snapshot = listeners;
        for (int i = 0; i < snapshot.length; i++) {
            try {
                snapshot[i].onSecurityState(instrumentId, state, reasonCode, eventTimeNanos);
            } catch (final Throwable t) {
                handleListenerError(snapshot[i], "onSecurityState", t);
            }
        }
    }

    /// Fan-out a venue-wide system event.
    ///
    /// @param eventCode       the system-event code
    /// @param eventTimeNanos  venue-side timestamp
    public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
        MatchingEventListener[] snapshot = listeners;
        for (int i = 0; i < snapshot.length; i++) {
            try {
                snapshot[i].onSystemEvent(eventCode, eventTimeNanos);
            } catch (final Throwable t) {
                handleListenerError(snapshot[i], "onSystemEvent", t);
            }
        }
    }

    private static void handleListenerError(final MatchingEventListener listener,
                                            final String method, final Throwable t) {
        LOG.error("MatchingEventListener {} threw from {}: {}",
                listener.getClass().getSimpleName(), method, t.getMessage(), t);
    }

    /// Returns a `MatchingEventListener` adapter that forwards each
    /// callback to the broker's fan-out methods. Useful for sources that
    /// already accept a listener (e.g. `MatchingEventCodec.decode(...)`).
    ///
    /// @return an adapter that re-publishes incoming events through the broker
    public MatchingEventListener asListener() {
        return new BrokerListenerAdapter();
    }

    private final class BrokerListenerAdapter implements MatchingEventListener {
        @Override
        public void onBookDelta(final int instrumentId, final BookDelta delta) {
            MatchingEventBroker.this.onBookDelta(instrumentId, delta);
        }

        @Override
        public void onBookChanged(final int instrumentId, final BookChanged book) {
            MatchingEventBroker.this.onBookChanged(instrumentId, book);
        }

        @Override
        public void onTrade(final int instrumentId, final long tradeId,
                            final long price, final long quantity,
                            final boolean aggressorIsBuy,
                            final long executionTimeNanos) {
            MatchingEventBroker.this.onTrade(instrumentId, tradeId, price,
                    quantity, aggressorIsBuy, executionTimeNanos);
        }

        @Override
        public void onLogIncarnation(final int shard, final long logIncarnation) {
            MatchingEventBroker.this.onLogIncarnation(shard, logIncarnation);
        }

        @Override
        public void onRfqTrade(final int instrumentId, final long tradeId,
                               final long price, final long quantity,
                               final boolean aggressorIsBuy,
                               final long executionTimeNanos) {
            MatchingEventBroker.this.onRfqTrade(instrumentId, tradeId, price,
                    quantity, aggressorIsBuy, executionTimeNanos);
        }

        @Override
        public void onSecurityState(final int instrumentId,
                                    final TradingState state,
                                    final int reasonCode,
                                    final long eventTimeNanos) {
            MatchingEventBroker.this.onSecurityState(instrumentId, state,
                    reasonCode, eventTimeNanos);
        }

        @Override
        public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
            MatchingEventBroker.this.onSystemEvent(eventCode, eventTimeNanos);
        }
    }
}
