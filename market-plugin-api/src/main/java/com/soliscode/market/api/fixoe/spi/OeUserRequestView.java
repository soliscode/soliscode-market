/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// Read-only view of a decoded `UserRequest (35=BE)` (F-040 Rule CAP-3). A `UserRequest` can carry
/// passwords: a dialect never decodes them, and they are not part of the view.
public interface OeUserRequestView {

    /// Returns `UserRequestID (923)` (empty if absent).
    ///
    /// @return `UserRequestID (923)` (empty if absent)
    CharSequence userRequestId();

    /// Returns `UserRequestType (924)`; 0 if absent or not a number.
    ///
    /// @return `UserRequestType (924)`, or 0
    int userRequestType();

    /// Returns `Username (553)` (empty if absent).
    ///
    /// @return `Username (553)` (empty if absent)
    CharSequence username();
}
