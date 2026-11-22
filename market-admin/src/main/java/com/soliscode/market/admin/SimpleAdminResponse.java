/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;

/// Simple `AdminResponse` value object used within the admin layer.
///
/// @param status response status wire value
/// @param correlationId correlation ID linking request to response
/// @param sequenceNumber sequence number assigned by the target
/// @param payload response payload string
public record SimpleAdminResponse(
    int status,
    long correlationId,
    long sequenceNumber,
    String payload
) implements AdminResponse {

    /// Creates a successful response with the given correlation and sequence.
    ///
    /// @param correlationId the correlation ID
    /// @param seqNo the assigned sequence number
    /// @return an OK response
    public static SimpleAdminResponse ok(final long correlationId, final long seqNo) {
        return new SimpleAdminResponse(AdminResponseStatus.OK.wireValue(), correlationId, seqNo, "");
    }

    /// Creates an error response.
    ///
    /// @param correlationId the correlation ID
    /// @param message optional error message
    /// @return an ERROR response
    public static SimpleAdminResponse error(final long correlationId, final @Nullable String message) {
        return new SimpleAdminResponse(AdminResponseStatus.ERROR.wireValue(), correlationId, 0,
                                       message != null ? message : "");
    }

    /// Creates a timeout response.
    ///
    /// @param correlationId the correlation ID
    /// @param targetName name of the target that timed out
    /// @return a TIMEOUT response
    public static SimpleAdminResponse timeout(final long correlationId, final @Nullable String targetName) {
        return new SimpleAdminResponse(AdminResponseStatus.TIMEOUT.wireValue(), correlationId, 0,
                                       "Timeout waiting for response from " + targetName);
    }

    /// Creates a not-found response.
    ///
    /// @param correlationId the correlation ID
    /// @param message optional detail message
    /// @return a NOT_FOUND response
    public static SimpleAdminResponse notFound(final long correlationId, final @Nullable String message) {
        return new SimpleAdminResponse(AdminResponseStatus.NOT_FOUND.wireValue(), correlationId, 0,
                                       message != null ? message : "");
    }

    /// Creates an unauthorized response.
    ///
    /// @param correlationId the correlation ID
    /// @return an UNAUTHORIZED response
    public static SimpleAdminResponse unauthorized(final long correlationId) {
        return new SimpleAdminResponse(AdminResponseStatus.UNAUTHORIZED.wireValue(), correlationId, 0, "Unauthorized");
    }

    /// Creates a bad-request response.
    ///
    /// @param correlationId the correlation ID
    /// @param message optional detail message
    /// @return a BAD_REQUEST response
    public static SimpleAdminResponse badRequest(final long correlationId, final @Nullable String message) {
        return new SimpleAdminResponse(AdminResponseStatus.BAD_REQUEST.wireValue(), correlationId, 0,
                                       message != null ? message : "");
    }

    /// Creates a rate-limited response.
    ///
    /// @param correlationId the correlation ID
    /// @return a RATE_LIMITED response
    public static SimpleAdminResponse rateLimited(final long correlationId) {
        return new SimpleAdminResponse(AdminResponseStatus.RATE_LIMITED.wireValue(),
                correlationId, 0, "Rate limit exceeded");
    }
}
