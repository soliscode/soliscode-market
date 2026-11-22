/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.nio.ByteBuffer;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminResponse;

/// Wrapper placed on the inbound MPSC queue by the session layer or `AdminCommandListener`.
///
/// For MatchingCommand frames: `frameType=0x01`, `adminCommand=null`,
/// `responseCallback=null`.
/// For AdminCommand frames: `frameType=0x02`, `adminCommand` is the decoded
/// `AdminCommand` record, `responseCallback` is the `Consumer<AdminResponse>`
/// that delivers the response to the waiting caller.
///
/// @param frameType discriminator byte (`0x01` for matching, `0x02` for admin)
/// @param payload raw command bytes
/// @param adminCommand decoded admin command, or null for matching frames
/// @param responseCallback callback for delivering the admin response, or null
public record FrameEnvelope(
        byte frameType,
        ByteBuffer payload,
        @Nullable AdminCommand adminCommand,
        @Nullable Consumer<AdminResponse> responseCallback
) {
    /// Frame type byte for MatchingCommand frames.
    public static final byte FRAME_TYPE_MATCHING_COMMAND = 0x01;

    /// Frame type byte for AdminCommand frames.
    public static final byte FRAME_TYPE_ADMIN_COMMAND = 0x02;

    /// Creates a MatchingCommand envelope.
    ///
    /// @param payload raw command bytes
    /// @return a new envelope with frame type `0x01`
    public static FrameEnvelope matchingCommand(final ByteBuffer payload) {
        return new FrameEnvelope(FRAME_TYPE_MATCHING_COMMAND, payload, null, null);
    }

    /// Creates an AdminCommand envelope.
    ///
    /// @param payload raw command bytes
    /// @param adminCommand the decoded admin command
    /// @param responseCallback callback for delivering the admin response
    /// @return a new envelope with frame type `0x02`
    public static FrameEnvelope adminCommand(
            final ByteBuffer payload,
            final AdminCommand adminCommand,
            final Consumer<AdminResponse> responseCallback) {
        return new FrameEnvelope(FRAME_TYPE_ADMIN_COMMAND, payload, adminCommand, responseCallback);
    }
}
