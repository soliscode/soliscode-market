/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;

import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingEventCodec;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.cluster.MarketDataStreamReader;
import com.soliscode.market.cluster.OutputStreamReader;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.marketdata.ClusterFeedSequence;
import com.soliscode.market.marketdata.RfqTradePrintChannel;

/// T-0266 — a market-data process's feed from the matching cluster: a [MarketDataStreamReader] on
/// every shard's output stream, polled on one thread (`md-cluster-feed`), which decodes each
/// market-data record ([MatchingEventCodec]) and hands its event to the process's broker, as the MD
/// event pump does in the other topologies. Before each event it sets the [ClusterFeedSequence]:
/// the record's shard and market-data number, which number the SBE feed's lines.
///
/// Each reader asks its shard for every book and trading state when it starts; once every shard's
/// have arrived the process has the whole market and is [#ready], a condition of the venue's
/// readiness ([VenueReadiness]): the orchestrator promotes only a ready process.
///
/// T-0617 (ADR 067, section 3): given RFQ's cluster, each turn also hands the broker the RFQ trade prints that
/// [MarketDataRfqPrints] has read from RFQ's output on its own thread, so that the broker is driven by this thread
/// alone.
///
/// Thread safety: the readers and the broker on the feed thread; [#ready] from any thread.
public final class MarketDataClusterFeed implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataClusterFeed.class);
    private static final int FRAGMENT_LIMIT = 256;

    private final List<MarketDataStreamReader> readers = new ArrayList<>();
    /// T-0511: each shard's log incarnation, as last told to the broker; the feed thread only.
    private final long[] incarnations = new long[VenueIds.TRADE_SHARDS];
    private final MatchingEventListener broker;
    private final ClusterFeedSequence sequence;
    private final MatchingEventCodec codec = new MatchingEventCodec();
    private final byte[] scratch = new byte[ClusterMarketData.MAX_EVENT_BYTES];
    private final RfqTradePrintChannel.Handler rfqPrint = this::printRfqTrade;
    private @Nullable VenueAeronClient client;
    /// T-0617 (ADR 067, section 3): RFQ's trade prints, read from RFQ's output, or `null`.
    private @Nullable MarketDataRfqPrints rfqPrints;
    private volatile boolean running = true;
    private volatile boolean ready;
    private @Nullable Thread thread;
    private long decodeFailures;

    /// Creates the feed; [#connect] adds each shard's reader.
    ///
    /// @param brokerArg the broker each event goes to
    /// @param sequenceArg the record context set before each event
    MarketDataClusterFeed(final MatchingEventListener brokerArg, final ClusterFeedSequence sequenceArg) {
        this.broker = brokerArg;
        this.sequence = sequenceArg;
    }

    /// Connects to every shard of the cluster: blocks until each has a leader.
    ///
    /// @param settings the cluster connection's settings (`market.transport.matching-channel.cluster.*`)
    /// @param clientArg the Aeron client the readers use
    void connect(final MatchingChannelCluster.Settings settings, final VenueAeronClient clientArg) {
        this.client = clientArg;
        String directory = clientArg.aeron().context().aeronDirectoryName();
        List<MatchingChannelCluster.Shard> shards = settings.shards();
        for (int i = 0; i < shards.size(); i++) {
            MatchingChannelCluster.Shard shard = shards.get(i);
            int shardId = i;
            LOG.info("Market-data cluster feed: shard {} ingress={} output={} driver={}", i,
                    shard.ingressEndpoints(), shard.outputChannel(), directory);
            MarketDataStreamReader[] own = new MarketDataStreamReader[1];
            own[0] = MarketDataStreamReader.connect(clientArg.aeron(), directory, shard.ingressEndpoints(),
                    settings.egressChannel(), shard.outputChannel(), settings.outputStreamId(),
                    new OutputStreamReader.MarketDataHandler() {
                        @Override
                        public void onMarketData(final long recordNumber, final long marketDataNumber,
                                final DirectBuffer buffer, final int offset, final int length) {
                            logIncarnation(shardId, own[0].recordIncarnation());
                            deliver(shardId, marketDataNumber, buffer, offset, length);
                        }
                    });
            addReader(own[0]);
        }
    }

    /// Adds a shard's reader, polled from the next turn of the feed thread.
    ///
    /// @param reader the reader
    void addReader(final MarketDataStreamReader reader) {
        readers.add(reader);
    }

    /// T-0617 (ADR 067, section 3): RFQ's trade prints, drained into the broker on each turn of the feed thread
    /// and closed with the feed; before [#start].
    ///
    /// @param prints the prints, started with the feed
    void rfqPrints(final MarketDataRfqPrints prints) {
        this.rfqPrints = prints;
    }

    /// Starts the feed thread, and the reader of RFQ's prints where there is one.
    void start() {
        MarketDataRfqPrints prints = rfqPrints;
        if (prints != null) {
            prints.start();
        }
        Thread t = new Thread(this::run, "md-cluster-feed");
        t.setDaemon(true);
        t.start();
        this.thread = t;
    }

    /// Whether every shard's books and trading states have arrived.
    ///
    /// @return whether ready
    public boolean ready() {
        return ready;
    }

    /// Records whose event could not be decoded (logged and skipped).
    ///
    /// @return the count
    public long decodeFailures() {
        return decodeFailures;
    }

    /// T-0511: tells the broker's listeners a shard's log incarnation before the shard's first
    /// record, and again when it changes, so that each trade print's id is made with the incarnation
    /// of its own record.
    ///
    /// @param shard the shard
    /// @param incarnation the incarnation of the record about to be delivered
    void logIncarnation(final int shard, final long incarnation) {
        if (incarnations[shard] != incarnation) {
            incarnations[shard] = incarnation;
            broker.onLogIncarnation(shard, incarnation);
        }
    }

    private void deliver(final int shard, final long marketDataNumber, final DirectBuffer buffer, final int offset,
            final int length) {
        sequence.set(shard, marketDataNumber);
        buffer.getBytes(offset, scratch, 0, length);
        try {
            codec.decode(scratch, 0, length, broker);
        } catch (final RuntimeException e) {
            decodeFailures++;
            LOG.warn("Market-data cluster feed: shard {} record {} not decoded: {}", shard, marketDataNumber,
                    e.toString());
        }
    }

    /// An RFQ trade print, on the feed thread: under RFQ's shard number in the record context, which numbers no
    /// line of the SBE feed (its lines are the matching shards'), and with its bare trade number (#628).
    private void printRfqTrade(final int instrumentId, final long tradeId, final long price, final long quantity,
            final boolean aggressorIsBuy, final long executionTimeNanos) {
        sequence.set(RfqProtocol.SHARD, 0L);
        broker.onRfqTrade(instrumentId, tradeId, price, quantity, aggressorIsBuy, executionTimeNanos);
    }

    private void run() {
        IdleStrategy idle = new BackoffIdleStrategy();
        LOG.info("Market-data cluster feed started: {} shards", readers.size());
        while (running) {
            idle.idle(pollOnce());
        }
        LOG.info("Market-data cluster feed stopped");
    }

    /// One turn of the feed thread: polls every shard's reader (a failed poll is logged, unless the
    /// feed is closing, and the others go on), then checks whether the feed has become ready.
    ///
    /// @return the work done
    int pollOnce() {
        int work = 0;
        for (int i = 0; i < readers.size(); i++) {
            try {
                work += readers.get(i).poll(FRAGMENT_LIMIT);
            } catch (final RuntimeException e) {
                if (running) {
                    LOG.warn("Market-data cluster feed: shard {} poll failed", i, e);
                }
            }
        }
        MarketDataRfqPrints prints = rfqPrints;
        if (prints != null) {
            try {
                work += prints.drain(rfqPrint);
            } catch (final RuntimeException e) {
                LOG.warn("Market-data cluster feed: an RFQ trade print failed", e);
            }
        }
        if (!ready && readers.stream().allMatch(MarketDataStreamReader::refreshed)) {
            becomeReady();
        }
        return work;
    }

    private void becomeReady() {
        ready = true;
        LOG.info("Market-data cluster feed: every shard's books and states have arrived");
    }

    @Override
    public void close() {
        running = false;
        Thread t = thread;
        if (t != null) {
            try {
                t.join(10_000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (final MarketDataStreamReader reader : readers) {
            CloseHelper.quietClose(reader);
        }
        CloseHelper.quietClose(rfqPrints);
        CloseHelper.quietClose(client);
    }
}
