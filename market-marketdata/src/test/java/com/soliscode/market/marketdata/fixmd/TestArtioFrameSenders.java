/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

/// T-0259 — an [ArtioFrameSender] for unit tests, which have one thread and no library poller:
/// takes the next sequence number, frames and sends, with no lock. The venue sends through the
/// publication lock (`LockedArtioFrameSender`).
public final class TestArtioFrameSenders {

    /// Sends directly on the session.
    public static final ArtioFrameSender UNSERIALISED = (session, frame, messageType) -> {
        final int seqNum = session.lastSentMsgSeqNum() + 1;
        frame.frame(seqNum);
        return session.trySend(frame.buffer(), frame.offset(), frame.length(), seqNum, messageType);
    };

    private TestArtioFrameSenders() {
    }
}
