/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.concurrent.ThreadLocalRandom;

import org.agrona.DirectBuffer;

import com.soliscode.market.api.MatchingEvent;

import io.aeron.Aeron;

/// T-0266 — a market-data process's reader of one shard's output stream: it delivers the stream's
/// market-data records ([ClusterProtocol#OUT_MD]) once each and in order, as [OutputStreamReader]
/// does, with replay on a gap or a new leader and tail loss caught by the leader's announcements.
///
/// It starts from the stream's current record, not its first: what came before is in the books,
/// and it asks the shard for those ([ClusterProtocol#BOOK_REFRESH]) instead, again every
/// [#REFRESH_RETRY_NANOS] until the refresh's end record, with its own token, arrives. From then on
/// [#refreshed] is true: every instrument's book and trading state has been delivered.
///
/// The cluster client sends no commands; it carries the replay and refresh requests and receives
/// the leader's announcements. Before each refresh request it asks the members to add this reader's
/// endpoint to the output stream's destinations ([ClusterProtocol#ADD_OUTPUT_DESTINATION]), so that a
/// process the members were not started with (a scale-up) receives the stream.
///
/// Thread safety: one thread.
public final class MarketDataStreamReader implements AutoCloseable {

    /// How long a refresh request waits for its end record before it is sent again.
    public static final long REFRESH_RETRY_NANOS = 5_000_000_000L;

    private final ClusterCommandClient client;
    private final OutputStreamReader<MatchingEvent> reader;
    private final OutputStreamReader.MarketDataHandler handler;
    private final String endpoint;
    private final long token = ThreadLocalRandom.current().nextLong() | 1L;
    private boolean refreshed;
    private boolean refreshRequested;
    private long refreshRequestedAt;

    private MarketDataStreamReader(final ClusterCommandClient clientArg, final Aeron aeron, final String outputChannel,
            final int outputStreamId, final OutputStreamReader.MarketDataHandler handlerArg) {
        this.client = clientArg;
        this.handler = handlerArg;
        this.endpoint = outputChannel;
        this.reader = new OutputStreamReader<>(aeron, outputChannel, outputStreamId, new MatchingEventReader(),
                (number, command, event) -> { }, client::requestReplay);
        reader.startAtFirstRecordReceived();
        reader.onMarketData(new OutputStreamReader.MarketDataHandler() {
            @Override
            public void onMarketData(final long recordNumber, final long marketDataNumber, final DirectBuffer buffer,
                    final int offset, final int length) {
                handler.onMarketData(recordNumber, marketDataNumber, buffer, offset, length);
            }

            @Override
            public void onRefreshed(final long recordNumber, final long refreshToken) {
                if (refreshToken == token) {
                    refreshed = true;
                }
                handler.onRefreshed(recordNumber, refreshToken);
            }
        });
        client.onNewLeader(reader::onNewLeader);
        client.onRecords(reader::expect);
    }

    /// Connects to a shard's cluster and subscribes to its output stream. Blocks until a leader
    /// accepts the client, as [ClusterCommandClient#connect] does.
    ///
    /// @param aeron the process's Aeron client
    /// @param aeronDirectoryName its media driver
    /// @param ingressEndpoints the members' ingress endpoints (`id=host:port,...`)
    /// @param egressChannel where the leader replies (`aeron:udp?endpoint=host:0`)
    /// @param outputChannel the output stream's channel at this process
    /// @param outputStreamId the output stream's id
    /// @param handler receives the market-data records
    /// @return the reader
    public static MarketDataStreamReader connect(final Aeron aeron, final String aeronDirectoryName,
            final String ingressEndpoints, final String egressChannel, final String outputChannel,
            final int outputStreamId, final OutputStreamReader.MarketDataHandler handler) {
        // No commands: a small outbox, and resends never arise.
        ClusterCommandClient client = ClusterCommandClient.connect(aeronDirectoryName, ingressEndpoints, egressChannel,
                0, 16, Long.MAX_VALUE / 2, (request, outcome, command) -> { });
        return new MarketDataStreamReader(client, aeron, outputChannel, outputStreamId, handler);
    }

    /// Polls the cluster client and the stream, and asks for the refresh until it has arrived.
    ///
    /// @param limit the most fragments to read
    /// @return the work done
    public int poll(final int limit) {
        int work = client.poll();
        if (!refreshed) {
            long now = System.nanoTime();
            // T-0511: nothing is asked before the shard's incarnation is known. A refresh would write
            // nothing then, and the destination request before it would be one more entry in the log
            // on every poll.
            if (client.incarnation() != 0L
                    && (!refreshRequested || now - refreshRequestedAt > REFRESH_RETRY_NANOS)
                    && client.requestOutputDestination(endpoint) && client.requestBookRefresh(token)) {
                refreshRequested = true;
                refreshRequestedAt = now;
            }
        }
        return work + reader.poll(limit);
    }

    /// T-0511: the log incarnation of the record being delivered to the handler; valid during its
    /// call. A trade print's incarnation is its record's.
    ///
    /// @return the incarnation
    public long recordIncarnation() {
        return reader.recordIncarnation();
    }

    /// Whether this reader's book refresh has been delivered.
    ///
    /// @return whether refreshed
    public boolean refreshed() {
        return refreshed;
    }

    /// The number of the last record delivered.
    ///
    /// @return the record number
    public long lastRecordNumber() {
        return reader.lastEventNumber();
    }

    /// Whether a leader's stream is connected.
    ///
    /// @return whether connected
    public boolean isConnected() {
        return reader.isConnected();
    }

    @Override
    public void close() {
        reader.close();
        client.close();
    }
}
