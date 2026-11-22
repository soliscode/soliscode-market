/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.jspecify.annotations.Nullable;

/// Relay channel frame type constants.
///
/// One byte prefixes each frame on the relay channel. Feature 006 still
/// uses `DUMP_BEGIN` / `DUMP_ENTRY` / `DUMP_END` for the depth-cache
/// dump hand-off; T-0110 adds `MATCHING_EVENT (0x07)` carrying a
/// `MatchingEventCodec`-encoded body.
///
/// The legacy F-026 frame types (`SNAPSHOT` 0x01, `DELTA` 0x05,
/// `EMPTY_SNAPSHOT` 0x06) were removed alongside the F-026 substrate;
/// `MATCHING_EVENT` is the only payload-bearing frame the standby
/// consumes.
public enum RelayFrameType {

    /// Marks the start of a depth-cache dump (consumer hand-off, Feature 006).
    DUMP_BEGIN((byte) 0x02),
    /// One depth-cache entry within a dump (Feature 006).
    DUMP_ENTRY((byte) 0x03),
    /// Marks the end of a depth-cache dump (Feature 006).
    DUMP_END((byte) 0x04),
    /// T-0110 wire frame: `MatchingEventCodec`-encoded body carrying one
    /// matching event (BookDelta, BookChanged, Trade, SecurityState, or
    /// SystemEvent). The body's first byte is the event sub-type; see
    /// `MatchingEventCodec` for the layout.
    MATCHING_EVENT((byte) 0x07);

    private final byte value;

    RelayFrameType(final byte valueArg) {
        this.value = valueArg;
    }

    /// Returns the wire byte value for this frame type.
    ///
    /// @return the byte prefix used on the relay channel
    public byte value() {
        return value;
    }

    /// Resolves a wire byte to its enum constant.
    ///
    /// @param value the byte read from the relay channel
    /// @return the matching frame type, or null if the byte is unknown
    public static @Nullable RelayFrameType fromByte(final byte value) {
        for (final RelayFrameType t : values()) {
            if (t.value == value) {
                return t;
            }
        }
        return null;
    }
}
