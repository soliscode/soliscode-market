/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.marketdata.fixmd.ArtioFrameSender;
import com.soliscode.market.session.SessionOutboundWriter;

import uk.co.real_logic.artio.session.Session;

/// T-0259 — the market-data modules' [ArtioFrameSender]: every send goes through
/// `SessionOutboundWriter.sendNextInSequence`, under the lock of the session's library publication
/// that the market-data library's poller polls under. The market-data writer thread used to send
/// on that publication without it; when that coincided with the poller's own sends, Artio's
/// publication was corrupted and no market data was delivered from then on.
///
/// Each sending thread reuses one adapter between the two frame interfaces, so a send does not
/// allocate.
public final class LockedArtioFrameSender implements ArtioFrameSender {

    /// The one instance: it holds no state of its own.
    public static final LockedArtioFrameSender INSTANCE = new LockedArtioFrameSender();

    private static final ThreadLocal<Adapter> ADAPTERS = ThreadLocal.withInitial(Adapter::new);

    private LockedArtioFrameSender() {
    }

    @Override
    public long sendNextInSequence(final Session session, final SequencedFrame frame, final long messageType) {
        Adapter adapter = ADAPTERS.get();
        adapter.frame = frame;
        try {
            return SessionOutboundWriter.sendNextInSequence(session, adapter, messageType);
        } finally {
            adapter.frame = null;
        }
    }

    /// Presents a market-data [SequencedFrame] as the session writer's.
    private static final class Adapter implements SessionOutboundWriter.SequencedFrame {
        private @Nullable SequencedFrame frame;

        private SequencedFrame frame() {
            SequencedFrame f = frame;
            if (f == null) {
                throw new IllegalStateException("no frame being sent");
            }
            return f;
        }

        @Override
        public void frame(final int seqNum) {
            frame().frame(seqNum);
        }

        @Override
        public DirectBuffer buffer() {
            return frame().buffer();
        }

        @Override
        public int offset() {
            return frame().offset();
        }

        @Override
        public int length() {
            return frame().length();
        }
    }
}
