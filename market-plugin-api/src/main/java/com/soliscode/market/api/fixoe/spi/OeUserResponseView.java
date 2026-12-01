/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import org.jspecify.annotations.Nullable;

/// Read-only source view of a `UserResponse (35=BF)` (F-040 Rule CAP-3). The message has no
/// `Text (58)`: its free text is `UserStatusText (927)`.
public interface OeUserResponseView {

    /// Returns the request's `UserRequestID (923)`.
    ///
    /// @return the request's `UserRequestID (923)`
    CharSequence userRequestId();

    /// Returns the request's `Username (553)`.
    ///
    /// @return the request's `Username (553)`
    CharSequence username();

    /// Returns the `UserStatus (926)` code.
    ///
    /// @return the `UserStatus (926)` code
    int userStatus();

    /// Returns `UserStatusText (927)` (empty for none).
    ///
    /// @return `UserStatusText (927)` (empty for none)
    CharSequence userStatusText();

    /// Returns the session's limit, or `null` to write no `ThrottleParamsGrp`.
    ///
    /// @return the limit, or `null`
    @Nullable ThrottleDescription throttle();
}
