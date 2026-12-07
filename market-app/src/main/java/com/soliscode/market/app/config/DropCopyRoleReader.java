/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.ByteBuffer;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.session.DropCopyPairer;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

/// T-0606 (ADR 064, sections 2 and 3): the drop-copy role's reader of every shard's recorded output, from
/// followers (ADR 063 rule 1), on a thread of its own: each `OUT_EVENT` record goes to drop copy's pairer with its
/// shard and identity; every other record is passed over. It keeps no place: each start reads every shard from its
/// first record kept (rule 3). A shard's reader stops as audit's does (R4 ahead of a fork, unless the fork is listed
/// in `market.output.resume-after-fork`; R8 behind the kept output), and the others read on.
///
/// Thread safety: the follower's thread calls the handler; [#caughtUp] is read from any thread.
public final class DropCopyRoleReader implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DropCopyRoleReader.class);

    private final OutputFollower follower;
    private final DropCopyPairer pairer;
    private final SbeCodec codec = new SbeCodec();
    private final ByteBuffer decodeBuffer = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
    private final UnsafeBuffer decodeView = new UnsafeBuffer(decodeBuffer);

    /// Creates the reader; it reads nothing until [#start].
    ///
    /// @param settings where it reads from
    /// @param forks the forks the operator listed
    /// @param pairerArg drop copy's pairer
    public DropCopyRoleReader(final OutputFollower.Settings settings, final OutputFollower.ForkList forks,
            final DropCopyPairer pairerArg) {
        this.pairer = pairerArg;
        this.follower = new OutputFollower(settings, new OutputFollower.Rules((shard, first) -> null, true, forks),
                new Handler(), "drop-copy-output");
    }

    /// Starts reading.
    public void start() {
        follower.start();
        LOG.info("Drop copy: reading every shard's output from its first record kept");
    }

    /// Whether every shard's reader has reached the end of its recording since the start (DC-10's gating).
    ///
    /// @return `true` once caught up
    public boolean caughtUp() {
        return follower.caughtUp();
    }

    @Override
    public void close() {
        follower.close();
    }

    /// The records, on the follower's thread.
    private final class Handler implements OutputFollower.Handler {

        @Override
        public void onRecord(final int shard, final Place place, final DirectBuffer buffer, final int offset,
                final int length) {
            int kindField = buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET);
            if (ClusterProtocol.kindOf(kindField) != ClusterProtocol.OUT_EVENT) {
                return;
            }
            decodeView.putBytes(0, buffer, offset + ClusterProtocol.OUT_BODY_OFFSET,
                    length - ClusterProtocol.OUT_BODY_OFFSET);
            MatchingEvent event = codec.decode(decodeBuffer, 0);
            pairer.onEvent(event, shard, place.incarnation(), place.recordNumber());
        }

        @Override
        public void startedAt(final int shard, final long firstRecordNumber) {
            LOG.info("Drop copy: shard {} read from its first record kept, record {}", shard, firstRecordNumber);
        }

        @Override
        public void tookUpAtFork(final int shard, final Place had, final Place fork, final long boundary) {
            LOG.warn("Drop copy: shard {} takes up at the fork to incarnation {} (record {}), as listed in "
                    + "market.output.resume-after-fork; reports read past the restore boundary {} were sent",
                    shard, Long.toHexString(fork.incarnation()), fork.recordNumber(), boundary);
        }
    }
}
