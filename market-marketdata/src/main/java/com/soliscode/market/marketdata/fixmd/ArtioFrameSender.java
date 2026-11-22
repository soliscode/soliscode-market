/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import org.agrona.DirectBuffer;

import uk.co.real_logic.artio.session.Session;

/// T-0259 — how a message framed outside Artio's encoders reaches a session: with the session's
/// next sequence number, serialised with every other send on the session's library publication.
///
/// Artio's library publication is single-threaded and shared by every session of the library,
/// and the library's poller sends on it too (heartbeats, logon, logout, rejects). A market-data
/// writer thread that sends on it at the same time corrupts it: Artio's own encoding fails
/// (`IndexOutOfBoundsException` in `GatewayPublication.saveMessage`), the claimed message is never
/// committed, and nothing more sent through that library ever arrives, on any session. That
/// stopped all market data under load while trading carried on (simulator M-11). A sequence
/// number read outside the same serialisation can also be taken twice.
///
/// The venue implements this with `SessionOutboundWriter.sendNextInSequence`, under the lock its
/// library pollers poll under. This module cannot see that class (it depends on `market-api`
/// only), so the venue's wiring passes it in.
@FunctionalInterface
public interface ArtioFrameSender {

    /// Frames `frame` with the session's next sequence number and sends it, serialised with every
    /// other send on the session's publication.
    ///
    /// @param session the Artio session
    /// @param frame the message, framed by this call
    /// @param messageType Artio packed message type
    /// @return the Aeron position; negative on back-pressure or failure (the number is then unused)
    long sendNextInSequence(Session session, SequencedFrame frame, long messageType);

    /// A message that is framed once its sequence number is known.
    interface SequencedFrame {

        /// Frames the message with the given sequence number.
        ///
        /// @param seqNum the sequence number to encode in the frame
        void frame(int seqNum);

        /// Returns the buffer holding the framed message.
        ///
        /// @return the buffer (valid after [#frame])
        DirectBuffer buffer();

        /// Returns the frame's offset in [#buffer()].
        ///
        /// @return the offset
        int offset();

        /// Returns the frame's length in bytes.
        ///
        /// @return the length
        int length();
    }
}
