/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

/// Abstraction for the internal channel between primary and relay processes.
///
/// Two implementations planned (Phase E): Chronicle Queue (co-located), TCP
/// socket (cross-host). Phase C decision: the frame header carries the
/// sequence number as a first-class field —
/// `[frameType:1 | instrumentId:4 | seq:8 | bodyLength:4 | body:N]` —
/// rather than stashing seq inside the body. This lets
/// `RelayFrameDispatcher` pass seq to `IoDispatcher.dispatchDelta` /
/// `dispatchSnapshot` without parsing the body, and makes drain-path RptSeq
/// stamping correct for slow subscribers on both DELTA and SNAPSHOT frames.
///
/// The Feature 006 `publish(int, byte[], int, int)` / `poll` pair is kept
/// for back-compat with callers that predate seq-carrying frames. Those
/// callers surface through `publishFrame` / `pollFrame` with `seq == 0`.
public interface RelayChannel {

    /// Publishes a pre-encoded snapshot body to all relay consumers
    /// (Feature 006). Default seq is `0`; use
    /// `publishFrame(SNAPSHOT, ..., seq, ...)` when a non-zero RptSeq is
    /// required for Rule IMD-08 drain-path stamping.
    ///
    /// @param instrumentId the instrument identity
    /// @param body the pre-encoded FIX body bytes
    /// @param offset start offset within the body array
    /// @param length number of bytes to publish
    ///
    /// @return true if published; false if channel is full or disconnected
    boolean publish(int instrumentId, byte[] body, int offset, int length);

    /// Polls for the next available snapshot from the primary.
    /// Used by relay processes.
    ///
    /// @param handler callback invoked with (instrumentId, body, offset, length)
    ///
    /// @return true if a snapshot was consumed; false if empty
    boolean poll(RelayMessageHandler handler);

    /// Publishes a typed frame to all relay consumers (Feature 026 Rule IMD-12).
    ///
    /// The sequence number is a first-class frame-header parameter — not
    /// encoded inside `body` — so the relay-side dispatcher can pass it
    /// directly to `IoDispatcher.dispatchDelta` / `dispatchSnapshot` and the
    /// drain path can stamp RptSeq correctly without reparsing the body.
    ///
    /// Default implementation routes `RelayFrameType.MATCHING_EVENT`
    /// (`0x07`) to the existing `publish(int, byte[], int, int)` method
    /// for back-compat with Feature 006 channel implementations that
    /// don't override `publishFrame`. Frame-typed implementations
    /// preserve the frame-type byte and seq on the wire.
    ///
    /// @param frameType the frame type prefix (see `RelayFrameType.value()`)
    /// @param instrumentId the instrument identity
    /// @param seq the frame's sequence number (RptSeq source)
    /// @param body the encoded body bytes
    /// @param offset start offset within `body`
    /// @param length number of bytes to publish
    /// @return true if published; false if the channel can't carry the frame
    default boolean publishFrame(final byte frameType, final int instrumentId, final long seq,
                                 final byte[] body, final int offset, final int length) {
        if (frameType == RelayFrameType.MATCHING_EVENT.value()) {
            return publish(instrumentId, body, offset, length);
        }
        return false;
    }

    /// Polls for the next available frame from the primary. Default
    /// implementation delegates to `poll(handler)` for back-compat,
    /// surfacing each consumed body as a `MATCHING_EVENT` frame with
    /// `seq == 0`.
    ///
    /// @param handler frame-typed callback
    /// @return true if a frame was consumed; false if empty
    default boolean pollFrame(final RelayFrameHandler handler) {
        return poll((instrumentId, body, offset, length) ->
                handler.onFrame(RelayFrameType.MATCHING_EVENT.value(),
                        instrumentId, /*seq=*/0L, body, offset, length));
    }

    /// Closes this channel and releases resources.
    void close();
}
