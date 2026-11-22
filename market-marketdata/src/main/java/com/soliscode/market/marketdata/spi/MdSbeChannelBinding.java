/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

import java.util.List;

import org.agrona.MutableDirectBuffer;

/// Per-channel transport binding owned by an {@link MdSbeFormatPlugin}.
///
/// Each plugin owns one or more channels. For an Aeron-multicast plugin
/// (F-037 default), the typical channels are `live`, `live-a`, `live-b`,
/// `snapshot` — each a distinct multicast group with its own
/// `Publication`. For a TCP plugin (F-037 Phase 3 fallback), a channel
/// is the listener socket plus the set of currently-connected subscribers.
///
/// The matching thread invokes {@link #publish} for every event the
/// plugin emits on this channel, after stamping the channel-specific
/// `seqNum` field in the buffer. The implementation MUST be allocation-
/// free per Rule PLG-5; the buffer is owned by the caller and is
/// guaranteed valid only for the duration of the `publish` call.
///
/// Per-channel monotonic sequence numbers come from {@link #nextSeqNum};
/// the plugin stamps the value into the message body before publishing.
public interface MdSbeChannelBinding {

    /// Stable channel name within the plugin. Used in logs, metrics,
    /// and the control-plane subscribe-accept reply.
    ///
    /// @return the stable channel name
    String channelName();

    /// Transport kind for this channel. The MD subsystem uses this for
    /// metrics aggregation and operator visibility; the plugin itself
    /// owns the publish path.
    ///
    /// @return the transport kind of this channel
    MdSbeTransportKind kind();

    /// Per-channel monotonic counter. Each call returns the next
    /// sequence number to stamp on an outbound message. Starts at 1.
    /// Implementation MUST be thread-safe if the plugin emits from
    /// multiple threads (the in-tree default plugin emits only from
    /// the matching dispatch thread, so a plain `long` counter suffices).
    ///
    /// @return the next per-channel sequence number to stamp
    long nextSeqNum();

    /// Publishes the given buffer range on this channel. Called from the
    /// matching thread; MUST be allocation-free and MUST NOT block.
    ///
    /// On transport-level back-pressure or transient failure (e.g.,
    /// Aeron `Publication.offer` returns `BACK_PRESSURED` /
    /// `NOT_CONNECTED`), the implementation logs + increments an error
    /// metric + returns. It MUST NOT retry; the matching thread cannot
    /// block. Subscribers recover via the snapshot + retransmission
    /// path (F-037 Phase 2).
    ///
    /// @param buffer buffer containing the encoded message bytes
    /// @param offset starting offset within the buffer
    /// @param length number of valid bytes
    void publish(MutableDirectBuffer buffer, int offset, int length);

    /// Where a subscriber listens for this channel (T-0232): one descriptor per underlying
    /// transport endpoint, in the binding's order (for an A/B pair, A then B). The control plane
    /// hands them to an accepted subscriber. A binding with nothing to tell returns an empty list.
    ///
    /// For an Aeron channel a descriptor is `<channel URI>;stream=<stream id>`.
    ///
    /// @return the endpoint descriptors, possibly empty
    default List<String> endpoints() {
        return List.of();
    }
}
