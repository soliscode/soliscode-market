/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// The platform callback that receives a decoded `UserRequest (35=BE)` (F-040 Rule CAP-3).
public interface OeUserRequestSink {

    /// Receives the request. The view is the dialect's own: it is valid only during the call.
    ///
    /// @param view the request
    void onUserRequest(OeUserRequestView view);
}
