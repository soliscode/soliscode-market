/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;

/// Topology C `RelayChannel` over an Aeron publication/subscription pair.
///
/// Uses the same 17-byte frame header as `ChronicleRelayChannel`:
/// `[frameType:1 | instrumentId:4 | seq:8 | bodyLength:4 | body:N]`. Each
/// `publishFrame` call writes one Aeron message; each `pollFrame` call polls
/// one fragment and invokes the handler inline.
///
/// Two factory methods select the role:
///
/// - `forPrimary(Aeron, String, int, int)` — primary-side writer:
///   opens an `ExclusivePublication`; `pollFrame` is a no-op.
/// - `forRelay(Aeron, String, int, int)` — relay-side reader: opens a
///   `Subscription`; `publishFrame` is a no-op.
///
/// Thread safety: each instance is single-threaded. The primary drives one
/// writer thread; the relay drives one poll thread.
///
/// Buffer allocation: a pre-allocated `UnsafeBuffer` wraps a `byte[]` of
/// size `FRAME_HEADER_BYTES + maxBodyBytes` for the write path. A separate
/// scratch `byte[]` of size `maxBodyBytes` is reused on every `pollFrame`.
/// The `FragmentHandler` delegate is bound once at construction to avoid
/// per-poll lambda allocation.
public final class AeronRelayChannel implements RelayChannel {

    /// Frame-header size in bytes — matches `ChronicleRelayChannel`.
    public static final int FRAME_HEADER_BYTES = 17;

    @Nullable
    private final ExclusivePublication pub;
    @Nullable
    private final Subscription sub;
    private final UnsafeBuffer writeBuffer;
    private final byte[] readBuffer;
    private final FragmentHandler fragmentDispatcher;

    @Nullable
    private RelayFrameHandler currentHandler;

    private AeronRelayChannel(
            final @Nullable ExclusivePublication pubArg,
            final @Nullable Subscription subArg,
            final int maxBodyBytes) {
        if (maxBodyBytes <= 0) {
            throw new IllegalArgumentException(
                    "maxBodyBytes must be positive: " + maxBodyBytes);
        }
        this.pub = pubArg;
        this.sub = subArg;
        byte[] writeBytes = new byte[FRAME_HEADER_BYTES + maxBodyBytes];
        this.writeBuffer = new UnsafeBuffer(writeBytes);
        this.readBuffer = new byte[maxBodyBytes];
        this.fragmentDispatcher = this::dispatchFragment;
    }

    /// Opens an `ExclusivePublication` for the primary-side write path.
    ///
    /// @param aeron connected Aeron client
    /// @param channel Aeron channel URI
    /// @param streamId stream identifier
    /// @param maxBodyBytes maximum frame-body size; sets the write-buffer
    ///                     capacity
    /// @return primary-mode channel
    public static AeronRelayChannel forPrimary(final Aeron aeron, final String channel,
                                               final int streamId, final int maxBodyBytes) {
        ExclusivePublication p = aeron.addExclusivePublication(channel, streamId);
        return new AeronRelayChannel(p, null, maxBodyBytes);
    }

    /// Opens a `Subscription` for the relay-side read path.
    ///
    /// @param aeron connected Aeron client
    /// @param channel Aeron channel URI
    /// @param streamId stream identifier
    /// @param maxBodyBytes maximum frame-body size; sets the read-scratch
    ///                     buffer capacity
    /// @return relay-mode channel
    public static AeronRelayChannel forRelay(final Aeron aeron, final String channel,
                                             final int streamId, final int maxBodyBytes) {
        Subscription s = aeron.addSubscription(channel, streamId);
        return new AeronRelayChannel(null, s, maxBodyBytes);
    }

