/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// The messages of the FIX throttle extension, for a dialect that declares it
/// ([OeCapabilities#throttleExtension()], F-040 Rule CAP-3). The dialect's other methods carry the
/// rest of it: `ThrottleInst` on the requests, and the throttle fields on `ExecutionReport` and
/// `BusinessMessageReject`.
///
/// The methods have the contract of [OeFixFormatPlugin]'s own: the decode runs on the library's poll
/// thread and keeps nothing, and an encoder returns the bytes written, or `-1` if the buffer cannot
/// hold the message.
public interface OeThrottleExtension {

    /// Decodes a `UserRequest (35=BE)`, without its passwords, and gives it to the sink.
    ///
    /// @param buf    the message bytes (heap array)
    /// @param offset start offset within `buf`
    /// @param length message length in bytes
    /// @param sink   the platform callback to receive the decoded view
    void decodeUserRequest(byte[] buf, int offset, int length, OeUserRequestSink sink);

    /// Encodes a `UserNotification (35=CB)` body.
    ///
    /// @param view   read-only source
    /// @param out    caller-owned byte buffer
    /// @param offset starting offset within `out`
    /// @return number of bytes written, or `-1` on overflow
    int encodeUserNotificationBody(OeUserNotificationView view, byte[] out, int offset);

    /// Encodes a `UserResponse (35=BF)` body.
    ///
    /// @param view   read-only source
    /// @param out    caller-owned byte buffer
    /// @param offset starting offset within `out`
    /// @return number of bytes written, or `-1` on overflow
    int encodeUserResponseBody(OeUserResponseView view, byte[] out, int offset);
}
