/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

/// Frame-typed callback for `RelayChannel.pollFrame` (Feature 026 Rule IMD-12).
/// Generalises the existing snapshot-only `RelayMessageHandler` to carry the
/// frame type byte and the frame's sequence number alongside the body.
///
/// The sequence number is a first-class frame-header field (Phase C
/// decision): concrete `RelayChannel` implementations in Phase E will encode
/// it as `[frameType:1 | instrumentId:4 | seq:8 | length:4 | body:N]`.
/// Legacy snapshot-only callers (Feature 006 `poll` / `RelayMessageHandler`)
/// surface as `pollFrame` with `seq == 0`.
@FunctionalInterface
public interface RelayFrameHandler {

    /// Handles a relayed frame.
    ///
    /// @param frameType the frame type prefix (see `RelayFrameType`)
    /// @param instrumentId the instrument identity carried in the frame
    /// @param seq the frame's sequence number (`0` for legacy snapshot-only
    ///            polls that pre-date the seq-carrying frame header)
    /// @param body the encoded frame bytes
    /// @param offset start offset within `body`
    /// @param length number of valid bytes
    void onFrame(byte frameType, int instrumentId, long seq,
                 byte[] body, int offset, int length);
}
