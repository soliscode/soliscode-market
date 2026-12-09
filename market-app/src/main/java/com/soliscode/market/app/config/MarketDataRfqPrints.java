/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.marketdata.RfqTradePrintChannel;

/// T-0617 (ADR 067, section 3): an orchestrated `market-data-primary`'s RFQ trade prints, from RFQ's recorded
/// output. An [RfqOutput] of its own, on its own thread, reads from the first record; each trade is printed once,
/// from its requester's `TRADE_EXECUTED` leg (the first leg of a trade id), and only once the reader has caught up:
/// a print made while catching up would print the past again.
///
/// The broker is driven by the matching shards' feed on its one thread ([MarketDataClusterFeed]), which sets the
/// record context ([com.soliscode.market.marketdata.ClusterFeedSequence]) before each event. So the reader does not
/// call the broker: it hands each print to the feed's thread through an SPSC ring ([RfqTradePrintChannel], as the
/// MD event pump drains RFQ's prints elsewhere), which the feed drains on each turn ([#drain]). The reader waits for
/// room in the ring rather than drop a print.
///
/// Thread safety: [#onEvent] on the reader's thread (the ring's producer); [#drain] on the feed's thread (its
/// consumer); [#caughtUp] from any thread.
public final class MarketDataRfqPrints implements AutoCloseable {

    /// The ring's slots: far more than RFQ's prints between two turns of the feed.
    static final int CAPACITY = 1024;

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataRfqPrints.class);
    private static final long WAIT_NANOS = TimeUnit.MICROSECONDS.toNanos(100);

    /// What the prints are read from: [RfqOutput] on its own thread, or a test's.
    interface Source extends AutoCloseable {
        /// Starts reading on a thread of its own.
        void start();

        /// Whether the output has once been read to its end.
        ///
        /// @return whether it has
        boolean caughtUp();

        @Override
        void close();
    }

    private final RfqTradePrintChannel channel;
    private final Source source;
    private final @Nullable AutoCloseable driver;
    private volatile boolean running = true;
    /// The trade last met (printed, or passed over while catching up); the reader's thread only.
    private long lastTrade;

    /// Creates the prints; nothing is read until [#start].
    ///
    /// @param sourceOf the output, given the handler of its events
    /// @param capacity the ring's slots, a power of two
    /// @param driverArg the reader's own media driver, closed with it, or `null`
    MarketDataRfqPrints(final Function<RfqOutput.Handler, Source> sourceOf, final int capacity,
            final @Nullable AutoCloseable driverArg) {
        this.channel = new RfqTradePrintChannel(capacity);
        this.driver = driverArg;
        this.source = sourceOf.apply(this::onEvent);
    }

    /// The prints of a market-data process given RFQ's cluster (`market.rfq.output.*`), or `null` when it is
    /// given none.
    ///
    /// @param environment the settings
    /// @param runningDirectory the process's media driver, which the reader uses unless given another
    /// @return the prints, not started, or `null`
    /// @throws IllegalStateException if RFQ's hosts are given without its base port or the replay endpoint
    static @Nullable MarketDataRfqPrints of(final Environment environment, final String runningDirectory) {
        return of(environment, runningDirectory, null);
    }

    /// The prints of a market-data process given RFQ's cluster, read with a media driver launched for them
    /// ([MarketDataRfqPrintsConfiguration]: a process that runs none), or `null` when it is given none.
    ///
    /// @param environment the settings
    /// @param runningDirectory the media driver the reader uses unless given another
    /// @param launched the driver launched for the reader at `runningDirectory`, closed with it, or `null`
    /// @return the prints, not started, or `null`
    /// @throws IllegalStateException if RFQ's hosts are given without its base port or the replay endpoint
    static @Nullable MarketDataRfqPrints of(final Environment environment, final String runningDirectory,
            final @Nullable AutoCloseable launched) {
        if (!RfqOutputReaderSettings.reads(environment)) {
            LOG.info("Market data: no RFQ cluster given ({}hosts): no RFQ trade is printed",
                    RfqOutputReaderSettings.PREFIX);
            return null;
        }
        String directory = environment.getProperty(RfqOutputReaderSettings.PREFIX + "aeron-dir", "").strip();
        OutputFollower.Settings settings = RfqOutputReaderSettings.follower(environment,
                directory.isEmpty() ? runningDirectory : directory, "market data");
        return new MarketDataRfqPrints(handler -> outputOf(new RfqOutput(settings,
                OutputFollower.Rules.FROM_THE_FIRST, handler, "md-rfq-output")), CAPACITY,
                launched != null ? launched : RfqOutputReaderSettings.ownDriver(environment, runningDirectory));
    }

    /// [RfqOutput] as the prints' source.
    ///
    /// @param output the output
    /// @return the source
    static Source outputOf(final RfqOutput output) {
        return new Source() {
            @Override
            public void start() {
                output.start();
                LOG.info("Market data: reading RFQ's output from its first record; trades printed once caught up");
            }

            @Override
            public boolean caughtUp() {
                return output.caughtUp();
            }

            @Override
            public void close() {
                output.close();
            }
        };
    }

    /// Starts reading.
    public void start() {
        source.start();
    }

    /// Whether RFQ's output has been read to its end since the start.
    ///
    /// @return whether it has
    public boolean caughtUp() {
        return source.caughtUp();
    }

    /// One record of RFQ's output, on the reader's thread: a trade's first leg is printed, once caught up.
    ///
    /// @param place the record's identity
    /// @param event the event
    void onEvent(final Place place, final RfqEvent event) {
        if (event.eventType() != RfqEvent.TRADE_EXECUTED || event.tradeId() == lastTrade) {
            return;
        }
        // The requester's leg comes first; the dealer's, of the same trade id, is passed over.
        lastTrade = event.tradeId();
        if (!source.caughtUp()) {
            return;
        }
        while (channel.size() >= channel.capacity()) {
            if (!running) {
                return;
            }
            LockSupport.parkNanos(WAIT_NANOS);
        }
        channel.offer(event.instrumentId(), event.tradeId(), event.price(), event.quantity(), event.side() == 0,
                TimeUnit.MILLISECONDS.toNanos(event.transactTimeMs()));
    }

    /// The ring the prints are handed through, for a consumer that drains it itself: the MD event pump of a
    /// market-data process off a matching cluster ([MarketDataRfqPrintsConfiguration]).
    ///
    /// @return the ring
    RfqTradePrintChannel channel() {
        return channel;
    }

    /// Hands the prints read so far to the broker, on the feed's thread.
    ///
    /// @param handler the broker's print, with the feed's record context set
    /// @return the prints handed on
    int drain(final RfqTradePrintChannel.Handler handler) {
        return channel.drain(handler);
    }

    @Override
    public void close() {
        running = false;
        source.close();
        CloseHelper.quietClose(driver);
    }
}
