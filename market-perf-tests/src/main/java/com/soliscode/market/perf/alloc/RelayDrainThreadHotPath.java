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
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.DepthCacheUpdater;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.MatchingEventCodec;

/// JMH benchmark — Topology B/C standby relay-drain path. Codec
/// flyweight decode of a pre-encoded `BookDelta` body, fanned to a
/// one-listener broker via `broker.asListener()`. Asserts zero per-event
/// allocation under the `gc` profiler (handoff §6).
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1)
public class RelayDrainThreadHotPath {

    private MatchingEventCodec codec = new MatchingEventCodec();
    private MatchingEventListener brokerAsListener = new MatchingEventBroker().asListener();
    private byte[] body = new byte[0];
    private int length;

    /// Creates an empty benchmark instance; JMH invokes `@Setup` after
    /// construction.
    public RelayDrainThreadHotPath() {
        // intentionally empty
    }

    /// Builds the broker, encodes a single-entry book delta into the reusable
    /// byte buffer, and exposes the broker as a listener for the decode path.
    @Setup(Level.Trial)
    public void setUp() {
        DepthCacheStore store = new DepthCacheStore(1);
        store.register(7, new DepthCacheEntry(5, "INST-7",
                EnumSet.of(FieldGroup.DEPTH)));
        MatchingEventBroker broker = new MatchingEventBroker();
        broker.register(new DepthCacheUpdater(store));
        brokerAsListener = broker.asListener();

        codec = new MatchingEventCodec();
        BookDelta delta = new BookDelta() {
            @Override public long sequenceNumber() { return 1L; }
            @Override public int instrumentId() { return 7; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int e) { return 0; }
            @Override public long price(final int e) { return 100_0000L; }
            @Override public long quantity(final int e) { return 10L; }
            @Override public int updateAction(final int e) { return 1; }
            @Override public int orderCount(final int e) { return 0; }
        };
        body = new byte[MatchingEventCodec.bookDeltaMaxSize(1)];
        length = codec.encodeBookDelta(delta, body, 0);
    }

    /// Decodes the staged book-delta bytes and fans the event to the broker
    /// listener, exercising the relay drain-thread decode-and-dispatch path.
    @Benchmark
    public void decodeAndFanOut() {
        codec.decode(body, 0, length, brokerAsListener);
    }
}
