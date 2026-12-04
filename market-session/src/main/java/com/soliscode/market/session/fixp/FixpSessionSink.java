/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.util.concurrent.locks.ReentrantLock;

import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.session.OrderEntrySink;

/// A FIXP session's [OrderEntrySink] (Feature 042 design §3.4, §4.2; tech design decision 9): each
/// report, cancel reject and mass cancel report is encoded, numbered and stored, whether a
/// connection is established or not (Rule RTX-4); the connection writes it from the store. One per
/// configured session, kept for the acceptor's lifetime.
///
/// **Live.** [#isLive] is whether a connection is established: a sink that is not live is reported
/// to as a session held offline is, so that the cancels of a cancel on disconnect release the
/// session's pending cancel-all and its next Establish is taken.
///
/// **Exactly once across a restart (Rule RTX-6, design §3.6).** A journal event at or below the
/// highest position the store holds from its shard is not stored again: the outbound poller's
/// catch-up may route it twice. The check, the encoding and the append are one step under the
/// session's lock, so a supersession or an append from the acceptor's thread cannot come between.
///
/// Thread safety: the outbound poller's thread and the acceptor's both call it; each call holds the
/// session's lock throughout, which also guards the encoder and the frame. It allocates nothing.
final class FixpSessionSink implements OrderEntrySink {

    private final FixpSession session;
    private final FixpReportEncoder encoder;
    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);
    private volatile boolean live;

    /// Creates the sink of a session.
    ///
    /// @param sessionArg the configured session
    /// @param encoderArg the sink's own encoder
    FixpSessionSink(final FixpSession sessionArg, final FixpReportEncoder encoderArg) {
        this.session = sessionArg;
        this.encoder = encoderArg;
    }

    /// Returns the configured session.
    ///
    /// @return the session
    FixpSession session() {
        return session;
    }

    @Override
    public long droppedUnsent() {
        return session.evictedUnsent();
    }

    /// Sets whether a connection is established.
    ///
    /// @param liveArg whether one is
    void live(final boolean liveArg) {
        this.live = liveArg;
    }

    @Override
    public String participantCompId() {
        return session.compId();
    }

    @Override
    public boolean isLive() {
        return live;
    }

    @Override
    public long report(final OeExecReportView view, final boolean possResend, final int shard,
            final long journalPosition) {
        ReentrantLock lock = session.lock();
        lock.lock();
        try {
            if (session.holds(shard, journalPosition)) {
                return FixpSession.ALREADY_HELD;
            }
            int length = encoder.executionReport(view, possResend, frame, 0);
            return session.append(frame, 0, length, shard, journalPosition);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long cancelReject(final OeCancelRejectView view, final int shard, final long journalPosition) {
        ReentrantLock lock = session.lock();
        lock.lock();
        try {
            if (session.holds(shard, journalPosition)) {
                return FixpSession.ALREADY_HELD;
            }
            int length = encoder.cancelReject(view, frame, 0);
            return session.append(frame, 0, length, shard, journalPosition);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long massCancelReport(final OeMassCancelReportView view, final int shard, final long journalPosition) {
        ReentrantLock lock = session.lock();
        lock.lock();
        try {
            if (session.holds(shard, journalPosition)) {
                return FixpSession.ALREADY_HELD;
            }
            int length = encoder.massCancelReport(view, frame, 0);
            return session.append(frame, 0, length, shard, journalPosition);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public String toString() {
        return "FIXP " + session.compId();
    }
}