    /// Returns true when the primary-side `ExclusivePublication` is connected
    /// to at least one subscriber. Always returns false for relay-mode
    /// instances (subscription only). Test harnesses call this after booting
    /// both contexts to avoid publishing frames before the Aeron IPC handshake
    /// completes.
    ///
    /// @return `true` when the primary-side publication is connected to at
    ///         least one subscriber, `false` otherwise (always `false` in relay mode)
    public boolean isPublicationConnected() {
        ExclusivePublication p = pub;
        return p != null && p.isConnected();
    }

    /// Primary-side write path. Encodes the 17-byte frame header into the
    /// pre-allocated `UnsafeBuffer` followed by the body bytes and offers
    /// the buffer to the `ExclusivePublication`. Returns `false` when the
    /// publication is not connected or back-pressured (all negative offer
    /// return codes map to `false`).
    @Override
    public boolean publishFrame(final byte frameType, final int instrumentId, final long seq,
                                final byte[] body, final int offset, final int length) {
        ExclusivePublication p = pub;
        if (p == null) {
            return false;
        }
        if (length < 0 || offset < 0 || offset + length > body.length) {
            throw new IllegalArgumentException(
                    "invalid body range: offset=" + offset
                    + " length=" + length + " body.length=" + body.length);
        }
        writeBuffer.putByte(0, frameType);
        writeBuffer.putInt(1, instrumentId);
        writeBuffer.putLong(5, seq);
        writeBuffer.putInt(13, length);
        if (length > 0) {
            writeBuffer.putBytes(17, body, offset, length);
        }
        return p.offer(writeBuffer, 0, FRAME_HEADER_BYTES + length) >= 0;
    }

    /// Relay-side read path — polls one Aeron fragment. If a fragment is
    /// available, the 17-byte header is parsed and the body is copied into
    /// the pre-allocated scratch buffer before `handler.onFrame` is called.
    /// Returns `true` if a frame was consumed.
    @Override
    public boolean pollFrame(final RelayFrameHandler handler) {
        Subscription s = sub;
        if (s == null) {
            return false;
        }
        this.currentHandler = handler;
        int consumed = s.poll(fragmentDispatcher, 1);
        this.currentHandler = null;
        return consumed > 0;
    }

    private void dispatchFragment(final DirectBuffer buffer, final int offset,
                                  final int length, final Header aeronHeader) {
        RelayFrameHandler h = currentHandler;
        if (h == null || length < FRAME_HEADER_BYTES) {
            return;
        }
        byte frameType = buffer.getByte(offset);
        int instrumentId = buffer.getInt(offset + 1);
        long seq = buffer.getLong(offset + 5);
        int bodyLength = buffer.getInt(offset + 13);
        if (bodyLength < 0 || bodyLength > readBuffer.length) {
            throw new IllegalStateException(
                    "frame body length " + bodyLength
                    + " exceeds scratch buffer capacity " + readBuffer.length);
        }
        if (bodyLength > 0) {
            buffer.getBytes(offset + 17, readBuffer, 0, bodyLength);
        }
        h.onFrame(frameType, instrumentId, seq, readBuffer, 0, bodyLength);
    }

    /// Back-compat `publish` — routes through `publishFrame` as a
    /// `MATCHING_EVENT` frame with `seq=0`.
    @Override
    public boolean publish(final int instrumentId, final byte[] body, final int offset, final int length) {
        return publishFrame(RelayFrameType.MATCHING_EVENT.value(), instrumentId,
                /*seq=*/0L, body, offset, length);
    }

    /// Back-compat `poll` — routes through `pollFrame`, discarding the
    /// frame-type byte and seq.
    @Override
    public boolean poll(final RelayMessageHandler handler) {
        return pollFrame((frameType, instrumentId, seq, body, bodyOffset, bodyLength) ->
                handler.onMessage(instrumentId, body, bodyOffset, bodyLength));
    }

    /// Closes the underlying publication or subscription.
    @Override
    public void close() {
        ExclusivePublication p = pub;
        if (p != null) {
            p.close();
        }
        Subscription s = sub;
        if (s != null) {
            s.close();
        }
    }
}
