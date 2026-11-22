/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.alloc;

import java.util.EnumSet;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.DepthCacheUpdater;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MatchingEventBroker;

/// T-0112 JMH benchmark — Topology A primary's broker → listener fan-out
/// path latency. Replaces the deleted F-026 `DeltaPathBenchmark`.
///
/// Per-iteration work:
///
///   1. Matching thread invokes `broker.onBookDelta(int, BookDelta)`.
///   2. Broker fans synchronously to `DepthCacheUpdater` (cache applier)
///      and a `BridgeLikeListener` that mirrors the work `MdFixAcceptorBridge`
///      does up to the writer-pool enqueue point (depth-cache lookup,
///      symbol read, sequence-number read). The actual `MdFixAcceptorBridge`
///      and `MdFixWriterPool` require mockito-based setup that is
///      incompatible with `src/main/java` (JMH annotation processor only
///      runs on main sources); the full FIX writer-pool path's
///      regression coverage lives in `MarketDataLatencyIT` (Spring
///      context, real QFJ sockets).
///
/// Result is ns/op for the primary's hot path up to the F-038 dispatcher
/// boundary — the load-bearing measure for the broker design's perf cost.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1)
public class BrokerPathBenchmark {

    private static final int INSTRUMENT = 7;

    private MatchingEventBroker broker = new MatchingEventBroker();
    private BookDelta delta = placeholderDelta();
    private final long[] bridgeSink = new long[2];

    /// Creates an empty benchmark instance.
    public BrokerPathBenchmark() {
        // intentionally empty
    }

    /// Builds the broker, registers the depth-cache and bridge-like listeners,
    /// and stages a single-entry book delta reused across measurement iterations.
    @Setup(Level.Trial)
    public void setUp() {
        DepthCacheStore store = new DepthCacheStore(1);
        DepthCacheEntry entry = new DepthCacheEntry(5, "INST-7",
                EnumSet.of(FieldGroup.DEPTH));
        store.register(INSTRUMENT, entry);

        broker = new MatchingEventBroker();
        broker.register(new DepthCacheUpdater(store));
        broker.register(new BridgeLikeListener(store, bridgeSink));

        delta = new BookDelta() {
            private long seq;
            @Override public long sequenceNumber() { return ++seq; }
            @Override public int instrumentId() { return INSTRUMENT; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int e) { return 0; }
            @Override public long price(final int e) { return 100_0000L; }
            @Override public long quantity(final int e) { return 10L; }
            @Override public int updateAction(final int e) { return 1; }
            @Override public int orderCount(final int e) { return 0; }
        };
    }

    /// Fans a single book delta through the broker to both registered listeners.
    ///
    /// @return the combined bridge sink so JMH cannot dead-code the call
    @Benchmark
    public long brokerFanOut() {
        broker.onBookDelta(INSTRUMENT, delta);
        return bridgeSink[0] ^ bridgeSink[1];
    }

    private static BookDelta placeholderDelta() {
        return new BookDelta() {
            @Override public long sequenceNumber() { return 0L; }
            @Override public int instrumentId() { return 0; }
            @Override public int entryCount() { return 0; }
            @Override public int side(final int e) { return 0; }
            @Override public long price(final int e) { return 0L; }
            @Override public long quantity(final int e) { return 0L; }
            @Override public int updateAction(final int e) { return 0; }
            @Override public int orderCount(final int e) { return 0; }
        };
    }

    /// Stand-in for `MdFixAcceptorBridge.onBookDelta` — performs the same
    /// per-event reads (instrumentId → cache-entry lookup, symbol read,
    /// sequence-number read) without touching the F-038 writer pool. The
    /// computation is captured in `sink` so JMH can't dead-code-eliminate
    /// the work.
    private static final class BridgeLikeListener implements MatchingEventListener {
        private final DepthCacheStore store;
        private final long[] sink;

        BridgeLikeListener(final DepthCacheStore storeArg, final long[] sinkArg) {
            this.store = storeArg;
            this.sink = sinkArg;
        }

        @Override
        public void onBookDelta(final int instrumentId, final BookDelta event) {
            DepthCacheEntry entry = store.get(instrumentId);
            if (entry != null) {
                sink[0] = event.sequenceNumber();
                CharSequence symbol = entry.symbol();
                sink[1] = symbol.length();
            }
        }

        @Override
        public void onBookChanged(final int instrumentId, final BookChanged event) {
            DepthCacheEntry entry = store.get(instrumentId);
            if (entry != null) {
                sink[0] = event.sequenceNumber();
                sink[1] = entry.lastSequenceNumber();
            }
        }

        @Override
        public void onTrade(final int instrumentId, final long tradeId,
                            final long price, final long quantity,
                            final boolean aggressorIsBuy,
                            final long executionTimeNanos) {
            sink[0] = tradeId;
        }

        @Override
        public void onSecurityState(final int instrumentId, final TradingState state,
                                    final int reasonCode, final long eventTimeNanos) {
            sink[0] = state.wireValue();
        }

        @Override
        public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
            sink[0] = eventCode;
        }
    }
}
