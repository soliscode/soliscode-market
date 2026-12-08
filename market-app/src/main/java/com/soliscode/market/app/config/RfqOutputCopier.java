/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.rfq.RfqTradeReporter;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

/// T-0614 (ADR 066, section 5): a gateway's copy of RFQ's output. It reads the output's recording from a member
/// (the reader's rule of ADR 055: a follower when there is one, [OutputFollower]) and appends each event to the
/// gateway's RFQ journal, stamped with its record's number and log incarnation, so that the response poller,
/// audit, settlement and the event feed read the journal as they did (until T-0617). It reads from the
/// recording's first record and passes over those the journal already holds (by record number).
///
/// On gateway 1 it also prints each RFQ trade to market data (ADR 066, section 8), once, from its requester's
/// leg, but not while it catches up at its start, as the engine's replay printed nothing.
///
/// Thread safety: the records are copied on the follower's thread; [#caughtUp] may be called from any thread.
public final class RfqOutputCopier implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RfqOutputCopier.class);

    private final OutputFollower follower;
    private final RfqEventJournal journal;
    private final RfqTradeReporter prints;
    private final RfqEventCodec codec = new RfqEventCodec();
    private final UnsafeBuffer scratch = new UnsafeBuffer(new byte[RfqProtocol.MAX_RECORD_LENGTH]);
    private long lastCopied;
    private long lastPrinted;
    private final AtomicLong copied = new AtomicLong();
    /// The log incarnation of the journal's first copied event: its RFQ log's first incarnation; 0 for none.
    private final long journalRoot;
    /// Why the copy stopped of its own accord: the recording is of another RFQ log than the journal.
    private volatile @Nullable String refused;

    /// Creates the copier; it reads nothing until [#start].
    ///
    /// @param settings RFQ's cluster's members, as one shard, and the follower's endpoints
    /// @param journalArg the gateway's RFQ journal
    /// @param printsArg where gateway 1 prints RFQ trades; [RfqTradeReporter#none] on the others
    public RfqOutputCopier(final OutputFollower.Settings settings, final RfqEventJournal journalArg,
            final RfqTradeReporter printsArg) {
        this.journal = journalArg;
        this.prints = printsArg;
        long[] place = journalPlace(journalArg);
        this.lastCopied = place[0];
        this.journalRoot = place[1];
        this.lastPrinted = lastCopied;
        this.follower = new OutputFollower(settings, OutputFollower.Rules.FROM_THE_FIRST, new OutputFollower.Handler() {
            @Override
            public void onRecord(final int shard, final Place place, final DirectBuffer buffer, final int offset,
                    final int length) {
                copy(place, buffer, offset, length);
            }

            @Override
            public void startedAt(final int shard, final long firstRecordNumber) {
                LOG.info("RFQ output copy: the recording starts at record {}", firstRecordNumber);
            }
        }, "rfq-output-copier");
    }

    /// The settings of a follower of RFQ's cluster.
    ///
    /// @param cluster RFQ's cluster
    /// @param aeronDirectory the gateway's media driver
    /// @return the follower's settings
    public static OutputFollower.Settings followerSettings(final RfqClusterSettings cluster,
            final String aeronDirectory) {
        ShardSource source = new ShardSource(cluster.hosts(), cluster.basePort(), RfqProtocol.SHAPE);
        return new OutputFollower.Settings(List.of(source), aeronDirectory, cluster.replayEndpoint(),
                cluster.host() + ":0", cluster.host() + ":0");
    }

    /// Starts copying, on the follower's own thread.
    public void start() {
        LOG.info("RFQ output copy: from the recording's first record, the journal holding records up to {}",
                lastCopied);
        follower.start();
    }

    /// Whether the copy has reached the recording's end since its start.
    ///
    /// @return whether it has
    public boolean caughtUp() {
        return follower.caughtUp();
    }

    /// Why the copy stopped, if it has.
    ///
    /// @return the reason, or `null`
    public @Nullable String failure() {
        String own = refused;
        return own != null ? own : follower.failure(0);
    }

    /// The events copied since the start.
    ///
    /// @return the count
    public long copied() {
        return copied.get();
    }

    void copy(final Place place, final DirectBuffer buffer, final int offset, final int length) {
        if (refused != null) {
            return;
        }
        if (journalRoot != 0L && place.firstIncarnation() != journalRoot) {
            // ADR 066 (section 5): the journal is a copy of another RFQ log (its directories were moved away): its
            // record numbers mean nothing here, and are not read as this log's.
            refused = "the RFQ journal is a copy of RFQ log " + Long.toHexString(journalRoot) + ", and RFQ's cluster's "
                    + "log is " + Long.toHexString(place.firstIncarnation()) + ": move the gateway's RFQ journal away "
                    + "before starting";
            LOG.error("RFQ output copy stopped: {}", refused);
            return;
        }
        int kind = ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET));
        if (kind != ClusterProtocol.OUT_EVENT || place.recordNumber() <= lastCopied) {
            return;
        }
        int bodyLength = length - ClusterProtocol.OUT_BODY_OFFSET;
        scratch.putBytes(0, buffer, offset + ClusterProtocol.OUT_BODY_OFFSET, bodyLength);
        RfqEventCodec.stampRecord(scratch, 0, place.recordNumber(), place.incarnation());
        RfqEvent event = codec.decode(scratch, 0);
        journal.append(event);
        lastCopied = place.recordNumber();
        copied.incrementAndGet();
        if (event.eventType() == RfqEvent.TRADE_EXECUTED && event.tradeId() > lastPrinted) {
            // The requester's leg comes first; the print is once a trade, as the engine printed it.
            lastPrinted = event.tradeId();
            if (follower.caughtUp()) {
                prints.reportTrade(event.instrumentId(), event.tradeId(), event.price(), event.quantity(),
                        event.side() == 0, event.transactTimeMs());
            }
        }
    }

    /// The number of the last record a journal holds and its first event's log incarnation; 0 for none.
    private static long[] journalPlace(final RfqEventJournal journal) {
        long last = 0L;
        long root = 0L;
        try (RfqEventReader reader = journal.readerAfter(0L)) {
            RfqEvent event;
            while ((event = reader.poll()) != null) {
                last = Math.max(last, event.recordNumber());
                if (root == 0L) {
                    root = event.logIncarnation();
                }
            }
        }
        return new long[] {last, root};
    }

    @Override
    public void close() {
        follower.close();
    }
}
