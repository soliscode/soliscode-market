/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0266 — the matching cluster's market data: the processors' books, trades and trading states
/// reach a consumer of the output stream as market-data records, numbered in the shard's own
/// gap-free sequence; a book refresh writes every instrument's book and state, then its end record;
/// and writing them allocates nothing on the leader's service thread.
@Tag("cluster-spike")
class MatchingClusterMarketDataTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final int TRADED = 1;
    private static final int QUIET = 2;
    private static final int RESEND_MS = 2_000;
    /// Orders that warm the book's and the market data's paths first: C2 compiles them, and escape
    /// analysis removes the book iterators' allocations, after many thousand (T-0092's 4,000 left
    /// some runs allocating). Every one rests: with the measured ones, under the venue's 16,384
    /// orders an instrument.
    private static final int WARM_UP = 12_000;
    private static final int MEASURED = 100;

    private final List<long[]> records = new ArrayList<>();
    private final Set<Long> refreshed = new HashSet<>();
    private long nextOrderId = 1;
    private long acks;
    private long lastMarketDataNumber;
    private boolean gapFree = true;

    @Test
    @DisplayName("books trades and states reach the consumer numbered and refreshed")
    void booksTradesAndStatesReachTheConsumerNumberedAndRefreshed() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("market-data"), 3,
                new SpikeVenue(new int[] {TRADED, QUIET}, 1 << 14, 0).withMarketData(), "backoff", 2_000, 1 << 14)) {
            cluster.awaitLeader(TIMEOUT);
            try (ClusterSessionTransport venue = connect(cluster);
                 MarketDataStreamReader reader = MarketDataStreamReader.connect(cluster.clientAeron(),
                         cluster.clientAeronDirectory(), cluster.ingressEndpoints(), "aeron:udp?endpoint=127.0.0.1:0",
                         cluster.outputChannel(), ClusterProtocol.OUTPUT_STREAM_ID, handler())) {
                Runnable work = () -> {
                    reader.poll(256);
                    MatchingEvent event;
                    while ((event = venue.poll()) != null) {
                        if (event.execType() == ExecType.NEW.wireValue()) {
                            acks++;
                        }
                    }
                };

                // At start, the reader asks for every instrument's book and state, the quiet one's too.
                SpikeCluster.await(reader::refreshed, TIMEOUT, work, "the reader's book refresh");
                assertThat(refreshed).hasSize(1);
                assertThat(records).as("a book and a state of each instrument")
                        .anyMatch(r -> r[1] == SpikeMarketData.BOOK && r[2] == QUIET)
                        .anyMatch(r -> r[1] == SpikeMarketData.STATE && r[2] == QUIET)
                        .anyMatch(r -> r[1] == SpikeMarketData.BOOK && r[2] == TRADED)
                        .anyMatch(r -> r[1] == SpikeMarketData.STATE && r[2] == TRADED);
                assertThat(records.get(0)[0]).as("the shard's first market-data record").isEqualTo(1L);

                // A bid rests, an ask fills it: books and a trade.
                assertThat(venue.send(order(TRADED, 0, 100))).isTrue();
                assertThat(venue.send(order(TRADED, 1, 100))).isTrue();
                SpikeCluster.await(() -> has(SpikeMarketData.TRADE, TRADED), TIMEOUT, work, "the trade's market data");

                assertAllocationFree(cluster, venue, work);
                assertThat(gapFree).as("market-data numbers with no gaps").isTrue();
            }
        }
    }

    private OutputStreamReader.MarketDataHandler handler() {
        return new OutputStreamReader.MarketDataHandler() {
            @Override
            public void onMarketData(final long recordNumber, final long marketDataNumber, final DirectBuffer buffer,
                    final int offset, final int length) {
                gapFree &= lastMarketDataNumber == 0 || marketDataNumber == lastMarketDataNumber + 1;
                lastMarketDataNumber = marketDataNumber;
                records.add(new long[] {marketDataNumber, buffer.getByte(offset), buffer.getInt(offset + 1)});
            }

            @Override
            public void onRefreshed(final long recordNumber, final long token) {
                refreshed.add(token);
            }
        };
    }

    /// Once warm, a run of orders that change the book writes its market data without allocating on
    /// the leader's service thread (as T-0092's migration test measures the tap).
    private void assertAllocationFree(final SpikeCluster cluster, final ClusterSessionTransport venue,
            final Runnable work) {
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        // Bids at ten levels below every ask: they rest, and each changes the book's top ten levels,
        // so each writes one book record.
        long warmedRecords = lastMarketDataNumber + WARM_UP;
        for (int i = 0; i < WARM_UP; i++) {
            assertThat(venue.send(order(TRADED, 0, 90 + i % 10))).isTrue();
            work.run();
        }
        SpikeCluster.await(() -> lastMarketDataNumber >= warmedRecords, TIMEOUT, work, "the warm-up's book records");
        long thread = cluster.service(cluster.awaitLeader(TIMEOUT)).serviceThreadId();
        long before = threads.getThreadAllocatedBytes(thread);
        long measuredRecords = lastMarketDataNumber + MEASURED;
        for (int i = 0; i < MEASURED; i++) {
            // At the warmed levels: a new level's queue grows as it fills, which is the book's own
            // allocation, not the market data's.
            assertThat(venue.send(order(TRADED, 0, 90 + i % 10))).isTrue();
            work.run();
        }
        SpikeCluster.await(() -> lastMarketDataNumber >= measuredRecords, TIMEOUT, work,
                "the measured orders' book records");
        assertThat(threads.getThreadAllocatedBytes(thread) - before)
                .as("bytes allocated by the leader's service thread writing market data").isZero();
    }

    private boolean has(final byte kind, final int instrumentId) {
        return records.stream().anyMatch(r -> r[1] == kind && r[2] == instrumentId);
    }

    private static ClusterSessionTransport connect(final SpikeCluster cluster) {
        return ClusterSessionTransport.connect(cluster.clientAeron(), cluster.clientAeronDirectory(),
                cluster.ingressEndpoints(), "aeron:udp?endpoint=127.0.0.1:0", cluster.outputChannel(),
                ClusterProtocol.OUTPUT_STREAM_ID, 1, 1, Duration.ofMillis(RESEND_MS).toNanos());
    }

    private MutableMatchingCommand order(final int instrumentId, final int side, final long price) {
        long orderId = nextOrderId++;
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(orderId).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(price).quantity(10).accountId(1 + side).firmId(1).clOrdId("");
    }
}
