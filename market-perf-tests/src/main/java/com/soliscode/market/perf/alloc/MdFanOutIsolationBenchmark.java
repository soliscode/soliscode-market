/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.alloc;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.MdEventChannel;
import com.soliscode.market.marketdata.MdEventPump;

/// T-0143 / ADR-033 — measures the **matching-thread boundary cost** of
/// market-data emission: one `MdEventChannel` transport `send(...)` (claim
/// envelope + populate + SPSC offer), which is the entirety of the MD work
/// the matching thread performs post-T-0143.
///
/// Parameterised on the broker listener's per-event cost running on the
/// MD event pump thread: `listenerParkMicros = 0` (fast listener) versus
/// `1000` (a pathologically slow listener parking 1 ms per event). The
/// acceptance claim is that the producer-side score is **insensitive** to
/// the listener cost — under the slow listener the channel saturates and
/// `send` fail-fasts (the ADR-033 backpressure policy), so the matching
/// thread never inherits listener latency. The companion
/// `MdFanOutIsolationIT` asserts both scores against a shared budget and
/// their ratio.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1)
public class MdFanOutIsolationBenchmark {

    /// Per-event park applied by the broker listener on the pump thread,
    /// in microseconds. `0` = fast listener; `1000` = 1 ms per event.
    @Param({"0", "1000"})
    private long listenerParkMicros;

    private MdEventChannel channel = new MdEventChannel(1);
    private MdEventPump pump = new MdEventPump(channel, new MatchingEventBroker(),
            obj -> { }, obj -> { });
    private Thread pumpThread = new Thread();

    private final BookChanged book = new BookChanged() {
        @Override public long sequenceNumber() {
            return 1L;
        }

        @Override public int instrumentId() {
            return 7;
        }

        @Override public int bidLevelCount() {
            return 1;
        }

        @Override public int askLevelCount() {
            return 0;
        }

        @Override public long bidPrice(final int level) {
            return 100_0000L;
        }

        @Override public long bidQuantity(final int level) {
            return 10L;
        }

        @Override public long askPrice(final int level) {
            return 0L;
        }

        @Override public long askQuantity(final int level) {
            return 0L;
        }
    };

    /// Creates an empty benchmark instance; JMH invokes `@Setup` after
    /// construction.
    public MdFanOutIsolationBenchmark() {
        // intentionally empty
    }

    /// Builds the channel + broker + pump and starts the pump thread.
    @Setup(Level.Trial)
    public void setUp() {
        channel = new MdEventChannel(1024);
        MatchingEventBroker broker = new MatchingEventBroker();
        final long parkNanos = TimeUnit.MICROSECONDS.toNanos(listenerParkMicros);
        broker.register(new MatchingEventListener() {
            @Override
            public void onBookChanged(final int instrumentId, final BookChanged b) {
                if (parkNanos > 0) {
                    LockSupport.parkNanos(parkNanos);
                }
            }
        });
        pump = new MdEventPump(channel, broker, obj -> { }, obj -> { });
        pumpThread = new Thread(pump::run, "md-event-pump-bench");
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    /// Stops the pump thread.
    ///
    /// @throws InterruptedException if interrupted while joining the pump thread
    @TearDown(Level.Trial)
    public void tearDown() throws InterruptedException {
        pump.stop();
        pumpThread.join(2_000);
    }

    /// One matching-thread MD emission: claim + populate + offer. Returns
    /// the send result so JMH cannot dead-code the call; under the slow
    /// listener most sends fail-fast against the saturated channel, which
    /// is exactly the production backpressure behaviour being measured.
    ///
    /// @return whether the channel accepted the event
    @Benchmark
    public boolean producerSend() {
        return channel.bookChangedTransport().send(book);
    }
}
