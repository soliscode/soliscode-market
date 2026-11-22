/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.ArrayList;
import java.util.List;

import org.agrona.CloseHelper;
import org.agrona.MutableDirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.marketdata.ClusterFeedSequence;
import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import io.aeron.ExclusivePublication;

/// T-0266 — the SBE feed's live channel in a venue whose market data comes from the matching
/// cluster, published by several market-data processes: each shard is a channel of its own, with
/// a line A and a line B, and each process publishes one line at most (the line of the slot it
/// holds, [#line]), or none (a spare, or a slot with no line).
///
/// A message's sequence number is the market-data number of the cluster record it comes from
/// ([ClusterFeedSequence]): the two lines' publishers, and a spare that takes a line over,
/// number every message the same way, with no gap and no repeat. (The plugin stamps one message
/// per record.) Without the line, a message is numbered and dropped.
///
/// Thread safety: [#publish] and [#nextSeqNum] on the feed thread; [#line] from any thread.
public final class ClusterLineChannelBinding implements MdSbeChannelBinding {

    /// A line of the feed.
    public enum Line {
        /// Line A.
        A,
        /// Line B.
        B
    }

    /// Opens the publication of one shard's line.
    @FunctionalInterface
    public interface LineOpener {

        /// Opens it.
        ///
        /// @param shard the shard
        /// @param line the line
        /// @return the publication
        ExclusivePublication open(int shard, Line line);
    }

    private static final Logger LOG = LoggerFactory.getLogger(ClusterLineChannelBinding.class);

    private final String channelName;
    private final MdSbeTransportKind kind;
    private final ClusterFeedSequence sequence;
    private final int shards;
    private final LineOpener opener;
    private final List<String> endpoints;
    private final @Nullable AutoCloseable resources;
    private volatile ExclusivePublication @Nullable [] publications;
    private @Nullable Line line;
    private long dropped;

    /// Creates the binding, publishing no line yet.
    ///
    /// @param channelNameArg the channel's name
    /// @param kindArg its transport kind
    /// @param sequenceArg the record being delivered
    /// @param shardsArg how many shards the venue has
    /// @param openerArg opens a shard's line
    /// @param endpointsArg every shard's line A and line B endpoints, for the control plane
    /// @param resourcesArg closed with the binding (an Aeron client of its own), or `null`
    public ClusterLineChannelBinding(final String channelNameArg, final MdSbeTransportKind kindArg,
            final ClusterFeedSequence sequenceArg, final int shardsArg, final LineOpener openerArg,
            final List<String> endpointsArg, final @Nullable AutoCloseable resourcesArg) {
        this.channelName = channelNameArg;
        this.kind = kindArg;
        this.sequence = sequenceArg;
        this.shards = shardsArg;
        this.opener = openerArg;
        this.endpoints = List.copyOf(endpointsArg);
        this.resources = resourcesArg;
    }

    /// Sets the line this process publishes, opening every shard's publication of it and closing
    /// the old line's.
    ///
    /// @param lineArg the line, or `null` for none
    public synchronized void line(final @Nullable Line lineArg) {
        if (lineArg == line) {
            return;
        }
        ExclusivePublication[] old = publications;
        ExclusivePublication[] opened = null;
        if (lineArg != null) {
            opened = new ExclusivePublication[shards];
            for (int shard = 0; shard < shards; shard++) {
                opened[shard] = opener.open(shard, lineArg);
            }
        }
        publications = opened;
        line = lineArg;
        if (old != null) {
            for (final ExclusivePublication publication : old) {
                CloseHelper.quietClose(publication);
            }
        }
        LOG.info("SBE live channel {}: publishing line {}", channelName, lineArg == null ? "none" : lineArg);
    }

    /// The line this process publishes.
    ///
    /// @return the line, or `null` for none
    public synchronized @Nullable Line line() {
        return line;
    }

    /// Messages not published because the process had no line, or the shard none.
    ///
    /// @return the count
    public long dropped() {
        return dropped;
    }

    @Override
    public String channelName() {
        return channelName;
    }

    @Override
    public MdSbeTransportKind kind() {
        return kind;
    }

    @Override
    public long nextSeqNum() {
        return sequence.marketDataNumber();
    }

    @Override
    public void publish(final MutableDirectBuffer buffer, final int offset, final int length) {
        ExclusivePublication[] current = publications;
        int shard = sequence.shard();
        if (current == null || shard >= current.length) {
            dropped++;
            return;
        }
        // As AeronChannelBinding: never retried, never waited for; a subscriber recovers a lost
        // message from the other line or the snapshot channel.
        current[shard].offer(buffer, offset, length);
    }

    @Override
    public List<String> endpoints() {
        return new ArrayList<>(endpoints);
    }

    /// Closes the line's publications, and the binding's own resources.
    public void close() {
        line(null);
        CloseHelper.quietClose(resources);
    }
}
