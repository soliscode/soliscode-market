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

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.DepthCacheUpdater;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MatchingEventBroker;

/// JMH benchmark — broker fan-out of a pre-built `BookDelta` to a
/// one-listener registry. The listener is the cache-applier — the same
/// listener type the production wiring uses first. Asserts zero per-event
/// allocation under the `gc` profiler (handoff §6).
///
/// T-0143 / ADR-033: this path now runs on the MD event pump thread, not
/// the matching-dispatch thread; the score measures pump-side fan-out
/// cost. The matching-thread boundary cost is covered by
/// [MdFanOutIsolationBenchmark].
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1)
public class MatchingThreadHotPath {

    private MatchingEventBroker broker = new MatchingEventBroker();

    private BookDelta delta = new BookDelta() {
        @Override public long sequenceNumber() { return 1L; }
        @Override public int instrumentId() { return 7; }
        @Override public int entryCount() { return 1; }
        @Override public int side(final int e) { return 0; }
        @Override public long price(final int e) { return 100_0000L; }
        @Override public long quantity(final int e) { return 10L; }
        @Override public int updateAction(final int e) { return 1; }
        @Override public int orderCount(final int e) { return 0; }
    };

    /// Creates an empty benchmark instance; JMH invokes `@Setup` after
    /// construction.
    public MatchingThreadHotPath() {
        // intentionally empty
    }

    /// Builds the broker and registers a depth-cache updater for instrument 7.
    @Setup(Level.Trial)
    public void setUp() {
        DepthCacheStore store = new DepthCacheStore(1);
        store.register(7, new DepthCacheEntry(5, "INST-7",
                EnumSet.of(FieldGroup.DEPTH)));
        broker = new MatchingEventBroker();
        broker.register(new DepthCacheUpdater(store));
    }

    /// Fans a single book delta through the broker on the matching thread.
    @Benchmark
    public void fanOut() {
        broker.onBookDelta(7, delta);
    }

    /// T-0116: matching-dispatch fan-out of a trade-print event. Verifies
    /// the primitive-param `onTrade(int, long, long, long, boolean, long)`
    /// path through the broker remains allocation-free. The hot path in
    /// production wraps the primitives in `MdFixAcceptorBridge`'s
    /// `TradeFlyweight` (also zero-allocation) and fans to the dispatcher;
    /// this benchmark exercises only the broker hop — the bridge + dispatcher
    /// path is covered by `BrokerPathLatencyIT` and (in future) T-0114's
    /// full-path JMH coverage.
    @Benchmark
    public void fanOutTrade() {
        broker.onTrade(7, /*tradeId=*/1L, /*price=*/100_5000L,
                /*quantity=*/10L, /*aggressorIsBuy=*/true,
                /*executionTimeNanos=*/0L);
    }
}
