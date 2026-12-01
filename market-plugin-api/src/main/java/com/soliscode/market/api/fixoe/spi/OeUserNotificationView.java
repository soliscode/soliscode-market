/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import org.jspecify.annotations.Nullable;

/// Read-only source view of a `UserNotification (35=CB)` (F-040 Rule CAP-3).
public interface OeUserNotificationView {

    /// Returns the `UserStatus (926)` code.
    ///
    /// @return the `UserStatus (926)` code
    int userStatus();

    /// Returns `Text (58)` (empty for none).
    ///
    /// @return `Text (58)` (empty for none)
    CharSequence text();

    /// Returns the session's limit, or `null` to write no `ThrottleParamsGrp`.
    ///
    /// @return the limit, or `null`
    @Nullable ThrottleDescription throttle();
}
