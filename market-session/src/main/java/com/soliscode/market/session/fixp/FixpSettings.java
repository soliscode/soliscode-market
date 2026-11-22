/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.time.Duration;

/// The FIXP acceptor's venue-wide settings (Feature 042 design §6, tech design "Settings"). T-0439
/// binds them from `market.order-entry.fixp`; the defaults here are the tech design's.
///
/// @param maxFrameBytes the longest frame taken, SOFH included (`max-frame-bytes`, 512 to 65,535)
/// @param keepaliveMin the shortest keepalive interval an Establish may ask for (`keepalive.min`)
/// @param keepaliveMax the longest keepalive interval an Establish may ask for (`keepalive.max`)
/// @param negotiateTimeout how long a connection may stay without a Negotiate or Establish
/// @param establishTimeout how long a connection may stay negotiated without an Establish
/// @param timestampSkew how far a Negotiate's or Establish's timestamp may be from the venue clock
/// @param retransmitMaxCount the most messages one RetransmitRequest may ask for (RTX-3)
/// @param slowConsumerMaxBytes the backlog (stored, not written) a connection may have
/// @param slowConsumerTimeout how long the backlog may stay over `slowConsumerMaxBytes`
/// @param readsPerPoll the most frames read per connection per duty cycle
public record FixpSettings(
        int maxFrameBytes,
        Duration keepaliveMin,
        Duration keepaliveMax,
        Duration negotiateTimeout,
        Duration establishTimeout,
        Duration timestampSkew,
        int retransmitMaxCount,
        long slowConsumerMaxBytes,
        Duration slowConsumerTimeout,
        int readsPerPoll) {

    /// The shortest `maxFrameBytes`.
    public static final int MIN_FRAME_BYTES = 512;

    /// The longest `maxFrameBytes`: SOFH's length is taken up to an SBE `uint16` block.
    public static final int MAX_FRAME_BYTES = 65_535;

    /// Validates the settings.
    ///
    /// @throws IllegalArgumentException if a setting is out of its range
    public FixpSettings {
        if (maxFrameBytes < MIN_FRAME_BYTES || maxFrameBytes > MAX_FRAME_BYTES) {
            throw new IllegalArgumentException("FIXP max-frame-bytes must be " + MIN_FRAME_BYTES + " to "
                    + MAX_FRAME_BYTES + "; got " + maxFrameBytes);
        }
        if (keepaliveMin.isNegative() || keepaliveMin.isZero() || keepaliveMax.compareTo(keepaliveMin) < 0) {
            throw new IllegalArgumentException("FIXP keepalive bounds must be positive, min <= max; got "
                    + keepaliveMin + " to " + keepaliveMax);
        }
        if (!positive(negotiateTimeout) || !positive(establishTimeout) || !positive(timestampSkew)
                || !positive(slowConsumerTimeout)) {
            throw new IllegalArgumentException("FIXP negotiate-timeout, establish-timeout, timestamp-skew and "
                    + "slow-consumer.timeout must be positive");
        }
        if (retransmitMaxCount < 1 || readsPerPoll < 1 || slowConsumerMaxBytes < 1) {
            throw new IllegalArgumentException("FIXP retransmit.max-count, reads-per-poll and "
                    + "slow-consumer.max-buffer-bytes must be at least 1");
        }
    }

    private static boolean positive(final Duration duration) {
        return !duration.isNegative() && !duration.isZero();
    }

    /// Returns the tech design's defaults.
    ///
    /// @return the settings
    public static FixpSettings defaults() {
        return new FixpSettings(4096, Duration.ofMillis(100), Duration.ofSeconds(60), Duration.ofSeconds(5),
                Duration.ofSeconds(5), Duration.ofSeconds(30), 5000, 4L * 1024 * 1024, Duration.ofSeconds(30), 16);
    }
}
