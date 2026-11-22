/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Used by the primary process to write `MATCHING_EVENT` frame bodies to
/// the `RelayChannel`. One write per matching event regardless of the
/// downstream relay count.
///
/// T-0110 strangled the F-026 substrate: the legacy `publish` /
/// `publishDelta` / `publishEmptySnapshot` entry points were removed
/// when the SNAPSHOT / DELTA / EMPTY_SNAPSHOT frame types disappeared.
public class RelayPublisher {

    private static final Logger LOG = LoggerFactory.getLogger(RelayPublisher.class);

    private final RelayChannel channel;

    /// Creates a publisher writing to the given relay channel.
    ///
    /// @param channelArg the relay channel
    public RelayPublisher(final RelayChannel channelArg) {
        this.channel = channelArg;
    }

    /// Publishes a `MATCHING_EVENT (0x07)` frame on the relay channel
    /// (T-0110). `body` is the `MatchingEventCodec`-produced payload
    /// (sub-type byte plus event fields). The frame header carries
    /// `instrumentId` and `seq` redundantly with the body so the
    /// relay-side consumer can route without decoding the codec body.
    ///
    /// @param instrumentId the instrument identity
    /// @param seq          the per-instrument sequence number
    /// @param body         the codec-encoded matching-event body
    /// @param offset       start offset within `body`
    /// @param length       number of valid bytes in `body`
    public void publishMatchingEvent(final int instrumentId, final long seq,
                                     final byte[] body, final int offset, final int length) {
        boolean published = channel.publishFrame(
                RelayFrameType.MATCHING_EVENT.value(), instrumentId, seq,
                body, offset, length);
        if (!published) {
            LOG.warn("RelayChannel publishMatchingEvent failed for instrument {}: "
                    + "channel full or does not carry MATCHING_EVENT frames",
                    instrumentId);
        }
    }
}
