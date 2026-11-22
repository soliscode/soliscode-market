/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.response;

import org.jspecify.annotations.Nullable;

/// JSON success response body for admin REST endpoints.
///
/// @param status human-readable status name
/// @param command the command that was executed
/// @param instrument nullable instrument symbol, when applicable
/// @param sequenceNumber sequence number assigned by the target
/// @param timestamp epoch millis when the response was created
public record AdminResponseBody(
    String status,
    String command,
    @Nullable String instrument,
    long sequenceNumber,
    long timestamp
) {}
